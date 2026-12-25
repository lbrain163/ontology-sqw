package com.ontology.platform.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 动态本体检索服务单元测试（自定义本体 → 工作流 → 智能体问答的检索链路）。
 *
 * <p>覆盖场景：
 * <ul>
 *   <li>自建对象类型（充电桩/充电订单）与实例，问题中出现实例编号时命中实例并沿关系边扩展出关联实例；</li>
 *   <li>问题只提到对象类型（“列出所有充电桩”）时按类型兜底返回实例；</li>
 *   <li>显式勾选对象类型时实例种子限定在勾选范围内；</li>
 *   <li>无关问题返回空结果；</li>
 *   <li>中文分词剔除“请问/哪些/对应”等停用词，保留编号与业务词。</li>
 * </ul>
 */
class DynamicOntologyServiceTest {
    private static final String CP_URI = "urn:ontology:abox:default:CP-9001";
    private static final String CO_URI = "urn:ontology:abox:default:CO-9001";
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final GraphService graph = mock(GraphService.class);
    private final DynamicOntologyService service = new DynamicOntologyService(db, graph);

    @BeforeEach
    void setup() {
        // 本体对象类型元数据：模拟用户新建的自定义本体（充电桩 / 充电订单）
        List<Map<String, Object>> types = new ArrayList<>();
        types.add(typeRow(1L, "ChargePile", "充电桩", "自定义充电桩对象"));
        types.add(typeRow(2L, "ChargeOrder", "充电订单", "充电产生的订单"));
        when(db.queryForList("SELECT * FROM ont_object_type ORDER BY id")).thenReturn(types);
        when(db.queryForList(contains("FROM ont_attribute"), any(Object[].class))).thenReturn(List.of(
                Map.of("attr_key", "code", "name", "编号", "base_type", "String")));
        when(db.queryForList(contains("FROM ont_relation"), any(Object[].class))).thenReturn(List.of(
                Map.of("relation_key", "produce_order", "name", "产生订单",
                        "subject_type", "ChargePile", "object_type", "ChargeOrder")));
        when(db.queryForList(contains("FROM ont_rule"), any(Object[].class))).thenReturn(List.of());
        when(db.queryForList(contains("SELECT code, name, description FROM ont_object_type"))).thenReturn(types);

        // ABox 实例图：CP-9001 -[produce_order]-> CO-9001
        Map<String, Object> cp = node(CP_URI, "CP-9001", "CP-9001", "ChargePile", "充电桩",
                Map.of("code", "CP-9001", "name", "1号充电桩", "status", "运行中"));
        Map<String, Object> co = node(CO_URI, "CO-9001", "CO-9001", "ChargeOrder", "充电订单",
                Map.of("orderNo", "CO-9001", "amount", "88.5", "status", "已完成"));
        Map<String, Object> edge = new LinkedHashMap<>();
        edge.put("source", CP_URI);
        edge.put("target", CO_URI);
        edge.put("relationKey", "produce_order");
        edge.put("label", "产生订单");
        when(graph.instanceGraph(anyString(), anyList(), eq(0))).thenReturn(Map.of(
                "nodes", List.of(cp, co), "edges", List.of(edge)));
    }

