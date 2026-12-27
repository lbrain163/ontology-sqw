package com.ontology.platform.service;

import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.PublicSandbox;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 能源门户的智能体目录和会话视图。读写均使用代理签发的客户端身份。 */
@Service
public class OpenAgentService {
    // 普通智能体的上线状态为“运行中”。编排型还必须能加载实际绑定的发布快照。
    static final String AVAILABLE_AGENT = """
            a.status = '运行中' AND (a.workflow_def_id IS NULL OR EXISTS (
                SELECT 1 FROM wf_version v JOIN wf_def d ON d.id = v.def_id
                WHERE v.def_id = a.workflow_def_id AND v.id = a.workflow_version_id AND v.status = '已发布'
            ))
            """;
    private static final String CLIENT_SESSIONS = """
            FROM agent_session s JOIN biz_agent a ON a.id = s.agent_id
            WHERE s.tenant_id = ? AND s.user_id = ? AND s.agent_type = 'biz' AND
            """ + AVAILABLE_AGENT;

    private final JdbcTemplate jdbc;
    private final PublicSandbox sandbox;

    public OpenAgentService(JdbcTemplate jdbc, PublicSandbox sandbox) {
        this.jdbc = jdbc;
        this.sandbox = sandbox;
    }

    public record Card(long id, String name, String description, String category, String model,
                       String icon, String color, String status, long callCount, String agentKind,
                       String workflowVersion) {}
    public record Session(long id, long agentId, String title, String createdAt, String updatedAt) {}
    public record Message(String question, String answer, String createdAt) {}

    public List<Card> agents(Long scopedId, String q, String category) {
        if (q.length() > 256 || category.length() > 64) {
            throw new BusinessException(40000, "搜索词最多 256 字，类别最多 64 字");
        }
        StringBuilder sql = new StringBuilder("""
                SELECT a.id, a.name, a.description, a.category, COALESCE(a.model, '') AS model,
                       a.icon, a.color, a.status, a.call_count, a.workflow_def_id, a.workflow_version
                FROM biz_agent a LEFT JOIN wf_def d ON d.id = a.workflow_def_id WHERE
                """).append(AVAILABLE_AGENT);
        List<Object> args = new ArrayList<>();
        if (scopedId != null) {
            sql.append(" AND a.id = ?");
            args.add(scopedId);
        }
        if (!category.isBlank()) {
            sql.append(" AND a.category = ?");
            args.add(category.strip());
        }
        if (!q.isBlank()) {
            // LOCATE 按字面匹配，与页面检索一致，% 和 _ 不作为通配符。
            sql.append(" AND (LOCATE(?, a.name) OR LOCATE(?, a.description) OR LOCATE(?, a.category) OR LOCATE(?, d.name))");
            for (int i = 0; i < 4; i++) args.add(q.strip());
        }
        sql.append(" ORDER BY a.id");
        return jdbc.query(sql.toString(), (r, row) -> new Card(r.getLong("id"), r.getString("name"),
                r.getString("description"), r.getString("category"),
                sandbox.managedQa() ? PublicSandbox.MANAGED_MODEL : r.getString("model"),
                r.getString("icon"), r.getString("color"), r.getString("status"), r.getLong("call_count"),
                r.getObject("workflow_def_id") == null ? "config" : "workflow", r.getString("workflow_version")),
                args.toArray());
    }

    public List<Session> sessions() {
        String sql = """
                SELECT s.id, s.agent_id, s.title, DATE_FORMAT(s.created_at, '%Y-%m-%d %H:%i:%s') AS created_at,
                       DATE_FORMAT(s.updated_at, '%Y-%m-%d %H:%i:%s') AS updated_at
                """ + CLIENT_SESSIONS + " ORDER BY s.updated_at DESC, s.id DESC";
        return jdbc.query(sql, (r, row) -> new Session(r.getLong("id"), r.getLong("agent_id"), r.getString("title"),
                r.getString("created_at"), r.getString("updated_at")), ContextUtil.tenantId(), ContextUtil.userId());
    }

    private void requireSession(long sessionId, Long agentId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT s.agent_id " + CLIENT_SESSIONS + " AND s.id = ?",
                ContextUtil.tenantId(), ContextUtil.userId(), sessionId);
        if (rows.isEmpty() || (agentId != null && JsonUtil.lng(rows.get(0), "agent_id", 0) != agentId)) {
            throw new BusinessException(43208, "会话不存在", 404);
        }
    }

    public List<Message> messages(long sessionId) {
        requireSession(sessionId, null);
        // 每轮问题与回答共享独立的 trace_id，避免并发请求的消息交错时错误配对。
        return jdbc.query("""
                SELECT q.content AS question, COALESCE(r.content, '') AS answer,
                       DATE_FORMAT(q.created_at, '%Y-%m-%d %H:%i:%s') AS created_at
                FROM agent_message q LEFT JOIN agent_message r
                  ON r.session_id = q.session_id AND r.trace_id = q.trace_id AND r.role = 'assistant'
                WHERE q.session_id = ? AND q.role = 'user' ORDER BY q.id
                """, (r, row) -> new Message(r.getString("question"), r.getString("answer"), r.getString("created_at")),
                sessionId);
    }

    /** 只接受问题与可选会话。提示词、知识空间、工具和历史均由平台决定。 */
    public Map<String, Object> chatInput(long agentId, Map<String, Object> body) {
        if (body == null || !(body.get("question") instanceof String question)
                || question.isBlank() || question.length() > 8000) {
            throw new BusinessException(43207, "请输入不超过 8000 字的问题");
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("question", question.strip());
        if (body.get("sessionId") != null) {
            String value = body.get("sessionId").toString();
            long sessionId = JsonUtil.lng(body, "sessionId", 0);
            if (sessionId <= 0 || !value.equals(Long.toString(sessionId))) {
                throw new BusinessException(40000, "sessionId 必须是正整数");
            }
            requireSession(sessionId, agentId);
            input.put("sessionId", sessionId);
        }
        return input;
    }

    static boolean energyClient() {
        return "true".equals(ContextUtil.attr("energyClient", ""));
    }

    /** 持久化仍走原始事件处理器。门户只接收回答正文和会话标识，不回传推理、工具参数与工作流输出。 */
    static AiServiceClient.SseEventHandler externalEvents(AiServiceClient.SseEventHandler handler) {
        if (!energyClient()) return handler;
        return (event, data) -> {
            try {
                String processed = handler.handle(event, data);
                if (processed == null) return null;
                if ("error".equals(event)) return JsonUtil.toJson(Map.of("message", "智能体暂时无法回答，请稍后重试"));
                if (!"start".equals(event) && !"delta".equals(event) && !"end".equals(event)) return null;
                Map<String, Object> source = JsonUtil.parseMap(processed);
                Map<String, Object> result = new LinkedHashMap<>();
                if (!"delta".equals(event)) {
                    for (String field : List.of("sessionId", "agentId", "messageId")) {
                        if (source.get(field) instanceof Number id) result.put(field, id);
                    }
                }
                if (!"start".equals(event) && source.get("content") instanceof String text) {
                    result.put("content", text);
                }
                return JsonUtil.toJson(result);
            } catch (RuntimeException ignored) {
                // AiServiceClient 对抛出异常的处理器默认回传原始事件，门户必须拒绝该回退。
                return null;
            }
        };
    }
}
