package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.service.KbService;
import com.ontology.platform.service.RelatedOntologyService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 供 ai-service 智能体运行时调用的内部接口（AuthFilter 已放行 /api/internal/**）。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>知识库召回（{@code /api/internal/kb/recall}）。</li>
 *   <li>本体与图谱元数据查询（{@code /api/internal/ontology/query}）。</li>
 *   <li>受控的只读 SQL 查询（{@code /api/internal/agent/sql}），通过白名单与关键字黑名单限制可访问的表与语句类型。</li>
 * </ul>
 *
 * <p>主要依赖：{@link JdbcTemplate}（直接执行 SQL 查询）、{@link KbService}（知识库召回）。</p>
 *
 * <p>接口路径前缀：{@code /api/internal}；由 {@code AuthFilter} 作为内部接口放行，
 * 并以系统身份（tenantId 取请求头 {@code X-Tenant-Id} 或默认值）写入上下文。</p>
 */
@RestController
@RequestMapping("/api/internal")
public class InternalController {

    /** 允许智能体 SQL 查询的业务表白名单（小写表名）。 */
    private static final Set<String> SQL_WHITELIST = Set.of(
            "biz_work_order", "biz_agent", "app_def", "kb_space", "kb_doc",
            "ont_object_type", "ont_relation", "ont_rule", "agent_tool",
            "agent_skill", "graph_node_meta"); // 不开放含连接密钥的 MCP 配置表
    /** 用于从 SQL 中提取 FROM/JOIN 后表名的正则（忽略大小写，兼容反引号包裹）。 */
    private static final Pattern TABLE_PATTERN =
            Pattern.compile("(?i)\\b(?:from|join)\\s+`?([a-zA-Z0-9_]+)`?");

    /** JDBC 模板，用于执行内部查询 SQL。 */
    private final JdbcTemplate jdbc;
    /** 知识库服务，用于召回。 */
    private final KbService kbService;
    private final RelatedOntologyService related;

    /**
     * 构造器注入 JDBC 模板与知识库服务。
     *
     * @param jdbc     JDBC 模板
     * @param kbService 知识库服务
     */
    public InternalController(JdbcTemplate jdbc, KbService kbService, RelatedOntologyService related) {
        this.jdbc = jdbc;
        this.kbService = kbService;
        this.related = related;
    }

