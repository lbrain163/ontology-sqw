package com.ontology.platform.controller;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.service.AgentService;
import com.ontology.platform.service.AppService;
import com.ontology.platform.service.OpenAgentService;
import com.ontology.platform.service.OpenApiKeyService;
import com.ontology.platform.service.WorkflowService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 开放网关控制器 MVC 单元测试（P0-02 / T06）。
 *
 * <p>重点回归：对话接口的返回类型必须明确为 {@code ResponseEntity<StreamingResponseBody>}，
 * 否则 Spring 会把 SSE 响应交给消息转换器导致 HTTP 500（HttpMessageNotWritableException）。
 * 同时校验鉴权失败时的 JSON 状态码与错误码。</p>
 */
class OpenApiControllerTest {
    private final OpenApiKeyService keys = mock(OpenApiKeyService.class);
    private final AgentService agentService = mock(AgentService.class);
    private final AppService appService = mock(AppService.class);
    private final WorkflowService workflowService = mock(WorkflowService.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.standaloneSetup(
                new OpenApiController(keys, agentService, appService, workflowService, mock(OpenAgentService.class))).build();
    }

    @Test
    void adminStatusHasOnlyActivationFlag() throws Exception {
        when(keys.energyKeyEnabled()).thenReturn(true);
        MockMvc admin = MockMvcBuilders.standaloneSetup(new OpenKeyController(keys)).build();
        admin.perform(get("/api/open/keys/energy/status"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"code\":0,\"message\":\"success\",\"data\":{\"enabled\":true}}", true));
    }

    @Test
    void malformedChatReturnsJsonEvenWhenSseIsRequested() throws Exception {
        mvc.perform(post("/open/v1/agents/12/chat")
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(40000));
        verifyNoInteractions(agentService);
    }

    @Test
    void authorizedAgentChatStreamsSseEvents() throws Exception {
        Map<String, Object> key = keyRow();
        when(keys.authenticate(any())).thenReturn(key);
        doAnswer(invocation -> {
            java.io.OutputStream out = invocation.getArgument(1);
            out.write("event: delta\ndata: {\"content\":\"你好\"}\n\n".getBytes(StandardCharsets.UTF_8));
            out.write("event: end\ndata: {}\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            return null;
        }).when(agentService).chatStream(anyMap(), any());
        MvcResult result = mvc.perform(post("/open/v1/agents/12/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer sqw_test")
                        .content("{\"question\":\"你好\"}"))
                .andReturn();
        // SSE 响应走异步写出，需要等待异步分发后读取内容
        if (result.getRequest().isAsyncStarted()) {
            result = mvc.perform(asyncDispatch(result)).andReturn();
        }
        assertEquals(200, result.getResponse().getStatus());
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("event: end"), body);
        // 控制器应补齐 agentId 与 agentType=biz 后调用业务对话
        verify(keys).verifyTarget(key, "agent", 12L);
        verify(keys).applyContext(any(), eq(key));
        verify(agentService).chatStream(argThat(p -> Long.valueOf(12L).equals(p.get("agentId"))
                && "biz".equals(p.get("agentType")) && "你好".equals(p.get("question"))), any());
    }

    @Test
    void unauthorizedAgentChatReturnsJson401() throws Exception {
        when(keys.authenticate(any())).thenThrow(new BusinessException(40101, "缺少 API Key", 401));
        MvcResult result = mvc.perform(post("/open/v1/agents/12/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"你好\"}"))
                .andReturn();
        if (result.getRequest().isAsyncStarted()) {
            result = mvc.perform(asyncDispatch(result)).andReturn();
        }
        assertEquals(401, result.getResponse().getStatus());
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("40101") && body.contains("缺少 API Key"), body);
        verifyNoInteractions(agentService);
    }

    @Test
    void unauthorizedAppChatReturnsJson403AndTriggerReturnsCount() throws Exception {
        Map<String, Object> key = keyRow();
        when(keys.authenticate(any())).thenReturn(key);
        // 越权：agent 密钥调用 app 端点 -> 403/40300
        doThrow(new BusinessException(40300, "该 API Key 未授权调用此目标", 403))
                .when(keys).verifyTarget(key, "app", 5L);
        MvcResult result = mvc.perform(post("/open/v1/apps/5/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"hi\"}"))
                .andReturn();
        if (result.getRequest().isAsyncStarted()) {
            result = mvc.perform(asyncDispatch(result)).andReturn();
        }
        assertEquals(403, result.getResponse().getStatus());
        assertTrue(result.getResponse().getContentAsString(StandardCharsets.UTF_8).contains("40300"));
        // 工作流事件触发：正常返回触发数量
        Map<String, Object> wfKey = keyRow();
        when(keys.authenticate(any())).thenReturn(wfKey);
        when(workflowService.triggerEvent("acceptance.test", Map.of("question", "验收")))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> inputs = invocation.getArgument(1);
                    return inputs.containsKey("question") ? 1 : 0;
                });
        MvcResult trig = mvc.perform(post("/open/v1/workflows/acceptance.test/trigger")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-API-Key", "sqw_test")
                        .content("{\"inputs\":{\"question\":\"验收\"}}"))
                .andReturn();
        if (trig.getRequest().isAsyncStarted()) {
            trig = mvc.perform(asyncDispatch(trig)).andReturn();
        }
        assertEquals(200, trig.getResponse().getStatus());
        String body = trig.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("acceptance.test") && body.contains("\"triggered\":1"), body);
        verify(keys).verifyWorkflowKey(wfKey, "acceptance.test");
    }

    private Map<String, Object> keyRow() {
        Map<String, Object> row = new HashMap<>();
        row.put("id", 1L);
        row.put("name", "测试密钥");
        row.put("tenant_id", "default");
        row.put("created_by", "6");
        row.put("target_type", "agent");
        row.put("target_id", 12L);
        row.put("target_key", "");
        return row;
    }
}
