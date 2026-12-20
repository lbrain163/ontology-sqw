package com.ontology.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.client.MinioClientService;
import com.ontology.platform.client.TikaClient;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识抽取服务。
 *
 * <p>职责：管理抽取任务（结构化/非结构化），执行抽取并生成待复核候选（实体/关系），
 * 支持人工复核候选：通过后将实体节点或关系边写入租户图谱 ABox，驳回则标记已驳回；
 * 同时提供任务日志、候选列表与统计。
 *
 * <p>抽取模式：
 * <ul>
 *   <li>结构化抽取：绑定数据源与源表（或样例数据行），按字段映射将每行转换为实体候选</li>
 *   <li>非结构化抽取：读取配置文本或从 MinIO 下载文件经 Tika 解析，调用 AI 服务 /api/ai/extract 抽取实体与关系</li>
 * </ul>
 *
 * <p>主要依赖：
 * <ul>
 *   <li>{@link JdbcTemplate}：读写 ext_task、ext_candidate、ext_log、ds_datasource、ds_mapping、ont_object_type</li>
 *   <li>{@link AiServiceClient}：调用 AI 服务 /api/ai/extract</li>
 *   <li>{@link GraphService}：复核通过时写入 ABox 节点/边（并触发本体关系与类型校验）</li>
 *   <li>{@link MinioClientService}、{@link TikaClient}：非结构化抽取时读取并解析文件</li>
 *   <li>{@link AuditService}：记录抽取任务与复核操作审计日志</li>
 *   <li>{@link DataSourceService}：结构化抽取时按数据源配置读取数据行</li>
 * </ul>
 */
@Service
public class ExtractionService {

    private static final Logger log = LoggerFactory.getLogger(ExtractionService.class);
    /** 平台元数据库访问模板 */
    private final JdbcTemplate jdbc;
    /** AI 服务客户端：非结构化抽取 */
    private final AiServiceClient aiClient;
    /** 图谱服务：复核通过后写入图谱 */
    private final GraphService graphService;
    /** MinIO 服务：读取待抽取文件 */
    private final MinioClientService minioService;
    /** Tika 文档解析客户端 */
    private final TikaClient tikaClient;
    /** 审计日志服务 */
    private final AuditService auditService;
    /** 数据源服务：结构化抽取读取源表数据 */
    private final DataSourceService dataSourceService;

    /**
     * 构造注入依赖。
     *
     * @param jdbc              平台元数据库 JdbcTemplate
     * @param aiClient          AI 服务客户端
     * @param graphService      图谱服务
     * @param minioService      MinIO 服务
     * @param tikaClient        Tika 解析客户端
     * @param auditService      审计日志服务
     * @param dataSourceService 数据源服务
     */
    public ExtractionService(JdbcTemplate jdbc, AiServiceClient aiClient, GraphService graphService,
                             MinioClientService minioService, TikaClient tikaClient, AuditService auditService,
                             DataSourceService dataSourceService) {
        this.jdbc = jdbc;
        this.aiClient = aiClient;
        this.graphService = graphService;
        this.minioService = minioService;
        this.tikaClient = tikaClient;
        this.auditService = auditService;
        this.dataSourceService = dataSourceService;
    }

