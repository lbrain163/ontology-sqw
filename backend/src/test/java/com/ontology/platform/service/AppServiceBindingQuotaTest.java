package com.ontology.platform.service;

import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.config.PublicSandbox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 本体应用交付层增强测试：应用绑定业务智能体/工作流发布版本、配额与分钟限流。
 */
class AppServiceBindingQuotaTest {

    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final AgentService agentService = mock(AgentService.class);
    private final AuditService auditService = mock(AuditService.class);
    private final AiServiceClient aiClient = mock(AiServiceClient.class);
    private final PublicSandbox sandbox = mock(PublicSandbox.class);
    private final WorkflowService workflowService = mock(WorkflowService.class);
    private final AppService service = new AppService(db, agentService, auditService, aiClient, sandbox, workflowService);
    private final OutputStream out = new ByteArrayOutputStream();

    @BeforeEach
    void setup() {
        // 默认非托管模式（与生产未开启公开沙箱一致）
        when(sandbox.managedQa()).thenReturn(false);
        when(sandbox.enabled()).thenReturn(false);
    }

    private Map<String, Object> appRow(long id, String configJson, int callCount, int quotaLimit, int rateLimit) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("name", "应用A");
        row.put("category", "运维类");
        row.put("description", "应用描述");
        row.put("status", "已发布");
        row.put("icon", "应");
        row.put("kind", "chat");
        row.put("prompt", "应用提示词");
        row.put("config_json", configJson);
        row.put("call_count", callCount);
        row.put("quota_limit", quotaLimit);
        row.put("rate_limit_per_min", rateLimit);
        return row;
    }

    private Map<String, Object> chatBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", "你好");
        return body;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> capturePayload() {
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(agentService).chatStream(captor.capture(), any(OutputStream.class));
        return captor.getValue();
    }

    // ==================== 绑定配置校验 ====================

    @Test
    void validatesAgentBindingAndClearsWorkflowResidue() {
        when(db.queryForList("SELECT id, name, status FROM biz_agent WHERE id = ?", 9L))
                .thenReturn(List.of(Map.of("id", 9L, "name", "智能体A", "status", "运行中")));
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("agentId", "9");
        raw.put("workflowDefId", 5);
        raw.put("workflowVersionId", 88);
        raw.put("spaceIds", List.of(1L));
        // 同时配置 agentId 与 workflowDefId 应被拒绝
        assertThrows(BusinessException.class, () -> service.validateBindingConfig(raw));

        raw.remove("workflowDefId");
        raw.remove("workflowVersionId");
        Map<String, Object> normalized = service.validateBindingConfig(raw);
        assertEquals(9L, normalized.get("agentId"));
        assertFalse(normalized.containsKey("workflowDefId"));
        assertEquals(List.of(1L), normalized.get("spaceIds"));
    }

    @Test
    void rejectsMissingOrDisabledAgentBinding() {
        when(db.queryForList("SELECT id, name, status FROM biz_agent WHERE id = ?", 404L)).thenReturn(List.of());
        BusinessException missing = assertThrows(BusinessException.class,
                () -> service.validateBindingConfig(Map.of("agentId", 404)));
        assertEquals(48004, missing.getCode());
        assertEquals(404, missing.getHttpStatus());

        when(db.queryForList("SELECT id, name, status FROM biz_agent WHERE id = ?", 405L))
                .thenReturn(List.of(Map.of("id", 405L, "name", "停用智能体", "status", "停用")));
        BusinessException disabled = assertThrows(BusinessException.class,
                () -> service.validateBindingConfig(Map.of("agentId", 405)));
        assertEquals(48004, disabled.getCode());
        assertEquals(409, disabled.getHttpStatus());
    }

    @Test
    void validatesWorkflowBindingAndResolvesPublishedVersion() {
        // 传了工作流定义但未传版本号时，由 WorkflowService.bindingForSave 解析最新已发布版本
        when(workflowService.bindingForSave(5L, null))
                .thenReturn(new WorkflowService.Binding(5L, 88L, "v3"));
        Map<String, Object> normalized = service.validateBindingConfig(Map.of("workflowDefId", 5));
        assertEquals(5L, normalized.get("workflowDefId"));
        assertEquals(88L, normalized.get("workflowVersionId"));
        assertEquals("v3", normalized.get("workflowVersion"));
        assertFalse(normalized.containsKey("agentId"));
        verify(workflowService).bindingForSave(5L, null);

        // 只传版本号没有工作流定义属于非法配置
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.validateBindingConfig(Map.of("workflowVersionId", 88)));
        assertEquals(48005, ex.getCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void rejectsNegativeQuotaAndRateLimit() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "应用A");
        body.put("quotaLimit", -1);
        BusinessException quota = assertThrows(BusinessException.class, () -> service.saveApp(0, body));
        assertEquals(48008, quota.getCode());
        assertEquals(400, quota.getHttpStatus());

        Map<String, Object> body2 = new LinkedHashMap<>();
        body2.put("name", "应用A");
        body2.put("rateLimitPerMin", -2);
        BusinessException rate = assertThrows(BusinessException.class, () -> service.saveApp(0, body2));
        assertEquals(48008, rate.getCode());
        assertEquals(400, rate.getHttpStatus());
    }

    @Test
    void listAppsExposesQuotaAndRemaining() {
        when(db.queryForList("SELECT * FROM app_def ORDER BY id"))
                .thenReturn(List.of(appRow(3L, "{\"agentId\":9}", 3, 5, 10)));
        List<Map<String, Object>> apps = service.listApps();
        assertEquals(5, apps.get(0).get("quotaLimit"));
        assertEquals(10, apps.get(0).get("rateLimitPerMin"));
        assertEquals(2, apps.get(0).get("quotaRemaining"));
        @SuppressWarnings("unchecked")
        Map<String, Object> config = (Map<String, Object>) apps.get(0).get("config");
        assertEquals(9, ((Number) config.get("agentId")).intValue());
    }

    // ==================== 对话委托：绑定业务智能体 / 工作流 ====================

    @Test
    void chatStreamDelegatesToBoundBizAgentKeepingAppSessionIdentity() {
        when(db.queryForList("SELECT * FROM app_def WHERE id = ?", 3L))
                .thenReturn(List.of(appRow(3L, "{\"agentId\":9,\"spaceIds\":[1]}", 0, 0, 0)));
        Map<String, Object> body = chatBody();
        // 客户端伪造的绑定字段必须被服务端覆盖
        body.put("boundAgentId", 77);
        body.put("boundWorkflowDefId", 99);
        service.chatStream(3L, body, out);

        Map<String, Object> payload = capturePayload();
        assertEquals("app", payload.get("agentType"));
        assertEquals(3L, payload.get("agentId"));
        assertEquals("应用A", payload.get("agentName"));
        assertEquals(9L, payload.get("boundAgentId"));
        assertNull(payload.get("boundWorkflowDefId"), "应用绑定业务智能体时不得注入工作流绑定");
        // 绑定业务智能体时不写入应用自己的 prompt，避免覆盖智能体提示词
        assertNull(payload.get("systemPrompt"));
        verify(db).update("UPDATE app_def SET call_count = call_count + 1 WHERE id = ?", 3L);
    }

    @Test
    void chatStreamDelegatesDirectWorkflowVersionBinding() {
        when(db.queryForList("SELECT * FROM app_def WHERE id = ?", 3L))
                .thenReturn(List.of(appRow(3L, "{\"workflowDefId\":5,\"workflowVersionId\":88,\"workflowVersion\":\"v3\"}", 0, 0, 0)));
        service.chatStream(3L, chatBody(), out);

        Map<String, Object> payload = capturePayload();
        assertEquals("app", payload.get("agentType"));
        assertEquals(3L, payload.get("agentId"));
        assertNull(payload.get("boundAgentId"));
        assertEquals(5L, payload.get("boundWorkflowDefId"));
        assertEquals(88L, payload.get("boundWorkflowVersionId"));
        // 直接绑定工作流时保留应用 prompt 作为兜底系统提示词
        assertEquals("应用提示词", payload.get("systemPrompt"));
    }

    @Test
    void chatStreamKeepsLegacyBehaviorForUnboundApp() {
        when(db.queryForList("SELECT * FROM app_def WHERE id = ?", 3L))
                .thenReturn(List.of(appRow(3L, "{\"spaceIds\":[1]}", 0, 0, 0)));
        service.chatStream(3L, chatBody(), out);

        Map<String, Object> payload = capturePayload();
        assertEquals("app", payload.get("agentType"));
        assertNull(payload.get("boundAgentId"));
        assertNull(payload.get("boundWorkflowDefId"));
        assertEquals("应用提示词", payload.get("systemPrompt"));
    }

    // ==================== 配额与分钟限流 ====================

    @Test
    void quotaExhaustedReturns429BeforeCallingAgent() {
        when(db.queryForList("SELECT * FROM app_def WHERE id = ?", 3L))
                .thenReturn(List.of(appRow(3L, "{}", 2, 2, 0)));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.chatStream(3L, chatBody(), out));
        assertEquals(48006, ex.getCode());
        assertEquals(429, ex.getHttpStatus());
        verify(agentService, never()).chatStream(anyMap(), any(OutputStream.class));
        // 前置预检同样返回 429 配额错误
        BusinessException pre = assertThrows(BusinessException.class, () -> service.precheckChat(3L));
        assertEquals(48006, pre.getCode());
        assertEquals(429, pre.getHttpStatus());
    }

    @Test
    void quotaUnderLimitAllowsCallAndPrecheckDoesNotConsume() {
        when(db.queryForList("SELECT * FROM app_def WHERE id = ?", 3L))
                .thenReturn(List.of(appRow(3L, "{}", 1, 2, 0)));
        // 预检不占用配额/不增加调用次数
        service.precheckChat(3L);
        service.precheckChat(3L);
        verify(agentService, never()).chatStream(anyMap(), any(OutputStream.class));
        service.chatStream(3L, chatBody(), out);
        verify(agentService, times(1)).chatStream(anyMap(), any(OutputStream.class));
    }

    @Test
    void rateLimitPerMinuteAllowsUpToLimitThen429() {
        when(db.queryForList("SELECT * FROM app_def WHERE id = ?", 3L))
                .thenReturn(List.of(appRow(3L, "{}", 0, 0, 2)));
        service.chatStream(3L, chatBody(), out);
        service.chatStream(3L, chatBody(), out);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.chatStream(3L, chatBody(), out));
        assertEquals(48007, ex.getCode());
        assertEquals(429, ex.getHttpStatus());
        verify(agentService, times(2)).chatStream(anyMap(), any(OutputStream.class));
        // 限流已触发时前置预检也应返回 429
        BusinessException pre = assertThrows(BusinessException.class, () -> service.precheckChat(3L));
        assertEquals(48007, pre.getCode());
        assertEquals(429, pre.getHttpStatus());
    }

    @Test
    void missingAppReturns48001() {
        when(db.queryForList("SELECT * FROM app_def WHERE id = ?", 404L)).thenReturn(List.of());
        BusinessException ex = assertThrows(BusinessException.class, () -> service.chatStream(404L, chatBody(), out));
        assertEquals(48001, ex.getCode());
    }
}
