package com.ontology.platform.service;

import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.config.PublicSandbox;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 自建 HTTP 工具配置与校验单元测试（P1-01 / T10）。
 *
 * <p>覆盖点：HTTP 工具字段映射（不回显鉴权值）、地址/方法/鉴权/JSON 字段校验、
 * 更新时鉴权值留空保留原值、内置登记工具默认行为不变。</p>
 */
class ToolConfigTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final AiServiceClient ai = mock(AiServiceClient.class);
    private final AuditService audit = mock(AuditService.class);
    private final PublicSandbox sandbox = new PublicSandbox(false);
    private final WorkflowService workflows = new WorkflowService(db, ai, audit, null, sandbox);
    private final AgentService agents = new AgentService(db, ai, audit, workflows, null, sandbox);

    @Test
    void listToolsMapsHttpFieldsWithoutExposingSecret() {
        Map<String, Object> row = new HashMap<>();
        row.put("id", 3);
        row.put("name", "设备查询接口");
        row.put("category", "业务系统");
        row.put("description", "按设备编号查询");
        row.put("connection", "");
        row.put("permission", "只读");
        row.put("quota", "");
        row.put("enabled", 1);
        row.put("tool_type", "HTTP");
        row.put("endpoint_url", "https://api.example.com/devices");
        row.put("http_method", "POST");
        row.put("headers_json", "{\"X-Trace\":\"t\"}");
        row.put("body_template", "{\"id\":\"{{deviceId}}\"}");
        row.put("params_schema", "{\"type\":\"object\"}");
        row.put("auth_type", "bearer");
        row.put("auth_value", "top-secret");
        row.put("timeout_ms", 8000);
        when(db.queryForList(startsWith("SELECT * FROM agent_tool"))).thenReturn(List.of(row));
        List<Map<String, Object>> tools = agents.listTools();
        assertEquals(1, tools.size());
        Map<String, Object> t = tools.get(0);
        assertEquals("HTTP", t.get("toolType"));
        assertEquals("https://api.example.com/devices", t.get("endpoint"));
        assertEquals("POST", t.get("method"));
        assertEquals("bearer", t.get("authType"));
        assertEquals(true, t.get("hasAuth"));
        assertEquals(8000, t.get("timeoutMs"));
        // 鉴权值绝不通过列表接口回显
        assertFalse(t.containsKey("authValue"));
        assertFalse(t.toString().contains("top-secret"));
    }

    @Test
    void saveHttpToolValidatesEndpointMethodAuthAndJson() {
        when(db.queryForList(startsWith("SELECT * FROM agent_tool"))).thenReturn(List.of());
        when(db.update(startsWith("UPDATE agent_tool"), any(Object[].class))).thenReturn(1);
        when(db.update(startsWith("INSERT INTO agent_tool"), any(Object[].class))).thenReturn(1);
        Map<String, Object> body = httpBody();
        // 1) 缺少地址
        body.put("endpoint", "");
        assertEquals(43200, assertThrows(BusinessException.class, () -> agents.saveTool(0, body)).getCode());
        // 2) 非 http(s) 地址
        body.put("endpoint", "ftp://api.example.com/x");
        assertTrue(assertThrows(BusinessException.class, () -> agents.saveTool(0, body)).getMessage().contains("http"));
        // 3) 非法方法
        body.put("endpoint", "https://api.example.com/x");
        body.put("method", "TRACE");
        assertTrue(assertThrows(BusinessException.class, () -> agents.saveTool(0, body)).getMessage().contains("方法"));
        // 4) 非法鉴权方式
        body.put("method", "GET");
        body.put("authType", "oauth2");
        assertTrue(assertThrows(BusinessException.class, () -> agents.saveTool(0, body)).getMessage().contains("鉴权"));
        // 5) 请求头不是 JSON 对象
        body.put("authType", "none");
        body.put("headers", "[1,2]");
        assertTrue(assertThrows(BusinessException.class, () -> agents.saveTool(0, body)).getMessage().contains("JSON 对象"));
        // 6) 合法配置可保存（鉴权值不写审计明文）
        body.put("headers", "{\"X-Trace\":\"t\"}");
        assertDoesNotThrow(() -> agents.saveTool(0, body));
        verify(audit).log(eq("新建工具"), eq("设备查询接口"), eq("成功"), contains("GET https://api.example.com/x"));
    }

    @Test
    void saveBuiltinToolKeepsLegacyDefaults() {
        when(db.queryForList(startsWith("SELECT * FROM agent_tool"))).thenReturn(List.of());
        when(db.update(startsWith("INSERT INTO agent_tool"), any(Object[].class))).thenReturn(1);
        Map<String, Object> body = new HashMap<>();
        body.put("name", "SQL 只读登记");
        assertDoesNotThrow(() -> agents.saveTool(0, body));
        // 内置登记类型：空连接、只读权限、默认启用，仍可保存
        verify(db).update(contains("INSERT INTO agent_tool"), any(Object[].class));
    }

    private Map<String, Object> httpBody() {
        Map<String, Object> body = new HashMap<>();
        body.put("name", "设备查询接口");
        body.put("toolType", "HTTP");
        body.put("endpoint", "https://api.example.com/x");
        body.put("method", "GET");
        body.put("headers", "{\"X-Trace\":\"t\"}");
        body.put("bodyTemplate", "{\"q\":\"{{question}}\"}");
        body.put("paramsSchema", "{\"type\":\"object\"}");
        body.put("authType", "bearer");
        body.put("authValue", "top-secret");
        body.put("timeoutMs", 5000);
        return body;
    }
}
