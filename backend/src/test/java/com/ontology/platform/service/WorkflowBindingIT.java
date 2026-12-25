package com.ontology.platform.service;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.PublicSandbox;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/** 在独立 MySQL 验证 Flyway 迁移、并发发布、引用和删除约束，仅使用一次性测试库。 */
@EnabledIfEnvironmentVariable(named = "WORKFLOW_MYSQL", matches = "jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/workflow_binding_it([?].*)?")
class WorkflowBindingIT {
    private TransactionTemplate tx;

    private <T> T inTx(Supplier<T> operation) {
        return tx.execute(status -> operation.get());
    }

    @Test
    void publishAndPinTwoIndependentAgents() {
        var source = new DriverManagerDataSource(System.getenv("WORKFLOW_MYSQL"), "root", System.getenv("MYSQL_ROOT_PASSWORD"));
        var db = new JdbcTemplate(source);
        assertTrue(db.queryForList("SHOW TABLES").isEmpty(), "请使用空的一次性测试库");
        Flyway.configure().dataSource(source).load().migrate();
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var sandbox = new PublicSandbox(true);
        var audit = new AuditService(db);
        var flows = new WorkflowService(db, null, audit, null, sandbox);
        var agents = new AgentService(db, null, audit, flows, null, sandbox);
        var graph = Map.of("nodes", List.of(Map.of("id", "s", "type", "start"), Map.of("id", "e", "type", "end")),
                "edges", List.of(Map.of("source", "s", "target", "e")));
        long defId = JsonUtil.lng(flows.saveDef(Map.of("name", "备电问数测试", "graph", graph)), "id", 0);
        assertThrows(BusinessException.class, () -> inTx(() ->
                agents.saveBizAgent(0, Map.of("name", "A", "workflowDefId", defId))));
        var concurrent = List.of(1, 2).stream().map(i -> CompletableFuture.supplyAsync(() ->
                inTx(() -> flows.publishDef(defId, Map.of("agentAction", "create", "agentName", "A", "requestId", "first"))))).toList();
        var published = concurrent.get(0).join();
        assertEquals(published, concurrent.get(1).join());
        long a = JsonUtil.lng(published, "agentId", 0);
        long v1 = JsonUtil.lng(published, "id", 0);
        assertTrue(a > 0 && v1 > 0);
        assertEquals(graph, flows.getConversationDefinition(defId, v1));
        assertTrue(flows.publishedOptions().stream().anyMatch(v -> v.get("versionId").equals(v1) && v.get("defId").equals(defId)));
        var b = inTx(() -> agents.saveBizAgent(0, Map.of("name", "B", "workflowDefId", defId,
                "workflowVersionId", v1, "status", "停用")));
        assertEquals("V1.0", b.get("workflowVersion"));
        assertEquals(2, JsonUtil.listOfMaps(flows.getDef(defId).get("agents")).size());
        assertTrue(flows.listDefs().stream().anyMatch(d -> d.get("id").equals(defId)
                && JsonUtil.listOfMaps(d.get("agents")).size() == 2 && !Boolean.TRUE.equals(d.get("draftChanged"))));
        assertThrows(BusinessException.class, () -> inTx(() ->
                flows.publishDef(defId, Map.of("agentAction", "create", "agentName", "B"))));
        assertThrows(BusinessException.class, () -> inTx(() ->
                flows.publishDef(defId, Map.of("agentAction", "update", "agentId", -1))));
        assertEquals(1, flows.versions(defId).size());
        var single = inTx(() -> flows.publishDef(defId, Map.of("agentAction", "none")));
        assertNull(single.get("agentId"));
        assertEquals("V1.1", single.get("version"));
        inTx(() -> agents.saveBizAgent(a, Map.of("name", "A 编辑", "status", "停用")));
        var updated = inTx(() -> flows.publishDef(defId, Map.of("agentAction", "update", "agentId", a)));
        assertEquals("A 编辑", updated.get("agentName"));
        assertEquals("V1.2", updated.get("agentVersion"));
        var all = agents.listBizAgents();
        assertTrue(all.stream().anyMatch(x -> x.get("id").equals(a) && x.get("status").equals("停用")
                && x.get("workflowVersionId").equals(updated.get("id"))));
        assertTrue(all.stream().anyMatch(x -> x.get("id").equals(b.get("id")) && x.get("status").equals("停用")
                && x.get("workflowVersionId").equals(v1)));
        assertThrows(BusinessException.class, () -> tx.executeWithoutResult(s -> flows.deleteDef(defId)));
        for (var agent : all) {
            if (!Long.valueOf(defId).equals(agent.get("workflowDefId"))) continue;
            var payload = new LinkedHashMap<>(agent);
            payload.put("workflowDefId", null);
            payload.put("workflowVersionId", null);
            var unbound = inTx(() -> agents.saveBizAgent(JsonUtil.lng(agent, "id", 0), payload));
            assertEquals("config", unbound.get("agentKind"));
        }
        tx.executeWithoutResult(s -> flows.deleteDef(defId));
        assertTrue(agents.listBizAgents().stream().anyMatch(x -> x.get("id").equals(a)));
    }
}
