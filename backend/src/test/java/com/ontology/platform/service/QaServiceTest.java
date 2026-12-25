package com.ontology.platform.service;

import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.PublicSandbox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class QaServiceTest {
    private static final String QUESTION = "山东今年光伏发电量日期排名情况";
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final AuditService audit = mock(AuditService.class);
    private final AiServiceClient client = mock(AiServiceClient.class);
    private final QaService service = new QaService(db, client, audit, mock(ModelConfigService.class), new PublicSandbox(false));
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    @BeforeEach
    void newSession() {
        when(db.update(any(PreparedStatementCreator.class), any(KeyHolder.class)))
                .thenAnswer(call -> insertWithKey(call.getArgument(1), 17L))
                .thenAnswer(call -> insertWithKey(call.getArgument(1), 23L));
    }

    private int insertWithKey(KeyHolder keys, long id) {
        keys.getKeyList().add(Map.of("id", id));
        return 1;
    }

    private void askWith(Consumer<AiServiceClient.SseEventHandler> stream) {
        doAnswer(call -> {
            AiServiceClient.SseEventHandler callback = call.getArgument(3);
            assertEquals(17, JsonUtil.parseMap(callback.handle("start", "{}")).get("sessionId"));
            stream.accept(callback);
            return null;
        }).when(client).streamSse(eq("/api/ai/rag/ask"), any(), same(out), any());
        service.askStream(Map.of("question", QUESTION), out);
    }

    @Test
    void errorKeepsTheSessionWithoutSavingOrCountingAnAnswer() {
        askWith(callback -> {
            String data = callback.handle("error", "{\"code\":60006,\"message\":\"公开演示限制\"}");
            assertEquals(Map.of("code", 60006, "message", "公开演示限制", "sessionId", 17), JsonUtil.parseMap(data));
        });
        verify(db, times(1)).update(any(PreparedStatementCreator.class), any(KeyHolder.class));
        verify(audit).log("执行智能问答", QUESTION, "失败", "会话 17");
    }

    @Test
    void truncatedStreamIsNotSuccessful() {
        askWith(callback -> callback.handle("delta", "{\"content\":\"尚未完成\"}"));
        verify(audit).log("执行智能问答", QUESTION, "失败", "会话 17");
    }

    @Test
    void retryOnlyIncludesCompletedTurnsInHistory() {
        Map<String, Object> question = Map.of("role", "user", "content", "上次提问");
        Map<String, Object> answer = Map.of("role", "assistant", "content", "上次回答");
        Map<String, Object> failed = Map.of("role", "user", "content", QUESTION);
        when(db.queryForObject(contains("COUNT(*) FROM qa_session"), eq(Integer.class), eq(17L), eq("default"), eq("system"))).thenReturn(1);
        when(db.queryForList(contains("SELECT role, content"), eq(17L)))
                .thenReturn(List.of(failed, answer, question, failed));
        service.askStream(Map.of("sessionId", 17, "question", QUESTION), out);
        verify(client).streamSse(eq("/api/ai/rag/ask"), argThat(body ->
                List.of(question, answer).equals(((Map<?, ?>) body).get("history"))), same(out), any());
        verify(db, never()).update(any(PreparedStatementCreator.class), any(KeyHolder.class));
    }

    @Test
    void managedApprovalOnlyComesFromTheServer() {
        PublicSandbox sandbox = new PublicSandbox(true);
        ModelConfigService configs = mock(ModelConfigService.class);
        QaService qa = new QaService(db, client, audit, configs, sandbox);
        for (boolean enabled : List.of(false, true)) {
            ReflectionTestUtils.setField(sandbox, "qaManaged", enabled);
            qa.askStream(Map.of("question", QUESTION, "managed_approved", !enabled, "model", "custom"), out);
            verify(client).streamSse(eq("/api/ai/rag/ask"), argThat(payload ->
                    payload instanceof Map<?, ?> p && Boolean.valueOf(enabled).equals(p.get("managed_approved"))
                            && !p.containsKey("model") && !p.containsKey("model_config")), same(out), any());
        }
        verifyNoInteractions(configs);
    }

    @Test
    void foreignSessionStartsFreshWithoutReadingMessages() {
        service.askStream(Map.of("sessionId", 42, "question", QUESTION), out);
        verify(db).queryForObject(contains("tenant_id = ? AND user_id = ?"), eq(Integer.class), eq(42L), eq("default"), eq("system"));
        verify(db, never()).queryForList(contains("SELECT role, content"), anyLong());
        verify(client).streamSse(eq("/api/ai/rag/ask"), argThat(body ->
                List.of().equals(((Map<?, ?>) body).get("history"))), same(out), any());
    }

    @Test
    void savedAnswerReturnsBothIdsAndRecordsSuccess() {
        askWith(callback -> {
            callback.handle("delta", "{\"content\":\"结果\"}");
            Map<String, Object> end = JsonUtil.parseMap(callback.handle("end", "{}"));
            assertEquals(17, end.get("sessionId"));
            assertEquals(23, end.get("messageId"));
        });
        verify(audit).log("执行智能问答", QUESTION, "成功", "会话 17");
    }

    @Test
    void deleteSessionCascadesOwnedSessionAndRejectsForeignSession() {
        // P2-06/T31：本人会话正常级联删除（反馈 -> 消息 -> 会话）
        when(db.queryForObject(contains("COUNT(*) FROM qa_session"), eq(Integer.class), eq(17L), eq("default"), eq("system")))
                .thenReturn(1);
        service.deleteSession(17);
        verify(db).update("DELETE FROM qa_feedback WHERE session_id = ?", 17L);
        verify(db).update("DELETE FROM qa_message WHERE session_id = ?", 17L);
        verify(db).update("DELETE FROM qa_session WHERE id = ? AND tenant_id = ? AND user_id = ?", 17L, "default", "system");
        verify(audit).log("删除问答会话", "17", "成功", "");
        // 他人的会话或不存在：返回 44103 / 404，不执行任何删除
        when(db.queryForObject(contains("COUNT(*) FROM qa_session"), eq(Integer.class), eq(99L), eq("default"), eq("system")))
                .thenReturn(0);
        BusinessException ex = assertThrows(BusinessException.class, () -> service.deleteSession(99));
        assertEquals(44103, ex.getCode());
        assertEquals(404, ex.getHttpStatus());
        verify(db, never()).update(eq("DELETE FROM qa_message WHERE session_id = ?"), eq(99L));
    }
}
