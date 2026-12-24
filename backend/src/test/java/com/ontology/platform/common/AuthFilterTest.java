package com.ontology.platform.common;

import com.ontology.platform.config.AppProperties;
import com.ontology.platform.service.AuditService;
import com.ontology.platform.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AuthFilterTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JwtUtil jwt;
    private final AuthFilter filter;

    AuthFilterTest() {
        AppProperties properties = new AppProperties();
        properties.setJwtSecret(UUID.randomUUID().toString());
        jwt = new JwtUtil(properties);
        filter = new AuthFilter(jwt);
    }

    @Test void scopedModeRejectsTheUnscopedLegacyStart() throws Exception {
        var token = login("admin", "admin", "system");
        org.springframework.test.util.ReflectionTestUtils.setField(filter,"autoModelEnabled",true);
        assertEquals(403,request(token,"POST","/api/pv/m1/jobs"));
        assertEquals(200,request(token,"POST","/api/ontology/auto/jobs"));
    }

    @Test void managedRoutesRequireTheSignedAdministratorEvenAfterSharedRoleChange() throws Exception {
        org.springframework.test.util.ReflectionTestUtils.setField(filter,"managedModel",true);
        var admin = login("admin","admin","system");
        var operator = login("demo","demo","demo_operator");
        var promoted = login("demo","demo","system");
        for (String path : List.of("/api/ontology/auto/jobs","/api/ontology/auto/sources",
                "/api/system/users/1/reset-password")) {
            assertEquals(403,request(operator,"POST",path));
            assertEquals(403,request(promoted,"POST",path));
            assertEquals(200,request(admin,"POST",path));
        }
        assertEquals(200,request(operator,"GET","/api/ontology/overview"));
    }

    private String login(String allowed, String username, String role) {
        String password = UUID.randomUUID().toString();
        Map<String, Object> row = Map.of("id", 1L, "username", username, "role_code", role,
                "password_hash", JwtUtil.sha256(password), "data_scope", "项目", "status", "正常");
        when(jdbc.queryForList(contains("FROM sys_user"), eq(username))).thenReturn(List.of(row));
        AuthService service = new AuthService(jdbc, jwt, mock(AuditService.class), allowed);
        return (String) service.login(Map.of("username", username, "password", password)).get("token");
    }

    private int request(String token, String method, String path) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        req.addHeader("X-Public-Request", "1");
        req.addHeader("X-Data-Scope", "全部");
        req.addHeader("X-Tenant-Id", "other");
        if (token != null) {
            req.addHeader("Authorization", "Bearer " + token);
        }
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        if (res.getStatus() == 200) {
            assertSame(req, chain.getRequest());
            if (token != null) {
                assertEquals("default", req.getAttribute("tenantId"));
                assertEquals("项目", req.getAttribute("dataScope"));
            }
        } else {
            assertNull(chain.getRequest());
        }
        return res.getStatus();
    }

    @Test
    void bothUsersCanOperateAndOnlySystemCanManage() throws Exception {
        String demo = login("demo, admin", "demo", "demo_operator");
        String admin = login("demo, admin", "admin", "system");
        for (String token : List.of(demo, admin)) {
            assertEquals(200, request(token, "POST", "/api/workflow/run"));
            assertEquals(200, request(token, "PUT", "/api/datasource/mappings/1"));
            assertEquals(200, request(token, "DELETE", "/api/agent/skills/1"));
            assertEquals(200, request(token, "GET", "/api/audit/logs"));
            assertEquals(200, request(token, "GET", "/api/health"));
            assertEquals(403, request(token, "POST", "/api/internal/agent/sql"));
            assertEquals(403, request(token, "POST", "/api/workflow/tools/workorder"));
        }
        for (String path : List.of("/api/system/users", "/api/system/params", "/api/system/roles",
                "/api/system/users/1/reset-password", "/api/system;v=1/users", "/api/%73ystem/users")) {
            for (String method : List.of("GET", "POST", "PUT", "DELETE")) {
                assertEquals(403, request(demo, method, path));
                assertEquals(200, request(admin, method, path));
            }
        }
    }

    @Test
    void sharedLoginListIsOptionalAndUsesExactNames() throws Exception {
        BusinessException blocked = assertThrows(BusinessException.class, () -> login("demo,admin", "dem", "system"));
        assertEquals(401, blocked.getHttpStatus());
        assertEquals(40102, blocked.getCode());
        String regular = login("", "operator", "biz_user");
        assertEquals(200, request(regular, "GET", "/api/overview"));
        assertEquals(403, request(regular, "GET", "/api/system/users"));
    }

    @Test
    void anonymousAndReadonlyRequestsRemainRestricted() throws Exception {
        assertEquals(200, request(null, "POST", "/api/auth/login"));
        assertEquals(401, request(null, "GET", "/api/overview"));
        assertEquals(401, request(null, "GET", "/api/health"));
        assertEquals(401, request(null, "POST", "/api/graph/sparql"));
        assertEquals(401, request("invalid", "GET", "/api/system/users"));
        String old = login("", "demo", "readonly");
        assertEquals(200, request(old, "POST", "/api/graph/expand"));
        assertEquals(403, request(old, "POST", "/api/workflow/run"));
        assertEquals(403, request(old, "GET", "/api/audit/logs"));
        assertEquals(403, request(old, "GET", "/api/system/params"));
    }
}
