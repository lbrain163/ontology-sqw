package com.ontology.platform.service;

import com.ontology.platform.client.FusekiClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.PublicSandbox;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 图谱服务：封装 Fuseki 三元组库的读写与图分析能力。
 *
 * <p>职责：
 * <ul>
 *   <li>将本体快照构建为 OWL/RDFS 三元组，发布/同步到 Fuseki 的 schema 命名图与版本命名图</li>
 *   <li>读取概念图（TBox，来自 schema 命名图）与实例图（ABox，来自租户命名图）供前端可视化</li>
 *   <li>ABox 节点/边写入（带本体类型与关系约束校验）、节点展开、路径查找、只读 SPARQL 查询、三元组计数</li>
 * </ul>
 *
 * <p>主要依赖：
 * <ul>
 *   <li>{@link FusekiClient}：向 Fuseki 发送 SPARQL Query / SPARQL Update 请求</li>
 *   <li>{@link JdbcTemplate}：读取 ont_object_type、ont_relation 元数据，写入 graph_node_meta 辅助表</li>
 * </ul>
 *
 * <p>命名图约定：
 * <ul>
 *   <li>{@code urn:ontology:schema}：当前生效的本体 schema（TBox）</li>
 *   <li>{@code urn:ontology:schema_v{version}}：按版本归档的 schema</li>
 *   <li>{@code urn:ontology:abox:{tenant}}：租户实例数据（ABox）</li>
 * </ul>
 * URI 约定：类 {@code urn:ontology:class:{code}}、关系定义 {@code urn:ontology:relation:{key}}、
 * 关系谓词 {@code urn:ontology:rel:{key}}、属性谓词 {@code urn:ontology:attr:{key}}、
 * 实例节点 {@code urn:ontology:abox:{tenant}:{localId}}。
 */
@Service
public class GraphService {

    /** 常用 SPARQL 前缀声明：OWL、RDF、RDFS 以及本体元数据前缀 om */
    private static final String PREFIXES =
            "PREFIX owl: <http://www.w3.org/2002/07/owl#> " +
            "PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> " +
            "PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#> " +
            "PREFIX om: <urn:ontology:meta#> ";

    /** 当前生效本体 schema 所在的命名图 */
    public static final String SCHEMA_GRAPH = "urn:ontology:schema";
    /** 类 URI 前缀：urn:ontology:class:{code} */
    private static final String CLASS_PREFIX = "urn:ontology:class:";
    /** 关系定义资源 URI 前缀：urn:ontology:relation:{key} */
    private static final String REL_URI_PREFIX = "urn:ontology:relation:";
    /** 关系谓词 URI 前缀：urn:ontology:rel:{key}（ABox 中实例间关系使用） */
    private static final String REL_PRED_PREFIX = "urn:ontology:rel:";
    /** 属性谓词 URI 前缀：urn:ontology:attr:{key}（ABox 中实例属性使用） */
    private static final String ATTR_PRED_PREFIX = "urn:ontology:attr:";

    /** Fuseki 客户端：执行 SPARQL 查询与更新 */
    private final FusekiClient fuseki;
    /** 平台元数据库访问模板 */
    private final JdbcTemplate jdbc;
    private final PublicSandbox sandbox;

    /**
     * 构造注入依赖。
     *
     * @param fuseki Fuseki 客户端
     * @param jdbc   平台元数据库 JdbcTemplate
     */
    public GraphService(FusekiClient fuseki, JdbcTemplate jdbc, PublicSandbox sandbox) {
        this.fuseki = fuseki;
        this.jdbc = jdbc;
        this.sandbox = sandbox;
    }

    /**
     * 构建对象类型对应的类 URI。
     *
     * @param code 对象类型编码
     * @return {@code urn:ontology:class:{code}}
     */
    public static String classUri(String code) {
        return CLASS_PREFIX + code;
    }

    /**
     * 构建关系定义资源 URI。
     *
     * @param key 关系标识
     * @return {@code urn:ontology:relation:{key}}
     */
    public static String relationUri(String key) {
        return REL_URI_PREFIX + key;
    }

    /**
     * 构建 ABox 中实例关系使用的谓词 URI。
     *
     * @param key 关系标识
     * @return {@code urn:ontology:rel:{key}}
     */
    public static String relationPredicate(String key) {
        return REL_PRED_PREFIX + key;
    }

    /**
     * 构建 ABox 中实例属性使用的谓词 URI。
     *
     * @param key 属性 key
     * @return {@code urn:ontology:attr:{key}}
     */
    public static String attrPredicate(String key) {
        return ATTR_PRED_PREFIX + key;
    }

    /**
     * 获取租户对应的 ABox 命名图名称；租户为空时回退为 default。
     *
     * @param tenant 租户标识
     * @return {@code urn:ontology:abox:{sanitizedTenant}}
     */
    public static String aboxGraph(String tenant) {
        return "urn:ontology:abox:" + sanitize(tenant == null || tenant.isBlank() ? "default" : tenant);
    }

    /**
     * 获取版本对应的 schema 命名图名称；版本为空时回退为 draft。
     *
     * @param version 版本号
     * @return {@code urn:ontology:schema_v{sanitizedVersion}}
     */
    public static String versionGraph(String version) {
        return "urn:ontology:schema_v" + sanitize(version == null || version.isBlank() ? "draft" : version);
    }

    /**
     * 构建指定租户 ABox 中实例节点的完整 URI。
     *
     * <p>同一租户、同一原始节点 ID 始终映射到同一 URI；原始 ID 中的空白字符会替换为下划线，
     * 与 {@link #addNode(String, Map)} 的写入规则保持一致。</p>
     *
     * @param tenant 租户标识
     * @param rawId  原始节点 ID（即写入时传入的 localId）
     * @return 完整节点 URI，形如 {@code urn:ontology:abox:{tenant}:{rawId}}
     */
    public static String aboxNodeUri(String tenant, String rawId) {
        String safeId = rawId == null ? "" : rawId.replaceAll("\\s+", "_");
        return aboxGraph(tenant) + ":" + safeId;
    }

    /**
     * 清洗标识符：将非字母、数字、点、下划线、连字符的字符替换为下划线，避免 URI/命名图名非法。
     *
     * @param value 原始标识
     * @return 清洗后的字符串
     */
    private static String sanitize(String value) {
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /**
     * 转义 RDF 字面量中的反斜杠、双引号、回车与换行，防止拼接 SPARQL 时语法错误或注入。
     *
     * @param value 原始文本
     * @return 转义后的字面量内容（不含外层引号）
     */
    private static String escapeLiteral(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "\\r").replace("\n", "\\n");
    }

    /**
     * 清洗属性 key，使其可安全用作谓词 URI 后缀；空值回退为 attr。
     *
     * @param key 属性 key
     * @return 清洗后的 key
     */
    private static String safeKey(String key) {
        if (key == null || key.isBlank()) {
            return "attr";
        }
        return key.trim().replaceAll("[^A-Za-z0-9_\\-]", "_");
    }

    /** Replace both named graphs in one Fuseki transaction, then compare every projected triple. */
    public void publishSchema(String version, Map<String,Object> snapshot) {
        replaceGraphs(List.of(SCHEMA_GRAPH,versionGraph(version)),snapshot);
    }

    public void syncSchema(Map<String,Object> snapshot) {
        replaceGraphs(List.of(SCHEMA_GRAPH),snapshot);
    }

