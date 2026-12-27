package com.ontology.platform.service;

import com.ontology.platform.common.BusinessException;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 对外开放 API Key 服务单元测试（P0-02 / T05）。
 *
 * <p>覆盖点：密钥生成格式与摘要落库（不落明文）、目标绑定校验、鉴权拒绝分支、
 * 越权目标校验与租户上下文切换。</p>
 */
class OpenApiKeyTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final AuditService audit = mock(AuditService.class);
    private final OpenApiKeyService service = new OpenApiKeyService(db, audit, "");
    private MockHttpServletRequest contextRequest;

    @BeforeEach
    void setup() {
        // 模拟登录态：系统管理员、租户 t1、用户 1
        contextRequest = new MockHttpServletRequest();
        contextRequest.setAttribute("tenantId", "t1");
        contextRequest.setAttribute("userId", "1");
        contextRequest.setAttribute("username", "admin");
        contextRequest.setAttribute("roleCode", "system");
        contextRequest.setAttribute("dataScope", "全部数据");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(contextRequest));
    }

    @AfterEach
    void cleanup() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void createStoresHashAndReturnsPlaintextOnce() throws Exception {
        // 绑定存在的业务智能体 9
        when(db.queryForList(startsWith("SELECT id FROM biz_agent"), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", 9L)));
        Connection con = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(con.prepareStatement(anyString(), eq(Statement.RETURN_GENERATED_KEYS))).thenReturn(ps);
        when(db.update(any(PreparedStatementCreator.class), any(KeyHolder.class))).thenAnswer(call -> {
            call.<PreparedStatementCreator>getArgument(0).createPreparedStatement(con);
            call.<KeyHolder>getArgument(1).getKeyList().add(Map.of("id", 7L));
            return 1;
        });
        Map<String, Object> body = new HashMap<>();
        body.put("name", "外部巡检助手");
        body.put("targetType", "agent");
        body.put("targetId", 9);
        body.put("expiresInDays", 30);
        Map<String, Object> created = service.create(body);
        String token = String.valueOf(created.get("key"));
        assertTrue(token.startsWith("sqw_"));
        assertEquals(token.substring(0, 12), created.get("keyPrefix"));
        assertEquals(7L, created.get("id"));
        // 落库的是 64 位 SHA-256 摘要，不是明文
        ArgumentCaptor<String> hashCaptor = ArgumentCaptor.forClass(String.class);
        verify(ps).setString(eq(4), hashCaptor.capture());
        assertEquals(OpenApiKeyService.sha256Hex(token), hashCaptor.getValue());
        assertEquals(64, hashCaptor.getValue().length());
        assertNotEquals(token, hashCaptor.getValue());
        // 审计日志仅出现前缀，不泄露明文
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit).log(eq("创建 API Key"), eq("外部巡检助手"), eq("成功"), detail.capture());
        assertFalse(detail.getValue().contains(token));
    }

    @Test
    void createRejectsInvalidTargetAndReadonlyRole() {
        Map<String, Object> body = new HashMap<>();
        body.put("name", "k");
        body.put("targetType", "agent");
        body.put("targetId", 999);
        when(db.queryForList(startsWith("SELECT id FROM biz_agent"), any(Object[].class))).thenReturn(List.of());
        BusinessException missing = assertThrows(BusinessException.class, () -> service.create(body));
        assertEquals(43221, missing.getCode());
        // 非管理员角色禁止签发密钥
        contextRequest.setAttribute("roleCode", "biz_user");
        BusinessException forbidden = assertThrows(BusinessException.class, () -> service.create(body));
        assertEquals(40300, forbidden.getCode());
        assertEquals(403, forbidden.getHttpStatus());
        // 演示操作员（demo 账号）允许管理密钥，但绑定目标不存在时仍返回 43221
        contextRequest.setAttribute("roleCode", "demo_operator");
        BusinessException demoMissing = assertThrows(BusinessException.class, () -> service.create(body));
        assertEquals(43221, demoMissing.getCode());
    }

    @Test
    void createWorkflowKeyRequiresEnabledEventKey() {
        contextRequest.setAttribute("roleCode", "system");
        Map<String, Object> body = new HashMap<>();
        body.put("name", "事件触发");
        body.put("targetType", "workflow");
        BusinessException noKey = assertThrows(BusinessException.class, () -> service.create(body));
        assertEquals(43220, noKey.getCode());
        body.put("targetKey", "incident.created");
        when(db.queryForList(startsWith("SELECT id FROM wf_def"), any(Object[].class))).thenReturn(List.of());
        BusinessException notFound = assertThrows(BusinessException.class, () -> service.create(body));
        assertEquals(43222, notFound.getCode());
    }

    @Test
    void authenticateRejectsMissingInvalidDisabledAndExpiredKey() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        assertEquals(401, assertThrows(BusinessException.class, () -> service.authenticate(req)).getHttpStatus());
        // 无效密钥
        req.addHeader("Authorization", "Bearer sqw_invalid");
        when(db.queryForList(startsWith("SELECT * FROM app_api_key"), any(Object[].class))).thenReturn(List.of());
        assertEquals(40101, assertThrows(BusinessException.class, () -> service.authenticate(req)).getCode());
        // 停用
        Map<String, Object> disabled = keyRow();
        disabled.put("enabled", 0);
        when(db.queryForList(startsWith("SELECT * FROM app_api_key"), any(Object[].class))).thenReturn(List.of(disabled));
        assertEquals(40301, assertThrows(BusinessException.class, () -> service.authenticate(req)).getCode());
        // 过期
        Map<String, Object> expired = keyRow();
        expired.put("expires_at", Timestamp.valueOf(LocalDateTime.now().minusDays(1)));
        when(db.queryForList(startsWith("SELECT * FROM app_api_key"), any(Object[].class))).thenReturn(List.of(expired));
        assertEquals(40301, assertThrows(BusinessException.class, () -> service.authenticate(req)).getCode());
        // 正常密钥：支持 X-API-Key，累计调用次数并更新时间
        MockHttpServletRequest okReq = new MockHttpServletRequest();
        okReq.addHeader("X-API-Key", "sqw_valid");
        when(db.queryForList(startsWith("SELECT * FROM app_api_key"), any(Object[].class))).thenReturn(List.of(keyRow()));
        Map<String, Object> key = service.authenticate(okReq);
        assertEquals("t1", key.get("tenant_id"));
        verify(db).update(startsWith("UPDATE app_api_key SET last_used_at"), eq(7L));
    }

    @Test
    void energyKeyIsOptInScopedAndNeverStored() {
        String secret = UUID.randomUUID().toString();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + secret);
        assertFalse(service.energyKeyEnabled());
        assertEquals(401, assertThrows(BusinessException.class, () -> service.authenticate(request)).getHttpStatus());
        assertFalse(new OpenApiKeyService(db, audit, secret.substring(0, 31)).energyKeyEnabled());
        OpenApiKeyService keys = new OpenApiKeyService(db, audit, secret);
        assertTrue(keys.energyKeyEnabled());
        contextRequest.setAttribute("roleCode", "biz_user");
        assertEquals(403, assertThrows(BusinessException.class, keys::energyKeyEnabled).getHttpStatus());
        Map<String, Object> key = keys.authenticate(request);
        assertTrue(OpenApiKeyService.isEnergyKey(key));
        assertFalse(key.toString().contains(secret));
        assertNull(keys.agentCatalogScope(request));
        assertEquals(403, assertThrows(BusinessException.class, () -> keys.verifyTarget(key, "app", 12)).getHttpStatus());
        assertEquals(403, assertThrows(BusinessException.class, () -> keys.verifyWorkflowKey(key, "event")).getHttpStatus());
        assertEquals(404, assertThrows(BusinessException.class, () -> keys.verifyTarget(key, "agent", 12)).getHttpStatus());
        when(db.queryForList(contains(OpenAgentService.AVAILABLE_AGENT), eq(12L))).thenReturn(List.of(Map.of("id", 12L)));
        assertDoesNotThrow(() -> keys.verifyTarget(key, "agent", 12));
        verify(db, never()).update(anyString(), any(Object[].class));
        verify(audit).log(any(), eq("/open/v1/agents"), any(), argThat(value -> !value.contains(secret)));
    }

    @Test
    void energyClientIsMandatoryAndMapsToAnIsolatedStableNumericOwner() {
        String secret = UUID.randomUUID().toString();
        OpenApiKeyService keys = new OpenApiKeyService(db, audit, secret);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-API-Key", secret);
        request.addHeader("X-Tenant-Id", "forged");
        assertEquals(400, assertThrows(BusinessException.class, () -> keys.requireEnergyClient(request)).getHttpStatus());
        request.addHeader("X-Energy-Client", "A".repeat(64));
        assertEquals(400, assertThrows(BusinessException.class, () -> keys.requireEnergyClient(request)).getHttpStatus());
        request.removeHeader("X-Energy-Client");
        request.addHeader("X-Energy-Client", "a".repeat(64));
        assertEquals("a".repeat(64), keys.requireEnergyClient(request));
        assertEquals("default", request.getAttribute("tenantId"));
        String owner = (String) request.getAttribute("userId");
        assertTrue(owner.matches("[0-9]{20,64}"));
        keys.requireEnergyClient(request);
        assertEquals(owner, request.getAttribute("userId"));
        request.removeHeader("X-Energy-Client");
        request.addHeader("X-Energy-Client", "b".repeat(64));
        keys.requireEnergyClient(request);
        assertNotEquals(owner, request.getAttribute("userId"));
    }

    @Test
    void existingBoundCredentialsCannotUsePortalSessionsOrOtherCards() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-API-Key", "sqw_bound");
        request.addHeader("X-Energy-Client", "a".repeat(64));
        when(db.queryForList(startsWith("SELECT * FROM app_api_key"), any(Object[].class))).thenReturn(List.of(keyRow()));
        assertEquals(9L, service.agentCatalogScope(request));
        assertEquals(403, assertThrows(BusinessException.class, () -> service.requireEnergyClient(request)).getHttpStatus());
        Map<String, Object> appKey = keyRow();
        appKey.put("target_type", "app");
        when(db.queryForList(startsWith("SELECT * FROM app_api_key"), any(Object[].class))).thenReturn(List.of(appKey));
        assertEquals(403, assertThrows(BusinessException.class, () -> service.agentCatalogScope(request)).getHttpStatus());
    }

    @Test
    void verifyTargetAndWorkflowKeyEnforceBindingScope() {
        Map<String, Object> agentKey = keyRow();
        assertDoesNotThrow(() -> service.verifyTarget(agentKey, "agent", 9L));
        BusinessException wrongId = assertThrows(BusinessException.class, () -> service.verifyTarget(agentKey, "agent", 10L));
        assertEquals(403, wrongId.getHttpStatus());
        BusinessException wrongType = assertThrows(BusinessException.class, () -> service.verifyTarget(agentKey, "app", 9L));
        assertEquals(40300, wrongType.getCode());
        // 工作流事件密钥只能触发绑定的事件
        Map<String, Object> wfKey = keyRow();
        wfKey.put("target_type", "workflow");
        wfKey.put("target_key", "incident.created");
        assertDoesNotThrow(() -> service.verifyWorkflowKey(wfKey, "incident.created"));
        BusinessException otherEvent = assertThrows(BusinessException.class,
                () -> service.verifyWorkflowKey(wfKey, "incident.closed"));
        assertEquals(40300, otherEvent.getCode());
        // 智能体密钥不能触发工作流事件
        BusinessException crossType = assertThrows(BusinessException.class,
                () -> service.verifyWorkflowKey(agentKey, "incident.created"));
        assertEquals(40300, crossType.getCode());
    }

    @Test
    void applyContextSwitchesTenantUserAndScope() {
        HttpServletRequest req = new MockHttpServletRequest();
        Map<String, Object> key = keyRow();
        service.applyContext(req, key);
        assertEquals("t1", req.getAttribute("tenantId"));
        assertEquals("3", req.getAttribute("userId"));
        assertEquals("API Key:外部助手", req.getAttribute("username"));
        assertEquals("open_api", req.getAttribute("roleCode"));
        assertEquals("全部数据", req.getAttribute("dataScope"));
        // 创建人非数字（历史脏数据）时回退为 0，避免 ai-service isdigit 校验失败
        key.put("created_by", "admin");
        HttpServletRequest req2 = new MockHttpServletRequest();
        service.applyContext(req2, key);
        assertEquals("0", req2.getAttribute("userId"));
    }

    private Map<String, Object> keyRow() {
        Map<String, Object> row = new HashMap<>();
        row.put("id", 7L);
        row.put("tenant_id", "t1");
        row.put("name", "外部助手");
        row.put("enabled", 1);
        row.put("expires_at", null);
        row.put("target_type", "agent");
        row.put("target_id", 9L);
        row.put("target_key", "");
        row.put("created_by", "3");
        return row;
    }
}
