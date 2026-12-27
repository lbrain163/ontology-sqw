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
 *   <li>中文分词剔除“请问/哪些/对应”等停用词，保留编号与业务词；</li>
 *   <li>TBox 增强：仅按 ont_attribute 定义匹配属性、父类型继承展开子类型与继承属性、</li>
 *   <li>TBox 增强：关系键/方向/可逆性约束、简单规则推导（derivedProps）与校验告警（ruleWarnings）。</li>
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
        // 本体对象类型元数据：Device 为父类型，ChargePile 继承 Device
        List<Map<String, Object>> types = new ArrayList<>();
        types.add(typeRow(1L, "ChargePile", "充电桩", "Device", "自定义充电桩对象"));
        types.add(typeRow(2L, "ChargeOrder", "充电订单", "业务对象", "充电产生的订单"));
        types.add(typeRow(3L, "Device", "设备", "物理对象", "设备统一抽象"));
        when(db.queryForList("SELECT * FROM ont_object_type ORDER BY id")).thenReturn(types);

        // 属性定义：ChargePile 只定义 code/name/status；Device 定义 online，子类 ChargePile 通过继承获得
        List<Map<String, Object>> attrs = new ArrayList<>();
        attrs.add(attrRow(1L, "code", "编号", "String"));
        attrs.add(attrRow(1L, "name", "名称", "String"));
        attrs.add(attrRow(1L, "status", "状态", "Enum"));
        attrs.add(attrRow(2L, "orderNo", "订单号", "String"));
        attrs.add(attrRow(2L, "amount", "金额", "Decimal"));
        attrs.add(attrRow(2L, "status", "状态", "Enum"));
        attrs.add(attrRow(3L, "online", "在线状态", "Boolean"));
        when(db.queryForList("SELECT * FROM ont_attribute ORDER BY id")).thenReturn(attrs);

        // 关系定义：ChargePile -[produce_order]-> ChargeOrder（可逆默认 1）
        List<Map<String, Object>> relations = new ArrayList<>();
        Map<String, Object> rel = new LinkedHashMap<>();
        rel.put("relation_key", "produce_order");
        rel.put("name", "产生订单");
        rel.put("subject_type", "ChargePile");
        rel.put("object_type", "ChargeOrder");
        rel.put("cardinality", "1:N");
        rel.put("reversible", 1);
        rel.put("reverse_name", "由充电桩产生");
        relations.add(rel);
        when(db.queryForList("SELECT * FROM ont_relation ORDER BY id")).thenReturn(relations);

        // 默认无启用规则，规则相关用例会覆盖该桩
        when(db.queryForList("SELECT * FROM ont_rule WHERE enabled = 1 ORDER BY id")).thenReturn(List.of());

        // ABox 实例图：CP-9001 -[produce_order]-> CO-9001
        Map<String, Object> cp = node(CP_URI, "CP-9001", "CP-9001", "ChargePile", "充电桩",
                Map.of("code", "CP-9001", "name", "1号充电桩", "status", "运行中"));
        Map<String, Object> co = node(CO_URI, "CO-9001", "CO-9001", "ChargeOrder", "充电订单",
                Map.of("orderNo", "CO-9001", "amount", "88.5", "status", "已完成"));
        Map<String, Object> edge = edge(CP_URI, CO_URI, "produce_order", "产生订单");
        when(graph.instanceGraph(anyString(), anyList(), eq(0))).thenReturn(Map.of(
                "nodes", List.of(cp, co), "edges", List.of(edge)));
        // 默认模拟“Fuseki 聚合统计不可用”（返回 null），使范围统计走按实例明细计数的回退分支，
        // 保证既有用例在无聚合图服务实现时仍可验证回退口径；需要验证聚合口径的用例再单独打桩覆盖。
        when(graph.countInstances(anyString(), anyList())).thenReturn(null);
    }

    private Map<String, Object> typeRow(long id, String code, String name, String parent, String desc) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("code", code);
        row.put("name", name);
        row.put("parent", parent);
        row.put("description", desc);
        return row;
    }

    private Map<String, Object> attrRow(long typeId, String key, String name, String baseType) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("object_type_id", typeId);
        row.put("attr_key", key);
        row.put("name", name);
        row.put("base_type", baseType);
        row.put("required_flag", "否");
        row.put("rule_expr", "—");
        row.put("description", name + "字段");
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
        node.put("props", new LinkedHashMap<>(props));
        return node;
    }

    private Map<String, Object> edge(String source, String target, String relationKey, String label) {
        Map<String, Object> edge = new LinkedHashMap<>();
        edge.put("source", source);
        edge.put("target", target);
        edge.put("relationKey", relationKey);
        edge.put("label", label);
        return edge;
    }

    private Map<String, Object> rule(String name, String expression, String domain, String range, String failMsg) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("rule_type", "模型公理");
        row.put("expression", expression);
        row.put("level", "error");
        row.put("enabled", 1);
        row.put("domain_type", domain);
        row.put("range_type", range);
        row.put("fail_msg", failMsg);
        return row;
    }

    private Map<String, Object> body(String keyword, List<String> types) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("keyword", keyword);
        body.put("objectTypes", types);
        body.put("limit", 20);
        return body;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> nodesOf(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("nodes");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> edgesOf(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("edges");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> typesOf(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("objectTypes");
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
        Map<String, Object> result = service.query("default", body("CP-9001 产生了哪张充电订单？", List.of()));
        List<Map<String, Object>> nodes = nodesOf(result);
        List<Map<String, Object>> edges = edgesOf(result);
        List<Map<String, Object>> objectTypes = typesOf(result);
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
        // 关系边带两端标签、中文关系名与 TBox 元信息
        assertEquals(1, edges.size());
        assertEquals("CP-9001", edges.get(0).get("sourceLabel"));
        assertEquals("CO-9001", edges.get(0).get("targetLabel"));
        assertEquals("产生订单", edges.get(0).get("label"));
        assertEquals("由充电桩产生", edges.get(0).get("reverseLabel"));
        assertEquals(Boolean.TRUE, edges.get(0).get("reversible"));
        // 对象元数据动态包含自定义类型（无需硬编码）
        assertEquals(List.of("ChargePile", "ChargeOrder"), objectTypes.stream().map(t -> t.get("code")).toList());
    }

    @Test
    void typeQuestionFallsBackToInstancesOfMentionedType() {
        Map<String, Object> result = service.query("default", body("列出所有充电桩", List.of()));
        List<Map<String, Object>> nodes = nodesOf(result);
        List<Map<String, Object>> objectTypes = typesOf(result);
        assertFalse(nodes.isEmpty());
        assertEquals("CP-9001", nodes.get(0).get("label"));
        assertTrue(objectTypes.stream().anyMatch(t -> "ChargePile".equals(t.get("code"))));
    }

    @Test
    void selectedObjectTypesRestrictSeedInstances() {
        Map<String, Object> result = service.query("default",
                body("CP-9001 产生了哪张充电订单？", List.of("ChargeOrder")));
        List<Map<String, Object>> nodes = nodesOf(result);
        List<Map<String, Object>> objectTypes = typesOf(result);
        assertFalse(nodes.isEmpty());
        // 勾选 ChargeOrder 时，种子限定为订单实例（CP-9001 只能作为可逆关系的 1 跳关联实例被带回，而不是命中种子）
        assertTrue(nodes.stream().anyMatch(n -> "ChargeOrder".equals(n.get("nodeType")) && Boolean.TRUE.equals(n.get("matched"))));
        assertTrue(nodes.stream().filter(n -> "ChargePile".equals(n.get("nodeType")))
                .allMatch(n -> Boolean.FALSE.equals(n.get("matched"))));
        assertEquals(1, objectTypes.size());
        assertEquals("ChargeOrder", objectTypes.get(0).get("code"));
    }

    @Test
    void unrelatedQuestionReturnsEmpty() {
        Map<String, Object> result = service.query("default", body("今天天气怎么样", List.of()));
        assertEquals(0, result.get("count"));
        assertTrue(((List<?>) result.get("nodes")).isEmpty());
        assertTrue(((List<?>) result.get("edges")).isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void selectedScopeFallbackReturnsInstancesAndCountsWhenNoKeywordMatch() {
        // 用户不知道具体编码，只问“都有哪些/一共有多少个”，但显式勾选了对象类型范围
        Map<String, Object> result = service.query("default",
                body("都有哪些设备 一共有多少个", List.of("ChargePile", "ChargeOrder")));
        List<Map<String, Object>> nodes = nodesOf(result);
        List<Map<String, Object>> scopeCounts = (List<Map<String, Object>>) result.get("scopeCounts");
        // 按所选范围补全两个类型下的实例：CP-9001 与 CO-9001
        assertEquals(2, nodes.size());
        assertEquals(2, result.get("instanceTotal"));
        assertEquals(List.of("ChargePile", "ChargeOrder"), scopeCounts.stream().map(m -> m.get("code")).toList());
        assertEquals(1, scopeCounts.get(0).get("count"));
        assertEquals("充电桩", scopeCounts.get(0).get("name"));
        assertEquals(1, scopeCounts.get(1).get("count"));
        // 返回的节点与关系仍满足 TBox 约束
        assertEquals(1, edgesOf(result).size());
        // 未勾选对象类型时不做范围统计：scopeCounts 为空、instanceTotal 为 0，
        // 且不触发“按勾选范围补全实例”的兜底（问题既没有提到对象类型也没有提到具体实例编码时仍返回空）
        Map<String, Object> unscoped = service.query("default", body("一共有多少个", List.of()));
        assertEquals(0, unscoped.get("instanceTotal"));
        assertTrue(((List<?>) unscoped.get("scopeCounts")).isEmpty());
        assertTrue(nodesOf(unscoped).isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void scopeCountsUseSparqlAggregationWhenInstanceGraphIsTruncated() {
        // 场景：ABox 三元组超过单次读取上限（5000 条）时实例明细只会读到部分节点（此处仅 CP-9001/CO-9001），
        // 但数量类问题必须回答 Fuseki 聚合的真实总数，不能按截断后的明细计数（否则出现“设备只有 1 个”这类少算）。
        // 桩：按勾选类型聚合返回全量数量（充电桩 200、充电订单 35、所选范围合计 235）
        when(graph.countInstances(anyString(),
                argThat((List<String> scope) -> scope != null && scope.size() == 1 && scope.contains("ChargePile"))))
                .thenReturn(200);
        when(graph.countInstances(anyString(),
                argThat((List<String> scope) -> scope != null && scope.size() == 1 && scope.contains("ChargeOrder"))))
                .thenReturn(35);
        when(graph.countInstances(anyString(),
                argThat((List<String> scope) -> scope != null && scope.size() == 2 && scope.contains("ChargePile")
                        && scope.contains("ChargeOrder")))).thenReturn(235);

        Map<String, Object> result = service.query("default",
                body("一共有多少个", List.of("ChargePile", "ChargeOrder")));
        List<Map<String, Object>> scopeCounts = (List<Map<String, Object>>) result.get("scopeCounts");
        // 各类型数量取聚合结果，而不是明细节点数量（明细里两类各只有 1 个）
        assertEquals(200, scopeCounts.get(0).get("count"));
        assertEquals(35, scopeCounts.get(1).get("count"));
        // 所选范围总数取去重聚合结果，不等同于两个类型简单相加（此处 200+35 与 235 刻意不同，验证用聚合值）
        assertEquals(235, result.get("instanceTotal"));
        // 实例明细与数量口径解耦：明细仍返回实际读取到的 2 个节点
        assertEquals(2, nodesOf(result).size());
    }

    @Test
    void graphFailureFallsBackToMetadataWithoutThrowing() {
        when(graph.instanceGraph(anyString(), anyList(), eq(0))).thenThrow(new RuntimeException("fuseki down"));
        Map<String, Object> result = service.query("default", body("充电订单有哪些字段", List.of("ChargeOrder")));
        List<Map<String, Object>> objectTypes = typesOf(result);
        assertTrue(((List<?>) result.get("nodes")).isEmpty());
        assertEquals(1, objectTypes.size());
        assertEquals("ChargeOrder", objectTypes.get(0).get("code"));
    }

    @Test
    void keywordEmptyReturnsOnlySelectedMetadata() {
        Map<String, Object> result = service.query("default", body("", List.of("ChargePile", "NotExists")));
        List<Map<String, Object>> objectTypes = typesOf(result);
        assertEquals(1, objectTypes.size());
        assertEquals("ChargePile", objectTypes.get(0).get("code"));
        assertTrue(((List<?>) result.get("nodes")).isEmpty());
        verify(graph, never()).instanceGraph(anyString(), anyList(), anyInt());
    }

    // ==================== TBox 增强：属性定义约束 ====================

    @Test
    @SuppressWarnings("unchecked")
    void onlyAttributesDefinedInTboxParticipateInMatching() {
        // ChargePile 的 TBox 属性只定义 code/name/status；internalVal 未定义，不应参与自然语言匹配
        Map<String, Object> cp = node(CP_URI, "CP-9001", "CP-9001", "ChargePile", "充电桩",
                Map.of("code", "CP-9001", "name", "1号充电桩", "status", "运行中", "internalVal", "SECRET-777"));
        Map<String, Object> co = node(CO_URI, "CO-9001", "CO-9001", "ChargeOrder", "充电订单",
                Map.of("orderNo", "CO-9001", "status", "已完成"));
        when(graph.instanceGraph(anyString(), anyList(), eq(0))).thenReturn(Map.of(
                "nodes", List.of(cp, co), "edges", List.of()));

        // 1. 问题命中未定义属性值：不应产生实例种子
        Map<String, Object> ignored = service.query("default", body("SECRET-777 是什么", List.of()));
        assertTrue(nodesOf(ignored).isEmpty(), "未在 ont_attribute 定义的属性不应参与匹配");

        // 2. 问题命中已定义属性值（status=运行中）：正常命中
        Map<String, Object> matched = service.query("default", body("运行中的记录", List.of()));
        assertEquals(1, nodesOf(matched).size());
        assertEquals("CP-9001", nodesOf(matched).get(0).get("label"));
        assertEquals(Boolean.TRUE, nodesOf(matched).get(0).get("identityMatched"));
        Map<String, Object> props = (Map<String, Object>) nodesOf(matched).get(0).get("props");
        assertEquals("运行中", props.get("status"));
    }

    @Test
    void parentTypeSelectionExpandsDescendantInstancesAndMetadata() {
        // 勾选父类型 Device，应检索到子类型 ChargePile 的实例并返回 Device + ChargePile 元数据；
        // 关联订单实例仍可通过合法关系边被带回（勾选范围只约束种子节点）
        Map<String, Object> selected = service.query("default", body("CP-9001", List.of("Device")));
        assertTrue(nodesOf(selected).stream().anyMatch(n -> "ChargePile".equals(n.get("nodeType"))
                && Boolean.TRUE.equals(n.get("matched"))));
        assertEquals(2, typesOf(selected).size());
        assertTrue(typesOf(selected).stream().anyMatch(t -> "Device".equals(t.get("code"))));
        assertTrue(typesOf(selected).stream().anyMatch(t -> "ChargePile".equals(t.get("code"))));

        // 问题只提到父类型“设备”时，同样按继承树带回子类型实例
        Map<String, Object> mentioned = service.query("default", body("列出所有设备", List.of()));
        assertTrue(nodesOf(mentioned).stream().anyMatch(n -> "ChargePile".equals(n.get("nodeType"))));
    }

    @Test
    void childTypeInheritsAncestorAttributeDefinitionsForMatching() {
        // online 属性定义在父类型 Device 上；ChargePile 自身没有该定义，应继承后参与匹配
        Map<String, Object> cp = node(CP_URI, "CP-9001", "CP-9001", "ChargePile", "充电桩",
                Map.of("code", "CP-9001", "name", "1号充电桩", "online", "ONLINE-XYZ"));
        Map<String, Object> co = node(CO_URI, "CO-9001", "CO-9001", "ChargeOrder", "充电订单",
                Map.of("orderNo", "CO-9001"));
        when(graph.instanceGraph(anyString(), anyList(), eq(0))).thenReturn(Map.of(
                "nodes", List.of(cp, co), "edges", List.of()));
        Map<String, Object> result = service.query("default", body("ONLINE-XYZ 的状态", List.of()));
        assertEquals(1, nodesOf(result).size());
        assertEquals("CP-9001", nodesOf(result).get(0).get("label"));
        assertEquals(Boolean.TRUE, nodesOf(result).get(0).get("identityMatched"));
    }

    // ==================== TBox 增强：关系合法性约束 ====================

    @Test
    void unknownRelationKeyIsIgnoredAndNotExpanded() {
        Map<String, Object> edge = edge(CP_URI, CO_URI, "ghost_relation", "非法关系");
        when(graph.instanceGraph(anyString(), anyList(), eq(0))).thenReturn(Map.of(
                "nodes", List.of(
                        node(CP_URI, "CP-9001", "CP-9001", "ChargePile", "充电桩", Map.of("code", "CP-9001")),
                        node(CO_URI, "CO-9001", "CO-9001", "ChargeOrder", "充电订单", Map.of("orderNo", "CO-9001"))),
                "edges", List.of(edge)));
        Map<String, Object> result = service.query("default", body("CP-9001 关联了哪张订单？", List.of()));
        assertEquals(1, nodesOf(result).size());
        assertEquals("CP-9001", nodesOf(result).get(0).get("label"));
        assertTrue(edgesOf(result).isEmpty(), "关系键不在 ont_relation 中的脏边不应参与扩展或输出");
    }

    @Test
    void nonReversibleRelationBlocksReverseExpansion() {
        // 把关系改为不可逆：从订单实例反向找充电桩时不应扩展
        List<Map<String, Object>> relations = new ArrayList<>();
        Map<String, Object> rel = new LinkedHashMap<>();
        rel.put("relation_key", "produce_order");
        rel.put("name", "产生订单");
        rel.put("subject_type", "ChargePile");
        rel.put("object_type", "ChargeOrder");
        rel.put("reversible", 0);
        relations.add(rel);
        when(db.queryForList("SELECT * FROM ont_relation ORDER BY id")).thenReturn(relations);

        Map<String, Object> result = service.query("default", body("CO-9001", List.of("ChargeOrder")));
        assertEquals(1, nodesOf(result).size());
        assertEquals("CO-9001", nodesOf(result).get(0).get("label"));
        assertTrue(edgesOf(result).isEmpty());
    }

    // ==================== TBox 增强：简单规则推导与校验 ====================

    @Test
    void appliesSimpleRuleDerivationAndReportsConstraintWarnings() {
        // 追加 Project / Site / WorkOrder 类型及其属性、关系和规则
        List<Map<String, Object>> types = new ArrayList<>();
        types.add(typeRow(1L, "ChargePile", "充电桩", "Device", "自定义充电桩对象"));
        types.add(typeRow(2L, "ChargeOrder", "充电订单", "业务对象", "充电产生的订单"));
        types.add(typeRow(3L, "Device", "设备", "物理对象", "设备统一抽象"));
        types.add(typeRow(101L, "Project", "项目", "业务对象", "项目对象"));
        types.add(typeRow(102L, "Site", "点位", "物理对象", "点位对象"));
        types.add(typeRow(103L, "WorkOrder", "工单", "运营事件", "工单对象"));
        when(db.queryForList("SELECT * FROM ont_object_type ORDER BY id")).thenReturn(types);

        List<Map<String, Object>> attrs = new ArrayList<>();
        attrs.add(attrRow(1L, "code", "编号", "String"));
        attrs.add(attrRow(2L, "orderNo", "订单号", "String"));
        attrs.add(attrRow(3L, "online", "在线状态", "Boolean"));
        // Project 故意不定义 status，用于验证 <-> 规则的属性推导
        attrs.add(attrRow(101L, "code", "项目编号", "String"));
        attrs.add(attrRow(102L, "code", "点位编号", "String"));
        attrs.add(attrRow(102L, "status", "点位状态", "Enum"));
        attrs.add(attrRow(103L, "code", "工单编号", "String"));
        attrs.add(attrRow(103L, "source", "来源", "Enum"));
        when(db.queryForList("SELECT * FROM ont_attribute ORDER BY id")).thenReturn(attrs);

        List<Map<String, Object>> relations = new ArrayList<>();
        Map<String, Object> organize = new LinkedHashMap<>();
        organize.put("relation_key", "organize");
        organize.put("name", "组织为");
        organize.put("subject_type", "Project");
        organize.put("object_type", "Site");
        organize.put("reversible", 1);
        relations.add(organize);
        Map<String, Object> mount = new LinkedHashMap<>();
        mount.put("relation_key", "mount");
        mount.put("name", "挂载于");
        mount.put("subject_type", "Site");
        mount.put("object_type", "Device");
        mount.put("reversible", 1);
        relations.add(mount);
        when(db.queryForList("SELECT * FROM ont_relation ORDER BY id")).thenReturn(relations);

        List<Map<String, Object>> rules = new ArrayList<>();
        rules.add(rule("项目状态与点位状态一致", "Project.status <-> Site.status", "Project", "Site", "项目与点位状态需保持一致"));
        rules.add(rule("工单必须由告警或巡检生成", "WorkOrder.source in {Alarm,Inspection}", "WorkOrder", "", "工单来源合法性"));
        rules.add(rule("点位必须挂载设备", "Site.hasDevice >= 1", "Site", "Device", "每个点位至少挂载一台设备"));
        when(db.queryForList("SELECT * FROM ont_rule WHERE enabled = 1 ORDER BY id")).thenReturn(rules);

        String projectUri = "urn:ontology:abox:default:P-001";
        String siteUri = "urn:ontology:abox:default:S-001";
        String woUri = "urn:ontology:abox:default:WO-1";
        Map<String, Object> project = node(projectUri, "P-001", "P-001", "Project", "项目",
                Map.of("code", "P-001", "name", "项目一"));
        Map<String, Object> site = node(siteUri, "S-001", "S-001", "Site", "点位",
                Map.of("code", "S-001", "name", "站点一", "status", "运营中"));
        Map<String, Object> cp = node(CP_URI, "CP-9001", "CP-9001", "ChargePile", "充电桩",
                Map.of("code", "CP-9001", "name", "1号充电桩"));
        Map<String, Object> wo = node(woUri, "WO-1", "WO-1", "WorkOrder", "工单",
                Map.of("code", "WO-1", "source", "Manual"));
        List<Map<String, Object>> edges = List.of(
                edge(projectUri, siteUri, "organize", "组织为"),
                edge(siteUri, CP_URI, "mount", "挂载于"));
        when(graph.instanceGraph(anyString(), anyList(), eq(0))).thenReturn(Map.of(
                "nodes", List.of(project, site, cp, wo), "edges", edges));

        Map<String, Object> result = service.query("default", body("P-001 和 WO-1 的状态", List.of()));
        Map<String, Map<String, Object>> byUri = new LinkedHashMap<>();
        for (Map<String, Object> n : nodesOf(result)) {
            byUri.put(String.valueOf(n.get("nodeUri")), n);
        }
        // 1. 等价规则推导：Project 缺少 status，从 1 跳关联的 Site 推导出 status=运营中
        @SuppressWarnings("unchecked")
        Map<String, Object> derived = (Map<String, Object>) byUri.get(projectUri).get("derivedProps");
        assertNotNull(derived, "Project.status <-> Site.status 应把点位状态推导到项目实例");
        assertEquals("运营中", derived.get("status"));

        // 2. 枚举规则失败：WO-1.source=Manual 不在 {Alarm,Inspection} 内，应产生 ruleWarnings
        @SuppressWarnings("unchecked")
        List<String> woWarnings = (List<String>) byUri.get(woUri).get("ruleWarnings");
        assertNotNull(woWarnings);
        assertTrue(woWarnings.stream().anyMatch(w -> w.contains("工单来源合法性")));

        // 3. 基数规则：S-001 通过 mount 关系关联 1 个 Device 子类型实例（ChargePile），>=1 校验通过
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> siteChecks = (List<Map<String, Object>>) byUri.get(siteUri).get("ruleChecks");
        assertNotNull(siteChecks);
        assertTrue(siteChecks.stream().anyMatch(c -> "点位必须挂载设备".equals(c.get("rule"))
                && Boolean.TRUE.equals(c.get("passed"))));
    }
}
