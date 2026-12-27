package com.ontology.platform.controller;

import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.PublicSandbox;
import com.ontology.platform.service.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** 在独立的空 MySQL 中验证真实会话持久化和异步访问隔离，AI 服务以本地事件模拟。 */
@EnabledIfEnvironmentVariable(named = "OPEN_AGENT_MYSQL", matches = "jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/open_agent_it([?].*)?")
class OpenAgentIT {
    private final String key = UUID.randomUUID().toString();
    private final String client = "a".repeat(64);
    private final String other = "b".repeat(64);
    private MockMvc mvc;

    private String call(MockHttpServletRequestBuilder req, String identity, int status) throws Exception {
        req.header("X-API-Key", key);
        if (identity != null) req.header("X-Energy-Client", identity);
        var result = mvc.perform(req).andReturn();
        if (result.getRequest().isAsyncStarted()) result = mvc.perform(asyncDispatch(result)).andReturn();
        String text = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(status, result.getResponse().getStatus(), text);
        assertFalse(text.contains(key));
        return text;
    }

    private List<Map<String, Object>> read(String path, String identity) throws Exception {
        String json = call(get("/open/v1/" + path), identity, 200);
        return JsonUtil.listOfMaps(JsonUtil.parseMap(json).get("data"));
    }

    private String chat(long id, String identity, Long session, int status) throws Exception {
        String json = "{\"question\":\"测试\",\"systemPrompt\":\"forged\",\"sessionId\":" + session + "}";
        return call(post("/open/v1/agents/" + id + "/chat").contentType("application/json").content(json),
                identity, status);
    }

    @Test
    void cardsStreamingAndHistoryAreScoped() throws Exception {
        var source = new DriverManagerDataSource(System.getenv("OPEN_AGENT_MYSQL"), "root", System.getenv("MYSQL_ROOT_PASSWORD"));
        var db = new JdbcTemplate(source);
        assertTrue(db.queryForList("SHOW TABLES").isEmpty(), "请使用空的一次性测试库");
        Flyway.configure().dataSource(source).load().migrate();
        var sandbox = new PublicSandbox(true);
        var audit = new AuditService(db);
        var keys = new OpenApiKeyService(db, audit, key);
        var ai = mock(AiServiceClient.class);
        var agents = new AgentService(db, ai, audit, null, null, sandbox);
        mvc = MockMvcBuilders.standaloneSetup(new OpenApiController(keys, agents, null, null,
                new OpenAgentService(db, sandbox))).build();

        db.update("INSERT INTO biz_agent (name, category, description, system_prompt) VALUES ('门户测试','测试分类','卡片描述','private')");
        long id = db.queryForObject("SELECT id FROM biz_agent WHERE name='门户测试'", Long.class);
        db.update("INSERT INTO biz_agent (name, category, workflow_def_id) VALUES ('未发布','测试分类',-1)");
        var cards = read("agents?category=测试分类", null);
        assertEquals(1, cards.size());
        assertEquals("卡片描述", cards.get(0).get("description"));
        assertFalse(cards.toString().contains("private"));
        assertEquals(1, read("agents?q=卡片描述", client).size());
        assertTrue(read("agents?q=没这个名字", client).isEmpty());

        doAnswer(call -> {
            var payload = JsonUtil.asMap(call.getArgument(1));
            assertEquals("private", payload.get("system_prompt"));
            OutputStream out = call.getArgument(2);
            AiServiceClient.SseEventHandler events = call.getArgument(3);
            for (String name : List.of("start", "delta", "reasoning", "end")) {
                String body = events.handle(name, name.equals("delta") ? "{\"content\":\"测试答复\"}" : "{\"reasoning\":\"private\"}");
                if (body != null) out.write(("event: " + name + "\ndata: " + body + "\n\n").getBytes(StandardCharsets.UTF_8));
            }
            return null;
        }).when(ai).streamSse(eq("/api/ai/agent/chat"), any(), any(), any());
        chat(id, null, null, 400);
        String sse = chat(id, client, null, 200);
        assertTrue(sse.contains("event: start") && sse.contains("测试答复") && sse.contains("event: end"), sse);
        assertFalse(sse.contains("private"), sse);
        var sessions = read("sessions", client);
        assertEquals(1, sessions.size());
        long sid = JsonUtil.lng(sessions.get(0), "id", 0);
        assertEquals(id, JsonUtil.lng(sessions.get(0), "agentId", 0));
        String path = "sessions/" + sid + "/messages";
        assertEquals("测试答复", read(path, client).get(0).get("answer"));
        assertTrue(read("sessions", other).isEmpty());
        call(get("/open/v1/" + path), other, 404);
        chat(id, other, sid, 404);
        chat(1, client, sid, 404);
        chat(id, client, sid, 200);
        assertEquals(2, read(path, client).size());
        db.update("UPDATE biz_agent SET status='停用' WHERE id=?", id);
        assertTrue(read("agents?category=测试分类", null).isEmpty());
        assertTrue(read("sessions", client).isEmpty());
        call(get("/open/v1/" + path), client, 404);
        chat(id, client, sid, 404);
    }
}
