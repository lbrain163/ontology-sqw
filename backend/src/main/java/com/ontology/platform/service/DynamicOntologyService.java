package com.ontology.platform.service;

import com.ontology.platform.common.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 动态本体检索服务：按用户问题（自然语言）动态匹配本体对象、实例属性与实例关系。
 *
 * <p>背景：原有 {@code /api/internal/ontology/query} 仅用整句 LIKE 匹配 {@code graph_node_meta}，
 * 并且 related 模式的对象类型固定为项目/站点/设备/备电设备。为了让“新建自定义本体 → 工作流编排 →
 * 智能体对话”能够真正检出任意自建本体，本服务提供与具体业务对象解耦的通用检索能力：</p>
 *
 * <p>检索流程：</p>
 * <ol>
 *   <li>从问题中提取检索词：ASCII 编号（如 {@code ESS-02}、{@code WO-1001}）与中文片段切分出的
 *       2~4 字 n-gram，并剔除“请问/查询/哪些/对应”等疑问停用词，避免整句过长导致无法命中；</li>
 *   <li>读取租户 ABox 实例图（{@link GraphService#instanceGraph(String, List, int)}），
 *       对节点按 label/localId/属性值做两路打分：
 *       “身份命中”（label 或属性值/编号原样出现在问题中，权重高）与
 *       “检索词命中”（节点文本包含问题分词后的检索词，累计得分）；</li>
 *   <li>若没有身份/检索词命中的实例种子，则按问题里出现的本体对象名称（或长度 ≥3 的检索词）
 *       在同一对象类型下兜底取实例，支持“列出所有充电桩”这类只问类型的问题；</li>
 *   <li>对实例种子沿实例关系边做最多 2 跳扩展（如 设备 → 告警 → 工单），把相邻实例与边一并带回，
 *       保证 LLM 能看到“实体之间的关联证据”；</li>
 *   <li>组装对象类型元数据（属性、关系、规则），范围为显式勾选的对象类型或问题命中的对象类型
 *       （再并入命中实例实际所属的类型），使新建的自定义本体无需硬编码即可被工作流引用。</li>
 * </ol>
 *
 * <p>兼容性：请求/响应字段保持与旧版 {@code /api/internal/ontology/query} 一致
 * （objectType、selectedObjectTypes、keyword、objectTypes、nodes、count），
 * 新增 {@code edges} 与 {@code matchedTerms} 供 ai-service 格式化关联证据。</p>
 *
 * <p>涉及数据表：{@code ont_object_type}、{@code ont_attribute}、{@code ont_relation}、{@code ont_rule}；
 * 实例与关系来自租户 ABox（Fuseki）。</p>
 */
@Service
public class DynamicOntologyService {

    /** 日志记录器：记录 ABox 读取失败降级等异常。 */
    private static final Logger log = LoggerFactory.getLogger(DynamicOntologyService.class);

    /** ASCII 编号/英文词提取正则：至少两个字符，允许中间出现 - 或 _（如 ESS-02、wo_1001）。 */
    private static final Pattern ASCII_TOKEN = Pattern.compile("[a-z0-9][a-z0-9_\\-]{1,}");
    /** 中文连续片段提取正则：用于后续按停用词切分并生成 2~4 字 n-gram。 */
    private static final Pattern CJK_SEGMENT = Pattern.compile("[\\u4e00-\\u9fff]+");

    /**
     * 中文疑问/口语停用词（按长度倒序排列，先删长词再删短词，避免“哪些”被“哪”误拆）。
     * 仅剔除疑问与口语成分，不剔除业务名词（如“告警”“工单”“在线”）。
     */
    private static final List<String> CN_STOPWORDS = List.copyOf(List.of(
            "请问一下", "帮我查一下", "帮我查询", "查一下", "查询一下", "请帮我", "告诉我",
            "有哪些", "哪几个", "哪张", "哪个", "哪些", "什么", "怎么样", "怎么", "如何",
            "是否", "属于", "对应", "相关", "多少", "列出", "所有", "全部", "具体", "情况",
            "信息", "数据", "需要", "可以", "一下", "关于", "以及", "或者", "还有", "分别",
            "请问", "帮我", "查询", "查看", "看看", "的", "了", "吗", "呢", "吧", "啊"));

    /** JDBC 模板：读取本体对象类型、属性、关系与规则元数据。 */
    private final JdbcTemplate jdbc;
    /** 图谱服务：读取租户 ABox 的节点与边（已解析为 label/type/props/edges 结构）。 */
    private final GraphService graphService;

    /**
     * 构造动态本体检索服务。
     *
     * @param jdbc        JDBC 模板
     * @param graphService 图谱服务
     */
    public DynamicOntologyService(JdbcTemplate jdbc, GraphService graphService) {
        this.jdbc = jdbc;
        this.graphService = graphService;
    }

    /**
     * 执行动态本体检索（供内部工作流本体节点调用）。
     *
     * @param tenant 租户标识（决定读取哪个租户的 ABox 实例图）
     * @param body   请求体：objectTypes（数组或逗号字符串，可选）、objectType（旧参数）、
     *               keyword（问题/关键词，通常为渲染后的 {{question}}）、limit（1~50，默认 20）
     * @return 统一结果 Map：objectType、selectedObjectTypes、keyword、matchedTerms、
     *         objectTypes（元数据）、nodes（实例+属性）、edges（实例关系）、count
     */
    public Map<String, Object> query(String tenant, Map<String, Object> body) {
        // 1. 解析请求参数（保持与旧接口完全兼容）
        String objectType = JsonUtil.str(body, "objectType").trim();
        String keyword = JsonUtil.str(body, "keyword").trim();
        // limit 限制在 [1, 50] 区间，默认 20
        int limit = Math.min(Math.max(JsonUtil.intVal(body, "limit", 20), 1), 50);
        // 解析对象类型编码列表：支持 objectTypes 数组 / 逗号字符串，兼容旧参数 objectType
        List<String> typeCodes = parseTypes(body.get("objectTypes"));
        // explicitTypes=true 表示调用方显式勾选了本体对象类型（工作流“本体匹配”节点）
        boolean explicitTypes = !typeCodes.isEmpty();
        if (!explicitTypes && !objectType.isEmpty()) {
            // 旧语义：单对象类型参数，走 code 精确或 name 模糊
            typeCodes.add(objectType);
        }
        String lowerQuestion = keyword.toLowerCase(Locale.ROOT);

        // 2. 提取检索词（问题为空时不检索实例，仅按类型条件返回元数据，保持旧行为）
        List<String> terms = keyword.isEmpty() ? List.of() : extractTerms(keyword);

        // 3. 动态检索实例与关系
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        if (!keyword.isEmpty()) {
            Map<String, Object> graphResult = retrieveInstances(
                    tenant, keyword, lowerQuestion, terms, typeCodes, limit);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> nodeList = (List<Map<String, Object>>) graphResult.get("nodes");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> edgeList = (List<Map<String, Object>>) graphResult.get("edges");
            nodes = nodeList == null ? new ArrayList<>() : nodeList;
            edges = edgeList == null ? new ArrayList<>() : edgeList;
        }

        // 4. 选出需要返回元数据的对象类型：显式勾选的类型，或问题命中的类型 + 命中实例所属类型
        List<Map<String, Object>> allTypes = jdbc.queryForList("SELECT * FROM ont_object_type ORDER BY id");
        Set<String> nodeTypeCodes = new LinkedHashSet<>();
        for (Map<String, Object> node : nodes) {
            Object nt = node.get("nodeType");
            if (nt != null && !String.valueOf(nt).isBlank()) {
                nodeTypeCodes.add(String.valueOf(nt));
            }
        }
        List<Map<String, Object>> objectTypes = new ArrayList<>();
        Set<String> selectedSet = new LinkedHashSet<>(typeCodes);
        for (Map<String, Object> row : allTypes) {
            String code = String.valueOf(row.get("code"));
            String name = row.get("name") == null ? "" : String.valueOf(row.get("name"));
            String desc = row.get("description") == null ? "" : String.valueOf(row.get("description"));
            boolean keep;
            if (explicitTypes) {
                // 显式勾选：按 code 精确筛选（不再用问题文本过滤对象元数据，保证勾选对象的完整模型信息返回）
                keep = selectedSet.contains(code);
            } else if (!keyword.isEmpty()) {
                // 未勾选：对象名称/编码原样出现在问题中，或长检索词命中对象模型，或实例命中带入其所属类型
                keep = mentionsType(lowerQuestion, terms, code, name, desc) || nodeTypeCodes.contains(code);
            } else {
                // 无问题文本：兼容旧参数 objectType 的 code 精确/name 模糊语义
                keep = objectType.isEmpty() || code.equals(objectType) || name.contains(objectType);
            }
            if (!keep) {
                continue;
            }
            if (objectTypes.size() >= limit) {
                break;
            }
            objectTypes.add(buildTypeMeta(row));
        }

        // 5. 汇总返回（保留旧字段 + 新增 edges/matchedTerms）
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("objectType", objectType);
        result.put("selectedObjectTypes", typeCodes);
        result.put("keyword", keyword);
        // matchedTerms 仅取前 30 个便于预览/排查，避免响应过大
        result.put("matchedTerms", terms.size() > 30 ? new ArrayList<>(terms.subList(0, 30)) : terms);
        result.put("objectTypes", objectTypes);
        result.put("nodes", nodes);
        result.put("edges", edges);
        result.put("count", objectTypes.size() + nodes.size());
        return result;
    }

    /**
     * 解析 objectTypes 参数：兼容数组与逗号/中文逗号分隔字符串，去重并保持顺序。
     */
    private List<String> parseTypes(Object rawTypes) {
        List<String> codes = new ArrayList<>();
        if (rawTypes instanceof List<?> typeList) {
            for (Object item : typeList) {
                String code = item == null ? "" : String.valueOf(item).trim();
                if (!code.isEmpty() && !codes.contains(code)) {
                    codes.add(code);
                }
            }
        } else if (rawTypes != null) {
            for (String part : String.valueOf(rawTypes).split("[,，]")) {
                String code = part.trim();
                if (!code.isEmpty() && !codes.contains(code)) {
                    codes.add(code);
                }
            }
        }
        return codes;
    }

    /**
     * 从问题文本中提取检索词（ASCII 编号 + 中文 n-gram），按出现顺序去重。
     *
     * <p>示例：「CP-9001 产生了哪张充电订单？」→
     * ASCII：cp-9001、cp、9001；中文：产生、充电、电订、订单、充电订、充电订单、电订单。</p>
     *
     * @param question 原始问题文本
     * @return 检索词列表
     */
    static List<String> extractTerms(String question) {
        LinkedHashSet<String> terms = new LinkedHashSet<>();
        if (question == null || question.isBlank()) {
            return new ArrayList<>();
        }
        String lower = question.toLowerCase(Locale.ROOT);
        // 1) 提取英文/编号（例如 ESS-02、WO-1001），同时拆分连字符子段，提升编号局部匹配能力
        Matcher am = ASCII_TOKEN.matcher(lower);
        while (am.find()) {
            String token = am.group();
            if (token.length() >= 2) {
                terms.add(token);
                for (String part : token.split("[-_]")) {
                    if (part.length() >= 2) {
                        terms.add(part);
                    }
                }
            }
        }
        // 2) 提取中文片段：先剔除疑问停用词，再按空白切成业务片段，生成 2~4 字 n-gram
        Matcher cm = CJK_SEGMENT.matcher(lower);
        while (cm.find()) {
            String segment = cm.group();
            // 逐个替换停用词为空格，作为片段分隔符（停用词表已按长度倒序，避免短词先破坏长词）
            for (String stop : CN_STOPWORDS) {
                segment = segment.replace(stop, " ");
            }
            for (String chunk : segment.split("\\s+")) {
                if (chunk.length() < 2) {
                    continue;
                }
                // 完整业务片段长度适中时直接作为一个检索词（如“充电订单”“储能柜”）
                if (chunk.length() <= 8) {
                    terms.add(chunk);
                }
                // 生成 2~4 字滑动 n-gram，覆盖未分词场景下的子串匹配（如“储能柜过温” → 储能柜/过温）
                int maxN = Math.min(4, chunk.length());
                for (int n = 2; n <= maxN; n++) {
                    for (int i = 0; i + n <= chunk.length(); i++) {
                        terms.add(chunk.substring(i, i + n));
                    }
                }
            }
        }
        return new ArrayList<>(terms);
    }

    /**
     * 判断对象类型是否被问题命中。
     *
     * <p>命中条件（任一满足）：</p>
     * <ol>
     *   <li>对象中文名或编码（长度 ≥2）原样出现在问题中（如“充电订单”/“ChargeOrder”）；</li>
     *   <li>长度 ≥3 的问题检索词出现在对象名称/编码/描述中（避免“储能”这类 2 字 noise 误命中“储能柜”型）；</li>
     * </ol>
     */
    private boolean mentionsType(String lowerQuestion, List<String> terms, String code, String name, String desc) {
        String lowerCode = code.toLowerCase(Locale.ROOT);
        String lowerName = name.toLowerCase(Locale.ROOT);
        String lowerDesc = desc.toLowerCase(Locale.ROOT);
        if (lowerName.length() >= 2 && lowerQuestion.contains(lowerName)) {
            return true;
        }
        if (lowerCode.length() >= 2 && lowerQuestion.contains(lowerCode)) {
            return true;
        }
        for (String term : terms) {
            // 仅长度 ≥3 的检索词参与类型名称模糊匹配，降低 2 字 n-gram 造成的类型误命中
            if (term.length() < 3) {
                continue;
            }
            if (lowerName.contains(term) || lowerCode.contains(term) || lowerDesc.contains(term)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 动态检索实例：问题分词匹配 + 类型兜底 + 2 跳关系扩展。
     *
     * @param tenant        租户标识
     * @param keyword       原始关键词/问题
     * @param lowerQuestion 小写问题文本
     * @param terms         提取出的检索词
     * @param selectedTypes 显式勾选的对象类型（空表示全部）
     * @param limit         返回实例总数上限
     * @return nodes（带 matched/depth 的实例列表）与 edges（两端都在结果内的关系列表）
     */
    private Map<String, Object> retrieveInstances(String tenant, String keyword, String lowerQuestion,
                                                  List<String> terms, List<String> selectedTypes, int limit) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nodes", new ArrayList<Map<String, Object>>());
        result.put("edges", new ArrayList<Map<String, Object>>());
        // 1) 读取租户 ABox 实例图；图谱不可用时降级为空实例，仅返回本体元数据，避免打断整个工作流
        List<Map<String, Object>> allNodes;
        List<Map<String, Object>> allEdges;
        try {
            Map<String, Object> graph = graphService.instanceGraph(tenant, List.of(), 0);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> nodeList = (List<Map<String, Object>>) graph.get("nodes");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> edgeList = (List<Map<String, Object>>) graph.get("edges");
            allNodes = nodeList == null ? List.of() : nodeList;
            allEdges = edgeList == null ? List.of() : edgeList;
        } catch (Exception exc) {
            log.warn("动态本体检索读取实例图失败，降级为仅返回本体元数据：tenant={}, err={}", tenant, exc.getMessage());
            return result;
        }
        if (allNodes.isEmpty()) {
            return result;
        }

        // 2) 建立 URI -> 节点 索引，并计算每个节点的命中分
        Map<String, Map<String, Object>> nodeByUri = new LinkedHashMap<>();
        Map<String, Integer> scoreByUri = new HashMap<>();
        Map<String, Integer> identityByUri = new HashMap<>();
        for (Map<String, Object> node : allNodes) {
            String uri = String.valueOf(node.get("id"));
            nodeByUri.put(uri, node);
            int identityHits = 0;
            int termHits = 0;
            // 2.1 身份命中：label / localId / 各属性值（长度 ≥2）原样出现在问题文本中
            List<String> values = nodeValues(node);
            for (String value : values) {
                String lowerValue = value.toLowerCase(Locale.ROOT);
                if (lowerValue.length() >= 2 && lowerQuestion.contains(lowerValue)) {
                    identityHits++;
                }
            }
            // 2.2 检索词命中：检索词出现在节点文本（label/localId/属性值）中
            String haystack = String.join(" ", values).toLowerCase(Locale.ROOT);
            for (String term : terms) {
                if (term.length() >= 2 && haystack.contains(term)) {
                    termHits++;
                }
            }
            // 身份命中权重明显高于检索词命中，避免泛化词把全部实例都选为种子
            identityByUri.put(uri, identityHits);
            scoreByUri.put(uri, identityHits * 10 + Math.min(termHits, 9));
        }

        // 3) 选择实例种子
        List<String> seedUris = new ArrayList<>();
        // 3.1 身份命中的节点（label/编号/属性值出现在问题中）
        for (Map.Entry<String, Integer> e : identityByUri.entrySet()) {
            if (e.getValue() > 0) {
                seedUris.add(e.getKey());
            }
        }
        // 3.2 若勾选了对象类型，身份种子只保留勾选范围内的实例（关系的另一侧仍可通过扩展带回）
        if (!selectedTypes.isEmpty()) {
            List<String> scoped = new ArrayList<>();
            for (String uri : seedUris) {
                Map<String, Object> node = nodeByUri.get(uri);
                if (node == null) {
                    continue;
                }
                if (selectedTypes.contains(String.valueOf(node.get("type")))
                        || selectedTypes.contains(String.valueOf(node.get("typeName")))) {
                    scoped.add(uri);
                }
            }
            seedUris = scoped;
        }
        // 3.3 没有身份命中时，按问题中提到的对象类型兜底取该类型实例（支持“列出所有充电桩”）
        if (seedUris.isEmpty()) {
            Set<String> mentionedTypes = mentionedTypeCodes(tenant, lowerQuestion, terms);
            for (Map<String, Object> node : allNodes) {
                String uri = String.valueOf(node.get("id"));
                String type = String.valueOf(node.get("type"));
                String typeName = String.valueOf(node.get("typeName"));
                if (!mentionedTypes.contains(type) && !mentionedTypes.contains(typeName)) {
                    continue;
                }
                // 勾选了对象类型时，类型兜底同样限定在勾选范围内
                if (!selectedTypes.isEmpty() && !selectedTypes.contains(type) && !selectedTypes.contains(typeName)) {
                    continue;
                }
                seedUris.add(uri);
            }
        }
        // 3.4 仍无种子时，按检索词命中分兜底取前若干实例（如问题只给了编号片段“9001 对应的订单”）
        if (seedUris.isEmpty()) {
            for (Map.Entry<String, Integer> e : scoreByUri.entrySet()) {
                if (e.getValue() > 0) {
                    seedUris.add(e.getKey());
                }
            }
        }
        // 3.5 种子按得分降序、URI 升序排序（得分相同按插入/URI 稳定排序）
        seedUris.sort(Comparator
                .comparingInt((String u) -> scoreByUri.getOrDefault(u, 0)).reversed()
                .thenComparing(Comparator.naturalOrder()));

        // 4) 组装结果节点：先加入种子，再沿实例关系边做最多 2 跳扩展（带回相邻实例作为回答证据）
        LinkedHashMap<String, Map<String, Object>> resultNodes = new LinkedHashMap<>();
        for (String uri : seedUris) {
            if (resultNodes.size() >= limit) {
                break;
            }
            Map<String, Object> node = nodeByUri.get(uri);
            if (node != null) {
                resultNodes.put(uri, presentNode(node, true, 0, identityByUri.getOrDefault(uri, 0) > 0));
            }
        }
        // 4.1 建立邻接表（无向遍历：既支持 设备→告警，也支持 工单→设备 的反向查询）
        Map<String, List<Map<String, Object>>> adjacency = new HashMap<>();
        for (Map<String, Object> edge : allEdges) {
            String source = String.valueOf(edge.get("source"));
            String target = String.valueOf(edge.get("target"));
            adjacency.computeIfAbsent(source, k -> new ArrayList<>()).add(edge);
            adjacency.computeIfAbsent(target, k -> new ArrayList<>()).add(edge);
        }
        List<String> frontier = new ArrayList<>(resultNodes.keySet());
        for (int depth = 1; depth <= 2 && !frontier.isEmpty() && resultNodes.size() < limit; depth++) {
            List<String> next = new ArrayList<>();
            for (String uri : frontier) {
                List<Map<String, Object>> incident = adjacency.get(uri);
                if (incident == null) {
                    continue;
                }
                for (Map<String, Object> edge : incident) {
                    String source = String.valueOf(edge.get("source"));
                    String target = String.valueOf(edge.get("target"));
                    String neighbor = source.equals(uri) ? target : source;
                    if (resultNodes.containsKey(neighbor) || !nodeByUri.containsKey(neighbor)) {
                        continue;
                    }
                    resultNodes.put(neighbor, presentNode(nodeByUri.get(neighbor), false, depth, false));
                    next.add(neighbor);
                    if (resultNodes.size() >= limit) {
                        break;
                    }
                }
                if (resultNodes.size() >= limit) {
                    break;
                }
            }
            frontier = next;
        }

        // 5) 收集两端都在结果节点集合内的边（附带两端标签，方便 LLM 直接阅读关系证据）
        List<Map<String, Object>> resultEdges = new ArrayList<>();
        int edgeLimit = Math.max(limit * 2, 10);
        Set<String> included = resultNodes.keySet();
        for (Map<String, Object> edge : allEdges) {
            if (resultEdges.size() >= edgeLimit) {
                break;
            }
            String source = String.valueOf(edge.get("source"));
            String target = String.valueOf(edge.get("target"));
            if (!included.contains(source) || !included.contains(target)) {
                continue;
            }
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("source", source);
            e.put("target", target);
            e.put("sourceLabel", labelOf(nodeByUri.get(source)));
            e.put("targetLabel", labelOf(nodeByUri.get(target)));
            e.put("relationKey", edge.get("relationKey"));
            e.put("label", edge.get("label"));
            resultEdges.add(e);
        }

        result.put("nodes", new ArrayList<>(resultNodes.values()));
        result.put("edges", resultEdges);
        return result;
    }

    /**
     * 计算问题中提到的对象类型编码集合：按名称/编码原样出现在问题中，或长度 ≥3 的检索词命中名称/编码/描述判定。
     */
    private Set<String> mentionedTypeCodes(String tenant, String lowerQuestion, List<String> terms) {
        Set<String> mentioned = new LinkedHashSet<>();
        // 查询全部对象类型（该表规模很小，直接全量读取后内存判断，避免动态拼接 SQL）
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT code, name, description FROM ont_object_type ORDER BY id");
        for (Map<String, Object> row : rows) {
            String code = String.valueOf(row.get("code"));
            String name = row.get("name") == null ? "" : String.valueOf(row.get("name"));
            String desc = row.get("description") == null ? "" : String.valueOf(row.get("description"));
            if (mentionsType(lowerQuestion, terms, code, name, desc)) {
                mentioned.add(code);
            }
        }
        return mentioned;
    }

    /**
     * 提取节点用于匹配的文本值：label、localId、nodeTypeName 以及各属性值（去空去重）。
     */
    private List<String> nodeValues(Map<String, Object> node) {
        List<String> values = new ArrayList<>();
        addIfNotBlank(values, node.get("label"));
        addIfNotBlank(values, node.get("localId"));
        Object propsObj = node.get("props");
        if (propsObj instanceof Map<?, ?> props) {
            for (Object v : props.values()) {
                addIfNotBlank(values, v);
            }
        }
        return values;
    }

    /** 将非空字符串值加入列表（去首尾空白）。 */
    private void addIfNotBlank(List<String> values, Object raw) {
        if (raw == null) {
            return;
        }
        String text = String.valueOf(raw).trim();
        if (!text.isEmpty()) {
            values.add(text);
        }
    }

    /** 取节点展示标签：优先 label，其次 localId，最后 URI；节点为空时返回空字符串。 */
    private String labelOf(Map<String, Object> node) {
        if (node == null) {
            return "";
        }
        Object label = node.get("label");
        if (label != null && !String.valueOf(label).isBlank()) {
            return String.valueOf(label);
        }
        Object localId = node.get("localId");
        if (localId != null && !String.valueOf(localId).isBlank()) {
            return String.valueOf(localId);
        }
        Object id = node.get("id");
        return id == null ? "" : String.valueOf(id);
    }

    /**
     * 把 ABox 节点转换为接口输出结构，补充 matched（是否直接命中）、depth（距离种子的跳数）与
     * identityMatched（是否由实例编号/名称直接命中）标记。
     */
    private Map<String, Object> presentNode(Map<String, Object> node, boolean matched, int depth,
                                            boolean identityMatched) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("nodeUri", node.get("id"));
        out.put("localId", node.get("localId"));
        out.put("nodeType", node.get("type"));
        out.put("nodeTypeName", node.get("typeName"));
        out.put("label", labelOf(node));
        Object propsObj = node.get("props");
        out.put("props", propsObj instanceof Map<?, ?> props ? new LinkedHashMap<>(JsonUtil.asMap(props)) : new LinkedHashMap<>());
        out.put("matched", matched);
        out.put("identityMatched", identityMatched);
        out.put("depth", depth);
        return out;
    }

    /**
     * 组装单个对象类型元数据：与旧接口一致，补充属性、关系、启用规则，供 LLM 了解本体模型结构。
     */
    private Map<String, Object> buildTypeMeta(Map<String, Object> row) {
        long id = ((Number) row.get("id")).longValue();
        String code = String.valueOf(row.get("code"));
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("code", code);
        item.put("name", row.get("name"));
        item.put("parent", row.get("parent"));
        item.put("description", row.get("description"));
        item.put("attributes", jdbc.queryForList(
                "SELECT attr_key, name, base_type, required_flag, rule_expr, description FROM ont_attribute WHERE object_type_id = ? ORDER BY sort_order, id",
                id));
        item.put("relations", jdbc.queryForList(
                "SELECT relation_key, name, subject_type, object_type, cardinality, description FROM ont_relation WHERE subject_type = ? OR object_type = ? ORDER BY id LIMIT 15",
                code, code));
        item.put("rules", jdbc.queryForList(
                "SELECT name, rule_type, expression, level, fail_msg, description FROM ont_rule WHERE enabled = 1 AND (domain_type = ? OR domain_type = '' OR domain_type IS NULL) ORDER BY id LIMIT 15",
                code));
        return item;
    }
}
