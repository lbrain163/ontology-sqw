package com.ontology.platform.service;

import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.PublicSandbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OpenAgentServiceTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final OpenAgentService portal = new OpenAgentService(db, new PublicSandbox(false));

    @AfterEach
    void reset() {
        RequestContextHolder.resetRequestAttributes();
    }

    private void asClient(String user) {
        var request = new MockHttpServletRequest();
        request.setAttribute("energyClient", true);
        request.setAttribute("tenantId", "default");
        request.setAttribute("userId", user);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @Test
    void chatOnlyAllowsQuestionsBoundToThisClientAndAgent() {
        asClient("client1");
        when(db.queryForList(contains(OpenAgentService.AVAILABLE_AGENT), eq("default"), eq("client1"), eq(7L)))
                .thenReturn(List.of(Map.of("agent_id", 3L)));
        Map<String, Object> input = Map.of("question", " 测试 ", "sessionId", "7", "agentId", 10L,
                "systemPrompt", "override", "config", Map.of("model", "override"), "history", List.of("forged"));
        assertEquals(Map.of("question", "测试", "sessionId", 7L), portal.chatInput(3, input));
        assertEquals(404, assertThrows(BusinessException.class, () -> portal.chatInput(4, input)).getHttpStatus());
        asClient("client2");
        assertEquals(404, assertThrows(BusinessException.class, () -> portal.chatInput(3, input)).getHttpStatus());
        assertEquals(404, assertThrows(BusinessException.class, () -> portal.messages(7)).getHttpStatus());
    }

    @Test
    void rejectsMalformedInputBeforeQuerying() {
        for (Object invalid : List.of(1.2, "1e3", -1, 0, "", "9223372036854775808")) {
            assertThrows(BusinessException.class, () -> portal.chatInput(3, Map.of("question", "测试", "sessionId", invalid)));
        }
        for (Object invalid : List.of("  ", "x".repeat(8001), 42, List.of("bad"))) {
            assertThrows(BusinessException.class, () -> portal.chatInput(3, Map.of("question", invalid)));
        }
        assertThrows(BusinessException.class, () -> portal.agents(null, "x".repeat(257), ""));
        assertThrows(BusinessException.class, () -> portal.agents(null, "", "x".repeat(65)));
        verifyNoInteractions(db);
    }

    @Test
    void streamKeepsOnlyAnswerAndIdsButInternalHandlersStillRun() {
        AiServiceClient.SseEventHandler handler = mock(AiServiceClient.SseEventHandler.class);
        assertSame(handler, OpenAgentService.externalEvents(handler));
        asClient("client");
        var events = OpenAgentService.externalEvents(handler);
        String raw = JsonUtil.toJson(Map.of("sessionId", 7, "agentId", 3, "messageId", 9, "output", "internal",
                "content", " 答案", "toolCalls", List.of("private"), "reasoning", "private"));
        when(handler.handle(anyString(), anyString())).thenReturn(raw);
        assertEquals(Map.of("sessionId", 7, "agentId", 3, "messageId", 9),
                JsonUtil.parseMap(events.handle("start", raw)));
        assertEquals(Map.of("content", " 答案"), JsonUtil.parseMap(events.handle("delta", raw)));
        assertEquals(Map.of("sessionId", 7, "agentId", 3, "messageId", 9, "content", " 答案"),
                JsonUtil.parseMap(events.handle("end", raw)));
        assertFalse(events.handle("error", raw).contains("private"));
        for (String name : List.of("reasoning", "tool", "skill", "unknown")) {
            assertNull(events.handle(name, raw));
            verify(handler).handle(name, raw);
        }
        when(handler.handle("end", raw)).thenThrow(new IllegalStateException("internal"));
        assertNull(events.handle("end", raw));
    }
}
