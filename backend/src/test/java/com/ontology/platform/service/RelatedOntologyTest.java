package com.ontology.platform.service;

import com.ontology.platform.client.FusekiClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.PublicSandbox;
import com.ontology.platform.controller.InternalController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RelatedOntologyTest {
    private static final String ABOX = "urn:ontology:abox:example:";
    private static final String TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
    private static final String SCOPE = UriUtils.encode("全部数据", StandardCharsets.UTF_8);
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final FusekiClient fuseki = mock(FusekiClient.class);
    private final GraphService graph = new GraphService(fuseki, db, new PublicSandbox(true));
    private final RelatedOntologyService related = new RelatedOntologyService(db, graph);
    private final InternalController controller = new InternalController(db, null, related, null);

    private void allow() {
        when(db.queryForObject(contains("FROM sys_user"), eq(Integer.class), eq(6L), eq("全部数据"))).thenReturn(1);
        when(db.queryForList("SELECT code, parent FROM ont_object_type")).thenReturn(List.of(
                Map.of("code", "Project"), Map.of("code", "Site"), Map.of("code", "Device"),
                Map.of("code", "Alarm"), Map.of("code", "DieselGen", "parent", "Device"),
                Map.of("code", "SmallDiesel", "parent", "DieselGen"), Map.of("code", "BackupPower", "parent", "Device")));
        when(db.queryForList("SELECT code, name FROM ont_object_type")).thenReturn(List.of(
                Map.of("code", "Site", "name", "站点"), Map.of("code", "BackupPower", "name", "备电设备")));
    }

    private Map<String, String> triple(String id, String predicate, String object) {
        return Map.of("s", ABOX + id, "p", predicate, "o", object);
    }

    @Test
    void graphHasDistinctNodesAndAllSelectedEdgesWithNoForeignPlaceholder() {
        allow();
        var edge = triple("P1", GraphService.relationPredicate("mount"), ABOX + "B1");
        when(fuseki.query(anyString())).thenReturn(List.of(
                triple("R1", TYPE, GraphService.classUri("Project")),
                triple("P1", TYPE, GraphService.classUri("Site")),
                triple("P1", GraphService.attrPredicate("businessType"), "备电"),
                triple("B1", TYPE, GraphService.classUri("BackupPower")),
                triple("B1", GraphService.attrPredicate("online"), "true"),
                triple("D1", TYPE, GraphService.classUri("SmallDiesel")),
                triple("D2", TYPE, GraphService.classUri("Device")),
                triple("R1", GraphService.relationPredicate("organize"), ABOX + "P1"),
                edge, edge, triple("P1", GraphService.relationPredicate("mount"), ABOX + "D1"),
                triple("P1", GraphService.relationPredicate("mount"), "urn:ontology:abox:other:B2")));
        var result = controller.related("example", "6", SCOPE,
                Map.of("objectTypes", List.of("Project", "Site", "Device", "BackupPower"), "limit", 1)).getData();
        assertEquals(5, result.get("totalNodes"));
        assertEquals(3, result.get("totalEdges"));
        assertFalse(result.toString().contains("other:B2"));
        var nodes = JsonUtil.listOfMaps(result.get("nodes"));
        assertEquals(Map.of("businessType", "备电"), nodes.get(1).get("props"));
        assertEquals(Map.of("online", "true"), nodes.get(2).get("props"));
        assertEquals("备电设备", nodes.get(2).get("typeName"));
        var query = ArgumentCaptor.forClass(String.class);
        verify(fuseki).query(query.capture());
        assertTrue(query.getValue().contains("GRAPH <urn:ontology:abox:example>"));
        assertTrue(query.getValue().contains("<urn:ontology:class:SmallDiesel>"));
        assertFalse(query.getValue().contains("Alarm"));
        verify(fuseki, never()).update(anyString());
    }

    @Test
    void onlyBackupDoesNotSelectOtherDevicesAndEmptyIsValid() {
        allow();
        var result = related.read("example", "6", SCOPE, List.of("BackupPower"));
        assertEquals(0, result.get("totalNodes"));
        verify(fuseki).query(contains("VALUES ?type { <urn:ontology:class:BackupPower> }"));
    }

    @Test
    void onlyDeviceIncludesItsChildren() {
        allow();
        related.read("example", "6", SCOPE, List.of("Device"));
        verify(fuseki).query(contains("<urn:ontology:class:BackupPower>"));
    }

    @Test
    void missingScopeRevokedAccountAndPartialScopeAreDeniedBeforeGraphRead() {
        for (String[] headers : List.of(new String[]{"", "6", SCOPE}, new String[]{"a:b", "6", SCOPE},
                new String[]{"example", "", SCOPE}, new String[]{"example", "system", SCOPE},
                new String[]{"example", "6", ""}, new String[]{"example", "6", "授权项目"},
                new String[]{"example", "6", "%"}, new String[]{"example", "6", SCOPE})) {
            var error = assertThrows(BusinessException.class, () ->
                    controller.related(headers[0], headers[1], headers[2],
                            Map.of("objectTypes", List.of("Project"), "userId", "6", "dataScope", "全部数据")));
            assertEquals(403, error.getHttpStatus());
        }
        verifyNoInteractions(fuseki);
    }

    @Test
    void unsupportedOrMissingTypesDoNotExpandToAll() {
        allow();
        assertThrows(BusinessException.class, () -> related.read("example", "6", SCOPE, List.of()));
        assertThrows(BusinessException.class, () -> related.read("example", "6", SCOPE, List.of("Alarm")));
        when(db.queryForList("SELECT code, parent FROM ont_object_type")).thenReturn(List.of());
        assertThrows(BusinessException.class, () -> related.read("example", "6", SCOPE, List.of("Site")));
        verifyNoInteractions(fuseki);
    }

    @Test
    void oversizedResultsAreNeverReportedAsPartialCounts() {
        allow();
        when(fuseki.query(anyString())).thenReturn(Collections.nCopies(10001, Map.of()));
        var error = assertThrows(BusinessException.class, () -> related.read("example", "6", SCOPE, List.of("Site")));
        assertEquals(413, error.getHttpStatus());
    }

    @ParameterizedTest
    @CsvSource({"1:N,false,true", "N:N,false,false", "N:M,false,false", "N:1,true,false", "1:1,true,true"})
    void edgeReplacementRespectsCardinality(String cardinality, boolean singleTarget, boolean singleSource) {
        when(db.queryForList(contains("FROM ont_relation"), eq("mount"))).thenReturn(List.of(Map.of(
                "relation_key", "mount", "name", "挂载", "subject_type", "Site",
                "object_type", "Device", "cardinality", cardinality)));
        when(fuseki.query(contains("<" + ABOX + "P1>"))).thenReturn(List.of(Map.of("t", GraphService.classUri("Site"))));
        when(fuseki.query(contains("<" + ABOX + "D1>"))).thenReturn(List.of(Map.of("t", GraphService.classUri("Device"))));
        graph.createEdge("example", Map.of("source", ABOX + "P1", "target", ABOX + "D1", "relationKey", "mount"));
        var update = ArgumentCaptor.forClass(String.class);
        verify(fuseki).update(update.capture());
        assertEquals(singleTarget, update.getValue().contains("<" + ABOX + "P1> <urn:ontology:rel:mount> ?o"));
        assertEquals(singleSource, update.getValue().contains("?s <urn:ontology:rel:mount> <" + ABOX + "D1>"));
        assertTrue(update.getValue().contains("INSERT DATA { GRAPH <urn:ontology:abox:example>"));
    }

    @Test
    void legacyMatchAlsoConstrainsTenant() {
        // 本体匹配查询已委托给 DynamicOntologyService，租户必须取登录上下文而不是请求体里的 tenantId
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("tenantId", "example");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
        try {
            DynamicOntologyService dynamic = mock(DynamicOntologyService.class);
            when(dynamic.query(eq("example"), anyMap())).thenReturn(Map.of("count", 0));
            InternalController ctrl = new InternalController(db, null, related, dynamic);
            ctrl.ontologyQuery(Map.of("keyword", "P1", "tenantId", "other"));
            verify(dynamic).query(eq("example"), anyMap());
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }
}