    /** Repair stale live projections after failed edits, but only seed an archive when missing. */
    public void initializeSchema(String version, Map<String,Object> live, Map<String,Object> archived) {
        if (!matchesGraphs(List.of(SCHEMA_GRAPH),schemaTriples(live))) syncSchema(live);
        String archive = versionGraph(version);
        if (!graphExists(archive)) replaceGraphs(List.of(archive),archived);
    }

    private boolean graphExists(String graph) {
        var result = fuseki.query("ASK { GRAPH <" + graph + "> { ?s ?p ?o } }");
        if (result.size() != 1 || !result.get(0).containsKey("boolean"))
            throw new BusinessException(50010, "无法核对图谱状态",502);
        return Boolean.parseBoolean(result.get(0).get("boolean"));
    }

    private record Triple(String subject, String predicate, String value, boolean iri) {
        String sparql() {
            String object = iri ? "<" + value + ">" : "\"" + escapeLiteral(value) + "\"";
            return "<" + subject + "> <" + predicate + "> " + object + " .\n";
        }
    }

    private void replaceGraphs(List<String> graphs, Map<String,Object> snapshot) {
        var expected = schemaTriples(snapshot);
        StringBuilder update = new StringBuilder();
        for (String graph : graphs) update.append("CLEAR SILENT GRAPH <").append(graph).append("> ;\n");
        update.append("INSERT DATA {\n");
        for (String graph : graphs) {
            update.append("GRAPH <").append(graph).append("> {\n");
            for (var triple : expected) update.append(triple.sparql());
            update.append("}\n");
        }
        fuseki.update(update.append("}").toString());
        if (!matchesGraphs(graphs,expected)) throw mismatch();
    }

    private boolean matchesGraphs(List<String> graphs, Set<Triple> expected) {
        String values = "<" + String.join("> <",graphs) + ">";
        var rows = fuseki.query("SELECT ?g ?s ?p ?o (isIRI(?o) AS ?iri) WHERE { VALUES ?g { " + values
            + " } GRAPH ?g { ?s ?p ?o } }");
        var actual = new HashMap<String,Set<Triple>>();
        for (String graph : graphs) actual.put(graph,new HashSet<>());
        for (var row : rows) {
            var triples = actual.get(row.get("g"));
            if (triples == null || row.get("iri") == null) throw mismatch();
            triples.add(new Triple(row.get("s"),row.get("p"),row.get("o"),Boolean.parseBoolean(row.get("iri"))));
        }
        return actual.values().stream().allMatch(expected::equals);
    }

    private static BusinessException mismatch() {
        return new BusinessException(50010,"图谱回读与版本快照不一致",502);
    }

    private static void resource(Set<Triple> out, String uri, String owlType, Map<String,Object> row, String... properties) {
        out.add(new Triple(uri,"http://www.w3.org/1999/02/22-rdf-syntax-ns#type",
            "http://www.w3.org/2002/07/owl#" + owlType,true));
        out.add(new Triple(uri,"http://www.w3.org/2000/01/rdf-schema#label",JsonUtil.str(row,"name"),false));
        for (String key : properties) out.add(new Triple(uri,"urn:ontology:meta#" + key,JsonUtil.str(row,key),false));
    }

    private static String identifier(Map<String,Object> row, String field) {
        return identifier(JsonUtil.str(row,field));
    }

    private static String identifier(String identifier) {
        if (!identifier.matches("[\\p{L}\\p{N}_.:-]+")) throw new BusinessException(42011,"请核对本体标识：" + identifier);
        return identifier;
    }

    /** Preserve the platform TBox projection. Full attributes and rules belong to the SQL snapshot. */
    private static Set<Triple> schemaTriples(Map<String,Object> snapshot) {
        Set<Triple> out = new java.util.LinkedHashSet<>();
        for (var obj : JsonUtil.listOfMaps(snapshot.get("objects"))) {
            resource(out,classUri(identifier(obj,"code")),"Class",obj,"code","parent","source","status","description");
        }
        for (var rel : JsonUtil.listOfMaps(snapshot.get("relations"))) {
            String uri = relationUri(identifier(rel,"relationKey"));
            String subject = identifier(rel,"subjectType"), object = identifier(rel,"objectType");
            resource(out,uri,"ObjectProperty",rel,"relationKey","reverseName","description","status");
            out.add(new Triple(uri,"urn:ontology:meta#subject",subject,false));
            out.add(new Triple(uri,"urn:ontology:meta#object",object,false));
            out.add(new Triple(uri,"urn:ontology:meta#domain",classUri(subject),true));
            out.add(new Triple(uri,"urn:ontology:meta#range",classUri(object),true));
            out.add(new Triple(uri,"urn:ontology:meta#card",JsonUtil.str(rel,"cardinality"),false));
            out.add(new Triple(uri,"urn:ontology:meta#reversible",String.valueOf(JsonUtil.bool(rel,"reversible",true)),false));
        }
        return out;
    }

    /**
     * 查询概念图（TBox）：从 schema 命名图读取所有 owl:Class 与 owl:ObjectProperty，组装为节点与边。
     *
     * <p>节点 id 为类 URI，localId 为对象 code；边仅在起点类与终点类节点均存在时生成，
     * 连接 {@code classUri(subject)} 与 {@code classUri(object)}。
     *
     * @param tenant 当前租户（仅原样回传在结果中）
     * @return 包含 nodes、edges、tenant 的概念图结构
     */
    public Map<String, Object> conceptGraph(String tenant) {
        // 查询所有本体类及其元数据
        List<Map<String, String>> classRows = fuseki.query(PREFIXES +
                "SELECT ?cls ?label ?code ?parent ?status ?source ?desc WHERE { GRAPH <" + SCHEMA_GRAPH + "> { " +
                "?cls a owl:Class . " +
                "OPTIONAL { ?cls rdfs:label ?label } " +
                "OPTIONAL { ?cls om:code ?code } " +
                "OPTIONAL { ?cls om:parent ?parent } " +
                "OPTIONAL { ?cls om:status ?status } " +
                "OPTIONAL { ?cls om:source ?source } " +
                "OPTIONAL { ?cls om:description ?desc } } }");
        List<Map<String, Object>> nodes = new ArrayList<>();
        Set<String> nodeIds = new HashSet<>();
        for (Map<String, String> row : classRows) {
            String uri = row.getOrDefault("cls", "");
            if (uri.isEmpty()) {
                continue;
            }
            // code 缺失时从 URI 中去掉前缀推导
            String code = row.getOrDefault("code", "");
            if (code.isEmpty()) {
                code = uri.replace(CLASS_PREFIX, "");
            }
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("code", code);
            props.put("parent", row.getOrDefault("parent", ""));
            props.put("status", row.getOrDefault("status", ""));
            props.put("source", row.getOrDefault("source", ""));
            props.put("description", row.getOrDefault("desc", ""));
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("id", uri);
            node.put("localId", code);
            node.put("label", row.getOrDefault("label", code));
            node.put("type", "class");
            node.put("typeName", row.getOrDefault("label", code));
            node.put("props", props);
            nodes.add(node);
            nodeIds.add(uri);
        }

        // 查询所有关系属性定义
        List<Map<String, String>> relRows = fuseki.query(PREFIXES +
                "SELECT ?rel ?label ?key ?subject ?object ?card ?reversible ?rev ?desc ?status WHERE { GRAPH <" + SCHEMA_GRAPH + "> { " +
                "?rel a owl:ObjectProperty . " +
                "OPTIONAL { ?rel rdfs:label ?label } " +
                "OPTIONAL { ?rel om:relationKey ?key } " +
                "OPTIONAL { ?rel om:subject ?subject } " +
                "OPTIONAL { ?rel om:object ?object } " +
                "OPTIONAL { ?rel om:card ?card } " +
                "OPTIONAL { ?rel om:reversible ?reversible } " +
                "OPTIONAL { ?rel om:reverseName ?rev } " +
                "OPTIONAL { ?rel om:description ?desc } " +
                "OPTIONAL { ?rel om:status ?status } } }");
        List<Map<String, Object>> edges = new ArrayList<>();
        for (Map<String, String> row : relRows) {
            String relUri = row.getOrDefault("rel", "");
            String subject = row.getOrDefault("subject", "");
            String object = row.getOrDefault("object", "");
            if (relUri.isEmpty() || subject.isEmpty() || object.isEmpty()) {
                continue;
            }
            String source = classUri(subject);
            String target = classUri(object);
            // 起终点类节点必须都存在，避免出现悬空边
            if (!nodeIds.contains(source) || !nodeIds.contains(target)) {
                continue;
            }
            Map<String, Object> edge = new LinkedHashMap<>();
            edge.put("id", relUri);
            edge.put("relationKey", row.getOrDefault("key", relUri.replace(REL_URI_PREFIX, "")));
            edge.put("source", source);
            edge.put("target", target);
            edge.put("label", row.getOrDefault("label", ""));
            edge.put("card", row.getOrDefault("card", ""));
            edge.put("reversible", "true".equalsIgnoreCase(row.getOrDefault("reversible", "false")));
            edge.put("rev", row.getOrDefault("rev", ""));
            edge.put("desc", row.getOrDefault("desc", ""));
            edge.put("status", row.getOrDefault("status", ""));
            edges.add(edge);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nodes", nodes);
        result.put("edges", edges);
        result.put("tenant", tenant);
        return result;
    }

    /**
     * 从元数据库 ont_relation 构建 关系标识 -> 关系名称 的映射，用于 ABox 边标签展示。
     *
     * @return relation_key 到 name 的映射
     */
    private Map<String, String> relationLabelMap() {
        Map<String, String> map = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT relation_key, name FROM ont_relation")) {
            map.put(String.valueOf(row.get("relation_key")), String.valueOf(row.get("name")));
        }
        return map;
    }

