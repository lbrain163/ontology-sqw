package com.ontology.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.ontology.platform.config.PublicSandbox;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.OutputStream;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 智能体服务：管理智能体工具/MCP/Skill/模型与业务智能体配置，并承载智能体流式对话、会话与消息持久化。
 * <p>
 * 核心职责：
 * <ul>
 *   <li>工具管理：{@code agent_tool} 的列表、保存、删除、启停切换；</li>
 *   <li>MCP 管理：{@code agent_mcp} 的列表、保存、删除，以及调用 ai-service {@code /api/ai/mcp/test}
 *       执行真实 MCP 协议握手与 tools/list 发现，回写连接状态与工具清单；</li>
 *   <li>Skill 管理：{@code agent_skill} 的列表、保存、删除、启停切换；</li>
 *   <li>模型管理：{@code agent_model} 的列表、保存（切换默认角色）、删除，以及调用 ai-service
 *       {@code /api/ai/models/test} 做模型真实连通性测试；</li>
 *   <li>业务智能体管理：{@code biz_agent} 的列表、保存、删除；</li>
 *   <li>会话与消息持久化：{@code agent_session}、{@code agent_message}、{@code agent_tool_call}、
 *       {@code agent_skill_hit} 的查询、创建、重命名、删除与写入；</li>
 *   <li>智能体对话 {@link #chatStream}：解析智能体配置（系统提示词、工具、Skill、MCP、知识空间、模型、kbTopK），
 *       组装运行时载荷调用 ai-service {@code /api/ai/agent/chat} SSE，流式透传并在事件回调中持久化消息、
 *       工具调用与技能命中；</li>
 *   <li>工作流编排型智能体对话 {@link #chatWorkflowStream}：当业务智能体绑定工作流定义时，
 *       加载其发布版本图定义并校验，通过 ai-service {@code /api/ai/workflow/run} SSE 执行编排节点，
 *       同时复用会话/消息/工具调用/技能命中持久化与人工审核挂起逻辑；</li>
 *   <li>工单工具 {@link #createWorkOrder}：写入 {@code biz_work_order} 并记录审计。</li>
 * </ul>
 * 主要依赖：{@link JdbcTemplate}、{@link AiServiceClient}（SSE/JSON 调用 ai-service）、{@link AuditService}、
 * {@link WorkflowService}（编排定义加载、校验、版本解析）、{@link ModelConfigService}（模型/Embedding 配置解析）、
 * {@link ContextUtil}（租户/用户/traceId 上下文）。
 * 涉及数据表：{@code agent_tool}、{@code agent_mcp}、{@code agent_skill}、{@code agent_model}、{@code biz_agent}、
 * {@code agent_session}、{@code agent_message}、{@code agent_tool_call}、{@code agent_skill_hit}、
 * {@code wf_run}、{@code wf_approval}、{@code kb_space}、{@code biz_work_order}、{@code audit_log}。
 * 外部服务/API：ai-service {@code /api/ai/agent/chat}（SSE）、{@code /api/ai/workflow/run}（SSE）、
 * {@code /api/ai/mcp/test}（JSON）、{@code /api/ai/models/test}（JSON）。
 */
@Service
public class AgentService {

    /** 日志记录器，用于记录 SSE 事件处理异常等日志。 */
    private static final Logger log = LoggerFactory.getLogger(AgentService.class);
    /** JDBC 模板，用于读写智能体配置、会话、消息、工具调用、技能命中、工作流运行与工单表。 */
    private final JdbcTemplate jdbc;
    private final PublicSandbox sandbox;
    /** AI 服务客户端，用于调用智能体对话、工作流执行、MCP 测试与模型测试接口。 */
    private final AiServiceClient aiClient;
    /** 审计服务，用于记录工具/MCP/Skill/模型/对话/工单等操作日志。 */
    private final AuditService auditService;
    /** 工作流服务，用于编排型智能体加载图定义、校验图与解析版本。 */
    private final WorkflowService workflowService;
    /** 模型配置服务，用于解析智能体所选模型、可用模型集合与默认 Embedding 配置。 */
    private final ModelConfigService modelConfigService;

    /**
     * 构造智能体服务。
     *
     * @param jdbc               JDBC 模板
     * @param aiClient           AI 服务客户端
     * @param auditService       审计服务
     * @param workflowService    工作流服务
     * @param modelConfigService 模型配置服务
     */
    public AgentService(JdbcTemplate jdbc, AiServiceClient aiClient, AuditService auditService,
                        WorkflowService workflowService, ModelConfigService modelConfigService, PublicSandbox sandbox) {
        this.jdbc = jdbc;
        this.sandbox = sandbox;
        this.aiClient = aiClient;
        this.auditService = auditService;
        this.workflowService = workflowService;
        this.modelConfigService = modelConfigService;
    }

    // ==================== 工具 ====================

    /**
     * 查询智能体工具列表。
     * <p>
     * 读取 {@code agent_tool} 按 id 升序，映射字段：id、name、cat（category）、desc（description）、
     * conn（connection）、perms（permission）、limit（quota）、on（enabled 是否等于 1）。
     * 只读操作，无副作用。
     *
     * @return 工具列表
     */
    public List<Map<String, Object>> listTools() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agent_tool ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("cat", r.get("category"));
            m.put("desc", r.get("description"));
            m.put("conn", r.get("connection"));
            m.put("perms", r.get("permission"));
            m.put("limit", r.get("quota"));
            m.put("on", ((Number) r.get("enabled")).intValue() == 1);
            // P1-01/T10：补充自建 HTTP 工具字段；列表不回显鉴权值，仅告知是否已配置（hasAuth）
            m.put("toolType", textOr(r.get("tool_type"), "BUILTIN"));
            m.put("endpoint", textOr(r.get("endpoint_url"), ""));
            m.put("method", textOr(r.get("http_method"), "GET"));
            m.put("headers", textOr(r.get("headers_json"), ""));
            m.put("bodyTemplate", textOr(r.get("body_template"), ""));
            m.put("paramsSchema", textOr(r.get("params_schema"), ""));
            m.put("authType", textOr(r.get("auth_type"), "none"));
            m.put("hasAuth", !textOr(r.get("auth_value"), "").isEmpty());
            Object timeout = r.get("timeout_ms");
            m.put("timeoutMs", timeout instanceof Number ? ((Number) timeout).intValue() : 10000);
            result.add(m);
        }
        return result;
    }

    /**
     * 将数据库字段值转为字符串，null 时返回默认值。
     *
     * @param value        原始字段值
     * @param defaultValue 缺省值
     * @return 字符串结果
     */
    private static String textOr(Object value, String defaultValue) {
        return value == null ? defaultValue : String.valueOf(value);
    }

    /**
     * 规范化 JSON 对象字段（请求头、参数 Schema）：接受 Map/List 或 JSON 文本。
     *
     * @param value 原始入参
     * @param label 字段中文名（用于错误提示）
     * @return 规范化后的 JSON 文本；空值返回空字符串
     * @throws BusinessException 43200（不是合法 JSON 对象）
     */
    private static String normalizeJsonObject(Object value, String label) {
        if (value == null) {
            return "";
        }
        if (value instanceof Map || value instanceof List) {
            return JsonUtil.toJson(value);
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return "";
        }
        try {
            if (!JsonUtil.mapper().readTree(text).isObject()) {
                throw new BusinessException(43200, label + "必须是 JSON 对象");
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(43200, label + "不是合法的 JSON 对象");
        }
        return text;
    }

    /**
     * 新建或更新智能体工具。
     * <p>
     * 校验名称非空；兼容多组字段别名（cat/category、desc/description、conn/connection、perms/permission、
     * limit/quota、on/enabled）。id 大于 0 时更新，否则插入。
     * 副作用：写入/更新 {@code agent_tool}，并记录审计日志“新建工具/更新工具”。
     * 异常：{@link BusinessException}——43200（工具名称为空）。
     *
     * @param id   工具 ID；大于 0 表示更新，否则为新建
     * @param body 工具信息体
     * @return 按名称回查的工具视图；未查到返回空 Map
     */
    public Map<String, Object> saveTool(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(43200, "工具名称不能为空");
        }
        String cat = JsonUtil.str(body, "cat", JsonUtil.str(body, "category", "数据库"));
        String desc = JsonUtil.str(body, "desc", JsonUtil.str(body, "description", ""));
        String conn = JsonUtil.str(body, "conn", JsonUtil.str(body, "connection", ""));
        String perms = JsonUtil.str(body, "perms", JsonUtil.str(body, "permission", "只读"));
        String limit = JsonUtil.str(body, "limit", JsonUtil.str(body, "quota", ""));
        boolean on = JsonUtil.bool(body, "on", JsonUtil.bool(body, "enabled", true));
        // P1-01/T10：自建 HTTP 工具字段解析，默认 BUILTIN 保持原有登记类工具行为不变
        String toolType = JsonUtil.str(body, "toolType", JsonUtil.str(body, "type", "BUILTIN")).trim().toUpperCase();
        if (!"BUILTIN".equals(toolType) && !"HTTP".equals(toolType)) {
            throw new BusinessException(43200, "工具类型仅支持 BUILTIN（内置登记）或 HTTP（自建 HTTP 接口）");
        }
        String endpoint = JsonUtil.str(body, "endpoint", JsonUtil.str(body, "url", "")).trim();
        String method = JsonUtil.str(body, "method", "GET").trim().toUpperCase();
        String headers = normalizeJsonObject(body.get("headers"), "请求头");
        String bodyTemplate = JsonUtil.str(body, "bodyTemplate", JsonUtil.str(body, "body", ""));
        String paramsSchema = normalizeJsonObject(body.get("paramsSchema"), "参数 Schema");
        String authType = JsonUtil.str(body, "authType", "none").trim().toLowerCase();
        // 更新时留空表示保留原鉴权值（SQL 中用 COALESCE(NULLIF(?, ''), auth_value) 实现）
        String authValue = JsonUtil.str(body, "authValue", JsonUtil.str(body, "secret", ""));
        int timeoutMs = JsonUtil.intVal(body, "timeoutMs", 10000);
        if ("HTTP".equals(toolType)) {
            // 1) 地址必须是 http/https；2) 方法受限于常见 REST 动词；3) 鉴权方式受限于三种
            if (endpoint.isEmpty()) {
                throw new BusinessException(43200, "自建 HTTP 工具必须填写请求地址");
            }
            if (!endpoint.startsWith("http://") && !endpoint.startsWith("https://")) {
                throw new BusinessException(43200, "请求地址必须以 http:// 或 https:// 开头");
            }
            if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD").contains(method)) {
                throw new BusinessException(43200, "不支持的 HTTP 方法：" + method);
            }
            if (!Set.of("none", "bearer", "api_key").contains(authType)) {
                throw new BusinessException(43200, "鉴权方式仅支持 none、bearer、api_key");
            }
            // 超时毫秒限制在 1~60 秒，避免外部接口过长阻塞对话或过短误失败
            timeoutMs = Math.max(1000, Math.min(timeoutMs, 60000));
        }
        if (id > 0) {
            jdbc.update("UPDATE agent_tool SET name=?, category=?, description=?, connection=?, permission=?, quota=?, enabled=?, "
                            + "tool_type=?, endpoint_url=?, http_method=?, headers_json=?, body_template=?, params_schema=?, "
                            + "auth_type=?, auth_value=COALESCE(NULLIF(?, ''), auth_value), timeout_ms=? WHERE id=?",
                    name, cat, desc, conn, perms, limit, on ? 1 : 0,
                    toolType, endpoint, method, headers, bodyTemplate, paramsSchema, authType, authValue, timeoutMs, id);
        } else {
            jdbc.update("INSERT INTO agent_tool (name, category, description, connection, permission, quota, enabled, "
                            + "tool_type, endpoint_url, http_method, headers_json, body_template, params_schema, auth_type, auth_value, timeout_ms) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    name, cat, desc, conn, perms, limit, on ? 1 : 0,
                    toolType, endpoint, method, headers, bodyTemplate, paramsSchema, authType, authValue, timeoutMs);
        }
        auditService.log(id > 0 ? "更新工具" : "新建工具", name, "成功", "HTTP".equals(toolType) ? method + " " + endpoint : "");
        return listTools().stream().filter(t -> name.equals(t.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除智能体工具。
     * <p>
     * 按主键删除 {@code agent_tool} 记录（不记录审计日志）。
     *
     * @param id 工具 ID
     */
    public void deleteTool(long id) {
        jdbc.update("DELETE FROM agent_tool WHERE id = ?", id);
    }

    /**
     * 切换工具启用状态（enabled 1↔0）。
     * <p>
     * 使用 {@code IF(enabled = 1, 0, 1)} 原地取反，更新 {@code agent_tool} 后返回该工具最新视图。
     *
     * @param id 工具 ID
     * @return 切换后的工具视图；不存在时返回空 Map
     */
    public Map<String, Object> toggleTool(long id) {
        jdbc.update("UPDATE agent_tool SET enabled = IF(enabled = 1, 0, 1) WHERE id = ?", id);
        return listTools().stream().filter(t -> ((Number) t.get("id")).longValue() == id).findFirst().orElse(new LinkedHashMap<>());
    }

    // ==================== MCP ====================

    /**
     * 查询 MCP 服务列表。
     * <p>
     * 读取 {@code agent_mcp} 按 id 升序，映射字段：id、name、desc、trans（transport）、endpoint、auth（auth_type）、
     * tools、toolsList（优先解析 tools_json，失败则按 tools 文本拆分）、status、lastMessage、lastTestAt。
     * 只读操作，无副作用。
     *
     * @return MCP 服务列表
     */
    public List<Map<String, Object>> listMcps() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agent_mcp ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("desc", r.get("description"));
            m.put("trans", r.get("transport"));
            m.put("endpoint", r.get("endpoint"));
            m.put("auth", r.get("auth_type"));
            m.put("tools", r.get("tools"));
            m.put("toolsList", parseToolList(r.get("tools_json"), String.valueOf(r.get("tools") == null ? "" : r.get("tools"))));
            m.put("status", r.get("status"));
            m.put("lastMessage", r.get("last_message"));
            m.put("lastTestAt", r.get("last_test_at"));
            result.add(m);
        }
        return result;
    }

    /**
     * 解析 MCP 工具清单：优先解析 {@code tools_json} 为结构化列表；为空时按 {@code tools} 文本拆分出工具名，
     * 每项构造包含 name 与空 description 的工具项。
     *
     * @param toolsJson    工具 JSON 字段（可为 null）
     * @param fallbackText 工具名文本（逗号/顿号/分号/换行分隔）
     * @return 工具清单列表
     */
    private List<Map<String, Object>> parseToolList(Object toolsJson, String fallbackText) {
        List<Map<String, Object>> list = JsonUtil.parseMapList(String.valueOf(toolsJson == null ? "" : toolsJson));
        if (!list.isEmpty()) {
            return list;
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (String name : splitList(fallbackText)) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("name", name);
            t.put("description", "");
            result.add(t);
        }
        return result;
    }

    /**
     * 新建或更新 MCP 服务配置。
     * <p>
     * 校验名称非空；transport 默认 SSE、auth 默认“无需鉴权”；更新时 secret 使用
     * 新密钥；沿用原地址且未传密钥时保留原值。新建时状态初始化为 disconnected。
     * 副作用：写入/更新 {@code agent_mcp}，记录审计日志“新增/更新 MCP 服务”。
     * 异常：{@link BusinessException}——43201（MCP 服务名称为空）。
     *
     * @param id   MCP 记录 ID；大于 0 表示更新，否则为新建
     * @param body MCP 信息体：name、desc/description、trans/transport、endpoint、auth/authType、secret、tools
     * @return 按名称回查的 MCP 视图；未查到返回空 Map
     */
    public Map<String, Object> saveMcp(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(43201, "MCP 服务名称不能为空");
        }
        String desc = JsonUtil.str(body, "desc", JsonUtil.str(body, "description", ""));
        String trans = JsonUtil.str(body, "trans", JsonUtil.str(body, "transport", "SSE"));
        String endpoint = JsonUtil.str(body, "endpoint");
        String auth = JsonUtil.str(body, "auth", JsonUtil.str(body, "authType", "无需鉴权"));
        String secret = JsonUtil.str(body, "secret");
        String tools = JsonUtil.str(body, "tools");
        if (id > 0) {
            // 先比对旧地址再更新，防止已保存的密钥被转发到新的服务。
            jdbc.update("UPDATE agent_mcp SET name=?, description=?, transport=?, " +
                            "secret=IF(BINARY endpoint=BINARY ?, COALESCE(NULLIF(?, ''), secret), ?), endpoint=?, auth_type=?, tools=? WHERE id=?",
                    name, desc, trans, endpoint, secret, secret, endpoint, auth, tools, id);
        } else {
            jdbc.update("INSERT INTO agent_mcp (name, description, transport, endpoint, auth_type, secret, tools, status) VALUES (?,?,?,?,?,?,?,?)",
                    name, desc, trans, endpoint, auth, secret, tools, "disconnected");
        }
        auditService.log(id > 0 ? "更新 MCP 服务" : "新增 MCP 服务", name, "成功", endpoint);
        return listMcps().stream().filter(m -> name.equals(m.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除 MCP 服务配置。
     * <p>
     * 按主键删除 {@code agent_mcp} 记录（不记录审计日志）。
     *
     * @param id MCP 记录 ID
     */
    public void deleteMcp(long id) {
        jdbc.update("DELETE FROM agent_mcp WHERE id = ?", id);
    }

    /**
     * 通过 ai-service 的 MCP 客户端执行真实协议握手与 tools/list 发现。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>按 id 读取 {@code agent_mcp}（不存在抛 43202）；</li>
     *   <li>组装载荷（name、transport、endpoint、auth_type、secret、trace_id）调用 ai-service
     *       {@code /api/ai/mcp/test}；</li>
     *   <li>解析响应：{@code code == 0} 时读取 ok/status/message/protocol/elapsedMs 与 tools 数组
     *       （每项含 name、description、解析后的 inputSchema）；否则记录失败消息；调用异常时捕获并记录失败原因；</li>
     *   <li>连接成功时更新 {@code agent_mcp} 的 status、拼接后的 tools 文本、tools_json、last_message、last_test_at；
     *       失败时仅更新 status、last_message、last_test_at；</li>
     *   <li>记录审计日志“测试 MCP 连接”，返回测试结果 Map。</li>
     * </ol>
     * 副作用：更新 {@code agent_mcp}，写入审计日志；外部调用 ai-service MCP 测试接口。
     * 异常：{@link BusinessException}——43202（MCP 服务不存在）。
     *
     * @param id MCP 记录 ID
     * @return 包含 ok、status、message、protocol、tools、elapsedMs 的测试结果
     */
    public Map<String, Object> testMcp(long id) {
        sandbox.requireCustomConnection();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agent_mcp WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(43202, "MCP 服务不存在");
        }
        Map<String, Object> m = rows.get(0);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", m.get("name"));
        payload.put("transport", m.get("transport"));
        payload.put("endpoint", m.get("endpoint"));
        payload.put("auth_type", m.get("auth_type"));
        payload.put("secret", m.get("secret") == null ? "" : m.get("secret"));
        payload.put("trace_id", ContextUtil.traceId());

        boolean ok = false;
        String status = "disconnected";
        String message;
        String protocol = "";
        int elapsed = 0;
        List<Map<String, Object>> toolsList = new ArrayList<>();
        try {
            JsonNode node = aiClient.postJsonRaw("/api/ai/mcp/test", payload);
            if (node.path("code").asInt(0) == 0) {
                ok = node.path("ok").asBoolean(false);
                status = node.path("status").asText(ok ? "connected" : "disconnected");
                message = node.path("message").asText(ok ? "MCP 连接成功" : "MCP 连接失败");
                protocol = node.path("protocol").asText("");
                elapsed = node.path("elapsedMs").asInt(0);
                JsonNode toolsNode = node.path("tools");
                if (toolsNode.isArray()) {
                    for (JsonNode t : toolsNode) {
                        Map<String, Object> tool = new LinkedHashMap<>();
                        tool.put("name", t.path("name").asText(""));
                        tool.put("description", t.path("description").asText(""));
                        tool.put("inputSchema", JsonUtil.parseMap(t.path("inputSchema").toString()));
                        toolsList.add(tool);
                    }
                }
            } else {
                message = node.path("message").asText("MCP 连接测试失败");
            }
        } catch (Exception e) {
            message = "MCP 连接测试失败：" + e.getMessage();
        }

        if (ok) {
            String joined = String.join(" / ", toolsList.stream().map(t -> String.valueOf(t.get("name"))).toList());
            jdbc.update("UPDATE agent_mcp SET status=?, tools=?, tools_json=?, last_message=?, last_test_at=NOW() WHERE id=?",
                    status, joined, JsonUtil.toJson(toolsList), truncate(message, 500), id);
        } else {
            jdbc.update("UPDATE agent_mcp SET status=?, last_message=?, last_test_at=NOW() WHERE id=?",
                    status, truncate(message, 500), id);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", ok);
        result.put("status", status);
        result.put("message", message);
        result.put("protocol", protocol);
        result.put("tools", toolsList);
        result.put("elapsedMs", elapsed);
        auditService.log("测试 MCP 连接", String.valueOf(m.get("name")), ok ? "成功" : "失败", message);
        return result;
    }

    // ==================== Skills ====================

    /**
     * 查询 Skill 列表。
     * <p>
     * 读取 {@code agent_skill} 按 id 升序，映射字段：id、name、desc、trigger（trigger_cond）、prompt、tools、
     * on（enabled 是否等于 1）、priority（排序优先级）、minScore（Skill 级最低命中分，可空）。
     * 只读操作，无副作用。
     *
     * @return Skill 列表
     */
    public List<Map<String, Object>> listSkills() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agent_skill ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("desc", r.get("description"));
            m.put("trigger", r.get("trigger_cond"));
            m.put("prompt", r.get("prompt"));
            m.put("tools", r.get("tools"));
            m.put("on", ((Number) r.get("enabled")).intValue() == 1);
            // Phase 2：优先级（同分排序）与 Skill 级最低命中分（null 表示使用全局默认 1.2）
            Object priority = r.get("priority");
            m.put("priority", priority instanceof Number ? ((Number) priority).intValue() : 0);
            Object minScore = r.get("min_score");
            m.put("minScore", minScore instanceof Number ? ((Number) minScore).doubleValue() : null);
            result.add(m);
        }
        return result;
    }

    /**
     * 新建或更新 Skill。
     * <p>
     * 校验名称非空；兼容 trigger/triggerCond、on/enabled 字段别名；
     * 支持 priority（排序优先级，默认 0）与 minScore/min_score（Skill 级最低命中分，可空）。
     * 副作用：写入/更新 {@code agent_skill}，记录审计日志“新建/更新 Skill”。
     * 异常：{@link BusinessException}——43203（Skill 名称为空）。
     *
     * @param id   Skill ID；大于 0 表示更新，否则为新建
     * @param body Skill 信息体：name、desc/description、trigger/triggerCond、prompt、tools、on/enabled、
     *             priority、minScore/min_score
     * @return 按名称回查的 Skill 视图；未查到返回空 Map
     */
    public Map<String, Object> saveSkill(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(43203, "Skill 名称不能为空");
        }
        String desc = JsonUtil.str(body, "desc", JsonUtil.str(body, "description", ""));
        String trigger = JsonUtil.str(body, "trigger", JsonUtil.str(body, "triggerCond", ""));
        String prompt = JsonUtil.str(body, "prompt");
        String tools = JsonUtil.str(body, "tools");
        boolean on = JsonUtil.bool(body, "on", JsonUtil.bool(body, "enabled", true));
        // 优先级：数值越大排序越靠前（仅在命中分数相同时生效）
        int priority = JsonUtil.intVal(body, "priority", 0);
        // Skill 级最低命中分：兼容 minScore 与 min_score，空字符串/非法值视为 null（走全局默认）
        Double minScore = null;
        Object rawMinScore = body.get("minScore") != null ? body.get("minScore") : body.get("min_score");
        if (rawMinScore != null && !String.valueOf(rawMinScore).trim().isEmpty()) {
            try {
                minScore = Double.parseDouble(String.valueOf(rawMinScore).trim());
            } catch (NumberFormatException ignored) {
                minScore = null;
            }
        }
        if (id > 0) {
            jdbc.update("UPDATE agent_skill SET name=?, description=?, trigger_cond=?, prompt=?, tools=?, enabled=?, priority=?, min_score=? WHERE id=?",
                    name, desc, trigger, prompt, tools, on ? 1 : 0, priority, minScore, id);
        } else {
            jdbc.update("INSERT INTO agent_skill (name, description, trigger_cond, prompt, tools, enabled, priority, min_score) VALUES (?,?,?,?,?,?,?,?)",
                    name, desc, trigger, prompt, tools, on ? 1 : 0, priority, minScore);
        }
        auditService.log(id > 0 ? "更新 Skill" : "新建 Skill", name, "成功", "");
        return listSkills().stream().filter(s -> name.equals(s.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除 Skill。
     * <p>
     * 按主键删除 {@code agent_skill} 记录（不记录审计日志）。
     *
     * @param id Skill ID
     */
    public void deleteSkill(long id) {
        jdbc.update("DELETE FROM agent_skill WHERE id = ?", id);
    }

    /**
     * 切换 Skill 启用状态（enabled 1↔0）。
     * <p>
     * 使用 {@code IF(enabled = 1, 0, 1)} 原地取反，更新 {@code agent_skill} 后返回该 Skill 最新视图。
     *
     * @param id Skill ID
     * @return 切换后的 Skill 视图；不存在时返回空 Map
     */
    public Map<String, Object> toggleSkill(long id) {
        jdbc.update("UPDATE agent_skill SET enabled = IF(enabled = 1, 0, 1) WHERE id = ?", id);
        return listSkills().stream().filter(s -> ((Number) s.get("id")).longValue() == id).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 测试 Skill 触发匹配（不调用大模型，仅执行规则匹配与打分）。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>校验问题非空（43210）；</li>
     *   <li>候选 Skill：请求体传入 {@code skillIds} 时按 ID 加载（包含禁用项，便于诊断 disabled），
     *       否则加载全部已启用 Skill；</li>
     *   <li>按与对话相同的结构组装 Skill 载荷（含 priority、min_score），可选透传 maxHits / minScore；</li>
     *   <li>调用 ai-service {@code /api/ai/skills/test-match}，返回 matched（最终命中）与 details（逐 Skill 诊断明细）；</li>
     *   <li>调用失败或返回非 0 业务码时抛 43211。</li>
     * </ol>
     * 只读操作，不写数据库。
     *
     * @param body 请求体：question、skillIds（可选数组）、maxHits（可选）、minScore（可选）
     * @return 包含 question、matched、details、traceId 的测试结果
     */
    public Map<String, Object> testSkillMatch(Map<String, Object> body) {
        String question = JsonUtil.str(body, "question");
        if (question.trim().isEmpty()) {
            throw new BusinessException(43210, "请输入测试问题");
        }
        // 候选 Skill：显式指定 skillIds 时按 ID 查询（保留禁用项用于诊断），否则只查启用项
        List<Long> skillIds = parseLongList(body.get("skillIds"));
        List<Map<String, Object>> rows;
        if (!skillIds.isEmpty()) {
            StringBuilder placeholders = new StringBuilder();
            for (int i = 0; i < skillIds.size(); i++) {
                if (i > 0) {
                    placeholders.append(",");
                }
                placeholders.append("?");
            }
            rows = jdbc.queryForList(
                    "SELECT * FROM agent_skill WHERE id IN (" + placeholders + ") ORDER BY id", skillIds.toArray());
        } else {
            rows = jdbc.queryForList("SELECT * FROM agent_skill WHERE enabled = 1 ORDER BY id");
        }
        // 组装与对话相同的 Skill 载荷结构
        List<Map<String, Object>> skillPayload = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("desc", r.get("description"));
            m.put("trigger", r.get("trigger_cond"));
            m.put("prompt", r.get("prompt"));
            m.put("tools", r.get("tools"));
            m.put("enabled", ((Number) r.get("enabled")).intValue() == 1);
            Object priority = r.get("priority");
            m.put("priority", priority instanceof Number ? ((Number) priority).intValue() : 0);
            Object minScore = r.get("min_score");
            m.put("min_score", minScore instanceof Number ? ((Number) minScore).doubleValue() : null);
            skillPayload.add(m);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("question", question);
        payload.put("skills", skillPayload);
        // 可选覆盖：TopK 与全局最低分（未传则使用 ai-service 默认值/环境变量）
        if (body.get("maxHits") != null) {
            payload.put("max_hits", JsonUtil.intVal(body, "maxHits", 0));
        }
        if (body.get("minScore") != null) {
            payload.put("min_score", JsonUtil.dbl(body, "minScore", 0));
        }
        payload.put("trace_id", ContextUtil.traceId());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("question", question);
        try {
            JsonNode node = aiClient.postJsonRaw("/api/ai/skills/test-match", payload);
            if (node.path("code").asInt(0) != 0) {
                throw new BusinessException(43211, node.path("message").asText("Skill 匹配测试失败"));
            }
            result.put("matched", JsonUtil.parseMapList(node.path("matched").toString()));
            result.put("details", JsonUtil.parseMapList(node.path("details").toString()));
            result.put("traceId", node.path("trace_id").asText(""));
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(43211, "Skill 匹配测试失败：" + e.getMessage());
        }
        return result;
    }

    // ==================== 模型 ====================

    /**
     * 查询模型配置列表。
     * <p>
     * 读取 {@code agent_model} 按 id 升序，映射字段：id、name、desc、role（role_type）、provider、endpoint、
     * temp（temperature）、ctx（context_len）、on（enabled 是否等于 1）。不向浏览器返回密钥。
     * 只读操作，无副作用。
     *
     * @return 模型配置列表
     */
    public List<Map<String, Object>> listModels() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, name, description, role_type, provider, endpoint, temperature, context_len, enabled FROM agent_model ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("desc", r.get("description"));
            m.put("role", r.get("role_type"));
            m.put("provider", r.get("provider"));
            m.put("endpoint", r.get("endpoint"));
            m.put("temp", r.get("temperature"));
            m.put("ctx", r.get("context_len"));
            m.put("on", ((Number) r.get("enabled")).intValue() == 1);
            result.add(m);
        }
        return result;
    }

    /**
     * 新建或更新模型配置。
     * <p>
     * 校验名称非空；若角色设为“默认”，先将其他记录的 role_type 从“默认”降级为“备用”，保证默认模型唯一；
     * 仅沿用原地址且未传密钥时保留原值；新建时默认启用。
     * 副作用：可能批量更新其他模型的角色、写入/更新 {@code agent_model}，记录审计日志“接入模型/更新模型配置”。
     * 异常：{@link BusinessException}——43204（模型名称为空）。
     *
     * @param id   模型 ID；大于 0 表示更新，否则为新建
     * @param body 模型信息体：name、desc/description、role/roleType、provider、endpoint、key、temp、ctx
     * @return 按名称回查的模型视图；未查到返回空 Map
     */
    public Map<String, Object> saveModel(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(43204, "模型名称不能为空");
        }
        String desc = JsonUtil.str(body, "desc", JsonUtil.str(body, "description", ""));
        String role = JsonUtil.str(body, "role", JsonUtil.str(body, "roleType", "备用"));
        String provider = JsonUtil.str(body, "provider");
        String endpoint = JsonUtil.str(body, "endpoint");
        String key = JsonUtil.str(body, "key");
        String temp = JsonUtil.str(body, "temp", "0.3");
        String ctx = JsonUtil.str(body, "ctx", "32K");
        if ("默认".equals(role)) {
            jdbc.update("UPDATE agent_model SET role_type = '备用' WHERE role_type = '默认'");
        }
        if (id > 0) {
            jdbc.update("UPDATE agent_model SET name=?, description=?, role_type=?, provider=?, " +
                            "api_key=IF(BINARY endpoint=BINARY ?, COALESCE(NULLIF(?, ''), api_key), ?), endpoint=?, temperature=?, context_len=? WHERE id=?",
                    name, desc, role, provider, endpoint, key, key, endpoint, temp, ctx, id);
        } else {
            jdbc.update("INSERT INTO agent_model (name, description, role_type, provider, endpoint, api_key, temperature, context_len, enabled) VALUES (?,?,?,?,?,?,?,?,1)",
                    name, desc, role, provider, endpoint, key, temp, ctx);
        }
        auditService.log(id > 0 ? "更新模型配置" : "接入模型", name, "成功", provider);
        return listModels().stream().filter(m -> name.equals(m.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除模型配置。
     * <p>
     * 按主键删除 {@code agent_model} 记录（不记录审计日志）。
     *
     * @param id 模型 ID
     */
    public void deleteModel(long id) {
        jdbc.update("DELETE FROM agent_model WHERE id = ?", id);
    }

    /**
     * 测试模型真实连通性。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>按 id 读取 {@code agent_model}（不存在抛 43205）；</li>
     *   <li>校验 Endpoint 非空、API Key 可用（非掩码/占位值），不满足时直接返回失败结果；</li>
     *   <li>组装载荷（name、provider、role、endpoint、apiKey、model=名称、trace_id）调用 ai-service
     *       {@code /api/ai/models/test}；</li>
     *   <li>解析响应：{@code code == 0 且 ok == true} 视为通过，读取 latencyMs；否则使用服务端 message 或默认失败文案；
     *       调用异常时捕获并返回失败消息；</li>
     *   <li>写入审计日志“测试模型连通性”，返回测试结果。</li>
     * </ol>
     * 只读数据库，不修改模型记录；外部调用 ai-service；副作用为写入审计日志。
     * 异常：{@link BusinessException}——43205（模型配置不存在）。
     *
     * @param id 模型 ID
     * @return 包含 ok、message、可能包含 latencyMs 的测试结果
     */
    public Map<String, Object> testModel(long id) {
        sandbox.requireCustomConnection();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agent_model WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(43205, "模型配置不存在");
        }
        Map<String, Object> m = rows.get(0);
        String endpoint = String.valueOf(m.get("endpoint") == null ? "" : m.get("endpoint"));
        String apiKey = m.get("api_key") == null ? "" : String.valueOf(m.get("api_key"));
        Map<String, Object> result = new LinkedHashMap<>();
        if (endpoint.isBlank()) {
            result.put("ok", false);
            result.put("message", "未配置 API Endpoint");
        } else if (!ModelConfigService.usableKey(apiKey)) {
            result.put("ok", false);
            result.put("message", "API Key 仍为演示占位值，请先编辑模型配置真实密钥");
        } else {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("name", m.get("name"));
            payload.put("provider", m.get("provider"));
            payload.put("role", m.get("role_type"));
            payload.put("endpoint", endpoint);
            payload.put("apiKey", apiKey);
            payload.put("model", m.get("name"));
            payload.put("trace_id", ContextUtil.traceId());
            try {
                JsonNode node = aiClient.postJsonRaw("/api/ai/models/test", payload);
                boolean ok = node.path("code").asInt(-1) == 0 && node.path("ok").asBoolean(false);
                result.put("ok", ok);
                result.put("latencyMs", node.path("latencyMs").asInt(0));
                result.put("message", ok
                        ? "模型「" + m.get("name") + "」真实连通性测试通过"
                        : node.path("message").asText("模型连通性测试失败"));
            } catch (Exception e) {
                result.put("ok", false);
                result.put("message", "模型连通性测试失败：" + e.getMessage());
            }
        }
        auditService.log("测试模型连通性", String.valueOf(m.get("name")), Boolean.TRUE.equals(result.get("ok")) ? "成功" : "失败", String.valueOf(result.get("message")));
        return result;
    }

    // ==================== 模型配置 ====================

    /**
     * 获取默认对话模型运行时配置（委托 {@link ModelConfigService#defaultConfig()}）。
     *
     * @return 默认模型运行时配置；无可用配置时返回 null
     */
    public Map<String, Object> defaultModelConfig() {
        return modelConfigService.defaultConfig();
    }

    /**
     * 获取全部可用模型配置集合（委托 {@link ModelConfigService#usableConfigs()}）。
     *
     * @return 模型名称 → 运行时配置 的 Map
     */
    public Map<String, Object> usableModelConfigs() {
        return modelConfigService.usableConfigs();
    }

    /**
     * 获取默认 Embedding 模型运行时配置（委托 {@link ModelConfigService#defaultEmbeddingConfig()}）。
     *
     * @return Embedding 运行时配置；无可用配置时返回 null
     */
    public Map<String, Object> defaultEmbeddingConfig() {
        return modelConfigService.defaultEmbeddingConfig();
    }

    // ==================== 业务智能体 ====================

    private static final String BIZ_AGENT_SQL = "SELECT a.*, d.name AS workflow_name " +
            "FROM biz_agent a LEFT JOIN wf_def d ON d.id = a.workflow_def_id";

    /**
     * 查询业务智能体列表。
     * <p>
     * 读取 {@code biz_agent} 按 id 升序，逐条通过 {@link #bizAgentMap} 转换为前端视图。
     * 只读操作，无副作用。
     *
     * @return 业务智能体列表
     */
    public List<Map<String, Object>> listBizAgents() {
        List<Map<String, Object>> rows = jdbc.queryForList(BIZ_AGENT_SQL + " ORDER BY a.id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            result.add(bizAgentMap(r));
        }
        return result;
    }

    /**
     * 将 {@code biz_agent} 数据行转换为前端视图。
     * <p>
     * 映射字段：id、name、category、desc、color、status、icon、systemPrompt、callCount、
     * tools（逗号分隔拆分为列表）、skills（列表）、mcpIds（长整型列表）、spaceIds（长整型列表）、
     * model、kbTopK（默认 5）、workflowDefId、workflowVersionId、workflowVersion、
     * agentKind（绑定 workflow_def_id 时为 "workflow"，否则为 "config"）。
     *
     * @param r {@code biz_agent} 查询结果行
     * @return 业务智能体视图 Map
     */
    private Map<String, Object> bizAgentMap(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("name", r.get("name"));
        m.put("category", r.get("category"));
        m.put("desc", r.get("description"));
        m.put("color", r.get("color"));
        m.put("status", r.get("status"));
        m.put("icon", r.get("icon"));
        m.put("systemPrompt", r.get("system_prompt"));
        m.put("callCount", r.get("call_count"));
        m.put("tools", splitList(r.get("tools")));
        m.put("skills", splitList(r.get("skills")));
        m.put("mcpIds", parseLongList(r.get("mcp_ids")));
        m.put("spaceIds", parseLongList(r.get("space_ids")));
        m.put("model", r.get("model") == null ? "" : r.get("model"));
        m.put("kbTopK", r.get("kb_top_k") == null ? 5 : r.get("kb_top_k"));
        Object workflowDefId = r.get("workflow_def_id");
        m.put("workflowDefId", workflowDefId);
        m.put("workflowName", JsonUtil.str(r, "workflow_name"));
        m.put("workflowVersionId", r.get("workflow_version_id"));
        m.put("workflowVersion", r.get("workflow_version") == null ? "" : r.get("workflow_version"));
        m.put("agentKind", workflowDefId == null ? "config" : "workflow");
        return m;
    }

    /** 不传工作流时保留原绑定。显式清空时解除绑定，版本号由后端从发布快照读取。 */
    @Transactional
    public Map<String, Object> saveBizAgent(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        boolean changeBinding = body.containsKey("workflowDefId");
        WorkflowService.Binding binding = null;
        if (changeBinding && body.get("workflowDefId") != null) {
            long defId = JsonUtil.lng(body, "workflowDefId", 0);
            Long versionId = body.get("workflowVersionId") == null ? null : JsonUtil.lng(body, "workflowVersionId", 0);
            if (defId <= 0 || (versionId != null && versionId <= 0)) {
                throw new BusinessException(43006, "请选择有效的已发布工作流");
            }
            // 始终先锁定义再锁智能体，顺序与发布和删除一致。
            binding = workflowService.bindingForSave(defId, versionId);
        } else if (body.get("workflowVersionId") != null) {
            throw new BusinessException(43006, "请同时选择工作流和版本");
        }
        if (id > 0) {
            List<String> names = jdbc.queryForList("SELECT name FROM biz_agent WHERE id = ? FOR UPDATE", String.class, id);
            if (names.isEmpty()) throw new BusinessException(43206, "业务智能体不存在");
            if (!name.equals(names.get(0))) workflowService.checkAgentName(name, id);
        } else {
            workflowService.checkAgentName(name, 0);
        }
        String category = JsonUtil.str(body, "category", "通用");
        String desc = JsonUtil.str(body, "desc", JsonUtil.str(body, "description", ""));
        String color = JsonUtil.str(body, "color", "#7C5CFC");
        String status = JsonUtil.str(body, "status", "运行中");
        String icon = JsonUtil.str(body, "icon", name.substring(0, name.offsetByCodePoints(0, 1)));
        String prompt = JsonUtil.str(body, "systemPrompt", JsonUtil.str(body, "prompt", ""));
        String tools = body.containsKey("tools") ? joinList(body.get("tools")) : null;
        String skills = body.containsKey("skills") ? joinList(body.get("skills")) : null;
        String mcpIds = body.containsKey("mcpIds") ? joinList(body.get("mcpIds")) : null;
        String spaceIds = body.containsKey("spaceIds") ? joinList(body.get("spaceIds")) : null;
        String model = body.containsKey("model") ? JsonUtil.str(body, "model") : null;
        Integer kbTopK = body.containsKey("kbTopK") ? JsonUtil.intVal(body, "kbTopK", 0) : null;
        if (kbTopK != null && kbTopK <= 0) {
            kbTopK = null;
        }
        if (id > 0) {
            jdbc.update("UPDATE biz_agent SET name=?, category=?, description=?, color=?, status=?, icon=?, system_prompt=?, " +
                            "tools=COALESCE(?, tools), skills=COALESCE(?, skills), mcp_ids=COALESCE(?, mcp_ids), " +
                            "space_ids=COALESCE(?, space_ids), model=COALESCE(?, model), kb_top_k=COALESCE(?, kb_top_k) WHERE id=?",
                    name, category, desc, color, status, icon, prompt, tools, skills, mcpIds, spaceIds, model, kbTopK, id);
        } else {
            KeyHolder keys = new GeneratedKeyHolder();
            Integer finalTopK = kbTopK;
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO biz_agent (name, category, description, color, status, icon, system_prompt, tools, skills, " +
                        "mcp_ids, space_ids, model, kb_top_k) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, name);
                ps.setString(2, category);
                ps.setString(3, desc);
                ps.setString(4, color);
                ps.setString(5, status);
                ps.setString(6, icon);
                ps.setString(7, prompt);
                ps.setString(8, tools);
                ps.setString(9, skills);
                ps.setString(10, mcpIds);
                ps.setString(11, spaceIds);
                ps.setString(12, model);
                ps.setObject(13, finalTopK);
                return ps;
            }, keys);
            if (keys.getKey() == null) throw new BusinessException(43206, "未获取智能体编号");
            id = keys.getKey().longValue();
        }
        if (changeBinding) {
            jdbc.update("UPDATE biz_agent SET workflow_def_id=?, workflow_version_id=?, workflow_version=? WHERE id=?",
                    binding == null ? null : binding.defId(), binding == null ? null : binding.versionId(),
                    binding == null ? null : binding.version(), id);
            auditService.log("智能体引用工作流", name, "成功", binding == null
                    ? "已解除引用" : "工作流 " + binding.defId() + " · " + binding.version());
        }
        return bizAgentMap(jdbc.queryForMap(BIZ_AGENT_SQL + " WHERE a.id = ?", id));
    }

    /**
     * 删除业务智能体。
     * <p>
     * 按主键删除 {@code biz_agent} 记录（不记录审计日志）。
     *
     * @param id 智能体 ID
     */
    public void deleteBizAgent(long id) {
        jdbc.update("DELETE FROM biz_agent WHERE id = ?", id);
    }

    // ==================== 会话与消息持久化 ====================

    /**
     * 查询当前租户、当前用户的智能体会话列表（最多 100 条）。
     * <p>
     * 按 agentType（可选）与 agentId（可选，大于 0 时）过滤；关联统计每个会话的消息数（msg_count）
     * 与最后一条消息内容（last_content），按 updated_at/id 倒序返回；每条通过 {@link #sessionMap} 转换，
     * lastMessage 截断到 80 字符。
     * 只读操作，无副作用。
     *
     * @param agentType 智能体类型过滤（如 biz/app/workflow），空白表示不过滤
     * @param agentId   智能体 ID 过滤，null 或 ≤0 表示不过滤
     * @return 会话列表
     */
    public List<Map<String, Object>> listSessions(String agentType, Long agentId) {
        StringBuilder sql = new StringBuilder(
                "SELECT s.*, (SELECT COUNT(*) FROM agent_message m WHERE m.session_id = s.id) AS msg_count, " +
                        "(SELECT content FROM agent_message m WHERE m.session_id = s.id ORDER BY m.id DESC LIMIT 1) AS last_content " +
                        "FROM agent_session s WHERE s.tenant_id = ? AND s.user_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(ContextUtil.tenantId());
        args.add(ContextUtil.userId());
        if (agentType != null && !agentType.isBlank()) {
            sql.append(" AND s.agent_type = ?");
            args.add(agentType);
        }
        if (agentId != null && agentId > 0) {
            sql.append(" AND s.agent_id = ?");
            args.add(agentId);
        }
        sql.append(" ORDER BY s.updated_at DESC, s.id DESC LIMIT 100");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            result.add(sessionMap(r));
        }
        return result;
    }

    /**
     * 将 {@code agent_session} 数据行转换为前端视图。
     * <p>
     * 映射字段：id、agentType、agentId、title、model、messageCount（优先 msg_count，其次 message_count）、
     * lastMessage（last_content 超过 80 字符时截断并追加 "..."）、createdAt、updatedAt。
     *
     * @param r 会话查询结果行
     * @return 会话视图 Map
     */
    private Map<String, Object> sessionMap(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("agentType", r.get("agent_type"));
        m.put("agentId", r.get("agent_id"));
        m.put("title", r.get("title"));
        m.put("model", r.get("model"));
        m.put("messageCount", r.get("msg_count") == null ? r.get("message_count") : r.get("msg_count"));
        String last = r.get("last_content") == null ? "" : String.valueOf(r.get("last_content"));
        m.put("lastMessage", last.length() > 80 ? last.substring(0, 80) + "..." : last);
        m.put("createdAt", r.get("created_at"));
        m.put("updatedAt", r.get("updated_at"));
        return m;
    }

    /**
     * 创建新的智能体会话。
     * <p>
     * 读取 agentType（默认 biz）、agentId、title（默认“新会话”）、model 与 config（序列化为 JSON）；
     * 调用 {@link #insertSession} 插入 {@code agent_session}，再按主键回查并返回会话视图。
     * 副作用：写入 {@code agent_session}。
     *
     * @param body 会话创建请求体
     * @return 新建会话视图；回查失败返回空 Map
     */
    public Map<String, Object> createSession(Map<String, Object> body) {
        String agentType = JsonUtil.str(body, "agentType", "biz");
        long agentId = JsonUtil.lng(body, "agentId", 0);
        String title = JsonUtil.str(body, "title", "新会话");
        String model = sandbox.managedQa() ? PublicSandbox.MANAGED_MODEL : JsonUtil.str(body, "model");
        Object config = sandbox.managedQa() ? sandbox.managedInputs(JsonUtil.asMap(body.get("config"))) : body.get("config");
        String configJson = config == null ? null : JsonUtil.toJson(config);
        long id = insertSession(agentType, agentId, title, model, configJson);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.*, 0 AS msg_count, '' AS last_content FROM agent_session s WHERE s.id = ?", id);
        return rows.isEmpty() ? new LinkedHashMap<>() : sessionMap(rows.get(0));
    }

    /**
     * 插入一条智能体会话记录。
     * <p>
     * 写入 agent_type（空白时默认 biz）、agent_id、title（空白时默认“新会话”）、当前用户 ID、当前租户 ID、
     * model（null 转空串）与 config_json；返回自增主键。
     * 副作用：写入 {@code agent_session}。
     *
     * @param agentType  智能体类型
     * @param agentId    智能体 ID
     * @param title      会话标题
     * @param model      使用的模型名
     * @param configJson 运行时配置 JSON
     * @return 新会话自增 ID；获取失败返回 0
     */
    private long insertSession(String agentType, long agentId, String title, String model, String configJson) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO agent_session (agent_type, agent_id, title, user_id, tenant_id, model, config_json) VALUES (?,?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, agentType == null || agentType.isBlank() ? "biz" : agentType);
            ps.setLong(2, agentId);
            ps.setString(3, title == null || title.isBlank() ? "新会话" : title);
            ps.setString(4, ContextUtil.userId());
            ps.setString(5, ContextUtil.tenantId());
            ps.setString(6, model == null ? "" : model);
            ps.setString(7, configJson);
            return ps;
        }, kh);
        return kh.getKey() == null ? 0 : kh.getKey().longValue();
    }

    /**
     * 重命名会话。
     * <p>
     * 校验标题非空；仅允许修改当前租户、当前用户拥有的会话（WHERE 带 tenant_id 与 user_id），
     * 标题截断至 200 字符；更新影响行数为 0 时视为会话不存在。
     * 副作用：更新 {@code agent_session.title}。
     * 异常：{@link BusinessException}——43209（标题为空）、43208（会话不存在）。
     *
     * @param id   会话 ID
     * @param body 请求体，包含 {@code title}
     * @return 重命名后的会话视图；回查失败返回空 Map
     */
    public Map<String, Object> renameSession(long id, Map<String, Object> body) {
        String title = JsonUtil.str(body, "title");
        if (title.isEmpty()) {
            throw new BusinessException(43209, "会话标题不能为空");
        }
        int updated = jdbc.update("UPDATE agent_session SET title = ? WHERE id = ? AND tenant_id = ? AND user_id = ?",
                title.length() > 200 ? title.substring(0, 200) : title, id, ContextUtil.tenantId(), ContextUtil.userId());
        if (updated == 0) {
            throw new BusinessException(43208, "会话不存在");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agent_session WHERE id = ?", id);
        return rows.isEmpty() ? new LinkedHashMap<>() : sessionMap(rows.get(0));
    }

    /**
     * 删除会话及其关联数据。
     * <p>
     * 先校验会话归属当前租户与当前用户（不存在抛 43208）；随后依次删除该会话的工具调用记录
     * （{@code agent_tool_call}）、技能命中记录（{@code agent_skill_hit}）、消息（{@code agent_message}）
     * 以及会话本身（{@code agent_session}）。本方法不记录审计日志。
     * 异常：{@link BusinessException}——43208（会话不存在）。
     *
     * @param id 会话 ID
     */
    public void deleteSession(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id FROM agent_session WHERE id = ? AND tenant_id = ? AND user_id = ?",
                id, ContextUtil.tenantId(), ContextUtil.userId());
        if (rows.isEmpty()) {
            throw new BusinessException(43208, "会话不存在");
        }
        jdbc.update("DELETE FROM agent_tool_call WHERE session_id = ?", id);
        jdbc.update("DELETE FROM agent_skill_hit WHERE session_id = ?", id);
        jdbc.update("DELETE FROM agent_message WHERE session_id = ?", id);
        jdbc.update("DELETE FROM agent_session WHERE id = ?", id);
    }

    /**
     * 查询指定会话的详情与全部历史消息。
     * <p>
     * 先校验会话归属当前租户与当前用户（不存在抛 43208）；读取 {@code agent_message} 按 id 升序，
     * 每条消息解析 tool_calls_json（工具调用列表）与 skills_json（技能命中列表），并返回 content、model、
     * traceId、error、createdAt；最终返回 {@code session} 与 {@code messages}。
     * 只读操作，无副作用。
     * 异常：{@link BusinessException}——43208（会话不存在）。
     *
     * @param sessionId 会话 ID
     * @return 包含 session 与 messages 的结果 Map
     */
    public Map<String, Object> getSessionMessages(long sessionId) {
        List<Map<String, Object>> sessions = jdbc.queryForList(
                "SELECT * FROM agent_session WHERE id = ? AND tenant_id = ? AND user_id = ?",
                sessionId, ContextUtil.tenantId(), ContextUtil.userId());
        if (sessions.isEmpty()) {
            throw new BusinessException(43208, "会话不存在");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM agent_message WHERE session_id = ? ORDER BY id ASC", sessionId);
        List<Map<String, Object>> messages = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("sessionId", r.get("session_id"));
            m.put("role", r.get("role"));
            m.put("content", r.get("content") == null ? "" : r.get("content"));
            m.put("reasoning", r.get("reasoning") == null ? "" : r.get("reasoning"));
            m.put("workflowVersionId", r.get("workflow_version_id"));
            m.put("toolCalls", JsonUtil.parseMapList(String.valueOf(r.get("tool_calls_json") == null ? "" : r.get("tool_calls_json"))));
            m.put("skills", JsonUtil.parseMapList(String.valueOf(r.get("skills_json") == null ? "" : r.get("skills_json"))));
            m.put("model", r.get("model"));
            m.put("traceId", r.get("trace_id"));
            m.put("error", r.get("error_msg") == null ? "" : r.get("error_msg"));
            m.put("createdAt", r.get("created_at"));
            messages.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("session", sessionMap(sessions.get(0)));
        result.put("messages", messages);
        return result;
    }

    /**
     * 插入一条智能体消息记录。
     * <p>
     * 写入 session_id、role、content、tool_calls_json、skills_json、model、trace_id、
     * error_msg（截断至 1000 字符），并返回自增主键。
     * 副作用：写入 {@code agent_message}。
     *
     * @param sessionId      会话 ID
     * @param role           角色（user/assistant）
     * @param content        消息内容
     * @param toolCallsJson  工具调用 JSON（可为 null）
     * @param skillsJson     技能命中 JSON（可为 null）
     * @param model          模型名
     * @param traceId        链路追踪 ID
     * @param error          错误信息（可为 null，截断至 1000 字符）
     * @return 新消息自增 ID；获取失败返回 0
     */
    private long insertMessage(long sessionId, String role, String content, String toolCallsJson, String skillsJson,
                               String model, String traceId, String error, Long workflowVersionId) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO agent_message (session_id, role, content, tool_calls_json, skills_json, model, trace_id, error_msg, workflow_version_id) VALUES (?,?,?,?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, sessionId);
            ps.setString(2, role);
            ps.setString(3, content);
            ps.setString(4, toolCallsJson);
            ps.setString(5, skillsJson);
            ps.setString(6, model == null ? "" : model);
            ps.setString(7, traceId == null ? "" : traceId);
            ps.setString(8, truncate(error, 1000));
            ps.setObject(9, workflowVersionId);
            return ps;
        }, kh);
        return kh.getKey() == null ? 0 : kh.getKey().longValue();
    }

    /**
     * 更新已持久化的 assistant 消息（用于流式结束后回填最终内容、工具调用、技能命中与错误信息）。
     * <p>
     * toolCalls/skills 为空或 null 时对应 JSON 字段写 null；error 截断至 1000 字符；
     * content/model/traceId 为 null 时转为空串。
     * 副作用：更新 {@code agent_message}。
     *
     * @param id        消息 ID
     * @param content   最终回答内容
     * @param reasoning 模型思考过程（可为 null/空串）
     * @param toolCalls 工具调用汇总列表
     * @param skills    技能命中汇总列表
     * @param model     模型名
     * @param traceId   链路追踪 ID
     * @param error     错误信息（正常为空串）
     */
    private void updateAssistantMessage(long id, String content, String reasoning, List<Map<String, Object>> toolCalls,
                                        List<Map<String, Object>> skills, String model, String traceId, String error) {
        String toolsJson = toolCalls == null || toolCalls.isEmpty() ? null : JsonUtil.toJson(toolCalls);
        String skillsJson = skills == null || skills.isEmpty() ? null : JsonUtil.toJson(skills);
        jdbc.update("UPDATE agent_message SET content=?, reasoning=?, tool_calls_json=?, skills_json=?, model=?, trace_id=?, error_msg=? WHERE id=?",
                content == null ? "" : content, reasoning == null ? "" : reasoning, toolsJson, skillsJson, model == null ? "" : model,
                traceId == null ? "" : traceId, truncate(error, 1000), id);
    }

    /**
     * 处理 SSE 的 {@code tool} 事件：持久化工具调用记录并更新本次回答的工具调用汇总。
     * <p>
     * 处理逻辑：
     * <ul>
     *   <li>从事件对象提取 callId（id 或 name）、name、displayName、toolType（默认 builtin）、server、status（默认 running）、
     *       arguments、result、error、elapsed_ms；</li>
     *   <li>按 callId 判断是否为首次出现：首次则向 {@code agent_tool_call} 插入一条记录（携带 session/message/agent 信息、
     *       工具调用 ID、参数与结果 JSON、状态、耗时、错误、traceId）并缓存自增 ID；非首次则更新该记录的
     *       status/result_json/elapsed_ms/error_msg（覆盖同一调用的后续状态）；</li>
     *   <li>构造工具调用摘要项，按 callId 在 {@code toolSummary} 中新增或原位替换（{@code indexMap} 记录下标）。</li>
     * </ul>
     * 副作用：写入/更新 {@code agent_tool_call}。异常由调用方捕获。
     *
     * @param obj          解析后的工具事件对象
     * @param rawData      原始事件数据（原样返回透传）
     * @param sessionId    会话 ID
     * @param messageId    关联 assistant 消息 ID
     * @param agentType    智能体类型
     * @param agentId      智能体 ID
     * @param toolDbIds    callId → {@code agent_tool_call} 主键 的缓存
     * @param toolSummary  本次回答的工具调用汇总列表
     * @param indexMap     callId → toolSummary 下标 的索引
     * @return 原样返回 rawData（供 SSE 透传）
     */
    private String handleToolEvent(Map<String, Object> obj, String rawData, long sessionId, long messageId,
                                   String agentType, long agentId, Map<String, Long> toolDbIds,
                                   List<Map<String, Object>> toolSummary, Map<String, Integer> indexMap) {
        String callId = JsonUtil.str(obj, "id", JsonUtil.str(obj, "name", "tool"));
        String name = JsonUtil.str(obj, "name", "tool");
        String displayName = JsonUtil.str(obj, "displayName", name);
        String toolType = JsonUtil.str(obj, "toolType", "builtin");
        String server = JsonUtil.str(obj, "server", "");
        String status = JsonUtil.str(obj, "status", "running");
        if (sandbox.managedQa() && "kb_search".equals(name) && "completed".equals(status)) {
            enrichDocumentNames(obj);
            rawData = JsonUtil.toJson(obj);
        }
        String argsJson = JsonUtil.toJson(obj.get("arguments"));
        String resultJson = JsonUtil.toJson(obj.get("result"));
        String error = JsonUtil.str(obj, "error", "");
        int elapsed = JsonUtil.intVal(obj, "elapsed_ms", 0);
        Long dbId = toolDbIds.get(callId);
        if (dbId == null) {
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO agent_tool_call (session_id, message_id, agent_type, agent_id, tool_call_id, tool_name, display_name, tool_type, server_name, arguments_json, result_json, status, elapsed_ms, error_msg, trace_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setLong(1, sessionId);
                ps.setLong(2, messageId);
                ps.setString(3, agentType);
                ps.setLong(4, agentId);
                ps.setString(5, callId);
                ps.setString(6, name);
                ps.setString(7, displayName);
                ps.setString(8, toolType);
                ps.setString(9, server);
                ps.setString(10, argsJson);
                ps.setString(11, resultJson);
                ps.setString(12, status);
                ps.setInt(13, elapsed);
                ps.setString(14, truncate(error, 1000));
                ps.setString(15, ContextUtil.traceId());
                return ps;
            }, kh);
            if (kh.getKey() != null) {
                dbId = kh.getKey().longValue();
                toolDbIds.put(callId, dbId);
            }
        } else {
            jdbc.update("UPDATE agent_tool_call SET status=?, result_json=?, elapsed_ms=?, error_msg=? WHERE id=?",
                    status, resultJson, elapsed, truncate(error, 1000), dbId);
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", callId);
        item.put("name", name);
        item.put("displayName", displayName);
        item.put("toolType", toolType);
        item.put("server", server);
        item.put("status", status);
        item.put("arguments", obj.get("arguments"));
        item.put("result", obj.get("result"));
        item.put("elapsedMs", elapsed);
        item.put("error", error);
        Integer idx = indexMap.get(callId);
        if (idx == null) {
            indexMap.put(callId, toolSummary.size());
            toolSummary.add(item);
        } else if (idx >= 0 && idx < toolSummary.size()) {
            toolSummary.set(idx, item);
        }
        return rawData;
    }

    /** 一次查询补齐当前租户的引用名称，同步用于 SSE、工具明细及会话回放。 */
    private void enrichDocumentNames(Map<String, Object> event) {
        Map<String, Object> result = JsonUtil.asMap(event.get("result"));
        List<Map<String, Object>> hits = JsonUtil.listOfMaps(result.get("hits"));
        List<Long> ids = hits.stream().map(h -> JsonUtil.lng(h, "docId", 0)).filter(id -> id > 0).distinct().toList();
        if (ids.isEmpty()) return;
        List<Object> args = new ArrayList<>();
        args.add(ContextUtil.tenantId());
        args.addAll(ids);
        String params = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Map<String, Object>> docs = jdbc.queryForList(
                "SELECT d.id, d.name FROM kb_doc d JOIN kb_space s ON d.space_id = s.id " +
                        "WHERE s.tenant_id = ? AND d.id IN (" + params + ")", args.toArray());
        Map<Long, String> names = new LinkedHashMap<>();
        for (Map<String, Object> doc : docs) names.put(JsonUtil.lng(doc, "id", 0), JsonUtil.str(doc, "name"));
        for (Map<String, Object> hit : hits) {
            String name = names.get(JsonUtil.lng(hit, "docId", 0));
            if (name != null) hit.put("docName", name);
        }
        result.put("hits", hits);
        event.put("result", result);
    }

    // ==================== 智能体对话 ====================

    /**
     * 智能体流式对话（SSE）：加载智能体配置、组装运行时载荷、调用 ai-service 并持久化会话与消息。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>校验问题非空；解析 agentType（默认 biz）、agentId、agentName、systemPrompt；</li>
     *   <li>合并运行时配置 {@code runtimeConfig}：先取请求体 {@code config} 对象，再用顶层字段
     *       （spaceIds/tools/skills/mcpIds/model/topK/kbTopK）覆盖；</li>
     *   <li>若为业务智能体（biz 且 agentId&gt;0），从 {@code biz_agent} 加载：名称、系统提示词（请求未提供时）、
     *       tools/skills/mcpIds/spaceIds/model/kbTopK（运行时配置未提供时使用智能体配置），
     *       并读取绑定的 workflow_def_id/workflow_version_id（决定是否走编排型对话），同时调用次数 +1；</li>
     *   <li>加载启用的工具（{@code agent_tool}）与 Skill（{@code agent_skill}），按选择器（名称或 ID）过滤；</li>
     *   <li>解析知识空间 ID 列表，为空时默认当前租户全部 {@code kb_space}；</li>
     *   <li>按 mcpIds 加载 MCP 服务配置（含 transport/endpoint/auth_type/secret/tools）；</li>
     *   <li>规范化模型名（“默认/default”转为空串）、解析 kbTopK（默认 5），并通过 {@link ModelConfigService}
     *       解析 {@code model_config}、{@code model_configs}、{@code embedding_config}；</li>
     *   <li>若绑定工作流：通过 {@link WorkflowService#getConversationDefinition} 加载图定义并校验，不通过抛 43001；</li>
     *   <li>会话处理：无 sessionId 则新建会话（标题取问题前 30 字符）；有 sessionId 则校验归属当前租户/用户并刷新更新时间；</li>
     *   <li>历史消息：已有会话从 {@code agent_message} 读取最近 12 条 user/assistant 非空消息；新会话则取请求体
     *       {@code history} 最近 10 条；</li>
     *   <li>写入用户消息与占位的 assistant 消息，记录自增消息 ID；</li>
     *   <li>若为编排型智能体（存在 workflowDefinition），转入 {@link #chatWorkflowStream} 并返回；</li>
     *   <li>否则组装普通对话载荷（agent_name/agent_id/session_id/question/system_prompt/history/tools/skills/
     *       space_ids/mcp_servers/model/model_config/model_configs/embedding_config/kb_top_k/tenant_id/trace_id），
     *       调用 ai-service {@code /api/ai/agent/chat} SSE 接口；</li>
     *   <li>SSE 事件回调：
     *     <ul>
     *       <li>{@code start}：回填 sessionId/agentId/agentType/messageId；</li>
     *       <li>{@code delta}：累积回答内容并原样透传；</li>
     *       <li>{@code skill}：汇总技能命中并写入 {@code agent_skill_hit}；</li>
     *       <li>{@code tool}：委托 {@link #handleToolEvent} 持久化 {@code agent_tool_call} 并更新工具汇总；</li>
     *       <li>{@code end}：回填最终内容/工具调用/技能命中到 assistant 消息，标记结束，返回带会话与消息标识的事件；</li>
     *       <li>{@code error}：将错误信息回填到 assistant 消息，标记错误并返回；</li>
     *       <li>其他事件原样透传。</li>
     *     </ul>
     *   </li>
     *   <li>流结束后若既未收到 end 也未收到 error，用已累积内容兜底更新 assistant 消息；刷新会话更新时间并写入审计日志“智能体对话”。</li>
     * </ol>
     * 副作用：更新 {@code biz_agent.call_count}；写入/更新 {@code agent_session}、{@code agent_message}、
     * {@code agent_tool_call}、{@code agent_skill_hit}、{@code audit_log}；编排型还会写入 {@code wf_run} 等；
     * 外部调用 ai-service SSE 接口。
     * 异常：{@link BusinessException}——43207（问题为空）、43208（会话不存在）、43001（编排图校验失败）。
     *
     * @param body 对话请求体（question、agentType、agentId、sessionId、config、history 等）
     * @param out  SSE 输出流
     */
    public void chatStream(Map<String, Object> body, OutputStream out) {
        String question = JsonUtil.str(body, "question");
        if (question.isEmpty()) {
            throw new BusinessException(43207, "请输入问题");
        }
        String agentType = JsonUtil.str(body, "agentType", "biz");
        long agentId = JsonUtil.lng(body, "agentId", 0);
        String agentName = JsonUtil.str(body, "agentName", "业务智能体");
        boolean managed = sandbox.managedQa();
        String systemPrompt = JsonUtil.str(body, "systemPrompt");
        Long workflowDefId = null;
        Long workflowVersionId = null;
        Map<String, Object> workflowDefinition = null;
        // 应用绑定能力（由 AppService 根据 app_def.config_json 在服务端注入，外部请求体同名字段会被覆盖）：
        // 1) boundAgentId：应用绑定业务智能体，复用该智能体配置与实际发布的工作流绑定，但会话仍归属应用；
        // 2) boundWorkflowDefId/boundWorkflowVersionId：应用直接绑定已发布工作流版本执行编排。
        // 仅当 agentType=app 时才读取这些字段，避免普通 /api/agent/chat 请求越权指定绑定目标。
        long boundAgentId = "app".equals(agentType) ? Math.max(JsonUtil.lng(body, "boundAgentId", 0), 0) : 0L;
        long directWorkflowDefId = 0L;
        Long directWorkflowVersionId = null;
        if ("app".equals(agentType)) {
            directWorkflowDefId = Math.max(JsonUtil.lng(body, "boundWorkflowDefId", 0), 0L);
            long version = JsonUtil.lng(body, "boundWorkflowVersionId", 0);
            if (version > 0) {
                directWorkflowVersionId = version;
            }
        }
        // boundAgentMode=true 表示应用绑定了业务智能体：运行时配置与提示词以被绑定智能体为准，
        // 并禁止请求体顶层选择器字段覆盖，保证“应用只做入口、能力来自智能体”。
        boolean boundAgentMode = boundAgentId > 0;
        // 运行时配置：以 config 对象为底，再用顶层选择器字段覆盖
        Map<String, Object> runtimeConfig = new LinkedHashMap<>();
        if (body.get("config") instanceof Map<?, ?> && !(managed && "biz".equals(agentType) && agentId > 0) && !boundAgentMode) {
            runtimeConfig.putAll(sandbox.managedInputs(JsonUtil.asMap(body.get("config"))));
        }
        for (String key : List.of("spaceIds", "tools", "skills", "mcpIds", "model", "topK", "kbTopK")) {
            if (body.containsKey(key) && !(managed && agentId > 0) && !boundAgentMode) {
                runtimeConfig.put(key, body.get(key));
            }
        }

        // 业务智能体配置加载：agentType=biz 时加载自身；应用绑定业务智能体时（boundAgentMode）加载被绑定智能体。
        // 两者的区别：绑定模式下保留应用 agentType/agentId 作为会话归属，同时强制使用被绑定智能体的提示词与运行时配置。
        long loadedBizAgentId = "biz".equals(agentType) && agentId > 0 ? agentId : boundAgentId;
        if (loadedBizAgentId > 0) {
            // SSE 异步执行前智能体可能已经下线或删除，门户请求不允许回退为无绑定的通用对话。
            boolean energy = OpenAgentService.energyClient();
            String agentSql = energy ? "SELECT a.* FROM biz_agent a WHERE a.id = ? AND " + OpenAgentService.AVAILABLE_AGENT
                    : "SELECT * FROM biz_agent WHERE id = ?";
            List<Map<String, Object>> rows = jdbc.queryForList(agentSql, loadedBizAgentId);
            if (rows.isEmpty() && (managed || boundAgentMode || energy)) {
                // 托管模式或应用绑定模式下，业务智能体不存在必须显式报错，不能静默退回应用配置
                throw new BusinessException(43206, boundAgentMode ? "应用绑定的业务智能体不存在或已被删除" : "业务智能体不存在");
            }
            if (!rows.isEmpty()) {
                Map<String, Object> agent = rows.get(0);
                if ("停用".equals(agent.get("status"))) throw new BusinessException(43206, "该智能体已停用");
                // 直接对话业务智能体时展示智能体名称；应用绑定场景保留应用名称作为会话归属展示
                if (!boundAgentMode) {
                    agentName = String.valueOf(agent.get("name"));
                }
                // 绑定模式下始终使用被绑定智能体的系统提示词；直接对话模式保持原有托管/空值补全逻辑
                if (boundAgentMode || managed || systemPrompt.isEmpty()) {
                    systemPrompt = String.valueOf(agent.get("system_prompt") == null ? "" : agent.get("system_prompt"));
                }
                // 绑定模式下强制使用业务智能体的工具/Skill/MCP/知识空间/模型/TopK 配置（覆盖应用 config）
                if (boundAgentMode || !runtimeConfig.containsKey("tools")) {
                    runtimeConfig.put("tools", agent.get("tools"));
                }
                if (boundAgentMode || !runtimeConfig.containsKey("skills")) {
                    runtimeConfig.put("skills", agent.get("skills"));
                }
                if (boundAgentMode || !runtimeConfig.containsKey("mcpIds")) {
                    runtimeConfig.put("mcpIds", agent.get("mcp_ids"));
                }
                if (boundAgentMode || !runtimeConfig.containsKey("spaceIds")) {
                    runtimeConfig.put("spaceIds", agent.get("space_ids"));
                }
                if (boundAgentMode || !runtimeConfig.containsKey("model")) {
                    runtimeConfig.put("model", agent.get("model"));
                }
                if (boundAgentMode || !runtimeConfig.containsKey("kbTopK")) {
                    runtimeConfig.put("kbTopK", agent.get("kb_top_k"));
                }
                // 绑定工作流定义/版本：决定本次对话是否走编排执行
                if (agent.get("workflow_def_id") instanceof Number) {
                    workflowDefId = ((Number) agent.get("workflow_def_id")).longValue();
                }
                if (agent.get("workflow_version_id") instanceof Number) {
                    workflowVersionId = ((Number) agent.get("workflow_version_id")).longValue();
                }
                // 智能体调用次数 +1（直接对话记自身；应用绑定记被绑定的业务智能体）
                jdbc.update("UPDATE biz_agent SET call_count = call_count + 1 WHERE id = ?", loadedBizAgentId);
            }
        }
        // 应用直接绑定工作流版本（且未绑定业务智能体）：跳过业务智能体加载，按指定发布版本执行编排
        if (!boundAgentMode && workflowDefId == null && directWorkflowDefId > 0) {
            workflowDefId = directWorkflowDefId;
            workflowVersionId = directWorkflowVersionId;
        }

        // 工具
        List<Map<String, Object>> allTools = jdbc.queryForList("SELECT * FROM agent_tool WHERE enabled = 1 ORDER BY id");
        List<Map<String, Object>> selectedTools = filterBySelector(allTools, runtimeConfig.get("tools"), "name");
        List<Map<String, Object>> toolPayload = new ArrayList<>();
        for (Map<String, Object> r : selectedTools) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("cat", r.get("category"));
            m.put("desc", r.get("description"));
            m.put("conn", sandbox.enabled() ? "" : r.get("connection"));
            m.put("perms", r.get("permission"));
            m.put("limit", r.get("quota"));
            // P1-01/T10：工具类型与 HTTP 工具配置透传给 ai-service；
            // 沙箱模式（公开演示）下抹掉地址、请求头、请求体与鉴权值，避免敏感信息进入模型上下文
            String toolType = textOr(r.get("tool_type"), "BUILTIN");
            m.put("toolType", toolType);
            m.put("method", textOr(r.get("http_method"), "GET"));
            Object timeout = r.get("timeout_ms");
            m.put("timeoutMs", timeout instanceof Number ? ((Number) timeout).intValue() : 10000);
            m.put("endpoint", sandbox.enabled() ? "" : textOr(r.get("endpoint_url"), ""));
            m.put("headers", sandbox.enabled() ? "" : textOr(r.get("headers_json"), ""));
            m.put("bodyTemplate", sandbox.enabled() ? "" : textOr(r.get("body_template"), ""));
            m.put("paramsSchema", textOr(r.get("params_schema"), ""));
            m.put("authType", sandbox.enabled() ? "none" : textOr(r.get("auth_type"), "none"));
            m.put("authValue", sandbox.enabled() ? "" : textOr(r.get("auth_value"), ""));
            toolPayload.add(m);
        }

        // Skills
        List<Map<String, Object>> allSkills = jdbc.queryForList("SELECT * FROM agent_skill WHERE enabled = 1 ORDER BY id");
        List<Map<String, Object>> selectedSkills = filterBySelector(allSkills, runtimeConfig.get("skills"), "name");
        List<Map<String, Object>> skillPayload = new ArrayList<>();
        for (Map<String, Object> r : selectedSkills) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("desc", r.get("description"));
            m.put("trigger", r.get("trigger_cond"));
            m.put("prompt", r.get("prompt"));
            m.put("tools", r.get("tools"));
            m.put("enabled", ((Number) r.get("enabled")).intValue() == 1);
            // Phase 2：透传优先级与 Skill 级最低命中分给 ai-service 匹配器
            Object priority = r.get("priority");
            m.put("priority", priority instanceof Number ? ((Number) priority).intValue() : 0);
            Object minScore = r.get("min_score");
            m.put("min_score", minScore instanceof Number ? ((Number) minScore).doubleValue() : null);
            skillPayload.add(m);
        }

        // 知识空间：未指定时默认使用当前租户的全部知识空间
        List<Long> spaceIds = parseLongList(runtimeConfig.get("spaceIds"));
        if (spaceIds.isEmpty()) {
            spaceIds = jdbc.queryForList("SELECT id FROM kb_space WHERE tenant_id = ? ORDER BY id", Long.class, ContextUtil.tenantId());
        }

        // MCP 服务
        List<Long> mcpIds = sandbox.enabled() ? List.of() : parseLongList(runtimeConfig.get("mcpIds"));
        List<Map<String, Object>> mcpPayload = new ArrayList<>();
        for (Long mcpId : mcpIds) {
            List<Map<String, Object>> mcpRows = jdbc.queryForList("SELECT * FROM agent_mcp WHERE id = ?", mcpId);
            if (mcpRows.isEmpty()) {
                continue;
            }
            Map<String, Object> r = mcpRows.get(0);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("transport", r.get("transport"));
            m.put("endpoint", r.get("endpoint"));
            m.put("auth_type", r.get("auth_type"));
            m.put("secret", r.get("secret") == null ? "" : r.get("secret"));
            m.put("tools", r.get("tools"));
            mcpPayload.add(m);
        }

        // 模型名规范化：默认/default 视为空，走默认模型解析
        if (managed) {
            runtimeConfig.put("model", PublicSandbox.MANAGED_MODEL);
            runtimeConfig.remove("mcpIds");
        }
        String model = JsonUtil.str(runtimeConfig, "model");
        if ("默认".equals(model) || "default".equalsIgnoreCase(model)) {
            model = "";
        }
        // 知识库召回 TopK：优先 kbTopK，其次 topK，默认 5；非法值回退 5
        int kbTopK = JsonUtil.intVal(runtimeConfig, "kbTopK", JsonUtil.intVal(runtimeConfig, "topK", 5));
        if (kbTopK <= 0) {
            kbTopK = 5;
        }
        // 解析模型配置：所选模型（或默认）配置、全部可用模型集合、默认 Embedding 配置
        Map<String, Object> selectedModelConfig = sandbox.enabled() ? null : modelConfigService.resolveForAgent(model);
        Map<String, Object> modelConfigs = sandbox.enabled() ? Map.of() : modelConfigService.usableConfigs();
        Map<String, Object> embeddingConfig = sandbox.enabled() ? null : modelConfigService.defaultEmbeddingConfig();

        // 工作流编排智能体：加载绑定的发布版本图定义并校验
        if (workflowDefId != null && workflowDefId > 0) {
            workflowDefinition = workflowService.getConversationDefinition(workflowDefId, workflowVersionId);
            Map<String, Object> validation = workflowService.validateGraph(workflowDefinition);
            if (!Boolean.TRUE.equals(validation.get("valid"))) {
                @SuppressWarnings("unchecked")
                List<String> errors = (List<String>) validation.get("errors");
                throw new BusinessException(43001, "编排图定义校验失败：" + String.join("；", errors));
            }
        }

        // 会话：无 sessionId 新建，否则校验归属当前租户/用户并刷新更新时间
        long sessionId = JsonUtil.lng(body, "sessionId", 0);
        boolean newSession = sessionId <= 0;
        if (newSession) {
            String title = question.length() > 30 ? question.substring(0, 30) : question;
            sessionId = insertSession(agentType, agentId, title, model, JsonUtil.toJson(runtimeConfig));
        } else {
            List<Map<String, Object>> sessionRows = jdbc.queryForList(
                    "SELECT id FROM agent_session WHERE id = ? AND tenant_id = ? AND user_id = ? AND agent_type = ? AND agent_id = ?",
                    sessionId, ContextUtil.tenantId(), ContextUtil.userId(), agentType, agentId);
            if (sessionRows.isEmpty()) {
                throw new BusinessException(43208, "会话不存在");
            }
            jdbc.update("UPDATE agent_session SET updated_at = NOW(), model = ? WHERE id = ?", model, sessionId);
        }

        // 历史消息（数据库持久化优先）：已有会话取最近 12 条，新会话取请求体最近 10 条
        List<Map<String, Object>> history = new ArrayList<>();
        if (managed || workflowDefinition != null) {
            // 托管与编排模式只接受数据库中同一会话、同一版本的完整问答对。
            if (!newSession) history = completedHistory(sessionId, workflowVersionId);
        } else if (!newSession) {
            List<Map<String, Object>> msgRows = jdbc.queryForList(
                    "SELECT role, content FROM agent_message WHERE session_id = ? AND workflow_version_id IS NULL ORDER BY id ASC", sessionId);
            int start = Math.max(0, msgRows.size() - 12);
            for (int i = start; i < msgRows.size(); i++) {
                Map<String, Object> r = msgRows.get(i);
                String role = String.valueOf(r.get("role"));
                String content = r.get("content") == null ? "" : String.valueOf(r.get("content"));
                if (("user".equals(role) || "assistant".equals(role)) && !content.isBlank()) {
                    Map<String, Object> h = new LinkedHashMap<>();
                    h.put("role", role);
                    h.put("content", content);
                    history.add(h);
                }
            }
        } else if (body.get("history") instanceof List<?>) {
            List<Map<String, Object>> items = JsonUtil.listOfMaps(body.get("history"));
            int start = Math.max(0, items.size() - 10);
            for (int i = start; i < items.size(); i++) {
                Map<String, Object> it = items.get(i);
                String role = JsonUtil.str(it, "role");
                String content = JsonUtil.str(it, "content");
                if (("user".equals(role) || "assistant".equals(role)) && !content.isBlank()) {
                    Map<String, Object> h = new LinkedHashMap<>();
                    h.put("role", role);
                    h.put("content", content);
                    history.add(h);
                }
            }
        }

        // 先落库用户问题与一条空的 assistant 占位消息，后续在 end/error 事件中回填
        String traceId = ContextUtil.traceId();
        insertMessage(sessionId, "user", question, null, null, model, traceId, "", workflowVersionId);
        long assistantMsgId = insertMessage(sessionId, "assistant", "", null, null, model, traceId, "", workflowVersionId);

        // 编排型智能体：走工作流图执行路径
        if (workflowDefinition != null) {
            // Skill 注入范围以工作流 Skill 节点绑定的 skillIds 为准（getConversationDefinition 已按发布快照解析）。
            // 若智能体自身没有显式勾选 Skills，则不把「全部启用 Skills」作为 inputs.skills 传给 ai-service，
            // 避免 Skill 节点未绑定（config.skills 为空）时被回退逻辑误注入全局 Skills（P0-04）。
            List<Map<String, Object>> workflowSkillPayload = splitList(runtimeConfig.get("skills")).isEmpty()
                    ? new ArrayList<>() : skillPayload;
            chatWorkflowStream(workflowDefId, workflowVersionId, workflowDefinition, agentName, agentId, agentType,
                    sessionId, assistantMsgId, question, history, toolPayload, workflowSkillPayload, mcpPayload, spaceIds,
                    systemPrompt, model, selectedModelConfig, modelConfigs, embeddingConfig, kbTopK, traceId, out);
            return;
        }

        // 普通配置型智能体：组装发往 ai-service /api/ai/agent/chat 的载荷
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("agent_name", agentName);
        payload.put("agent_id", agentId);
        payload.put("session_id", sessionId);
        payload.put("question", question);
        payload.put("system_prompt", systemPrompt);
        payload.put("history", history);
        payload.put("tools", toolPayload);
        payload.put("skills", skillPayload);
        payload.put("space_ids", spaceIds);
        payload.put("model", model);
        if (!sandbox.enabled()) {
            payload.put("mcp_servers", mcpPayload);
            payload.put("model_config", selectedModelConfig);
            payload.put("model_configs", modelConfigs);
            payload.put("embedding_config", embeddingConfig);
        }
        payload.put("kb_top_k", kbTopK);
        payload.put("tenant_id", ContextUtil.tenantId());
        sandbox.authorizeManagedQa(payload);
        payload.put("trace_id", traceId);

        StringBuilder assistantContent = new StringBuilder();
        // 模型思考过程（reasoning 事件累积），用于落库与 end 事件返回
        StringBuilder assistantReasoning = new StringBuilder();
        List<Map<String, Object>> toolSummary = Collections.synchronizedList(new ArrayList<>());
        Map<String, Integer> toolIndex = new ConcurrentHashMap<>();
        Map<String, Long> toolDbIds = new ConcurrentHashMap<>();
        List<Map<String, Object>> skillsSummary = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean endHandled = new AtomicBoolean(false);
        AtomicBoolean errorHandled = new AtomicBoolean(false);
        final long sid = sessionId;
        final long aid = assistantMsgId;
        final String finalModel = model;
        final String finalTraceId = traceId;
        final String finalAgentType = agentType;
        final long finalAgentId = agentId;

        AiServiceClient.SseEventHandler handler = (event, data) -> {
            try {
                Map<String, Object> obj = JsonUtil.parseMap(data);
                if (obj.isEmpty() && data != null && !data.trim().startsWith("{")) {
                    obj.put("content", data);
                }
                switch (event) {
                    // 开始事件：回填会话、智能体与占位消息 ID 后透传
                    case "start": {
                        obj.put("sessionId", sid);
                        obj.put("agentId", finalAgentId);
                        obj.put("agentType", finalAgentType);
                        obj.put("messageId", aid);
                        return JsonUtil.toJson(obj);
                    }
                    // 增量事件：累积回答内容，原样透传给前端
                    case "delta": {
                        String c = obj.get("content") == null ? "" : String.valueOf(obj.get("content"));
                        assistantContent.append(c);
                        return data;
                    }
                    // 思考过程事件：累积模型 reasoning 内容，原样透传给前端
                    case "reasoning": {
                        String r = obj.get("content") == null ? "" : String.valueOf(obj.get("content"));
                        assistantReasoning.append(r);
                        return data;
                    }
                    // 技能事件：汇总命中的 Skill 并写入 agent_skill_hit 表
                    case "skill": {
                        List<Map<String, Object>> list = JsonUtil.listOfMaps(obj.get("skills"));
                        for (Map<String, Object> s : list) {
                            Map<String, Object> summary = new LinkedHashMap<>();
                            summary.put("id", s.get("id"));
                            summary.put("name", s.get("name"));
                            summary.put("trigger", s.get("trigger"));
                            summary.put("tools", s.get("tools"));
                            summary.put("promptPreview", s.get("promptPreview"));
                            summary.put("effect", s.get("effect"));
                            // Phase 2：透传命中分数、排名与可解释证据（前端展示 + 消息 skills_json 落库）
                            Object scoreObj = s.get("score");
                            Double score = scoreObj instanceof Number ? ((Number) scoreObj).doubleValue() : null;
                            summary.put("score", score);
                            summary.put("rank", s.get("rank"));
                            summary.put("matchedBy", s.get("matchedBy") == null ? new ArrayList<>() : s.get("matchedBy"));
                            skillsSummary.add(summary);
                            jdbc.update("INSERT INTO agent_skill_hit (session_id, message_id, agent_type, agent_id, skill_id, skill_name, trigger_cond, tools, effect, score, matched_by) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                                    sid, aid, finalAgentType, finalAgentId, JsonUtil.lng(s, "id", 0),
                                    JsonUtil.str(s, "name"), JsonUtil.str(s, "trigger"), JsonUtil.str(s, "tools"), JsonUtil.str(s, "effect"),
                                    score, s.get("matchedBy") == null ? null : JsonUtil.toJson(s.get("matchedBy")));
                        }
                        return data;
                    }
                    // 工具事件：持久化工具调用并更新工具汇总
                    case "tool":
                        return handleToolEvent(obj, data, sid, aid, finalAgentType, finalAgentId,
                                toolDbIds, toolSummary, toolIndex);
                    // 结束事件：回填最终回答、工具调用与技能命中到占位 assistant 消息
                    case "end": {
                        String content = obj.get("content") == null ? assistantContent.toString() : String.valueOf(obj.get("content"));
                        if (toolSummary.isEmpty() && obj.get("toolCalls") instanceof List<?>) {
                            for (Map<String, Object> tc : JsonUtil.listOfMaps(obj.get("toolCalls"))) {
                                toolSummary.add(tc);
                            }
                        }
                        List<Map<String, Object>> skills = skillsSummary.isEmpty()
                                ? JsonUtil.listOfMaps(obj.get("skills")) : new ArrayList<>(skillsSummary);
                        String reasoning = obj.get("reasoning") == null
                                ? assistantReasoning.toString() : String.valueOf(obj.get("reasoning"));
                        updateAssistantMessage(aid, content, reasoning, toolSummary, skills, finalModel, finalTraceId, "");
                        endHandled.set(true);
                        if (OpenAgentService.energyClient()) obj.put("content", content);
                        if (managed) obj.put("toolCalls", toolSummary);
                        obj.put("sessionId", sid);
                        obj.put("messageId", aid);
                        obj.put("agentId", finalAgentId);
                        obj.put("agentType", finalAgentType);
                        obj.put("reasoning", reasoning);
                        return JsonUtil.toJson(obj);
                    }
                    // 错误事件：将错误信息回填到 assistant 消息
                    case "error": {
                        String msg = JsonUtil.str(obj, "message", "智能体调用失败");
                        updateAssistantMessage(aid, assistantContent.toString(), assistantReasoning.toString(), toolSummary,
                                new ArrayList<>(skillsSummary), finalModel, finalTraceId, msg);
                        errorHandled.set(true);
                        obj.put("sessionId", sid);
                        obj.put("messageId", aid);
                        return JsonUtil.toJson(obj);
                    }
                    default:
                        return data;
                }
            } catch (Exception e) {
                log.error("agent chat handler failed event={}", event, e);
                return data;
            }
        };

        aiClient.streamSse("/api/ai/agent/chat", payload, out, OpenAgentService.externalEvents(handler));
        // 兜底：流结束但未收到 end/error 事件时，用已累积内容更新占位 assistant 消息
        if (!endHandled.get() && !errorHandled.get()) {
            updateAssistantMessage(assistantMsgId, assistantContent.toString(), assistantReasoning.toString(), toolSummary,
                    new ArrayList<>(skillsSummary), model, traceId, "问答连接中断，未收到完整回答");
        }
        // 刷新会话更新时间并写入对话审计日志
        jdbc.update("UPDATE agent_session SET updated_at = NOW() WHERE id = ?", sessionId);
        auditService.log("智能体对话", agentName, endHandled.get() && !errorHandled.get() ? "成功" : "失败",
                question.length() > 40 ? question.substring(0, 40) : question);
    }

    private List<Map<String, Object>> completedHistory(long sessionId, Long workflowVersionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT role, content, error_msg, trace_id, workflow_version_id, tool_calls_json FROM agent_message " +
                "WHERE session_id = ? ORDER BY id DESC LIMIT 12", sessionId);
        // 只读取从最新一轮起连续属于当前版本的消息。切回旧版本也不能串用前一段历史。
        long version = workflowVersionId == null ? 0 : workflowVersionId;
        rows = rows.stream().takeWhile(row -> JsonUtil.lng(row, "workflow_version_id", 0) == version).toList();
        List<Map<String, Object>> history = new ArrayList<>();
        for (int i = rows.size() - 1; i > 0; i--) {
            Map<String, Object> q = rows.get(i), a = rows.get(i - 1);
            if (!"user".equals(q.get("role")) || !"assistant".equals(a.get("role"))
                    || !JsonUtil.str(q, "trace_id").equals(JsonUtil.str(a, "trace_id"))
                    || !JsonUtil.str(a, "error_msg").isBlank()
                    || JsonUtil.str(q, "content").isBlank() || JsonUtil.str(a, "content").isBlank()) continue;
            history.add(Map.of("role", "user", "content", q.get("content")));
            Map<String, Object> assistant = new LinkedHashMap<>();
            assistant.put("role", "assistant");
            assistant.put("content", a.get("content"));
            if (workflowVersionId != null) {
                List<Map<String, Object>> calls = JsonUtil.parseMapList(JsonUtil.str(a, "tool_calls_json"));
                for (int j = calls.size() - 1; j >= 0; j--) {
                    Map<String, Object> call = calls.get(j);
                    Map<String, Object> result = JsonUtil.asMap(call.get("result"));
                    if ("workflow".equals(call.get("toolType")) && "ontology".equals(call.get("server"))
                            && "completed".equals(call.get("status")) && "related".equals(result.get("mode"))) {
                        // 只恢复完整结果中的编码。省略、截断或无效数据不能代表整次查询的范围。
                        if (result.get("ontologyCodes") instanceof List<?> codes
                                && codes.size() == JsonUtil.intVal(result, "count", -1)) {
                            assistant.put("ontologyCodes", codes);
                        }
                        break;
                    }
                }
            }
            history.add(assistant);
        }
        return history.size() > 6 ? history.subList(history.size() - 6, history.size()) : history;
    }

    /**
     * 工作流编排型智能体对话：按绑定的发布版本执行工作流节点，同时复用会话/消息/工具调用/技能命中持久化。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>记录本次对话实际执行的绑定版本 ID，生成运行编码 {@code WFCHAT-时间戳-随机三位}、
     *       线程 ID {@code session-会话ID-v版本ID}，并向 {@code wf_run} 插入一条触发方式为“对话智能体”的运行记录；</li>
     *   <li>组装工作流 inputs：问题（question/query）、历史、技能、工具、MCP 服务、模型配置（model_config/
     *       model_configs/embedding_config）、知识空间（spaceIds/space_ids）、模型、系统提示词、智能体/会话/租户 ID；</li>
     *   <li>组装执行载荷（definition、inputs、thread_id、run_id、trace_id）并调用 ai-service
     *       {@code /api/ai/workflow/run} SSE 接口；</li>
     *   <li>SSE 事件回调：
     *     <ul>
     *       <li>{@code start}：回填 sessionId/agentId/agentType/messageId/runId/runCode；</li>
     *       <li>{@code delta}：累积回答内容并原样透传；</li>
     *       <li>{@code skill}：汇总技能命中并写入 {@code agent_skill_hit}；</li>
     *       <li>{@code tool}：若为 approval/waiting_approval 事件，则为该节点创建 {@code wf_approval} 待办
     *           （载荷携带图定义、会话与线程信息）并将 {@code wf_run} 置为“待审核”；随后通过
     *           {@link #mapWorkflowNodeEvent} 将节点事件映射为前端工具卡片（node_start/node_end/审批/内置工具透传），
     *           无法映射时原样透传；可映射时调用 {@link #handleToolEvent} 持久化工具调用；</li>
     *       <li>{@code end}：提取最终内容（优先累积内容，其次 output.content / output.result），若为 pending_approval
     *           且无内容则填充“编排流程已暂停，等待人工审核。”；回填 assistant 消息；按状态更新 {@code wf_run}
     *           （待审核或成功，成功时写 output_json 与耗时）；回填会话/消息/运行/工作流标识；</li>
     *       <li>{@code error}：将错误信息回填到 assistant 消息，更新 {@code wf_run} 为“失败”，回填会话/消息标识；</li>
     *       <li>其他事件原样透传。</li>
     *     </ul>
     *   </li>
     *   <li>流结束后若既未收到 end 也未收到 error，回填失败原因到 assistant 消息并将 {@code wf_run} 置为“失败”；
     *       最后刷新会话更新时间并写入审计日志“编排智能体对话”。</li>
     * </ol>
     * 副作用：写入 {@code wf_run}，执行期间写入/更新 {@code wf_approval}、{@code agent_tool_call}、
     * {@code agent_skill_hit}、{@code agent_message}、{@code agent_session}、{@code audit_log}；
     * 外部调用 ai-service {@code /api/ai/workflow/run} SSE 接口。
     *
     * @param workflowDefId        工作流定义 ID
     * @param workflowVersionId    智能体绑定的版本 ID（可为 null）
     * @param workflowDefinition   已校验的图定义
     * @param agentName            智能体名称
     * @param agentId              智能体 ID
     * @param agentType            智能体类型
     * @param sessionId            会话 ID
     * @param assistantMsgId       占位 assistant 消息 ID
     * @param question             用户问题
     * @param history              历史消息
     * @param toolPayload          选中的工具列表
     * @param skillPayload         选中的 Skill 列表
     * @param mcpPayload           选中的 MCP 服务列表
     * @param spaceIds             知识空间 ID 列表
     * @param systemPrompt         系统提示词
     * @param model                模型名
     * @param selectedModelConfig  选中的模型运行时配置
     * @param modelConfigs         全部可用模型配置
     * @param embeddingConfig      默认 Embedding 配置
     * @param kbTopK               知识库召回 TopK
     * @param traceId              链路追踪 ID
     * @param out                  SSE 输出流
     */
    private void chatWorkflowStream(long workflowDefId, Long workflowVersionId, Map<String, Object> workflowDefinition,
                                    String agentName, long agentId, String agentType, long sessionId, long assistantMsgId,
                                    String question, List<Map<String, Object>> history, List<Map<String, Object>> toolPayload,
                                    List<Map<String, Object>> skillPayload, List<Map<String, Object>> mcpPayload,
                                    List<Long> spaceIds, String systemPrompt, String model,
                                    Map<String, Object> selectedModelConfig, Map<String, Object> modelConfigs,
                                    Map<String, Object> embeddingConfig,
                                    int kbTopK, String traceId, OutputStream out) {
        // 解析实际执行版本，并创建对话触发的运行实例
        String runCode = "WFCHAT-" + System.currentTimeMillis() + "-" + (int) (Math.random() * 900 + 100);
        String threadId = "session-" + sessionId + "-v" + workflowVersionId;
        long runId = insertWorkflowChatRun(workflowDefId, workflowVersionId, runCode, threadId, question);

        // 工作流输入参数：对话上下文 + 工具/技能/MCP/模型/知识空间配置
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("question", question);
        inputs.put("query", question);
        inputs.put("history", history);
        inputs.put("skills", skillPayload);
        inputs.put("tools", toolPayload);
        if (!sandbox.enabled()) {
            inputs.put("mcp_servers", mcpPayload);
            inputs.put("model_config", selectedModelConfig);
            inputs.put("model_configs", modelConfigs);
            inputs.put("embedding_config", embeddingConfig);
        }
        inputs.put("spaceIds", spaceIds);
        inputs.put("space_ids", spaceIds);
        inputs.put("kbTopK", kbTopK);
        inputs.put("model", model);
        inputs.put("systemPrompt", systemPrompt);
        inputs.put("agentId", agentId);
        inputs.put("sessionId", sessionId);
        inputs.put("tenantId", ContextUtil.tenantId());
        inputs.put("tenant_id", ContextUtil.tenantId());

        // 发往 ai-service /api/ai/workflow/run 的执行载荷
        Map<String, Object> payload = new LinkedHashMap<>();
        sandbox.authorizeManagedQa(payload);
        final Map<String, Object> finalWorkflowDefinition = sandbox.managedInputs(workflowDefinition);
        payload.put("definition", finalWorkflowDefinition);
        payload.put("inputs", inputs);
        payload.put("thread_id", threadId);
        payload.put("run_id", runCode);
        payload.put("trace_id", traceId);

        StringBuilder assistantContent = new StringBuilder();
        // 模型思考过程（reasoning 事件累积），用于落库与 end 事件返回
        StringBuilder assistantReasoning = new StringBuilder();
        List<Map<String, Object>> toolSummary = Collections.synchronizedList(new ArrayList<>());
        Map<String, Integer> toolIndex = new ConcurrentHashMap<>();
        Map<String, Long> toolDbIds = new ConcurrentHashMap<>();
        List<Map<String, Object>> skillsSummary = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean endHandled = new AtomicBoolean(false);
        AtomicBoolean errorHandled = new AtomicBoolean(false);
        long startMs = System.currentTimeMillis();
        final long sid = sessionId;
        final long aid = assistantMsgId;
        final long finalAgentId = agentId;
        final String finalAgentType = agentType;
        final String finalModel = model;
        final String finalTraceId = traceId;
        final long finalRunId = runId;
        final String finalRunCode = runCode;
        final String finalThreadId = threadId;
        final long finalWorkflowDefId = workflowDefId;

        AiServiceClient.SseEventHandler handler = (event, data) -> {
            try {
                Map<String, Object> obj = JsonUtil.parseMap(data);
                if (obj.isEmpty() && data != null && !data.trim().startsWith("{")) {
                    obj.put("content", data);
                }
                switch (event) {
                    // 开始事件：回填会话、消息与工作流运行标识
                    case "start": {
                        obj.put("sessionId", sid);
                        obj.put("agentId", finalAgentId);
                        obj.put("agentType", finalAgentType);
                        obj.put("messageId", aid);
                        if (sandbox.managedQa()) obj.put("model", finalModel);
                        obj.put("runId", finalRunId);
                        obj.put("runCode", finalRunCode);
                        return JsonUtil.toJson(obj);
                    }
                    // 增量事件：累积回答内容，原样透传给前端
                    case "delta": {
                        String c = obj.get("content") == null ? "" : String.valueOf(obj.get("content"));
                        assistantContent.append(c);
                        return data;
                    }
                    // 思考过程事件：累积模型 reasoning 内容，原样透传给前端
                    case "reasoning": {
                        String r = obj.get("content") == null ? "" : String.valueOf(obj.get("content"));
                        assistantReasoning.append(r);
                        return data;
                    }
                    // 技能事件：汇总命中的 Skill 并写入 agent_skill_hit 表
                    case "skill": {
                        List<Map<String, Object>> list = JsonUtil.listOfMaps(obj.get("skills"));
                        for (Map<String, Object> s : list) {
                            Map<String, Object> summary = new LinkedHashMap<>();
                            summary.put("id", s.get("id"));
                            summary.put("name", s.get("name"));
                            summary.put("trigger", s.get("trigger"));
                            summary.put("tools", s.get("tools"));
                            summary.put("promptPreview", s.get("promptPreview"));
                            summary.put("effect", s.get("effect"));
                            // Phase 2：透传命中分数、排名与可解释证据（前端展示 + 消息 skills_json 落库）
                            Object scoreObj = s.get("score");
                            Double score = scoreObj instanceof Number ? ((Number) scoreObj).doubleValue() : null;
                            summary.put("score", score);
                            summary.put("rank", s.get("rank"));
                            summary.put("matchedBy", s.get("matchedBy") == null ? new ArrayList<>() : s.get("matchedBy"));
                            skillsSummary.add(summary);
                            jdbc.update("INSERT INTO agent_skill_hit (session_id, message_id, agent_type, agent_id, skill_id, skill_name, trigger_cond, tools, effect, score, matched_by) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                                    sid, aid, finalAgentType, finalAgentId, JsonUtil.lng(s, "id", 0),
                                    JsonUtil.str(s, "name"), JsonUtil.str(s, "trigger"), JsonUtil.str(s, "tools"), JsonUtil.str(s, "effect"),
                                    score, s.get("matchedBy") == null ? null : JsonUtil.toJson(s.get("matchedBy")));
                        }
                        return data;
                    }
                    case "tool": {
                        String evName = JsonUtil.str(obj, "name");
                        String evStatus = JsonUtil.str(obj, "status");
                        // 人工审核节点挂起：首次收到时创建 wf_approval 待办并将运行置为待审核
                        if ("approval".equals(evName) || "waiting_approval".equals(evStatus)) {
                            String nodeId = JsonUtil.str(obj, "node_id");
                            List<Map<String, Object>> existing = jdbc.queryForList(
                                    "SELECT id, status FROM wf_approval WHERE run_id = ? AND node_id = ? ORDER BY id DESC LIMIT 1",
                                    finalRunId, nodeId);
                            if (existing.isEmpty()) {
                                Map<String, Object> approvalPayload = new LinkedHashMap<>();
                                approvalPayload.put("definition", finalWorkflowDefinition);
                                approvalPayload.put("sessionId", sid);
                                approvalPayload.put("threadId", finalThreadId);
                                jdbc.update("INSERT INTO wf_approval (run_id, node_id, node_label, status, message, payload_json) VALUES (?,?,?,?,?,?)",
                                        finalRunId, nodeId, JsonUtil.str(obj, "label", nodeId), "待审核",
                                        JsonUtil.str(obj, "message", "请审核工作流执行结果"), JsonUtil.toJson(approvalPayload));
                                jdbc.update("UPDATE wf_run SET status = '待审核' WHERE id = ?", finalRunId);
                            }
                        }
                        // 将工作流节点事件映射为前端可复用的工具卡片事件
                        Map<String, Object> mapped = mapWorkflowNodeEvent(obj);
                        if (mapped == null) {
                            return data;
                        }
                        String mappedJson = JsonUtil.toJson(mapped);
                        // 映射后的事件复用工具调用持久化逻辑
                        return handleToolEvent(mapped, mappedJson, sid, aid, finalAgentType, finalAgentId,
                                toolDbIds, toolSummary, toolIndex);
                    }
                    // 结束事件：提取最终内容并回填消息与运行状态
                    case "end": {
                        String status = JsonUtil.str(obj, "status", "completed");
                        String content = assistantContent.length() > 0 ? assistantContent.toString() : "";
                        // 无流式内容时依次尝试 output.content / output.result（字符串或对象内的 content）
                        if (content.isBlank()) {
                            Map<String, Object> output = JsonUtil.asMap(obj.get("output"));
                            content = JsonUtil.str(output, "content");
                            if (content.isBlank()) {
                                Object result = output.get("result");
                                if (result instanceof String) {
                                    content = String.valueOf(result);
                                } else if (result instanceof Map<?, ?>) {
                                    content = JsonUtil.str(JsonUtil.asMap(result), "content");
                                }
                            }
                        }
                        if (content.isBlank() && "pending_approval".equals(status)) {
                            content = "编排流程已暂停，等待人工审核。";
                        }
                        updateAssistantMessage(aid, content, assistantReasoning.toString(), toolSummary,
                                new ArrayList<>(skillsSummary), finalModel, finalTraceId, "");
                        long elapsed = System.currentTimeMillis() - startMs;
                        // 按结束状态更新 wf_run：待审核 or 成功
                        if ("pending_approval".equals(status)) {
                            jdbc.update("UPDATE wf_run SET status = '待审核', elapsed_ms = ? WHERE id = ?", elapsed, finalRunId);
                        } else {
                            jdbc.update("UPDATE wf_run SET status = '成功', output_json = ?, elapsed_ms = ?, input_count = 1, output_count = 1, finished_at = NOW() WHERE id = ?",
                                    JsonUtil.toJson(obj.get("output")), elapsed, finalRunId);
                        }
                        endHandled.set(true);
                        obj.put("content", content);
                        obj.put("sessionId", sid);
                        obj.put("messageId", aid);
                        obj.put("agentId", finalAgentId);
                        obj.put("agentType", finalAgentType);
                        obj.put("runId", finalRunId);
                        obj.put("runCode", finalRunCode);
                        obj.put("workflowDefId", finalWorkflowDefId);
                        obj.put("workflowVersionId", workflowVersionId);
                        if (sandbox.managedQa()) {
                            obj.put("model", finalModel);
                            obj.put("toolCalls", toolSummary);
                        }
                        obj.put("reasoning", assistantReasoning.toString());
                        return JsonUtil.toJson(obj);
                    }
                    // 错误事件：回填错误到消息并将运行置为失败
                    case "error": {
                        String msg = JsonUtil.str(obj, "message", "编排智能体调用失败");
                        updateAssistantMessage(aid, assistantContent.toString(), assistantReasoning.toString(), toolSummary,
                                new ArrayList<>(skillsSummary), finalModel, finalTraceId, msg);
                        jdbc.update("UPDATE wf_run SET status = '失败', error_msg = ?, elapsed_ms = ?, finished_at = NOW() WHERE id = ?",
                                truncate(msg, 900), System.currentTimeMillis() - startMs, finalRunId);
                        errorHandled.set(true);
                        obj.put("sessionId", sid);
                        obj.put("messageId", aid);
                        return JsonUtil.toJson(obj);
                    }
                    default:
                        return data;
                }
            } catch (Exception e) {
                log.error("workflow chat handler failed event={}", event, e);
                return data;
            }
        };

        aiClient.streamSse("/api/ai/workflow/run", payload, out, OpenAgentService.externalEvents(handler));
        // 兜底：流结束但未收到 end/error 事件，按连接中断失败处理
        if (!endHandled.get() && !errorHandled.get()) {
            String msg = "编排未返回结束事件，可能 AI 服务连接中断";
            updateAssistantMessage(assistantMsgId, assistantContent.toString(), assistantReasoning.toString(), toolSummary,
                    new ArrayList<>(skillsSummary), model, traceId, msg);
            jdbc.update("UPDATE wf_run SET status = '失败', error_msg = ?, elapsed_ms = ?, finished_at = NOW() WHERE id = ?",
                    msg, System.currentTimeMillis() - startMs, runId);
        }
        // 刷新会话更新时间并写入对话审计日志
        jdbc.update("UPDATE agent_session SET updated_at = NOW() WHERE id = ?", sessionId);
        auditService.log("编排智能体对话", agentName, endHandled.get() && !errorHandled.get() ? "成功" : "失败",
                question.length() > 40 ? question.substring(0, 40) : question);
    }

    /**
     * 为对话型智能体执行工作流创建运行实例记录。
     * <p>
     * 向 {@code wf_run} 插入记录：run_code、def_id、version_id（可为空）、thread_id、status="运行中"、
     * trigger_type="对话智能体"、input_json（仅包含 question）、started_at=NOW()，返回自增主键。
     * 副作用：写入 {@code wf_run}。
     *
     * @param defId     工作流定义 ID
     * @param versionId 工作流版本 ID（可为 null）
     * @param runCode   运行编码
     * @param threadId  线程 ID
     * @param question  用户问题
     * @return 新建运行实例 ID；获取失败返回 0
     */
    private long insertWorkflowChatRun(long defId, Long versionId, String runCode, String threadId, String question) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO wf_run (run_code, def_id, version_id, thread_id, status, trigger_type, input_json, started_at) VALUES (?,?,?,?,?,?,?,NOW())",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, runCode);
            ps.setLong(2, defId);
            if (versionId == null) {
                ps.setNull(3, java.sql.Types.BIGINT);
            } else {
                ps.setLong(3, versionId);
            }
            ps.setString(4, threadId);
            ps.setString(5, "运行中");
            ps.setString(6, "对话智能体");
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("question", question);
            ps.setString(7, JsonUtil.toJson(input));
            return ps;
        }, kh);
        return kh.getKey() == null ? 0 : kh.getKey().longValue();
    }

    /**
     * 将工作流节点事件转换为前端可复用的 tool 事件（节点执行卡片）。
     * <p>
     * 映射规则：
     * <ul>
     *   <li>{@code node_start}：映射为 toolType=workflow、status=running 的卡片，id 为 {@code node_节点ID}，
     *       server 为节点类型，arguments 含 node_id/node_type；</li>
     *   <li>{@code node_end}：映射为 toolType=workflow，status 为 failed/completed（按原始状态是否 failed），
     *       result 为压缩后的节点输出（{@link #compactNodeOutput}），elapsed_ms 透传，error 取对象 message 或字符串；</li>
     *   <li>{@code approval} 或 {@code waiting_approval} 状态：映射为 toolType=workflow、server=human、status=running 的
     *       审批卡片，result 含 message 与 waitingApproval=true；</li>
     *   <li>其他：若对象含 toolType/displayName 或状态为 completed/failed/running（编排节点内自主智能体调用的
     *       内置工具/MCP 工具事件），则原样透传并补全 id/name/displayName/status；</li>
     *   <li>均不匹配时返回 {@code null}（调用方将原样透传原始事件）。</li>
     * </ul>
     *
     * @param obj 工作流节点事件对象
     * @return 映射后的工具卡片事件；无法映射时返回 null
     */
    private Map<String, Object> mapWorkflowNodeEvent(Map<String, Object> obj) {
        String name = JsonUtil.str(obj, "name");
        String nodeId = JsonUtil.str(obj, "node_id");
        String label = JsonUtil.str(obj, "label", nodeId);
        String nodeType = JsonUtil.str(obj, "node_type", "");
        String status = JsonUtil.str(obj, "status", "");
        Map<String, Object> mapped = new LinkedHashMap<>();
        if ("node_start".equals(name)) {
            mapped.put("id", "node_" + nodeId);
            mapped.put("name", nodeId);
            mapped.put("displayName", label);
            mapped.put("toolType", "workflow");
            mapped.put("server", nodeType);
            mapped.put("status", "running");
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("node_id", nodeId);
            args.put("node_type", nodeType);
            mapped.put("arguments", args);
            return mapped;
        }
        if ("node_end".equals(name)) {
            mapped.put("id", "node_" + nodeId);
            mapped.put("name", nodeId);
            mapped.put("displayName", label);
            mapped.put("toolType", "workflow");
            mapped.put("server", nodeType);
            mapped.put("status", "failed".equals(status) ? "failed" : "completed");
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("node_id", nodeId);
            args.put("node_type", nodeType);
            mapped.put("arguments", args);
            mapped.put("result", compactNodeOutput(obj.get("output")));
            mapped.put("elapsed_ms", JsonUtil.intVal(obj, "elapsed_ms", 0));
            Object err = obj.get("error");
            if (err instanceof Map<?, ?>) {
                mapped.put("error", JsonUtil.str(JsonUtil.asMap(err), "message"));
            } else if (err != null) {
                mapped.put("error", String.valueOf(err));
            }
            return mapped;
        }
        if ("approval".equals(name) || "waiting_approval".equals(status)) {
            mapped.put("id", "node_" + nodeId);
            mapped.put("name", nodeId);
            mapped.put("displayName", label);
            mapped.put("toolType", "workflow");
            mapped.put("server", "human");
            mapped.put("status", "running");
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("node_id", nodeId);
            args.put("node_type", "human");
            mapped.put("arguments", args);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("message", JsonUtil.str(obj, "message", "等待人工审核"));
            result.put("waitingApproval", true);
            mapped.put("result", result);
            return mapped;
        }
        // 编排节点内自主智能体调用的内置工具 / MCP 工具事件，原样透传为工具卡片
        if (obj.containsKey("toolType") || obj.containsKey("displayName")
                || "completed".equals(status) || "failed".equals(status) || "running".equals(status)) {
            Map<String, Object> passthrough = new LinkedHashMap<>(obj);
            String id = JsonUtil.str(obj, "id", JsonUtil.str(obj, "name", "tool"));
            passthrough.put("id", id);
            passthrough.put("name", JsonUtil.str(obj, "name", id));
            passthrough.put("displayName", JsonUtil.str(obj, "displayName", JsonUtil.str(obj, "name", id)));
            passthrough.putIfAbsent("status", "running");
            return passthrough;
        }
        return null;
    }

    /**
     * 压缩节点输出：JSON 序列化后超过 4000 字符时，仅返回截断到 4000 字符的 preview 包装对象；
     * 未超限或为 null 时原样返回。
     *
     * @param output 节点输出对象
     * @return 原始输出或仅含 preview 字段的包装对象
     */
    private Object compactNodeOutput(Object output) {
        if (output == null) {
            return null;
        }
        if (output instanceof Map<?, ?> result && "related".equals(result.get("mode"))) {
            // 保留可核对的查询路径，不因图谱节点较多而降级为截断的 JSON。
            Map<String, Object> evidence = new LinkedHashMap<>();
            for (String key : List.of("mode", "status", "count", "evidence")) {
                if (result.containsKey(key)) evidence.put(key, result.get(key));
            }
            List<Map<String, Object>> nodes = JsonUtil.listOfMaps(result.get("nodes"));
            if (result.get("count") instanceof Number count && count.intValue() == nodes.size() && nodes.size() <= 50) {
                List<String> codes = nodes.stream().map(n -> JsonUtil.str(n, "code")).toList();
                if (codes.stream().noneMatch(String::isEmpty)) evidence.put("ontologyCodes", codes);
            }
            return evidence;
        }
        String text = JsonUtil.toJson(output);
        if (text.length() <= 4000) {
            return output;
        }
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("preview", text.substring(0, 4000) + "...");
        return preview;
    }

    // ==================== 工单工具 ====================

    /**
     * 创建工单（供工作流/智能体工具调用）。
     * <p>
     * 读取 title（默认“工作流自动生成工单”）、source（默认 Workflow）、priority（默认 中）、
     * assignee（默认 工程师甲）、description、alarmId；生成工单号 {@code WO + 当前毫秒时间戳后若干位}；
     * 向 {@code biz_work_order} 插入状态为“待处理”的记录并返回工单摘要；写入审计日志“创建工单”。
     * 副作用：写入 {@code biz_work_order}、{@code audit_log}。
     *
     * @param body 工单参数体
     * @return 包含 id、woCode、title、status、priority、assignee 的工单摘要
     */
    public Map<String, Object> createWorkOrder(Map<String, Object> body) {
        String title = JsonUtil.str(body, "title", "工作流自动生成工单");
        String source = JsonUtil.str(body, "source", "Workflow");
        String priority = JsonUtil.str(body, "priority", "中");
        String assignee = JsonUtil.str(body, "assignee", "工程师甲");
        String description = JsonUtil.str(body, "description");
        String alarmId = JsonUtil.str(body, "alarmId");
        String woCode = "WO" + String.valueOf(System.currentTimeMillis()).substring(6);
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO biz_work_order (wo_code, title, source, priority, assignee, status, description, alarm_id) VALUES (?,?,?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, woCode);
            ps.setString(2, title);
            ps.setString(3, source);
            ps.setString(4, priority);
            ps.setString(5, assignee);
            ps.setString(6, "待处理");
            ps.setString(7, description);
            ps.setString(8, alarmId);
            return ps;
        }, kh);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", kh.getKey() == null ? 0 : kh.getKey().longValue());
        result.put("woCode", woCode);
        result.put("title", title);
        result.put("status", "待处理");
        result.put("priority", priority);
        result.put("assignee", assignee);
        auditService.log("创建工单", woCode + " " + title, "成功", "来源 " + source);
        return result;
    }

    // ==================== 工具方法 ====================

    /**
     * 将任意值拆分为字符串列表。
     * <p>
     * 值为 List 时逐个元素去空白并过滤空串；否则按中英文逗号、顿号、分号、换行符拆分并去空白；
     * null 返回空列表。
     *
     * @param value 原始值（List 或字符串）
     * @return 拆分后的非空字符串列表
     */
    private static List<String> splitList(Object value) {
        List<String> result = new ArrayList<>();
        if (value == null) {
            return result;
        }
        if (value instanceof List<?>) {
            for (Object o : (List<?>) value) {
                if (o == null) {
                    continue;
                }
                String s = String.valueOf(o).trim();
                if (!s.isEmpty()) {
                    result.add(s);
                }
            }
            return result;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return result;
        }
        for (String part : text.split("[,，、;；\\n]+")) {
            String s = part.trim();
            if (!s.isEmpty()) {
                result.add(s);
            }
        }
        return result;
    }

    /**
     * 将任意值拆分为长整型 ID 列表：复用 {@link #splitList} 后逐个尝试解析为 Long，非数字项忽略。
     *
     * @param value 原始值（List 或字符串）
     * @return 解析成功的长整型列表
     */
    private static List<Long> parseLongList(Object value) {
        List<Long> result = new ArrayList<>();
        for (String s : splitList(value)) {
            try {
                result.add(Long.parseLong(s));
            } catch (Exception ignored) {
                // skip non-numeric
            }
        }
        return result;
    }

    /**
     * 将任意值拆分为列表后再以英文逗号拼接为字符串，用于写入数据库的逗号分隔字段。
     *
     * @param value 原始值（List 或字符串）
     * @return 逗号分隔字符串（空列表返回空串）
     */
    private static String joinList(Object value) {
        List<String> items = splitList(value);
        return String.join(",", items);
    }

    /**
     * 按选择器过滤配置行。
     * <p>
     * 选择器为空时返回全部行；否则将选择器拆分为集合，保留 {@code nameField} 或 {@code id} 命中集合的行
     * （即支持按名称或 ID 选择工具/Skill）。
     *
     * @param rows      候选配置行
     * @param selector  选择器（List 或分隔字符串），可为 null
     * @param nameField 名称字段名（如 "name"）
     * @return 过滤后的行列表
     */
    private static List<Map<String, Object>> filterBySelector(List<Map<String, Object>> rows, Object selector, String nameField) {
        List<String> wanted = splitList(selector);
        if (wanted.isEmpty()) {
            return rows;
        }
        Set<String> wantedSet = new LinkedHashSet<>(wanted);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String name = String.valueOf(row.get(nameField));
            String id = String.valueOf(row.get("id"));
            if (wantedSet.contains(name) || wantedSet.contains(id)) {
                result.add(row);
            }
        }
        return result;
    }

    /**
     * 截断字符串到指定最大长度；null 转为空串。
     *
     * @param text 原始字符串
     * @param max  最大长度
     * @return 截断后的字符串（null 时返回空串）
     */
    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }
}
