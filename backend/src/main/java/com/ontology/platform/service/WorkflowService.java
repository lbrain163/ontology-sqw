package com.ontology.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 工作流服务：工作流定义/版本管理、图定义校验与发布、试运行与恢复、人工审核、定时/事件调度与重试、运行统计。
 * <p>
 * 核心职责：
 * <ul>
 *   <li>图定义管理：列表/详情/保存/删除（{@code wf_def}），保存时解析并校验 Cron 表达式、计算下次调度时间；</li>
 *   <li>图校验 {@link #validateGraph}：校验节点 id 唯一性、唯一开始节点、结束节点、连线端点存在性、
 *       条件节点分支目标及默认目标、孤立不可达节点；</li>
 *   <li>版本发布 {@link #publishDef}：校验图后生成递增版本号写入 {@code wf_version}，将定义状态置为“已发布”，
 *       并同步创建/更新一个绑定的对话智能体（{@code biz_agent}）；</li>
 *   <li>试运行/恢复 {@link #runStream}/{@link #resumeApproval}：创建 {@code wf_run}，通过 ai-service
 *       {@code /api/ai/workflow/run} 或 {@code /api/ai/workflow/resume} 以 SSE 流式执行工作流图，
 *       并在事件回调中持久化节点运行记录 {@code wf_node_run}、人工审核待办 {@code wf_approval} 与运行状态；</li>
 *   <li>调度与事件触发：{@link #runDueSchedules} 扫描到期定时工作流并异步执行，{@link #triggerEvent} 按事件键
 *       触发所有启用事件的工作流；{@link #runWithRetries} 按配置的最大重试次数与间隔重试失败运行；</li>
 *   <li>人工审核：{@link #listApprovals} 查询待办，{@link #resumeApproval} 处理通过/驳回并在通过时恢复执行；</li>
 *   <li>运行查询与统计：{@link #listRuns}、{@link #nodeRuns}、{@link #runDetail}、{@link #stats}。</li>
 * </ul>
 * 主要依赖：
 * <ul>
 *   <li>{@link JdbcTemplate}：访问 {@code wf_def}、{@code wf_version}、{@code wf_run}、{@code wf_node_run}、
 *       {@code wf_approval}、{@code biz_agent}；</li>
 *   <li>{@link AiServiceClient}：SSE 调用 ai-service 工作流执行/恢复接口；</li>
 *   <li>{@link AuditService}：记录保存、发布、删除、试运行、审核、重试耗尽、事件触发等审计日志；</li>
 *   <li>{@link ModelConfigService}：试运行时注入 {@code model_config}/{@code model_configs}/{@code embedding_config}。</li>
 * </ul>
 * 涉及数据表：{@code wf_def}、{@code wf_version}、{@code wf_run}、{@code wf_node_run}、{@code wf_approval}、
 * {@code biz_agent}、{@code audit_log}。
 * 外部服务/API：ai-service {@code /api/ai/workflow/run}（SSE）、{@code /api/ai/workflow/resume}（SSE）。
 * 并发说明：使用守护线程缓存线程池 {@code wf-trigger} 异步执行定时/事件触发任务；
 * 通过 {@code runningScheduledDefs} 集合防止同一工作流定义的定时调度并发重入。
 */
@Service
public class WorkflowService {

    /** 日志记录器，用于记录工作流事件处理异常、调度 Cron 无效、触发失败等日志。 */
    private static final Logger log = LoggerFactory.getLogger(WorkflowService.class);
    /** JSON 映射器（复用全局配置），用于读写 SSE 事件 JSON 与构造审批载荷。 */
    private static final ObjectMapper MAPPER = JsonUtil.mapper();

    /** JDBC 模板，用于访问工作流定义、版本、运行、节点运行、审核与智能体表。 */
    private final JdbcTemplate jdbc;
    private final PublicSandbox sandbox;
    /** AI 服务客户端，用于以 SSE 方式调用工作流执行/恢复接口。 */
    private final AiServiceClient aiClient;
    /** 审计服务，用于记录工作流相关操作日志。 */
    private final AuditService auditService;
    /** 模型配置服务，用于试运行时解析并注入模型/Embedding 配置。 */
    private final ModelConfigService modelConfigService;
    /** 异步触发执行器：守护线程缓存线程池，用于执行定时调度与事件触发的工作流运行。 */
    private final ExecutorService triggerExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "wf-trigger");
        t.setDaemon(true);
        return t;
    });
    /** 正在执行定时调度的工作流定义 ID 集合，用于防止同一调度定义并发重入。 */
    private final Set<Long> runningScheduledDefs = ConcurrentHashMap.newKeySet();
    /** 时间戳格式化器：{@code yyyy-MM-dd HH:mm:ss}，用于 next_run_at 的写入格式。 */
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 构造工作流服务。
     *
     * @param jdbc               JDBC 模板
     * @param aiClient           AI 服务客户端
     * @param auditService       审计服务
     * @param modelConfigService 模型配置服务
     */
    public WorkflowService(JdbcTemplate jdbc, AiServiceClient aiClient, AuditService auditService,
                           ModelConfigService modelConfigService, PublicSandbox sandbox) {
        this.jdbc = jdbc;
        this.sandbox = sandbox;
        this.aiClient = aiClient;
        this.auditService = auditService;
        this.modelConfigService = modelConfigService;
    }

    // ==================== 图定义 ====================

    /**
     * 查询工作流定义列表。
     * <p>
     * 联表统计每个定义的运行次数（{@code wf_run}）、最新版本号（{@code wf_version}），
     * 并关联查询首个绑定智能体的 id/名称（{@code biz_agent}）；将 {@code graph_json} 解析为结构化 Map，
     * 同时返回调度配置（Cron、启用状态、下次/上次运行时间）、事件配置、重试与超时配置。
     * 只读操作，无副作用。
     *
     * @return 工作流定义列表（按 id 升序）
     */
    public List<Map<String, Object>> listDefs() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT d.*, DATE_FORMAT(d.updated_at, '%Y-%m-%d %H:%i:%s') AS updated_at, " +
                        "DATE_FORMAT(d.next_run_at, '%Y-%m-%d %H:%i:%s') AS next_run_fmt, " +
                        "DATE_FORMAT(d.last_run_at, '%Y-%m-%d %H:%i:%s') AS last_run_fmt, " +
                        "(SELECT COUNT(*) FROM wf_run r WHERE r.def_id = d.id) AS runs_count, " +
                        "(SELECT version FROM wf_version v WHERE v.def_id = d.id ORDER BY v.id DESC LIMIT 1) AS latest_version, " +
                        "(SELECT a.id FROM biz_agent a WHERE a.workflow_def_id = d.id ORDER BY a.id LIMIT 1) AS agent_id, " +
                        "(SELECT a.name FROM biz_agent a WHERE a.workflow_def_id = d.id ORDER BY a.id LIMIT 1) AS agent_name " +
                        "FROM wf_def d ORDER BY d.id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("code", r.get("code"));
            m.put("name", r.get("name"));
            m.put("type", r.get("type"));
            m.put("desc", r.get("description"));
            m.put("description", r.get("description"));
            m.put("status", r.get("status"));
            m.put("graph", JsonUtil.parseMap(String.valueOf(r.get("graph_json") == null ? "" : r.get("graph_json"))));
            m.put("graphJson", r.get("graph_json"));
            m.put("runsCount", r.get("runs_count"));
            m.put("latestVersion", r.get("latest_version") == null ? "" : r.get("latest_version"));
            m.put("agentId", r.get("agent_id"));
            m.put("agentName", r.get("agent_name") == null ? "" : r.get("agent_name"));
            m.put("scheduleCron", r.get("schedule_cron") == null ? "" : r.get("schedule_cron"));
            m.put("scheduleEnabled", r.get("schedule_enabled") != null && ((Number) r.get("schedule_enabled")).intValue() == 1);
            m.put("nextRunAt", r.get("next_run_fmt") == null ? "" : r.get("next_run_fmt"));
            m.put("lastRunAt", r.get("last_run_fmt") == null ? "" : r.get("last_run_fmt"));
            m.put("eventKey", r.get("event_key") == null ? "" : r.get("event_key"));
            m.put("eventEnabled", r.get("event_enabled") != null && ((Number) r.get("event_enabled")).intValue() == 1);
            m.put("maxRetries", r.get("max_retries") == null ? 0 : r.get("max_retries"));
            m.put("retryIntervalSec", r.get("retry_interval_sec") == null ? 5 : r.get("retry_interval_sec"));
            m.put("timeoutSec", r.get("timeout_sec") == null ? 0 : r.get("timeout_sec"));
            m.put("updatedAt", r.get("updated_at"));
            result.add(m);
        }
        return result;
    }

    /**
     * 查询单个工作流定义详情，包含版本历史与最近运行记录。
     * <p>
     * 读取 {@code wf_def} 并格式化 next_run_at/last_run_at；查询绑定的首个智能体（{@code biz_agent}，
     * 按 workflow_def_id 匹配）的 id/name/status/workflow_version；附带 {@link #versions} 版本列表与
     * {@link #listRuns} 最近 30 条运行记录。
     * 只读操作，无副作用。
     * 异常：{@link BusinessException}——43000（工作流定义不存在）。
     *
     * @param id 工作流定义 ID
     * @return 工作流定义详情 Map
     */
    public Map<String, Object> getDef(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT d.*, DATE_FORMAT(d.next_run_at, '%Y-%m-%d %H:%i:%s') AS next_run_fmt, " +
                        "DATE_FORMAT(d.last_run_at, '%Y-%m-%d %H:%i:%s') AS last_run_fmt FROM wf_def d WHERE d.id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(43000, "工作流定义不存在");
        }
        Map<String, Object> r = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("code", r.get("code"));
        m.put("name", r.get("name"));
        m.put("type", r.get("type"));
        m.put("desc", r.get("description"));
        m.put("status", r.get("status"));
        // graph_json 解析为结构化图定义
        m.put("graph", JsonUtil.parseMap(String.valueOf(r.get("graph_json") == null ? "" : r.get("graph_json"))));
        m.put("scheduleCron", r.get("schedule_cron") == null ? "" : r.get("schedule_cron"));
        m.put("scheduleEnabled", r.get("schedule_enabled") != null && ((Number) r.get("schedule_enabled")).intValue() == 1);
        m.put("scheduleInputs", JsonUtil.parseMap(String.valueOf(r.get("schedule_inputs_json") == null ? "" : r.get("schedule_inputs_json"))));
        m.put("nextRunAt", r.get("next_run_fmt") == null ? "" : r.get("next_run_fmt"));
        m.put("lastRunAt", r.get("last_run_fmt") == null ? "" : r.get("last_run_fmt"));
        m.put("eventKey", r.get("event_key") == null ? "" : r.get("event_key"));
        m.put("eventEnabled", r.get("event_enabled") != null && ((Number) r.get("event_enabled")).intValue() == 1);
        m.put("maxRetries", r.get("max_retries") == null ? 0 : r.get("max_retries"));
        m.put("retryIntervalSec", r.get("retry_interval_sec") == null ? 5 : r.get("retry_interval_sec"));
        m.put("timeoutSec", r.get("timeout_sec") == null ? 0 : r.get("timeout_sec"));
        // 查询绑定的对话智能体（若有）
        List<Map<String, Object>> agentRows = jdbc.queryForList(
                "SELECT id, name, status, workflow_version FROM biz_agent WHERE workflow_def_id = ? ORDER BY id LIMIT 1", id);
        if (!agentRows.isEmpty()) {
            m.put("agentId", agentRows.get(0).get("id"));
            m.put("agentName", agentRows.get(0).get("name"));
            m.put("agentStatus", agentRows.get(0).get("status"));
            m.put("agentVersion", agentRows.get(0).get("workflow_version"));
        } else {
            m.put("agentId", null);
            m.put("agentName", "");
            m.put("agentStatus", "");
            m.put("agentVersion", "");
        }
        // 附带版本历史与最近 30 条运行记录
        m.put("versions", versions(id));
        m.put("runs", listRuns(id, 30));
        return m;
    }

    /**
     * 保存工作流定义（新建或更新草稿）。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>校验名称非空；解析类型（默认 Agent）、描述、编码（默认 {@code wf_时间戳}）；</li>
     *   <li>解析图定义：优先取 {@code graph}，其次 {@code definition}；若均未传则更新时保留库中原 graph_json，
     *       新建时初始化为 nodes/edges 均为空数组的空图；支持字符串或对象两种形态；</li>
     *   <li>读取已有记录（更新场景），对未在请求体中出现的调度/事件/重试/超时字段沿用原值；</li>
     *   <li>裁剪参数范围：maxRetries ∈ [0,10]、retryIntervalSec ∈ [1,3600]、timeoutSec ∈ [0,3600]；</li>
     *   <li>解析 Cron：Cron 为空则强制关闭定时调度；非空则用 Spring {@code CronExpression} 校验并计算
     *       下次执行时间（仅在 scheduleEnabled 为 true 时写入 next_run_at）；Cron 非法抛 43003；</li>
     *   <li>更新或插入 {@code wf_def}（新建时状态为“草稿”），记录审计日志“保存工作流草稿”，
     *       最后返回 {@link #getDef} 详情。</li>
     * </ol>
     * 副作用：写入/更新 {@code wf_def}，写入审计日志。
     * 异常：{@link BusinessException}——43002（名称为空）、43003（Cron 表达式无效）。
     *
     * @param body 工作流定义请求体：id、name、type、desc/description、code、graph/definition、
     *             scheduleCron、scheduleEnabled、scheduleInputs、eventKey、eventEnabled、
     *             maxRetries、retryIntervalSec、timeoutSec
     * @return 保存后的工作流定义详情（含版本与运行记录）
     */
    public Map<String, Object> saveDef(Map<String, Object> body) {
        long id = JsonUtil.lng(body, "id", 0);
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(43002, "工作流名称不能为空");
        }
        String type = JsonUtil.str(body, "type", "Agent");
        String desc = JsonUtil.str(body, "desc", JsonUtil.str(body, "description", ""));
        String code = JsonUtil.str(body, "code", "wf_" + System.currentTimeMillis());
        // 解析图定义：兼容 graph / definition 两种字段名，兼容字符串与对象两种格式
        Object graphObj = body.get("graph");
        if (graphObj == null) {
            graphObj = body.get("definition");
        }
        String graphJson;
        if (graphObj == null) {
            // 未传图定义：更新时保留原图，新建时初始化为空图
            graphJson = id > 0 ? jdbc.queryForObject("SELECT graph_json FROM wf_def WHERE id = ?", String.class, id) : "{\"nodes\":[],\"edges\":[]}";
        } else if (graphObj instanceof String) {
            graphJson = String.valueOf(graphObj);
        } else {
            graphJson = JsonUtil.toJson(graphObj);
        }
        // 更新场景下读取原记录，用于对未传字段做保留
        Map<String, Object> existing = null;
        if (id > 0) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM wf_def WHERE id = ?", id);
            if (!rows.isEmpty()) {
                existing = rows.get(0);
            }
        }
        // 调度 Cron：请求体未包含时沿用原值，去首尾空白
        String scheduleCron = body.containsKey("scheduleCron")
                ? JsonUtil.str(body, "scheduleCron")
                : (existing == null || existing.get("schedule_cron") == null ? "" : String.valueOf(existing.get("schedule_cron")));
        scheduleCron = scheduleCron.trim();
        // 调度开关：请求体未包含时沿用原值
        boolean scheduleEnabled = body.containsKey("scheduleEnabled")
                ? JsonUtil.bool(body, "scheduleEnabled", false)
                : (existing != null && existing.get("schedule_enabled") != null && ((Number) existing.get("schedule_enabled")).intValue() == 1);
        // 调度输入参数 JSON：支持对象/字符串/空值
        String scheduleInputsJson;
        if (body.containsKey("scheduleInputs")) {
            Object si = body.get("scheduleInputs");
            if (si == null) {
                scheduleInputsJson = "{}";
            } else if (si instanceof String) {
                scheduleInputsJson = String.valueOf(si);
            } else {
                scheduleInputsJson = JsonUtil.toJson(si);
            }
        } else if (existing != null && existing.get("schedule_inputs_json") != null) {
            scheduleInputsJson = String.valueOf(existing.get("schedule_inputs_json"));
        } else {
            scheduleInputsJson = "{}";
        }
        // 事件触发配置：未传时沿用原值
        String eventKey = body.containsKey("eventKey")
                ? JsonUtil.str(body, "eventKey").trim()
                : (existing == null || existing.get("event_key") == null ? "" : String.valueOf(existing.get("event_key")));
        boolean eventEnabled = body.containsKey("eventEnabled")
                ? JsonUtil.bool(body, "eventEnabled", false)
                : (existing != null && existing.get("event_enabled") != null && ((Number) existing.get("event_enabled")).intValue() == 1);
        // 重试与超时配置：未传时沿用原值
        int maxRetries = body.containsKey("maxRetries")
                ? JsonUtil.intVal(body, "maxRetries", 0)
                : (existing != null && existing.get("max_retries") != null ? ((Number) existing.get("max_retries")).intValue() : 0);
        int retryIntervalSec = body.containsKey("retryIntervalSec")
                ? JsonUtil.intVal(body, "retryIntervalSec", 5)
                : (existing != null && existing.get("retry_interval_sec") != null ? ((Number) existing.get("retry_interval_sec")).intValue() : 5);
        int timeoutSec = body.containsKey("timeoutSec")
                ? JsonUtil.intVal(body, "timeoutSec", 0)
                : (existing != null && existing.get("timeout_sec") != null ? ((Number) existing.get("timeout_sec")).intValue() : 0);
        // 参数裁剪到安全范围
        maxRetries = Math.max(0, Math.min(maxRetries, 10));
        retryIntervalSec = Math.max(1, Math.min(retryIntervalSec, 3600));
        timeoutSec = Math.max(0, Math.min(timeoutSec, 3600));
        // 计算下次调度时间：Cron 为空则关闭调度；非空则校验并计算 next
        String nextRunAt = null;
        if (scheduleCron.isEmpty()) {
            scheduleEnabled = false;
        } else {
            try {
                LocalDateTime next = CronExpression.parse(scheduleCron).next(LocalDateTime.now());
                if (scheduleEnabled && next != null) {
                    nextRunAt = next.format(TS_FMT);
                }
            } catch (Exception e) {
                throw new BusinessException(43003, "Cron 表达式无效：" + scheduleCron);
            }
        }
        // lambda 捕获需要 effectively final 的局部变量
        final String finalScheduleCron = scheduleCron;
        final String finalScheduleInputs = scheduleInputsJson;
        final String finalEventKey = eventKey;
        final String finalNextRunAt = nextRunAt;
        final boolean finalScheduleEnabled = scheduleEnabled;
        final boolean finalEventEnabled = eventEnabled;
        final int finalMaxRetries = maxRetries;
        final int finalRetryIntervalSec = retryIntervalSec;
        final int finalTimeoutSec = timeoutSec;
        if (id > 0) {
            // 更新已有定义
            jdbc.update("UPDATE wf_def SET name=?, type=?, description=?, graph_json=?, schedule_cron=?, schedule_enabled=?, " +
                            "schedule_inputs_json=?, next_run_at=?, event_key=?, event_enabled=?, max_retries=?, retry_interval_sec=?, timeout_sec=? WHERE id=?",
                    name, type, desc, graphJson, finalScheduleCron, finalScheduleEnabled ? 1 : 0,
                    finalScheduleInputs, finalNextRunAt, finalEventKey, finalEventEnabled ? 1 : 0,
                    finalMaxRetries, finalRetryIntervalSec, finalTimeoutSec, id);
        } else {
            // 新建定义：初始状态为“草稿”，返回自增主键
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO wf_def (code, name, type, description, status, graph_json, schedule_cron, schedule_enabled, " +
                                "schedule_inputs_json, next_run_at, event_key, event_enabled, max_retries, retry_interval_sec, timeout_sec) " +
                                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, code);
                ps.setString(2, name);
                ps.setString(3, type);
                ps.setString(4, desc);
                ps.setString(5, "草稿");
                ps.setString(6, graphJson);
                ps.setString(7, finalScheduleCron);
                ps.setInt(8, finalScheduleEnabled ? 1 : 0);
                ps.setString(9, finalScheduleInputs);
                ps.setString(10, finalNextRunAt);
                ps.setString(11, finalEventKey);
                ps.setInt(12, finalEventEnabled ? 1 : 0);
                ps.setInt(13, finalMaxRetries);
                ps.setInt(14, finalRetryIntervalSec);
                ps.setInt(15, finalTimeoutSec);
                return ps;
            }, kh);
            id = kh.getKey() == null ? 0 : kh.getKey().longValue();
        }
        auditService.log("保存工作流草稿", name, "成功", "定义 " + id);
        return getDef(id);
    }

    /**
     * 删除工作流定义及其关联数据。
     * <p>
     * 依次删除该定义的全部版本（{@code wf_version}）、定义本身（{@code wf_def}）以及绑定在其上的对话智能体
     * （{@code biz_agent}）；不删除历史运行记录 {@code wf_run}。
     * 副作用：删除上述三张表的记录，并写入审计日志“删除工作流”。
     *
     * @param id 工作流定义 ID
     */
    public void deleteDef(long id) {
        jdbc.update("DELETE FROM wf_version WHERE def_id = ?", id);
        jdbc.update("DELETE FROM wf_def WHERE id = ?", id);
        jdbc.update("DELETE FROM biz_agent WHERE workflow_def_id = ?", id);
        auditService.log("删除工作流", String.valueOf(id), "成功", "同时移除关联对话智能体");
    }

    /**
     * 校验工作流图定义的合法性。
     * <p>
     * 校验项：
     * <ol>
     *   <li>节点列表非空，且每个节点必须有非空 id、id 不可重复；</li>
     *   <li>必须存在且仅存在一个开始节点（type=start），必须存在结束节点（type=end）；</li>
     *   <li>每条连线的 source/target 必须指向已存在的节点；</li>
     *   <li>条件节点（type=condition 或 branch）：其 {@code config.branches[].target} 与
     *       {@code config.defaultTarget/default} 必须存在；将分支目标补充进邻接表；分支目标为空时报错；</li>
     *   <li>从开始节点做 BFS 可达性分析，存在不可达节点（孤立节点）时报错。</li>
     * </ol>
     * 纯计算方法，不访问数据库、无副作用。
     *
     * @param definition 图定义 Map，包含 {@code nodes} 与 {@code edges}；可为 null
     * @return 校验结果：{@code valid}（是否无错误）与 {@code errors}（错误信息列表）
     */
    public Map<String, Object> validateGraph(Map<String, Object> definition) {
        List<String> errors = new ArrayList<>();
        List<Map<String, Object>> nodes = JsonUtil.listOfMaps(definition == null ? null : definition.get("nodes"));
        List<Map<String, Object>> edges = JsonUtil.listOfMaps(definition == null ? null : definition.get("edges"));
        if (nodes.isEmpty()) {
            errors.add("图定义缺少节点");
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("valid", false);
            r.put("errors", errors);
            return r;
        }
        Map<String, Map<String, Object>> nodeMap = new LinkedHashMap<>();
        String startId = null;
        boolean hasEnd = false;
        // 第一轮：校验节点 id、识别开始/结束节点
        for (Map<String, Object> n : nodes) {
            String id = JsonUtil.str(n, "id");
            String type = JsonUtil.str(n, "type").toLowerCase();
            if (id.isEmpty()) {
                errors.add("存在缺少 id 的节点");
                continue;
            }
            if (nodeMap.containsKey(id)) {
                errors.add("节点 id 重复：" + id);
            }
            nodeMap.put(id, n);
            if ("start".equals(type)) {
                if (startId != null) {
                    errors.add("存在多个开始节点");
                }
                startId = id;
            }
            if ("end".equals(type)) {
                hasEnd = true;
            }
        }
        if (startId == null) {
            errors.add("缺少开始节点（start）");
        }
        if (!hasEnd) {
            errors.add("缺少结束节点（end）");
        }
        // 第二轮：校验连线端点存在性，并构建邻接表
        Map<String, List<String>> adjacency = new HashMap<>();
        for (Map<String, Object> e : edges) {
            String source = JsonUtil.str(e, "source");
            String target = JsonUtil.str(e, "target");
            if (!nodeMap.containsKey(source)) {
                errors.add("连线起点节点不存在：" + source);
                continue;
            }
            if (!nodeMap.containsKey(target)) {
                errors.add("连线终点节点不存在：" + target);
                continue;
            }
            adjacency.computeIfAbsent(source, k -> new ArrayList<>()).add(target);
        }
        // 第三轮：校验条件/分支节点的分支目标与默认目标，并将分支目标并入邻接表
        for (Map<String, Object> n : nodes) {
            String id = JsonUtil.str(n, "id");
            String type = JsonUtil.str(n, "type").toLowerCase();
            if ("condition".equals(type) || "branch".equals(type)) {
                Map<String, Object> cfg = JsonUtil.asMap(n.get("config"));
                List<Map<String, Object>> branches = JsonUtil.listOfMaps(cfg.get("branches"));
                List<String> targets = new ArrayList<>();
                for (Map<String, Object> b : branches) {
                    String t = JsonUtil.str(b, "target");
                    if (!t.isEmpty()) {
                        targets.add(t);
                        if (!nodeMap.containsKey(t)) {
                            errors.add("条件节点「" + JsonUtil.str(n, "label", id) + "」的分支目标不存在：" + t);
                        }
                    }
                }
                String defTarget = JsonUtil.str(cfg, "defaultTarget", JsonUtil.str(cfg, "default"));
                if (!defTarget.isEmpty()) {
                    targets.add(defTarget);
                    if (!nodeMap.containsKey(defTarget)) {
                        errors.add("条件节点「" + JsonUtil.str(n, "label", id) + "」的默认目标不存在：" + defTarget);
                    }
                }
                List<String> out = adjacency.computeIfAbsent(id, k -> new ArrayList<>());
                for (String t : targets) {
                    if (!out.contains(t)) {
                        out.add(t);
                    }
                }
                if (out.isEmpty()) {
                    errors.add("条件节点「" + JsonUtil.str(n, "label", id) + "」缺少分支目标");
                }
            }
        }
        // 第四轮：从开始节点 BFS 做可达性分析，标记孤立节点
        if (startId != null) {
            Set<String> reachable = new HashSet<>();
            Deque<String> queue = new ArrayDeque<>();
            queue.add(startId);
            reachable.add(startId);
            while (!queue.isEmpty()) {
                String cur = queue.poll();
                for (String next : adjacency.getOrDefault(cur, new ArrayList<>())) {
                    if (reachable.add(next)) {
                        queue.add(next);
                    }
                }
            }
            for (Map<String, Object> n : nodes) {
                String id = JsonUtil.str(n, "id");
                if (!id.isEmpty() && !reachable.contains(id)) {
                    errors.add("节点「" + JsonUtil.str(n, "label", id) + "」不可达（孤立节点）");
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("valid", errors.isEmpty());
        result.put("errors", errors);
        return result;
    }

    /**
     * 发布工作流版本：校验图定义、生成新版本记录、更新定义状态并同步绑定对话智能体。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>读取 {@code wf_def}（不存在抛 43000）；若请求体带 {@code graph}，先更新 {@code wf_def.graph_json}；</li>
     *   <li>调用 {@link #validateGraph} 校验图定义，不通过抛 43001（拼接全部错误）；</li>
     *   <li>读取已有版本列表，按主版本号.次版本号递增生成下一版本号（解析失败时回退 V1.版本数）；</li>
     *   <li>向 {@code wf_version} 插入新版本记录（状态“已发布”），获取版本 ID；</li>
     *   <li>将 {@code wf_def.status} 更新为“已发布”；</li>
     *   <li>调用 {@link #ensureConversationAgent} 创建/更新绑定的对话智能体；</li>
     *   <li>写入审计日志“发布工作流版本”，返回本次发布的版本信息（含 agentId/agentName/agentVersion）。</li>
     * </ol>
     * 副作用：更新 {@code wf_def}、插入 {@code wf_version}、写入/更新 {@code biz_agent}、写入审计日志。
     * 异常：{@link BusinessException}——43000（定义不存在）、43001（图定义校验失败）。
     *
     * @param id   工作流定义 ID
     * @param body 发布请求体，可包含 {@code graph}（发布前覆盖图）、{@code note}（版本说明）、
     *             {@code systemPrompt}（智能体系统提示词）
     * @return 本次发布的版本信息 Map（含 agentId、agentName、agentVersion）
     */
    public Map<String, Object> publishDef(long id, Map<String, Object> body) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM wf_def WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(43000, "工作流定义不存在");
        }
        String graphJson = String.valueOf(rows.get(0).get("graph_json") == null ? "" : rows.get(0).get("graph_json"));
        // 请求体携带 graph 时先覆盖定义图
        if (body != null && body.get("graph") != null) {
            graphJson = JsonUtil.toJson(body.get("graph"));
            jdbc.update("UPDATE wf_def SET graph_json = ? WHERE id = ?", graphJson, id);
        }
        Map<String, Object> definition = JsonUtil.parseMap(graphJson);
        Map<String, Object> validation = validateGraph(definition);
        if (!Boolean.TRUE.equals(validation.get("valid"))) {
            @SuppressWarnings("unchecked")
            List<String> errors = (List<String>) validation.get("errors");
            throw new BusinessException(43001, "图定义校验失败：" + String.join("；", errors));
        }
        // 计算下一版本号：在最新版本基础上次版本号 +1
        List<Map<String, Object>> versions = jdbc.queryForList("SELECT version FROM wf_version WHERE def_id = ? ORDER BY id DESC", id);
        String nextVersion = "V1.0";
        if (!versions.isEmpty()) {
            String last = String.valueOf(versions.get(0).get("version")).replace("V", "").replace("v", "");
            try {
                String[] parts = last.split("\\.");
                int major = Integer.parseInt(parts[0]);
                int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
                nextVersion = "V" + major + "." + (minor + 1);
            } catch (Exception ignored) {
                nextVersion = "V1." + versions.size();
            }
        }
        String note = JsonUtil.str(body, "note", "发布版本 " + nextVersion);
        final String version = nextVersion;
        final String finalGraph = graphJson;
        // 插入版本记录并获取自增版本 ID
        KeyHolder versionKh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO wf_version (def_id, version, graph_json, status, note) VALUES (?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, id);
            ps.setString(2, version);
            ps.setString(3, finalGraph);
            ps.setString(4, "已发布");
            ps.setString(5, note);
            return ps;
        }, versionKh);
        long versionId = versionKh.getKey() == null ? 0 : versionKh.getKey().longValue();
        jdbc.update("UPDATE wf_def SET status = '已发布' WHERE id = ?", id);
        // 同步创建/更新绑定该工作流的对话智能体
        Map<String, Object> agent = ensureConversationAgent(id, versionId, version, rows.get(0), body);
        auditService.log("发布工作流版本", version, "成功", "定义 " + id + "，智能体 " + agent.get("name"));
        // 从版本列表中回查本次版本并补充智能体信息
        Map<String, Object> result = versions(id).stream().filter(v -> version.equals(v.get("version"))).findFirst().orElse(new LinkedHashMap<>());
        result.put("agentId", agent.get("id"));
        result.put("agentName", agent.get("name"));
        result.put("agentVersion", version);
        return result;
    }

    /**
     * 发布工作流时同步创建/更新一个独立的对话智能体应用。
     * 一个工作流编排对应一个业务智能体，智能体通过 workflow_def_id 绑定当前发布版本。
     * <p>
     * 处理逻辑：以工作流名称/描述作为智能体名称/描述（描述为空时生成默认说明）；
     * 若该工作流已存在绑定智能体（按 {@code workflow_def_id} 查询），则更新其名称、描述、版本 ID 与版本号并将状态置为“运行中”；
     * 否则新建一条 {@code biz_agent} 记录（分类“编排应用”、颜色 #7C5CFC、图标“编”、状态“运行中”、调用次数 0）。
     * 副作用：写入/更新 {@code biz_agent} 表。
     *
     * @param defId     工作流定义 ID
     * @param versionId 本次发布的版本 ID（写入 workflow_version_id）
     * @param version   本次发布的版本号（写入 workflow_version）
     * @param defRow    工作流定义行（读取 name、description）
     * @param body      发布请求体（读取 systemPrompt，仅新建智能体时使用）
     * @return 包含 id、name、version 的智能体摘要 Map
     */
    private Map<String, Object> ensureConversationAgent(long defId, long versionId, String version,
                                                       Map<String, Object> defRow, Map<String, Object> body) {
        String name = String.valueOf(defRow.get("name") == null ? "工作流智能体" : defRow.get("name"));
        String desc = String.valueOf(defRow.get("description") == null ? "" : defRow.get("description"));
        if (desc.isBlank()) {
            desc = "由工作流编排「" + name + "」发布的对话智能体应用";
        }
        String systemPrompt = JsonUtil.str(body, "systemPrompt", "你是由工作流编排驱动的对话智能体，请严格按照编排节点处理用户问题。");
        final String agentName = name;
        final String agentDesc = desc;
        final String agentPrompt = systemPrompt;
        // 查询该工作流是否已绑定对话智能体
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id, name FROM biz_agent WHERE workflow_def_id = ? ORDER BY id LIMIT 1", defId);
        long agentId;
        if (!existing.isEmpty()) {
            // 已存在：更新绑定版本信息并确保状态为运行中
            agentId = ((Number) existing.get(0).get("id")).longValue();
            jdbc.update("UPDATE biz_agent SET name = ?, description = ?, workflow_version_id = ?, workflow_version = ?, status = '运行中' WHERE id = ?",
                    name, desc, versionId, version, agentId);
        } else {
            // 不存在：新建编排应用类型的业务智能体
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO biz_agent (name, category, description, color, icon, status, system_prompt, call_count, workflow_def_id, workflow_version_id, workflow_version) " +
                                "VALUES (?,?,?,?,?,?,?,0,?,?,?)",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, agentName);
                ps.setString(2, "编排应用");
                ps.setString(3, agentDesc);
                ps.setString(4, "#7C5CFC");
                ps.setString(5, "编");
                ps.setString(6, "运行中");
                ps.setString(7, agentPrompt);
                ps.setLong(8, defId);
                ps.setLong(9, versionId);
                ps.setString(10, version);
                return ps;
            }, kh);
            agentId = kh.getKey() == null ? 0 : kh.getKey().longValue();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", agentId);
        result.put("name", name);
        result.put("version", version);
        return result;
    }

    /**
     * 获取对话智能体执行所需的工作流图定义：优先使用智能体绑定的发布版本，其次最新版本，最后草稿。
     * <p>
     * 读取顺序：
     * <ol>
     *   <li>若提供了有效的 {@code versionId}，按 {@code id + def_id} 从 {@code wf_version} 读取对应版本图定义；</li>
     *   <li>否则取该定义最新一条版本记录（按 id 倒序）；</li>
     *   <li>均无版本时回退读取 {@code wf_def.graph_json}（草稿）。</li>
     * </ol>
     * 只读操作，无副作用。
     * 异常：{@link BusinessException}——43000（工作流定义不存在或草稿图为空）。
     *
     * @param defId     工作流定义 ID
     * @param versionId 期望使用的版本 ID，可为 null/≤0
     * @return 解析后的图定义 Map
     */
    public Map<String, Object> getConversationDefinition(long defId, Long versionId) {
        // 1. 优先按绑定版本读取
        if (versionId != null && versionId > 0) {
            List<String> graphs = jdbc.queryForList(
                    "SELECT graph_json FROM wf_version WHERE id = ? AND def_id = ?", String.class, versionId, defId);
            if (!graphs.isEmpty() && graphs.get(0) != null) {
                return JsonUtil.parseMap(graphs.get(0));
            }
        }
        // 2. 其次取最新版本
        List<Map<String, Object>> verRows = jdbc.queryForList(
                "SELECT id, graph_json FROM wf_version WHERE def_id = ? ORDER BY id DESC LIMIT 1", defId);
        if (!verRows.isEmpty() && verRows.get(0).get("graph_json") != null) {
            return JsonUtil.parseMap(String.valueOf(verRows.get(0).get("graph_json")));
        }
        // 3. 最后回退草稿图
        List<String> graphs = jdbc.queryForList("SELECT graph_json FROM wf_def WHERE id = ?", String.class, defId);
        if (graphs.isEmpty() || graphs.get(0) == null) {
            throw new BusinessException(43000, "工作流定义不存在");
        }
        return JsonUtil.parseMap(graphs.get(0));
    }

    /**
     * 解析对话智能体实际应执行的版本 ID。
     * <p>
     * 优先使用传入的 {@code preferredVersionId}（有效且大于 0）；否则查询该定义最新一条 {@code wf_version}
     * 记录的 id；没有任何版本时返回 {@code null}。
     * 只读操作，无副作用。
     *
     * @param defId              工作流定义 ID
     * @param preferredVersionId 智能体绑定的版本 ID，可为 null/≤0
     * @return 解析后的版本 ID；无可用版本时返回 {@code null}
     */
    public Long resolveConversationVersionId(long defId, Long preferredVersionId) {
        if (preferredVersionId != null && preferredVersionId > 0) {
            return preferredVersionId;
        }
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM wf_version WHERE def_id = ? ORDER BY id DESC LIMIT 1", Long.class, defId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * 查询工作流定义的版本历史列表。
     * <p>
     * 读取 {@code wf_version} 按 id 倒序，返回 id、defId、version、status、note、格式化后的 publishedAt，
     * 以及解析后的 {@code graph}（由 graph_json 反序列化）。
     * 只读操作，无副作用。
     *
     * @param defId 工作流定义 ID
     * @return 版本列表（最新版本在前）
     */
    public List<Map<String, Object>> versions(long defId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, def_id, version, status, note, DATE_FORMAT(published_at, '%Y-%m-%d %H:%i:%s') AS published_at, graph_json " +
                        "FROM wf_version WHERE def_id = ? ORDER BY id DESC", defId);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("defId", r.get("def_id"));
            m.put("version", r.get("version"));
            m.put("status", r.get("status"));
            m.put("note", r.get("note"));
            m.put("publishedAt", r.get("published_at"));
            m.put("graph", JsonUtil.parseMap(String.valueOf(r.get("graph_json") == null ? "" : r.get("graph_json"))));
            result.add(m);
        }
        return result;
    }

    // ==================== 运行实例 ====================

    /**
     * 查询工作流运行实例列表。
     * <p>
     * 可按 {@code defId}（大于 0 时）过滤，按 id 倒序排列，返回条数裁剪到 [1, 200]；
     * 每条记录通过 {@link #runMap} 转换为前端字段（含格式化后的运行耗时）。
     * 只读操作，无副作用。
     *
     * @param defId 工作流定义 ID，可为 null 或 ≤0（表示不过滤）
     * @param limit 返回条数上限（内部裁剪到 1~200）
     * @return 运行实例列表
     */
    public List<Map<String, Object>> listRuns(Long defId, int limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT id, run_code, def_id, version_id, thread_id, status, trigger_type, elapsed_ms, input_count, output_count, error_msg, " +
                        "DATE_FORMAT(started_at, '%Y-%m-%d %H:%i:%s') AS started_at, DATE_FORMAT(finished_at, '%Y-%m-%d %H:%i:%s') AS finished_at " +
                        "FROM wf_run ");
        List<Object> args = new ArrayList<>();
        if (defId != null && defId > 0) {
            sql.append("WHERE def_id = ? ");
            args.add(defId);
        }
        sql.append("ORDER BY id DESC LIMIT ?");
        // 限制返回条数在 1~200 之间
        args.add(Math.max(1, Math.min(limit, 200)));
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            result.add(runMap(r));
        }
        return result;
    }

    /**
     * 将 {@code wf_run} 数据行转换为前端友好的运行实例视图。
     * <p>
     * 映射字段：id、runCode、defId、versionId、threadId、status、triggerType、elapsedMs、
     * elapsed（格式化为一位小数的秒）、inputCount、outputCount、errorMsg、startedAt、finishedAt。
     *
     * @param r {@code wf_run} 查询结果行
     * @return 运行实例视图 Map
     */
    private Map<String, Object> runMap(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("runCode", r.get("run_code"));
        m.put("defId", r.get("def_id"));
        m.put("versionId", r.get("version_id"));
        m.put("threadId", r.get("thread_id"));
        m.put("status", r.get("status"));
        m.put("triggerType", r.get("trigger_type"));
        long elapsed = r.get("elapsed_ms") == null ? 0 : ((Number) r.get("elapsed_ms")).longValue();
        m.put("elapsedMs", elapsed);
        // 耗时格式化为 x.x s
        m.put("elapsed", String.format("%.1fs", elapsed / 1000.0));
        m.put("inputCount", r.get("input_count"));
        m.put("outputCount", r.get("output_count"));
        m.put("errorMsg", r.get("error_msg"));
        m.put("startedAt", r.get("started_at"));
        m.put("finishedAt", r.get("finished_at"));
        return m;
    }

    /**
     * 查询某次运行实例的节点执行记录列表。
     * <p>
     * 读取 {@code wf_node_run} 按 id 升序，返回 id、runId、nodeId、nodeLabel、nodeType、status、elapsedMs、
     * inputCount、outputCount、解析后的 output（output_json）与 errorMsg。
     * 只读操作，无副作用。
     *
     * @param runId 运行实例 ID
     * @return 节点运行记录列表
     */
    public List<Map<String, Object>> nodeRuns(long runId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, run_id, node_id, node_label, node_type, status, elapsed_ms, input_count, output_count, output_json, error_msg " +
                        "FROM wf_node_run WHERE run_id = ? ORDER BY id", runId);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("runId", r.get("run_id"));
            m.put("nodeId", r.get("node_id"));
            m.put("nodeLabel", r.get("node_label"));
            m.put("nodeType", r.get("node_type"));
            m.put("status", r.get("status"));
            m.put("elapsedMs", r.get("elapsed_ms"));
            m.put("inputCount", r.get("input_count"));
            m.put("outputCount", r.get("output_count"));
            m.put("output", JsonUtil.parseMap(String.valueOf(r.get("output_json") == null ? "" : r.get("output_json"))));
            m.put("errorMsg", r.get("error_msg"));
            result.add(m);
        }
        return result;
    }

    /**
     * 查询运行实例详情，聚合运行基础信息、输入/输出、节点运行记录与人工审核记录。
     * <p>
     * 只读操作，无副作用。
     * 异常：{@link BusinessException}——43010（运行实例不存在）。
     *
     * @param runId 运行实例 ID
     * @return 包含 run、input、output、nodeRuns、approvals 的详情 Map
     */
    public Map<String, Object> runDetail(long runId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM wf_run WHERE id = ?", runId);
        if (rows.isEmpty()) {
            throw new BusinessException(43010, "运行实例不存在");
        }
        Map<String, Object> r = rows.get(0);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("run", runMap(r));
        Map<String, Object> input = JsonUtil.parseMap(String.valueOf(r.get("input_json") == null ? "" : r.get("input_json")));
        sandbox.removeRuntimeConnections(input);
        result.put("input", input);
        result.put("output", JsonUtil.parseMap(String.valueOf(r.get("output_json") == null ? "" : r.get("output_json"))));
        result.put("nodeRuns", nodeRuns(runId));
        result.put("approvals", approvalsByRun(runId));
        return result;
    }

    // ==================== 试运行 / 恢复 ====================

    /**
     * 试运行/触发工作流：创建运行实例并通过 SSE 流式执行工作流图。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>解析 {@code defId} 与内联图定义（{@code definition} 或 {@code graph}）；</li>
     *   <li>若未提供内联图：按 {@code defId} 优先取最新版本（{@code wf_version}），无版本则取草稿（{@code wf_def}）；
     *       若提供了内联图且 {@code defId > 0}，仍尝试解析最新版本 ID 用于记录；</li>
     *   <li>调用 {@link #validateGraph} 校验图定义，不通过抛 43001；</li>
     *   <li>补全 inputs 中的模型配置：缺失时注入 {@code model_config}（按 inputs.model 解析）、
     *       {@code model_configs}（全部可用模型）、{@code embedding_config}（默认 Embedding 配置）；</li>
     *   <li>解析超时时间：请求未指定时从 {@code wf_def.timeout_sec} 读取（兼容旧库异常）；</li>
     *   <li>生成运行编码 {@code WF-yyyyMMddHHmmss-随机三位} 与线程 ID（{@code wf-随机16位}）；</li>
     *   <li>向 {@code wf_run} 插入状态为“运行中”的运行记录并获取 runId；</li>
     *   <li>组装载荷（definition、inputs、thread_id、run_id、trace_id、可选 timeout_sec）并调用
     *       {@link #streamWorkflow} 请求 ai-service {@code /api/ai/workflow/run}；</li>
     *   <li>写入审计日志“试运行工作流”，返回 runId。</li>
     * </ol>
     * 副作用：写入 {@code wf_run}；执行期间回调写入 {@code wf_node_run}、{@code wf_approval} 并更新 {@code wf_run}；
     * 写入审计日志；外部调用 ai-service SSE 接口。
     * 异常：{@link BusinessException}——43000（缺少图定义或 defId）、43001（图定义校验失败）。
     *
     * @param body 触发请求：defId、definition/graph、inputs、triggerType、retryCount、timeoutSec
     * @param out  SSE 输出流（可为 ByteArrayOutputStream 以丢弃输出）
     * @return 新建运行实例的 runId
     */
    /**
     * 预览指定 LLM 节点最终发给模型的内容（不调用大模型、不写运行记录）。
     * <p>
     * 处理逻辑：
     * <ol>
     *   <li>读取内联图定义（body.definition / body.graph）或按 defId 加载最新版本/草稿图；</li>
     *   <li>校验图定义与 nodeId；</li>
     *   <li>补齐 inputs 中的 model_config / model_configs / embedding_config 与 tenantId；</li>
     *   <li>调用 ai-service {@code /api/ai/workflow/preview}，返回 system/user/messages、
     *       上下文来源、模型解析信息与 warnings。</li>
     * </ol>
     * 只读操作，无数据库副作用。
     *
     * @param body 预览请求体：definition/graph 或 defId、nodeId、inputs（可含 question/model/skills）
     * @return 包含 system、user、messages、model、modelSource、contextSources、contextCounts 等字段的预览结果
     */
    public Map<String, Object> previewPrompt(Map<String, Object> body) {
        // 1. 解析工作流定义：优先内联图，其次按 defId 读取最新版本或草稿
        Map<String, Object> definition = JsonUtil.asMap(body.get("definition"));
        if (definition == null || definition.isEmpty()) {
            definition = JsonUtil.asMap(body.get("graph"));
        }
        long defId = JsonUtil.lng(body, "defId", 0L);
        if ((definition == null || definition.isEmpty()) && defId > 0) {
            List<Map<String, Object>> verRows = jdbc.queryForList(
                    "SELECT id, graph_json FROM wf_version WHERE def_id = ? ORDER BY id DESC LIMIT 1", defId);
            if (!verRows.isEmpty()) {
                definition = JsonUtil.parseMap(String.valueOf(verRows.get(0).get("graph_json")));
            } else {
                String graphJson = jdbc.queryForObject("SELECT graph_json FROM wf_def WHERE id = ?", String.class, defId);
                definition = JsonUtil.parseMap(graphJson == null ? "" : graphJson);
            }
        }
        if (definition == null || definition.isEmpty()) {
            throw new BusinessException(43000, "缺少工作流定义或 defId");
        }
        String nodeId = JsonUtil.str(body, "nodeId");
        if (nodeId.isEmpty()) {
            throw new BusinessException(43001, "缺少要预览的节点 ID");
        }
        // 2. 图定义校验
        Map<String, Object> validation = validateGraph(definition);
        if (!Boolean.TRUE.equals(validation.get("valid"))) {
            @SuppressWarnings("unchecked")
            List<String> errors = (List<String>) validation.get("errors");
            throw new BusinessException(43001, "图定义校验失败：" + String.join("；", errors));
        }
        // 2.1 解析 Skill 节点绑定的 skillIds 为完整 Skill 对象，供 ai-service 按配置精确匹配
        enrichSkillBindings(definition);
        // 3. 补齐输入上下文与模型/向量配置
        Map<String, Object> inputs = workflowInputs(body);
        if (JsonUtil.str(inputs, "question").isEmpty()) {
            inputs.put("question", "请分析当前告警并给出处置建议");
        }
        if (!inputs.containsKey("tenantId")) {
            inputs.put("tenantId", ContextUtil.tenantId());
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        sandbox.authorizeManagedQa(payload);
        payload.put("definition", sandbox.managedInputs(definition));
        payload.put("node_id", nodeId);
        payload.put("inputs", inputs);
        payload.put("trace_id", ContextUtil.traceId());
        try {
            JsonNode node = aiClient.postJsonRaw("/api/ai/workflow/preview", payload);
            if (node.path("code").asInt(0) != 0) {
                throw new BusinessException(43001, node.path("message").asText("Prompt 预览失败"));
            }
            Map<String, Object> result = JsonUtil.parseMap(node.toString());
            if (result == null) {
                result = new LinkedHashMap<>();
            }
            result.remove("code");
            return result;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(43001, "Prompt 预览失败：" + e.getMessage());
        }
    }

    /**
     * 将工作流 Skill 节点绑定的 skillIds 解析为完整 Skill 对象并写入节点 config.skills。
     * <p>
     * 工作流画布上的 Skill 节点只保存 {@code skillIds}（数字数组），执行/预览时按最新
     * {@code agent_skill} 数据解析，避免 Skill 提示词变更后工作流仍使用旧快照；同时支持
     * 兼容旧配置：若 {@code skillIds} 为空但 {@code config.skills} 中仅存 ID 数组，也会解析；
     * 若 {@code config.skills} 已是完整对象数组则原样保留。未绑定任何 Skill 时不做处理。
     *
     * @param definition 工作流图定义（原地修改 nodes[].config.skills）
     */
    private void enrichSkillBindings(Map<String, Object> definition) {
        if (definition == null) {
            return;
        }
        Object nodesObj = definition.get("nodes");
        if (!(nodesObj instanceof List)) {
            return;
        }
        for (Object nObj : (List<?>) nodesObj) {
            // 直接操作原始 Map，避免 JsonUtil.asMap 返回副本导致写入的 config.skills 不生效
            if (!(nObj instanceof Map)) {
                continue;
            }
            Map<?, ?> node = (Map<?, ?>) nObj;
            Object typeObj = node.get("type");
            String type = typeObj == null ? "" : String.valueOf(typeObj).toLowerCase();
            // 支持 Skill 注入节点与自主智能体节点（两者均支持 config.skills 绑定）
            if (!("skill".equals(type) || "skills".equals(type) || "agent_auto".equals(type)
                    || "tool_agent".equals(type) || "autonomous".equals(type) || "auto_agent".equals(type))) {
                continue;
            }
            Object cfgObj = node.get("config");
            if (!(cfgObj instanceof Map)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> config = (Map<String, Object>) cfgObj;
            List<Long> ids = new ArrayList<>();
            // 1) 优先解析 skillIds 数组
            Object idsObj = config.get("skillIds");
            if (idsObj instanceof List) {
                for (Object x : (List<?>) idsObj) {
                    try {
                        long id = Long.parseLong(String.valueOf(x).trim());
                        if (id > 0 && !ids.contains(id)) {
                            ids.add(id);
                        }
                    } catch (Exception ignored) {
                        // 忽略非法 ID
                    }
                }
            }
            // 2) 兼容旧字段：config.skills 仅存 ID（数字/字符串）时按 ID 解析
            Object skillsObj = config.get("skills");
            if (ids.isEmpty() && skillsObj instanceof List) {
                for (Object x : (List<?>) skillsObj) {
                    if (x instanceof Number || x instanceof String) {
                        try {
                            long id = Long.parseLong(String.valueOf(x).trim());
                            if (id > 0 && !ids.contains(id)) {
                                ids.add(id);
                            }
                        } catch (Exception ignored) {
                            // 忽略非法 ID
                        }
                    }
                }
            }
            if (ids.isEmpty()) {
                // 未绑定具体 Skill：保留已有 config.skills（可能为旧配置的完整对象数组）
                continue;
            }
            StringBuilder placeholders = new StringBuilder();
            for (int i = 0; i < ids.size(); i++) {
                if (i > 0) {
                    placeholders.append(",");
                }
                placeholders.append("?");
            }
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT * FROM agent_skill WHERE id IN (" + placeholders + ")", ids.toArray());
            Map<Long, Map<String, Object>> byId = new LinkedHashMap<>();
            for (Map<String, Object> r : rows) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.get("id"));
                m.put("name", r.get("name"));
                m.put("desc", r.get("description"));
                m.put("trigger", r.get("trigger_cond"));
                m.put("prompt", r.get("prompt"));
                m.put("tools", r.get("tools"));
                m.put("on", ((Number) r.get("enabled")).intValue() == 1);
                Object priority = r.get("priority");
                m.put("priority", priority instanceof Number ? ((Number) priority).intValue() : 0);
                Object minScore = r.get("min_score");
                m.put("minScore", minScore instanceof Number ? ((Number) minScore).doubleValue() : null);
                byId.put(((Number) r.get("id")).longValue(), m);
            }
            // 按 skillIds 顺序组装，缺失的 Skill（已删除）自动跳过
            List<Map<String, Object>> resolved = new ArrayList<>();
            for (Long id : ids) {
                Map<String, Object> m = byId.get(id);
                if (m != null) {
                    resolved.add(m);
                }
            }
            config.put("skills", resolved);
        }
    }

    /** 预览和试运行共用模型解析与输入清理，外部连接只允许用于自托管。 */
    private Map<String, Object> workflowInputs(Map<String, Object> body) {
        Map<String, Object> inputs = sandbox.managedInputs(JsonUtil.asMap(body.get("inputs")));
        if (sandbox.enabled()) {
            sandbox.removeRuntimeConnections(inputs);
            inputs.put("tenantId", ContextUtil.tenantId());
            inputs.put("tenant_id", ContextUtil.tenantId());
            if (sandbox.managedQa()) inputs.put("model", PublicSandbox.MANAGED_MODEL);
            return inputs;
        }
        if (!inputs.containsKey("model_config")) {
            inputs.put("model_config", modelConfigService.resolveForAgent(JsonUtil.str(inputs, "model")));
        }
        if (!inputs.containsKey("model_configs")) {
            inputs.put("model_configs", modelConfigService.usableConfigs());
        }
        if (!inputs.containsKey("embedding_config")) {
            inputs.put("embedding_config", modelConfigService.defaultEmbeddingConfig());
        }
        return inputs;
    }

    public long runStream(Map<String, Object> body, OutputStream out) {
        return runStream(body, out, true);
    }

    private long runStream(Map<String, Object> body, OutputStream out, boolean interactive) {
        long defId = JsonUtil.lng(body, "defId", 0);
        Map<String, Object> definition = JsonUtil.asMap(body.get("definition"));
        if (definition.isEmpty()) {
            definition = JsonUtil.asMap(body.get("graph"));
        }
        Long versionId = null;
        if (definition.isEmpty()) {
            // 未传内联图：按 defId 从版本/草稿中加载图定义
            if (defId <= 0) {
                throw new BusinessException(43000, "缺少工作流定义或 defId");
            }
            List<Map<String, Object>> verRows = jdbc.queryForList(
                    "SELECT id, graph_json FROM wf_version WHERE def_id = ? ORDER BY id DESC LIMIT 1", defId);
            if (!verRows.isEmpty()) {
                versionId = ((Number) verRows.get(0).get("id")).longValue();
                definition = JsonUtil.parseMap(String.valueOf(verRows.get(0).get("graph_json")));
            } else {
                // 无发布版本时回退读取草稿图
                String graphJson = jdbc.queryForObject("SELECT graph_json FROM wf_def WHERE id = ?", String.class, defId);
                definition = JsonUtil.parseMap(graphJson == null ? "" : graphJson);
            }
        } else if (defId > 0) {
            // 传了内联图但仍关联定义：记录最新版本 ID
            List<Long> verIds = jdbc.queryForList("SELECT id FROM wf_version WHERE def_id = ? ORDER BY id DESC LIMIT 1", Long.class, defId);
            versionId = verIds.isEmpty() ? null : verIds.get(0);
        }
        Map<String, Object> validation = validateGraph(definition);
        if (!Boolean.TRUE.equals(validation.get("valid"))) {
            @SuppressWarnings("unchecked")
            List<String> errors = (List<String>) validation.get("errors");
            throw new BusinessException(43001, "图定义校验失败：" + String.join("；", errors));
        }
        // 解析 Skill 节点绑定的 skillIds 为完整 Skill 对象（试运行/定时触发均走此处，保证与预览一致）
        enrichSkillBindings(definition);
        Map<String, Object> inputs = workflowInputs(body);
        String triggerType = JsonUtil.str(body, "triggerType", "手动触发");
        int retryCount = JsonUtil.intVal(body, "retryCount", 0);
        int timeoutSec = JsonUtil.intVal(body, "timeoutSec", 0);
        // 未显式传超时时间时，读取定义上的 timeout_sec 配置
        if (timeoutSec <= 0 && defId > 0) {
            try {
                Integer dbTimeout = jdbc.queryForObject("SELECT timeout_sec FROM wf_def WHERE id = ?", Integer.class, defId);
                if (dbTimeout != null && dbTimeout > 0) {
                    timeoutSec = dbTimeout;
                }
            } catch (Exception ignored) {
                // 兼容未执行 V5 迁移的旧库
            }
        }
        String runCode = "WF-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")) + "-" + (int) (Math.random() * 900 + 100);
        String threadId = "wf-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        final Long finalVersionId = versionId;
        final Long finalDefId = defId > 0 ? defId : null;
        final Map<String, Object> finalDefinition = sandbox.managedInputs(definition);
        final int finalRetryCount = retryCount;
        final Map<String, Object> finalInputs = inputs;
        // 创建运行实例（状态：运行中），获取自增 runId
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO wf_run (run_code, def_id, version_id, thread_id, status, trigger_type, input_json, retry_count, started_at) VALUES (?,?,?,?,?,?,?,?,NOW())",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, runCode);
            if (finalDefId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, finalDefId);
            }
            if (finalVersionId == null) {
                ps.setNull(3, java.sql.Types.BIGINT);
            } else {
                ps.setLong(3, finalVersionId);
            }
            ps.setString(4, threadId);
            ps.setString(5, "运行中");
            ps.setString(6, triggerType);
            ps.setString(7, JsonUtil.toJson(finalInputs));
            ps.setInt(8, finalRetryCount);
            return ps;
        }, kh);
        long runId = kh.getKey() == null ? 0 : kh.getKey().longValue();
        // 组装发往 ai-service 的执行载荷
        Map<String, Object> payload = new LinkedHashMap<>();
        if (interactive) sandbox.authorizeManagedQa(payload);
        payload.put("definition", finalDefinition);
        payload.put("inputs", inputs);
        payload.put("thread_id", threadId);
        payload.put("run_id", runCode);
        payload.put("trace_id", ContextUtil.traceId());
        if (timeoutSec > 0) {
            payload.put("timeout_sec", timeoutSec);
        }
        long startMs = System.currentTimeMillis();
        streamWorkflow("/api/ai/workflow/run", payload, runId, runCode, threadId, startMs, out);
        auditService.log("试运行工作流", runCode, "成功", "触发方式 " + triggerType);
        return runId;
    }

    /**
     * 以 SSE 方式调用 ai-service 工作流接口，并在事件回调中同步持久化运行状态。
     * <p>
     * 事件处理逻辑：
     * <ul>
     *   <li>{@code tool} 事件：
     *     <ul>
     *       <li>若 {@code name=approval} 或 {@code status=waiting_approval}：表示人工审核节点挂起。
     *           首次收到时为该节点在 {@code wf_approval} 插入“待审核”待办（载荷附带当前图定义），
     *           并将 {@code wf_run.status} 置为“待审核”；已有待审核记录时原样透传；已处理过则返回 null
     *           （丢弃恢复执行时重复的等待事件，避免前端重复提示）；</li>
     *       <li>若 {@code name=node_end}：将该节点执行结果写入 {@code wf_node_run}（耗时、输出计数、输出 JSON、错误信息）；</li>
     *     </ul>
     *   </li>
     *   <li>{@code end} 事件：计算总耗时（优先累加节点耗时，否则按墙钟时间）；若状态为 {@code pending_approval}
     *       仅更新为“待审核”和耗时；否则更新 {@code wf_run} 为“成功”，写入 output_json、耗时、输入/输出计数与结束时间；
     *       在结束事件中回填 runId/runCode/threadId/elapsedMs；</li>
     *   <li>{@code error} 事件：更新 {@code wf_run} 为“失败”，写入截断至 900 字符的错误信息与耗时、结束时间；</li>
     *   <li>其他事件原样透传。</li>
     * </ul>
     * 流结束后兜底检查：若 {@code wf_run.status} 仍为“运行中”，说明未收到结束事件（可能 AI 服务连接中断），
     * 将其更新为“失败”并记录原因。
     * <p>
     * 副作用：写入 {@code wf_approval}、{@code wf_node_run}，更新 {@code wf_run}。
     *
     * @param path      ai-service 接口路径（{@code /api/ai/workflow/run} 或 {@code /api/ai/workflow/resume}）
     * @param payload   请求载荷
     * @param runId     运行实例 ID
     * @param runCode   运行编码
     * @param threadId  线程/会话 ID
     * @param startMs   开始时间毫秒（用于兜底计算耗时）
     * @param out       SSE 输出流
     */
    private void streamWorkflow(String path, Map<String, Object> payload, long runId, String runCode, String threadId,
                                long startMs, OutputStream out) {
        AiServiceClient.SseEventHandler handler = (event, data) -> {
            if ("tool".equals(event)) {
                try {
                    JsonNode node = MAPPER.readTree(data);
                    String name = node.path("name").asText("");
                    String nodeId = node.path("node_id").asText("");
                    String status = node.path("status").asText("");
                    // 人工审核节点：创建/复用审核待办，并将运行置为待审核
                    if ("approval".equals(name) || "waiting_approval".equals(status)) {
                        List<Map<String, Object>> existing = jdbc.queryForList(
                                "SELECT id, status FROM wf_approval WHERE run_id = ? AND node_id = ? ORDER BY id DESC LIMIT 1", runId, nodeId);
                        if (existing.isEmpty()) {
                            ObjectNode approvalPayload = node.path("payload").isObject()
                                    ? (ObjectNode) node.path("payload").deepCopy()
                                    : MAPPER.createObjectNode();
                            // 将当前图定义随审核记录一起保存，供恢复执行时使用
                            if (payload.containsKey("definition")) {
                                approvalPayload.set("definition", MAPPER.valueToTree(payload.get("definition")));
                            }
                            jdbc.update("INSERT INTO wf_approval (run_id, node_id, node_label, status, message, payload_json) VALUES (?,?,?,?,?,?)",
                                    runId, nodeId, node.path("label").asText(""), "待审核",
                                    node.path("message").asText("请审核工作流执行结果"),
                                    approvalPayload.toString());
                            jdbc.update("UPDATE wf_run SET status = '待审核' WHERE id = ?", runId);
                            return data;
                        }
                        if ("待审核".equals(String.valueOf(existing.get(0).get("status")))) {
                            // 待办仍处于待审核：原样透传
                            return data;
                        }
                        // 恢复执行时重复的等待事件，丢弃避免前端重复提示
                        return null;
                    }
                    // 节点结束事件：持久化节点运行明细
                    if ("node_end".equals(name)) {
                        double elapsed = node.path("elapsed_ms").asDouble(0);
                        int outputCount = node.path("output_count").asInt(0);
                        String outputJson = node.has("output") ? node.path("output").toString() : "{}";
                        String error = node.has("error") ? node.path("error").path("message").asText("") : "";
                        jdbc.update("INSERT INTO wf_node_run (run_id, node_id, node_label, node_type, status, elapsed_ms, input_count, output_count, output_json, error_msg) VALUES (?,?,?,?,?,?,?,?,?,?)",
                                runId, nodeId, node.path("label").asText(""), node.path("node_type").asText(""),
                                status, elapsed, 1, outputCount, outputJson, error);
                    }
                    return data;
                } catch (Exception e) {
                    log.warn("handle workflow tool event failed: {}", e.getMessage());
                    return data;
                }
            }
            if ("end".equals(event)) {
                try {
                    ObjectNode node = (ObjectNode) MAPPER.readTree(data);
                    String status = node.path("status").asText("completed");
                    long elapsed = computeElapsed(runId, startMs);
                    if ("pending_approval".equals(status)) {
                        // 流程因等待人工审核而挂起
                        jdbc.update("UPDATE wf_run SET status = '待审核', elapsed_ms = ? WHERE id = ?", elapsed, runId);
                    } else {
                        // 正常结束：输出计数取最后一个节点运行记录的 output_count
                        int outputCount = lastOutputCount(runId);
                        String outputJson = node.has("output") ? node.path("output").toString() : "{}";
                        jdbc.update("UPDATE wf_run SET status = '成功', output_json = ?, elapsed_ms = ?, input_count = 1, output_count = ?, finished_at = NOW() WHERE id = ?",
                                outputJson, elapsed, outputCount, runId);
                    }
                    // 回填结束事件中的运行标识，供前端使用
                    node.put("runId", runId);
                    node.put("runCode", runCode);
                    node.put("threadId", threadId);
                    node.put("elapsedMs", elapsed);
                    return MAPPER.writeValueAsString(node);
                } catch (Exception e) {
                    log.warn("handle workflow end event failed: {}", e.getMessage());
                    return data;
                }
            }
            if ("error".equals(event)) {
                try {
                    JsonNode node = MAPPER.readTree(data);
                    String message = node.path("message").asText("工作流执行失败");
                    // 失败：记录错误信息（截断至 900 字符）与耗时
                    jdbc.update("UPDATE wf_run SET status = '失败', error_msg = ?, elapsed_ms = ?, finished_at = NOW() WHERE id = ?",
                            message.length() > 900 ? message.substring(0, 900) : message, computeElapsed(runId, startMs), runId);
                } catch (Exception e) {
                    log.warn("handle workflow error event failed: {}", e.getMessage());
                }
                return data;
            }
            return data;
        };
        aiClient.streamSse(path, payload, out, handler);
        // 兜底：流结束后仍处于“运行中”说明未收到结束事件，按失败处理
        try {
            List<String> statuses = jdbc.queryForList("SELECT status FROM wf_run WHERE id = ?", String.class, runId);
            if (!statuses.isEmpty() && "运行中".equals(statuses.get(0))) {
                jdbc.update("UPDATE wf_run SET status = '失败', error_msg = '工作流未返回结束事件，可能 AI 服务连接中断', finished_at = NOW() WHERE id = ?", runId);
            }
        } catch (Exception ignored) {
            // ignore
        }
    }

    /**
     * 计算运行实例的总耗时（毫秒）。
     * <p>
     * 优先累加 {@code wf_node_run} 中该运行所有节点的 {@code elapsed_ms}；若累加结果为 0 或查询异常，
     * 则回退为当前时间与开始时间的差值。
     *
     * @param runId   运行实例 ID
     * @param startMs 开始时间毫秒
     * @return 总耗时毫秒数
     */
    private long computeElapsed(long runId, long startMs) {
        try {
            Double sum = jdbc.queryForObject("SELECT COALESCE(SUM(elapsed_ms),0) FROM wf_node_run WHERE run_id = ?", Double.class, runId);
            long sumMs = sum == null ? 0 : Math.round(sum);
            if (sumMs > 0) {
                return sumMs;
            }
        } catch (Exception ignored) {
            // ignore
        }
        return System.currentTimeMillis() - startMs;
    }

    /**
     * 获取某次运行最后一个节点运行记录的输出计数。
     * <p>
     * 查询 {@code wf_node_run} 中该运行按 id 倒序的第一条记录的 {@code output_count}；无记录或异常时返回 0。
     *
     * @param runId 运行实例 ID
     * @return 最后一个节点的输出计数；无数据时返回 0
     */
    private int lastOutputCount(long runId) {
        try {
            List<Integer> counts = jdbc.queryForList("SELECT output_count FROM wf_node_run WHERE run_id = ? ORDER BY id DESC LIMIT 1", Integer.class, runId);
            if (!counts.isEmpty() && counts.get(0) != null) {
                return counts.get(0);
            }
        } catch (Exception ignored) {
            // ignore
        }
        return 0;
    }

    // ==================== 人工审核 ====================

    /**
     * 查询人工审核待办列表（最多 100 条）。
     * <p>
     * 联表 {@code wf_approval} 与 {@code wf_run} 获取运行编码/状态/定义 ID，按 id 倒序；
     * 支持按状态精确过滤（如“待审核”）。payload_json 与 decision_json 解析为结构化 Map 返回。
     * 只读操作，无副作用。
     *
     * @param status 状态过滤值，null/空白表示不过滤
     * @return 审核待办列表
     */
    public List<Map<String, Object>> listApprovals(String status) {
        StringBuilder sql = new StringBuilder(
                "SELECT a.*, r.run_code, r.status AS run_status, r.def_id, DATE_FORMAT(a.created_at, '%Y-%m-%d %H:%i:%s') AS created_at, " +
                        "DATE_FORMAT(a.decided_at, '%Y-%m-%d %H:%i:%s') AS decided_at " +
                        "FROM wf_approval a LEFT JOIN wf_run r ON a.run_id = r.id WHERE 1=1 ");
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isBlank()) {
            sql.append("AND a.status = ? ");
            args.add(status);
        }
        sql.append("ORDER BY a.id DESC LIMIT 100");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("runId", r.get("run_id"));
            m.put("runCode", r.get("run_code"));
            m.put("runStatus", r.get("run_status"));
            m.put("defId", r.get("def_id"));
            m.put("nodeId", r.get("node_id"));
            m.put("nodeLabel", r.get("node_label"));
            m.put("status", r.get("status"));
            m.put("message", r.get("message"));
            // 审核载荷与决策结果均为 JSON，解析为 Map 返回
            m.put("payload", JsonUtil.parseMap(String.valueOf(r.get("payload_json") == null ? "" : r.get("payload_json"))));
            m.put("decision", JsonUtil.parseMap(String.valueOf(r.get("decision_json") == null ? "" : r.get("decision_json"))));
            m.put("reviewer", r.get("reviewer"));
            m.put("comment", r.get("comment"));
            m.put("createdAt", r.get("created_at"));
            m.put("decidedAt", r.get("decided_at"));
            result.add(m);
        }
        return result;
    }

    /**
     * 按运行实例筛选其关联的审核记录（内部复用 {@link #listApprovals} 后按 runId 过滤）。
     *
     * @param runId 运行实例 ID
     * @return 该运行的审核记录列表
     */
    private List<Map<String, Object>> approvalsByRun(long runId) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> a : listApprovals(null)) {
            if (((Number) a.get("runId")).longValue() == runId) {
                result.add(a);
            }
        }
        return result;
    }

    /**
     * 处理人工审核待办：通过时恢复工作流执行，驳回时终止运行并结束 SSE 流。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>查询 {@code wf_approval}（不存在抛 43100）；校验状态必须为“待审核”（否则抛 43101）；</li>
     *   <li>查询关联 {@code wf_run}（不存在抛 43102），读取 approved（默认 true）、reviewer（默认当前登录用户名）、comment；</li>
     *   <li>更新审核记录状态为“已通过/已驳回”，写入 decision_json、reviewer、comment、decided_at；</li>
     *   <li>驳回分支：将 {@code wf_run} 置为“已驳回”并记录原因、结束时间；向前端写入 raw SSE 的 start 与 end 事件
     *       （status=rejected）后返回，并记录审计日志“人工审核驳回”；</li>
     *   <li>通过分支：按优先级加载图定义——挂起时随审核载荷保存的 definition → 运行绑定版本的图 → 定义草稿图；
     *       无法加载时抛 43103；</li>
     *   <li>将 {@code wf_run} 置回“运行中”，构造恢复载荷（definition、thread_id、decision、run_id、trace_id），
     *       调用 {@link #streamWorkflow} 请求 ai-service {@code /api/ai/workflow/resume}，写入审计日志“人工审核通过”。</li>
     * </ol>
     * 副作用：更新 {@code wf_approval}、{@code wf_run}；恢复执行期间继续写入 {@code wf_node_run}、{@code wf_approval}；
     * 写入审计日志；外部调用 ai-service SSE 恢复接口。
     * 异常：{@link BusinessException}——43100（待办不存在）、43101（已处理）、43102（运行实例不存在）、
     * 43103（无法加载工作流定义以恢复执行）。
     *
     * @param approvalId 审核待办 ID
     * @param body       审核请求体：approved、reviewer、comment
     * @param out        SSE 输出流（驳回时写入 start/end 事件，通过时透传恢复执行流）
     */
    public void resumeApproval(long approvalId, Map<String, Object> body, OutputStream out) {
        List<Map<String, Object>> approvals = jdbc.queryForList("SELECT * FROM wf_approval WHERE id = ?", approvalId);
        if (approvals.isEmpty()) {
            throw new BusinessException(43100, "审核待办不存在");
        }
        Map<String, Object> approval = approvals.get(0);
        if (!"待审核".equals(String.valueOf(approval.get("status")))) {
            throw new BusinessException(43101, "该审核待办已处理");
        }
        long runId = ((Number) approval.get("run_id")).longValue();
        String nodeId = String.valueOf(approval.get("node_id"));
        List<Map<String, Object>> runRows = jdbc.queryForList("SELECT * FROM wf_run WHERE id = ?", runId);
        if (runRows.isEmpty()) {
            throw new BusinessException(43102, "关联运行实例不存在");
        }
        Map<String, Object> run = runRows.get(0);
        boolean approved = JsonUtil.bool(body, "approved", true);
        String reviewer = JsonUtil.str(body, "reviewer", ContextUtil.username());
        String comment = JsonUtil.str(body, "comment");
        // 组装审核决策记录
        Map<String, Object> decision = new LinkedHashMap<>();
        decision.put("approved", approved);
        decision.put("reviewer", reviewer);
        decision.put("comment", comment);
        // 更新审核待办状态与决策信息
        jdbc.update("UPDATE wf_approval SET status = ?, decision_json = ?, reviewer = ?, comment = ?, decided_at = NOW() WHERE id = ?",
                approved ? "已通过" : "已驳回", JsonUtil.toJson(decision), reviewer, comment, approvalId);
        String runCode = String.valueOf(run.get("run_code"));
        String threadId = String.valueOf(run.get("thread_id"));
        if (!approved) {
            // 驳回：终止运行，并通过 raw SSE 通知前端流程已结束
            jdbc.update("UPDATE wf_run SET status = '已驳回', error_msg = ?, finished_at = NOW() WHERE id = ?",
                    comment.isBlank() ? "人工审核驳回" : "人工审核驳回：" + comment, runId);
            try {
                writeRawSse(out, "start", "{\"runId\":" + runId + ",\"runCode\":\"" + runCode + "\",\"threadId\":\"" + threadId + "\",\"mode\":\"resume\"}");
                String end = "{\"runId\":" + runId + ",\"runCode\":\"" + runCode + "\",\"threadId\":\"" + threadId + "\",\"status\":\"rejected\",\"message\":\"人工审核驳回，流程已终止\"}";
                writeRawSse(out, "end", end);
            } catch (IOException e) {
                log.warn("write rejected sse failed: {}", e.getMessage());
            }
            auditService.log("人工审核驳回", runCode + " / " + nodeId, "成功", comment);
            return;
        }
        String graphJson = null;
        // 优先使用挂起时随审核记录保存的图定义，确保未发布试运行的恢复与挂起时结构一致
        Map<String, Object> savedPayload = JsonUtil.parseMap(String.valueOf(approval.get("payload_json") == null ? "" : approval.get("payload_json")));
        Map<String, Object> savedDefinition = JsonUtil.asMap(savedPayload.get("definition"));
        if (!savedDefinition.isEmpty()) {
            graphJson = JsonUtil.toJson(savedDefinition);
        }
        // 其次使用运行绑定的版本图
        if (graphJson == null && run.get("version_id") != null) {
            List<String> g = jdbc.queryForList("SELECT graph_json FROM wf_version WHERE id = ?", String.class, run.get("version_id"));
            if (!g.isEmpty()) {
                graphJson = g.get(0);
            }
        }
        // 最后回退到定义草稿图
        if (graphJson == null && run.get("def_id") != null) {
            List<String> g = jdbc.queryForList("SELECT graph_json FROM wf_def WHERE id = ?", String.class, run.get("def_id"));
            if (!g.isEmpty()) {
                graphJson = g.get(0);
            }
        }
        if (graphJson == null || graphJson.isBlank()) {
            throw new BusinessException(43103, "无法加载工作流定义以恢复执行");
        }
        // 运行状态恢复为运行中，并调用 ai-service 恢复接口继续执行
        jdbc.update("UPDATE wf_run SET status = '运行中' WHERE id = ?", runId);
        // 恢复执行时同样按最新 Skill 定义解析 skillIds，避免审核期间 Skill 变更后仍使用旧提示词
        Map<String, Object> resumeDefinition = JsonUtil.parseMap(graphJson);
        enrichSkillBindings(resumeDefinition);
        Map<String, Object> payload = new LinkedHashMap<>();
        sandbox.authorizeManagedQa(payload);
        payload.put("definition", sandbox.managedInputs(resumeDefinition));
        payload.put("thread_id", threadId);
        payload.put("decision", decision);
        payload.put("run_id", runCode);
        payload.put("trace_id", ContextUtil.traceId());
        streamWorkflow("/api/ai/workflow/resume", payload, runId, runCode, threadId, System.currentTimeMillis(), out);
        auditService.log("人工审核通过", runCode + " / " + nodeId, "成功", comment);
    }

    /**
     * 向输出流写入一条原始 SSE 事件（格式：{@code event: xxx\ndata: yyy\n\n}）并立即刷新。
     *
     * @param out   SSE 输出流
     * @param event 事件名称
     * @param data  事件数据（JSON 字符串）
     * @throws IOException 写出失败时抛出
     */
    private void writeRawSse(OutputStream out, String event, String data) throws IOException {
        String block = "event: " + event + "\n" + "data: " + data + "\n\n";
        out.write(block.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    // ==================== 调度 / 事件触发 / 重试 ====================

    /**
     * 扫描并触发到期的定时调度工作流（由 {@link WorkflowScheduler} 周期调用）。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>查询 {@code wf_def} 中 {@code schedule_enabled = 1}、Cron 非空且
     *       {@code next_run_at IS NULL OR next_run_at <= NOW()} 的定义；</li>
     *   <li>解析 Cron 计算下一次执行时间并写回 {@code next_run_at}，同时更新 {@code last_run_at = NOW()}；
     *       Cron 非法或计算无下次时间则记录警告并跳过；</li>
     *   <li>若原 {@code next_run_at} 为 NULL（首次计算），仅初始化调度时间，不立即补跑；</li>
     *   <li>通过 {@code runningScheduledDefs} 集合抢占该定义（已在执行则跳过），防止定时任务并发重入；</li>
     *   <li>解析该定义的 {@code schedule_inputs_json} 作为输入参数，提交异步任务到 {@code triggerExecutor}
     *       执行 {@link #runWithRetries}（触发方式“定时调度”），执行完毕在 finally 中释放抢占标记。</li>
     * </ol>
     * 副作用：更新 {@code wf_def.next_run_at/last_run_at}；异步执行将创建 {@code wf_run} 等记录；
     * 不写审计日志（由 runStream/runWithRetries 记录）。
     */
    public void runDueSchedules() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM wf_def WHERE schedule_enabled = 1 AND schedule_cron IS NOT NULL AND schedule_cron <> '' " +
                        "AND (next_run_at IS NULL OR next_run_at <= NOW())");
        for (Map<String, Object> row : rows) {
            long defId = ((Number) row.get("id")).longValue();
            String cron = String.valueOf(row.get("schedule_cron"));
            LocalDateTime next;
            try {
                next = CronExpression.parse(cron).next(LocalDateTime.now());
            } catch (Exception e) {
                // Cron 非法：记录警告并跳过该定义
                log.warn("workflow {} has invalid schedule cron {}: {}", defId, cron, e.getMessage());
                continue;
            }
            if (next == null) {
                continue;
            }
            // 推进下次调度时间并记录本次调度时刻
            jdbc.update("UPDATE wf_def SET next_run_at = ?, last_run_at = NOW() WHERE id = ?", next.format(TS_FMT), defId);
            if (row.get("next_run_at") == null) {
                // 首次计算下次调度时间，不立即补跑
                continue;
            }
            // 并发去重：同一工作流定义已在执行中则跳过本次触发
            if (!runningScheduledDefs.add(defId)) {
                continue;
            }
            Map<String, Object> inputs = parseInputsJson(row.get("schedule_inputs_json"));
            // 异步执行（含重试），结束后释放并发标记
            CompletableFuture.runAsync(() -> {
                try {
                    runWithRetries(defId, inputs, "定时调度");
                } finally {
                    runningScheduledDefs.remove(defId);
                }
            }, triggerExecutor);
        }
    }

    /**
     * 按事件键触发所有启用了事件触发的工作流。
     * <p>
     * 查询 {@code wf_def} 中 {@code event_enabled = 1 AND event_key = ?} 的定义；对每个定义，
     * 合并其 {@code schedule_inputs_json} 默认输入与调用方传入的 inputs（调用方同名键覆盖默认值），
     * 异步触发（触发方式“事件触发”）；统计触发数量并写入审计日志“事件触发工作流”。
     * <p>
     * 副作用：异步执行将创建 {@code wf_run} 等记录；写入审计日志。
     *
     * @param eventKey 事件键（为空时直接返回 0）
     * @param inputs   调用方传入的事件输入参数，可为 null
     * @return 本次触发的工作流定义数量
     */
    public int triggerEvent(String eventKey, Map<String, Object> inputs) {
        if (eventKey == null || eventKey.isBlank()) {
            return 0;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, schedule_inputs_json FROM wf_def WHERE event_enabled = 1 AND event_key = ? ORDER BY id", eventKey.trim());
        int triggered = 0;
        for (Map<String, Object> row : rows) {
            long defId = ((Number) row.get("id")).longValue();
            // 合并定义默认输入与事件输入（事件输入优先）
            Map<String, Object> merged = new LinkedHashMap<>(parseInputsJson(row.get("schedule_inputs_json")));
            if (inputs != null) {
                merged.putAll(inputs);
            }
            triggerAsync(defId, merged, "事件触发");
            triggered++;
        }
        auditService.log("事件触发工作流", eventKey, "成功", "触发 " + triggered + " 个工作流");
        return triggered;
    }

    /**
     * 手动/按定义触发指定工作流。
     * <p>
     * 查询定义是否存在（不存在抛 43000），合并默认输入与传入输入后异步执行（含重试）。
     * 触发方式为空时默认“事件触发”。
     * <p>
     * 副作用：异步执行将创建 {@code wf_run} 等记录；不直接写审计日志（由执行链路记录）。
     * 异常：{@link BusinessException}——43000（工作流定义不存在）。
     *
     * @param defId       工作流定义 ID
     * @param inputs      触发输入参数，可为 null
     * @param triggerType 触发方式描述（如“手动触发”“事件触发”）
     */
    public void triggerDef(long defId, Map<String, Object> inputs, String triggerType) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, schedule_inputs_json FROM wf_def WHERE id = ?", defId);
        if (rows.isEmpty()) {
            throw new BusinessException(43000, "工作流定义不存在");
        }
        Map<String, Object> merged = new LinkedHashMap<>(parseInputsJson(rows.get(0).get("schedule_inputs_json")));
        if (inputs != null) {
            merged.putAll(inputs);
        }
        triggerAsync(defId, merged, triggerType == null || triggerType.isBlank() ? "事件触发" : triggerType);
    }

    /**
     * 将工作流执行（含重试）异步提交到触发执行器。
     *
     * @param defId       工作流定义 ID
     * @param inputs      输入参数
     * @param triggerType 触发方式描述
     */
    private void triggerAsync(long defId, Map<String, Object> inputs, String triggerType) {
        CompletableFuture.runAsync(() -> runWithRetries(defId, inputs, triggerType), triggerExecutor);
    }

    /**
     * 带重试地执行工作流：失败后按定义配置的最大重试次数与间隔重试。
     * <p>
     * 执行逻辑：
     * <ol>
     *   <li>读取 {@code wf_def} 的 {@code max_retries}/{@code retry_interval_sec}/{@code timeout_sec}
     *       （读取失败使用默认值 0/5/0）；maxRetries 裁剪到 [0,10]，retryIntervalSec 至少 1 秒；</li>
     *   <li>循环 attempt 从 0 到 maxRetries：构造请求体（defId、inputs、triggerType、retryCount=attempt、
     *       可选 timeoutSec）调用 {@link #runStream}（输出丢弃到 ByteArrayOutputStream），获取 runId；</li>
     *   <li>查询该次运行的 {@code wf_run.status}；只要状态不是“失败”即视为成功并返回；</li>
     *   <li>若已到达最大重试次数，写入审计日志“工作流触发重试耗尽”后返回；</li>
     *   <li>否则休眠 retryIntervalSec 秒后进行下一次尝试；线程被中断则恢复中断标记并返回。</li>
     * </ol>
     * 副作用：每次尝试都会创建一条 {@code wf_run} 记录及关联节点运行记录；重试耗尽时写入审计日志。
     *
     * @param defId       工作流定义 ID
     * @param inputs      输入参数（可为 null）
     * @param triggerType 触发方式描述
     */
    private void runWithRetries(long defId, Map<String, Object> inputs, String triggerType) {
        int maxRetries = 0;
        int retryIntervalSec = 5;
        int timeoutSec = 0;
        // 读取定义上的重试与超时配置
        try {
            Map<String, Object> def = jdbc.queryForMap(
                    "SELECT max_retries, retry_interval_sec, timeout_sec FROM wf_def WHERE id = ?", defId);
            maxRetries = def.get("max_retries") == null ? 0 : ((Number) def.get("max_retries")).intValue();
            retryIntervalSec = def.get("retry_interval_sec") == null ? 5 : ((Number) def.get("retry_interval_sec")).intValue();
            timeoutSec = def.get("timeout_sec") == null ? 0 : ((Number) def.get("timeout_sec")).intValue();
        } catch (Exception ignored) {
            // 使用默认值
        }
        maxRetries = Math.max(0, Math.min(maxRetries, 10));
        retryIntervalSec = Math.max(1, retryIntervalSec);
        // 尝试次数 = 首次执行 + 最多 maxRetries 次重试
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("defId", defId);
            body.put("inputs", inputs == null ? new LinkedHashMap<>() : inputs);
            body.put("triggerType", triggerType);
            body.put("retryCount", attempt);
            if (timeoutSec > 0) {
                body.put("timeoutSec", timeoutSec);
            }
            long runId = 0;
            try {
                // 异步调度和事件触发不能通过填写 triggerType 等参数获得页面问答的模型授权。
                runId = runStream(body, new ByteArrayOutputStream(), false);
            } catch (Exception e) {
                log.warn("workflow {} triggered run attempt {} failed: {}", defId, attempt, e.getMessage());
            }
            String status = "";
            if (runId > 0) {
                try {
                    status = jdbc.queryForObject("SELECT status FROM wf_run WHERE id = ?", String.class, runId);
                } catch (Exception ignored) {
                    // ignore
                }
            }
            // 非“失败”状态（成功/待审核/已驳回等）均不再重试
            if (!"失败".equals(status)) {
                return;
            }
            if (attempt >= maxRetries) {
                auditService.log("工作流触发重试耗尽", triggerType + " / " + defId, "失败", "已重试 " + maxRetries + " 次");
                return;
            }
            try {
                // 按配置间隔等待后重试
                Thread.sleep(retryIntervalSec * 1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * 解析调度输入 JSON 字符串为 Map；null、空白或解析失败时返回空的有序 Map。
     *
     * @param json 原始 JSON 字段值（可为 null）
     * @return 解析后的输入参数 Map（永不为 null）
     */
    private Map<String, Object> parseInputsJson(Object json) {
        if (json == null) {
            return new LinkedHashMap<>();
        }
        String text = String.valueOf(json).trim();
        if (text.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> parsed = JsonUtil.parseMap(text);
        return parsed == null ? new LinkedHashMap<>() : parsed;
    }

    /**
     * 工作流模块统计：定义总数、运行总数、成功运行数、待审核数。
     * <p>
     * 只读查询 {@code wf_def}、{@code wf_run}、{@code wf_approval}，不写数据库、不记录审计日志。
     *
     * @return 包含 defs、runs、success、pendingApprovals 的统计 Map
     */
    public Map<String, Object> stats() {
        Map<String, Object> result = new LinkedHashMap<>();
        Integer defs = jdbc.queryForObject("SELECT COUNT(*) FROM wf_def", Integer.class);
        Integer runs = jdbc.queryForObject("SELECT COUNT(*) FROM wf_run", Integer.class);
        Integer success = jdbc.queryForObject("SELECT COUNT(*) FROM wf_run WHERE status = '成功'", Integer.class);
        Integer pending = jdbc.queryForObject("SELECT COUNT(*) FROM wf_approval WHERE status = '待审核'", Integer.class);
        result.put("defs", defs == null ? 0 : defs);
        result.put("runs", runs == null ? 0 : runs);
        result.put("success", success == null ? 0 : success);
        result.put("pendingApprovals", pending == null ? 0 : pending);
        return result;
    }
}
