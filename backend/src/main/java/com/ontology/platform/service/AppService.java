package com.ontology.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.PublicSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 应用中心服务：管理本体应用、场景配置、本体 API，提供 DSL 编译与设备告警智能研判能力。
 * <p>
 * 职责模块：
 * <ul>
 *   <li>本体应用：应用列表、新建/更新、删除；应用对话流式入口（转发给 {@link AgentService#chatStream} 并累加调用次数）；</li>
 *   <li>场景配置：场景列表、新建/更新、删除（{@code app_scene}）；</li>
 *   <li>本体 API：接口列表、新建/更新、删除（{@code app_api}）；</li>
 *   <li>DSL 编译 {@link #compile}：根据场景配置生成 API 定义、SPARQL 查询模板与 Agent 流程节点图；</li>
 *   <li>设备告警研判 {@link #alarmJudge}：汇聚本体对象/属性/关系/规则、图谱节点与知识库片段作为证据链，
 *       调用 ai-service {@code /api/ai/alarm/judge} 生成六步研判结果；调用失败或无结果时按设备类型降级到
 *       内置规则模板（油机/光伏/储能/通用）。</li>
 * </ul>
 * 主要依赖：{@link JdbcTemplate}、{@link AgentService}（应用对话转发、模型/Embedding 配置获取）、
 * {@link AuditService}、{@link AiServiceClient}（调用 {@code /api/ai/alarm/judge} 与 {@code /api/ai/recall}）、
 * {@link ContextUtil}（租户、traceId）。
 * 涉及数据表：{@code app_def}、{@code app_scene}、{@code app_api}、{@code ont_object_type}、{@code ont_attribute}、
 * {@code ont_relation}、{@code ont_rule}、{@code graph_node_meta}、{@code kb_space}、{@code kb_doc}（经 AgentService 间接）、
 * {@code audit_log}（通过审计服务写入）。
 * 外部服务/API：ai-service {@code /api/ai/alarm/judge}（JSON 调用）、{@code /api/ai/recall}（向量召回）、
 * {@code /api/ai/agent/chat}（经 AgentService 间接 SSE 调用）。
 */
@Service
public class AppService {

    /** 日志记录器，用于记录告警研判降级等日志。 */
    private static final Logger log = LoggerFactory.getLogger(AppService.class);
    /** JDBC 模板，用于操作应用、场景、API 表及读取本体/图谱/知识空间数据。 */
    private final JdbcTemplate jdbc;
    /** 智能体服务，用于应用对话流式转发与获取默认/可用模型配置、Embedding 配置。 */
    private final AgentService agentService;
    /** 审计服务，用于记录应用/场景/API/编译/研判等操作。 */
    private final AuditService auditService;
    /** AI 服务客户端，用于告警研判与知识召回等 JSON 接口调用。 */
    private final AiServiceClient aiClient;
    /** 公开沙箱配置：决定应用对话是否走托管问答模式。 */
    private final PublicSandbox sandbox;
    /** 工作流服务：保存应用时校验绑定的工作流定义与已发布版本，并回填解析后的版本信息。 */
    private final WorkflowService workflowService;
    /**
     * 应用分钟级滑动窗口限流表：key=应用 ID，value=最近 60 秒内已接受请求的时间戳队列（毫秒）。
     * <p>单机内存实现，配合数据库 quota_limit 总配额；应用多实例部署时可进一步替换为 Redis 令牌桶。</p>
     */
    private final ConcurrentHashMap<Long, Deque<Long>> rateWindows = new ConcurrentHashMap<>();

    /**
     * 构造应用中心服务。
     *
     * @param jdbc          JDBC 模板
     * @param agentService  智能体服务
     * @param auditService  审计服务
     * @param aiClient      AI 服务客户端
     * @param sandbox       公开沙箱配置
     * @param workflowService 工作流服务（应用绑定工作流版本时用于校验）
     */
    public AppService(JdbcTemplate jdbc, AgentService agentService, AuditService auditService,
                      AiServiceClient aiClient, PublicSandbox sandbox, WorkflowService workflowService) {
        this.jdbc = jdbc;
        this.agentService = agentService;
        this.auditService = auditService;
        this.aiClient = aiClient;
        this.sandbox = sandbox;
        this.workflowService = workflowService;
    }

    // ==================== 本体应用 ====================

    /**
     * 查询本体应用列表。
     * <p>
     * 读取 {@code app_def} 全量记录按 id 升序返回，映射字段为 id、name、category、desc、status、callCount、
     * icon、kind、prompt、config（由 {@code config_json} 解析为 Map）。
     * 只读操作，无副作用。
     *
     * @return 本体应用列表
     */
    public List<Map<String, Object>> listApps() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM app_def ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("category", r.get("category"));
            m.put("desc", r.get("description"));
            m.put("status", r.get("status"));
            m.put("callCount", r.get("call_count"));
            m.put("icon", r.get("icon"));
            m.put("kind", r.get("kind"));
            m.put("prompt", r.get("prompt"));
            // 应用级配额/限流字段：0 表示不限制；quotaRemaining=-1 表示不限，>=0 表示剩余可用次数
            int quotaLimit = safeInt(r.get("quota_limit"));
            int callCount = safeInt(r.get("call_count"));
            m.put("quotaLimit", quotaLimit);
            m.put("rateLimitPerMin", safeInt(r.get("rate_limit_per_min")));
            m.put("quotaRemaining", quotaLimit <= 0 ? -1 : Math.max(0, quotaLimit - callCount));
            // config_json 反序列化为结构化 Map 返回（其中可包含 agentId 或 workflowDefId/workflowVersionId 绑定）
            m.put("config", JsonUtil.parseMap(String.valueOf(r.get("config_json") == null ? "" : r.get("config_json"))));
            result.add(m);
        }
        return result;
    }

    /**
     * 新建或更新本体应用。
     * <p>
     * 校验应用名称非空；未提供 icon 时取名称首字符，未提供 prompt 时使用默认业务助手提示词。
     * 绑定能力：{@code config} 中可配置 {@code agentId}（绑定业务智能体）或
     * {@code workflowDefId + workflowVersionId}（绑定已发布工作流版本），保存时由
     * {@link #validateBindingConfig(Map)} 校验存在性与发布状态，并规范化版本号后写回 config_json。
     * 配额：{@code quotaLimit} 为累计调用配额、{@code rateLimitPerMin} 为每分钟限流，0 表示不限，禁止负数。
     * 更新场景：{@code config_json} 使用 {@code COALESCE(?, config_json)}，即未传 config 时保留原配置；
     * 配额字段未传时以 COALESCE 保留原值；新建场景：call_count 初始化为 0，配额默认 0（不限）。
     * 副作用：写入/更新 {@code app_def} 表，并记录审计日志“新建/更新本体应用”。
     * 异常：{@link BusinessException}——48000（应用名称为空）、48004/48005（绑定配置非法）、
     * 48008（配额或限流为负数）。
     *
     * @param id   应用 ID；大于 0 表示更新，否则为新建
     * @param body 应用信息体：name、category、desc/description、status、icon、kind、prompt、config、
     *             quotaLimit、rateLimitPerMin
     * @return 按名称回查的应用视图；未查到返回空 Map
     */
    public Map<String, Object> saveApp(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(48000, "应用名称不能为空");
        }
        String category = JsonUtil.str(body, "category", "运维类");
        String desc = JsonUtil.str(body, "desc", JsonUtil.str(body, "description", ""));
        String status = JsonUtil.str(body, "status", "已发布");
        String icon = JsonUtil.str(body, "icon", name.substring(0, 1));
        String kind = JsonUtil.str(body, "kind", "chat");
        String prompt = JsonUtil.str(body, "prompt", "你是能源运营业务应用助手，请结合本体与知识库回答业务问题。");
        // 1. 绑定配置规范化：仅在请求显式携带 config 时校验，未携带（更新时保留原配置）则保持 COALESCE 语义
        String configJson = null;
        if (body.get("config") != null) {
            Map<String, Object> normalized = validateBindingConfig(JsonUtil.asMap(body.get("config")));
            configJson = JsonUtil.toJson(normalized);
        }
        // 2. 配额与限流参数校验：未传时使用 null 触发 SQL COALESCE 保留旧值；负数属于参数错误返回 400
        Integer quotaLimit = body.containsKey("quotaLimit") ? JsonUtil.intVal(body, "quotaLimit", 0) : null;
        Integer rateLimitPerMin = body.containsKey("rateLimitPerMin") ? JsonUtil.intVal(body, "rateLimitPerMin", 0) : null;
        if (quotaLimit != null && quotaLimit < 0) {
            throw new BusinessException(48008, "应用调用配额不能为负数", 400);
        }
        if (rateLimitPerMin != null && rateLimitPerMin < 0) {
            throw new BusinessException(48008, "应用每分钟限流不能为负数", 400);
        }
        if (id > 0) {
            // 更新：config 为空时保留原 config_json；配额/限流为空时保留原值
            jdbc.update("UPDATE app_def SET name=?, category=?, description=?, status=?, icon=?, kind=?, prompt=?, " +
                            "config_json=COALESCE(?, config_json), quota_limit=COALESCE(?, quota_limit), " +
                            "rate_limit_per_min=COALESCE(?, rate_limit_per_min) WHERE id=?",
                    name, category, desc, status, icon, kind, prompt, configJson, quotaLimit, rateLimitPerMin, id);
        } else {
            // 新建：未传配额/限流默认 0 表示不限制
            jdbc.update("INSERT INTO app_def (name, category, description, status, call_count, icon, kind, prompt, config_json, quota_limit, rate_limit_per_min) " +
                            "VALUES (?,?,?,?,0,?,?,?,?,?,?)",
                    name, category, desc, status, icon, kind, prompt, configJson,
                    quotaLimit == null ? 0 : quotaLimit, rateLimitPerMin == null ? 0 : rateLimitPerMin);
        }
        auditService.log(id > 0 ? "更新本体应用" : "新建本体应用", name, "成功", category);
        return listApps().stream().filter(a -> name.equals(a.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 校验并规范化应用绑定配置（包级可见便于单测）：
     * <ul>
     *   <li>{@code agentId}：绑定业务智能体，校验 biz_agent 存在且未停用；</li>
     *   <li>{@code workflowDefId + workflowVersionId}：绑定已发布工作流版本，交由
     *       {@link WorkflowService#bindingForSave(Long, Long)} 校验版本状态；未传版本号时自动绑定最新已发布版本；</li>
     *   <li>两者互斥，同时配置直接返回 400；未绑定则移除所有绑定残留字段。</li>
     * </ul>
     *
     * @param rawConfig 前端提交的 config 原始 Map（可为 null）
     * @return 规范化后的新 Map（保留 spaceIds/tools/skills/model 等原有配置，并写入解析后的绑定字段）
     */
    Map<String, Object> validateBindingConfig(Map<String, Object> rawConfig) {
        Map<String, Object> config = new LinkedHashMap<>();
        if (rawConfig != null) {
            config.putAll(rawConfig);
        }
        // 1. 解析绑定字段（兼容数字与数字字符串；非法格式返回 400）
        long agentId = configLong(config, "agentId");
        long workflowDefId = configLong(config, "workflowDefId");
        long workflowVersionId = configLong(config, "workflowVersionId");
        if (agentId < 0 || workflowDefId < 0 || workflowVersionId < 0) {
            throw new BusinessException(48004, "应用绑定配置中的 ID 不能为负数", 400);
        }
        if (agentId > 0 && workflowDefId > 0) {
            throw new BusinessException(48004, "应用只能绑定一个业务智能体或一个工作流版本，不能同时配置", 400);
        }
        if (workflowDefId <= 0 && workflowVersionId > 0) {
            throw new BusinessException(48005, "绑定的工作流版本缺少对应的工作流定义", 400);
        }
        if (agentId > 0) {
            // 2. 绑定业务智能体：校验存在且未停用，避免保存成功后运行时才发现不可用
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id, name, status FROM biz_agent WHERE id = ?", agentId);
            if (rows.isEmpty()) {
                throw new BusinessException(48004, "绑定的业务智能体不存在：" + agentId, 404);
            }
            if ("停用".equals(JsonUtil.str(rows.get(0), "status"))) {
                throw new BusinessException(48004, "绑定的业务智能体已停用：" + JsonUtil.str(rows.get(0), "name"), 409);
            }
            // 清空可能残留的工作流绑定字段，只保留 agentId
            config.remove("workflowDefId");
            config.remove("workflowVersionId");
            config.remove("workflowVersion");
            config.put("agentId", agentId);
            return config;
        }
        if (workflowDefId > 0) {
            // 3. 绑定工作流发布版本：交给 WorkflowService 绑定校验（要求目标版本 status=已发布），未传版本时取最新已发布版本
            Long requestedVersion = workflowVersionId > 0 ? workflowVersionId : null;
            WorkflowService.Binding binding = workflowService.bindingForSave(workflowDefId, requestedVersion);
            config.remove("agentId");
            config.put("workflowDefId", binding.defId());
            config.put("workflowVersionId", binding.versionId());
            config.put("workflowVersion", binding.version());
            return config;
        }
        // 4. 不绑定任何能力：清理残留绑定字段，保留原应用自身配置
        config.remove("agentId");
        config.remove("workflowDefId");
        config.remove("workflowVersionId");
        config.remove("workflowVersion");
        return config;
    }

    /** 从 config Map 中解析 long 型 ID：兼容数字/字符串，空值与 0 返回 0，非法文本返回 400。 */
    private long configLong(Map<String, Object> config, String key) {
        Object raw = config.get(key);
        if (raw == null) {
            return 0L;
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty() || "null".equalsIgnoreCase(text)) {
            return 0L;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException exc) {
            throw new BusinessException(48004, "应用绑定配置格式不正确：" + key + " 应为数字", 400);
        }
    }

    /** 安全读取 int 值：null/非法返回 0，用于配额/限流等可选字段。 */
    private int safeInt(Object raw) {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        if (raw == null) {
            return 0;
        }
        try {
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (Exception exc) {
            return 0;
        }
    }

    /**
     * 删除本体应用。
     * <p>
     * 按主键删除 {@code app_def} 记录，并写入审计日志“删除本体应用”。
     *
     * @param id 应用 ID
     */
    public void deleteApp(long id) {
        jdbc.update("DELETE FROM app_def WHERE id = ?", id);
        auditService.log("删除本体应用", String.valueOf(id), "成功", "");
    }

    /**
     * 本体应用流式对话入口：将请求转发给通用智能体对话服务，并按应用配置绑定业务智能体或工作流版本。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>按 appId 查询 {@code app_def}（不存在抛 48001）；</li>
     *   <li>先校验应用级配额与分钟限流（超限抛 48006/48007，HTTP 429），校验通过才记录本次请求；</li>
     *   <li>解析应用 {@code config_json}：若配置了 {@code agentId}，在请求体注入服务端字段
     *       {@code boundAgentId}，由 AgentService 加载被绑定业务智能体的提示词/工具/Skill/知识空间与实际发布的工作流绑定
     *       （会话仍归属应用，便于应用侧查看历史）；若配置了 {@code workflowDefId + workflowVersionId}，
     *       注入 {@code boundWorkflowDefId/boundWorkflowVersionId}，由 AgentService 直接按该发布版本执行编排；</li>
     *   <li>未绑定能力的普通应用保持原有行为：注入 {@code agentType="app"}、{@code agentId}、{@code agentName}、{@code config}，
     *       并在请求未显式给出 systemPrompt 时使用应用 {@code prompt}；</li>
     *   <li>调用次数 +1 后委托 {@link AgentService#chatStream} 执行 SSE 对话。</li>
     * </ol>
     * 安全说明：{@code boundAgentId/boundWorkflowDefId/boundWorkflowVersionId} 由 AppService 根据数据库中的应用配置写入，
     * 覆盖请求体中任何同名字段，外部调用方无法通过 body 伪造绑定目标。
     * <p>
     * 副作用：更新 {@code app_def.call_count}、记录内存限流窗口；通过 AgentService 间接写入 {@code agent_session}、
     * {@code agent_message}、{@code agent_tool_call}、{@code agent_skill_hit}、{@code audit_log}，
     * 并调用 ai-service {@code /api/ai/agent/chat}（或编排型走 {@code /api/ai/workflow/run}）。
     * 异常：{@link BusinessException}——48001（应用不存在）、48006（配额用尽）、48007（触发限流）。
     *
     * @param appId 应用 ID
     * @param body  前端对话请求体（question、sessionId、history 等）
     * @param out   SSE 输出流
     */
    public void chatStream(long appId, Map<String, Object> body, OutputStream out) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM app_def WHERE id = ?", appId);
        if (rows.isEmpty()) {
            throw new BusinessException(48001, "应用不存在");
        }
        Map<String, Object> app = rows.get(0);
        // 1. 应用层统一配额与限流：累计调用配额（quota_limit）与每分钟滑动窗口（rate_limit_per_min），
        //    校验通过后立即占用本次分钟窗口额度；配额计数在下方与 call_count 自增统一生效。
        checkQuota(appId, app);
        checkRateLimit(appId, app, true);
        Map<String, Object> config = JsonUtil.parseMap(String.valueOf(app.get("config_json") == null ? "" : app.get("config_json")));
        // 2. 在请求体上补充应用身份与配置，统一交给 AgentService 执行
        Map<String, Object> payload = new LinkedHashMap<>(body);
        payload.put("agentType", "app");
        payload.put("agentId", appId);
        payload.put("agentName", app.get("name"));
        payload.put("config", config);
        // 2.1 清除客户端可能伪造的服务端绑定字段，稍后只根据数据库应用配置重新注入
        payload.remove("boundAgentId");
        payload.remove("boundWorkflowDefId");
        payload.remove("boundWorkflowVersionId");
        // 2.2 解析应用绑定的能力：agentId 优先（两者保存时互斥校验，这里做兼容兜底）
        long boundAgentId = safeLong(config.get("agentId"));
        long boundWorkflowDefId = safeLong(config.get("workflowDefId"));
        long boundWorkflowVersionId = safeLong(config.get("workflowVersionId"));
        if (boundAgentId > 0) {
            // 绑定业务智能体：AgentService 会加载该智能体的配置与工作流绑定；会话仍归属当前应用
            payload.put("boundAgentId", boundAgentId);
        } else if (boundWorkflowDefId > 0) {
            // 直接绑定工作流发布版本：AgentService 直接按该版本执行编排
            payload.put("boundWorkflowDefId", boundWorkflowDefId);
            if (boundWorkflowVersionId > 0) {
                payload.put("boundWorkflowVersionId", boundWorkflowVersionId);
            }
        }
        // 2.3 普通应用（未绑定业务智能体）沿用应用自带 prompt 作为系统提示词；
        //     绑定业务智能体时由 AgentService 使用被绑定智能体的 system_prompt，避免应用提示词覆盖能力配置。
        if (boundAgentId <= 0 && (sandbox.managedQa() || JsonUtil.str(payload, "systemPrompt").isEmpty())) {
            payload.put("systemPrompt", app.get("prompt"));
        }
        // 3. 调用次数 +1（以下均为已通过配额/限流校验的有效请求）
        jdbc.update("UPDATE app_def SET call_count = call_count + 1 WHERE id = ?", appId);
        agentService.chatStream(payload, out);
    }

    /**
     * 应用对话前置校验接口（供开放网关等非流式响应场景调用）：
     * 只检查应用是否存在、累计配额是否用尽、当前分钟是否触发限流，不占用额度、不累加调用次数。
     * <p>后续真正进入 {@link #chatStream} 时会再次校验并占用额度；这样开放网关可在建立 SSE 之前返回标准 JSON 4xx 错误。</p>
     *
     * @param appId 应用 ID
     * @throws BusinessException 48001（不存在）、48006（配额用尽）、48007（触发限流）
     */
    public void precheckChat(long appId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM app_def WHERE id = ?", appId);
        if (rows.isEmpty()) {
            throw new BusinessException(48001, "应用不存在");
        }
        Map<String, Object> app = rows.get(0);
        checkQuota(appId, app);
        // 预检查不占用窗口额度，仅判断当前是否已经达到每分钟上限
        checkRateLimit(appId, app, false);
    }

    /**
     * 校验累计调用配额：quota_limit > 0 且 call_count >= quota_limit 时拒绝（HTTP 429）。
     */
    private void checkQuota(long appId, Map<String, Object> app) {
        int quotaLimit = safeInt(app.get("quota_limit"));
        if (quotaLimit <= 0) {
            return;
        }
        int callCount = safeInt(app.get("call_count"));
        if (callCount >= quotaLimit) {
            throw new BusinessException(48006, "应用调用配额已用尽（已调用 " + callCount + " 次，配额 " + quotaLimit + " 次）", 429);
        }
    }

    /**
     * 分钟级滑动窗口限流：rate_limit_per_min > 0 时，统计最近 60 秒内已接受的请求数。
     *
     * @param appId   应用 ID
     * @param app     应用记录（读取 rate_limit_per_min）
     * @param consume true=校验并在通过后占用一个窗口名额；false=仅校验（用于前置预检）
     */
    private void checkRateLimit(long appId, Map<String, Object> app, boolean consume) {
        int limit = safeInt(app.get("rate_limit_per_min"));
        if (limit <= 0) {
            return;
        }
        Deque<Long> window = rateWindows.computeIfAbsent(appId, k -> new ArrayDeque<>());
        long now = System.currentTimeMillis();
        synchronized (window) {
            // 1. 移除 60 秒之前的过期请求时间戳，保持队列内都是有效窗口内的调用
            while (!window.isEmpty() && now - window.peekFirst() >= 60_000L) {
                window.pollFirst();
            }
            // 2. 当前窗口请求数达到上限则直接拒绝，返回标准 429
            if (window.size() >= limit) {
                throw new BusinessException(48007, "应用调用过于频繁，请稍后再试（每分钟最多 " + limit + " 次）", 429);
            }
            // 3. 实际对话请求在通过校验后写入当前时间戳，占用本次限流额度
            if (consume) {
                window.addLast(now);
            }
        }
    }

    /** 安全解析 long 值：null/非法文本返回 0，用于读取已校验的 config 绑定字段。 */
    private long safeLong(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (Exception exc) {
            return 0L;
        }
    }

    // ==================== 场景配置 ====================

    /**
     * 查询场景配置列表。
     * <p>
     * 读取 {@code app_scene} 全量记录按 id 升序返回，映射字段：id、name、object（来自 object_name）、
     * fields、config（由 config_json 解析）。
     * 只读操作，无副作用。
     *
     * @return 场景配置列表
     */
    public List<Map<String, Object>> listScenes() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM app_scene ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("object", r.get("object_name"));
            m.put("fields", r.get("fields"));
            m.put("config", JsonUtil.parseMap(String.valueOf(r.get("config_json") == null ? "" : r.get("config_json"))));
            result.add(m);
        }
        return result;
    }

    /**
     * 新建或更新场景配置。
     * <p>
     * 校验场景名称非空；未传 config 时以空 Map 序列化为空 JSON 对象写入。
     * 副作用：写入/更新 {@code app_scene}，记录审计日志“新建/更新场景配置”。
     * 异常：{@link BusinessException}——48002（场景名称为空）。
     *
     * @param id   场景 ID；大于 0 表示更新，否则为新建
     * @param body 场景信息体：name、object/objectName、fields、config
     * @return 按名称回查的场景视图；未查到返回空 Map
     */
    public Map<String, Object> saveScene(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(48002, "场景名称不能为空");
        }
        String object = JsonUtil.str(body, "object", JsonUtil.str(body, "objectName", ""));
        String fields = JsonUtil.str(body, "fields", "");
        String configJson = JsonUtil.toJson(body.get("config") == null ? new LinkedHashMap<>() : body.get("config"));
        if (id > 0) {
            jdbc.update("UPDATE app_scene SET name=?, object_name=?, fields=?, config_json=? WHERE id=?", name, object, fields, configJson, id);
        } else {
            jdbc.update("INSERT INTO app_scene (name, object_name, fields, config_json) VALUES (?,?,?,?)", name, object, fields, configJson);
        }
        auditService.log(id > 0 ? "更新场景配置" : "新建场景配置", name, "成功", object);
        return listScenes().stream().filter(s -> name.equals(s.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除场景配置。
     * <p>
     * 按主键删除 {@code app_scene} 记录（本方法不记录审计日志）。
     *
     * @param id 场景 ID
     */
    public void deleteScene(long id) {
        jdbc.update("DELETE FROM app_scene WHERE id = ?", id);
    }

    // ==================== 本体 API ====================

    /**
     * 查询本体 API 列表。
     * <p>
     * 读取 {@code app_api} 全量记录按 id 升序返回，映射字段：id、name、method、path、
     * ontology（来自 depends_ontology）、status、desc。
     * 只读操作，无副作用。
     *
     * @return 本体 API 列表
     */
    public List<Map<String, Object>> listApis() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM app_api ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("method", r.get("method"));
            m.put("path", r.get("path"));
            m.put("ontology", r.get("depends_ontology"));
            m.put("status", r.get("status"));
            m.put("desc", r.get("description"));
            result.add(m);
        }
        return result;
    }

    /**
     * 新建或更新本体 API。
     * <p>
     * 校验接口名称非空；HTTP 方法统一转为大写（默认 GET）。
     * 副作用：写入/更新 {@code app_api}，记录审计日志“新建/更新本体 API”。
     * 异常：{@link BusinessException}——48003（接口名称为空）。
     *
     * @param id   API ID；大于 0 表示更新，否则为新建
     * @param body 接口信息体：name、method、path、ontology/dependsOntology、status、desc/description
     * @return 按名称回查的接口视图；未查到返回空 Map
     */
    public Map<String, Object> saveApi(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(48003, "接口名称不能为空");
        }
        String method = JsonUtil.str(body, "method", "GET").toUpperCase();
        String path = JsonUtil.str(body, "path", "");
        String ontology = JsonUtil.str(body, "ontology", JsonUtil.str(body, "dependsOntology", ""));
        String status = JsonUtil.str(body, "status", "已发布");
        String desc = JsonUtil.str(body, "desc", JsonUtil.str(body, "description", ""));
        if (id > 0) {
            jdbc.update("UPDATE app_api SET name=?, method=?, path=?, depends_ontology=?, status=?, description=? WHERE id=?",
                    name, method, path, ontology, status, desc, id);
        } else {
            jdbc.update("INSERT INTO app_api (name, method, path, depends_ontology, status, description) VALUES (?,?,?,?,?,?)",
                    name, method, path, ontology, status, desc);
        }
        auditService.log(id > 0 ? "更新本体 API" : "新建本体 API", name, "成功", method + " " + path);
        return listApis().stream().filter(a -> name.equals(a.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除本体 API。
     * <p>
     * 按主键删除 {@code app_api} 记录（本方法不记录审计日志）。
     *
     * @param id API ID
     */
    public void deleteApi(long id) {
        jdbc.update("DELETE FROM app_api WHERE id = ?", id);
    }

    // ==================== DSL 编译 ====================

    /**
     * 编译本体 DSL：根据场景配置生成 API 定义、SPARQL 查询模板与 Agent 流程节点图。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>读取请求中的 sceneId/name/objectName/fields/config；若提供 sceneId，则从 {@code app_scene} 加载场景记录，
     *       并用记录中的名称、对象类型、字段、配置补全请求中缺失的项；</li>
     *   <li>对象类型为空时默认 {@code Site}；将对象类型首字母小写生成 API 路径 /api/ontology/对象名小写/query；</li>
     *   <li>解析逗号/顿号/斜杠/空白分隔的字段列表；字段为空时从 {@code ont_attribute} 联表 {@code ont_object_type}
     *       读取该对象类型的前 12 个属性键作为字段；</li>
     *   <li>生成基础 SPARQL 查询（查询默认图 {@code urn:ontology:abox:default} 中该类实例及其 label/属性，LIMIT 100）；</li>
     *   <li>构造 API 定义（分页/关键字参数与响应结构）；</li>
     *   <li>构造四节点三边的 Agent 图：start → ontology（本体查询）→ llm（结果解释）→ end；</li>
     *   <li>返回编译结果并写入审计日志“编译本体 DSL”。</li>
     * </ol>
     * 只读数据库（读取场景与本体属性），副作用为写入审计日志。
     *
     * @param body 编译参数：sceneId、name、objectName、fields、config
     * @return 包含 scene、objectType、fields、apiDef、sparql、agentGraph、compiledAt 的编译结果
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> compile(Map<String, Object> body) {
        long sceneId = JsonUtil.lng(body, "sceneId", 0);
        String name = JsonUtil.str(body, "name");
        String objectName = JsonUtil.str(body, "objectName");
        String fields = JsonUtil.str(body, "fields");
        Map<String, Object> config = JsonUtil.asMap(body.get("config"));
        // 指定场景 ID 时，从 app_scene 加载场景并用其值补全请求中为空的字段
        if (sceneId > 0) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM app_scene WHERE id = ?", sceneId);
            if (!rows.isEmpty()) {
                Map<String, Object> row = rows.get(0);
                if (name.isEmpty()) {
                    name = String.valueOf(row.get("name"));
                }
                if (objectName.isEmpty()) {
                    objectName = String.valueOf(row.get("object_name"));
                }
                if (fields.isEmpty()) {
                    fields = String.valueOf(row.get("fields"));
                }
                config = JsonUtil.parseMap(String.valueOf(row.get("config_json") == null ? "" : row.get("config_json")));
            }
        }
        // 对象类型缺省为 Site
        if (objectName.isEmpty()) {
            objectName = "Site";
        }
        // 首字母小写用于 API 路径片段
        String lower = objectName.substring(0, 1).toLowerCase() + objectName.substring(1);
        List<String> fieldList = new ArrayList<>();
        // 字段支持中英文逗号、顿号、斜杠、空白分隔
        for (String f : fields.split("[,，/、\\s]+")) {
            if (!f.isBlank()) {
                fieldList.add(f.trim());
            }
        }
        // 字段为空时，回退读取该对象类型在 ont_attribute 中的前 12 个属性键
        if (fieldList.isEmpty()) {
            List<Map<String, Object>> objRows = jdbc.queryForList(
                    "SELECT a.attr_key FROM ont_attribute a JOIN ont_object_type o ON a.object_type_id = o.id WHERE o.code = ? ORDER BY a.sort_order LIMIT 12",
                    objectName);
            for (Map<String, Object> r : objRows) {
                fieldList.add(String.valueOf(r.get("attr_key")));
            }
        }
        String apiPath = "/api/ontology/" + lower + "/query";
        // 生成基础 SPARQL 查询模板：查询默认 ABox 图中该类实例的 label 与属性三元组
        String sparql = "PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n" +
                "PREFIX om: <urn:ontology:meta#>\n" +
                "SELECT ?s ?label ?p ?o WHERE {\n" +
                "  GRAPH <urn:ontology:abox:default> {\n" +
                "    ?s a <urn:ontology:class:" + objectName + "> .\n" +
                "    OPTIONAL { ?s rdfs:label ?label }\n" +
                "    OPTIONAL { ?s ?p ?o }\n" +
                "  }\n" +
                "} LIMIT 100";
        // 构造 API 定义：GET 分页查询，参数含 page/size/keyword
        Map<String, Object> apiDef = new LinkedHashMap<>();
        apiDef.put("name", name.isEmpty() ? objectName + "查询接口" : name);
        apiDef.put("method", "GET");
        apiDef.put("path", apiPath);
        apiDef.put("objectType", objectName);
        apiDef.put("params", List.of(
                Map.of("name", "page", "type", "int", "default", 1),
                Map.of("name", "size", "type", "int", "default", 20),
                Map.of("name", "keyword", "type", "string", "required", false)));
        apiDef.put("response", Map.of("code", "0", "data", Map.of("total", "number", "items", fieldList)));

        // 构造 Agent 图：开始 → 本体查询 → 结果解释 → 结束
        Map<String, Object> graph = new LinkedHashMap<>();
        List<Map<String, Object>> nodes = new ArrayList<>();
        nodes.add(node("n1", "start", "开始", 60, 120));
        nodes.add(node("n2", "ontology", "本体查询", 280, 120));
        nodes.add(node("n3", "llm", "结果解释", 500, 120));
        nodes.add(node("n4", "end", "结束", 720, 120));
        List<Map<String, Object>> edges = new ArrayList<>();
        edges.add(edge("e1", "n1", "n2"));
        edges.add(edge("e2", "n2", "n3"));
        edges.add(edge("e3", "n3", "n4"));
        graph.put("nodes", nodes);
        graph.put("edges", edges);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scene", name);
        result.put("objectType", objectName);
        result.put("fields", fieldList);
        result.put("apiDef", apiDef);
        result.put("sparql", sparql);
        result.put("agentGraph", graph);
        result.put("compiledAt", new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date()));
        auditService.log("编译本体 DSL", name.isEmpty() ? objectName : name, "成功", "API/SPARQL/Agent 图定义");
        return result;
    }

    /**
     * 构造 Agent 图节点结构。
     *
     * @param id    节点 ID
     * @param type  节点类型（start/ontology/llm/end 等）
     * @param label 节点显示名称
     * @param x     画布 X 坐标
     * @param y     画布 Y 坐标
     * @return 包含 id、type、label、position、config（空 Map）的节点 Map
     */
    private Map<String, Object> node(String id, String type, String label, int x, int y) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", type);
        n.put("label", label);
        Map<String, Object> pos = new LinkedHashMap<>();
        pos.put("x", x);
        pos.put("y", y);
        n.put("position", pos);
        n.put("config", new LinkedHashMap<>());
        return n;
    }

    /**
     * 构造 Agent 图连线结构。
     *
     * @param id     边 ID
     * @param source 起点节点 ID
     * @param target 终点节点 ID
     * @return 包含 id、source、target 的边 Map
     */
    private Map<String, Object> edge(String id, String source, String target) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", id);
        e.put("source", source);
        e.put("target", target);
        return e;
    }

    // ==================== 设备告警研判 ====================

    /**
     * 设备告警智能研判：证据链汇聚 + LLM 研判，失败或无结果时降级到规则模板。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>校验设备名称/编号非空，去除首尾空白；</li>
     *   <li>调用 {@link #collectAlarmEvidence} 汇聚证据链：本体对象类型、属性、关系、启用规则，
     *       图谱节点元数据，以及知识库向量召回片段；</li>
     *   <li>组装请求载荷：device、evidence、默认模型配置、可用模型集合、默认 Embedding 配置、trace_id，
     *       调用 ai-service {@code /api/ai/alarm/judge}（JSON 响应）；</li>
     *   <li>若响应 {@code code == 0} 且 {@code steps} 为非空数组，则采纳 LLM 结果，补充 matched、device、
     *       generatedAt（缺失时）、source="llm+ontology+rules" 与 evidenceSummary；否则记录日志并进入降级；</li>
     *   <li>若 LLM 调用抛异常或无有效结果，则按设备关键字选择内置规则模板：
     *       含“油机/DG”→油机模板，含“光伏/逆变器/PV”→光伏模板，含“储能/ESS”→储能模板，否则通用模板；
     *       并标记 source="rule-template" 与 evidenceSummary；</li>
     *   <li>写入审计日志“设备告警研判”并返回结果。</li>
     * </ol>
     * 副作用：只读数据库；调用 ai-service {@code /api/ai/alarm/judge} 与 {@code /api/ai/recall}；
     * 写入审计日志。异常：{@link BusinessException}——48010（设备名称或编号为空）。
     * 降级：LLM 接口异常仅记录 warn 日志，不影响返回规则模板结果。
     *
     * @param device 设备名称或设备编号（可为空字符串/空白，会被校验）
     * @return 研判结果 Map（包含 matched、device、notice、verdict、summary、actions、steps、info、generatedAt、
     *         source、evidenceSummary 等）
     */
    public Map<String, Object> alarmJudge(String device) {
        String q = device == null ? "" : device.trim();
        if (q.isEmpty()) {
            throw new BusinessException(48010, "请输入设备名称或设备编号");
        }
        // 先汇聚本体/图谱/知识库证据链，作为 LLM 研判输入
        Map<String, Object> evidence = collectAlarmEvidence(q);
        Map<String, Object> result = null;
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("device", q);
            payload.put("evidence", evidence);
            sandbox.authorizeManagedQa(payload);
            if (!sandbox.enabled()) {
                payload.put("model_config", agentService.defaultModelConfig());
                payload.put("model_configs", agentService.usableModelConfigs());
                payload.put("embedding_config", agentService.defaultEmbeddingConfig());
            }
            payload.put("trace_id", ContextUtil.traceId());
            JsonNode node = aiClient.postJsonRaw("/api/ai/alarm/judge", payload);
            // 仅当返回成功且存在非空 steps 时采纳 LLM 研判结果
            if (node.path("code").asInt(-1) == 0 && node.path("steps").isArray() && node.path("steps").size() > 0) {
                result = JsonUtil.mapper().convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                });
                // 移除接口包装字段，补充业务标记字段
                result.remove("code");
                result.remove("message");
                result.put("matched", true);
                result.put("device", q);
                if (!result.containsKey("generatedAt") || String.valueOf(result.get("generatedAt")).isBlank()) {
                    result.put("generatedAt", now());
                }
                result.put("source", "llm+ontology+rules");
                result.put("evidenceSummary", evidenceSummary(evidence));
            } else {
                log.info("alarm judge LLM fallback: {}", node.path("message").asText(""));
            }
        } catch (Exception e) {
            // LLM 调用失败：记录警告并走规则模板降级
            log.warn("alarm judge LLM call failed, fallback to rule template: {}", e.getMessage());
        }
        // 降级分支：按设备类型关键字选择内置六步规则模板
        if (result == null) {
            if (q.contains("油机") || q.toUpperCase().contains("DG")) {
                result = judgeDiesel(q);
            } else if (q.contains("光伏") || q.contains("逆变器") || q.toUpperCase().contains("PV")) {
                result = judgePv(q);
            } else if (q.contains("储能") || q.toUpperCase().contains("ESS")) {
                result = judgeStorage(q);
            } else {
                result = judgeGeneric(q);
            }
            result.put("source", "rule-template");
            result.put("evidenceSummary", evidenceSummary(evidence));
        }
        auditService.log("设备告警研判", q, "成功", String.valueOf(result.get("verdict")));
        return result;
    }

    /**
     * 获取当前时间字符串，格式 {@code yyyy-MM-dd HH:mm:ss}。
     *
     * @return 当前时间格式化字符串
     */
    private String now() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date());
    }

    /**
     * 汇聚本体对象/属性/关系/规则、图谱节点与知识库片段，作为 LLM 研判证据链输入。
     * <p>
     * 证据链构成：
     * <ul>
     *   <li>根据设备关键字推断本体对象类型：油机→DieselGen、光伏/逆变器/PV→PvStation、储能/ESS→StorageCabinet，
     *       否则回退 Device；</li>
     *   <li>{@code objects}：查询 {@code ont_object_type}（按 code 或名称模糊匹配，最多 3 个），
     *       并附带每个对象的 {@code ont_attribute} 属性（前 20 个）、{@code ont_relation} 关系（前 12 个）、
     *       已启用且领域匹配的 {@code ont_rule} 规则（前 12 个）；</li>
     *   <li>{@code graphNodes}：从 {@code graph_node_meta} 中按 label 或 props_json 模糊匹配设备关键字，最多 8 个节点；</li>
     *   <li>{@code knowledgeHits}：以“设备 + 告警 处置 运维手册”为查询、当前租户所有知识空间为范围、
     *       topK=3、threshold=0.0，调用 ai-service {@code /api/ai/recall} 召回知识片段（内容截断到 300 字）。</li>
     * </ul>
     * 降级：知识召回阶段任何异常（如 Embedding 未配置、向量库不可用）都会被捕获并忽略，此时证据链中不含
     * {@code knowledgeHits}。本方法只读数据库与调用 ai-service，无写操作。
     *
     * @param q 设备名称或编号（已去空白）
     * @return 证据链 Map：device、inferredObjectType、objects、graphNodes、knowledgeHits（可选）
     */
    private Map<String, Object> collectAlarmEvidence(String q) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        String upper = q.toUpperCase();
        String objectType;
        String objectLabel;
        // 根据设备关键字推断本体对象类型与中文标签
        if (q.contains("油机") || upper.contains("DG")) {
            objectType = "DieselGen";
            objectLabel = "油机";
        } else if (q.contains("光伏") || q.contains("逆变器") || upper.contains("PV")) {
            objectType = "PvStation";
            objectLabel = "光伏";
        } else if (q.contains("储能") || upper.contains("ESS")) {
            objectType = "StorageCabinet";
            objectLabel = "储能";
        } else {
            objectType = "Device";
            objectLabel = "设备";
        }
        evidence.put("device", q);
        evidence.put("inferredObjectType", objectType);

        // 托管研判只读取对象、关系和规则的结构信息，不外发自由文本描述、表达式、图谱原始属性等内容。
        boolean managed = sandbox.managedQa();
        List<Map<String, Object>> objectRows = jdbc.queryForList(
                "SELECT id, code, name, parent" + (managed ? "" : ", description") +
                        " FROM ont_object_type WHERE code = ? OR name LIKE ? OR name LIKE ? ORDER BY id LIMIT 3",
                objectType, "%" + objectLabel + "%", "%" + objectType + "%");
        List<Map<String, Object>> objects = new ArrayList<>();
        for (Map<String, Object> row : objectRows) {
            Map<String, Object> obj = new LinkedHashMap<>();
            long id = ((Number) row.get("id")).longValue();
            String code = String.valueOf(row.get("code"));
            obj.put("code", code);
            obj.put("name", row.get("name"));
            obj.put("parent", row.get("parent"));
            if (!managed) obj.put("description", row.get("description"));
            // 对象属性（前 20 个）
            obj.put("attributes", jdbc.queryForList(
                    "SELECT attr_key, name, base_type, required_flag" + (managed ? "" : ", rule_expr, description") +
                            " FROM ont_attribute WHERE object_type_id = ? ORDER BY sort_order LIMIT 20",
                    id));
            // 对象作为主语或宾语的关系（前 12 个）
            obj.put("relations", jdbc.queryForList(
                    "SELECT relation_key, name, subject_type, object_type, cardinality" + (managed ? "" : ", description") +
                            " FROM ont_relation WHERE subject_type = ? OR object_type = ? ORDER BY id LIMIT 12",
                    code, code));
            // 已启用且属于该领域（或通用领域）的规则（前 12 个）
            obj.put("rules", jdbc.queryForList(
                    "SELECT name, rule_type, level" + (managed ? "" : ", expression, fail_msg, description") +
                            " FROM ont_rule WHERE enabled = 1 AND (domain_type = ? OR domain_type = '' OR domain_type IS NULL) ORDER BY id LIMIT 12",
                    code));
            objects.add(obj);
        }
        evidence.put("objects", objects);

        // 图谱节点证据：按设备关键字模糊匹配 label 或属性 JSON
        String like = "%" + q + "%";
        List<Map<String, Object>> nodeRows = jdbc.queryForList(
                "SELECT node_type, label" + (managed ? "" : ", node_uri, props_json") +
                        " FROM graph_node_meta WHERE tenant_id = ? AND (label LIKE ? OR props_json LIKE ?) ORDER BY id LIMIT 8",
                ContextUtil.tenantId(), like, like);
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (Map<String, Object> r : nodeRows) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("nodeType", r.get("node_type"));
            n.put("label", r.get("label"));
            if (!managed) {
                n.put("nodeUri", r.get("node_uri"));
                n.put("props", JsonUtil.parseMap(String.valueOf(r.get("props_json") == null ? "" : r.get("props_json"))));
            }
            nodes.add(n);
        }
        evidence.put("graphNodes", nodes);

        // 知识库向量召回证据（失败时降级忽略）
        try {
            List<Long> spaceIds = jdbc.queryForList("SELECT id FROM kb_space WHERE tenant_id = ?", Long.class, ContextUtil.tenantId());
            Map<String, Object> recallPayload = new LinkedHashMap<>();
            recallPayload.put("query", q + " 告警 处置 运维手册");
            recallPayload.put("space_ids", spaceIds);
            recallPayload.put("top_k", 3);
            recallPayload.put("threshold", 0.0);
            recallPayload.put("tenant_id", ContextUtil.tenantId());
            sandbox.authorizeManagedQa(recallPayload);
            if (!sandbox.enabled()) recallPayload.put("embedding_config", agentService.defaultEmbeddingConfig());
            JsonNode recall = aiClient.postJsonRaw("/api/ai/recall", recallPayload);
            if (recall.path("code").asInt(-1) == 0) {
                List<Map<String, Object>> kb = new ArrayList<>();
                for (JsonNode h : recall.path("hits")) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("docId", h.path("doc_id").asLong());
                    item.put("spaceId", h.path("space_id").asLong());
                    item.put("score", h.path("score").asDouble());
                    String content = h.path("content").asText("");
                    // 知识片段内容截断到 300 字符，控制证据体积
                    item.put("content", content.length() > 300 ? content.substring(0, 300) : content);
                    kb.add(item);
                }
                evidence.put("knowledgeHits", kb);
            }
        } catch (Exception ignored) {
            // Embedding 未配置或向量库不可用时忽略知识证据
        }
        return evidence;
    }

    /**
     * 生成证据链摘要文本，用于研判结果展示。
     * <p>
     * 统计证据链中的本体对象数、规则条数（累加各对象的 rules 数量）、图谱节点数与知识片段数，
     * 拼装为“本体对象 N 个 · 规则 N 条 · 图谱节点 N 个 · 知识片段 N 条”。
     *
     * @param evidence 证据链 Map
     * @return 中文摘要字符串
     */
    private String evidenceSummary(Map<String, Object> evidence) {
        int objectCount = 0;
        int ruleCount = 0;
        Object objects = evidence.get("objects");
        if (objects instanceof List<?>) {
            objectCount = ((List<?>) objects).size();
            // 累加每个本体对象下挂的规则数量
            for (Object o : (List<?>) objects) {
                if (o instanceof Map<?, ?> && ((Map<?, ?>) o).get("rules") instanceof List<?>) {
                    ruleCount += ((List<?>) ((Map<?, ?>) o).get("rules")).size();
                }
            }
        }
        int nodeCount = evidence.get("graphNodes") instanceof List<?> ? ((List<?>) evidence.get("graphNodes")).size() : 0;
        int kbCount = evidence.get("knowledgeHits") instanceof List<?> ? ((List<?>) evidence.get("knowledgeHits")).size() : 0;
        return "本体对象 " + objectCount + " 个 · 规则 " + ruleCount + " 条 · 图谱节点 " + nodeCount + " 个 · 知识片段 " + kbCount + " 条";
    }

    /**
     * 构造规则模板研判结果的基础字段。
     *
     * @param device  设备名称/编号
     * @param notice  识别说明（告知按哪类设备模板研判）
     * @param verdict 研判结论
     * @param summary 结论摘要
     * @param actions 处置建议动作列表
     * @return 包含 matched=true、device、notice、verdict、summary、actions、generatedAt 的基础结果 Map
     */
    private Map<String, Object> baseResult(String device, String notice, String verdict, String summary, List<String> actions) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("matched", true);
        r.put("device", device);
        r.put("notice", notice);
        r.put("verdict", verdict);
        r.put("summary", summary);
        r.put("actions", actions);
        r.put("generatedAt", new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date()));
        return r;
    }

    /**
     * 构造研判六步分析中的单个步骤对象。
     *
     * @param key      步骤标识（signal/performance/topology/rules/cause/action）
     * @param title    步骤标题
     * @param subtitle 步骤副标题
     * @param summary  步骤结论摘要
     * @param kv       键值对列表，为 null 时转为空列表
     * @param metrics  指标列表，为 null 时转为空列表
     * @return 包含 key、title、subtitle、status="done"、summary、kv、metrics 的步骤 Map
     */
    private Map<String, Object> step(String key, String title, String subtitle, String summary, List<Map<String, Object>> kv,
                                     List<Map<String, Object>> metrics) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("key", key);
        s.put("title", title);
        s.put("subtitle", subtitle);
        s.put("status", "done");
        s.put("summary", summary);
        s.put("kv", kv == null ? new ArrayList<>() : kv);
        s.put("metrics", metrics == null ? new ArrayList<>() : metrics);
        return s;
    }

    /**
     * 构造键值对展示项。
     *
     * @param label 标签
     * @param value 值
     * @return 包含 label、value 的 Map
     */
    private Map<String, Object> kv(String label, String value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("value", value);
        return m;
    }

    /**
     * 构造指标展示项。
     *
     * @param label 指标名称
     * @param value 指标值
     * @param unit  单位
     * @return 包含 label、value、unit 的 Map
     */
    private Map<String, Object> metric(String label, String value, String unit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("value", value);
        m.put("unit", unit);
        return m;
    }

    /**
     * 油机告警规则模板（LLM 研判不可用时的降级分支）。
     * <p>
     * 基于预置油机故障案例构造六步研判结果（信号识别→性能分析→拓扑关联→规则匹配→根因推理→处置建议），
     * 不访问数据库与外部服务，仅返回静态模板数据。
     *
     * @param q 设备名称/编号（原始输入）
     * @return 包含基础结果字段、info 与 steps 的油机研判结果
     */
    private Map<String, Object> judgeDiesel(String q) {
        Map<String, Object> r = baseResult(q, "识别为「油机」告警，按油机本体与设备性能数据进行研判", "输出功率偏低，建议现场检查",
                "云控油机 DG003 告警「输出功率低」与历史油耗、负载率特征一致，优先排查燃油供给与进气系统，其次检查负载分配。",
                List.of("现场检查燃油液位与油路滤芯", "核对控制器输出功率设定与负载分配", "观察 30 分钟确认是否恢复", "若持续低于阈值 80% 派发维保工单"));
        // 构造油机告警六步分析模板
        List<Map<String, Object>> steps = new ArrayList<>();
        steps.add(step("signal", "告警信号识别", "Alarm · 本体对象匹配", "匹配到油机对象 DG003，告警类型为「输出功率低」，级别：重要，发生时间 2026-12-12 09:12。",
                List.of(kv("告警编号", "A-2298"), kv("告警类型", "输出功率低"), kv("严重级别", "重要"), kv("关联设备", "DG003 云控油机")), null));
        steps.add(step("performance", "设备性能分析", "时序指标 · 近 24 小时", "近 24 小时平均输出功率 18.6kW，较额定值偏低 42%；油耗 5.2L/h 正常，电池电压 24.1V 正常。",
                List.of(kv("额定功率", "32 kW"), kv("当前功率", "18.6 kW"), kv("负载率", "58%"), kv("运行时长", "126 h")),
                List.of(metric("功率偏差", "-42", "%"), metric("油耗", "5.2", "L/h"), metric("电池电压", "24.1", "V"))));
        steps.add(step("topology", "拓扑关联分析", "Site → Device → Alarm", "DG003 挂载于点位 P0021（南京江宁备电点），同点位储能柜 ESS-02 处于放电状态，油机未承担主供负载。",
                List.of(kv("所属点位", "P0021 南京江宁备电点"), kv("同点位设备", "储能柜 ESS-02"), kv("关联项目", "PR012 智慧能源一期")), null));
        steps.add(step("rules", "标准规则匹配", "运维手册 · 知识库", "命中《柴油发电机保养规程》第 4.2 条：输出功率持续低于额定 80% 时，应检查燃油供给、进气滤芯与负载分配。",
                List.of(kv("命中条款", "柴油发电机保养规程 4.2"), kv("相似度", "0.88"), kv("历史案例", "DG002 同类告警 2 次")), null));
        steps.add(step("cause", "根因推理", "证据链聚合", "综合判断：燃油滤芯堵塞或负载分配不合理导致输出功率偏低；控制器参数漂移为次要可能。",
                List.of(kv("首要原因", "燃油滤芯堵塞（置信度 0.82）"), kv("次要原因", "负载分配不合理（置信度 0.64）"), kv("排除项", "电池电压异常")), null));
        steps.add(step("action", "处置建议", "工单 · 通知", "建议 2 小时内现场检查燃油与负载，必要时更换滤芯并派发维保工单；处理完成后复核功率曲线。",
                List.of(kv("建议响应时限", "2 小时"), kv("建议工单", "WO-油机功率异常处置"), kv("通知对象", "运维值班 / 工程师甲")), null));
        r.put("info", List.of(kv("设备名称", "云控油机 DG003"), kv("设备类型", "油机 DieselGen"), kv("所属点位", "P0021 南京江宁备电点"), kv("数据来源", "告警本体 + 设备性能数据")));
        r.put("steps", steps);
        return r;
    }

    /**
     * 光伏逆变器告警规则模板（LLM 研判不可用时的降级分支）。
     * <p>
     * 基于预置光伏逆变器散热故障案例构造六步研判结果，不访问数据库与外部服务，仅返回静态模板数据。
     *
     * @param q 设备名称/编号（原始输入）
     * @return 包含基础结果字段、info 与 steps 的光伏研判结果
     */
    private Map<String, Object> judgePv(String q) {
        Map<String, Object> r = baseResult(q, "识别为「光伏逆变器」告警，按光伏本体与逆变器运行数据进行研判", "散热异常导致过温，建议清理散热并降载",
                "光伏逆变器 PV-0088 告警「散热风扇转速异常」引起直流侧过温，当前发电量下降 12%，建议立即清理散热通道并检查风扇供电。",
                List.of("清理逆变器散热片与防尘网", "检查风扇供电与转速反馈", "降载运行 30 分钟观察温度", "温度持续高于 65℃ 派发检修工单"));
        // 构造光伏告警六步分析模板
        List<Map<String, Object>> steps = new ArrayList<>();
        steps.add(step("signal", "告警信号识别", "Alarm · 本体对象匹配", "匹配到光伏设备 PV-0088，告警类型为「散热风扇转速异常」，级别：严重，发生时间 2026-12-12 09:40。",
                List.of(kv("告警编号", "A-2307"), kv("告警类型", "散热风扇转速异常"), kv("严重级别", "严重"), kv("关联设备", "PV-0088 光伏逆变器")), null));
        steps.add(step("performance", "设备性能分析", "时序指标 · 近 24 小时", "逆变器转换效率由 97.8% 降至 95.1%，机内温度 68℃（阈值 65℃），风扇转速 820rpm（额定 1800rpm）。",
                List.of(kv("转换效率", "95.1%"), kv("机内温度", "68 ℃"), kv("风扇转速", "820 rpm"), kv("直流侧电压", "612 V")),
                List.of(metric("效率下降", "-2.7", "%"), metric("温度超限", "+3", "℃"), metric("转速偏差", "-54", "%"))));
        steps.add(step("topology", "拓扑关联分析", "Site → Device → Alarm", "PV-0088 挂载于点位 P0088（苏州工业园区光储站），与储能柜 ESS-02 共同构成光储协同场景。",
                List.of(kv("所属点位", "P0088 苏州工业园区光储站"), kv("关联项目", "PR019 物流园光储充一体化"), kv("同点位设备", "储能柜 ESS-02")), null));
        steps.add(step("rules", "标准规则匹配", "设备手册 · 知识库", "命中《光伏逆变器运维指南》第 3.4 条：风扇转速低于额定 60% 或机内温度超过 65℃ 时应降载并检查散热系统。",
                List.of(kv("命中条款", "光伏逆变器运维指南 3.4"), kv("相似度", "0.91"), kv("历史案例", "PV-0071 风扇故障 1 次")), null));
        steps.add(step("cause", "根因推理", "证据链聚合", "综合判断：散热风扇供电或轴承故障导致转速不足，叠加防尘网堵塞引起机内温度超限。",
                List.of(kv("首要原因", "风扇转速不足（置信度 0.89）"), kv("次要原因", "防尘网堵塞（置信度 0.58）"), kv("排除项", "直流侧短路")), null));
        steps.add(step("action", "处置建议", "工单 · 通知", "建议立即降载至 70%，现场清理散热通道并检查风扇供电；若转速仍低于 60% 则更换风扇组件。",
                List.of(kv("建议响应时限", "1 小时"), kv("建议工单", "WO-逆变器散热处置"), kv("通知对象", "光伏运维 / 工程师丙")), null));
        r.put("info", List.of(kv("设备名称", "光伏逆变器 PV-0088"), kv("设备类型", "光伏站点 PvStation"), kv("所属点位", "P0088 苏州工业园区光储站"), kv("数据来源", "告警本体 + 设备性能数据")));
        r.put("steps", steps);
        return r;
    }

    /**
     * 储能柜告警规则模板（LLM 研判不可用时的降级分支）。
     * <p>
     * 基于预置储能柜过温故障案例构造六步研判结果，不访问数据库与外部服务，仅返回静态模板数据。
     *
     * @param q 设备名称/编号（原始输入）
     * @return 包含基础结果字段、info 与 steps 的储能研判结果
     */
    private Map<String, Object> judgeStorage(String q) {
        Map<String, Object> r = baseResult(q, "识别为「储能柜」告警，按储能本体与温控/电池数据进行研判", "温控散热不足，建议降功率并检查风扇",
                "储能柜 ESS-02 告警「过温告警」，当前柜内温度 41.5℃、SOC 72%，PCS 输出功率 45kW，建议降低充放电倍率并检查散热风扇。",
                List.of("降低 PCS 输出功率至 60% 以下", "检查柜内风扇与空调运行状态", "核查电池簇温差与 BMS 告警", "温度回落至 35℃ 以下后恢复满载"));
        // 构造储能告警六步分析模板
        List<Map<String, Object>> steps = new ArrayList<>();
        steps.add(step("signal", "告警信号识别", "Alarm · 本体对象匹配", "匹配到储能柜 ESS-02，告警类型为「过温告警」，级别：重要，发生时间 2026-12-12 08:55。",
                List.of(kv("告警编号", "A-2290"), kv("告警类型", "过温告警"), kv("严重级别", "重要"), kv("关联设备", "ESS-02 储能柜")), null));
        steps.add(step("performance", "设备性能分析", "时序指标 · 近 24 小时", "柜内温度 41.5℃（阈值 38℃），SOC 72%，PCS 功率 45kW，电池簇最大温差 6.2℃。",
                List.of(kv("柜内温度", "41.5 ℃"), kv("SOC", "72%"), kv("PCS 功率", "45 kW"), kv("电池簇温差", "6.2 ℃")),
                List.of(metric("温度超限", "+3.5", "℃"), metric("SOC", "72", "%"), metric("输出功率", "45", "kW"))));
        steps.add(step("topology", "拓扑关联分析", "Site → Device → Alarm", "ESS-02 挂载于点位 P0088，当前处于峰段放电窗口，负载率较高。",
                List.of(kv("所属点位", "P0088 苏州工业园区光储站"), kv("当前时段", "峰段 18:00-21:00"), kv("关联电价方案", "分时电价 2026-12")), null));
        steps.add(step("rules", "标准规则匹配", "运维手册 · 知识库", "命中《储能系统运维手册》第 5.1 条：柜内温度超过 38℃ 应降低充放电倍率并检查散热系统。",
                List.of(kv("命中条款", "储能系统运维手册 5.1"), kv("相似度", "0.90"), kv("历史案例", "ESS-01 过温告警 2 次")), null));
        steps.add(step("cause", "根因推理", "证据链聚合", "综合判断：峰段高倍率放电叠加柜内散热风扇效率下降，导致柜内温度超限。",
                List.of(kv("首要原因", "散热风扇效率下降（置信度 0.84）"), kv("次要原因", "高倍率放电（置信度 0.71）"), kv("排除项", "电芯内部短路")), null));
        steps.add(step("action", "处置建议", "工单 · 通知", "建议将 PCS 功率降至 60%，检查柜内风扇与空调，并复核 BMS 温差告警；温度恢复后再逐步提升功率。",
                List.of(kv("建议响应时限", "30 分钟"), kv("建议工单", "WO-储能柜过温处置"), kv("通知对象", "储能运维 / 工程师乙")), null));
        r.put("info", List.of(kv("设备名称", "储能柜 ESS-02"), kv("设备类型", "储能柜 StorageCabinet"), kv("所属点位", "P0088 苏州工业园区光储站"), kv("数据来源", "告警本体 + 设备性能数据")));
        r.put("steps", steps);
        return r;
    }

    /**
     * 通用告警规则模板（未识别设备类型时的兜底降级分支）。
     * <p>
     * 生成通用六步研判分析，提示补充设备类型、告警详情与运行数据，不访问数据库与外部服务。
     *
     * @param q 设备名称/编号（原始输入）
     * @return 包含基础结果字段、info 与 steps 的通用研判结果
     */
    private Map<String, Object> judgeGeneric(String q) {
        Map<String, Object> r = baseResult(q, "未命中典型故障案例，已按通用告警研判流程生成六步分析", "待补充设备运行数据后进一步确认",
                "设备「" + q + "」未匹配到预置典型故障案例，建议补充设备类型、告警类型与近 24 小时运行数据后重新研判。",
                List.of("确认设备类型与告警详情", "补充近 24 小时运行指标", "核对所属点位与关联项目", "必要时转人工诊断"));
        // 构造通用告警六步分析模板
        List<Map<String, Object>> steps = new ArrayList<>();
        steps.add(step("signal", "告警信号识别", "Alarm · 通用匹配", "已接收设备「" + q + "」的研判请求，未匹配到预置告警模板。",
                List.of(kv("输入设备", q), kv("匹配结果", "通用模板"), kv("告警级别", "待确认")), null));
        steps.add(step("performance", "设备性能分析", "时序指标", "缺少该设备近 24 小时运行指标，建议接入时序库后自动分析。",
                List.of(kv("指标完整度", "0%"), kv("数据来源", "待接入")), null));
        steps.add(step("topology", "拓扑关联分析", "本体图谱", "请确认设备所属点位与项目关系，以便关联同点位设备与历史告警。",
                List.of(kv("所属点位", "待确认"), kv("关联项目", "待确认")), null));
        steps.add(step("rules", "标准规则匹配", "知识库", "建议在知识库中补充该设备类型的运维手册与故障处置条款。",
                List.of(kv("命中条款", "无"), kv("知识库建议", "上传设备手册")), null));
        steps.add(step("cause", "根因推理", "证据链聚合", "当前证据不足，暂不给出确定性根因结论。",
                List.of(kv("结论", "待补充数据"), kv("置信度", "—")), null));
        steps.add(step("action", "处置建议", "人工复核", "建议运维人员确认告警详情并补充设备数据，必要时使用智能问答检索相关手册。",
                List.of(kv("建议响应时限", "4 小时"), kv("建议动作", "人工复核")), null));
        r.put("info", List.of(kv("设备名称", q), kv("设备类型", "未识别"), kv("数据来源", "通用研判模板")));
        r.put("steps", steps);
        return r;
    }
}
