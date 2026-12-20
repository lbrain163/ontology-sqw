package com.ontology.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本体建模服务。
 *
 * <p>职责：管理本体元模型（对象类型、属性、关系、约束规则、业务数据类型、术语、枚举），
 * 支持本体版本快照的创建、发布、回滚，并将本体 schema 同步到 Fuseki 三元组库；
 * 同时提供 AI 辅助建模建议与一键采纳能力。
 *
 * <p>主要依赖：
 * <ul>
 *   <li>{@link JdbcTemplate}：读写平台元数据库（MySQL），涉及 ont_object_type、ont_attribute、ont_relation、
 *       ont_rule、ont_dtype、ont_term、ont_enum、ont_enum_item、ont_version 表</li>
 *   <li>{@link GraphService}：将本体快照转换为 OWL/RDFS 三元组并写入 Fuseki 的 schema 命名图与版本命名图</li>
 *   <li>{@link AiServiceClient}：调用 AI 服务 /api/ai/ontology/suggest 生成建模建议</li>
 *   <li>{@link AuditService}：记录本体建模操作审计日志</li>
 * </ul>
 *
 * <p>涉及的外部服务/协议：Fuseki SPARQL Update（GraphService 内部）、AI 服务 HTTP JSON 接口。
 */
@Service
public class OntologyService {

    private static final Logger log = LoggerFactory.getLogger(OntologyService.class);
    /** 平台元数据库访问模板 */
    private final JdbcTemplate jdbc;
    /** 图谱服务：本体 schema 同步与版本发布到 Fuseki */
    private final GraphService graphService;
    /** AI 服务客户端：辅助建模建议 */
    private final AiServiceClient aiClient;
    /** 审计日志服务 */
    private final AuditService auditService;

    /**
     * 构造注入依赖。
     *
     * @param jdbc         平台元数据库 JdbcTemplate
     * @param graphService 图谱服务
     * @param aiClient     AI 服务客户端
     * @param auditService 审计日志服务
     */
    public OntologyService(JdbcTemplate jdbc, GraphService graphService, AiServiceClient aiClient, AuditService auditService) {
        this.jdbc = jdbc;
        this.graphService = graphService;
        this.aiClient = aiClient;
        this.auditService = auditService;
    }

    // ==================== 概览 / 版本 ====================

