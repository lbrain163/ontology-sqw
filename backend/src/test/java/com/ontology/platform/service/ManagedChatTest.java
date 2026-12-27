package com.ontology.platform.service;

import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.PublicSandbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagedChatTest {
    private final PublicSandbox sandbox = new PublicSandbox(true);
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final AiServiceClient ai = mock(AiServiceClient.class);
    private final AuditService audit = mock(AuditService.class);
    private final ModelConfigService models = mock(ModelConfigService.class);
    private final WorkflowService workflows = new WorkflowService(db, ai, audit, models, sandbox);
    private final AgentService agents = new AgentService(db, ai, audit, workflows, models, sandbox);
    private final AppService apps = new AppService(db, agents, audit, ai, sandbox, workflows);
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final Map<String, Object> graph = Map.of(
            "nodes", List.of(Map.of("id", "a", "type", "start"),
                    Map.of("id", "b", "type", "llm", "config", Map.of("model", "blocked", "model_config", Map.of("apiKey", "blocked"))),
                    Map.of("id", "c", "type", "end")),
            "edges", List.of(Map.of("source", "a", "target", "b"), Map.of("source", "b", "target", "c")));

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(sandbox, "qaManaged", true);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("userId", "user");
        request.setAttribute("tenantId", "tenant");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        when(db.update(any(PreparedStatementCreator.class), any(KeyHolder.class))).thenAnswer(call -> {
            call.<KeyHolder>getArgument(1).getKeyList().add(Map.of("id", 1L));
            return 1;
        });
        when(db.queryForList(contains("FROM biz_agent WHERE id"), eq(7L)))
                .thenReturn(List.of(Map.of("name", "光伏发电预测", "model", "blocked", "system_prompt", "光伏助手")));
        when(ai.postJsonRaw(anyString(), any())).thenReturn(JsonUtil.mapper().createObjectNode().put("code", 0));
    }

    @AfterEach
    void cleanUp() {
        RequestContextHolder.resetRequestAttributes();
    }

    private Map<String, Object> approved(Object body) {
        Map<String, Object> payload = JsonUtil.asMap(body);
        assertEquals("tenant", payload.get("tenant_id"));
        assertEquals(true, payload.get("managed_approved"));
        assertFalse(payload.toString().contains("blocked"));
        verifyNoInteractions(models);
        return payload;
    }

    private Map<String, Object> stream(String path) {
        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        verify(ai).streamSse(eq("/api/ai/" + path), body.capture(), same(out), any());
        return approved(body.getValue());
    }

    @Test
    void businessChatKeepsOnlySuccessfulTurnsForThisActorAndAgent() {
        when(db.queryForList(contains("FROM agent_session WHERE id"), eq(3L), eq("tenant"), eq("user"), eq("biz"), eq(7L)))
                .thenReturn(List.of(Map.of("id", 3L)));
        when(db.queryForList(contains("FROM agent_message WHERE session_id"), eq(3L))).thenReturn(List.of(
                Map.of("role", "assistant", "content", "blocked", "error_msg", "中断"),
                Map.of("role", "user", "content", "blocked"),
                Map.of("role", "assistant", "content", "上一答"), Map.of("role", "user", "content", "上一问")));
        agents.chatStream(Map.of("agentId", 7, "sessionId", 3, "question", "发电收益", "systemPrompt", "blocked",
                "model", "blocked", "history", List.of(Map.of("role","user","content","blocked"))), out);
        Map<String, Object> payload = stream("agent/chat");
        assertEquals("DeepSeek-Flash", payload.get("model"));
        assertEquals("光伏助手", payload.get("system_prompt"));
        assertEquals(List.of(Map.of("role", "user", "content", "上一问"), Map.of("role", "assistant", "content", "上一答")), payload.get("history"));
        verify(audit).log("智能体对话", "光伏发电预测", "失败", "发电收益");
    }

    @Test
    void appUsesItsOwnPromptAndTheSameModel() {
        when(db.queryForList(contains("FROM app_def WHERE id"), eq(8L)))
                .thenReturn(List.of(Map.of("name", "示例应用", "prompt", "应用助手", "config_json", "{\"model\":\"blocked\"}")));
        doAnswer(call -> {
            AiServiceClient.SseEventHandler callback = call.getArgument(3);
            callback.handle("end", "{\"content\":\"示例答案\"}");
            return null;
        }).when(ai).streamSse(anyString(), any(), same(out), any());
        apps.chatStream(8L, Map.of("question", "示例问题", "systemPrompt", "blocked"), out);
        Map<String, Object> payload = stream("agent/chat");
        assertEquals("DeepSeek-Flash", payload.get("model"));
        assertEquals("应用助手", payload.get("system_prompt"));
        verify(audit).log("智能体对话", "示例应用", "成功", "示例问题");
    }

    @Test
    void cannotReadHistoryFromAnotherSession() {
        assertThrows(BusinessException.class, () ->
                agents.chatStream(Map.of("question", "提问", "sessionId", 99L, "agentId", 7L), out));
        verify(db).queryForList(contains("AND agent_type = ? AND agent_id = ?"), eq(99L), eq("tenant"), eq("user"), eq("biz"), eq(7L));
        verifyNoInteractions(ai);
    }

    @Test
    void workflowUsesServerTenantAndStripsNestedConnectionSettingsForBothPreviewAndRun() {
        Map<String, Object> body = Map.of("definition", graph, "nodeId", "b",
                "inputs", Map.of("question", "示例", "tenantId", "blocked", "managed_approved", false,
                        "mcp_servers", List.of("blocked"), "extra", Map.of("api_key", "blocked")));
        workflows.previewPrompt(body);
        ArgumentCaptor<Object> preview = ArgumentCaptor.forClass(Object.class);
        verify(ai).postJsonRaw(eq("/api/ai/workflow/preview"), preview.capture());
        Map<String, Object> expected = approved(preview.getValue());
        workflows.runStream(body, out);
        Map<String, Object> run = stream("workflow/run");
        assertEquals(expected.get("inputs"), run.get("inputs"));
        assertEquals(expected.get("definition"), run.get("definition"));
        assertFalse(JsonUtil.asMap(run.get("inputs")).containsKey("managed_approved"));
        assertTrue(graph.toString().contains("blocked"));
    }

    @Test
    void resumeUsesTheSameManagedPermission() {
        when(db.queryForList(contains("FROM wf_approval WHERE id"), eq(1L))).thenReturn(List.of(
                Map.of("status", "待审核", "run_id", 5L, "node_id", "a", "payload_json", JsonUtil.toJson(Map.of("definition", graph)))));
        when(db.queryForList(contains("FROM wf_run WHERE id"), eq(5L))).thenReturn(List.of(Map.of("thread_id", "t", "run_code", "r")));
        workflows.resumeApproval(1L, Map.of("approved", true), out);
        assertEquals("t", stream("workflow/resume").get("thread_id"));
    }

    @Test
    void alarmRecallUsesSnakeCaseAndDoesNotSendGraphProperties() {
        when(db.queryForList(contains("FROM graph_node_meta WHERE tenant_id = ?"), eq("tenant"), anyString(), anyString()))
                .thenReturn(List.of(Map.of("node_type", "设备", "label", "ESS", "props_json", "{\"name\":\"blocked\"}")));
        when(db.queryForList(contains("FROM kb_space"), eq(Long.class), eq("tenant"))).thenReturn(List.of(2L));
        apps.alarmJudge("ESS");
        ArgumentCaptor<Object> recall = ArgumentCaptor.forClass(Object.class);
        verify(ai).postJsonRaw(eq("/api/ai/recall"), recall.capture());
        Map<String, Object> search = approved(recall.getValue());
        assertEquals(List.of(2L), search.get("space_ids"));
        assertEquals(3, search.get("top_k"));
        ArgumentCaptor<Object> judge = ArgumentCaptor.forClass(Object.class);
        verify(ai).postJsonRaw(eq("/api/ai/alarm/judge"), judge.capture());
        assertTrue(approved(judge.getValue()).containsKey("evidence"));
    }

    @Test
    void publishedWorkflowChatUsesTheSharedAuthorizationAndServerInputs() {
        when(db.queryForList(contains("FROM biz_agent WHERE id"), eq(9L)))
                .thenReturn(List.of(Map.of("name", "发布智能体", "workflow_def_id", 4L, "workflow_version_id", 1L)));
        when(db.queryForList(contains("FROM wf_version WHERE id"), eq(String.class), eq(1L), eq(4L)))
                .thenReturn(List.of(JsonUtil.toJson(graph)));
        agents.chatStream(Map.of("question", "示例", "agentId", 9, "model", "blocked"), out);
        Map<String, Object> inputs = JsonUtil.asMap(stream("workflow/run").get("inputs"));
        assertEquals("DeepSeek-Flash", inputs.get("model"));
        assertEquals("tenant", inputs.get("tenant_id"));
        assertFalse(inputs.containsKey("mcp_servers"));
    }

    @Test
    void selfHostedModelConfigurationRemainsAvailable() {
        PublicSandbox privateInstance = new PublicSandbox(false);
        AgentService local = new AgentService(db, ai, audit, workflows, models, privateInstance);
        when(models.resolveForAgent("local")).thenReturn(Map.of("model", "local"));
        local.chatStream(Map.of("question", "示例", "model", "local"), out);
        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        verify(ai).streamSse(eq("/api/ai/agent/chat"), body.capture(), same(out), any());
        Map<String, Object> payload = JsonUtil.asMap(body.getValue());
        assertFalse(payload.containsKey("managed_approved"));
        assertEquals(Map.of("model", "local"), payload.get("model_config"));
    }

    @Test
    void healthRequiresBothManagedSwitches() {
        HealthService health = new HealthService(db, null, null, null, null, null, ai, sandbox);
        var node = JsonUtil.mapper().createObjectNode().put("llm_model", "DeepSeek-Flash").put("embedding_model", "BAAI/bge-m3");
        assertTrue(health.modelDetail(node).contains("未就绪"));
        node.put("managed_qa_configured", true);
        assertEquals("受控对话 DeepSeek-Flash 已配置 · 向量 BAAI/bge-m3 已配置", health.modelDetail(node));
        ReflectionTestUtils.setField(sandbox, "qaManaged", false);
        assertTrue(health.modelDetail(node).contains("未就绪"));
    }

    @Test
    void managedSearchResolvesDocumentNamesInBothToolAndEnd() {
        when(db.queryForList(contains("WHERE s.tenant_id = ? AND d.id IN"), eq("tenant"), eq(17L)))
                .thenReturn(List.of(Map.of("id", 17L, "name", "工单资料.txt")));
        doAnswer(call -> {
            AiServiceClient.SseEventHandler callback = call.getArgument(3);
            String tool = callback.handle("tool", JsonUtil.toJson(Map.of("name", "kb_search", "status", "completed",
                    "result", Map.of("hits", List.of(Map.of("docId", 17L))))));
            assertTrue(tool.contains("工单资料.txt"));
            assertTrue(callback.handle("end", "{\"content\":\"结果\"}").contains("工单资料.txt"));
            return null;
        }).when(ai).streamSse(anyString(), any(), same(out), any());
        agents.chatStream(Map.of("question", "工单"), out);
        verify(ai).streamSse(eq("/api/ai/agent/chat"), any(), same(out), any());
    }

    @Test
    void clientCannotSwitchOnManagedAccess() {
        ReflectionTestUtils.setField(sandbox, "qaManaged", false);
        agents.chatStream(Map.of("question", "测试", "managed_approved", true), out);
        verify(ai).streamSse(eq("/api/ai/agent/chat"), argThat(body ->
                !JsonUtil.asMap(body).containsKey("managed_approved")), same(out), any());
    }
}