    /**
     * 查询所有抽取任务列表。
     *
     * @return 任务视图列表，包含 config（解析后的配置 JSON）、sourceTable、mappingId 等
     */
    public List<Map<String, Object>> listTasks() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT *, DATE_FORMAT(last_run_at, '%Y-%m-%d %H:%i:%s') AS last_run_fmt FROM ext_task ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("type", r.get("task_type"));
            m.put("sourceId", r.get("source_id"));
            m.put("source", r.get("source_name"));
            m.put("target", r.get("target_entities"));
            m.put("status", r.get("status"));
            m.put("lastRun", r.get("last_run_fmt") == null ? "" : r.get("last_run_fmt"));
            m.put("records", r.get("records_count"));
            // 解析任务配置 JSON，并提取常用的 sourceTable/mappingId 便于前端直接使用
            Map<String, Object> cfg = JsonUtil.parseMap(String.valueOf(r.get("config_json") == null ? "" : r.get("config_json")));
            m.put("config", cfg);
            m.put("sourceTable", JsonUtil.str(cfg, "sourceTable", JsonUtil.str(cfg, "table", "")));
            m.put("mappingId", JsonUtil.lng(cfg, "mappingId", 0));
            result.add(m);
        }
        return result;
    }

    /**
     * 按主键读取单个抽取任务视图。
     *
     * @param id 任务主键
     * @return 任务视图
     * @throws BusinessException 任务不存在时抛出 46000
     */
    private Map<String, Object> taskMap(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT *, DATE_FORMAT(last_run_at, '%Y-%m-%d %H:%i:%s') AS last_run_fmt FROM ext_task WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(46000, "抽取任务不存在");
        }
        Map<String, Object> r = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("name", r.get("name"));
        m.put("type", r.get("task_type"));
        m.put("sourceId", r.get("source_id"));
        m.put("source", r.get("source_name"));
        m.put("target", r.get("target_entities"));
        m.put("status", r.get("status"));
        m.put("lastRun", r.get("last_run_fmt") == null ? "" : r.get("last_run_fmt"));
        m.put("records", r.get("records_count"));
        Map<String, Object> cfg = JsonUtil.parseMap(String.valueOf(r.get("config_json") == null ? "" : r.get("config_json")));
        m.put("config", cfg);
        m.put("sourceTable", JsonUtil.str(cfg, "sourceTable", JsonUtil.str(cfg, "table", "")));
        m.put("mappingId", JsonUtil.lng(cfg, "mappingId", 0));
        return m;
    }

    /**
     * 新增或更新抽取任务。
     *
     * <p>config 支持直接传对象/字符串；若未传 config，则将顶层 sampleText、sampleRows 包装进 config。
     * 新增任务默认状态为「待执行」。
     *
     * @param id   任务主键，大于 0 表示更新
     * @param body 任务数据：name、type（默认「结构化」）、sourceId、source、target、config
     * @return 保存后的任务视图
     * @throws BusinessException 任务名称为空时抛出 46001
     */
    public Map<String, Object> saveTask(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(46001, "抽取任务名称不能为空");
        }
        String type = JsonUtil.str(body, "type", "结构化");
        long sourceId = JsonUtil.lng(body, "sourceId", 0);
        String sourceName = JsonUtil.str(body, "source", "");
        String target = JsonUtil.str(body, "target", "");
        Object configObj = body.get("config");
        if (configObj == null) {
            // 兼容顶层直接传样例文本/样例行的写法，统一收敛到 config 中
            configObj = new LinkedHashMap<String, Object>();
            if (body.get("sampleText") != null) {
                ((Map<String, Object>) configObj).put("sampleText", body.get("sampleText"));
            }
            if (body.get("sampleRows") != null) {
                ((Map<String, Object>) configObj).put("sampleRows", body.get("sampleRows"));
            }
        }
        String configJson = configObj instanceof String ? String.valueOf(configObj) : JsonUtil.toJson(configObj);
        if (id > 0) {
            jdbc.update("UPDATE ext_task SET name=?, task_type=?, source_id=?, source_name=?, target_entities=?, config_json=? WHERE id=?",
                    name, type, sourceId > 0 ? sourceId : null, sourceName, target, configJson, id);
        } else {
            jdbc.update("INSERT INTO ext_task (name, task_type, source_id, source_name, target_entities, status, config_json) VALUES (?,?,?,?,?,?,?)",
                    name, type, sourceId > 0 ? sourceId : null, sourceName, target, "待执行", configJson);
        }
        auditService.log(id > 0 ? "更新抽取任务" : "新建抽取任务", name, "成功", type);
        // 按名称回查最新记录 ID（新增场景下用于返回）
        List<Long> ids = jdbc.queryForList("SELECT id FROM ext_task WHERE name = ? ORDER BY id DESC LIMIT 1", Long.class, name);
        return taskMap(ids.isEmpty() ? id : ids.get(0));
    }

    /**
     * 删除抽取任务及其候选记录与日志。
     *
     * <p>副作用：依次删除 ext_candidate、ext_log、ext_task 中关联记录。
     *
     * @param id 任务主键
     */
    public void deleteTask(long id) {
        jdbc.update("DELETE FROM ext_candidate WHERE task_id = ?", id);
        jdbc.update("DELETE FROM ext_log WHERE task_id = ?", id);
        jdbc.update("DELETE FROM ext_task WHERE id = ?", id);
        auditService.log("删除抽取任务", String.valueOf(id), "成功", "");
    }

    /**
     * 查询抽取日志（可按任务过滤），关联任务名，按 id 倒序取最近 100 条。
     *
     * @param taskId 任务主键，为 null 或 &lt;= 0 时查询全部
     * @return 日志列表
     */
    public List<Map<String, Object>> listLogs(Long taskId) {
        StringBuilder sql = new StringBuilder(
                "SELECT l.id, l.task_id AS taskId, l.event, l.message, l.records_count AS records, " +
                        "DATE_FORMAT(l.created_at, '%Y-%m-%d %H:%i:%s') AS createdAt, t.name AS taskName " +
                        "FROM ext_log l LEFT JOIN ext_task t ON l.task_id = t.id ");
        List<Object> args = new ArrayList<>();
        if (taskId != null && taskId > 0) {
            sql.append("WHERE l.task_id = ? ");
            args.add(taskId);
        }
        sql.append("ORDER BY l.id DESC LIMIT 100");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 查询抽取候选列表（可按任务与状态过滤），按 id 倒序最多 200 条。
     *
     * @param taskId 任务主键，为 null 或 &lt;= 0 表示不过滤
     * @param status 候选状态（null、空或 all 表示不过滤）
     * @return 候选视图列表，包含 type、name、objectType、subject/predicate/object、attributes、confidence 等
     */
    public List<Map<String, Object>> listCandidates(Long taskId, String status) {
        StringBuilder sql = new StringBuilder(
                "SELECT c.*, t.name AS task_name, DATE_FORMAT(c.created_at, '%Y-%m-%d %H:%i:%s') AS created_fmt " +
                        "FROM ext_candidate c LEFT JOIN ext_task t ON c.task_id = t.id WHERE 1=1 ");
        List<Object> args = new ArrayList<>();
        if (taskId != null && taskId > 0) {
            sql.append("AND c.task_id = ? ");
            args.add(taskId);
        }
        if (status != null && !status.isBlank() && !"all".equals(status)) {
            sql.append("AND c.status = ? ");
            args.add(status);
        }
        sql.append("ORDER BY c.id DESC LIMIT 200");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("taskId", r.get("task_id"));
            m.put("taskName", r.get("task_name"));
            m.put("type", r.get("candidate_type"));
            m.put("name", r.get("name"));
            m.put("objectType", r.get("object_type"));
            m.put("subject", r.get("subject"));
            m.put("predicate", r.get("predicate"));
            m.put("object", r.get("object_name"));
            m.put("attributes", JsonUtil.parseMap(String.valueOf(r.get("attributes_json") == null ? "" : r.get("attributes_json"))));
            m.put("confidence", r.get("confidence"));
            m.put("status", r.get("status"));
            m.put("sourceText", r.get("source_text"));
            m.put("createdAt", r.get("created_fmt"));
            result.add(m);
        }
        return result;
    }

    /**
     * 执行抽取任务：按任务类型分发到结构化/非结构化抽取，并维护任务状态与日志。
     *
     * <p>状态流转：运行中 -> 成功时「待复核」（记录 records_count 与 last_run_at）；失败时「失败」。
     * 每次执行写入 ext_log（任务启动 / 抽取完成 / 抽取失败）并记录审计日志。
     * 业务异常原样抛出，其他异常包装为 46002。
     *
     * @param taskId 任务主键
     * @return 执行后的任务视图
     * @throws BusinessException 任务不存在（46000）或抽取失败（业务异常/46002）
     */
    public Map<String, Object> runTask(long taskId) {
        Map<String, Object> task = taskMap(taskId);
        String name = String.valueOf(task.get("name"));
        String type = String.valueOf(task.get("type"));
        jdbc.update("UPDATE ext_task SET status = '运行中' WHERE id = ?", taskId);
        jdbc.update("INSERT INTO ext_log (task_id, event, message, records_count) VALUES (?,?,?,0)", taskId, "任务启动", "开始执行抽取任务");
        try {
            int records;
            // 根据任务类型选择抽取策略：类型含「结构化」走结构化，否则走非结构化
            if (type.contains("结构化")) {
                records = runStructured(taskId, task);
            } else {
                records = runUnstructured(taskId, task);
            }
            jdbc.update("UPDATE ext_task SET status = '待复核', records_count = ?, last_run_at = NOW() WHERE id = ?", records, taskId);
            jdbc.update("INSERT INTO ext_log (task_id, event, message, records_count) VALUES (?,?,?,?)",
                    taskId, "抽取完成", "生成候选 " + records + " 条，等待人工复核", records);
            auditService.log("执行抽取任务", name, "成功", "生成候选 " + records + " 条");
            return taskMap(taskId);
        } catch (BusinessException e) {
            // 业务异常：记录失败状态与日志后原样抛出
            jdbc.update("UPDATE ext_task SET status = '失败', last_run_at = NOW() WHERE id = ?", taskId);
            jdbc.update("INSERT INTO ext_log (task_id, event, message, records_count) VALUES (?,?,?,0)",
                    taskId, "抽取失败", e.getMessage());
            auditService.log("执行抽取任务", name, "失败", e.getMessage());
            throw e;
        } catch (Exception e) {
            // 非预期异常：记录错误日志、更新任务状态，并包装为业务异常抛出
            log.error("extract task failed id={}", taskId, e);
            jdbc.update("UPDATE ext_task SET status = '失败', last_run_at = NOW() WHERE id = ?", taskId);
            jdbc.update("INSERT INTO ext_log (task_id, event, message, records_count) VALUES (?,?,?,0)",
                    taskId, "抽取失败", String.valueOf(e.getMessage()));
            auditService.log("执行抽取任务", name, "失败", String.valueOf(e.getMessage()));
            throw new BusinessException(46002, "抽取任务执行失败：" + e.getMessage());
        }
    }

    /**
     * 执行结构化抽取：读取源表数据行（或样例行），按字段映射转换属性并逐行生成实体候选。
     *
     * <p>数据来源二选一：
     * <ul>
     *   <li>绑定数据源且配置 sourceTable：调用 {@link DataSourceService#queryRows} 真实读取（limit 限制 1~2000，默认 200）</li>
     *   <li>未绑定数据源/源表：使用 config.sampleRows 样例数据行</li>
     * </ul>
     * 目标对象类型取任务 target 的第一个值（默认 Device），若绑定了映射则以映射的 target_object 为准；
     * 字段映射优先取映射配置，其次 config.mappings，均无时使用源行字段名一一对应。
     * 每条源行写入一条 ext_candidate（candidate_type=entity，置信度 0.950，状态「待复核」），
     * 名称按 attributes.name > row.name > attributes.code > row.code > {objectType}-{行号} 顺序取值。
     *
     * @param taskId 任务主键
     * @param task   任务视图
     * @return 生成的候选数量（源数据为空时返回 0）
     * @throws BusinessException 数据源不存在（46004）或缺少数据源/样例数据（46005）
     */
    private int runStructured(long taskId, Map<String, Object> task) {
        Map<String, Object> config = JsonUtil.asMap(task.get("config"));
        String target = String.valueOf(task.getOrDefault("target", ""));
        String[] targets = target.split("[,，]");
        // 目标类型默认取 target 第一个值，缺省 Device
        String defaultType = targets.length > 0 && !targets[0].isBlank() ? targets[0].trim() : "Device";
        long sourceId = JsonUtil.lng(task, "sourceId", 0);
        if (sourceId <= 0) {
            sourceId = JsonUtil.lng(config, "datasourceId", 0);
        }
        String sourceTable = JsonUtil.str(config, "sourceTable", JsonUtil.str(config, "table", ""));
        long mappingId = JsonUtil.lng(config, "mappingId", 0);
        // 读取行数限制在 1~2000 之间，默认 200
        int limit = Math.min(Math.max(JsonUtil.intVal(config, "limit", 200), 1), 2000);

        List<Map<String, Object>> rows;
        String sourceLabel;
        List<Map<String, Object>> fieldMappings = new ArrayList<>();
        String objectType = defaultType;

        if (sourceId > 0 && !sourceTable.isBlank()) {
            // 模式一：绑定数据源 + 源表，真实读取源数据
            List<Map<String, Object>> dsRows = jdbc.queryForList("SELECT * FROM ds_datasource WHERE id = ?", sourceId);
            if (dsRows.isEmpty()) {
                throw new BusinessException(46004, "绑定的数据源不存在，无法执行结构化抽取");
            }
            Map<String, Object> ds = dsRows.get(0);
            String dsName = String.valueOf(ds.get("name"));
            if (mappingId > 0) {
                // 绑定字段映射时，目标对象类型与字段映射以映射配置为准
                List<Map<String, Object>> mappingRows = jdbc.queryForList("SELECT * FROM ds_mapping WHERE id = ?", mappingId);
                if (!mappingRows.isEmpty()) {
                    Map<String, Object> mapping = mappingRows.get(0);
                    String mappedTarget = JsonUtil.str(mapping, "target_object");
                    if (!mappedTarget.isEmpty()) {
                        objectType = mappedTarget;
                    }
                    fieldMappings = JsonUtil.parseMapList(String.valueOf(mapping.get("mappings_json") == null ? "" : mapping.get("mappings_json")));
                }
            }
            if (fieldMappings.isEmpty() && config.get("mappings") instanceof List<?>) {
                fieldMappings = JsonUtil.listOfMaps(config.get("mappings"));
            }
            // 复用数据源服务读取真实数据行
            rows = dataSourceService.queryRows(ds, sourceTable, limit, config);
            sourceLabel = "结构化抽取：" + dsName + "." + sourceTable;
            jdbc.update("INSERT INTO ext_log (task_id, event, message, records_count) VALUES (?,?,?,?)",
                    taskId, "数据源读取", "从数据源「" + dsName + "」表 " + sourceTable + " 读取 " + rows.size() + " 行", rows.size());
            if (rows.isEmpty()) {
                return 0;
            }
            if (fieldMappings.isEmpty()) {
                // 无显式映射时，按源行字段名一一对应作为默认映射
                for (String key : rows.get(0).keySet()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("source", key);
                    m.put("target", key);
                    fieldMappings.add(m);
                }
            }
        } else {
            // 模式二：使用配置中的样例数据行
            rows = JsonUtil.listOfMaps(config.get("sampleRows"));
            if (rows.isEmpty()) {
                throw new BusinessException(46005, "结构化抽取任务需绑定数据源与源表，或配置样例数据行");
            }
            sourceLabel = "结构化抽取（样例）：" + task.get("source");
            if (mappingId > 0) {
                List<Map<String, Object>> mappingRows = jdbc.queryForList("SELECT * FROM ds_mapping WHERE id = ?", mappingId);
                if (!mappingRows.isEmpty()) {
                    Map<String, Object> mapping = mappingRows.get(0);
                    String mappedTarget = JsonUtil.str(mapping, "target_object");
                    if (!mappedTarget.isEmpty()) {
                        objectType = mappedTarget;
                    }
                    fieldMappings = JsonUtil.parseMapList(String.valueOf(mapping.get("mappings_json") == null ? "" : mapping.get("mappings_json")));
                }
            }
        }

        int count = 0;
        // 逐行转换属性并生成实体候选
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            Map<String, Object> attributes = new LinkedHashMap<>();
            if (!fieldMappings.isEmpty()) {
                for (Map<String, Object> fm : fieldMappings) {
                    String source = JsonUtil.str(fm, "source");
                    String targetKey = JsonUtil.str(fm, "target");
                    if (targetKey.isEmpty()) {
                        continue;
                    }
                    Object value = getRowValue(row, source);
                    if (value != null) {
                        attributes.put(targetKey, value);
                    }
                }
            } else {
                attributes.putAll(row);
            }
            String name = firstNonBlank(str(attributes.get("name")), str(row.get("name")), str(attributes.get("code")), str(row.get("code")), objectType + "-" + (i + 1));
            jdbc.update("INSERT INTO ext_candidate (task_id, candidate_type, name, object_type, attributes_json, confidence, status, source_text) VALUES (?,?,?,?,?,?,?,?)",
                    taskId, "entity", name, objectType, JsonUtil.toJson(attributes), 0.950, "待复核",
                    sourceLabel + " 第 " + (i + 1) + " 行");
            count++;
        }
        return count;
    }

    /**
     * 从数据行中按源字段名取值，先精确匹配再忽略大小写匹配。
     *
     * @param row    数据行
     * @param source 源字段名
     * @return 字段值，未找到返回 null
     */
    private static Object getRowValue(Map<String, Object> row, String source) {
        if (row == null || source == null || source.isBlank()) {
            return null;
        }
        if (row.containsKey(source)) {
            return row.get(source);
        }
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(source)) {
                return e.getValue();
            }
        }
        return null;
    }

    /**
     * 安全地将对象转为去首尾空白字符串，null 转为空串。
     *
     * @param value 原始值
     * @return 字符串
     */
    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    /**
     * 返回参数列表中第一个非空白字符串，全部为空时返回空串。
     *
     * @param values 候选字符串
     * @return 第一个非空白值或空串
     */
    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }

    /**
     * 执行非结构化抽取：获取待抽取文本 -> 调用 AI 服务 /api/ai/extract -> 将返回的实体与关系写入候选表。
     *
     * <p>文本来源：优先 config.sampleText；为空时从 config.bucket + config.objectKey 读取 MinIO 文件，
     * 再经 Tika 解析为文本。实体候选置信度缺省 0.85，关系候选缺省 0.8，source_text 截取文本前 300 字符。
     *
     * @param taskId 任务主键
     * @param task   任务视图
     * @return 生成的候选数量（实体 + 关系）
     * @throws BusinessException 缺少文本（46003）或 AI 服务返回错误码
     */
    private int runUnstructured(long taskId, Map<String, Object> task) {
        Map<String, Object> config = JsonUtil.asMap(task.get("config"));
        String text = JsonUtil.str(config, "sampleText");
        if (text.isEmpty()) {
            // 未配置样例文本时，尝试从 MinIO 下载文件并用 Tika 解析
            String bucket = JsonUtil.str(config, "bucket");
            String objectKey = JsonUtil.str(config, "objectKey");
            if (!bucket.isEmpty() && !objectKey.isEmpty()) {
                byte[] bytes = minioService.getObjectBytes(bucket, objectKey);
                text = tikaClient.parse(bytes, String.valueOf(task.get("name")));
            }
        }
        if (text.isEmpty()) {
            throw new BusinessException(46003, "缺少待抽取文本，请在任务配置中提供 sampleText 或绑定文件");
        }
        // 组装 AI 抽取请求：正文、目标实体提示与指令
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("text", text);
        Map<String, Object> hint = new LinkedHashMap<>();
        hint.put("target_entities", task.get("target"));
        hint.put("instruction", JsonUtil.str(config, "instruction"));
        payload.put("schema_hint", hint);
        payload.put("instruction", JsonUtil.str(config, "instruction"));
        payload.put("trace_id", ContextUtil.traceId());
        JsonNode node = aiClient.postJsonRaw("/api/ai/extract", payload);
        int code = node.path("code").asInt(0);
        if (code != 0) {
            throw new BusinessException(code, node.path("message").asText("知识抽取失败"));
        }
        int count = 0;
        // 解析 AI 返回的实体列表并写入候选表
        JsonNode entities = node.path("entities");
        if (entities.isArray()) {
            for (JsonNode e : entities) {
                String name = e.path("name").asText("");
                if (name.isEmpty()) {
                    continue;
                }
                String objectType = e.path("type").asText("Device");
                JsonNode attrs = e.path("attributes");
                jdbc.update("INSERT INTO ext_candidate (task_id, candidate_type, name, object_type, attributes_json, confidence, status, source_text) VALUES (?,?,?,?,?,?,?,?)",
                        taskId, "entity", name, objectType, attrs.isMissingNode() ? "{}" : attrs.toString(),
                        e.path("confidence").asDouble(0.85), "待复核", text.length() > 300 ? text.substring(0, 300) : text);
                count++;
            }
        }
        // 解析 AI 返回的关系列表并写入候选表（subject/predicate/object 任一为空则跳过）
        JsonNode relations = node.path("relations");
        if (relations.isArray()) {
            for (JsonNode r : relations) {
                String subject = r.path("subject").asText("");
                String predicate = r.path("predicate").asText("");
                String object = r.path("object").asText("");
                if (subject.isEmpty() || predicate.isEmpty() || object.isEmpty()) {
                    continue;
                }
                jdbc.update("INSERT INTO ext_candidate (task_id, candidate_type, name, subject, predicate, object_name, attributes_json, confidence, status, source_text) VALUES (?,?,?,?,?,?,?,?,?,?)",
                        taskId, "relation", subject + " " + predicate + " " + object, subject, predicate, object, "{}",
                        r.path("confidence").asDouble(0.8), "待复核", text.length() > 300 ? text.substring(0, 300) : text);
                count++;
            }
        }
        return count;
    }

    /**
     * 人工复核抽取候选：通过则写入图谱，驳回则仅标记状态。
     *
     * <p>规则：
     * <ul>
     *   <li>仅「待复核」状态可操作，否则报错防止重复复核</li>
     *   <li>action=reject：更新状态为「已驳回」，不写图谱</li>
     *   <li>通过-关系候选：按 subject/object 名称查找实例节点，找到则调用 {@link GraphService#createEdge} 建边；未找到则给出 warning 但仍标记通过</li>
     *   <li>通过-实体候选：以 attributes.code 或名称（空白替换为下划线）为节点 ID，调用 {@link GraphService#addNode} 写入节点</li>
     *   <li>写图谱异常不会导致接口失败，而是记录 warning 并继续把候选标记为「已通过」</li>
     * </ul>
     *
     * @param id   候选主键
     * @param body 请求体：action（默认 approve，可传 reject）
     * @return 包含 id、status、graphWritten（驳回时无此字段）、warning 的结果
     * @throws BusinessException 候选不存在（46010）或已复核（46011）
     */
    public Map<String, Object> reviewCandidate(long id, Map<String, Object> body) {
        String action = JsonUtil.str(body, "action", "approve").toLowerCase();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ext_candidate WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(46010, "候选记录不存在");
        }
        Map<String, Object> c = rows.get(0);
        // 状态校验：仅待复核记录可被复核
        if (!"待复核".equals(String.valueOf(c.get("status")))) {
            throw new BusinessException(46011, "该候选记录已复核，不能重复操作");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        if ("reject".equals(action)) {
            // 驳回：仅更新状态与复核时间
            jdbc.update("UPDATE ext_candidate SET status = '已驳回', reviewed_at = NOW() WHERE id = ?", id);
            result.put("status", "已驳回");
            result.put("graphWritten", false);
            auditService.log("驳回抽取候选", String.valueOf(c.get("name")), "成功", "");
            return result;
        }
        String candidateType = String.valueOf(c.get("candidate_type"));
        boolean graphWritten = false;
        String warning = "";
        try {
            if ("relation".equals(candidateType)) {
                // 关系候选：按主体/客体名称定位已存在的实例节点后建边
                Map<String, Object> subjectNode = graphService.findNodeByLabel(ContextUtil.tenantId(), String.valueOf(c.get("subject")));
                Map<String, Object> objectNode = graphService.findNodeByLabel(ContextUtil.tenantId(), String.valueOf(c.get("object_name")));
                if (subjectNode != null && objectNode != null) {
                    Map<String, Object> edge = new LinkedHashMap<>();
                    edge.put("source", subjectNode.get("id"));
                    edge.put("target", objectNode.get("id"));
                    edge.put("relation", c.get("predicate"));
                    graphService.createEdge(ContextUtil.tenantId(), edge);
                    graphWritten = true;
                } else {
                    warning = "未找到主体或客体实例节点，已通过候选但未写入图谱";
                }
            } else {
                // 实体候选：以 attributes.code 为节点 ID（缺失时用名称去空白），写入 ABox 节点
                Map<String, Object> attrs = JsonUtil.parseMap(String.valueOf(c.get("attributes_json") == null ? "" : c.get("attributes_json")));
                String nodeId = JsonUtil.str(attrs, "code");
                if (nodeId.isEmpty()) {
                    nodeId = String.valueOf(c.get("name")).replaceAll("\\s+", "_");
                }
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("id", nodeId);
                node.put("type", c.get("object_type") == null || String.valueOf(c.get("object_type")).isBlank() ? "Device" : c.get("object_type"));
                node.put("label", c.get("name"));
                node.put("props", attrs);
                graphService.addNode(ContextUtil.tenantId(), node);
                graphWritten = true;
            }
        } catch (Exception e) {
            // 图谱写入失败不阻塞候选状态更新，记录警告返回
            warning = "写入图谱失败：" + e.getMessage();
        }
        jdbc.update("UPDATE ext_candidate SET status = '已通过', reviewed_at = NOW() WHERE id = ?", id);
        result.put("status", "已通过");
        result.put("graphWritten", graphWritten);
        result.put("warning", warning);
        auditService.log("通过抽取候选", String.valueOf(c.get("name")), "成功", graphWritten ? "已写入图谱" : warning);
        return result;
    }

    /**
     * 抽取统计：任务数、待复核候选数、候选总数、已通过数。
     *
     * @return 统计结果
     */
    public Map<String, Object> stats() {
        Map<String, Object> result = new LinkedHashMap<>();
        Integer tasks = jdbc.queryForObject("SELECT COUNT(*) FROM ext_task", Integer.class);
        Integer pending = jdbc.queryForObject("SELECT COUNT(*) FROM ext_candidate WHERE status = '待复核'", Integer.class);
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM ext_candidate", Integer.class);
        Integer approved = jdbc.queryForObject("SELECT COUNT(*) FROM ext_candidate WHERE status = '已通过'", Integer.class);
        result.put("tasks", tasks == null ? 0 : tasks);
        result.put("pending", pending == null ? 0 : pending);
        result.put("total", total == null ? 0 : total);
        result.put("approved", approved == null ? 0 : approved);
        return result;
    }
}
