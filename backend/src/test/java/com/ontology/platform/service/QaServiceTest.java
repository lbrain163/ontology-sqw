package com.ontology.platform.service;

import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.common.JsonUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.support.KeyHolder;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class QaServiceTest {
    private static final String QUESTION = "山东今年光伏发电量日期排名情况";
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final AuditService audit = mock(AuditService.class);
    private final AiServiceClient client = mock(AiServiceClient.class);
    private final QaService service = new QaService(db, client, audit, mock(ModelConfigService.class));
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
        when(db.queryForObject(contains("COUNT(*) FROM qa_session"), eq(Integer.class), eq(17L))).thenReturn(1);
        when(db.queryForList(contains("SELECT role, content"), eq(17L)))
                .thenReturn(List.of(failed, answer, question, failed));
        service.askStream(Map.of("sessionId", 17, "question", QUESTION), out);
        verify(client).streamSse(eq("/api/ai/rag/ask"), argThat(body ->
                List.of(question, answer).equals(((Map<?, ?>) body).get("history"))), same(out), any());
        verify(db, never()).update(any(PreparedStatementCreator.class), any(KeyHolder.class));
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
}
