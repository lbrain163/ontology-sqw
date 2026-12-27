package com.ontology.platform.service;

import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.PublicSandbox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.support.KeyHolder;

import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Types;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowBindingTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final AiServiceClient ai = mock(AiServiceClient.class);
    private final PublicSandbox sandbox = new PublicSandbox(true);
    private final AuditService audit = mock(AuditService.class);
    private final WorkflowService workflows = new WorkflowService(db, ai, audit, null, sandbox);
    private final AgentService agents = new AgentService(db, ai, audit, workflows, null, sandbox);
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final Map<String, Object> graph = Map.of(
            "nodes", List.of(Map.of("id", "a", "type", "start"), Map.of("id", "b", "type", "end")),
            "edges", List.of(Map.of("source", "a", "target", "b")));

    @BeforeEach
    void setup() {
        when(db.update(any(PreparedStatementCreator.class), any(KeyHolder.class))).thenAnswer(call -> {
            call.<KeyHolder>getArgument(1).getKeyList().add(Map.of("id", 1L));
            return 1;
        });
    }

    @Test
    void canvasReadsLegacyStoragePromptWithoutChangingPublishedVersionOrGlobalJsonParsing() {
        var expected = Map.of("nodes", List.of(Map.of("id", "e3", "type", "llm",
                "config", Map.of("userPrompt", "输入：{{input}}\n参考资料：{{input}}"))), "edges", List.of());
        String valid = JsonUtil.toJson(expected);
        String legacy = valid.replace("\\n", "\n");
        Map<String, Object> row = Map.of("id", 3L, "graph_json", legacy, "latest_version_id", 7L, "published_graph", legacy);
        when(db.queryForList(contains("FROM wf_def d LEFT JOIN"))).thenReturn(List.of(row));
        when(db.queryForList(contains("FROM wf_def d WHERE"), eq(3L))).thenReturn(List.of(row));
        when(db.queryForList(contains("FROM wf_version WHERE def_id"), eq(3L))).thenReturn(List.of(
                Map.of("id", 7L, "status", "已发布", "graph_json", legacy),
                Map.of("id", 6L, "status", "已发布", "graph_json", valid)));

        var card = workflows.listDefs().get(0);
        var detail = workflows.getDef(3L);
        assertEquals(expected, card.get("graph"));
        assertEquals(legacy, card.get("graphJson"));
        assertEquals(false, card.get("draftChanged"));
        assertEquals(expected, detail.get("graph"));
        assertEquals(false, detail.get("draftChanged"));
        var versions = JsonUtil.listOfMaps(detail.get("versions"));
        assertEquals(expected, versions.get(0).get("graph"));
        assertEquals(expected, versions.get(1).get("graph"));
        assertTrue(JsonUtil.parseMap(legacy).isEmpty());
    }

    @Test
    void canvasDoesNotAcceptOtherControlCharactersOrBrokenGraphs() {
        when(db.queryForList(contains("FROM wf_version WHERE def_id"), eq(3L))).thenReturn(List.of(
                Map.of("graph_json", "{\"nodes\":[\"a\n\tb\"]}"),
                Map.of("graph_json", "{\"nodes\":[\"a\nb\""),
                Map.of("graph_json", "{\"nodes\":[\"a\nb\"]} junk")));
        for (var version : workflows.versions(3L)) assertEquals(Map.of(), version.get("graph"));
    }

    @Test
    void relatedNodeRequiresSupportedScopeAndBoundedLimit() {
        Map<String, Object> cfg = new java.util.LinkedHashMap<>();
        cfg.put("mode", "related");
        cfg.put("limit", 51);
        Map<String, Object> definition = Map.of("nodes", List.of(
                Map.of("id", "a", "type", "start"), Map.of("id", "q", "type", "ontology", "config", cfg),
                Map.of("id", "b", "type", "end")),
                "edges", List.of(Map.of("source", "a", "target", "q"), Map.of("source", "q", "target", "b")));
        for (Object invalid : List.of(List.of(), "Project", List.of("Site", "Customer"))) {
            cfg.put("objectTypes", invalid);
            var outcome = workflows.validateGraph(definition);
            assertEquals(false, outcome.get("valid"));
            assertTrue(outcome.get("errors").toString().contains("对象类型"));
            assertTrue(outcome.get("errors").toString().contains("返回条数"));
        }
        cfg.put("objectTypes", List.of("Project", "Site", "Device", "BackupPower"));
        cfg.put("limit", 50);
        assertEquals(true, workflows.validateGraph(definition).get("valid"));
    }

    @Test
    void unknownNodeTypeIsRejectedByWhitelist() {
        // P1-09：未知节点类型（拼写错误/已下线）必须在保存、发布、运行前被校验拦截
        Map<String, Object> definition = Map.of("nodes", List.of(
                Map.of("id", "a", "type", "start"),
                Map.of("id", "w", "type", "weird_node"),
                Map.of("id", "b", "type", "end")),
                "edges", List.of(Map.of("source", "a", "target", "w"), Map.of("source", "w", "target", "b")));
        var outcome = workflows.validateGraph(definition);
        assertEquals(false, outcome.get("valid"));
        assertTrue(outcome.get("errors").toString().contains("不支持的节点类型：weird_node"));
        // 合法类型（含历史别名）不受白名单影响
        Map<String, Object> valid = Map.of("nodes", List.of(
                Map.of("id", "a", "type", "start"),
                Map.of("id", "s", "type", "skill", "config", Map.of("skills", List.of())),
                Map.of("id", "k", "type", "knowledge"),
                Map.of("id", "b", "type", "end")),
                "edges", List.of(Map.of("source", "a", "target", "s"), Map.of("source", "s", "target", "k"),
                        Map.of("source", "k", "target", "b")));
        assertEquals(true, workflows.validateGraph(valid).get("valid"));
    }

    @Test
    void conversationDefinitionEnrichesBoundSkillFromPublishedSnapshot() {
        // P0-04：发布快照中的 Skill 节点只保存 skillIds，正式对话读取定义时必须实时解析为完整 Skill 对象
        Map<String, Object> skillCfg = new java.util.LinkedHashMap<>();
        skillCfg.put("skillIds", List.of(5));
        Map<String, Object> graph = Map.of(
                "nodes", List.of(
                        Map.of("id", "a", "type", "start"),
                        Map.of("id", "s", "type", "skill", "config", skillCfg),
                        Map.of("id", "b", "type", "end")),
                "edges", List.of(Map.of("source", "a", "target", "s"), Map.of("source", "s", "target", "b")));
        when(db.queryForList(contains("FROM wf_version WHERE id"), eq(String.class), eq(8L), eq(5L)))
                .thenReturn(List.of(JsonUtil.toJson(graph)));
        when(db.queryForList(contains("FROM agent_skill"), any(Object[].class))).thenReturn(List.of(Map.of(
                "id", 5L, "name", "能力测试 Skill", "description", "", "trigger_cond", "告警",
                "prompt", "诊断提示词", "tools", "", "enabled", 1, "priority", 0)));
        Map<String, Object> definition = workflows.getConversationDefinition(5, 8L);
        Map<String, Object> skillNode = JsonUtil.listOfMaps(definition.get("nodes")).stream()
                .filter(n -> "s".equals(n.get("id"))).findFirst().orElseThrow();
        var skills = JsonUtil.listOfMaps(JsonUtil.asMap(skillNode.get("config")).get("skills"));
        assertEquals(1, skills.size());
        assertEquals("诊断提示词", skills.get(0).get("prompt"));
    }

    @Test
    void missingBindingNeverFallsBackToLatestOrDraft() {
        assertThrows(BusinessException.class, () -> workflows.getConversationDefinition(5, null));
        assertThrows(BusinessException.class, () -> workflows.getConversationDefinition(5, 8L));
        verify(db).queryForList(contains("AND status = '已发布'"), eq(String.class), eq(8L), eq(5L));
        verifyNoMoreInteractions(db);
    }

    @Test
    void wrongVersionAndMissingDefCannotBind() {
        when(db.queryForList(contains("FROM wf_def WHERE id = ? FOR UPDATE"), eq(5L))).thenReturn(List.of(Map.of("id", 5L)));
        assertThrows(BusinessException.class, () -> agents.saveBizAgent(0, Map.of("name", "备电", "workflowVersionId", 9)));
        assertThrows(BusinessException.class, () -> agents.saveBizAgent(0, Map.of("name", "备电", "workflowDefId", 5, "workflowVersionId", 9)));
        verify(db).queryForList(contains("AND status = '已发布' AND id = ? FOR UPDATE"), eq(5L), eq(9L));
        verify(db, never()).update(any(PreparedStatementCreator.class), any(KeyHolder.class));
    }

    @Test
    void inlineTrialDoesNotClaimPublishedVersion() throws Exception {
        workflows.runStream(Map.of("defId", 5, "definition", graph), out);
        ArgumentCaptor<PreparedStatementCreator> insert = ArgumentCaptor.forClass(PreparedStatementCreator.class);
        verify(db).update(insert.capture(), any(KeyHolder.class));
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(connection.prepareStatement(contains("INSERT INTO wf_run"), eq(Statement.RETURN_GENERATED_KEYS)))
                .thenReturn(statement);
        insert.getValue().createPreparedStatement(connection);
        verify(statement).setLong(2, 5);
        verify(statement).setNull(3, Types.BIGINT);
    }

    @Test
    void workflowUsesOnlyCurrentVersionAndCarriesVerifiedCodes() {
        when(db.queryForList(contains("FROM biz_agent WHERE id"), eq(7L))).thenReturn(List.of(
                Map.of("name", "备电", "workflow_def_id", 5L, "workflow_version_id", 8L)));
        when(db.queryForList(contains("FROM wf_version WHERE id"), eq(String.class), eq(8L), eq(5L)))
                .thenReturn(List.of(JsonUtil.toJson(graph)));
        when(db.queryForList(contains("FROM agent_session WHERE id"), eq(4L), eq("default"), eq("system"), eq("biz"), eq(7L)))
                .thenReturn(List.of(Map.of("id", 4)));
        String calls = JsonUtil.toJson(List.of(Map.of("toolType", "workflow", "server", "ontology", "status", "completed",
                "result", Map.of("mode", "related", "count", 1, "ontologyCodes", List.of("P0021")))));
        when(db.queryForList(contains("FROM agent_message WHERE session_id"), eq(4L))).thenReturn(List.of(
                Map.of("role", "assistant", "content", "站点", "tool_calls_json", calls, "workflow_version_id", 8),
                Map.of("role", "user", "content", "哪个站点", "workflow_version_id", 8),
                Map.of("role", "assistant", "content", "旧结果", "workflow_version_id", 6),
                Map.of("role", "user", "content", "旧提问", "workflow_version_id", 6)));
        doAnswer(call -> {
            AiServiceClient.SseEventHandler callback = call.getArgument(3);
            String tool = callback.handle("tool", JsonUtil.toJson(Map.of("name", "node_end", "node_type", "ontology",
                    "node_id", "o1", "status", "completed", "output", Map.of("mode", "related", "count", 1,
                            "nodes", List.of(Map.of("code", "BP-01")), "evidence", List.of("P0021 → BP-01")))));
            var result = JsonUtil.asMap(JsonUtil.parseMap(tool).get("result"));
            assertEquals(List.of("BP-01"), result.get("ontologyCodes"));
            assertEquals(List.of("P0021 → BP-01"), result.get("evidence"));
            var end = JsonUtil.parseMap(callback.handle("end", "{\"output\":{\"content\":\"备电设备\"}}"));
            assertEquals(8, end.get("workflowVersionId"));
            return null;
        }).when(ai).streamSse(anyString(), any(), same(out), any());
        agents.chatStream(Map.of("agentId", 7, "sessionId", 4, "question", "这个站点有哪些设备？"), out);
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(ai).streamSse(eq("/api/ai/workflow/run"), payload.capture(), same(out), any());
        var inputs = JsonUtil.asMap(JsonUtil.asMap(payload.getValue()).get("inputs"));
        assertEquals(List.of(Map.of("role", "user", "content", "哪个站点"),
                Map.of("role", "assistant", "content", "站点", "ontologyCodes", List.of("P0021"))), inputs.get("history"));
    }
}