    /** 关联问数只信任由内部工作流服务转发的请求身份，业务参数不参与授权。 */
    @PostMapping("/ontology/related")
    public ApiResponse<Map<String, Object>> related(
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "") String tenant,
            @RequestHeader(value = "X-User-Id", defaultValue = "") String userId,
            @RequestHeader(value = "X-Data-Scope", defaultValue = "") String scope,
            @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(related.read(tenant, userId, scope, body.get("objectTypes")));
    }

    /**
     * 内部知识库召回接口。
     *
     * <p>接口：{@code POST /api/internal/kb/recall}；直接委托 {@link KbService#recall(Map)}。</p>
     *
     * @param body 召回请求体（如查询文本、知识空间、topK 等）
     * @return 召回结果的统一成功响应
     */
    @PostMapping("/kb/recall")
    public ApiResponse<Map<String, Object>> kbRecall(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(kbService.recall(body));
    }

    /**
     * 内部本体与图谱元数据查询接口。
     *
     * <p>接口：{@code POST /api/internal/ontology/query}。</p>
     *
     * <p>查询逻辑：</p>
     * <ol>
     *   <li>从请求体读取 {@code objectTypes}（对象类型编码数组或逗号字符串，兼容旧参数 {@code objectType}）、
     *       {@code keyword} 与 {@code limit}（限制在 1~50 之间，默认 20）。</li>
     *   <li>传入 {@code objectTypes} 时按选中的本体对象类型精确查询（忽略 keyword 对对象元数据的过滤，
     *       确保选中的本体对象及其属性/关系/规则一定返回）；否则保持旧逻辑：按 objectType（code 精确或 name 模糊）
     *       与 keyword（模糊匹配 code/name/description）查询 {@code ont_object_type}。</li>
     *   <li>对每个对象类型，补充查询其属性（{@code ont_attribute}）、关联关系（{@code ont_relation}，
     *       主体或客体类型匹配该 code，最多 15 条）与启用规则（{@code ont_rule}，最多 15 条）。</li>
     *   <li>当 keyword 非空时，额外模糊查询 {@code graph_node_meta} 中 label/props_json/node_type 匹配的图谱节点
     *       （传入 objectTypes 时限定 node_type 属于选中的对象类型），并将 props_json 解析为 Map 后返回。</li>
     * </ol>
     *
     * @param body 查询请求体（objectTypes 或 objectType、keyword、limit）
     * @return 包含 objectTypes、nodes 与 count 的统一成功响应
     */
    @PostMapping("/ontology/query")
    public ApiResponse<Map<String, Object>> ontologyQuery(@RequestBody Map<String, Object> body) {
        String objectType = JsonUtil.str(body, "objectType");
        String keyword = JsonUtil.str(body, "keyword");
        // limit 限制在 [1, 50] 区间，默认 20
        int limit = Math.min(Math.max(JsonUtil.intVal(body, "limit", 20), 1), 50);

        // 0. 解析对象类型编码列表：支持 objectTypes 数组 / 逗号字符串，兼容旧参数 objectType
        List<String> typeCodes = new ArrayList<>();
        Object rawTypes = body.get("objectTypes");
        if (rawTypes instanceof List<?> typeList) {
            for (Object item : typeList) {
                String code = item == null ? "" : String.valueOf(item).trim();
                if (!code.isEmpty() && !typeCodes.contains(code)) {
                    typeCodes.add(code);
                }
            }
        } else if (rawTypes != null) {
            for (String part : String.valueOf(rawTypes).split("[,，]")) {
                String code = part.trim();
                if (!code.isEmpty() && !typeCodes.contains(code)) {
                    typeCodes.add(code);
                }
            }
        }
        // explicitTypes=true 表示调用方显式选择了本体对象类型（工作流“本体匹配”节点）
        boolean explicitTypes = !typeCodes.isEmpty();
        if (!explicitTypes && !objectType.isEmpty()) {
            // 旧语义：单对象类型参数，走 code 精确或 name 模糊
            typeCodes.add(objectType);
        }

        // 1. 动态拼接对象类型查询条件
        StringBuilder sql = new StringBuilder("SELECT * FROM ont_object_type WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (explicitTypes) {
            // 显式选择对象类型：按 code IN 精确查询，不再用 keyword 过滤对象元数据
            sql.append(" AND code IN (");
            for (int i = 0; i < typeCodes.size(); i++) {
                if (i > 0) {
                    sql.append(",");
                }
                sql.append("?");
                args.add(typeCodes.get(i));
            }
            sql.append(")");
        } else {
            if (!objectType.isEmpty()) {
                sql.append(" AND (code = ? OR name LIKE ?)");
                args.add(objectType);
                args.add("%" + objectType + "%");
            }
            if (!keyword.isEmpty()) {
                // 正向模糊匹配 + 反向包含匹配（关键词/问题文本中包含本体对象名称或编码时也算命中）
                sql.append(" AND (code LIKE ? OR name LIKE ? OR description LIKE ? "
                        + "OR (name IS NOT NULL AND name <> '' AND ? LIKE CONCAT('%', name, '%')) "
                        + "OR (code IS NOT NULL AND code <> '' AND ? LIKE CONCAT('%', code, '%')))");
                args.add("%" + keyword + "%");
                args.add("%" + keyword + "%");
                args.add("%" + keyword + "%");
                args.add(keyword);
                args.add(keyword);
            }
        }
        sql.append(" ORDER BY id LIMIT ?");
        args.add(limit);

        List<Map<String, Object>> objectRows = jdbc.queryForList(sql.toString(), args.toArray());
        List<Map<String, Object>> objectTypes = new ArrayList<>();
        for (Map<String, Object> row : objectRows) {
            long id = ((Number) row.get("id")).longValue();
            String code = String.valueOf(row.get("code"));
            // 2. 组装单个对象类型及其属性、关系、规则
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
            objectTypes.add(item);
        }

        // 3. 关键字非空时，补充查询图谱节点元数据（显式选择对象类型时限定 node_type）
        List<Map<String, Object>> nodes = new ArrayList<>();
        if (!keyword.isEmpty()) {
            String like = "%" + keyword + "%";
            StringBuilder nodeSql = new StringBuilder(
                    "SELECT node_uri, node_type, label, props_json FROM graph_node_meta "
                            + "WHERE tenant_id = ? AND (label LIKE ? OR props_json LIKE ? OR node_type LIKE ? "
                            + "OR (label IS NOT NULL AND label <> '' AND ? LIKE CONCAT('%', label, '%')))");
            List<Object> nodeArgs = new ArrayList<>();
            nodeArgs.add(ContextUtil.tenantId());
            nodeArgs.add(like);
            nodeArgs.add(like);
            nodeArgs.add(like);
            // 反向包含匹配：关键词/问题文本中包含节点 label 时也算命中
            nodeArgs.add(keyword);
            if (explicitTypes) {
                nodeSql.append(" AND node_type IN (");
                for (int i = 0; i < typeCodes.size(); i++) {
                    if (i > 0) {
                        nodeSql.append(",");
                    }
                    nodeSql.append("?");
                    nodeArgs.add(typeCodes.get(i));
                }
                nodeSql.append(")");
            }
            nodeSql.append(" ORDER BY id LIMIT ?");
            nodeArgs.add(limit);
            List<Map<String, Object>> nodeRows = jdbc.queryForList(nodeSql.toString(), nodeArgs.toArray());
            for (Map<String, Object> r : nodeRows) {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("nodeUri", r.get("node_uri"));
                n.put("nodeType", r.get("node_type"));
                n.put("label", r.get("label"));
                // props_json 解析为 Map，解析失败时返回空 Map
                n.put("props", JsonUtil.parseMap(String.valueOf(r.get("props_json") == null ? "" : r.get("props_json"))));
                nodes.add(n);
            }
        }

        // 4. 汇总结果并返回
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("objectType", objectType);
        result.put("selectedObjectTypes", typeCodes);
        result.put("keyword", keyword);
        result.put("objectTypes", objectTypes);
        result.put("nodes", nodes);
        result.put("count", objectTypes.size() + nodes.size());
        return ApiResponse.ok(result);
    }

    /**
     * 内部受控只读 SQL 查询接口。
     *
     * <p>接口：{@code POST /api/internal/agent/sql}，请求体需包含 {@code query} 字段。</p>
     *
     * <p>安全校验流程（任一不通过即抛出业务异常）：</p>
     * <ol>
     *   <li>SQL 不能为空（错误码 43210）。</li>
     *   <li>规范化空白后必须以 {@code SELECT} 开头，仅允许只读查询（错误码 43210）。</li>
     *   <li>禁止包含分号以及写操作/危险函数关键字
     *       （INSERT/UPDATE/DELETE/DROP/ALTER/TRUNCATE/CREATE/GRANT/REVOKE/REPLACE/CALL/EXEC/
     *       INTO OUTFILE/LOAD_FILE/SLEEP/BENCHMARK），保证仅支持单条只读查询（错误码 43211）。</li>
     *   <li>提取所有 FROM/JOIN 后的表名，必须全部在白名单 {@link #SQL_WHITELIST} 中（错误码 43212）。</li>
     *   <li>必须至少引用一张白名单内的表（错误码 43212）。</li>
     * </ol>
     *
     * <p>结果限制：若 SQL 未包含 {@code LIMIT} 则自动追加 {@code LIMIT 50}；查询结果超过 50 行时截断为前 50 行。</p>
     *
     * @param body 请求体（query 字段为待执行 SQL）
     * @return 包含规范化后的 query、rows 与 count 的统一成功响应
     * @throws BusinessException 校验不通过时抛出（错误码 43210/43211/43212）
     */
    @PostMapping("/agent/sql")
    public ApiResponse<Map<String, Object>> agentSql(@RequestBody Map<String, Object> body) {
        String query = JsonUtil.str(body, "query").trim();
        // 1. 空语句校验
        if (query.isEmpty()) {
            throw new BusinessException(43210, "SQL 语句不能为空");
        }
        // 2. 规范化空白并转为大写，便于后续关键字检查
        String normalized = query.replaceAll("\\s+", " ").trim();
        String upper = normalized.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("SELECT")) {
            throw new BusinessException(43210, "仅允许执行只读 SELECT 查询");
        }
        // 3. 禁止多语句与写操作/危险函数关键字
        if (upper.contains(";") || Pattern.compile(
                "\\b(INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|CREATE|GRANT|REVOKE|REPLACE|CALL|EXEC|INTO\\s+OUTFILE|LOAD_FILE|SLEEP|BENCHMARK)\\b")
                .matcher(upper).find()) {
            throw new BusinessException(43211, "SQL 包含不允许的关键字，仅支持单条只读查询");
        }
        // 4. 校验所有 FROM/JOIN 引用的表都在白名单内
        Matcher matcher = TABLE_PATTERN.matcher(normalized);
        boolean hasTable = false;
        while (matcher.find()) {
            hasTable = true;
            String table = matcher.group(1).toLowerCase(Locale.ROOT);
            if (!SQL_WHITELIST.contains(table)) {
                throw new BusinessException(43212, "不允许查询表：" + table);
            }
        }
        // 5. 至少引用一张白名单表
        if (!hasTable) {
            throw new BusinessException(43212, "SQL 必须查询白名单内的业务表");
        }
        // 6. 未显式限制行数时自动追加 LIMIT 50
        if (!upper.contains(" LIMIT ")) {
            normalized = normalized + " LIMIT 50";
        }
        List<Map<String, Object>> rows = jdbc.queryForList(normalized);
        // 7. 结果超过 50 行时截断
        if (rows.size() > 50) {
            rows = new ArrayList<>(rows.subList(0, 50));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("query", normalized);
        result.put("rows", rows);
        result.put("count", rows.size());
        return ApiResponse.ok(result);
    }
}