    private Map<String, Object> typeRow(long id, String code, String name, String desc) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("code", code);
        row.put("name", name);
        row.put("parent", "物理对象");
        row.put("description", desc);
        return row;
    }

    private Map<String, Object> node(String uri, String localId, String label, String type, String typeName,
                                     Map<String, Object> props) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", uri);
        node.put("localId", localId);
        node.put("label", label);
        node.put("type", type);
        node.put("typeName", typeName);
        node.put("props", props);
        return node;
    }

    @Test
    void extractsChineseNgramsAndAsciiCodesWithoutStopwords() {
        List<String> terms = DynamicOntologyService.extractTerms("请问 CP-9001 产生了哪张充电订单？");
        assertTrue(terms.contains("cp-9001"));
        assertTrue(terms.contains("充电订单"));
        assertTrue(terms.contains("充电"));
        assertFalse(terms.contains("请问"));
        assertFalse(terms.contains("哪张"));
    }

    @Test
    void matchesInstanceByIdentityAndExpandsRelatedInstances() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("keyword", "CP-9001 产生了哪张充电订单？");
        body.put("objectTypes", List.of());
        body.put("limit", 20);
        Map<String, Object> result = service.query("default", body);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) result.get("nodes");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> edges = (List<Map<String, Object>>) result.get("edges");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> objectTypes = (List<Map<String, Object>>) result.get("objectTypes");
        assertEquals(2, nodes.size());
        // 种子为 CP-9001（编号直接出现在问题中），CO-9001 作为 1 跳关联实例带回
        Map<String, Object> cp = nodes.get(0);
        assertEquals("CP-9001", cp.get("label"));
        assertTrue((Boolean) cp.get("matched"));
        assertEquals(0, cp.get("depth"));
        Map<String, Object> co = nodes.get(1);
        assertEquals("CO-9001", co.get("label"));
        assertFalse((Boolean) co.get("matched"));
        assertEquals(1, co.get("depth"));
        // 属性值保留，供 LLM 回答具体字段
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) co.get("props");
        assertEquals("已完成", props.get("status"));
        // 关系边带两端标签与中文关系名
        assertEquals(1, edges.size());
        assertEquals("CP-9001", edges.get(0).get("sourceLabel"));
        assertEquals("CO-9001", edges.get(0).get("targetLabel"));
        assertEquals("产生订单", edges.get(0).get("label"));
        // 对象元数据动态包含自定义类型（无需硬编码）
        assertEquals(List.of("ChargePile", "ChargeOrder"), objectTypes.stream().map(t -> t.get("code")).toList());
    }

    @Test
    void typeQuestionFallsBackToInstancesOfMentionedType() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("keyword", "列出所有充电桩");
        body.put("objectTypes", List.of());
        body.put("limit", 20);
        Map<String, Object> result = service.query("default", body);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) result.get("nodes");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> objectTypes = (List<Map<String, Object>>) result.get("objectTypes");
        assertFalse(nodes.isEmpty());
        assertEquals("CP-9001", nodes.get(0).get("label"));
        assertTrue(objectTypes.stream().anyMatch(t -> "ChargePile".equals(t.get("code"))));
    }

    @Test
    void selectedObjectTypesRestrictSeedInstances() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("keyword", "CP-9001 产生了哪张充电订单？");
        body.put("objectTypes", List.of("ChargeOrder"));
        body.put("limit", 20);
        Map<String, Object> result = service.query("default", body);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) result.get("nodes");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> objectTypes = (List<Map<String, Object>>) result.get("objectTypes");
        assertFalse(nodes.isEmpty());
        // 勾选 ChargeOrder 时，种子限定为订单实例（CP-9001 只能作为 1 跳关联实例被带回，而不是命中种子）
        assertTrue(nodes.stream().anyMatch(n -> "ChargeOrder".equals(n.get("nodeType")) && Boolean.TRUE.equals(n.get("matched"))));
        assertTrue(nodes.stream().filter(n -> "ChargePile".equals(n.get("nodeType")))
                .allMatch(n -> Boolean.FALSE.equals(n.get("matched"))));
        assertEquals(1, objectTypes.size());
        assertEquals("ChargeOrder", objectTypes.get(0).get("code"));
    }

    @Test
    void unrelatedQuestionReturnsEmpty() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("keyword", "今天天气怎么样");
        body.put("objectTypes", List.of());
        body.put("limit", 20);
        Map<String, Object> result = service.query("default", body);
        assertEquals(0, result.get("count"));
        assertTrue(((List<?>) result.get("nodes")).isEmpty());
        assertTrue(((List<?>) result.get("edges")).isEmpty());
    }

    @Test
    void graphFailureFallsBackToMetadataWithoutThrowing() {
        when(graph.instanceGraph(anyString(), anyList(), eq(0))).thenThrow(new RuntimeException("fuseki down"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("keyword", "充电订单有哪些字段");
        body.put("objectTypes", List.of("ChargeOrder"));
        body.put("limit", 20);
        Map<String, Object> result = service.query("default", body);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> objectTypes = (List<Map<String, Object>>) result.get("objectTypes");
        assertTrue(((List<?>) result.get("nodes")).isEmpty());
        assertEquals(1, objectTypes.size());
        assertEquals("ChargeOrder", objectTypes.get(0).get("code"));
    }

    @Test
    void keywordEmptyReturnsOnlySelectedMetadata() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("keyword", "");
        body.put("objectTypes", List.of("ChargePile", "NotExists"));
        body.put("limit", 20);
        Map<String, Object> result = service.query("default", body);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> objectTypes = (List<Map<String, Object>>) result.get("objectTypes");
        assertEquals(1, objectTypes.size());
        assertEquals("ChargePile", objectTypes.get(0).get("code"));
        assertTrue(((List<?>) result.get("nodes")).isEmpty());
        verify(graph, never()).instanceGraph(anyString(), anyList(), anyInt());
    }
}