    /**
     * 本体概览统计：各元模型数量与当前生效版本号。
     *
     * @return 包含 objectTypes、relations、rules、semanticAssets（数据类型+术语+枚举总数）、
     *         dtypes、terms、enums、currentVersion 的统计结果
     */
    public Map<String, Object> overview() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("objectTypes", count("ont_object_type"));
        result.put("relations", count("ont_relation"));
        result.put("rules", count("ont_rule"));
        result.put("semanticAssets", count("ont_dtype") + count("ont_term") + count("ont_enum"));
        result.put("dtypes", count("ont_dtype"));
        result.put("terms", count("ont_term"));
        result.put("enums", count("ont_enum"));
        result.put("currentVersion", currentVersion());
        return result;
    }

    /**
     * 统计指定表的记录数。
     *
     * @param table 表名（内部固定常量传入，非用户输入）
     * @return 记录数，null 视为 0
     */
    private int count(String table) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return c == null ? 0 : c;
    }

    /**
     * 获取当前生效的本体版本号。
     *
     * <p>优先取 is_current=1 的最新记录；若不存在则取最新一条「已发布」版本；仍不存在时默认返回 V1.0。
     *
     * @return 版本号字符串
     */
    private String currentVersion() {
        List<String> rows = jdbc.queryForList("SELECT version FROM ont_version WHERE is_current = 1 ORDER BY id DESC LIMIT 1", String.class);
        if (rows.isEmpty()) {
            List<String> latest = jdbc.queryForList("SELECT version FROM ont_version WHERE status = '已发布' ORDER BY id DESC LIMIT 1", String.class);
            return latest.isEmpty() ? "V1.0" : latest.get(0);
        }
        return rows.get(0);
    }

    /**
     * 查询所有本体版本记录（按 id 倒序）。
     *
     * @return 版本列表，含 id、version、status、release_date、note、operator、is_current、updated_at
     */
    public List<Map<String, Object>> versions() {
        return jdbc.queryForList(
                "SELECT id, version, status, release_date, note, operator, is_current, DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') AS updated_at " +
                        "FROM ont_version ORDER BY id DESC");
    }

    /**
     * 新建本体版本（草稿状态，非当前版本）。
     *
     * <p>副作用：写入 ont_version（is_current=0，status=草稿），记录审计日志。
     *
     * @param body 请求体，需包含 version，可选 note
     * @return 新建后的版本视图
     * @throws BusinessException 版本号为空或已存在时抛出 42010
     */
    public Map<String, Object> createVersion(Map<String, Object> body) {
        String version = JsonUtil.str(body, "version");
        if (version.isEmpty()) {
            throw new BusinessException(42010, "版本号不能为空");
        }
        // 版本号唯一性校验
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM ont_version WHERE version = ?", Integer.class, version);
        if (exists != null && exists > 0) {
            throw new BusinessException(42010, "版本号已存在：" + version);
        }
        jdbc.update("INSERT INTO ont_version (version, status, release_date, note, operator, is_current) VALUES (?,?,?,?,?,0)",
                version, "草稿", LocalDate.now().toString(), JsonUtil.str(body, "note"), ContextUtil.username());
        auditService.log("新建本体版本", version, "成功", JsonUtil.str(body, "note"));
        return versions().stream().filter(v -> version.equals(String.valueOf(v.get("version")))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 发布指定版本：对当前本体元模型生成快照 JSON，保存到版本记录并发布到 Fuseki。
     *
     * <p>步骤：读取当前全部本体数据生成 snapshot -> 更新该版本为「已发布」并写入 snapshot_json ->
     * 将其他版本 is_current 置 0、当前版本置 1 -> 调用 {@link GraphService#publishSchema} 写入
     * schema 命名图与版本命名图（urn:ontology:schema_v{version}）-> 记录审计日志。
     *
     * @param id 版本记录主键
     * @return 发布后的版本视图
     * @throws BusinessException 版本不存在时抛出 42011
     */
    public Map<String, Object> publishVersion(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ont_version WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(42011, "版本不存在");
        }
        String version = String.valueOf(rows.get(0).get("version"));
        // 生成当前本体全量快照并序列化存储，供后续回滚
        Map<String, Object> snapshot = snapshot();
        String json = JsonUtil.toJson(snapshot);
        jdbc.update("UPDATE ont_version SET status = '已发布', release_date = ?, operator = ?, snapshot_json = ? WHERE id = ?",
                LocalDate.now().toString(), ContextUtil.username(), json, id);
        // 重置当前版本标记，仅保留本次发布版本为当前版本
        jdbc.update("UPDATE ont_version SET is_current = 0");
        jdbc.update("UPDATE ont_version SET is_current = 1 WHERE id = ?", id);
        // 将快照三元组写入 Fuseki 的 schema 与版本命名图
        graphService.publishSchema(version, snapshot);
        auditService.log("发布本体版本", version, "成功", "写入 Fuseki schema 与 " + GraphService.versionGraph(version));
        return versions().stream().filter(v -> ((Number) v.get("id")).longValue() == id).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 回滚到指定版本：解析该版本保存的 snapshot_json，恢复元数据库并重新发布到 Fuseki。
     *
     * <p>副作用：清空并重建本体元模型表（见 {@link #restoreSnapshot}）、更新 ont_version 的
     * is_current/status、调用 {@link GraphService#publishSchema} 重写 schema 命名图、记录审计日志。
     *
     * @param id 版本记录主键
     * @return 回滚后的版本视图
     * @throws BusinessException 版本不存在或该版本没有快照时抛出 42011
     */
    public Map<String, Object> rollbackVersion(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ont_version WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(42011, "版本不存在");
        }
        Map<String, Object> row = rows.get(0);
        String snapshotJson = row.get("snapshot_json") == null ? "" : String.valueOf(row.get("snapshot_json"));
        // 未发布过的版本没有快照，无法回滚
        if (snapshotJson.isBlank()) {
            throw new BusinessException(42011, "该版本没有可回滚的快照，请先发布一次");
        }
        Map<String, Object> snapshot = JsonUtil.parseMap(snapshotJson);
        // 按快照恢复元数据库中的本体定义
        restoreSnapshot(snapshot);
        String version = String.valueOf(row.get("version"));
        jdbc.update("UPDATE ont_version SET is_current = 0");
        jdbc.update("UPDATE ont_version SET is_current = 1, status = '已发布' WHERE id = ?", id);
        // 重新发布该版本快照到 Fuseki schema 与版本命名图
        graphService.publishSchema(version, snapshot);
        auditService.log("回滚本体版本", version, "成功", "恢复快照并重写 schema 命名图");
        return versions().stream().filter(v -> ((Number) v.get("id")).longValue() == id).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 按快照恢复本体元模型（用于版本回滚）。
     *
     * <p>该操作在单个数据库事务中执行：先清空 ont_attribute、ont_relation、ont_rule、ont_dtype、
     * ont_term、ont_enum_item、ont_enum、ont_object_type 全部数据，再按快照顺序重建对象类型及属性、
     * 关系、规则、业务数据类型、术语、枚举及枚举项。
     *
     * @param snapshot 版本快照，包含 objects（含 attributes）、relations、rules、dtypes、terms、enums 列表
     */
    @Transactional
    public void restoreSnapshot(Map<String, Object> snapshot) {
        // 先清空所有本体元模型表（注意删除顺序：子表在前，对象类型表在后）
        jdbc.update("DELETE FROM ont_attribute");
        jdbc.update("DELETE FROM ont_relation");
        jdbc.update("DELETE FROM ont_rule");
        jdbc.update("DELETE FROM ont_dtype");
        jdbc.update("DELETE FROM ont_term");
        jdbc.update("DELETE FROM ont_enum_item");
        jdbc.update("DELETE FROM ont_enum");
        jdbc.update("DELETE FROM ont_object_type");
        // 重建对象类型及其属性
        for (Map<String, Object> obj : JsonUtil.listOfMaps(snapshot.get("objects"))) {
            String code = JsonUtil.str(obj, "code");
            if (code.isEmpty()) {
                continue;
            }
            jdbc.update("INSERT INTO ont_object_type (code, name, parent, source, status, term, description) VALUES (?,?,?,?,?,?,?)",
                    code, JsonUtil.str(obj, "name", code), JsonUtil.str(obj, "parent", "物理对象"),
                    JsonUtil.str(obj, "source", "本体建模"), JsonUtil.str(obj, "status", "草稿"),
                    JsonUtil.str(obj, "term"), JsonUtil.str(obj, "description"));
            // 回查自增主键以关联属性
            Long objectId = jdbc.queryForObject("SELECT id FROM ont_object_type WHERE code = ?", Long.class, code);
            List<Map<String, Object>> attrs = JsonUtil.listOfMaps(obj.get("attributes"));
            int idx = 0;
            for (Map<String, Object> a : attrs) {
                jdbc.update("INSERT INTO ont_attribute (object_type_id, attr_key, name, base_type, required_flag, cardinality, rule_expr, description, dtype_name, sort_order) VALUES (?,?,?,?,?,?,?,?,?,?)",
                        objectId, JsonUtil.str(a, "attrKey", JsonUtil.str(a, "key")), JsonUtil.str(a, "name"),
                        JsonUtil.str(a, "baseType", "String"), JsonUtil.str(a, "requiredFlag", "否"),
                        JsonUtil.str(a, "cardinality", "1:1"), JsonUtil.str(a, "ruleExpr", "—"),
                        JsonUtil.str(a, "description"), JsonUtil.str(a, "dtypeName"), JsonUtil.intVal(a, "sortOrder", idx));
                idx++;
            }
        }
        // 重建对象关系
        for (Map<String, Object> rel : JsonUtil.listOfMaps(snapshot.get("relations"))) {
            jdbc.update("INSERT INTO ont_relation (relation_key, name, subject_type, object_type, cardinality, reversible, reverse_name, description, target, status) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    JsonUtil.str(rel, "relationKey", "rel_" + System.currentTimeMillis()),
                    JsonUtil.str(rel, "name"), JsonUtil.str(rel, "subjectType"), JsonUtil.str(rel, "objectType"),
                    JsonUtil.str(rel, "cardinality", "1:N"), JsonUtil.bool(rel, "reversible", true) ? 1 : 0,
                    JsonUtil.str(rel, "reverseName"), JsonUtil.str(rel, "description"),
                    JsonUtil.str(rel, "target"), JsonUtil.str(rel, "status", "已发布"));
        }
        // 重建约束规则
        for (Map<String, Object> r : JsonUtil.listOfMaps(snapshot.get("rules"))) {
            jdbc.update("INSERT INTO ont_rule (name, rule_type, expression, level, enabled, ax_type, domain_type, range_type, dr_cond, join_type, fail_msg, description) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    JsonUtil.str(r, "name"), JsonUtil.str(r, "ruleType", "模型公理"), JsonUtil.str(r, "expression"),
                    JsonUtil.str(r, "level", "warn"), JsonUtil.bool(r, "enabled", true) ? 1 : 0,
                    JsonUtil.str(r, "axType"), JsonUtil.str(r, "domainType"), JsonUtil.str(r, "rangeType"),
                    JsonUtil.str(r, "drCond"), JsonUtil.str(r, "joinType", "AND"), JsonUtil.str(r, "failMsg"),
                    JsonUtil.str(r, "description"));
        }
        // 重建业务数据类型
        for (Map<String, Object> d : JsonUtil.listOfMaps(snapshot.get("dtypes"))) {
            jdbc.update("INSERT INTO ont_dtype (code, name, base_type, unit, total_digits, precision_num, min_val, max_val, min_len, max_len, regex_expr, date_format, format_name, enum_type, enum_source, status, description) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    JsonUtil.str(d, "code"), JsonUtil.str(d, "name"), JsonUtil.str(d, "baseType", "String"),
                    JsonUtil.str(d, "unit"), JsonUtil.str(d, "totalDigits"), JsonUtil.str(d, "precisionNum"),
                    JsonUtil.str(d, "minVal"), JsonUtil.str(d, "maxVal"), JsonUtil.str(d, "minLen"),
                    JsonUtil.str(d, "maxLen"), JsonUtil.str(d, "regexExpr"), JsonUtil.str(d, "dateFormat"),
                    JsonUtil.str(d, "formatName", "无校验"), JsonUtil.str(d, "enumType"),
                    JsonUtil.str(d, "enumSource", "当前项目"), JsonUtil.str(d, "status", "启用"), JsonUtil.str(d, "description"));
        }
        // 重建术语
        for (Map<String, Object> t : JsonUtil.listOfMaps(snapshot.get("terms"))) {
            jdbc.update("INSERT INTO ont_term (name, definition, synonyms, related_object) VALUES (?,?,?,?)",
                    JsonUtil.str(t, "name"), JsonUtil.str(t, "definition"), JsonUtil.str(t, "synonyms"), JsonUtil.str(t, "relatedObject"));
        }
        // 重建枚举及其枚举项（枚举项通过自增主键 enum_id 关联）
        for (Map<String, Object> e : JsonUtil.listOfMaps(snapshot.get("enums"))) {
            KeyHolder kh = new GeneratedKeyHolder();
            String name = JsonUtil.str(e, "name");
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("INSERT INTO ont_enum (name, description) VALUES (?,?)", Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, name);
                ps.setString(2, JsonUtil.str(e, "description"));
                return ps;
            }, kh);
            long enumId = kh.getKey() == null ? 0 : kh.getKey().longValue();
            int idx = 0;
            for (Object item : JsonUtil.parseList(JsonUtil.toJson(e.get("items")))) {
                jdbc.update("INSERT INTO ont_enum_item (enum_id, item_value, sort_order) VALUES (?,?,?)", enumId, String.valueOf(item), idx++);
            }
        }
    }

    /**
     * 生成当前本体元模型的全量快照（用于版本发布、回滚和同步 Fuseki）。
     *
     * <p>快照结构包含：objects（每个对象带 attributes 列表）、relations、rules、dtypes、terms、enums（带 items）。
     * 字段名使用驼峰，便于 JSON 序列化存储和三元组构建。
     *
     * @return 本体快照 Map
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> snap = new LinkedHashMap<>();
        // 1. 对象类型及其属性
        List<Map<String, Object>> objects = new ArrayList<>();
        List<Map<String, Object>> objectRows = jdbc.queryForList(
                "SELECT id, code, name, parent, source, status, term, description FROM ont_object_type ORDER BY id");
        for (Map<String, Object> o : objectRows) {
            Map<String, Object> obj = new LinkedHashMap<>();
            obj.put("code", o.get("code"));
            obj.put("name", o.get("name"));
            obj.put("parent", o.get("parent"));
            obj.put("source", o.get("source"));
            obj.put("status", o.get("status"));
            obj.put("term", o.get("term"));
            obj.put("description", o.get("description"));
            // 按对象主键读取其属性，按 sort_order、id 排序
            List<Map<String, Object>> attrs = jdbc.queryForList(
                    "SELECT attr_key, name, base_type, required_flag, cardinality, rule_expr, description, dtype_name, sort_order " +
                            "FROM ont_attribute WHERE object_type_id = ? ORDER BY sort_order, id", o.get("id"));
            List<Map<String, Object>> attrList = new ArrayList<>();
            for (Map<String, Object> a : attrs) {
                Map<String, Object> attr = new LinkedHashMap<>();
                attr.put("attrKey", a.get("attr_key"));
                attr.put("name", a.get("name"));
                attr.put("baseType", a.get("base_type"));
                attr.put("requiredFlag", a.get("required_flag"));
                attr.put("cardinality", a.get("cardinality"));
                attr.put("ruleExpr", a.get("rule_expr"));
                attr.put("description", a.get("description"));
                attr.put("dtypeName", a.get("dtype_name"));
                attr.put("sortOrder", a.get("sort_order"));
                attrList.add(attr);
            }
            obj.put("attributes", attrList);
            objects.add(obj);
        }
        snap.put("objects", objects);

        // 2. 对象关系
        List<Map<String, Object>> relations = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM ont_relation ORDER BY id")) {
            Map<String, Object> rel = new LinkedHashMap<>();
            rel.put("relationKey", r.get("relation_key"));
            rel.put("name", r.get("name"));
            rel.put("subjectType", r.get("subject_type"));
            rel.put("objectType", r.get("object_type"));
            rel.put("cardinality", r.get("cardinality"));
            // 数据库以 1/0 存储，快照中转为布尔
            rel.put("reversible", ((Number) r.get("reversible")).intValue() == 1);
            rel.put("reverseName", r.get("reverse_name"));
            rel.put("description", r.get("description"));
            rel.put("target", r.get("target"));
            rel.put("status", r.get("status"));
            relations.add(rel);
        }
        snap.put("relations", relations);

        // 3. 约束规则
        List<Map<String, Object>> rules = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM ont_rule ORDER BY id")) {
            Map<String, Object> rule = new LinkedHashMap<>();
            rule.put("name", r.get("name"));
            rule.put("ruleType", r.get("rule_type"));
            rule.put("expression", r.get("expression"));
            rule.put("level", r.get("level"));
            rule.put("enabled", ((Number) r.get("enabled")).intValue() == 1);
            rule.put("axType", r.get("ax_type"));
            rule.put("domainType", r.get("domain_type"));
            rule.put("rangeType", r.get("range_type"));
            rule.put("drCond", r.get("dr_cond"));
            rule.put("joinType", r.get("join_type"));
            rule.put("failMsg", r.get("fail_msg"));
            rule.put("description", r.get("description"));
            rules.add(rule);
        }
        snap.put("rules", rules);

        // 4. 业务数据类型
        List<Map<String, Object>> dtypes = new ArrayList<>();
        for (Map<String, Object> d : jdbc.queryForList("SELECT * FROM ont_dtype ORDER BY id")) {
            Map<String, Object> dt = new LinkedHashMap<>();
            dt.put("code", d.get("code"));
            dt.put("name", d.get("name"));
            dt.put("baseType", d.get("base_type"));
            dt.put("unit", d.get("unit"));
            dt.put("totalDigits", d.get("total_digits"));
            dt.put("precisionNum", d.get("precision_num"));
            dt.put("minVal", d.get("min_val"));
            dt.put("maxVal", d.get("max_val"));
            dt.put("minLen", d.get("min_len"));
            dt.put("maxLen", d.get("max_len"));
            dt.put("regexExpr", d.get("regex_expr"));
            dt.put("dateFormat", d.get("date_format"));
            dt.put("formatName", d.get("format_name"));
            dt.put("enumType", d.get("enum_type"));
            dt.put("enumSource", d.get("enum_source"));
            dt.put("status", d.get("status"));
            dt.put("description", d.get("description"));
            dtypes.add(dt);
        }
        snap.put("dtypes", dtypes);

        // 5. 术语
        List<Map<String, Object>> terms = new ArrayList<>();
        for (Map<String, Object> t : jdbc.queryForList("SELECT * FROM ont_term ORDER BY id")) {
            Map<String, Object> term = new LinkedHashMap<>();
            term.put("name", t.get("name"));
            term.put("definition", t.get("definition"));
            term.put("synonyms", t.get("synonyms"));
            term.put("relatedObject", t.get("related_object"));
            terms.add(term);
        }
        snap.put("terms", terms);

        // 6. 枚举及其枚举项
        List<Map<String, Object>> enums = new ArrayList<>();
        for (Map<String, Object> e : jdbc.queryForList("SELECT * FROM ont_enum ORDER BY id")) {
            Map<String, Object> en = new LinkedHashMap<>();
            en.put("name", e.get("name"));
            en.put("description", e.get("description"));
            List<String> items = jdbc.queryForList("SELECT item_value FROM ont_enum_item WHERE enum_id = ? ORDER BY sort_order, id",
                    String.class, e.get("id"));
            en.put("items", items);
            enums.add(en);
        }
        snap.put("enums", enums);
        return snap;
    }

    /**
     * 将当前本体快照同步到 Fuseki 的 schema 命名图；失败仅记录警告，不影响元数据保存。
     *
     * <p>内部调用 {@link GraphService#syncSchema}，会先清空再重建 urn:ontology:schema 命名图。
     */
    public void syncSchemaSafe() {
        try {
            graphService.syncSchema(snapshot());
        } catch (Exception e) {
            log.warn("同步本体 schema 到 Fuseki 失败（不影响元数据保存）：{}", e.getMessage());
        }
    }

    /**
     * 启动时将当前本体发布到 Fuseki。
     *
     * <p>若当前版本尚未保存 snapshot_json，则先补写当前快照；随后调用 {@link GraphService#publishSchema}
     * 同时写入 schema 命名图与版本命名图。异常仅记录警告，不阻塞应用启动。
     */
    public void publishCurrentToFuseki() {
        try {
            Map<String, Object> snap = snapshot();
            String version = currentVersion();
            // 仅对缺失快照的当前版本补齐 snapshot_json，避免覆盖已有版本快照
            jdbc.update("UPDATE ont_version SET snapshot_json = ? WHERE is_current = 1 AND (snapshot_json IS NULL OR snapshot_json = '')",
                    JsonUtil.toJson(snap));
            graphService.publishSchema(version, snap);
        } catch (Exception e) {
            log.warn("初始化发布本体到 Fuseki 失败：{}", e.getMessage());
        }
    }

    // ==================== 对象类型 ====================

    /**
     * 查询所有本体对象类型及其属性列表。
     *
     * <p>为兼容前端不同字段命名，返回对象中同时包含 id/code、cn/name、desc/description、
     * attrs/attributes、attrsCount/n 等别名。
     *
     * @return 对象类型列表
     */
    public List<Map<String, Object>> listObjects() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, code, name, parent, source, status, term, description FROM ont_object_type ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            long objectId = ((Number) row.get("id")).longValue();
            String code = String.valueOf(row.get("code"));
            // 读取该对象类型下的属性
            List<Map<String, Object>> attrs = new ArrayList<>();
            for (Map<String, Object> a : jdbc.queryForList(
                    "SELECT attr_key, name, base_type, required_flag, cardinality, rule_expr, description, dtype_name " +
                            "FROM ont_attribute WHERE object_type_id = ? ORDER BY sort_order, id", objectId)) {
                Map<String, Object> attr = new LinkedHashMap<>();
                attr.put("key", a.get("attr_key"));
                attr.put("name", a.get("name"));
                attr.put("type", a.get("base_type"));
                attr.put("req", a.get("required_flag"));
                attr.put("card", a.get("cardinality"));
                attr.put("rule", a.get("rule_expr"));
                attr.put("desc", a.get("description"));
                attr.put("dt", a.get("dtype_name"));
                attrs.add(attr);
            }
            Map<String, Object> obj = new LinkedHashMap<>();
            obj.put("id", code);
            obj.put("code", code);
            obj.put("cn", row.get("name"));
            obj.put("name", row.get("name"));
            obj.put("parent", row.get("parent"));
            obj.put("source", row.get("source"));
            obj.put("status", row.get("status"));
            obj.put("term", row.get("term"));
            obj.put("desc", row.get("description"));
            obj.put("description", row.get("description"));
            obj.put("attrs", attrs);
            obj.put("attributes", attrs);
            obj.put("attrsCount", attrs.size());
            obj.put("n", attrs.size());
            result.add(obj);
        }
        return result;
    }

    /**
     * 判断指定 code 的本体对象类型是否存在。
     *
     * @param code 对象类型英文标识
     * @return 存在返回 true
     */
    public boolean objectExists(String code) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM ont_object_type WHERE code = ?", Integer.class, code);
        return c != null && c > 0;
    }

    /**
     * 新增或更新本体对象类型及其属性集合（按 code 幂等）。
     *
     * <p>字段兼容：code/id、name/cn、desc/description、attributes/attrs；
     * 属性字段兼容 key/attrKey、type/baseType、req/requiredFlag/required、card/cardinality、rule/ruleExpr、
     * desc/description、dt/dtypeName。
     *
     * <p>副作用：写 ont_object_type、全量替换 ont_attribute（先删后插）、调用 {@link #syncSchemaSafe()}
     * 同步 schema 到 Fuseki、记录审计日志。
     *
     * @param body 对象类型与属性数据
     * @return 保存后的对象视图
     * @throws BusinessException code 或名称为空时抛出 42000
     */
    public Map<String, Object> saveObject(Map<String, Object> body) {
        String code = JsonUtil.str(body, "code");
        if (code.isEmpty()) {
            code = JsonUtil.str(body, "id");
        }
        if (code.isEmpty()) {
            throw new BusinessException(42000, "对象类型英文标识不能为空");
        }
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            name = JsonUtil.str(body, "cn");
        }
        if (name.isEmpty()) {
            throw new BusinessException(42000, "对象中文名称不能为空");
        }
        String parent = JsonUtil.str(body, "parent", "物理对象");
        String source = JsonUtil.str(body, "source", "本体建模");
        String status = JsonUtil.str(body, "status", "草稿");
        String term = JsonUtil.str(body, "term");
        String desc = JsonUtil.str(body, "desc");
        if (desc.isEmpty()) {
            desc = JsonUtil.str(body, "description");
        }
        boolean exists = objectExists(code);
        Long objectId;
        if (exists) {
            // 已存在：更新对象类型基础信息
            jdbc.update("UPDATE ont_object_type SET name=?, parent=?, source=?, status=?, term=?, description=? WHERE code=?",
                    name, parent, source, status, term, desc, code);
            objectId = jdbc.queryForObject("SELECT id FROM ont_object_type WHERE code = ?", Long.class, code);
        } else {
            // 不存在：插入并获取自增主键（lambda 中需 effectively final 变量）
            final String fCode = code;
            final String fName = name;
            final String fParent = parent;
            final String fSource = source;
            final String fStatus = status;
            final String fTerm = term;
            final String fDesc = desc;
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO ont_object_type (code, name, parent, source, status, term, description) VALUES (?,?,?,?,?,?,?)",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, fCode);
                ps.setString(2, fName);
                ps.setString(3, fParent);
                ps.setString(4, fSource);
                ps.setString(5, fStatus);
                ps.setString(6, fTerm);
                ps.setString(7, fDesc);
                return ps;
            }, kh);
            // 某些驱动不回传自增键时回查主键
            objectId = kh.getKey() == null ? jdbc.queryForObject("SELECT id FROM ont_object_type WHERE code = ?", Long.class, code) : kh.getKey().longValue();
        }
        // 属性采用全量替换策略：先删除旧属性，再按顺序重新插入
        jdbc.update("DELETE FROM ont_attribute WHERE object_type_id = ?", objectId);
        Object rawAttrs = body.get("attributes");
        if (rawAttrs == null) {
            rawAttrs = body.get("attrs");
        }
        List<Map<String, Object>> attrs = JsonUtil.listOfMaps(rawAttrs);
        int idx = 0;
        for (Map<String, Object> a : attrs) {
            // 属性 key 缺失时使用 attr{序号} 兜底
            String key = JsonUtil.str(a, "key");
            if (key.isEmpty()) {
                key = JsonUtil.str(a, "attrKey");
            }
            if (key.isEmpty()) {
                key = "attr" + idx;
            }
            String attrName = JsonUtil.str(a, "name", key);
            String type = JsonUtil.str(a, "type", "String");
            if (type.isEmpty()) {
                type = JsonUtil.str(a, "baseType", "String");
            }
            // 必填标记：兼容 req / requiredFlag / required 布尔三种写法
            String req = JsonUtil.str(a, "req");
            if (req.isEmpty()) {
                req = JsonUtil.str(a, "requiredFlag");
            }
            if (req.isEmpty()) {
                req = JsonUtil.bool(a, "required", false) ? "是" : "否";
            }
            String card = JsonUtil.str(a, "card", "1:1");
            String rule = JsonUtil.str(a, "rule", "—");
            if (rule.isEmpty()) {
                rule = JsonUtil.str(a, "ruleExpr", "—");
            }
            String attrDesc = JsonUtil.str(a, "desc");
            if (attrDesc.isEmpty()) {
                attrDesc = JsonUtil.str(a, "description");
            }
            String dt = JsonUtil.str(a, "dt");
            if (dt.isEmpty()) {
                dt = JsonUtil.str(a, "dtypeName");
            }
            jdbc.update("INSERT INTO ont_attribute (object_type_id, attr_key, name, base_type, required_flag, cardinality, rule_expr, description, dtype_name, sort_order) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    objectId, key, attrName, type, req, card, rule, attrDesc, dt, idx);
            idx++;
        }
        // 元数据保存后尽力同步 schema 到 Fuseki（失败不影响保存）
        syncSchemaSafe();
        auditService.log(exists ? "更新本体对象" : "新建本体对象", code + " " + name, "成功", "属性 " + attrs.size() + " 项");
        final String savedCode = code;
        return listObjects().stream().filter(o -> savedCode.equals(o.get("code"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除本体对象类型及其属性。
     *
     * <p>删除前校验是否被关系引用（作为起点或终点），若被引用则拒绝删除。
     * 副作用：删除 ont_attribute 与 ont_object_type 对应记录、同步 schema、记录审计日志。
     *
     * @param code 对象类型英文标识
     * @throws BusinessException 被关系引用时抛出 42001
     */
    public void deleteObject(String code) {
        // 校验关系引用：存在以该对象为起点或终点的关系时禁止删除
        Integer rels = jdbc.queryForObject("SELECT COUNT(*) FROM ont_relation WHERE subject_type = ? OR object_type = ?", Integer.class, code, code);
        if (rels != null && rels > 0) {
            throw new BusinessException(42001, "该对象被 " + rels + " 条关系引用，请先删除关联关系");
        }
        Long objectId = null;
        try {
            objectId = jdbc.queryForObject("SELECT id FROM ont_object_type WHERE code = ?", Long.class, code);
        } catch (Exception ignored) {
            // not exists
        }
        if (objectId != null) {
            jdbc.update("DELETE FROM ont_attribute WHERE object_type_id = ?", objectId);
        }
        jdbc.update("DELETE FROM ont_object_type WHERE code = ?", code);
        syncSchemaSafe();
        auditService.log("删除本体对象", code, "成功", "");
    }

    // ==================== 关系 ====================

    /**
     * 查询所有对象关系定义。
     *
     * @return 关系列表，同时提供 id/relationKey、subject/object、card/reversible/rev/desc 等字段
     */
    public List<Map<String, Object>> listRelations() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ont_relation ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> rel = new LinkedHashMap<>();
            rel.put("id", r.get("relation_key"));
            rel.put("relationKey", r.get("relation_key"));
            rel.put("name", r.get("name"));
            rel.put("subject", r.get("subject_type"));
            rel.put("object", r.get("object_type"));
            rel.put("card", r.get("cardinality"));
            rel.put("reversible", ((Number) r.get("reversible")).intValue() == 1);
            rel.put("rev", r.get("reverse_name"));
            rel.put("desc", r.get("description"));
            rel.put("description", r.get("description"));
            rel.put("target", r.get("target"));
            rel.put("status", r.get("status"));
            result.add(rel);
        }
        return result;
    }

    /**
     * 新增或更新对象关系定义。
     *
     * <p>校验：关系名称、起点/终点类型非空，起点/终点对象类型必须已存在；可逆关系必须填写反向名称。
     * 更新判定：传入 existingKey 或 body.relationKey 且数据库中已存在同 relation_key 记录。
     *
     * <p>副作用：写 ont_relation、调用 {@link #syncSchemaSafe()} 同步 Fuseki schema、记录审计日志。
     *
     * @param existingKey 现有关系标识（更新时传入，可为 null 表示按 body 判断）
     * @param body        关系数据，兼容 subject/subjectType、object/objectType、rev/reverseName、card/cardinality 等别名
     * @return 保存后的关系视图
     * @throws BusinessException 名称为空（42002）、起终点为空（42002）、可逆缺反向名（42002）、对象类型不存在（42005）
     */
    public Map<String, Object> saveRelation(String existingKey, Map<String, Object> body) {
        String subject = JsonUtil.str(body, "subject");
        if (subject.isEmpty()) {
            subject = JsonUtil.str(body, "subjectType");
        }
        String object = JsonUtil.str(body, "object");
        if (object.isEmpty()) {
            object = JsonUtil.str(body, "objectType");
        }
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            name = JsonUtil.str(body, "id");
        }
        if (name.isEmpty()) {
            throw new BusinessException(42002, "关系名称不能为空");
        }
        if (subject.isEmpty() || object.isEmpty()) {
            throw new BusinessException(42002, "起点类型与终点类型不能为空");
        }
        // 起终点必须引用已存在的本体对象类型
        if (!objectExists(subject) || !objectExists(object)) {
            throw new BusinessException(42005, "起点或终点对象类型不存在：" + subject + " → " + object);
        }
        boolean reversible = JsonUtil.bool(body, "reversible", true);
        String rev = JsonUtil.str(body, "rev");
        if (rev.isEmpty()) {
            rev = JsonUtil.str(body, "reverseName");
        }
        if (reversible && rev.isEmpty()) {
            throw new BusinessException(42002, "可逆关系必须填写反向名称");
        }
        String card = JsonUtil.str(body, "card", "1:N");
        if (card.isEmpty()) {
            card = JsonUtil.str(body, "cardinality", "1:N");
        }
        String desc = JsonUtil.str(body, "desc");
        if (desc.isEmpty()) {
            desc = JsonUtil.str(body, "description");
        }
        String target = JsonUtil.str(body, "target", "默认建模目标");
        String status = JsonUtil.str(body, "status", "已发布");
        String key = existingKey;
        if (key == null || key.isBlank()) {
            key = JsonUtil.str(body, "relationKey");
        }
        // 若 relation_key 已存在则走更新，否则插入；不存在时生成 rel_{时间戳} 兜底
        boolean updating = key != null && !key.isBlank()
                && jdbc.queryForObject("SELECT COUNT(*) FROM ont_relation WHERE relation_key = ?", Integer.class, key) > 0;
        if (!updating) {
            if (key == null || key.isBlank()) {
                key = "rel_" + System.currentTimeMillis();
            }
            jdbc.update("INSERT INTO ont_relation (relation_key, name, subject_type, object_type, cardinality, reversible, reverse_name, description, target, status) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    key, name, subject, object, card, reversible ? 1 : 0, reversible ? rev : "", desc, target, status);
        } else {
            jdbc.update("UPDATE ont_relation SET name=?, subject_type=?, object_type=?, cardinality=?, reversible=?, reverse_name=?, description=?, target=?, status=? WHERE relation_key=?",
                    name, subject, object, card, reversible ? 1 : 0, reversible ? rev : "", desc, target, status, key);
        }
        syncSchemaSafe();
        auditService.log(updating ? "更新对象关系" : "新增对象关系", name, "成功", subject + " -> " + object);
        final String savedKey = key;
        return listRelations().stream().filter(r -> savedKey.equals(r.get("relationKey"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除对象关系并同步 schema。
     *
     * @param key 关系标识（relation_key）
     */
    public void deleteRelation(String key) {
        jdbc.update("DELETE FROM ont_relation WHERE relation_key = ?", key);
        syncSchemaSafe();
        auditService.log("删除对象关系", key, "成功", "");
    }

    // ==================== 规则 ====================

    /**
     * 查询所有本体约束规则。
     *
     * @return 规则列表，包含 id、name、type、expr、level、on（是否启用）、axType、domain、range、drCond、join、fail、desc
     */
    public List<Map<String, Object>> listRules() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ont_rule ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> rule = new LinkedHashMap<>();
            rule.put("id", r.get("id"));
            rule.put("name", r.get("name"));
            rule.put("type", r.get("rule_type"));
            rule.put("expr", r.get("expression"));
            rule.put("level", r.get("level"));
            rule.put("on", ((Number) r.get("enabled")).intValue() == 1);
            rule.put("axType", r.get("ax_type"));
            rule.put("domain", r.get("domain_type"));
            rule.put("range", r.get("range_type"));
            rule.put("drCond", r.get("dr_cond"));
            rule.put("join", r.get("join_type"));
            rule.put("fail", r.get("fail_msg"));
            rule.put("desc", r.get("description"));
            result.add(rule);
        }
        return result;
    }

    /**
     * 新增或更新本体约束规则。
     *
     * <p>兼容两套字段名：type/ruleType、expr/expression、on/enabled、domain/domainType、
     * range/rangeType、fail/failMsg、desc/description。
     *
     * <p>副作用：写 ont_rule、调用 {@link #syncSchemaSafe()}、记录审计日志。
     *
     * @param existingId 现有规则主键，大于 0 表示更新
     * @param body       规则数据
     * @return 保存后的规则视图
     * @throws BusinessException 规则名称为空时抛出 42003
     */
    public Map<String, Object> saveRule(long existingId, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            name = JsonUtil.str(body, "id");
        }
        if (name.isEmpty()) {
            throw new BusinessException(42003, "规则名称不能为空");
        }
        String type = JsonUtil.str(body, "type", "模型公理");
        if (type.isEmpty()) {
            type = JsonUtil.str(body, "ruleType", "模型公理");
        }
        String expr = JsonUtil.str(body, "expr");
        if (expr.isEmpty()) {
            expr = JsonUtil.str(body, "expression");
        }
        String level = JsonUtil.str(body, "level", "warn");
        boolean enabled = JsonUtil.bool(body, "on", JsonUtil.bool(body, "enabled", true));
        String axType = JsonUtil.str(body, "axType");
        String domain = JsonUtil.str(body, "domain");
        if (domain.isEmpty()) {
            domain = JsonUtil.str(body, "domainType");
        }
        String range = JsonUtil.str(body, "range");
        if (range.isEmpty()) {
            range = JsonUtil.str(body, "rangeType");
        }
        String drCond = JsonUtil.str(body, "drCond");
        String join = JsonUtil.str(body, "join", "AND");
        String fail = JsonUtil.str(body, "fail");
        if (fail.isEmpty()) {
            fail = JsonUtil.str(body, "failMsg");
        }
        String desc = JsonUtil.str(body, "desc");
        if (desc.isEmpty()) {
            desc = JsonUtil.str(body, "description");
        }
        if (existingId > 0) {
            jdbc.update("UPDATE ont_rule SET name=?, rule_type=?, expression=?, level=?, enabled=?, ax_type=?, domain_type=?, range_type=?, dr_cond=?, join_type=?, fail_msg=?, description=? WHERE id=?",
                    name, type, expr, level, enabled ? 1 : 0, axType, domain, range, drCond, join, fail, desc, existingId);
        } else {
            jdbc.update("INSERT INTO ont_rule (name, rule_type, expression, level, enabled, ax_type, domain_type, range_type, dr_cond, join_type, fail_msg, description) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    name, type, expr, level, enabled ? 1 : 0, axType, domain, range, drCond, join, fail, desc);
        }
        syncSchemaSafe();
        auditService.log(existingId > 0 ? "更新约束规则" : "新增约束规则", name, "成功", expr);
        final String savedName = name;
        return listRules().stream().filter(r -> savedName.equals(r.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除约束规则。
     *
     * @param id 规则主键
     */
    public void deleteRule(long id) {
        jdbc.update("DELETE FROM ont_rule WHERE id = ?", id);
        auditService.log("删除约束规则", String.valueOf(id), "成功", "");
    }

    /**
     * 启用或停用约束规则。
     *
     * @param id      规则主键
     * @param enabled 目标启用状态
     * @return 更新后的规则视图
     */
    public Map<String, Object> toggleRule(long id, boolean enabled) {
        jdbc.update("UPDATE ont_rule SET enabled = ? WHERE id = ?", enabled ? 1 : 0, id);
        auditService.log(enabled ? "启用约束规则" : "停用约束规则", String.valueOf(id), "成功", "");
        return listRules().stream().filter(r -> ((Number) r.get("id")).longValue() == id).findFirst().orElse(new LinkedHashMap<>());
    }

    // ==================== 业务数据类型 ====================

    /**
     * 查询所有业务数据类型，并统计每个类型被属性引用的次数（按 ont_attribute.dtype_name 匹配）。
     *
     * @return 数据类型列表，包含 refCount（引用数）
     */
    public List<Map<String, Object>> listDtypes() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ont_dtype ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> d : rows) {
            // 统计属性表中引用该数据类型名称的属性数量
            Integer ref = jdbc.queryForObject("SELECT COUNT(*) FROM ont_attribute WHERE dtype_name = ?", Integer.class, d.get("name"));
            Map<String, Object> dt = new LinkedHashMap<>();
            dt.put("id", d.get("id"));
            dt.put("code", d.get("code"));
            dt.put("name", d.get("name"));
            dt.put("base", d.get("base_type"));
            dt.put("unit", d.get("unit"));
            dt.put("totalDigits", d.get("total_digits"));
            dt.put("precision", d.get("precision_num"));
            dt.put("min", d.get("min_val"));
            dt.put("max", d.get("max_val"));
            dt.put("minLen", d.get("min_len"));
            dt.put("maxLen", d.get("max_len"));
            dt.put("regex", d.get("regex_expr"));
            dt.put("dateFormat", d.get("date_format"));
            dt.put("format", d.get("format_name"));
            dt.put("enumType", d.get("enum_type"));
            dt.put("enumSource", d.get("enum_source"));
            dt.put("status", d.get("status"));
            dt.put("desc", d.get("description"));
            dt.put("refCount", ref == null ? 0 : ref);
            result.add(dt);
        }
        return result;
    }

    /**
     * 新增或更新业务数据类型。
     *
     * <p>校验规则：名称必填；当总精度和小数位均可解析为数字时，要求小数位不大于总精度；
     * 校验格式为「自定义正则表达式」时必须填写正则；code 为空时按 DT-{序号} 自动生成。
     *
     * @param existingId 现有数据类型主键，大于 0 表示更新
     * @param body       数据类型配置
     * @return 保存后的数据类型视图
     * @throws BusinessException 名称/精度/正则校验失败时抛出 42006
     */
    public Map<String, Object> saveDtype(long existingId, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(42006, "业务数据名称不能为空");
        }
        String base = JsonUtil.str(body, "base", "String");
        String totalDigits = JsonUtil.str(body, "totalDigits");
        String precision = JsonUtil.str(body, "precision");
        if (!totalDigits.isEmpty() && !precision.isEmpty()) {
            try {
                if (Double.parseDouble(precision) > Double.parseDouble(totalDigits)) {
                    throw new BusinessException(42006, "小数位数不能大于总精度");
                }
            } catch (NumberFormatException ignored) {
                // 非数字配置按原样保存
            }
        }
        String format = JsonUtil.str(body, "format", "无校验");
        String regex = JsonUtil.str(body, "regex");
        if ("自定义正则表达式".equals(format) && regex.isEmpty()) {
            throw new BusinessException(42006, "自定义正则校验需填写正则表达式");
        }
        String code = JsonUtil.str(body, "code");
        if (code.isEmpty()) {
            // 未指定编码时按现有数量 + 1 生成 DT-XX 形式编码
            code = "DT-" + String.format("%02d", count("ont_dtype") + 1);
        }
        if (existingId > 0) {
            jdbc.update("UPDATE ont_dtype SET code=?, name=?, base_type=?, unit=?, total_digits=?, precision_num=?, min_val=?, max_val=?, min_len=?, max_len=?, regex_expr=?, date_format=?, format_name=?, enum_type=?, enum_source=?, status=?, description=? WHERE id=?",
                    code, name, base, JsonUtil.str(body, "unit"), totalDigits, precision,
                    JsonUtil.str(body, "min"), JsonUtil.str(body, "max"), JsonUtil.str(body, "minLen"), JsonUtil.str(body, "maxLen"),
                    regex, JsonUtil.str(body, "dateFormat"), format, JsonUtil.str(body, "enumType"),
                    JsonUtil.str(body, "enumSource", "当前项目"), JsonUtil.str(body, "status", "启用"),
                    JsonUtil.str(body, "desc"), existingId);
        } else {
            jdbc.update("INSERT INTO ont_dtype (code, name, base_type, unit, total_digits, precision_num, min_val, max_val, min_len, max_len, regex_expr, date_format, format_name, enum_type, enum_source, status, description) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    code, name, base, JsonUtil.str(body, "unit"), totalDigits, precision,
                    JsonUtil.str(body, "min"), JsonUtil.str(body, "max"), JsonUtil.str(body, "minLen"), JsonUtil.str(body, "maxLen"),
                    regex, JsonUtil.str(body, "dateFormat"), format, JsonUtil.str(body, "enumType"),
                    JsonUtil.str(body, "enumSource", "当前项目"), JsonUtil.str(body, "status", "启用"),
                    JsonUtil.str(body, "desc"));
        }
        auditService.log(existingId > 0 ? "更新业务数据类型" : "新增业务数据类型", name, "成功", base);
        return listDtypes().stream().filter(d -> name.equals(d.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除业务数据类型；若仍被属性引用则禁止删除。
     *
     * @param id 数据类型主键
     * @throws BusinessException 被属性引用时抛出 42007
     */
    public void deleteDtype(long id) {
        List<String> names = jdbc.queryForList("SELECT name FROM ont_dtype WHERE id = ?", String.class, id);
        if (!names.isEmpty()) {
            // 按数据类型名称统计属性引用数
            Integer ref = jdbc.queryForObject("SELECT COUNT(*) FROM ont_attribute WHERE dtype_name = ?", Integer.class, names.get(0));
            if (ref != null && ref > 0) {
                throw new BusinessException(42007, "该业务数据类型被 " + ref + " 个属性引用，无法删除");
            }
        }
        jdbc.update("DELETE FROM ont_dtype WHERE id = ?", id);
        auditService.log("删除业务数据类型", String.valueOf(id), "成功", "");
    }

    // ==================== 术语 / 枚举 ====================

    /**
     * 查询所有业务术语。
     *
     * @return 术语列表，字段别名 def=definition、syn=synonyms、obj=related_object
     */
    public List<Map<String, Object>> listTerms() {
        return jdbc.queryForList("SELECT id, name, definition AS def, synonyms AS syn, related_object AS obj FROM ont_term ORDER BY id");
    }

    /**
     * 新增或更新业务术语。
     *
     * <p>兼容字段别名：def/definition、syn/synonyms、obj/relatedObject。
     *
     * @param existingId 现有术语主键，大于 0 表示更新
     * @param body       术语数据
     * @return 保存后的术语视图
     * @throws BusinessException 名称为空时抛出 42008
     */
    public Map<String, Object> saveTerm(long existingId, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(42008, "术语名称不能为空");
        }
        String def = JsonUtil.str(body, "def");
        if (def.isEmpty()) {
            def = JsonUtil.str(body, "definition");
        }
        String syn = JsonUtil.str(body, "syn");
        if (syn.isEmpty()) {
            syn = JsonUtil.str(body, "synonyms");
        }
        String obj = JsonUtil.str(body, "obj");
        if (obj.isEmpty()) {
            obj = JsonUtil.str(body, "relatedObject");
        }
        if (existingId > 0) {
            jdbc.update("UPDATE ont_term SET name=?, definition=?, synonyms=?, related_object=? WHERE id=?", name, def, syn, obj, existingId);
        } else {
            jdbc.update("INSERT INTO ont_term (name, definition, synonyms, related_object) VALUES (?,?,?,?)", name, def, syn, obj);
        }
        auditService.log(existingId > 0 ? "更新术语" : "新增术语", name, "成功", "");
        return listTerms().stream().filter(t -> name.equals(t.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除业务术语。
     *
     * @param id 术语主键
     */
    public void deleteTerm(long id) {
        jdbc.update("DELETE FROM ont_term WHERE id = ?", id);
        auditService.log("删除术语", String.valueOf(id), "成功", "");
    }

    /**
     * 查询所有枚举及其枚举项。
     *
     * @return 枚举列表，items 与 values 为同一枚举值列表的别名
     */
    public List<Map<String, Object>> listEnums() {
        List<Map<String, Object>> enums = jdbc.queryForList("SELECT id, name, description FROM ont_enum ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> e : enums) {
            List<String> items = jdbc.queryForList("SELECT item_value FROM ont_enum_item WHERE enum_id = ? ORDER BY sort_order, id",
                    String.class, e.get("id"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.get("id"));
            m.put("name", e.get("name"));
            m.put("description", e.get("description"));
            m.put("items", items);
            m.put("values", items);
            result.add(m);
        }
        return result;
    }

    /**
     * 新增或更新枚举及其枚举项（枚举项全量替换）。
     *
     * <p>items 支持 List（去空去空白）或字符串（按中英文逗号、换行拆分）；兼容 values 字段别名。
     * 更新时先更新 ont_enum 主记录，再删除并重建 ont_enum_item。
     *
     * @param existingId 现有枚举主键，大于 0 表示更新
     * @param body       枚举数据
     * @return 保存后的枚举视图
     * @throws BusinessException 名称为空时抛出 42009
     */
    public Map<String, Object> saveEnum(long existingId, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(42009, "枚举名称不能为空");
        }
        // 解析枚举值列表：兼容 List 与分隔字符串两种输入
        List<String> items = new ArrayList<>();
        Object raw = body.get("items");
        if (raw == null) {
            raw = body.get("values");
        }
        if (raw instanceof List<?>) {
            for (Object item : (List<?>) raw) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    items.add(String.valueOf(item).trim());
                }
            }
        } else if (raw instanceof String) {
            for (String s : String.valueOf(raw).split("[,，\\n]")) {
                if (!s.isBlank()) {
                    items.add(s.trim());
                }
            }
        }
        long enumId = existingId;
        if (existingId > 0) {
            jdbc.update("UPDATE ont_enum SET name=?, description=? WHERE id=?", name, JsonUtil.str(body, "description"), existingId);
        } else {
            // 新增枚举并获取自增主键
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("INSERT INTO ont_enum (name, description) VALUES (?,?)", Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, name);
                ps.setString(2, JsonUtil.str(body, "description"));
                return ps;
            }, kh);
            enumId = kh.getKey() == null ? 0 : kh.getKey().longValue();
        }
        // 枚举项全量替换
        jdbc.update("DELETE FROM ont_enum_item WHERE enum_id = ?", enumId);
        int idx = 0;
        for (String item : items) {
            jdbc.update("INSERT INTO ont_enum_item (enum_id, item_value, sort_order) VALUES (?,?,?)", enumId, item, idx++);
        }
        auditService.log(existingId > 0 ? "更新枚举" : "新增枚举", name, "成功", "枚举值 " + items.size() + " 项");
        return listEnums().stream().filter(e -> name.equals(e.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除枚举及其全部枚举项。
     *
     * @param id 枚举主键
     */
    public void deleteEnum(long id) {
        jdbc.update("DELETE FROM ont_enum_item WHERE enum_id = ?", id);
        jdbc.update("DELETE FROM ont_enum WHERE id = ?", id);
        auditService.log("删除枚举", String.valueOf(id), "成功", "");
    }

    // ==================== AI 辅助建模 ====================

    /**
     * 调用 AI 服务生成本体建模建议。
     *
     * <p>将业务描述与当前已有的对象 code 列表、关系名称列表一并发送到 AI 服务
     * {@code POST /api/ai/ontology/suggest}，并携带 trace_id 便于链路追踪。
     *
     * @param body 请求体，需包含 description（业务描述）
     * @return AI 服务返回的建议结果（转换为 Map）
     * @throws BusinessException 业务描述为空时抛出 42020
     */
    public Map<String, Object> aiSuggest(Map<String, Object> body) {
        String description = JsonUtil.str(body, "description");
        if (description.isEmpty()) {
            throw new BusinessException(42020, "请填写业务描述");
        }
        // 汇总已有对象与关系，作为上下文避免 AI 重复建议
        List<String> existingObjects = jdbc.queryForList("SELECT code FROM ont_object_type ORDER BY id", String.class);
        List<String> existingRelations = jdbc.queryForList("SELECT name FROM ont_relation ORDER BY id", String.class);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("description", description);
        payload.put("existing_objects", existingObjects);
        payload.put("existing_relations", existingRelations);
        payload.put("trace_id", ContextUtil.traceId());
        JsonNode node = aiClient.postJson("/api/ai/ontology/suggest", payload);
        Map<String, Object> result = JsonUtil.mapper().convertValue(node, Map.class);
        auditService.log("AI 辅助建模", "生成本体建议", "成功", "描述长度 " + description.length());
        return result;
    }

    /**
     * 采纳 AI 建模建议：批量创建对象类型、关系与规则（均做去重与存在性校验）。
     *
     * <p>处理规则：
     * <ul>
     *   <li>对象：code 已存在则跳过，否则调用 {@link #saveObject} 创建</li>
     *   <li>关系：名称、起终点非空且起终点对象存在且关系名未重复时，以「草稿」状态、不可逆、目标「AI 辅助建模」创建</li>
     *   <li>规则：名称非空且未重复时，默认启用并调用 {@link #saveRule} 创建</li>
     * </ul>
     *
     * @param body 包含 objects、relations、rules 列表的建议结果
     * @return 统计结果：objectsAdded、relationsAdded、rulesAdded
     */
    public Map<String, Object> applyAiSuggestions(Map<String, Object> body) {
        int objectsAdded = 0;
        int relationsAdded = 0;
        int rulesAdded = 0;
        // 1. 创建对象类型（跳过 code 为空或已存在的）
        for (Map<String, Object> o : JsonUtil.listOfMaps(body.get("objects"))) {
            String code = JsonUtil.str(o, "code");
            if (code.isEmpty()) {
                code = JsonUtil.str(o, "id");
            }
            if (code.isEmpty() || objectExists(code)) {
                continue;
            }
            Map<String, Object> obj = new LinkedHashMap<>(o);
            obj.put("code", code);
            if (JsonUtil.str(obj, "name").isEmpty()) {
                obj.put("name", JsonUtil.str(obj, "cn", code));
            }
            saveObject(obj);
            objectsAdded++;
        }
        // 2. 创建关系（需起终点对象已存在且关系名未重复）
        for (Map<String, Object> r : JsonUtil.listOfMaps(body.get("relations"))) {
            String name = JsonUtil.str(r, "name");
            if (name.isEmpty()) {
                name = JsonUtil.str(r, "id");
            }
            String subject = JsonUtil.str(r, "subject");
            if (subject.isEmpty()) {
                subject = JsonUtil.str(r, "subjectType");
            }
            String object = JsonUtil.str(r, "object");
            if (object.isEmpty()) {
                object = JsonUtil.str(r, "objectType");
            }
            if (name.isEmpty() || subject.isEmpty() || object.isEmpty()) {
                continue;
            }
            Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM ont_relation WHERE name = ?", Integer.class, name);
            if (exists != null && exists > 0) {
                continue;
            }
            if (!objectExists(subject) || !objectExists(object)) {
                continue;
            }
            Map<String, Object> rel = new LinkedHashMap<>();
            rel.put("name", name);
            rel.put("subject", subject);
            rel.put("object", object);
            rel.put("card", JsonUtil.str(r, "card", "1:N"));
            rel.put("reversible", false);
            rel.put("desc", JsonUtil.str(r, "desc"));
            rel.put("target", "AI 辅助建模");
            rel.put("status", "草稿");
            saveRelation(null, rel);
            relationsAdded++;
        }
        // 3. 创建约束规则（跳过名称为空或已存在的）
        for (Map<String, Object> r : JsonUtil.listOfMaps(body.get("rules"))) {
            String name = JsonUtil.str(r, "name");
            if (name.isEmpty()) {
                name = JsonUtil.str(r, "id");
            }
            if (name.isEmpty()) {
                continue;
            }
            Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM ont_rule WHERE name = ?", Integer.class, name);
            if (exists != null && exists > 0) {
                continue;
            }
            Map<String, Object> rule = new LinkedHashMap<>(r);
            rule.put("name", name);
            rule.put("type", JsonUtil.str(r, "type", "模型公理"));
            rule.put("expr", JsonUtil.str(r, "expr", JsonUtil.str(r, "expression")));
            rule.put("on", true);
            saveRule(0, rule);
            rulesAdded++;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("objectsAdded", objectsAdded);
        result.put("relationsAdded", relationsAdded);
        result.put("rulesAdded", rulesAdded);
        return result;
    }
}
