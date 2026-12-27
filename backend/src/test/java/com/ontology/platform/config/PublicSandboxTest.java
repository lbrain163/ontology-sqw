package com.ontology.platform.config;

import com.ontology.platform.client.FusekiClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.service.AgentService;
import com.ontology.platform.service.AuditService;
import com.ontology.platform.service.DataSourceService;
import com.ontology.platform.service.GraphService;
import com.ontology.platform.service.ModelConfigService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicSandboxTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PublicSandbox sandbox = new PublicSandbox(true);

    private void blocked(Executable action) {
        BusinessException ex = assertThrows(BusinessException.class, action);
        assertEquals(403, ex.getHttpStatus());
        assertEquals(40310, ex.getCode());
    }

    @Test
    void publicDataSourcesAreEditableButNeverOpened() {
        DataSourceService sources = new DataSourceService(jdbc, null, mock(AuditService.class), null, sandbox);
        blocked(() -> sources.testDatasource(1));
        blocked(() -> sources.testConnection(Map.of()));
        blocked(() -> sources.listTables(1));
        blocked(() -> sources.preview(1, "", 5));
        blocked(() -> sources.queryRows(Map.of(), "", 5, Map.of()));
        verifyNoInteractions(jdbc);

        // 同步任务是公开演示环境唯一的例外：放行后不再被沙箱拦截，直接进入任务校验。
        // 这里 mock 未返回任务记录，因此按“同步任务不存在”45021 结束，可证明已越过 40310 拦截。
        BusinessException notFound = assertThrows(BusinessException.class, () -> sources.runSync(1));
        assertEquals(45021, notFound.getCode());

        when(jdbc.queryForList(contains("FROM ds_datasource"))).thenReturn(List.of(Map.of("id", 1L, "name", "示例")));
        assertEquals("示例", sources.saveDatasource(1, Map.of("name", "示例")).get("name"));
    }

    @Test
    void dynamicModelAndMcpConnectionsAreNotReadOrForwarded() {
        ModelConfigService models = new ModelConfigService(jdbc, sandbox);
        AgentService agents = new AgentService(jdbc, null, null, null, models, sandbox);
        blocked(() -> agents.testMcp(1));
        blocked(() -> agents.testModel(1));
        assertNull(models.defaultConfig());
        assertNull(models.defaultEmbeddingConfig());
        assertNull(models.resolveForAgent("示例"));
        assertTrue(models.usableConfigs().isEmpty());
        verifyNoInteractions(jdbc);

        Map<String, Object> inputs = new LinkedHashMap<>(Map.of("query", "示例", "model_configs", Map.of(),
                "model_config", Map.of(), "mcp_servers", List.of(), "embedding_config", Map.of()));
        sandbox.removeRuntimeConnections(inputs);
        assertEquals(Map.of("query", "示例"), inputs);
    }

    @Test
    void internalGraphQueryStillUsesTheConfiguredClient() {
        FusekiClient client = mock(FusekiClient.class);
        GraphService graph = new GraphService(client, jdbc, sandbox);
        String query = "SELECT * WHERE { ?s ?p ?o } LIMIT 1";
        graph.sparql(query, "default");
        verify(client).query(query);
    }

    @Test
    void privateDeploymentKeepsConnectionSettings() {
        PublicSandbox unrestricted = new PublicSandbox(false);
        unrestricted.requireCustomConnection();
        Map<String, Object> inputs = new LinkedHashMap<>(Map.of("model_config", Map.of()));
        unrestricted.removeRuntimeConnections(inputs);
        assertTrue(inputs.containsKey("model_config"));
        new ModelConfigService(jdbc, unrestricted).usableConfigs();
        verify(jdbc).queryForList(contains("FROM agent_model"));
    }
}
