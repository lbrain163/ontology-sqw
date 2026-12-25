package com.ontology.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.config.PublicSandbox;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.io.OutputStream;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 智能问答服务：提供知识库 RAG 问答会话管理、流式问答、引用溯源、反馈收集与问答统计。
 * <p>
 * 职责：
 * <ul>
 *   <li>会话管理：列出当前租户下的问答会话、创建会话；</li>
 *   <li>消息查询：按会话查询历史消息，并附带每条消息最新的用户反馈（up/down）；</li>
 *   <li>流式问答 {@link #askStream}：校验/创建会话、写入用户消息、携带历史与检索参数调用 ai-service 的
 *       {@code /api/ai/rag/ask} SSE 接口，流式透传 delta 事件，在 end 事件时补全引用文档信息、
 *       持久化 assistant 回答并回填 sessionId/messageId/sessionKey；</li>
 *   <li>反馈 {@link #feedback}：对指定回答消息写入 up/down 反馈；</li>
 *   <li>统计 {@link #stats}：聚合问答总数、点赞/点踩数、会话数与满意度。</li>
 * </ul>
 * 主要依赖：{@link JdbcTemplate}、{@link AiServiceClient}（SSE 调用 {@code /api/ai/rag/ask}）、
 * {@link AuditService}、{@link ModelConfigService}（解析对话模型、可用模型集合与 Embedding 配置）、
 * {@link ContextUtil}（租户/用户/traceId 上下文）。
 * 涉及数据表：{@code qa_session}、{@code qa_message}、{@code qa_feedback}、{@code kb_doc}（读取引用文档名称/分类/版本）、
 * {@code audit_log}（通过审计服务写入）。
 * 外部服务/API：ai-service {@code /api/ai/rag/ask}（SSE）。
 */
@Service
public class QaService {

    /** 日志记录器，用于记录问答结束事件处理失败等异常。 */
    private static final Logger log = LoggerFactory.getLogger(QaService.class);
    /** JSON 对象映射器（复用全局配置），用于解析/改写 SSE 事件数据与序列化引用信息。 */
    private static final ObjectMapper MAPPER = JsonUtil.mapper();

    /** JDBC 模板，用于操作问答会话、消息、反馈及读取知识文档元信息。 */
    private final JdbcTemplate jdbc;
    /** AI 服务客户端，用于以 SSE 方式调用 {@code /api/ai/rag/ask}。 */
    private final AiServiceClient aiClient;
    /** 审计服务，用于记录问答与反馈操作。 */
    private final AuditService auditService;
    /** 模型配置服务，用于解析对话模型配置、可用模型集合与默认 Embedding 配置。 */
    private final ModelConfigService modelConfigService;
    private final PublicSandbox sandbox;

    /**
     * 构造问答服务。
     *
     * @param jdbc               JDBC 模板
     * @param aiClient           AI 服务客户端
     * @param auditService       审计服务
     * @param modelConfigService 模型配置服务
     */
    public QaService(JdbcTemplate jdbc, AiServiceClient aiClient, AuditService auditService,
                     ModelConfigService modelConfigService, PublicSandbox sandbox) {
        this.jdbc = jdbc;
        this.aiClient = aiClient;
        this.auditService = auditService;
        this.modelConfigService = modelConfigService;
        this.sandbox = sandbox;
    }

    /**
     * 查询当前租户的问答会话列表（最多 50 条）。
     * <p>
     * 按 {@code updated_at} 倒序返回会话基础字段（id、session_key、title、user_id、格式化后的 updated_at/created_at）。
     * 只读操作，无副作用。
     *
     * @return 当前租户的会话列表
     */
    public List<Map<String, Object>> listSessions() {
        return jdbc.queryForList(
                "SELECT id, session_key, title, user_id, DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') AS updated_at, " +
                        "DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS created_at FROM qa_session WHERE tenant_id = ? AND user_id = ? ORDER BY updated_at DESC LIMIT 50",
                ContextUtil.tenantId(), ContextUtil.userId());
    }

    /**
     * 创建新的问答会话并返回会话详情。
     * <p>
     * 标题为空时默认“新会话”；插入 {@code qa_session} 后按主键回查会话信息。
     * 副作用：写入 {@code qa_session} 表。
     *
     * @param body 请求体，可包含 {@code title}
     * @return 新建会话的详情 Map（id、session_key、title、user_id、updated_at）
     */
    public Map<String, Object> createSession(Map<String, Object> body) {
        String title = JsonUtil.str(body, "title", "新会话");
        long id = insertSession(title);
        return sessionById(id);
    }

    /**
     * 插入一条新的问答会话记录。
     * <p>
     * 生成 16 位去连字符 UUID 作为 {@code session_key}，标题截断到 60 字符以内，
     * 写入当前请求上下文的 {@code user_id} 与 {@code tenant_id}，并返回自增主键。
     * 副作用：写入 {@code qa_session} 表。
     *
     * @param title 会话标题
     * @return 新会话的自增主键 ID；获取失败时返回 0
     */
    private long insertSession(String title) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO qa_session (session_key, title, user_id, tenant_id) VALUES (?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            // session_key：去连字符 UUID 的前 16 位
            ps.setString(1, UUID.randomUUID().toString().replace("-", "").substring(0, 16));
            // 标题最长 60 字符
            ps.setString(2, title.length() > 60 ? title.substring(0, 60) : title);
            ps.setString(3, ContextUtil.userId());
            ps.setString(4, ContextUtil.tenantId());
            return ps;
        }, kh);
        return kh.getKey() == null ? 0 : kh.getKey().longValue();
    }

    /**
     * 按主键查询问答会话基础信息。
     * <p>
     * 返回字段：id、session_key、title、user_id、格式化后的 updated_at；不存在时返回空 Map。
     * 只读操作，无副作用。
     *
     * @param id 会话 ID
     * @return 会话信息 Map；不存在时返回空 Map
     */
    private Map<String, Object> sessionById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, session_key, title, user_id, DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') AS updated_at FROM qa_session WHERE id = ? AND tenant_id = ? AND user_id = ?",
                id, ContextUtil.tenantId(), ContextUtil.userId());
        return rows.isEmpty() ? new LinkedHashMap<>() : rows.get(0);
    }

    /**
     * 查询指定会话的历史消息列表（按消息 ID 升序）。
     * <p>
     * 每条消息返回 id、sessionId、role、content、解析后的 {@code citations} 引用数组、model、traceId、createdAt，
     * 并额外查询 {@code qa_feedback} 中该消息最新一条反馈作为 {@code feedback}（无反馈为空串）。
     * 只读操作，无副作用。
     *
     * @param sessionId 会话 ID
     * @return 消息列表（含引用与反馈信息）
     */
    public List<Map<String, Object>> getMessages(long sessionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, session_id, role, content, reasoning, citations_json, model, trace_id, DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS created_at " +
                        "FROM qa_message WHERE session_id = ? AND session_id IN (SELECT id FROM qa_session WHERE tenant_id = ? AND user_id = ?) ORDER BY id",
                sessionId, ContextUtil.tenantId(), ContextUtil.userId());
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("sessionId", r.get("session_id"));
            m.put("role", r.get("role"));
            m.put("content", r.get("content"));
            m.put("reasoning", r.get("reasoning") == null ? "" : r.get("reasoning"));
            // 引用信息以 JSON 数组存储，解析为列表返回
            m.put("citations", JsonUtil.parseList(String.valueOf(r.get("citations_json") == null ? "" : r.get("citations_json"))));
            m.put("model", r.get("model"));
            m.put("traceId", r.get("trace_id"));
            m.put("createdAt", r.get("created_at"));
            // 查询该消息最新一条用户反馈（up/down）
            List<String> ratings = jdbc.queryForList("SELECT rating FROM qa_feedback WHERE message_id = ? ORDER BY id DESC LIMIT 1",
                    String.class, r.get("id"));
            m.put("feedback", ratings.isEmpty() ? "" : ratings.get(0));
            result.add(m);
        }
        return result;
    }

    /**
     * 执行知识库 RAG 流式问答（SSE 透传给调用方）。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>校验问题非空；若传入 sessionId 不存在则视为新建会话；</li>
     *   <li>新会话以问题前若干字符作为标题创建；已有会话取最近 6 条消息中的完整问答对作为历史；</li>
     *   <li>先将用户问题写入 {@code qa_message}（role=user，带 traceId）；</li>
     *   <li>组装请求载荷：问题、知识空间范围（spaceIds/spaceId）、top_k（默认 5）、阈值（默认 0.0）、
     *       tenant_id、history、trace_id、可选 model、解析后的 model_config、model_configs、embedding_config；</li>
     *   <li>调用 ai-service {@code /api/ai/rag/ask} 以 SSE 流式返回；</li>
     *   <li>事件处理：{@code delta} 累积回答内容并原样透传；{@code end} 时补全每个引用的文档名称/分类/版本，
     *       将 assistant 回答（含 citations_json、model、trace_id）写入 {@code qa_message}，更新会话时间，
     *       并在结束事件中回填 {@code sessionId}/{@code messageId}/{@code sessionKey} 后返回；</li>
     *   <li>开始和错误事件也回填会话 ID，便于用户在原会话重试。仅在回答落库后审计为成功。</li>
     * </ol>
     * 副作用：写入 {@code qa_message}（用户消息 + assistant 回答）、更新 {@code qa_session.updated_at}、
     * 写入 {@code audit_log}；外部调用 ai-service SSE 接口。
     * 异常：{@link BusinessException}——44100（问题为空）。结束事件处理异常仅记录 warn 日志并原样透传数据。
     *
     * @param body 请求体：question、sessionId、spaceIds/spaceId、topK、threshold、model 等
     * @param out  SSE 输出流（由控制器传入，直接写给前端）
     */
    public void askStream(Map<String, Object> body, OutputStream out) {
        String question = JsonUtil.str(body, "question");
        if (question.isEmpty()) {
            throw new BusinessException(44100, "请输入问题");
        }
        long sessionId = JsonUtil.lng(body, "sessionId", 0);
        // 传入的会话 ID 不存在时按新建会话处理
        if (sessionId > 0) {
            Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM qa_session WHERE id = ? AND tenant_id = ? AND user_id = ?",
                    Integer.class, sessionId, ContextUtil.tenantId(), ContextUtil.userId());
            if (exists == null || exists == 0) {
                sessionId = 0;
            }
        }
        List<Map<String, Object>> history = new ArrayList<>();
        if (sessionId <= 0) {
            // 新会话：以问题文本作为标题
            sessionId = insertSession(question);
        } else {
            // 失败的提问仍保留在会话中，但不重复送入模型。按时间顺序只发送完整的问答对。
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT role, content FROM qa_message WHERE session_id = ? ORDER BY id DESC LIMIT 6", sessionId);
            for (int i = rows.size() - 1; i > 0; i--) {
                if ("user".equals(rows.get(i).get("role")) && "assistant".equals(rows.get(i - 1).get("role"))) {
                    history.add(rows.get(i));
                    history.add(rows.get(i - 1));
                }
            }
        }
        final long actualSessionId = sessionId;
        // 持久化用户问题（先落库再请求模型，保证即使模型失败也有提问记录）
        jdbc.update("INSERT INTO qa_message (session_id, role, content, trace_id) VALUES (?,?,?,?)",
                actualSessionId, "user", question, ContextUtil.traceId());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("question", question);
        // 知识空间范围：支持 spaceIds 列表或单个 spaceId
        Object spaceIds = body.get("spaceIds");
        if (spaceIds instanceof List<?> && !((List<?>) spaceIds).isEmpty()) {
            payload.put("space_ids", spaceIds);
        } else if (body.get("spaceId") != null && JsonUtil.lng(body, "spaceId", 0) > 0) {
            payload.put("space_ids", List.of(JsonUtil.lng(body, "spaceId", 0)));
        }
        payload.put("top_k", JsonUtil.intVal(body, "topK", 5));
        payload.put("threshold", JsonUtil.dbl(body, "threshold", 0.0));
        payload.put("tenant_id", ContextUtil.tenantId());
        payload.put("history", history);
        payload.put("trace_id", ContextUtil.traceId());
        // 授权由服务器决定。即使 AI 侧已接入中继，后端未开启时仍不允许外发。
        if (sandbox.enabled()) {
            payload.put("managed_approved", sandbox.managedQa());
        } else {
            String requestedModel = JsonUtil.str(body, "model");
            if (!requestedModel.isEmpty()) {
                payload.put("model", requestedModel);
            }
            payload.put("model_config", modelConfigService.resolveForAgent(requestedModel));
            payload.put("model_configs", modelConfigService.usableConfigs());
            payload.put("embedding_config", modelConfigService.defaultEmbeddingConfig());
        }

        StringBuilder answerBuf = new StringBuilder();
        // 模型思考过程累积（reasoning 事件），用于落库与 end 事件回填
        StringBuilder reasoningBuf = new StringBuilder();
        final Map<String, Object> sessionInfo = sessionById(actualSessionId);
        AtomicBoolean answerSaved = new AtomicBoolean();
        aiClient.streamSse("/api/ai/rag/ask", payload, out, (event, data) -> {
            if ("start".equals(event) || "error".equals(event)) {
                // 用户问题已经落库，即使随后断流也可以在本会话重试。
                Map<String, Object> metadata = JsonUtil.parseMap(data);
                metadata.put("sessionId", actualSessionId);
                return JsonUtil.toJson(metadata);
            }
            if ("reasoning".equals(event)) {
                // reasoning：累积模型思考过程增量并原样透传给前端
                try {
                    JsonNode node = MAPPER.readTree(data);
                    reasoningBuf.append(node.path("content").asText(""));
                } catch (Exception ignored) {
                    // ignore parse error
                }
                return data;
            }
            if ("delta".equals(event)) {
                // delta：累积模型增量输出，用于在 end 事件缺少 content 时兜底
                try {
                    JsonNode node = MAPPER.readTree(data);
                    answerBuf.append(node.path("content").asText(""));
                } catch (Exception ignored) {
                    // ignore parse error
                }
                return data;
            }
            if ("end".equals(event)) {
                try {
                    ObjectNode node = (ObjectNode) MAPPER.readTree(data);
                    // 结束事件优先取服务端 content，缺失时使用累积的 delta 内容
                    String content = node.path("content").asText(answerBuf.toString());
                    ArrayNode citations = node.has("citations") && node.get("citations").isArray()
                            ? (ArrayNode) node.get("citations") : MAPPER.createArrayNode();
                    // 为每条引用补全知识文档名称、分类、版本（按 doc_id 查 kb_doc）
                    for (JsonNode c : citations) {
                        if (!(c instanceof ObjectNode)) {
                            continue;
                        }
                        ObjectNode co = (ObjectNode) c;
                        long docId = co.path("doc_id").asLong();
                        if (docId > 0) {
                            List<Map<String, Object>> docRows = jdbc.queryForList(
                                    "SELECT name, category, version FROM kb_doc WHERE id = ?", docId);
                            if (!docRows.isEmpty()) {
                                co.put("docName", String.valueOf(docRows.get(0).get("name")));
                                co.put("category", String.valueOf(docRows.get(0).get("category")));
                                co.put("version", String.valueOf(docRows.get(0).get("version")));
                            } else {
                                co.put("docName", "文档 #" + docId);
                            }
                        }
                    }
                    node.set("citations", citations);
                    KeyHolder kh = new GeneratedKeyHolder();
                    String citationsJson = MAPPER.writeValueAsString(citations);
                    String model = node.path("model").asText("");
                    // 思考过程优先取服务端 end 事件字段，缺失时使用累积的 reasoning 事件内容
                    String reasoning = node.has("reasoning")
                            ? node.path("reasoning").asText(reasoningBuf.toString()) : reasoningBuf.toString();
                    // 持久化 assistant 回答（含思考过程、引用 JSON、模型名、traceId），返回自增消息 ID
                    jdbc.update(con -> {
                        PreparedStatement ps = con.prepareStatement(
                                "INSERT INTO qa_message (session_id, role, content, reasoning, citations_json, model, trace_id) VALUES (?,?,?,?,?,?,?)",
                                Statement.RETURN_GENERATED_KEYS);
                        ps.setLong(1, actualSessionId);
                        ps.setString(2, "assistant");
                        ps.setString(3, content);
                        ps.setString(4, reasoning);
                        ps.setString(5, citationsJson);
                        ps.setString(6, model);
                        ps.setString(7, ContextUtil.traceId());
                        return ps;
                    }, kh);
                    answerSaved.set(true);
                    long messageId = kh.getKey() == null ? 0 : kh.getKey().longValue();
                    // 在结束事件中回填前端需要的会话与消息标识与思考过程
                    node.put("sessionId", actualSessionId);
                    node.put("messageId", messageId);
                    node.put("sessionKey", String.valueOf(sessionInfo.getOrDefault("session_key", "")));
                    node.put("reasoning", reasoning);
                    return MAPPER.writeValueAsString(node);
                } catch (Exception e) {
                    log.warn("handle qa end event failed: {}", e.getMessage());
                    return data;
                }
            }
            return data;
        });
        // HTTP 200 也可能只收到 error 或中途断流。
        jdbc.update("UPDATE qa_session SET updated_at = NOW() WHERE id = ?", actualSessionId);
        auditService.log("执行智能问答", question.length() > 40 ? question.substring(0, 40) : question,
                answerSaved.get() ? "成功" : "失败", "会话 " + actualSessionId);
    }

    /**
     * 删除问答会话（P2-06 / T31）：级联清理反馈、消息与会话本身。
     *
     * <p>仅允许删除当前租户、当前用户自己的会话；不属于当前用户或不存在时返回 44103（404），
     * 避免越权探测他人会话 ID。</p>
     *
     * @param id 会话 ID
     * @throws BusinessException 44103（会话不存在或不属于当前用户）
     */
    public void deleteSession(long id) {
        // 1. 归属校验：tenant_id + user_id 双重限制，保证多租户与个人会话隔离
        Integer owns = jdbc.queryForObject(
                "SELECT COUNT(*) FROM qa_session WHERE id = ? AND tenant_id = ? AND user_id = ?",
                Integer.class, id, ContextUtil.tenantId(), ContextUtil.userId());
        if (owns == null || owns == 0) {
            throw new BusinessException(44103, "会话不存在", 404);
        }
        // 2. 级联清理：反馈与消息没有外键约束，这里按 session_id 显式删除，最后删除会话主记录
        jdbc.update("DELETE FROM qa_feedback WHERE session_id = ?", id);
        jdbc.update("DELETE FROM qa_message WHERE session_id = ?", id);
        jdbc.update("DELETE FROM qa_session WHERE id = ? AND tenant_id = ? AND user_id = ?",
                id, ContextUtil.tenantId(), ContextUtil.userId());
        auditService.log("删除问答会话", String.valueOf(id), "成功", "");
    }

    /**
     * 提交问答反馈（点赞/点踩）。
     * <p>
     * 校验 messageId 必填；若未传 sessionId 则根据消息反查所属会话；向 {@code qa_feedback} 插入一条反馈记录
     * （message_id、session_id、rating、comment、当前 user_id），并写入审计日志“问答反馈”。
     * 异常：{@link BusinessException}——44101（缺少消息标识）。
     *
     * @param body 反馈请求体：messageId、sessionId（可选）、rating（默认 up）、comment（可选）
     * @return 包含 messageId、rating、submitted=true 的结果 Map
     */
    public Map<String, Object> feedback(Map<String, Object> body) {
        long messageId = JsonUtil.lng(body, "messageId", 0);
        long sessionId = JsonUtil.lng(body, "sessionId", 0);
        String rating = JsonUtil.str(body, "rating", "up");
        if (messageId <= 0) {
            throw new BusinessException(44101, "缺少消息标识");
        }
        List<Long> ids = jdbc.queryForList("SELECT m.session_id FROM qa_message m JOIN qa_session s ON s.id=m.session_id " +
                        "WHERE m.id=? AND s.tenant_id=? AND s.user_id=?", Long.class, messageId, ContextUtil.tenantId(), ContextUtil.userId());
        if (ids.isEmpty() || (sessionId > 0 && sessionId != ids.get(0))) {
            throw new BusinessException(44102, "消息不存在");
        }
        sessionId = ids.get(0);
        jdbc.update("INSERT INTO qa_feedback (message_id, session_id, rating, comment, user_id) VALUES (?,?,?,?,?)",
                messageId, sessionId, rating, JsonUtil.str(body, "comment"), ContextUtil.userId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("messageId", messageId);
        result.put("rating", rating);
        result.put("submitted", true);
        auditService.log("问答反馈", String.valueOf(messageId), "成功", rating);
        return result;
    }

    /**
     * 聚合问答统计指标。
     * <p>
     * 统计口径：assistant 消息总数、点赞数、点踩数、会话总数，并在真实计数上叠加既有演示基数
     * （total+128、up+86、down+3、sessions+12）；满意度按 {@code 90.0 + min(8.0, up * 0.5)} 计算并保留一位小数。
     * 只读查询，不写数据库、不记录审计日志。
     *
     * @return 包含 total、up、down、sessions、satisfaction 的统计 Map
     */
    public Map<String, Object> stats() {
        Map<String, Object> result = new LinkedHashMap<>();
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM qa_message WHERE role='assistant'", Integer.class);
        Integer up = jdbc.queryForObject("SELECT COUNT(*) FROM qa_feedback WHERE rating='up'", Integer.class);
        Integer down = jdbc.queryForObject("SELECT COUNT(*) FROM qa_feedback WHERE rating='down'", Integer.class);
        Integer sessions = jdbc.queryForObject("SELECT COUNT(*) FROM qa_session", Integer.class);
        // 注意：以下常量偏移为既有演示基数，保持原逻辑
        result.put("total", (total == null ? 0 : total) + 128);
        result.put("up", (up == null ? 0 : up) + 86);
        result.put("down", (down == null ? 0 : down) + 3);
        result.put("sessions", (sessions == null ? 0 : sessions) + 12);
        result.put("managedQa", sandbox.managedQa());
        if (sandbox.managedQa()) result.put("managedModel", PublicSandbox.MANAGED_MODEL);
        // 满意度：基础 90 分，按真实点赞数最多上浮 8 分
        double satisfaction = 90.0 + Math.min(8.0, (up == null ? 0 : up) * 0.5);
        result.put("satisfaction", Math.round(satisfaction * 10) / 10.0);
        return result;
    }
}
