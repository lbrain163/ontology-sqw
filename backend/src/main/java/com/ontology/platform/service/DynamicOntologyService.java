package com.ontology.platform.service;

import com.ontology.platform.common.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 动态本体检索服务：按用户问题（自然语言）与 TBox 约束动态匹配本体对象、实例属性与实例关系。
 *
 * <p>背景：原有 {@code /api/internal/ontology/query} 仅用整句 LIKE 匹配 {@code graph_node_meta}，
 * 并且 related 模式的对象类型固定为项目/站点/设备/备电设备。为了让“新建自定义本体 → 工作流编排 →
 * 智能体对话”能够真正检出任意自建本体，本服务提供与具体业务对象解耦的通用检索能力。</p>
 *
 * <p>增强后的检索流程（TBox 驱动，全部来自当前租户/平台的本体模型配置，不写死对象类型）：</p>
 * <ol>
 *   <li><strong>读取 TBox 快照</strong>：一次性加载 {@code ont_object_type}（对象类型及父子继承）、
 *       {@code ont_attribute}（属性定义）、{@code ont_relation}（关系定义、方向、是否可逆）、
 *       {@code ont_rule}（启用规则），后续匹配全部以这份快照为准，避免逐类型重复查库；</li>
 *   <li><strong>继承树展开</strong>：解析显式勾选的对象类型与问题中提到的对象类型，沿父子关系展开所有子孙类型，
 *       因此选择父类型（如“设备”）可以检索到所有子类型实例（如“光伏站点/储能柜/充电桩”）；
 *       同时属性匹配会把父类型的属性定义继承给子类型；</li>
 *   <li><strong>提取检索词</strong>：从问题中提取 ASCII 编号（如 {@code ESS-02}、{@code WO-1001}）与中文片段
 *       切分出的 2~4 字 n-gram，并剔除“请问/查询/哪些/对应”等疑问停用词；</li>
 *   <li><strong>按 {@code ont_attribute} 匹配属性</strong>：读取租户 ABox 实例图后，节点标签、编号与
 *       属于该类型（含父类型继承）的属性定义值参与身份/关键词打分；未在 TBox 定义的属性不参与匹配，
 *       防止脏数据或内部字段被自然语言误命中；若该类型尚未配置任何属性定义，则回退为兼容模式（全部属性参与）；</li>
 *   <li><strong>种子选择</strong>：身份命中（编号/名称/属性值原样出现在问题中）优先，其次按问题中提到的对象类型
 *       （含继承展开）兜底，最后按检索词得分兜底；显式勾选类型时种子限定在勾选类型及其子类型范围内；</li>
 *   <li><strong>按 {@code ont_relation} 约束关系扩展</strong>：实例关系边必须满足
 *       “关系键存在于 TBox + 源实例类型是关系 subject_type 的子类型 + 目标实例类型是 object_type 的子类型”，
 *       只有关系定义为可逆（{@code reversible=1}）时才允许沿反向（目标→源）扩展；
 *       不合法或未知的关系边既不参与扩展，也不会出现在结果边中；</li>
 *   <li><strong>简单规则推导与校验</strong>：对启用规则做保守求值，支持
 *       {@code A.attr <-> B.attr}（通过关系相连的实例属性缺失时从对方推导，输出 {@code derivedProps}）、
 *       {@code A.attr in {枚举值}}、{@code A.attr != null} / 数值比较、{@code A.关系计数 >= n}
 *       （{@code Site.hasDevice >= 1} 这类表达式在属性未定义且配置了 range_type 时按关联实例数计算）；
 *       校验失败写入 {@code ruleWarnings}/{@code ruleChecks}，不直接丢弃实例；无法识别的表达式跳过；</li>
 *   <li><strong>组装对象元数据</strong>：返回对象类型属性、关系与规则，范围为显式勾选类型（含展开子类）或
 *       问题命中的对象类型（再并入命中实例实际所属类型），使新建的自定义本体无需硬编码即可被工作流引用。</li>
 * </ol>
 *
 * <p>兼容性：请求/响应字段保持与旧版 {@code /api/internal/ontology/query} 一致
 * （objectType、selectedObjectTypes、keyword、objectTypes、nodes、count），
 * 新增 {@code edges}、{@code matchedTerms}、以及节点级 {@code derivedProps}/{@code ruleChecks}/{@code ruleWarnings}。</p>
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
    /** 规则表达式：{@code A.attr <-> B.attr} 双向属性一致性/推导规则。 */
    private static final Pattern RULE_EQUIV = Pattern.compile(
            "^\\s*([\\w\\u4e00-\\u9fff]+)\\.([\\w\\u4e00-\\u9fff]+)\\s*<->\\s*([\\w\\u4e00-\\u9fff]+)\\.([\\w\\u4e00-\\u9fff]+)\\s*$");
    /** 规则表达式：{@code A.attr in {v1,v2}} 枚举约束规则。 */
    private static final Pattern RULE_IN = Pattern.compile(
            "^\\s*([\\w\\u4e00-\\u9fff]+)\\.([\\w\\u4e00-\\u9fff]+)\\s+in\\s+\\{(.*)}\\s*$",
            Pattern.CASE_INSENSITIVE);
    /** 规则表达式：{@code A.attr >= v} / {@code A.attr != null} 比较或非空约束规则。 */
    private static final Pattern RULE_COMPARE = Pattern.compile(
            "^\\s*([\\w\\u4e00-\\u9fff]+)\\.([\\w\\u4e00-\\u9fff]+)\\s*(>=|<=|!=|==|=|>|<)\\s*(.+?)\\s*$");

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
     *               keyword（问题/关键词，通常为渲染后的 {{question}}）、limit（1~500，默认 200）
     * @return 统一结果 Map：objectType、selectedObjectTypes、keyword、matchedTerms、
     *         objectTypes（元数据）、nodes（实例+属性）、edges（实例关系）、count
     */
    public Map<String, Object> query(String tenant, Map<String, Object> body) {
        // 0. 一次性加载 TBox 快照（对象类型/继承、属性定义、关系定义、启用规则）。
        //    本次查询内所有匹配与推导都使用同一份元数据，保证行为一致并避免逐类型重复查库。
        Tbox tbox = loadTbox();

        // 1. 解析请求参数（保持与旧接口完全兼容）
        String objectType = JsonUtil.str(body, "objectType").trim();
        String keyword = JsonUtil.str(body, "keyword").trim();
        // limit 限制在 [1, 500] 区间，默认 200：与 AI 侧实例明细注入上限保持一致，
        // 用户要求“全部展示”时能一次性返回所选范围内的全部实例明细（200 个能源管家设备即可完整给出）
        int limit = Math.min(Math.max(JsonUtil.intVal(body, "limit", 200), 1), 500);
        // 解析对象类型编码列表：支持 objectTypes 数组 / 逗号字符串，兼容旧参数 objectType
        List<String> typeCodes = parseTypes(body.get("objectTypes"));
        // explicitTypes=true 表示调用方显式勾选了本体对象类型（工作流“本体匹配”节点）
        boolean explicitTypes = !typeCodes.isEmpty();
        if (!explicitTypes && !objectType.isEmpty()) {
            // 旧语义：单对象类型参数，走 code 精确或 name 模糊
            typeCodes.add(objectType);
        }
        // 1.1 按继承树展开勾选类型：勾选父类型时，其所有子孙类型都纳入检索与元数据范围
        List<String> expandedTypes = expandWithDescendants(typeCodes, tbox);
        String lowerQuestion = keyword.toLowerCase(Locale.ROOT);

        // 2. 提取检索词（问题为空时不检索实例，仅按类型条件返回元数据，保持旧行为）
        List<String> terms = keyword.isEmpty() ? List.of() : extractTerms(keyword);

        // 3. 动态检索实例与关系（属性匹配、类型继承、关系合法性、规则推导均在该方法内完成）
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        List<Map<String, Object>> scopeCounts = new ArrayList<>();
        int instanceTotal = 0;
        if (!keyword.isEmpty()) {
            // typeCodes 为显式勾选的对象类型（用于统计各类型全量实例数），expandedTypes 为继承展开后的检索范围
            Map<String, Object> graphResult = retrieveInstances(
                    tenant, keyword, lowerQuestion, terms, typeCodes, expandedTypes, limit, tbox);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> nodeList = (List<Map<String, Object>>) graphResult.get("nodes");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> edgeList = (List<Map<String, Object>>) graphResult.get("edges");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> countList = (List<Map<String, Object>>) graphResult.get("scopeCounts");
            nodes = nodeList == null ? new ArrayList<>() : nodeList;
            edges = edgeList == null ? new ArrayList<>() : edgeList;
            scopeCounts = countList == null ? new ArrayList<>() : countList;
            Object totalRaw = graphResult.get("instanceTotal");
            instanceTotal = totalRaw instanceof Number number ? number.intValue() : 0;
        }

        // 4. 选出需要返回元数据的对象类型：显式勾选的类型（含展开子类），或问题命中的类型 + 命中实例所属类型
        Set<String> nodeTypeCodes = new LinkedHashSet<>();
        for (Map<String, Object> node : nodes) {
            Object nt = node.get("nodeType");
            if (nt != null && !String.valueOf(nt).isBlank()) {
                nodeTypeCodes.add(String.valueOf(nt));
            }
        }
        List<Map<String, Object>> objectTypes = new ArrayList<>();
        Set<String> selectedSet = new LinkedHashSet<>(expandedTypes);
        for (Map<String, Object> row : tbox.typeRows) {
            String code = String.valueOf(row.get("code"));
            String name = row.get("name") == null ? "" : String.valueOf(row.get("name"));
            String desc = row.get("description") == null ? "" : String.valueOf(row.get("description"));
            boolean keep;
            if (explicitTypes) {
                // 显式勾选：按 code 筛选（含继承展开的子类型），保证勾选对象及其特化对象的完整模型信息返回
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
            objectTypes.add(buildTypeMeta(row, tbox));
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
        result.put("scopeCounts", scopeCounts);
        result.put("instanceTotal", instanceTotal);
        result.put("count", objectTypes.size() + nodes.size());
        return result;
    }

    // ==================== TBox 快照与继承/属性/关系解析 ====================

    /**
     * TBox 快照：一次查询内缓存对象类型、继承关系、属性定义、关系定义与启用规则。
     * <p>字段初始化均为空集合，保证表为空或查询返回 null 时也不会触发空指针。</p>
     */
    private static final class Tbox {
        /** 全部对象类型行（ont_object_type，按 id 升序）。 */
        private List<Map<String, Object>> typeRows = List.of();
        /** 全部属性定义行（ont_attribute，按 id 升序）。 */
        private List<Map<String, Object>> attributeRows = List.of();
        /** 全部关系定义行（ont_relation，按 id 升序）。 */
        private List<Map<String, Object>> relationRows = List.of();
        /** 启用的规则行（ont_rule enabled=1，按 id 升序）。 */
        private List<Map<String, Object>> ruleRows = List.of();
        /** code -> 对象类型行，用于快速解析类型。 */
        private final Map<String, Map<String, Object>> typeByCode = new LinkedHashMap<>();
        /** 类型编码 -> 该类型直接定义的属性列表（不含父类型继承）。 */
        private final Map<String, List<Map<String, Object>>> attributesByType = new LinkedHashMap<>();
        /** relation_key -> 关系定义行。 */
        private final Map<String, Map<String, Object>> relationByKey = new LinkedHashMap<>();
        /** 子类型编码 -> 父类型编码（仅当 parent 能匹配到真实对象类型时建立）。 */
        private final Map<String, String> parentByCode = new HashMap<>();
    }

    /**
     * 加载 TBox 快照：读取对象类型、属性、关系、启用规则，并建立继承映射与关系索引。
     * <p>读取失败由上层统一降级处理；这里对 null 结果做空集合兜底，避免模拟测试或空表报错。</p>
     *
     * @return TBox 快照
     */
    private Tbox loadTbox() {
        Tbox tbox = new Tbox();
        // 1. 读取四张本体模型表（表规模很小，全量读取后在内存建立索引；不拼接动态 SQL）
        tbox.typeRows = safeRows(jdbc.queryForList("SELECT * FROM ont_object_type ORDER BY id"));
        tbox.attributeRows = safeRows(jdbc.queryForList("SELECT * FROM ont_attribute ORDER BY id"));
        tbox.relationRows = safeRows(jdbc.queryForList("SELECT * FROM ont_relation ORDER BY id"));
        tbox.ruleRows = safeRows(jdbc.queryForList("SELECT * FROM ont_rule WHERE enabled = 1 ORDER BY id"));

        // 2. 建立 id -> code 映射与 code -> 类型行索引
        Map<Long, String> codeById = new HashMap<>();
        for (Map<String, Object> row : tbox.typeRows) {
            String code = value(row, "code");
            if (code.isEmpty()) {
                continue;
            }
            tbox.typeByCode.put(code, row);
            long id = longValue(row.get("id"));
            if (id > 0) {
                codeById.put(id, code);
            }
        }
        // 3. 属性按所属对象类型归组：attribute.object_type_id 对应 ont_object_type.id
        for (Map<String, Object> row : tbox.attributeRows) {
            long typeId = longValue(row.get("object_type_id"));
            String typeCode = codeById.get(typeId);
            if (typeCode == null) {
                continue;
            }
            tbox.attributesByType.computeIfAbsent(typeCode, k -> new ArrayList<>()).add(row);
        }
        // 4. 关系按 relation_key 建索引，便于校验实例边是否合法及获取关系中文名/可逆性
        for (Map<String, Object> row : tbox.relationRows) {
            String key = value(row, "relation_key");
            if (!key.isEmpty()) {
                tbox.relationByKey.put(key, row);
            }
        }
        // 5. 建立继承映射：parent 字段可能是父类型 code（如 Device），也可能是父类型中文名（如 设备）
        for (Map<String, Object> row : tbox.typeRows) {
            String code = value(row, "code");
            String parentRaw = value(row, "parent");
            if (code.isEmpty() || parentRaw.isEmpty()) {
                continue;
            }
            String parentCode = resolveTypeCode(parentRaw, tbox);
            if (parentCode != null && !parentCode.equals(code)) {
                tbox.parentByCode.put(code, parentCode);
            }
        }
        return tbox;
    }

    /**
     * 将查询结果强制转换为行列表：null 转空列表，非列表类型按空处理。
     */
    private List<Map<String, Object>> safeRows(List<Map<String, Object>> rows) {
        return rows == null ? List.of() : rows;
    }

    /** 读取行中的字符串值（null 转空串并去首尾空白）。 */
    private String value(Map<String, Object> row, String key) {
        if (row == null) {
            return "";
        }
        Object raw = row.get(key);
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    /** 将任意数值对象安全转为 long，非法值返回 0。 */
    private long longValue(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (Exception exc) {
            return 0L;
        }
    }

    /**
     * 解析类型引用：支持按 code（忽略大小写）或按中文名称精确匹配，未找到返回 null。
     */
    private String resolveTypeCode(String raw, Tbox tbox) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        // 1. code 精确匹配（忽略大小写）
        for (String code : tbox.typeByCode.keySet()) {
            if (code.equalsIgnoreCase(text)) {
                return code;
            }
        }
        // 2. 中文名称精确匹配
        for (Map.Entry<String, Map<String, Object>> entry : tbox.typeByCode.entrySet()) {
            if (value(entry.getValue(), "name").equals(text)) {
                return entry.getKey();
            }
        }
        return null;
    }

    /**
     * 展开类型集合：输入类型（code/名称）解析后，并入其所有子孙类型。
     * 例如勾选 Device，会纳入 PvStation/StorageCabinet/ChargePile 等子类型；
     * 无法解析的原始值原样保留，保持与旧行为兼容（例如未定义类型名不会误伤过滤）。
     */
    private List<String> expandWithDescendants(List<String> rawTypes, Tbox tbox) {
        LinkedHashSet<String> scope = new LinkedHashSet<>();
        for (String raw : rawTypes) {
            String text = raw == null ? "" : raw.trim();
            if (text.isEmpty()) {
                continue;
            }
            String resolved = resolveTypeCode(text, tbox);
            scope.add(resolved == null ? text : resolved);
        }
        if (scope.isEmpty()) {
            return new ArrayList<>();
        }
        // 遍历全部对象类型，凡是祖先链命中任一勾选类型的都加入范围（即子孙类型展开）
        for (String code : tbox.typeByCode.keySet()) {
            for (String root : new ArrayList<>(scope)) {
                if (isSubtypeOf(code, root, tbox)) {
                    scope.add(code);
                    break;
                }
            }
        }
        return new ArrayList<>(scope);
    }

    /**
     * 判断 typeCode 是否为 target 的子类型（含相等）。
     * <p>target 可以是 code 或中文名称；沿 parentByCode 向上追溯，带 visited 防护避免脏数据成环。</p>
     */
    private boolean isSubtypeOf(String typeCode, String target, Tbox tbox) {
        String targetCode = resolveTypeCode(target, tbox);
        String targetNorm = targetCode == null ? (target == null ? "" : target.trim()) : targetCode;
        String currentCode = resolveTypeCode(typeCode, tbox);
        String current = currentCode == null ? (typeCode == null ? "" : typeCode.trim()) : currentCode;
        if (current.isEmpty() || targetNorm.isEmpty()) {
            return false;
        }
        if (current.equalsIgnoreCase(targetNorm)) {
            return true;
        }
        Set<String> visited = new HashSet<>();
        while (current != null && !current.isEmpty() && visited.add(current)) {
            String parent = tbox.parentByCode.get(current);
            if (parent == null) {
                return false;
            }
            if (parent.equalsIgnoreCase(targetNorm)) {
                return true;
            }
            current = parent;
        }
        return false;
    }

    /**
     * 获取某对象类型可用的属性定义键集合：包含自身及所有祖先类型的属性定义。
     *
     * @return 属性 key 小写集合；若整条继承链都没有属性定义，返回空集合（调用方回退为全部属性参与匹配）
     */
    private Set<String> allowedAttributeKeys(String typeCode, Tbox tbox) {
        Set<String> keys = new LinkedHashSet<>();
        String currentCode = resolveTypeCode(typeCode, tbox);
        String current = currentCode == null ? typeCode : currentCode;
        Set<String> visited = new HashSet<>();
        while (current != null && !current.isEmpty() && visited.add(current)) {
            List<Map<String, Object>> attrs = tbox.attributesByType.get(current);
            if (attrs != null) {
                for (Map<String, Object> attr : attrs) {
                    String key = value(attr, "attr_key");
                    if (!key.isEmpty()) {
                        keys.add(key.toLowerCase(Locale.ROOT));
                    }
                }
            }
            current = tbox.parentByCode.get(current);
        }
        return keys;
    }

    /**
     * 在对象类型（含继承）的属性定义中，把规则里的属性 token 解析为真实 attr_key。
     * 支持直接写 attr_key、中文属性名或大小写不同的 key；未定义时返回原始 token。
     */
    private String resolveAttributeKey(String typeCode, String attrToken, Tbox tbox) {
        String token = attrToken == null ? "" : attrToken.trim();
        if (token.isEmpty()) {
            return token;
        }
        String currentCode = resolveTypeCode(typeCode, tbox);
        String current = currentCode == null ? typeCode : currentCode;
        Set<String> visited = new HashSet<>();
        while (current != null && !current.isEmpty() && visited.add(current)) {
            List<Map<String, Object>> attrs = tbox.attributesByType.get(current);
            if (attrs != null) {
                for (Map<String, Object> attr : attrs) {
                    String key = value(attr, "attr_key");
                    String name = value(attr, "name");
                    if (key.equalsIgnoreCase(token) || name.equals(token)) {
                        return key;
                    }
                }
            }
            current = tbox.parentByCode.get(current);
        }
        return token;
    }

    // ==================== 请求参数与分词 ====================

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

    // ==================== 实例检索（TBox 约束） ====================

    /**
     * 动态检索实例：问题分词匹配（受 TBox 属性定义约束）+ 继承类型兜底 + TBox 合法关系扩展 + 简单规则推导。
     *
     * @param tenant          租户标识
     * @param keyword         原始关键词/问题
     * @param lowerQuestion   小写问题文本
     * @param terms           提取出的检索词
     * @param explicitTypes   显式勾选的对象类型（用于统计各类型实例总数，空表示未勾选）
     * @param selectedScope   显式勾选的对象类型及其子类型（空表示全部）
     * @param limit           返回实例总数上限
     * @param tbox            TBox 快照
     * @return nodes（带 matched/depth 的实例列表）、edges（两端都在结果内且通过 TBox 校验的关系列表）、
     *         scopeCounts（勾选对象类型的全量实例统计）与 instanceTotal（所选范围全量实例总数）
     */
    private Map<String, Object> retrieveInstances(String tenant, String keyword, String lowerQuestion,
                                                  List<String> terms, List<String> explicitTypes,
                                                  List<String> selectedScope, int limit, Tbox tbox) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nodes", new ArrayList<Map<String, Object>>());
        result.put("edges", new ArrayList<Map<String, Object>>());
        result.put("scopeCounts", new ArrayList<Map<String, Object>>());
        result.put("instanceTotal", 0);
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

        // 1.1) 统计显式勾选对象类型的全量实例数（在 limit 截断前统计，保证“一共多少个”回答准确）
        //      每个勾选类型单独统计（含继承展开的子类型），instanceTotal 为所选范围去重后的实例总数。
        //      统计优先走 Fuseki 侧 SPARQL COUNT 聚合：实例图读取有单次 5000 条三元组上限，
        //      实例较多时末尾三元组会被截断，若基于已读取节点计数会少算（站点 120 个只统计出 95 个），
        //      因此数量统计与实例明细读取解耦，不依赖 allNodes。
        if (explicitTypes != null && !explicitTypes.isEmpty()) {
            List<Map<String, Object>> scopeCounts = new ArrayList<>();
            // counted=false 表示聚合统计不可用（类型名无法解析成真实 code，或 Fuseki 查询失败），需要回退
            boolean counted = true;
            for (String typeCode : explicitTypes) {
                List<String> typeScope = expandWithDescendants(List.of(typeCode), tbox);
                // 前置校验：类型范围里每个元素都必须能解析为 TBox 中真实存在的 code，
                // 否则拼出的类 URI 无法命中 ABox 数据（如历史配置里写的中文类型名）
                if (!allResolvable(typeScope, tbox)) {
                    counted = false;
                    break;
                }
                // 单个勾选类型的全量实例数（含其全部子孙类型），由图谱服务在 Fuseki 侧聚合
                Integer count = graphService.countInstances(tenant, typeScope);
                if (count == null) {
                    counted = false;
                    break;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("code", typeCode);
                row.put("name", typeNameOf(typeCode, tbox));
                row.put("count", count);
                scopeCounts.add(row);
            }
            // 所选范围去重后的实例总数：同样交给 Fuseki 聚合，避免多类型实例被重复计数
            Integer total = counted && allResolvable(selectedScope, tbox)
                    ? graphService.countInstances(tenant, selectedScope) : null;
            if (total != null) {
                result.put("scopeCounts", scopeCounts);
                result.put("instanceTotal", total);
            } else {
                // 回退：聚合统计不可用时，按已读取的实例明细计数（可能受三元组读取上限影响导致少算）
                log.warn("本体实例统计降级为节点明细计数：tenant={}, types={}", tenant, explicitTypes);
                List<Map<String, Object>> fallbackCounts = new ArrayList<>();
                for (String typeCode : explicitTypes) {
                    List<String> typeScope = expandWithDescendants(List.of(typeCode), tbox);
                    int count = 0;
                    for (Map<String, Object> node : allNodes) {
                        if (inTypeScope(node, typeScope, tbox)) {
                            count++;
                        }
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("code", typeCode);
                    row.put("name", typeNameOf(typeCode, tbox));
                    row.put("count", count);
                    fallbackCounts.add(row);
                }
                int fallbackTotal = 0;
                for (Map<String, Object> node : allNodes) {
                    if (inTypeScope(node, selectedScope, tbox)) {
                        fallbackTotal++;
                    }
                }
                result.put("scopeCounts", fallbackCounts);
                result.put("instanceTotal", fallbackTotal);
            }
        }

        // 2) 建立 URI -> 节点 索引，并按 TBox 属性定义计算每个节点的命中分
        Map<String, Map<String, Object>> nodeByUri = new LinkedHashMap<>();
        Map<String, Integer> scoreByUri = new HashMap<>();
        Map<String, Integer> identityByUri = new HashMap<>();
        for (Map<String, Object> node : allNodes) {
            String uri = String.valueOf(node.get("id"));
            nodeByUri.put(uri, node);
            int identityHits = 0;
            int termHits = 0;
            // 2.1 身份命中：label / localId / 该类型（含继承）已定义的属性值（长度 ≥2）原样出现在问题文本中
            List<String> values = nodeValues(node, tbox);
            for (String value : values) {
                String lowerValue = value.toLowerCase(Locale.ROOT);
                if (lowerValue.length() >= 2 && lowerQuestion.contains(lowerValue)) {
                    identityHits++;
                }
            }
            // 2.2 检索词命中：检索词出现在节点文本（仅允许的标签/编号/属性值）中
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
        // 3.1 身份命中的节点（label/编号/已定义属性值出现在问题中）
        for (Map.Entry<String, Integer> e : identityByUri.entrySet()) {
            if (e.getValue() > 0) {
                seedUris.add(e.getKey());
            }
        }
        // 3.2 若勾选了对象类型，身份种子只保留勾选范围（含继承子类型）内的实例；关系另一侧仍可通过合法扩展带回
        if (!selectedScope.isEmpty()) {
            List<String> scoped = new ArrayList<>();
            for (String uri : seedUris) {
                Map<String, Object> node = nodeByUri.get(uri);
                if (node != null && inTypeScope(node, selectedScope, tbox)) {
                    scoped.add(uri);
                }
            }
            seedUris = scoped;
        }
        // 3.3 没有身份命中时，按问题中提到的对象类型（继承树展开）兜底取该类型/子类型实例
        if (seedUris.isEmpty()) {
            Set<String> mentionedTypes = mentionedTypeCodes(lowerQuestion, terms, tbox);
            if (!mentionedTypes.isEmpty()) {
                // 提到父类型（如“设备”）时，把其子类型实例一起带回
                List<String> mentionedScope = expandWithDescendants(new ArrayList<>(mentionedTypes), tbox);
                for (Map<String, Object> node : allNodes) {
                    String uri = String.valueOf(node.get("id"));
                    if (!inTypeScope(node, mentionedScope, tbox)) {
                        continue;
                    }
                    // 勾选了对象类型时，类型兜底同样限定在勾选范围（含子类型）内
                    if (!selectedScope.isEmpty() && !inTypeScope(node, selectedScope, tbox)) {
                        continue;
                    }
                    seedUris.add(uri);
                }
            }
        }
        // 3.4 仍无种子时，按检索词命中分兜底取前若干实例（如问题只给了编号片段“9001 对应的订单”）
        if (seedUris.isEmpty()) {
            for (Map.Entry<String, Integer> e : scoreByUri.entrySet()) {
                if (e.getValue() > 0) {
                    seedUris.add(e.getKey());
                }
            }
            // 3.4.1 如果显式勾选了类型，兜底种子也需限定在勾选范围内
            if (!selectedScope.isEmpty()) {
                List<String> scoped = new ArrayList<>();
                for (String uri : seedUris) {
                    Map<String, Object> node = nodeByUri.get(uri);
                    if (node != null && inTypeScope(node, selectedScope, tbox)) {
                        scoped.add(uri);
                    }
                }
                seedUris = scoped;
            }
        }
        // 3.4.2 显式勾选了对象类型且前面均未命中种子时，按勾选范围补全实例：
        //       用户不知道具体编码/名称，只问“有哪些设备/一共有多少个”时，也能返回所选对象范围的数据。
        //       未勾选对象类型时不触发该兜底，仍保持无关问题返回空结果的旧行为。
        if (seedUris.isEmpty() && !selectedScope.isEmpty()) {
            for (Map<String, Object> node : allNodes) {
                String uri = String.valueOf(node.get("id"));
                if (inTypeScope(node, selectedScope, tbox)) {
                    seedUris.add(uri);
                }
            }
        }
        // 3.5 种子按得分降序、URI 升序排序（得分相同按插入/URI 稳定排序）
        seedUris.sort(Comparator
                .comparingInt((String u) -> scoreByUri.getOrDefault(u, 0)).reversed()
                .thenComparing(Comparator.naturalOrder()));

        // 4) 建立经过 TBox 校验的实例边邻接表：
        //    边必须满足 关系键已在 ont_relation 定义 + 源实例类型兼容 subject_type + 目标实例类型兼容 object_type
        List<Map<String, Object>> validEdges = new ArrayList<>();
        Map<String, List<Map<String, Object>>> adjacency = new HashMap<>();
        for (Map<String, Object> edge : allEdges) {
            if (!isForwardEdgeValid(edge, nodeByUri, tbox)) {
                // 未知关系或类型不匹配的脏边直接忽略，不参与扩展也不进入结果证据
                continue;
            }
            validEdges.add(edge);
            String source = String.valueOf(edge.get("source"));
            String target = String.valueOf(edge.get("target"));
            adjacency.computeIfAbsent(source, k -> new ArrayList<>()).add(edge);
            adjacency.computeIfAbsent(target, k -> new ArrayList<>()).add(edge);
        }

        // 5) 组装结果节点：先加入种子，再沿合法关系边按可逆性做最多 2 跳扩展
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
                    // 反向（目标实例 -> 源实例）扩展要求关系在 TBox 中标记为可逆
                    if (!canTraverse(edge, uri, neighbor, tbox)) {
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

        // 6) 按勾选类型轮询补全实例明细：
        //    身份命中或类型兜底只覆盖少数类型时（例如问句里的“设备”只命中 9 个种子设备），
        //    其余已勾选类型（如能源管家设备 200 个）原本一条明细都拿不到，模型只能回答“仅有统计、未提供逐个实例”。
        //    这里在不超出 limit 的前提下，按类型轮流补入实例，保证每种勾选类型都有明细样本，且不会让单一类型占满额度。
        if (!selectedScope.isEmpty() && resultNodes.size() < limit) {
            // 6.1 按类型分组：只收集已勾选范围内、且尚未进入结果的实例，保持 allNodes 的稳定顺序保证结果可复现
            Map<String, List<String>> pendingByType = new LinkedHashMap<>();
            for (Map<String, Object> node : allNodes) {
                String uri = String.valueOf(node.get("id"));
                if (resultNodes.containsKey(uri) || !inTypeScope(node, selectedScope, tbox)) {
                    continue;
                }
                String type = String.valueOf(node.get("type"));
                pendingByType.computeIfAbsent(type, key -> new ArrayList<>()).add(uri);
            }
            // 6.2 轮询各类型逐条补入：每轮每个类型最多补 1 条，直到结果达到 limit 或没有可补实例
            boolean appended = true;
            while (appended && resultNodes.size() < limit) {
                appended = false;
                for (List<String> pendingUris : pendingByType.values()) {
                    if (pendingUris.isEmpty()) {
                        continue;
                    }
                    if (resultNodes.size() >= limit) {
                        break;
                    }
                    String uri = pendingUris.remove(0);
                    Map<String, Object> node = nodeByUri.get(uri);
                    if (node != null) {
                        // 补全实例不是问句直接命中的种子，因此 matched=false、identityMatched=false
                        resultNodes.put(uri, presentNode(node, false, 0, false));
                        appended = true;
                    }
                }
            }
        }

        // 7) 收集两端都在结果节点集合内的合法边（关系名称优先取 TBox 定义，保证与模型一致）
        List<Map<String, Object>> resultEdges = new ArrayList<>();
        int edgeLimit = Math.max(limit * 2, 10);
        Set<String> included = resultNodes.keySet();
        for (Map<String, Object> edge : validEdges) {
            if (resultEdges.size() >= edgeLimit) {
                break;
            }
            String source = String.valueOf(edge.get("source"));
            String target = String.valueOf(edge.get("target"));
            if (!included.contains(source) || !included.contains(target)) {
                continue;
            }
            String key = String.valueOf(edge.get("relationKey"));
            Map<String, Object> rel = tbox.relationByKey.get(key);
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("source", source);
            e.put("target", target);
            e.put("sourceLabel", labelOf(nodeByUri.get(source)));
            e.put("targetLabel", labelOf(nodeByUri.get(target)));
            e.put("relationKey", edge.get("relationKey"));
            // 关系中文名以 TBox 为准，缺失时回退边自带 label/relationKey
            String relName = value(rel, "name");
            e.put("label", relName.isEmpty() ? edge.get("label") : relName);
            if (rel != null) {
                String reverseName = value(rel, "reverse_name");
                if (!reverseName.isEmpty()) {
                    e.put("reverseLabel", reverseName);
                }
                e.put("reversible", JsonUtil.bool(rel, "reversible", true));
                e.put("cardinality", value(rel, "cardinality"));
            }
            resultEdges.add(e);
        }

        // 8) 简单规则推导与校验：推导属性写入节点 derivedProps，约束不满足写入 ruleWarnings
        applyRules(resultNodes, resultEdges, tbox);

        result.put("nodes", new ArrayList<>(resultNodes.values()));
        result.put("edges", resultEdges);
        return result;
    }

    /**
     * 查询对象类型编码对应的中文名称，用于实例统计结果展示；找不到时回退为类型编码。
     */
    private String typeNameOf(String code, Tbox tbox) {
        for (Map<String, Object> row : tbox.typeRows) {
            if (code != null && code.equals(value(row, "code"))) {
                String name = value(row, "name");
                return name.isEmpty() ? code : name;
            }
        }
        return code == null ? "" : code;
    }

    /**
     * 判断类型范围里的每个元素都能解析为 TBox 中真实存在的对象类型编码。
     *
     * <p>用于 SPARQL 聚合统计前的前置校验：只有能映射到类 URI（{@code urn:ontology:class:{code}}）的类型
     * 才能被准确计数；无法解析的类型名（例如历史配置里直接写的中文名称）会返回 false，
     * 由调用方回退为按实例明细计数，避免统计结果凭空变成 0。</p>
     *
     * @param scope 待校验的类型范围（code 或可解析的中文名称）
     * @param tbox  TBox 快照
     * @return 全部可解析返回 true；范围为空或存在无法解析的元素返回 false
     */
    private boolean allResolvable(List<String> scope, Tbox tbox) {
        if (scope == null || scope.isEmpty()) {
            return false;
        }
        for (String code : scope) {
            if (code == null || code.isBlank() || resolveTypeCode(code, tbox) == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * 判断节点是否属于给定类型范围（范围元素可能是类型 code、中文名或其子类型）。
     */
    private boolean inTypeScope(Map<String, Object> node, List<String> scope, Tbox tbox) {
        if (scope == null || scope.isEmpty()) {
            return true;
        }
        String type = value(node, "type");
        String typeName = value(node, "typeName");
        for (String allowed : scope) {
            if (allowed == null || allowed.isBlank()) {
                continue;
            }
            if (allowed.equalsIgnoreCase(type) || allowed.equals(typeName)) {
                return true;
            }
            // 范围元素可能是父类型且 scope 未提前展开（如兜底调用场景），用继承判断补齐
            String resolved = resolveTypeCode(allowed, tbox);
            if (resolved != null && isSubtypeOf(type, resolved, tbox)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 计算问题中提到的对象类型编码集合：按名称/编码原样出现在问题中，或长度 ≥3 的检索词命中名称/编码/描述判定。
     */
    private Set<String> mentionedTypeCodes(String lowerQuestion, List<String> terms, Tbox tbox) {
        Set<String> mentioned = new LinkedHashSet<>();
        for (Map<String, Object> row : tbox.typeRows) {
            String code = value(row, "code");
            String name = value(row, "name");
            String desc = value(row, "description");
            if (!code.isEmpty() && mentionsType(lowerQuestion, terms, code, name, desc)) {
                mentioned.add(code);
            }
        }
        return mentioned;
    }

    /**
     * 判断一条实例边按 TBox 是否合法（正向：源类型兼容 subject_type，目标类型兼容 object_type）。
     * <p>关系键必须存在于 TBox；节点缺少类型信息时仅校验关系键存在，避免旧实例数据被完全丢弃。</p>
     */
    private boolean isForwardEdgeValid(Map<String, Object> edge, Map<String, Map<String, Object>> nodeByUri, Tbox tbox) {
        String key = value(edge, "relationKey");
        if (key.isEmpty()) {
            return false;
        }
        Map<String, Object> rel = tbox.relationByKey.get(key);
        if (rel == null) {
            return false;
        }
        String source = String.valueOf(edge.get("source"));
        String target = String.valueOf(edge.get("target"));
        String sourceType = value(nodeByUri.get(source), "type");
        String targetType = value(nodeByUri.get(target), "type");
        // 类型缺失时无法判断约束，仅放行关系键合法的边；有类型时必须满足 subject/object 继承兼容
        if (!sourceType.isEmpty() && !typeCompatible(sourceType, value(rel, "subject_type"), tbox)) {
            return false;
        }
        if (!targetType.isEmpty() && !typeCompatible(targetType, value(rel, "object_type"), tbox)) {
            return false;
        }
        return true;
    }

    /**
     * 类型兼容判断：actual 必须是 expected 的相同类型或子类型；expected 为空或无法解析时宽松放行。
     */
    private boolean typeCompatible(String actual, String expected, Tbox tbox) {
        if (expected == null || expected.isBlank() || actual == null || actual.isBlank()) {
            return true;
        }
        return isSubtypeOf(actual, expected, tbox);
    }

    /**
     * 判断当前 BFS 是否可以从 fromUri 沿该边走到 toUri：
     * 正向（源→目标）始终允许；反向（目标→源）仅在关系 reversible=1 时允许。
     */
    private boolean canTraverse(Map<String, Object> edge, String fromUri, String toUri, Tbox tbox) {
        String source = String.valueOf(edge.get("source"));
        String target = String.valueOf(edge.get("target"));
        if (fromUri.equals(source) && toUri.equals(target)) {
            return true;
        }
        if (fromUri.equals(target) && toUri.equals(source)) {
            Map<String, Object> rel = tbox.relationByKey.get(value(edge, "relationKey"));
            return rel != null && JsonUtil.bool(rel, "reversible", true);
        }
        return false;
    }

    /**
     * 提取节点用于匹配的文本值：label、localId 以及属于该类型（含继承）属性定义范围内的 props 值。
     * <p>若该类型整条继承链都没有属性定义，则回退为使用全部 props（兼容尚未配置属性定义的自定义本体）。</p>
     */
    private List<String> nodeValues(Map<String, Object> node, Tbox tbox) {
        List<String> values = new ArrayList<>();
        addIfNotBlank(values, node.get("label"));
        addIfNotBlank(values, node.get("localId"));
        Object propsObj = node.get("props");
        if (propsObj instanceof Map<?, ?> props) {
            // 按 TBox 的 ont_attribute 定义过滤属性：仅已定义属性参与自然语言匹配
            Set<String> allowedKeys = allowedAttributeKeys(value(node, "type"), tbox);
            boolean restrict = !allowedKeys.isEmpty();
            for (Map.Entry<?, ?> entry : props.entrySet()) {
                String key = entry.getKey() == null ? "" : String.valueOf(entry.getKey());
                if (restrict && !allowedKeys.contains(key.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                addIfNotBlank(values, entry.getValue());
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

    // ==================== 简单规则推导与校验 ====================

    /**
     * 对结果节点应用启用规则（保守实现，识别不了或无法判断的表达式跳过，不阻断检索）：
     * <ul>
     *   <li>{@code A.attr <-> B.attr}：A 实例缺失该属性时，沿结果内的合法关系找到兼容 B 类型的关联实例并复制属性值，
     *       写入节点 {@code derivedProps}；两边都有值但不一致时记录告警；</li>
     *   <li>{@code A.attr in {v1,v2}}：校验实例属性值是否在枚举集合内（属性缺失也视为不满足）；</li>
     *   <li>{@code A.attr != null}：校验属性非空；{@code >= <= > < = ==} 做数值比较，
     *       当属性未在 TBox 定义且规则配置了 range_type 时，按与 range_type 关联的实例数量比较（如 Site.hasDevice >= 1）；</li>
     *   <li>校验失败写入节点 {@code ruleWarnings} 与 {@code ruleChecks}，仅作为证据提示，不直接删除实例。</li>
     * </ul>
     */
    private void applyRules(Map<String, Map<String, Object>> resultNodes, List<Map<String, Object>> resultEdges, Tbox tbox) {
        if (resultNodes.isEmpty() || tbox.ruleRows.isEmpty()) {
            return;
        }
        for (Map<String, Object> rule : tbox.ruleRows) {
            String expression = value(rule, "expression");
            String domainRaw = value(rule, "domain_type");
            if (expression.isEmpty() || domainRaw.isEmpty()) {
                // 没有作用域或表达式的规则无法在实例上求值，跳过
                continue;
            }
            // 1. 解析表达式形态（顺序：等价推导 -> in 枚举 -> 比较/非空）
            Matcher equiv = RULE_EQUIV.matcher(expression);
            Matcher inMatcher = RULE_IN.matcher(expression);
            Matcher compare = RULE_COMPARE.matcher(expression);
            for (Map<String, Object> node : resultNodes.values()) {
                String nodeType = value(node, "nodeType");
                // 规则作用域支持继承：domain_type 为父类型时，子类型实例同样适用
                if (!isSubtypeOf(nodeType, domainRaw, tbox)) {
                    continue;
                }
                if (equiv.matches()) {
                    applyEquivRule(node, equiv, value(rule, "range_type"), resultNodes, resultEdges, tbox, rule);
                } else if (inMatcher.matches()) {
                    applyInRule(node, inMatcher, tbox, rule);
                } else if (compare.matches()) {
                    applyCompareRule(node, compare, value(rule, "range_type"), resultNodes, resultEdges, tbox, rule);
                }
                // 其他复杂表达式（如包含嵌套逻辑）当前不支持，静默跳过
            }
        }
    }

    /**
     * 处理 {@code A.attr <-> B.attr}：优先从关联实例推导缺失属性；两边值不一致记录告警。
     */
    private void applyEquivRule(Map<String, Object> node, Matcher matcher, String rangeRaw,
                                Map<String, Map<String, Object>> resultNodes, List<Map<String, Object>> resultEdges,
                                Tbox tbox, Map<String, Object> rule) {
        String leftToken = matcher.group(2);
        String rightToken = matcher.group(4);
        String nodeType = value(node, "nodeType");
        String leftKey = resolveAttributeKey(nodeType, leftToken, tbox);
        String leftValue = propValue(node, leftKey);
        // 1. 查找通过结果内合法关系相连、类型兼容 range_type、且右侧属性非空的关联实例
        Map<String, Object> neighbor = findLinkedNode(node, rangeRaw, rightToken, resultNodes, resultEdges, tbox);
        String neighborValue = neighbor == null ? "" : propValue(neighbor, resolveAttributeKey(value(neighbor, "nodeType"), rightToken, tbox));
        if (leftValue.isEmpty() && !neighborValue.isEmpty()) {
            // 2. 左侧属性缺失时，从关联实例推导到 derivedProps（不覆盖原始 props）
            Map<String, Object> derived = derivedProps(node);
            derived.put(leftKey, neighborValue);
            addRuleCheck(node, rule, true, "由关联实例推导 " + leftToken + "=" + neighborValue);
            return;
        }
        if (!leftValue.isEmpty() && !neighborValue.isEmpty() && !leftValue.equals(neighborValue)) {
            // 3. 两边都有值但不一致，记录告警（只提示，不改变实例数据）
            addRuleCheck(node, rule, false, "关联实例属性不一致：" + leftToken + "=" + leftValue
                    + "，" + rightToken + "=" + neighborValue);
        }
    }

    /** 在结果边中找到与当前节点相连、类型兼容 rangeRaw 且指定属性非空的第一个节点。 */
    private Map<String, Object> findLinkedNode(Map<String, Object> node, String rangeRaw, String attrToken,
                                               Map<String, Map<String, Object>> resultNodes,
                                               List<Map<String, Object>> resultEdges, Tbox tbox) {
        String uri = value(node, "nodeUri");
        for (Map<String, Object> edge : resultEdges) {
            String source = value(edge, "source");
            String target = value(edge, "target");
            String otherUri = source.equals(uri) ? target : (target.equals(uri) ? source : "");
            if (otherUri.isEmpty()) {
                continue;
            }
            Map<String, Object> other = resultNodes.get(otherUri);
            if (other == null) {
                continue;
            }
            if (!rangeRaw.isEmpty() && !isSubtypeOf(value(other, "nodeType"), rangeRaw, tbox)) {
                continue;
            }
            String key = resolveAttributeKey(value(other, "nodeType"), attrToken, tbox);
            if (!propValue(other, key).isEmpty()) {
                return other;
            }
        }
        return null;
    }

    /** 处理 {@code A.attr in {v1,v2}} 枚举约束。 */
    private void applyInRule(Map<String, Object> node, Matcher matcher, Tbox tbox, Map<String, Object> rule) {
        String token = matcher.group(2);
        String key = resolveAttributeKey(value(node, "nodeType"), token, tbox);
        String actual = propValue(node, key);
        Set<String> allowed = new LinkedHashSet<>();
        for (String part : matcher.group(3).split("[,，]")) {
            String item = stripQuotes(part);
            if (!item.isEmpty()) {
                allowed.add(item.toLowerCase(Locale.ROOT));
            }
        }
        boolean passed = !actual.isEmpty() && allowed.contains(actual.toLowerCase(Locale.ROOT));
        addRuleCheck(node, rule, passed, passed ? "" : "属性 " + token + " 值「" + actual + "」不在枚举 " + allowed + " 内");
    }

    /**
     * 处理 {@code A.attr op value} 比较/非空约束。
     * <p>当左侧 token 不是已定义属性且规则有 range_type、右侧为数值时，按关联实例数量求值
     * （兼容 {@code Site.hasDevice >= 1} 这类“至少关联一个设备”的基数规则）。</p>
     */
    private void applyCompareRule(Map<String, Object> node, Matcher matcher, String rangeRaw,
                                  Map<String, Map<String, Object>> resultNodes, List<Map<String, Object>> resultEdges,
                                  Tbox tbox, Map<String, Object> rule) {
        String token = matcher.group(2);
        String op = matcher.group(3);
        String rightRaw = stripQuotes(matcher.group(4));
        String nodeType = value(node, "nodeType");
        String key = resolveAttributeKey(nodeType, token, tbox);
        String actual = propValue(node, key);
        // 1. null 判断：!= null 要求非空，= / == null 要求为空
        if (rightRaw.equalsIgnoreCase("null")) {
            boolean passed;
            if (op.equals("!=")) {
                passed = !actual.isEmpty();
            } else if (op.equals("=") || op.equals("==")) {
                passed = actual.isEmpty();
            } else {
                return;
            }
            addRuleCheck(node, rule, passed, passed ? "" : "属性 " + token + " 不满足 " + expressionOf(rule));
            return;
        }
        boolean numericOp = Set.of(">=", "<=", ">", "<").contains(op);
        Double leftNumber = tryNumber(actual);
        Double rightNumber = tryNumber(rightRaw);
        // 2. 属性未定义/为空且是数值规则 + 配置了 range_type：按关联实例数量计算（基数规则）
        if (actual.isEmpty() && numericOp && rightNumber != null && !rangeRaw.isEmpty()
                && !hasAttributeDefinition(nodeType, token, tbox)) {
            int count = countLinkedNodes(node, rangeRaw, resultNodes, resultEdges, tbox);
            leftNumber = (double) count;
        } else if (!actual.isEmpty() && rightNumber != null && leftNumber == null) {
            // 属性存在但不是数值，无法做数值比较，跳过该规则
            return;
        }
        boolean passed;
        if (numericOp && leftNumber != null && rightNumber != null) {
            passed = switch (op) {
                case ">=" -> leftNumber >= rightNumber;
                case "<=" -> leftNumber <= rightNumber;
                case ">" -> leftNumber > rightNumber;
                default -> leftNumber < rightNumber;
            };
        } else if (op.equals("!=")) {
            passed = !actual.equals(rightRaw);
        } else if (op.equals("=") || op.equals("==")) {
            passed = actual.equals(rightRaw);
        } else {
            // 非数值无法比较大小，跳过避免误报
            return;
        }
        addRuleCheck(node, rule, passed, passed ? "" : "属性 " + token + " 值「" + actual + "」不满足 " + expressionOf(rule));
    }

    /** 判断类型（含继承）是否定义了该属性 key 或中文名。 */
    private boolean hasAttributeDefinition(String typeCode, String token, Tbox tbox) {
        String resolved = resolveAttributeKey(typeCode, token, tbox);
        if (!resolved.equalsIgnoreCase(token)) {
            return true;
        }
        Set<String> keys = allowedAttributeKeys(typeCode, tbox);
        // 注意：allowedAttributeKeys 统一转小写，因此这里忽略大小写比较
        return keys.contains(token.toLowerCase(Locale.ROOT));
    }

    /** 统计结果图中与当前节点相连、类型兼容 rangeRaw 的邻居数量（支持 range 用 / 分隔多个类型）。 */
    private int countLinkedNodes(Map<String, Object> node, String rangeRaw,
                                 Map<String, Map<String, Object>> resultNodes,
                                 List<Map<String, Object>> resultEdges, Tbox tbox) {
        String uri = value(node, "nodeUri");
        List<String> ranges = new ArrayList<>();
        for (String part : rangeRaw.split("[/,，]")) {
            String text = part == null ? "" : part.trim();
            if (!text.isEmpty()) {
                ranges.add(text);
            }
        }
        Set<String> linked = new LinkedHashSet<>();
        for (Map<String, Object> edge : resultEdges) {
            String source = value(edge, "source");
            String target = value(edge, "target");
            String otherUri = source.equals(uri) ? target : (target.equals(uri) ? source : "");
            if (otherUri.isEmpty() || !resultNodes.containsKey(otherUri)) {
                continue;
            }
            String otherType = value(resultNodes.get(otherUri), "nodeType");
            for (String range : ranges) {
                if (isSubtypeOf(otherType, range, tbox)) {
                    linked.add(otherUri);
                    break;
                }
            }
        }
        return linked.size();
    }

    /** 取节点属性值：优先原始 props，再取规则推导的 derivedProps，均无值时返回空串。 */
    private String propValue(Map<String, Object> node, String key) {
        if (node == null || key == null || key.isEmpty()) {
            return "";
        }
        Object propsObj = node.get("props");
        if (propsObj instanceof Map<?, ?> props) {
            Object raw = mapValueIgnoreCase(props, key);
            if (raw != null && !String.valueOf(raw).trim().isEmpty()) {
                return String.valueOf(raw).trim();
            }
        }
        Object derivedObj = node.get("derivedProps");
        if (derivedObj instanceof Map<?, ?> derived) {
            Object raw = mapValueIgnoreCase(derived, key);
            if (raw != null && !String.valueOf(raw).trim().isEmpty()) {
                return String.valueOf(raw).trim();
            }
        }
        return "";
    }

    /** 在 Map 中按 key 忽略大小写查找值。 */
    private Object mapValueIgnoreCase(Map<?, ?> map, String key) {
        if (map.containsKey(key)) {
            return map.get(key);
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null && String.valueOf(entry.getKey()).equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** 获取或创建节点上的 derivedProps（规则推导属性），不会写回数据库。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> derivedProps(Map<String, Object> node) {
        Object existing = node.get("derivedProps");
        if (existing instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        node.put("derivedProps", created);
        return created;
    }

    /** 记录一次规则校验结果：写入 ruleChecks，失败时追加 ruleWarnings 方便审计/LLM 提示。 */
    @SuppressWarnings("unchecked")
    private void addRuleCheck(Map<String, Object> node, Map<String, Object> rule, boolean passed, String message) {
        Object checksObj = node.get("ruleChecks");
        List<Map<String, Object>> checks;
        if (checksObj instanceof List<?> list) {
            checks = (List<Map<String, Object>>) list;
        } else {
            checks = new ArrayList<>();
            node.put("ruleChecks", checks);
        }
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("rule", value(rule, "name"));
        check.put("expression", value(rule, "expression"));
        check.put("level", value(rule, "level"));
        check.put("passed", passed);
        if (!passed) {
            check.put("message", message.isEmpty() ? value(rule, "fail_msg") : message);
        }
        checks.add(check);
        if (!passed) {
            Object warningsObj = node.get("ruleWarnings");
            List<String> warnings;
            if (warningsObj instanceof List<?> list) {
                warnings = (List<String>) list;
            } else {
                warnings = new ArrayList<>();
                node.put("ruleWarnings", warnings);
            }
            String failMsg = value(rule, "fail_msg");
            String display = failMsg.isEmpty() ? (message.isEmpty() ? expressionOf(rule) : message) : failMsg + "（" + expressionOf(rule) + "）";
            warnings.add(display);
        }
    }

    /** 取规则表达式用于提示文本。 */
    private String expressionOf(Map<String, Object> rule) {
        String expr = value(rule, "expression");
        return expr.isEmpty() ? value(rule, "name") : expr;
    }

    /** 去掉值两端单/双引号并 trim。 */
    private String stripQuotes(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.length() >= 2 && ((text.startsWith("\"") && text.endsWith("\""))
                || (text.startsWith("'") && text.endsWith("'")))) {
            return text.substring(1, text.length() - 1).trim();
        }
        return text;
    }

    /** 尝试把文本解析为数字，失败返回 null。 */
    private Double tryNumber(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (Exception exc) {
            return null;
        }
    }

    // ==================== 输出组装 ====================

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
     * <p>数据来自内存 TBox 快照，输出字段与旧 SQL 查询保持一致（仅挑选对外字段）。</p>
     */
    private Map<String, Object> buildTypeMeta(Map<String, Object> row, Tbox tbox) {
        long id = longValue(row.get("id"));
        String code = value(row, "code");
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("code", code);
        item.put("name", row.get("name"));
        item.put("parent", row.get("parent"));
        item.put("description", row.get("description"));

        // 1. 属性：按 object_type_id 过滤快照中的属性定义（保持 ont_attribute 原始顺序）
        List<Map<String, Object>> attributes = new ArrayList<>();
        for (Map<String, Object> attr : tbox.attributeRows) {
            if (longValue(attr.get("object_type_id")) == id) {
                attributes.add(pick(attr, "attr_key", "name", "base_type", "required_flag", "rule_expr", "description"));
            }
        }
        item.put("attributes", attributes);

        // 2. 关系：当前类型作为主体或客体的关系定义，最多 15 条
        List<Map<String, Object>> relations = new ArrayList<>();
        for (Map<String, Object> rel : tbox.relationRows) {
            String subject = value(rel, "subject_type");
            String object = value(rel, "object_type");
            if (!code.equals(subject) && !code.equals(object)) {
                continue;
            }
            if (relations.size() >= 15) {
                break;
            }
            relations.add(pick(rel, "relation_key", "name", "subject_type", "object_type",
                    "cardinality", "reversible", "reverse_name", "description"));
        }
        item.put("relations", relations);

        // 3. 规则：作用于当前类型（domain_type 匹配）或全局规则（domain_type 为空），最多 15 条
        List<Map<String, Object>> rules = new ArrayList<>();
        for (Map<String, Object> rule : tbox.ruleRows) {
            String domain = value(rule, "domain_type");
            if (!domain.isEmpty() && !domain.equals(code)) {
                continue;
            }
            if (rules.size() >= 15) {
                break;
            }
            rules.add(pick(rule, "name", "rule_type", "expression", "level", "fail_msg", "description"));
        }
        item.put("rules", rules);
        return item;
    }

    /** 从行中挑选指定字段组成新 Map（保留 null 字段，字段缺失时不放入）。 */
    private Map<String, Object> pick(Map<String, Object> row, String... keys) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (row == null) {
            return out;
        }
        for (String key : keys) {
            if (row.containsKey(key)) {
                out.put(key, row.get(key));
            }
        }
        return out;
    }
}
