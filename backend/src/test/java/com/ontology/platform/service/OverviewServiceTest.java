package com.ontology.platform.service;

import com.ontology.platform.client.FusekiClient;
import com.ontology.platform.config.PublicSandbox;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OverviewServiceTest {
    @Test
    void overviewCountsWholeTenantGraphAndKeepsEachDeviceInOneEnergyGroup() {
        var fuseki = mock(FusekiClient.class);
        var graph = new GraphService(fuseki, mock(JdbcTemplate.class), new PublicSandbox(true));
        when(fuseki.query(anyString())).thenReturn(List.of(
                Map.of("types", "RoofPv|PvStation|Device", "count", "401"),
                Map.of("types", "StorageCabinet", "count", "12"),
                Map.of("types", "Site", "count", "9"),
                Map.of("types", "Extra", "count", "1"),
                Map.of("relation", "mount", "count", "380"),
                Map.of("relation", "serve", "count", "9")));
        var result = new HashMap<String, Object>();
        var kpi = new HashMap<String, Object>();
        OverviewService.summarizeGraph(graph.instanceCounts("tenant1"), List.of(
                Map.of("code", "RoofPv", "parent", "PvStation"),
                Map.of("code", "PvStation", "parent", "Device"),
                Map.of("code", "StorageCabinet", "parent", "Device"),
                Map.of("code", "Extra", "parent", "Extra")), result, kpi);
        verify(fuseki).query(argThat(s -> s.contains("GRAPH <urn:ontology:abox:tenant1>") && !s.contains("LIMIT")));
        assertEquals(423L, kpi.get("instances"));
        assertEquals(389L, kpi.get("instanceRelations"));
        Map<?, ?> summary = (Map<?, ?>) result.get("businessGraph");
        assertEquals(413L, ((Map<?, ?>) summary.get("objects")).get("Device"));
        assertEquals(0L, ((Map<?, ?>) summary.get("objects")).get("WorkOrder"));
        assertEquals(380L, ((Map<?, ?>) summary.get("links")).get("mount"));
        List<?> energy = (List<?>) result.get("energyMix");
        assertEquals(6, energy.size());
        assertEquals(Map.of("name", "光伏", "value", 401L), energy.get(0));
        assertEquals(Map.of("name", "储能", "value", 12L), energy.get(1));
    }

    @Test
    void emptyGraphHasZeroCounts() {
        var result = new HashMap<String, Object>();
        var kpi = new HashMap<String, Object>();
        OverviewService.summarizeGraph(List.of(), List.of(), result, kpi);
        assertEquals(0L, kpi.get("instances"));
        assertEquals(0L, kpi.get("instanceRelations"));
        assertEquals(Map.of(), ((Map<?, ?>) result.get("businessGraph")).get("links"));
    }
}