    /**
     * 从元数据库 ont_object_type 构建 对象 code -> 中文名称 的映射，用于节点类型名展示。
     *
     * @return code 到 name 的映射
     */
    private Map<String, String> typeNameMap() {
        Map<String, String> map = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT code, name FROM ont_object_type")) {
            map.put(String.valueOf(row.get("code")), String.valueOf(row.get("name")));
        }
        return map;
    }

    /**
     * 查询租户实例图（ABox）：读取 ABox 命名图中全部三元组并还原为节点/边结构。
     *
     * <p>三元组解析规则：
     * <ul>
     *   <li>rdf:type 且宾语为 class 前缀 URI：设置节点 type/typeName</li>
     *   <li>rdfs:label：设置节点 label</li>
     *   <li>attr 谓词前缀：写入节点 props[key]</li>
     *   <li>rel 谓词前缀：生成有向边（source/target/relationKey/label），目标若为 ABox 节点则自动补建节点</li>
     * </ul>
     * 支持按类型编码或类型中文名过滤节点，limit 截断节点数量（边仅保留两端均被保留的）；
     * 返回 totalNodes/totalEdges 为过滤前总数。
     *
     * @param tenant 租户标识（决定 ABox 命名图）
     * @param types  类型过滤条件，可为 null 或空表示不过滤
     * @param limit  返回节点数上限，&lt;= 0 表示不限制
     * @return 包含 nodes、edges、totalNodes、totalEdges、tenant 的实例图结构
     */
    public Map<String, Object> instanceGraph(String tenant, List<String> types, int limit) {
        String graph = aboxGraph(tenant);
        // 单次最多读取 30000 条三元组：同步进来的实例带十几个属性，5000 条只能覆盖几十个实例，
        // 会导致“全部展示”时后半部分实例缺属性或整条丢失；30000 条可覆盖数百个实例的完整明细
        List<Map<String, String>> rows = fuseki.query(PREFIXES +
                "SELECT ?s ?p ?o WHERE { GRAPH <" + graph + "> { ?s ?p ?o } } LIMIT 30000");
        return parseInstances(tenant, types, limit, rows);
    }

    /**
     * 统计租户 ABox 中一组对象类型的实例数量（同一实例只计一次）。
     *
     * <p>为什么需要这个方法：{@link #instanceGraph} 单次最多读取 5000 条三元组，实例数据量大时
     * 末尾三元组会被截断，若用“已读取的节点明细”统计数量就会少算（例如站点本应 120 个却统计出 95 个）。
     * 这里改为在 Fuseki 侧用 SPARQL {@code COUNT(DISTINCT ?s)} 聚合，统计结果与读取上限无关，
     * 专门用于回答“一共有多少个设备/站点”这类数量问题。</p>
     *
     * <p>实现说明：
     * <ul>
     *   <li>类型编码转成与写入一致的类 URI（{@code urn:ontology:class:{code}}），保证统计口径与 ABox 实际数据一致；</li>
     *   <li>使用 {@code VALUES} 一次性传入多个类型，{@code COUNT(DISTINCT ?s)} 保证同一实例声明多个类型时也只计一次；</li>
     *   <li>调用方需自行把要统计的类型展开为“类型 + 全部子孙类型”，本方法不做继承推导。</li>
     * </ul>
     *
     * @param tenant    租户标识（决定 ABox 命名图）
     * @param typeCodes 参与统计的对象类型编码列表；为空表示没有类型范围，直接返回 0
     * @return 去重后的实例数量；Fuseki 查询异常时返回 null，由调用方回退到实例明细计数
     */
    public Integer countInstances(String tenant, List<String> typeCodes) {
        // 1) 类型范围为空表示没有可统计的口径，直接返回 0（不是统计失败，不触发调用方回退）
        if (typeCodes == null || typeCodes.isEmpty()) {
            return 0;
        }
        try {
            // 2) 过滤空白编码并拼接为类 URI 列表，用于 SPARQL VALUES；全部为空时同样返回 0
            String classes = typeCodes.stream()
                    .filter(code -> code != null && !code.isBlank())
                    .map(code -> "<" + classUri(identifier(code.trim())) + ">")
                    .collect(Collectors.joining(" "));
            if (classes.isEmpty()) {
                return 0;
            }
            // 3) 在 Fuseki 侧聚合计数：VALUES 限定类型，?s a ?t 只取类型断言，COUNT(DISTINCT ?s) 对实例去重
            String graph = aboxGraph(tenant);
            String query = PREFIXES + "SELECT (COUNT(DISTINCT ?s) AS ?c) WHERE { GRAPH <" + graph
                    + "> { VALUES ?t { " + classes + " } ?s a ?t } }";
            List<Map<String, String>> rows = fuseki.query(query);
            if (!rows.isEmpty()) {
                String c = rows.get(0).get("c");
                if (c != null && !c.isBlank()) {
                    // SPARQL COUNT 结果可能是整数字面量字符串，统一按 double 解析再转 int，避免格式差异导致解析失败
                    return (int) Double.parseDouble(c);
                }
            }
            return 0;
        } catch (Exception exc) {
            // 统计异常不向上抛出：调用方据此回退为实例明细计数，避免数量问题直接让整条问数链路失败
            return null;
        }
    }

    /**
     * 总览只传回实例类型组合和关系的分组计数，避免加载属性或截取图谱探索的前几百个节点。
     * 先按实体合并其全部类型，防止一个设备同时标有父类和子类时被重复计数。
     */
    List<Map<String, String>> instanceCounts(String tenant) {
        return fuseki.query("""
                SELECT ?types ?relation (COUNT(*) AS ?count) WHERE {
                  GRAPH <%s> {
                    {
                      SELECT ?s (GROUP_CONCAT(DISTINCT STRAFTER(STR(?type), "%s"); SEPARATOR="|") AS ?types)
                      WHERE { ?s a ?type . FILTER(isIRI(?type) && STRSTARTS(STR(?type), "%s")) }
                      GROUP BY ?s
                    } UNION {
                      ?s ?p ?o .
                      FILTER(STRSTARTS(STR(?p), "%s") && isIRI(?o))
                      BIND(STRAFTER(STR(?p), "%s") AS ?relation)
                    }
                  }
                } GROUP BY ?types ?relation
                """.formatted(aboxGraph(tenant), CLASS_PREFIX, CLASS_PREFIX, REL_PRED_PREFIX, REL_PRED_PREFIX));
    }

    /** 问数只读选中类型的业务属性与两种关联。多取一条检测溢出，避免用截断的图回答数量问题。 */
    Map<String, Object> relatedInstances(String tenant, Set<String> types) {
        String graph = aboxGraph(tenant);
        String classes = types.stream()
                .map(code -> "<" + classUri(identifier(code)) + ">").collect(Collectors.joining(" "));
        int maxTriples = 10000;
        String query = PREFIXES + """
                PREFIX attr: <urn:ontology:attr:>
                PREFIX rel: <urn:ontology:rel:>
                SELECT DISTINCT ?s ?p ?o WHERE {
                  GRAPH <%s> {
                    VALUES ?type { %s }
                    VALUES ?p { rdf:type rdfs:label attr:code attr:name attr:status attr:businessType
                        attr:area attr:online attr:energyType attr:pointNo attr:powerKw attr:capacityKw
                        attr:capacityKwh attr:soc attr:slotCount rel:organize rel:mount }
                    ?s a ?type ; ?p ?o .
                    FILTER (STRSTARTS(STR(?s), "%s:") && (?p != rdf:type || ?o = ?type))
                  }
                } LIMIT %d
                """.formatted(graph, classes, graph, maxTriples + 1);
        var rows = fuseki.query(query);
        if (rows.size() > maxTriples) {
            throw new BusinessException(41007, "本体问数范围过大，请缩小所选对象类型", 413);
        }
        var result = parseInstances(tenant, List.copyOf(types), 0, rows);
        // 只统计已授权节点及两端都在所选范围内的关系，排除解析时为未选对象创建的临时节点。
        result.put("totalNodes", ((List<?>) result.get("nodes")).size());
        result.put("totalEdges", ((List<?>) result.get("edges")).size());
        return result;
    }

    private Map<String, Object> parseInstances(String tenant, List<String> types, int limit,
                                                List<Map<String, String>> rows) {
        Map<String, Map<String, Object>> nodeMap = new LinkedHashMap<>();
        Map<String, Map<String, Object>> edgeMap = new LinkedHashMap<>();
        Map<String, String> relLabels = relationLabelMap();
        Map<String, String> typeNames = typeNameMap();

        for (Map<String, String> row : rows) {
            String s = row.getOrDefault("s", "");
            String p = row.getOrDefault("p", "");
            String o = row.getOrDefault("o", "");
            if (s.isEmpty()) {
                continue;
            }
            // 每条三元组的主语都确保存在对应节点
            Map<String, Object> node = ensureNode(nodeMap, s, typeNames);
            if (p.equals("http://www.w3.org/1999/02/22-rdf-syntax-ns#type")) {
                // rdf:type：仅识别本体类 URI，设置节点类型编码与中文名
                if (o.startsWith(CLASS_PREFIX)) {
                    String typeCode = o.substring(CLASS_PREFIX.length());
                    node.put("type", typeCode);
                    node.put("typeName", typeNames.getOrDefault(typeCode, typeCode));
                }
            } else if (p.equals("http://www.w3.org/2000/01/rdf-schema#label")) {
                node.put("label", o);
            } else if (p.startsWith(ATTR_PRED_PREFIX)) {
                // 属性谓词：去掉前缀作为 props 的 key
                String key = p.substring(ATTR_PRED_PREFIX.length());
                @SuppressWarnings("unchecked")
                Map<String, Object> props = (Map<String, Object>) node.get("props");
                props.put(key, o);
            } else if (p.startsWith(REL_PRED_PREFIX)) {
                // 关系谓词：生成实例间有向边
                String key = p.substring(REL_PRED_PREFIX.length());
                if (o.startsWith("urn:ontology:abox:")) {
                    // 目标节点可能未出现在主语位置，提前补建
                    ensureNode(nodeMap, o, typeNames);
                }
                String edgeId = s + "|" + p + "|" + o;
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("id", edgeId);
                edge.put("source", s);
                edge.put("target", o);
                edge.put("relationKey", key);
                edge.put("label", relLabels.getOrDefault(key, key));
                edge.put("predicate", p);
                edgeMap.putIfAbsent(edgeId, edge);
            }
        }

        // 节点后处理：label 缺失时回退到 props.name 或 localId；未知类型统一中文名
        for (Map<String, Object> node : nodeMap.values()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> props = (Map<String, Object>) node.get("props");
            Object label = node.get("label");
            if (label == null || String.valueOf(label).isBlank()) {
                Object name = props.get("name");
                node.put("label", name != null && !String.valueOf(name).isBlank()
                        ? String.valueOf(name) : node.get("localId"));
            }
            if ("Unknown".equals(node.get("type"))) {
                node.put("typeName", "未知类型");
            }
        }

        int totalNodes = nodeMap.size();
        int totalEdges = edgeMap.size();
        Set<String> allowedTypes = new HashSet<>();
        if (types != null) {
            for (String t : types) {
                if (t != null && !t.isBlank()) {
                    allowedTypes.add(t.trim());
                }
            }
        }
        // 按类型过滤：同时匹配类型编码与类型中文名
        Map<String, Map<String, Object>> filteredNodes = new LinkedHashMap<>();
        for (Map<String, Object> node : nodeMap.values()) {
            if (!allowedTypes.isEmpty()) {
                String type = String.valueOf(node.get("type"));
                String typeName = String.valueOf(node.get("typeName"));
                if (!allowedTypes.contains(type) && !allowedTypes.contains(typeName)) {
                    continue;
                }
            }
            filteredNodes.put(String.valueOf(node.get("id")), node);
        }
        List<Map<String, Object>> nodes = new ArrayList<>(filteredNodes.values());
        // limit 截断节点数量
        if (limit > 0 && nodes.size() > limit) {
            nodes = new ArrayList<>(nodes.subList(0, limit));
        }
        Set<String> keptIds = new HashSet<>();
        for (Map<String, Object> n : nodes) {
            keptIds.add(String.valueOf(n.get("id")));
        }
        // 仅保留两端节点都被保留的边
        List<Map<String, Object>> edges = new ArrayList<>();
        for (Map<String, Object> edge : edgeMap.values()) {
            if (keptIds.contains(String.valueOf(edge.get("source"))) && keptIds.contains(String.valueOf(edge.get("target")))) {
                edges.add(edge);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nodes", nodes);
        result.put("edges", edges);
        result.put("totalNodes", totalNodes);
        result.put("totalEdges", totalEdges);
        result.put("tenant", tenant);
        return result;
    }

    /**
     * 在节点映射中获取或创建节点占位对象（默认 type=Unknown、label/localId 取 URI 最后一个冒号后的片段）。
     *
     * @param nodeMap   节点映射（会被就地修改）
     * @param uri       节点 URI
     * @param typeNames 类型名称映射（当前方法内未直接使用）
     * @return 节点 Map
     */
    private Map<String, Object> ensureNode(Map<String, Map<String, Object>> nodeMap, String uri, Map<String, String> typeNames) {
        return nodeMap.computeIfAbsent(uri, k -> {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("id", uri);
            String localId = uri.substring(uri.lastIndexOf(':') + 1);
            node.put("localId", localId);
            node.put("label", localId);
            node.put("type", "Unknown");
            node.put("typeName", "未知类型");
            node.put("props", new LinkedHashMap<String, Object>());
            return node;
        });
    }

    /**
     * 展开指定节点：返回该节点及其一跳邻居节点与相关边。
     *
     * <p>内部先读取最多 3000 个节点的实例图，再筛选 source 或 target 等于 nodeId 的边及其两端节点。
     *
     * @param tenant 租户标识
     * @param nodeId 中心节点 URI
     * @return 包含 nodes、edges 的子图
     * @throws BusinessException 节点标识为空（41000）或节点不存在（41003）
     */
    public Map<String, Object> expandNode(String tenant, String nodeId) {
        if (nodeId == null || nodeId.isBlank()) {
            throw new BusinessException(41000, "缺少节点标识");
        }
        Map<String, Object> graph = instanceGraph(tenant, null, 3000);
        List<Map<String, Object>> nodes = JsonUtil.listOfMaps(graph.get("nodes"));
        List<Map<String, Object>> edges = JsonUtil.listOfMaps(graph.get("edges"));
        Map<String, Map<String, Object>> nodeMap = new LinkedHashMap<>();
        for (Map<String, Object> n : nodes) {
            nodeMap.put(String.valueOf(n.get("id")), n);
        }
        Map<String, Object> center = nodeMap.get(nodeId);
        if (center == null) {
            throw new BusinessException(41003, "节点不存在：" + nodeId);
        }
        Set<String> neighborIds = new HashSet<>();
        neighborIds.add(nodeId);
        List<Map<String, Object>> resultEdges = new ArrayList<>();
        // 收集与中心节点直接相连的边及其邻居节点
        for (Map<String, Object> edge : edges) {
            String s = String.valueOf(edge.get("source"));
            String t = String.valueOf(edge.get("target"));
            if (s.equals(nodeId) || t.equals(nodeId)) {
                resultEdges.add(edge);
                neighborIds.add(s);
                neighborIds.add(t);
            }
        }
        List<Map<String, Object>> resultNodes = new ArrayList<>();
        for (String id : neighborIds) {
            Map<String, Object> n = nodeMap.get(id);
            if (n != null) {
                resultNodes.add(n);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nodes", resultNodes);
        result.put("edges", resultEdges);
        return result;
    }

    /**
     * 向租户 ABox 写入（或覆盖）一个实例节点。
     *
     * <p>步骤：校验对象类型存在于 ont_object_type -> 生成节点 URI（urn:ontology:abox:{tenant}:{id}） ->
     * 通过 DELETE WHERE 清除旧的类型、标签及本次属性谓词值 -> INSERT DATA 写入新三元组 ->
     * 尽力写入 graph_node_meta 辅助表（失败忽略） -> 返回节点视图。
     *
     * @param tenant 租户标识
     * @param body   节点数据：type（默认 Device）、id（缺失自动生成 node_{时间戳}）、
     *               props/attributes 属性 Map、若干常见顶层字段、label（缺省取 props.name 或 id）
     * @return 写入后的节点视图：id（URI）、localId、label、type、props
     * @throws BusinessException 对象类型不存在时抛出 41005
     */
    public Map<String, Object> addNode(String tenant, Map<String, Object> body) {
        String type = JsonUtil.str(body, "type");
        if (type.isEmpty()) {
            type = "Device";
        }
        // 校验对象类型已在本体中定义
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM ont_object_type WHERE code = ?", Integer.class, type);
        if (exists == null || exists == 0) {
            throw new BusinessException(41005, "对象类型不存在：" + type);
        }
        String rawId = JsonUtil.str(body, "id");
        if (rawId.isEmpty()) {
            rawId = "node_" + System.currentTimeMillis();
        }
        // 空白字符替换为下划线，避免 URI 中出现空格
        rawId = rawId.replaceAll("\\s+", "_");
        Map<String, Object> props = new LinkedHashMap<>();
        Object propsObj = body.get("props");
        if (propsObj instanceof Map<?, ?>) {
            props.putAll(JsonUtil.asMap(propsObj));
        }
        Object attrsObj = body.get("attributes");
        if (attrsObj instanceof Map<?, ?>) {
            props.putAll(JsonUtil.asMap(attrsObj));
        }
        // 兼容直接放在请求体顶层的常见字段（props 中不存在且非空时纳入）
        for (String key : new String[]{"code", "name", "status", "energyType", "capacityKw", "vendor", "model", "area", "severity", "description"}) {
            if (body.containsKey(key) && !props.containsKey(key) && !JsonUtil.str(body, key).isEmpty()) {
                props.put(key, body.get(key));
            }
        }
        String label = JsonUtil.str(body, "label");
        if (label.isEmpty()) {
            label = JsonUtil.str(props, "name", rawId);
        }
        String graph = aboxGraph(tenant);
        // 使用统一的节点 URI 构建方法，保证同步任务写入与关系/清理操作使用同一 URI 规则
        String uri = aboxNodeUri(tenant, rawId);
        // 构造删除语句：先移除旧类型、旧标签及本次涉及的属性谓词旧值，实现幂等覆盖
        List<String> deletes = new ArrayList<>();
        deletes.add("DELETE WHERE { GRAPH <" + graph + "> { <" + uri + "> a ?oldType } }");
        deletes.add("DELETE WHERE { GRAPH <" + graph + "> { <" + uri + "> rdfs:label ?oldLabel } }");
        for (String key : props.keySet()) {
            deletes.add("DELETE WHERE { GRAPH <" + graph + "> { <" + uri + "> <"
                    + attrPredicate(safeKey(key)) + "> ?oldVal } }");
        }
        fuseki.update(PREFIXES + String.join(" ; ", deletes));
        // 构造插入三元组：rdf:type + rdfs:label + 各非空属性
        StringBuilder triples = new StringBuilder();
        triples.append("<").append(uri).append("> a <").append(classUri(type)).append("> ; ")
                .append("rdfs:label \"").append(escapeLiteral(label)).append("\" . ");
        for (Map.Entry<String, Object> entry : props.entrySet()) {
            if (entry.getValue() == null) {
                continue;
            }
            String val = String.valueOf(entry.getValue());
            if (val.isBlank()) {
                continue;
            }
            triples.append("<").append(uri).append("> <").append(attrPredicate(safeKey(entry.getKey()))).append("> \"")
                    .append(escapeLiteral(val)).append("\" . ");
        }
        fuseki.update(PREFIXES + "INSERT DATA { GRAPH <" + graph + "> { " + triples + " } }");
        // 辅助元数据表：用于列表/检索加速，失败不影响主图谱写入
        try {
            jdbc.update("INSERT INTO graph_node_meta (tenant_id, node_uri, node_type, label, props_json) VALUES (?,?,?,?,?) " +
                            "ON DUPLICATE KEY UPDATE node_type=VALUES(node_type), label=VALUES(label), props_json=VALUES(props_json)",
                    tenant, uri, type, label, JsonUtil.toJson(props));
        } catch (Exception ignored) {
            // 元数据辅助表，失败不阻塞图谱写入
        }
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", uri);
        node.put("localId", rawId);
        node.put("label", label);
        node.put("type", type);
        node.put("props", props);
        return node;
    }

    /**
     * 查询指定节点在 ABox 中的 rdf:type 列表（仅返回本体类前缀对应的类型编码）。
     *
     * @param tenant  租户标识
     * @param nodeUri 节点 URI
     * @return 类型编码列表；节点不存在或无类型时返回空列表
     */
    public List<String> nodeTypes(String tenant, String nodeUri) {
        String graph = aboxGraph(tenant);
        if (!nodeUri.startsWith(graph + ":") || !java.net.URI.create(nodeUri).isAbsolute()) {
            throw new BusinessException(41000, "节点不属于当前租户实例图");
        }
        List<Map<String, String>> rows = fuseki.query(PREFIXES +
                "SELECT ?t WHERE { GRAPH <" + graph + "> { <" + nodeUri + "> a ?t } }");
        List<String> types = new ArrayList<>();
        for (Map<String, String> row : rows) {
            String t = row.getOrDefault("t", "");
            if (t.startsWith(CLASS_PREFIX)) {
                types.add(t.substring(CLASS_PREFIX.length()));
            }
        }
        return types;
    }

    /**
     * 判断实际类型是否与期望类型兼容：相同，或沿 ont_object_type.parent 向上追溯命中期望类型。
     *
     * <p>最多向上追溯 8 层；parent 为空、自循环或找不到当前类型时返回 false。
     *
     * @param actualType   节点实际类型编码
     * @param expectedType 关系定义要求的类型编码
     * @return 兼容返回 true
     */
    public boolean isTypeCompatible(String actualType, String expectedType) {
        if (actualType == null || expectedType == null) {
            return false;
        }
        if (actualType.equals(expectedType)) {
            return true;
        }
        // 沿 parent 链向上查找父类型
        String current = actualType;
        for (int i = 0; i < 8; i++) {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT parent FROM ont_object_type WHERE code = ?", current);
            if (rows.isEmpty()) {
                return false;
            }
            String parent = String.valueOf(rows.get(0).get("parent"));
            if (expectedType.equals(parent)) {
                return true;
            }
            if (parent == null || parent.isBlank() || parent.equals(current)) {
                return false;
            }
            current = parent;
        }
        return false;
    }

    /**
     * 在租户 ABox 中创建实例关系边，并校验关系定义与起终点类型兼容性。
     *
     * <p>流程：解析 relationKey（或按 relation/name 匹配 ont_relation）-> 校验起终点非空且节点存在类型 ->
     * 校验起点类型兼容关系 subject_type、终点类型兼容 object_type -> 按关系基数替换单值端的旧边 ->
     * 插入新边三元组（source -[urn:ontology:rel:{key}]-> target）。
     *
     * @param tenant 租户标识
     * @param body   边数据：source、target、relationKey 或 relation/name
     * @return 创建的边视图：id、source、target、relationKey、label、predicate
     * @throws BusinessException 缺少起终点（41000）、关系定义不存在（41001）、类型不兼容（41002）、节点不存在（41003）
     */
    public Map<String, Object> createEdge(String tenant, Map<String, Object> body) {
        String source = JsonUtil.str(body, "source");
        String target = JsonUtil.str(body, "target");
        String relationKey = JsonUtil.str(body, "relationKey");
        String relationName = JsonUtil.str(body, "relation");
        if (relationName.isEmpty()) {
            relationName = JsonUtil.str(body, "name");
        }
        if (source.isEmpty() || target.isEmpty()) {
            throw new BusinessException(41000, "起点与终点节点不能为空");
        }
        Map<String, Object> relation = null;
        List<Map<String, Object>> relRows;
        // 优先按 relationKey 精确查关系定义，否则按 key 或名称匹配
        if (!relationKey.isEmpty()) {
            relRows = jdbc.queryForList("SELECT * FROM ont_relation WHERE relation_key = ?", relationKey);
        } else {
            String keyOrName = relationName;
            relRows = jdbc.queryForList("SELECT * FROM ont_relation WHERE relation_key = ? OR name = ?", keyOrName, keyOrName);
        }
        if (relRows.isEmpty()) {
            throw new BusinessException(41001, "本体中不存在该关系定义：" + (relationKey.isEmpty() ? relationName : relationKey));
        }
        relation = relRows.get(0);
        String key = identifier(relation, "relation_key");
        String subjectType = String.valueOf(relation.get("subject_type"));
        String objectType = String.valueOf(relation.get("object_type"));
        // 读取起终点节点在 ABox 中的类型，节点不存在时类型列表为空
        List<String> sourceTypes = nodeTypes(tenant, source);
        List<String> targetTypes = nodeTypes(tenant, target);
        if (sourceTypes.isEmpty()) {
            throw new BusinessException(41003, "起点节点不存在或缺少类型：" + source);
        }
        if (targetTypes.isEmpty()) {
            throw new BusinessException(41003, "终点节点不存在或缺少类型：" + target);
        }
        // 类型兼容校验：任一类型满足（含父类继承）即可
        boolean sourceOk = sourceTypes.stream().anyMatch(t -> isTypeCompatible(t, subjectType));
        boolean targetOk = targetTypes.stream().anyMatch(t -> isTypeCompatible(t, objectType));
        if (!sourceOk || !targetOk) {
            throw new BusinessException(41002, "关系「" + relation.get("name") + "」要求起点为 " + subjectType
                    + "、终点为 " + objectType + "，当前为 " + sourceTypes + " → " + targetTypes);
        }
        String graph = aboxGraph(tenant);
        String predicate = relationPredicate(key);
        // 1:N 可挂载多个设备，同一个设备只归属一个站点。N:N 两端均可复用，RDF 集合自行去重。
        String cardinality = JsonUtil.str(relation, "cardinality").toUpperCase(java.util.Locale.ROOT);
        if (!cardinality.matches("[1NM]:[1NM]")) {
            throw new BusinessException(41002, "关系基数无效，请先检查本体关系定义");
        }
        List<String> updates = new ArrayList<>();
        if (cardinality.endsWith(":1")) {
            updates.add("DELETE WHERE { GRAPH <" + graph + "> { <" + source + "> <" + predicate + "> ?o } }");
        }
        if (cardinality.startsWith("1:")) {
            updates.add("DELETE WHERE { GRAPH <" + graph + "> { ?s <" + predicate + "> <" + target + "> } }");
        }
        updates.add("INSERT DATA { GRAPH <" + graph + "> { <" + source + "> <" + predicate + "> <" + target + "> } }");
        fuseki.update(PREFIXES + String.join(" ; ", updates));
        Map<String, Object> edge = new LinkedHashMap<>();
        edge.put("id", source + "|" + predicate + "|" + target);
        edge.put("source", source);
        edge.put("target", target);
        edge.put("relationKey", key);
        edge.put("label", relation.get("name"));
        edge.put("predicate", predicate);
        return edge;
    }

    /**
     * 删除指定节点上不再需要的属性三元组（用于字段映射变化后的旧属性清理）。
     *
     * <p>只删除指定属性谓词对应的三元组，不影响节点类型、标签、其他属性与关系边；
     * 同时同步更新 graph_node_meta 中的 props_json，保持辅助表与图谱一致。</p>
     *
     * @param tenant 租户标识
     * @param rawId  原始节点 ID
     * @param keys   需要移除的属性 key 集合
     */
    public void deleteNodeProperties(String tenant, String rawId, java.util.Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        String graph = aboxGraph(tenant);
        String uri = aboxNodeUri(tenant, rawId);
        // 逐属性构造 DELETE WHERE，只移除目标谓词上的三元组
        List<String> updates = new ArrayList<>();
        for (String key : keys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            updates.add("DELETE WHERE { GRAPH <" + graph + "> { <" + uri + "> <" + attrPredicate(safeKey(key)) + "> ?oldVal } }");
        }
        if (updates.isEmpty()) {
            return;
        }
        fuseki.update(PREFIXES + String.join(" ; ", updates));
        // 同步维护辅助表 props_json，移除本次清理的属性 key
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT props_json FROM graph_node_meta WHERE tenant_id = ? AND node_uri = ?", tenant, uri);
            if (!rows.isEmpty() && rows.get(0).get("props_json") != null) {
                Map<String, Object> props = JsonUtil.parseMap(String.valueOf(rows.get(0).get("props_json")));
                boolean changed = false;
                for (String key : keys) {
                    if (key != null && props.remove(key) != null) {
                        changed = true;
                    }
                }
                if (changed) {
                    jdbc.update("UPDATE graph_node_meta SET props_json = ? WHERE tenant_id = ? AND node_uri = ?",
                            JsonUtil.toJson(props), tenant, uri);
                }
            }
        } catch (Exception ignored) {
            // 元数据辅助表维护失败不影响图谱清理结果
        }
    }

    /**
     * 删除租户 ABox 中的一个节点以及所有与它关联的三元组。
     *
     * <p>用于同步任务重新执行时清理本任务不再产生的旧实例；调用方需自行确认该节点未被其他任务或手工数据引用。</p>
     *
     * @param tenant 租户标识
     * @param rawId  原始节点 ID
     */
    public void deleteNode(String tenant, String rawId) {
        String graph = aboxGraph(tenant);
        String uri = aboxNodeUri(tenant, rawId);
        // 删除节点作为主语、宾语出现的全部三元组，并清理辅助表记录
        fuseki.update(PREFIXES
                + "DELETE WHERE { GRAPH <" + graph + "> { <" + uri + "> ?p ?o } } ; "
                + "DELETE WHERE { GRAPH <" + graph + "> { ?s ?p <" + uri + "> } }");
        try {
            jdbc.update("DELETE FROM graph_node_meta WHERE tenant_id = ? AND node_uri = ?", tenant, uri);
        } catch (Exception ignored) {
            // 元数据辅助表清理失败不影响图谱删除结果
        }
    }

    /**
     * 删除租户 ABox 中一条指定的实例关系边。
     *
     * <p>仅删除起终点都能归属当前租户实例图的目标三元组，用于关系映射变化后清理旧关系边。</p>
     *
     * @param tenant       租户标识
     * @param sourceNodeUri 起点节点完整 URI
     * @param targetNodeUri 终点节点完整 URI
     * @param relationKey   关系标识
     */
    public void deleteEdge(String tenant, String sourceNodeUri, String targetNodeUri, String relationKey) {
        String graph = aboxGraph(tenant);
        if (sourceNodeUri == null || targetNodeUri == null || relationKey == null || relationKey.isBlank()) {
            return;
        }
        // 拒绝删除非当前租户实例图内的边，避免误删其他租户数据
        if (!sourceNodeUri.startsWith(graph + ":") || !targetNodeUri.startsWith(graph + ":")) {
            return;
        }
        fuseki.update(PREFIXES + "DELETE WHERE { GRAPH <" + graph + "> { <" + sourceNodeUri + "> <"
                + relationPredicate(relationKey) + "> <" + targetNodeUri + "> } }");
    }

    /**
     * 根据边标识或关系 key/名称查询关系定义详情。
     *
     * <p>输入可为：边 id（source|predicate|target）、谓词 URI（urn:ontology:rel:xxx）、
     * 关系资源 URI（urn:ontology:relation:xxx）、relation_key 或关系名称。
     *
     * @param tenant              租户标识（当前方法内未使用，保留用于统一签名）
     * @param relationKeyOrEdgeId 关系标识/边 id/名称
     * @return 关系定义详情：id、relationKey、name、subject、object、card、reversible、rev、desc、target、status
     * @throws BusinessException 未找到关系定义时抛出 41001
     */
    public Map<String, Object> edgeDefinition(String tenant, String relationKeyOrEdgeId) {
        String key = relationKeyOrEdgeId == null ? "" : relationKeyOrEdgeId.trim();
        // 从不同格式的标识中提取纯 relation_key
        if (key.contains("|")) {
            String[] parts = key.split("\\|");
            if (parts.length >= 2) {
                key = parts[1].replace(REL_PRED_PREFIX, "");
            }
        } else if (key.startsWith(REL_PRED_PREFIX)) {
            key = key.substring(REL_PRED_PREFIX.length());
        } else if (key.startsWith(REL_URI_PREFIX)) {
            key = key.substring(REL_URI_PREFIX.length());
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT relation_key, name, subject_type, object_type, cardinality, reversible, reverse_name, description, target, status " +
                        "FROM ont_relation WHERE relation_key = ? OR name = ?", key, key);
        if (rows.isEmpty()) {
            throw new BusinessException(41001, "未找到关系定义：" + key);
        }
        Map<String, Object> r = rows.get(0);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", r.get("relation_key"));
        result.put("relationKey", r.get("relation_key"));
        result.put("name", r.get("name"));
        result.put("subject", r.get("subject_type"));
        result.put("object", r.get("object_type"));
        result.put("card", r.get("cardinality"));
        result.put("reversible", ((Number) r.get("reversible")).intValue() == 1);
        result.put("rev", r.get("reverse_name"));
        result.put("desc", r.get("description"));
        result.put("target", r.get("target"));
        result.put("status", r.get("status"));
        return result;
    }

    /**
     * 在租户实例图中查找两个节点之间的最短路径（按边数最少，双向可走）。
     *
     * <p>算法：读取最多 3000 个节点的实例图，将每条边同时视为正向与反向（反向边标记 reversed=true）
     * 构建邻接表，使用 BFS 记录前驱节点与前驱边，回溯得到节点序列、边序列与节点 ID 序列。
     *
     * @param tenant 租户标识
     * @param from   起点节点 URI
     * @param to     终点节点 URI
     * @return 包含 found、message、nodes、edges，找到时另含 path（节点 ID 列表）的结果
     * @throws BusinessException 起点或终点为空时抛出 41000
     */
    public Map<String, Object> findPath(String tenant, String from, String to) {
        if (from == null || from.isBlank() || to == null || to.isBlank()) {
            throw new BusinessException(41000, "请指定起点与终点节点");
        }
        Map<String, Object> graph = instanceGraph(tenant, null, 3000);
        List<Map<String, Object>> nodes = JsonUtil.listOfMaps(graph.get("nodes"));
        List<Map<String, Object>> edges = JsonUtil.listOfMaps(graph.get("edges"));
        Map<String, Map<String, Object>> nodeMap = new LinkedHashMap<>();
        for (Map<String, Object> n : nodes) {
            nodeMap.put(String.valueOf(n.get("id")), n);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        if (!nodeMap.containsKey(from) || !nodeMap.containsKey(to)) {
            result.put("found", false);
            result.put("message", "起点或终点节点不存在");
            result.put("nodes", new ArrayList<>());
            result.put("edges", new ArrayList<>());
            return result;
        }
        // 构建无向邻接表：每条边加入正向与反向两条记录
        Map<String, List<Map<String, Object>>> adjacency = new HashMap<>();
        for (Map<String, Object> e : edges) {
            String s = String.valueOf(e.get("source"));
            String t = String.valueOf(e.get("target"));
            adjacency.computeIfAbsent(s, k -> new ArrayList<>()).add(e);
            Map<String, Object> reverse = new LinkedHashMap<>(e);
            reverse.put("source", t);
            reverse.put("target", s);
            reverse.put("reversed", true);
            adjacency.computeIfAbsent(t, k -> new ArrayList<>()).add(reverse);
        }
        // BFS 搜索，prevNode/prevEdge 用于回溯路径
        Deque<String> queue = new ArrayDeque<>();
        Map<String, String> prevNode = new HashMap<>();
        Map<String, Map<String, Object>> prevEdge = new HashMap<>();
        Set<String> visited = new HashSet<>();
        queue.add(from);
        visited.add(from);
        boolean found = false;
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            if (cur.equals(to)) {
                found = true;
                break;
            }
            for (Map<String, Object> e : adjacency.getOrDefault(cur, new ArrayList<>())) {
                String next = String.valueOf(e.get("target"));
                if (!visited.contains(next)) {
                    visited.add(next);
                    prevNode.put(next, cur);
                    prevEdge.put(next, e);
                    queue.add(next);
                }
            }
        }
        if (!found) {
            result.put("found", false);
            result.put("message", "未找到路径");
            result.put("nodes", new ArrayList<>());
            result.put("edges", new ArrayList<>());
            return result;
        }
        // 从终点回溯到起点，得到正向节点 ID 序列
        List<String> pathIds = new ArrayList<>();
        String cursor = to;
        while (cursor != null) {
            pathIds.add(0, cursor);
            if (cursor.equals(from)) {
                break;
            }
            cursor = prevNode.get(cursor);
        }
        List<Map<String, Object>> pathNodes = new ArrayList<>();
        for (String id : pathIds) {
            if (nodeMap.containsKey(id)) {
                pathNodes.add(nodeMap.get(id));
            }
        }
        // 回溯路径上的边并按正向顺序排列
        List<Map<String, Object>> pathEdges = new ArrayList<>();
        cursor = to;
        while (!cursor.equals(from)) {
            Map<String, Object> e = prevEdge.get(cursor);
            if (e == null) {
                break;
            }
            pathEdges.add(0, e);
            cursor = prevNode.get(cursor);
        }
        result.put("found", true);
        result.put("message", "已找到路径");
        result.put("nodes", pathNodes);
        result.put("edges", pathEdges);
        result.put("path", pathIds);
        return result;
    }

    /**
     * 执行只读 SPARQL 查询。
     *
     * <p>安全校验：拒绝包含 INSERT/DELETE/LOAD/CLEAR/DROP/CREATE/MOVE/COPY/ADD/WITH 等写操作关键字的语句，
     * 并要求必须包含 SELECT/ASK/CONSTRUCT/DESCRIBE 之一。
     *
     * @param query   SPARQL 查询语句
     * @param tenant  租户标识（为空时取当前上下文租户，仅回传在结果中）
     * @return 包含 rows、count、tenant 的结果
     * @throws BusinessException 语句为空（41000）、包含写操作或非查询语句（41004）
     */
    public Map<String, Object> sparql(String query, String tenant) {
        if (query == null || query.isBlank()) {
            throw new BusinessException(41000, "SPARQL 查询语句不能为空");
        }
        String upper = query.toUpperCase(java.util.Locale.ROOT);
        // 公共实例只允许使用本地图库，禁止 SPARQL 联邦查询或加载外部数据集。
        if (Pattern.compile("\\b(SERVICE|FROM)\\b").matcher(upper).find()) {
            sandbox.requireCustomConnection();
        }
        // 只读校验：拦截任何写操作关键字
        if (Pattern.compile("\\b(INSERT|DELETE|LOAD|CLEAR|DROP|CREATE|MOVE|COPY|ADD|WITH)\\b").matcher(upper).find()) {
            throw new BusinessException(41004, "仅允许执行只读 SPARQL 查询");
        }
        // 语句类型校验：必须为查询类语句
        if (!Pattern.compile("\\b(SELECT|ASK|CONSTRUCT|DESCRIBE)\\b").matcher(upper).find()) {
            throw new BusinessException(41004, "SPARQL 语句必须为 SELECT/ASK/CONSTRUCT/DESCRIBE");
        }
        List<Map<String, String>> rows = fuseki.query(query);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", rows);
        result.put("count", rows.size());
        result.put("tenant", tenant == null ? ContextUtil.tenantId() : tenant);
        return result;
    }

    /**
     * 统计指定租户 ABox 命名图中的三元组总数。
     *
     * <p>通过 SPARQL COUNT 查询获取；Fuseki 不可用或解析失败时静默返回 0，由调用方降级处理。
     *
     * @param tenant 租户标识
     * @return 三元组数量，异常时返回 0
     */
    public long countTriples(String tenant) {
        try {
            String graph = aboxGraph(tenant);
            List<Map<String, String>> rows = fuseki.query(PREFIXES +
                    "SELECT (COUNT(*) AS ?c) WHERE { GRAPH <" + graph + "> { ?s ?p ?o } }");
            if (!rows.isEmpty()) {
                String c = rows.get(0).get("c");
                if (c != null && !c.isBlank()) {
                    // SPARQL COUNT 结果可能为整数字面量字符串，统一按 double 解析再转 long
                    return (long) Double.parseDouble(c);
                }
            }
        } catch (Exception ignored) {
            // Fuseki 不可用时由调用方降级
        }
        return 0;
    }

    /**
     * 按标签在租户实例图中查找节点。
     *
     * <p>匹配优先级：label 精确匹配、localId 精确匹配、props.name 精确匹配；未找到返回 null。
     *
     * @param tenant 租户标识
     * @param label  节点标签/名称
     * @return 匹配到的节点 Map，或 null
     */
    public Map<String, Object> findNodeByLabel(String tenant, String label) {
        if (label == null || label.isBlank()) {
            return null;
        }
        Map<String, Object> graph = instanceGraph(tenant, null, 3000);
        for (Map<String, Object> node : JsonUtil.listOfMaps(graph.get("nodes"))) {
            if (label.equals(String.valueOf(node.get("label"))) || label.equals(String.valueOf(node.get("localId")))) {
                return node;
            }
            Object props = node.get("props");
            if (props instanceof Map<?, ?> && label.equals(String.valueOf(((Map<?, ?>) props).get("name")))) {
                return node;
            }
        }
        return null;
    }

    /**
     * 获取租户图谱统计信息（当前仅三元组数量与租户标识）。
     *
     * @param tenant 租户标识
     * @return 包含 triples、tenant 的统计结果
     */
    public Map<String, Object> stats(String tenant) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("triples", countTriples(tenant));
        result.put("tenant", tenant);
        return result;
    }
}
