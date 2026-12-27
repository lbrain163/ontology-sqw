package com.ontology.platform.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.AppProperties;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.ontology.platform.config.PublicSandbox;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * 数据源管理服务。
 *
 * <p>职责：维护数据源元数据、执行真实连接测试、读取源表/文件清单、预览数据、维护字段映射、
 * 管理并执行同步任务（将源数据按字段映射转换为图谱节点写入 Fuseki ABox）。
 *
 * <p>主要依赖：
 * <ul>
 *   <li>{@link JdbcTemplate}：访问平台元数据库（MySQL），涉及 ds_datasource、ds_mapping、ds_sync_task、ds_sync_log 表</li>
 *   <li>{@link GraphService}：同步时将行数据写入租户对应的 ABox 命名图</li>
 *   <li>{@link AuditService}：记录数据源、映射、同步操作审计日志</li>
 *   <li>{@link AppProperties}：读取 MinIO 默认 accessKey/secretKey 配置</li>
 * </ul>
 *
 * <p>涉及的外部系统/协议：JDBC（MySQL/PostgreSQL 等）、TDengine REST（/rest/sql）、
 * 通用 HTTP REST API、MinIO（S3 对象存储）、MQTT Broker（原始 Socket 发送 CONNECT 报文探测）、本地文件系统。
 */
@Service
public class DataSourceService {

    private static final Logger log = LoggerFactory.getLogger(DataSourceService.class);
    /** 单次查询读取的最大行数上限，避免一次拉取过多数据 */
    private static final int MAX_ROWS = 2000;

    /** 平台元数据库访问模板 */
    private final JdbcTemplate jdbc;
    private final PublicSandbox sandbox;
    /** 图谱服务，用于将同步后的数据节点写入 Fuseki */
    private final GraphService graphService;
    /** 审计日志服务 */
    private final AuditService auditService;
    /** 应用配置，用于获取 MinIO 默认凭证 */
    private final AppProperties appProperties;

    /**
     * 异步同步任务的执行线程池。
     *
     * <p>同步一次需要几十秒（每个实例/关系边都要与 Fuseki 做一次 SPARQL 往返），
     * 放在 HTTP 请求线程里会让前端一直转圈甚至被网关超时；因此改为异步执行，
     * 接口立即返回「运行中」，前端轮询执行状态拿最终结果。使用 2 个守护线程，
     * 允许不同任务并行、同一任务由 {@link #syncRunning} 保证互斥。</p>
     */
    private final ExecutorService syncPool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "ds-sync-worker");
        // 守护线程：容器停止时不阻塞 JVM 退出
        t.setDaemon(true);
        return t;
    });

    /**
     * 正在执行的同步任务 ID 集合。
     *
     * <p>两个用途：① 同一任务重复点击「立即执行」时直接拒绝，避免两次任务互相清理对方刚写入的节点；
     * ② 供前端轮询接口判断当前是否仍在执行。</p>
     */
    private final Set<Long> syncRunning = ConcurrentHashMap.newKeySet();

    /**
     * 构造注入依赖。
     *
     * @param jdbc          平台元数据库 JdbcTemplate
     * @param graphService  图谱服务
     * @param auditService  审计日志服务
     * @param appProperties 应用配置
     */
    public DataSourceService(JdbcTemplate jdbc, GraphService graphService, AuditService auditService, AppProperties appProperties, PublicSandbox sandbox) {
        this.jdbc = jdbc;
        this.sandbox = sandbox;
        this.graphService = graphService;
        this.auditService = auditService;
        this.appProperties = appProperties;
    }

    /**
     * 查询所有数据源列表（不返回密码等敏感字段）。
     *
     * @return 数据源视图列表，每项包含 id、name、type、url、user、status、lastSync、desc
     */
    public List<Map<String, Object>> listDatasources() {
        // 读取 ds_datasource 全表，并将 last_sync_at 格式化为可读字符串
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT *, DATE_FORMAT(last_sync_at, '%Y-%m-%d %H:%i:%s') AS last_sync_fmt FROM ds_datasource ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("type", r.get("type"));
            m.put("url", r.get("connection_url"));
            m.put("user", r.get("username"));
            m.put("status", r.get("status"));
            m.put("lastSync", r.get("last_sync_fmt") == null ? "" : r.get("last_sync_fmt"));
            m.put("desc", r.get("description"));
            result.add(m);
        }
        return result;
    }

    /**
     * 新增或更新数据源配置。
     *
     * <p>更新时仅在连接地址不变且密码留空时保留原密码；
     * 新增时默认状态为「在线」。写入后记录审计日志。
     *
     * @param id   数据源主键，大于 0 表示更新，否则新增
     * @param body 请求体，兼容 url/connectionUrl、user/username、password/pass、desc/description 等字段别名
     * @return 保存后的数据源视图；若未找到则返回空 Map
     * @throws BusinessException 名称为空时抛出 45000
     */
    public Map<String, Object> saveDatasource(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(45000, "数据源名称不能为空");
        }
        // 依次兼容前端不同字段命名，默认类型为 MySQL
        String type = JsonUtil.str(body, "type", "MySQL");
        String url = JsonUtil.str(body, "url", JsonUtil.str(body, "connectionUrl", ""));
        String user = JsonUtil.str(body, "user", JsonUtil.str(body, "username", ""));
        String password = JsonUtil.str(body, "password", JsonUtil.str(body, "pass", ""));
        String desc = JsonUtil.str(body, "desc", JsonUtil.str(body, "description", ""));
        if (id > 0) {
            // 比对旧地址后再赋值，换地址时不要复用已保存的凭证。
            jdbc.update("UPDATE ds_datasource SET name=?, type=?, " +
                            "password=IF(BINARY connection_url=BINARY ?, COALESCE(NULLIF(?, ''), password), ?), connection_url=?, username=?, description=? WHERE id=?",
                    name, type, url, password, password, url, user, desc, id);
        } else {
            // 新增：默认状态置为「在线」
            jdbc.update("INSERT INTO ds_datasource (name, type, connection_url, username, password, status, description) VALUES (?,?,?,?,?,?,?)",
                    name, type, url, user, password, "在线", desc);
        }
        auditService.log(id > 0 ? "更新数据源" : "新增数据源", name, "成功", type);
        return listDatasources().stream().filter(d -> name.equals(d.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除数据源及其关联的字段映射。
     *
     * <p>副作用：先删除 ds_mapping 中引用该数据源的映射记录，再删除 ds_datasource 记录。
     *
     * @param id 数据源主键
     */
    public void deleteDatasource(long id) {
        // 级联清理该数据源下的字段映射，以及引用这些映射关系映射与同步任务关联
        List<Long> mappingIds = jdbc.queryForList("SELECT id FROM ds_mapping WHERE datasource_id = ?", Long.class, id);
        jdbc.update("DELETE FROM ds_relation_mapping WHERE datasource_id = ?", id);
        if (!mappingIds.isEmpty()) {
            String placeholders = mappingIds.stream().map(x -> "?").collect(Collectors.joining(","));
            Object[] args = mappingIds.toArray();
            jdbc.update("DELETE FROM ds_relation_mapping WHERE subject_mapping_id IN (" + placeholders + ")", args);
            jdbc.update("DELETE FROM ds_relation_mapping WHERE object_mapping_id IN (" + placeholders + ")", args);
            jdbc.update("DELETE FROM ds_sync_task_mapping WHERE mapping_id IN (" + placeholders + ")", args);
        }
        jdbc.update("DELETE FROM ds_mapping WHERE datasource_id = ?", id);
        jdbc.update("DELETE FROM ds_datasource WHERE id = ?", id);
        auditService.log("删除数据源", String.valueOf(id), "成功", "");
    }

    /**
     * 测试指定数据源的连接可用性，并回写数据源状态。
     *
     * <p>副作用：更新 ds_datasource.status 为「在线」或「异常」，记录审计日志。
     *
     * @param id 数据源主键
     * @return 测试结果：ok、status、message、latencyMs
     * @throws BusinessException 数据源不存在时抛出 45001
     */
    public Map<String, Object> testDatasource(long id) {
        sandbox.requireCustomConnection();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ds_datasource WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(45001, "数据源不存在");
        }
        Map<String, Object> ds = rows.get(0);
        // 记录耗时，用于返回连接延迟
        long start = System.currentTimeMillis();
        Map<String, Object> tested = testConnection(ds);
        boolean ok = Boolean.TRUE.equals(tested.get("ok"));
        String message = String.valueOf(tested.getOrDefault("message", ""));
        String status = ok ? "在线" : "异常";
        // 将测试结果状态回写到数据源表
        jdbc.update("UPDATE ds_datasource SET status = ? WHERE id = ?", status, id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", ok);
        result.put("status", status);
        result.put("message", message);
        result.put("latencyMs", System.currentTimeMillis() - start);
        auditService.log("测试数据源连接", String.valueOf(ds.get("name")), ok ? "成功" : "失败", message);
        return result;
    }

    /**
     * 按数据源类型执行真实连接测试。
     *
     * <p>支持类型及探测方式：
     * <ul>
     *   <li>TDengine（非 jdbc URL）：调用 REST /rest/sql 执行 SHOW DATABASES</li>
     *   <li>JDBC（MySQL/PostgreSQL 等）：DriverManager 建立连接并 isValid(3)</li>
     *   <li>REST API：发送 GET 请求，HTTP 状态 &lt; 500 或 401/403/404/405 视为服务可达</li>
     *   <li>MinIO：使用 S3 客户端 listBuckets 校验凭证与连通性</li>
     *   <li>MQTT：原始 Socket 发送 MQTT CONNECT 并校验 CONNACK 返回码为 0</li>
     *   <li>文件系统：校验路径存在且可读</li>
     *   <li>兜底：若 URL 为 http/https 则按 HTTP 探测</li>
     * </ul>
     *
     * @param ds 数据源行记录，需包含 type、connection_url、username、password
     * @return 包含 ok（布尔）与 message（说明）的结果 Map；不抛异常，失败信息写入 message
     */
    public Map<String, Object> testConnection(Map<String, Object> ds) {
        sandbox.requireCustomConnection();
        String type = str(ds.get("type"));
        String url = str(ds.get("connection_url"));
        String user = str(ds.get("username"));
        String password = str(ds.get("password"));
        boolean ok = false;
        String message;
        if (url.isBlank()) {
            message = "连接地址为空";
        } else {
            try {
                if (isTdengine(type) && !url.toLowerCase(Locale.ROOT).startsWith("jdbc:")) {
                    // TDengine 非 JDBC 地址走 REST 接口：执行 SHOW DATABASES 验证连通性与鉴权
                    tdengineSql(url, user, password, "SHOW DATABASES");
                    ok = true;
                    message = "TDengine REST 连接测试通过";
                } else if (isJdbc(type, url)) {
                    // JDBC 数据源：建立连接并校验有效性（超时 3 秒），同时读取产品名与版本
                    try (Connection conn = openJdbc(url, user, password)) {
                        ok = conn.isValid(3);
                        String product = conn.getMetaData().getDatabaseProductName();
                        String version = conn.getMetaData().getDatabaseProductVersion();
                        message = ok ? "JDBC 连接测试通过（" + product + " " + version + "）" : "JDBC 连接校验失败";
                    }
                } else if (isRest(type)) {
                    // REST API：发送 GET 请求，4xx 说明服务本身可达（仅鉴权/路径问题），5xx 视为异常
                    HttpResult http = httpRequest("GET", url, user, password, null, null);
                    ok = http.status < 500 || http.status == 401 || http.status == 403 || http.status == 404 || http.status == 405;
                    message = ok ? "HTTP 连接测试通过（状态 " + http.status + "）" : "服务返回状态 " + http.status;
                } else if (isMinio(type)) {
                    // MinIO：列出存储桶以验证端点与凭证有效
                    MinioClient client = minioClient(url, user, password);
                    int buckets = client.listBuckets().size();
                    ok = true;
                    message = "MinIO 连接测试通过（可访问 " + buckets + " 个存储桶）";
                } else if (isMqtt(type)) {
                    // MQTT：原始 Socket 完成 CONNECT/CONNACK 握手探测
                    mqttProbe(url, user, password);
                    ok = true;
                    message = "MQTT Broker 连接测试通过（CONNACK 0）";
                } else if (isFile(type)) {
                    // 文件系统：仅校验本地路径存在且可读
                    Path path = Paths.get(url);
                    ok = Files.exists(path) && Files.isReadable(path);
                    message = ok ? "本地路径可访问（" + (Files.isDirectory(path) ? "目录" : "文件") + "）" : "本地路径不存在或不可读：" + url;
                } else if (url.toLowerCase(Locale.ROOT).startsWith("http://") || url.toLowerCase(Locale.ROOT).startsWith("https://")) {
                    // 类型未明确但 URL 为 HTTP(S) 时的兜底探测
                    HttpResult http = httpRequest("GET", url, user, password, null, null);
                    ok = http.status < 500 || http.status == 401 || http.status == 403 || http.status == 404 || http.status == 405;
                    message = ok ? "HTTP 连接测试通过（状态 " + http.status + "）" : "服务返回状态 " + http.status;
                } else {
                    message = "不支持的数据源类型：" + type;
                }
            } catch (Exception e) {
                // 任何底层异常统一归为连接失败，并提取根因信息
                ok = false;
                message = "连接失败：" + rootMessage(e);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", ok);
        result.put("message", message);
        return result;
    }

    /**
     * 读取数据源表/文件清单，供字段映射与结构化抽取选择。
     *
     * <p>按类型分别处理：TDengine 查询 information_schema.ins_tables；MySQL 查询当前库表；
     * PostgreSQL 查询 public 模式表；其他 JDBC 用 DatabaseMetaData；文件系统列目录文件；
     * MinIO 列出存储桶名作为可选项。
     *
     * @param id 数据源主键
     * @return 表名/文件名/存储桶名列表
     * @throws BusinessException 数据源不存在（45001）或读取失败（45032）
     */
    public List<String> listTables(long id) {
        sandbox.requireCustomConnection();
        Map<String, Object> ds = requireDatasource(id);
        String type = str(ds.get("type"));
        String url = str(ds.get("connection_url"));
        String user = str(ds.get("username"));
        String password = str(ds.get("password"));
        List<String> tables = new ArrayList<>();
        try {
            if (isTdengine(type) && !url.toLowerCase(Locale.ROOT).startsWith("jdbc:")) {
                // TDengine REST：从系统表 ins_tables 读取表名
                JsonNode node = tdengineSql(url, user, password, "SELECT name FROM information_schema.ins_tables LIMIT 200");
                for (Map<String, Object> row : tdengineRows(node)) {
                    Object v = row.values().stream().findFirst().orElse(null);
                    if (v != null) {
                        tables.add(String.valueOf(v));
                    }
                }
            } else if (isJdbc(type, url)) {
                try (Connection conn = openJdbc(url, user, password)) {
                    String product = conn.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
                    if (product.contains("mysql")) {
                        // MySQL：读取当前数据库（DATABASE()）下的所有表
                        try (Statement st = conn.createStatement();
                             ResultSet rs = st.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() ORDER BY table_name")) {
                            while (rs.next()) {
                                tables.add(rs.getString(1));
                            }
                        }
                    } else if (product.contains("postgres")) {
                        // PostgreSQL：读取 public 模式下的表
                        try (Statement st = conn.createStatement();
                             ResultSet rs = st.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name")) {
                            while (rs.next()) {
                                tables.add(rs.getString(1));
                            }
                        }
                    } else {
                        // 其他数据库：走 JDBC 标准元数据接口
                        try (ResultSet rs = conn.getMetaData().getTables(null, null, "%", new String[]{"TABLE"})) {
                            while (rs.next()) {
                                tables.add(rs.getString("TABLE_NAME"));
                            }
                        }
                    }
                }
            } else if (isFile(type)) {
                // 文件系统：目录则列出其中普通文件名（排序），单文件则返回自身文件名
                Path path = Paths.get(url);
                if (Files.isDirectory(path)) {
                    try (var stream = Files.list(path)) {
                        tables = stream.filter(Files::isRegularFile)
                                .map(p -> p.getFileName().toString())
                                .sorted()
                                .collect(Collectors.toList());
                    }
                } else if (Files.exists(path)) {
                    tables.add(path.getFileName().toString());
                }
            } else if (isMinio(type)) {
                // MinIO：以存储桶名作为可选择的「表」
                MinioClient client = minioClient(url, user, password);
                for (io.minio.messages.Bucket bucket : client.listBuckets()) {
                    tables.add(bucket.name());
                }
            }
            return tables;
        } catch (Exception e) {
            throw new BusinessException(45032, "读取数据源表清单失败：" + rootMessage(e));
        }
    }

    /**
     * 读取数据源前 N 行预览。
     *
     * <p>limit 会被限制在 [1, 50] 范围内；列名由首行数据的 key 推导。
     *
     * @param id    数据源主键
     * @param table 源表名/文件路径/对象路径，可为空
     * @param limit 预览行数上限
     * @return 包含 columns（列名列表）、rows（数据行列表）、count（行数）的 Map
     */
    public Map<String, Object> preview(long id, String table, int limit) {
        sandbox.requireCustomConnection();
        Map<String, Object> ds = requireDatasource(id);
        // 预览场景限制最多 50 行
        List<Map<String, Object>> rows = queryRows(ds, table == null ? "" : table, Math.min(Math.max(limit, 1), 50), new LinkedHashMap<>());
        List<String> columns = rows.isEmpty() ? new ArrayList<>() : new ArrayList<>(rows.get(0).keySet());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("columns", columns);
        result.put("rows", rows);
        result.put("count", rows.size());
        return result;
    }

    /**
     * 真实读取数据源数据行：JDBC / TDengine REST / REST API / MinIO / 文件系统。
     *
     * <p>limit 会被限制在 [1, MAX_ROWS] 范围内；源表名会做合法性校验防止 SQL 注入。
     * MinIO 需传入 bucket/object 形式路径；文件系统会对目标路径做目录穿越校验。
     * MQTT 为实时流，仅支持连接测试，不支持按行读取。
     *
     * @param ds     数据源行记录
     * @param table  源表名、文件相对路径或 MinIO 的 bucket/object 路径
     * @param limit  最大读取行数
     * @param config 额外配置（REST 的 method/headers/body，MinIO 的 object 等）
     * @return 数据行列表，每行是 列名 -> 值 的有序 Map
     * @throws BusinessException 参数缺失/非法（45033/45034/45035）、类型不支持（45031/45036）或读取失败（45037）
     */
    public List<Map<String, Object>> queryRows(Map<String, Object> ds, String table, int limit, Map<String, Object> config) {
        // 对外入口（表清单、数据预览等由用户直接触发的读取）仍受公开演示沙箱限制
        sandbox.requireCustomConnection();
        return readRows(ds, table, limit, config);
    }

    /**
     * 实际读取数据源的内部实现：不做沙箱校验，由调用方决定是否已经放行。
     *
     * <p>为什么单独抽出：同步任务（{@link #runSync(long)}）在公开演示环境按产品要求放行，
     * 若它继续走 {@link #queryRows} 会被 {@code requireCustomConnection()} 二次拦截；
     * 因此同步链路直接调用本方法，而其他用户直接触发的读取仍保持原有防护。</p>
     *
     * @param ds     数据源行记录
     * @param table  源表名、文件相对路径或 MinIO 的 bucket/object 路径
     * @param limit  最大读取行数
     * @param config 额外配置（REST 的 method/headers/body，MinIO 的 object 等）
     * @return 数据行列表，每行是 列名 -> 值 的有序 Map
     */
    List<Map<String, Object>> readRows(Map<String, Object> ds, String table, int limit, Map<String, Object> config) {
        String type = str(ds.get("type"));
        String url = str(ds.get("connection_url"));
        String user = str(ds.get("username"));
        String password = str(ds.get("password"));
        int safeLimit = Math.min(Math.max(limit, 1), MAX_ROWS);
        String safeTable = table == null ? "" : table.trim();
        try {
            if (isTdengine(type) && !url.toLowerCase(Locale.ROOT).startsWith("jdbc:")) {
                // TDengine REST 查询：必须指定源表，并校验表名合法性
                if (safeTable.isEmpty()) {
                    throw new BusinessException(45033, "TDengine 数据源需指定源表");
                }
                validateTableName(safeTable);
                JsonNode node = tdengineSql(url, user, password, "SELECT * FROM " + safeTable + " LIMIT " + safeLimit);
                return tdengineRows(node);
            }
            if (isJdbc(type, url)) {
                // JDBC 查询：必须指定源表，并校验表名合法性
                if (safeTable.isEmpty()) {
                    throw new BusinessException(45033, "JDBC 数据源需指定源表");
                }
                validateTableName(safeTable);
                return queryJdbc(url, user, password, safeTable, safeLimit);
            }
            if (isRest(type)) {
                // REST API 查询：按配置的 method/headers/body 请求并解析 JSON
                return queryRest(url, user, password, safeLimit, config);
            }
            if (isMinio(type)) {
                // MinIO 对象读取：源表可配置为 bucket/object，或在 config.object 中指定
                String spec = safeTable;
                if (spec.isEmpty()) {
                    spec = JsonUtil.str(config, "object", "");
                }
                if (!spec.contains("/")) {
                    throw new BusinessException(45033, "MinIO 源表需配置为 bucket/object 路径");
                }
                String[] parts = spec.split("/", 2);
                MinioClient client = minioClient(url, user, password);
                try (GetObjectResponse response = client.getObject(GetObjectArgs.builder().bucket(parts[0]).object(parts[1]).build())) {
                    byte[] bytes = response.readAllBytes();
                    return parseRows(bytes, parts[1], safeLimit);
                }
            }
            if (isFile(type)) {
                // 文件系统读取：目录型数据源需指定相对文件，并做 normalize 后前缀校验防止路径穿越
                Path base = Paths.get(url);
                Path target;
                if (Files.isDirectory(base)) {
                    if (safeTable.isEmpty()) {
                        throw new BusinessException(45033, "文件系统目录数据源需指定源文件");
                    }
                    target = base.resolve(safeTable).normalize();
                    if (!target.startsWith(base.normalize())) {
                        throw new BusinessException(45034, "非法的源文件路径");
                    }
                } else {
                    target = base;
                }
                if (!Files.exists(target)) {
                    throw new BusinessException(45035, "源文件不存在：" + target);
                }
                return parseRows(Files.readAllBytes(target), target.getFileName().toString(), safeLimit);
            }
            if (isMqtt(type)) {
                // MQTT 是实时消息流，没有「表/行」概念，仅支持连接测试
                throw new BusinessException(45031, "MQTT 为实时消息流，当前仅支持连接测试；同步与抽取请绑定 JDBC、REST、TDengine、MinIO 或文件系统数据源");
            }
            throw new BusinessException(45036, "不支持的数据源类型：" + type);
        } catch (BusinessException e) {
            // 业务异常原样抛出，保留错误码
            throw e;
        } catch (Exception e) {
            throw new BusinessException(45037, "读取数据源失败：" + rootMessage(e));
        }
    }

    /**
     * 通过 JDBC 执行 {@code SELECT * FROM table LIMIT limit} 并转换为行列表。
     *
     * <p>列名优先取 ResultSetMetaData 的 label，缺失时回退为 columnName；
     * CLOB 类型字段最多截取前 4000 个字符，避免大文本撑爆内存。
     *
     * @param url      JDBC 连接串
     * @param user     用户名
     * @param password 密码
     * @param table    已通过合法性校验的表名
     * @param limit    行数上限
     * @return 数据行列表
     * @throws Exception JDBC 连接或查询异常
     */
    private List<Map<String, Object>> queryJdbc(String url, String user, String password, String table, int limit) throws Exception {
        try (Connection conn = openJdbc(url, user, password);
             Statement st = conn.createStatement()) {
            // 同时设置 JDBC 层最大行数与 SQL LIMIT，双保险限制读取量
            st.setMaxRows(limit);
            try (ResultSet rs = st.executeQuery("SELECT * FROM " + table + " LIMIT " + limit)) {
                ResultSetMetaData meta = rs.getMetaData();
                int cols = meta.getColumnCount();
                List<String> names = new ArrayList<>();
                for (int i = 1; i <= cols; i++) {
                    // 优先使用列 label（支持别名），为空则使用列名
                    String label = meta.getColumnLabel(i);
                    names.add(label == null || label.isBlank() ? meta.getColumnName(i) : label);
                }
                List<Map<String, Object>> rows = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= cols; i++) {
                        Object val = rs.getObject(i);
                        // CLOB 大字段截断到 4000 字符以内
                        if (val instanceof java.sql.Clob) {
                            java.sql.Clob clob = (java.sql.Clob) val;
                            val = clob.getSubString(1, (int) Math.min(clob.length(), 4000));
                        }
                        row.put(names.get(i - 1), val);
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    /**
     * 打开一个 JDBC 连接，登录超时固定为 5 秒。
     *
     * @param url      JDBC 连接串
     * @param user     用户名，null 时按空串处理
     * @param password 密码，null 时按空串处理
     * @return JDBC 连接（由调用方负责关闭）
     * @throws Exception 驱动不存在或连接失败
     */
    private Connection openJdbc(String url, String user, String password) throws Exception {
        DriverManager.setLoginTimeout(5);
        return DriverManager.getConnection(url, user == null ? "" : user, password == null ? "" : password);
    }

    /**
     * 校验源表名合法性，仅允许字母、数字、下划线、$ 以及可选的一段 schema 前缀，防止 SQL 注入。
     *
     * @param table 待校验的表名
     * @throws BusinessException 表名不合法时抛出 45034
     */
    private void validateTableName(String table) {
        if (!table.matches("^[A-Za-z0-9_$]+(\\.[A-Za-z0-9_$]+)?$")) {
            throw new BusinessException(45034, "源表名称不合法：" + table);
        }
    }

    // ==================== TDengine REST ====================

    /**
     * 通过 TDengine REST 接口（/rest/sql）执行一条 SQL。
     *
     * <p>协议说明：POST 请求体为纯文本 SQL，Content-Type 为 text/plain; charset=utf-8；
     * 当配置了用户名或密码时使用 HTTP Basic 认证。返回 JSON 中 code 非 0 视为错误。
     *
     * @param url      基础地址，自动补齐 /rest/sql 后缀
     * @param user     用户名（可为空）
     * @param password 密码（可为空）
     * @param sql      待执行的 SQL 语句
     * @return TDengine 返回的 JSON 根节点
     * @throws BusinessException HTTP 状态 &gt;= 400 或业务 code 非 0 时抛出 45030
     * @throws Exception 网络/JSON 解析异常
     */
    private JsonNode tdengineSql(String url, String user, String password, String sql) throws Exception {
        String base = url.trim();
        String endpoint;
        if (base.endsWith("/rest/sql")) {
            endpoint = base;
        } else if (base.endsWith("/")) {
            endpoint = base + "rest/sql";
        } else {
            endpoint = base + "/rest/sql";
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(6000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
        if (!user.isBlank() || !password.isBlank()) {
            // Basic 认证头：Base64(user:password)
            String token = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
            conn.setRequestProperty("Authorization", "Basic " + token);
        }
        try (OutputStream os = conn.getOutputStream()) {
            os.write(sql.getBytes(StandardCharsets.UTF_8));
        }
        int status = conn.getResponseCode();
        InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String body = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
        if (status >= 400) {
            throw new BusinessException(45030, "TDengine REST HTTP " + status + "：" + truncate(body, 240));
        }
        JsonNode node = JsonUtil.mapper().readTree(body);
        if (node.has("code") && node.path("code").asInt(0) != 0) {
            // TDengine 业务错误：优先取 desc，其次 message
            String msg = node.path("desc").asText(node.path("message").asText("未知错误"));
            throw new BusinessException(45030, "TDengine 返回错误：" + msg);
        }
        return node;
    }

    /**
     * 将 TDengine REST 返回的 JSON 转换为行列表。
     *
     * <p>列名优先从 column_meta 数组提取（每个元素可能是数组，取第 0 项），
     * 缺失时回退到 head 数组；data 中每行可能是数组（按列名映射）或对象（直接展开）。
     *
     * @param node TDengine REST 响应根节点
     * @return 行列表
     */
    private List<Map<String, Object>> tdengineRows(JsonNode node) {
        List<String> columns = new ArrayList<>();
        JsonNode meta = node.path("column_meta");
        if (meta.isArray()) {
            for (JsonNode col : meta) {
                if (col.isArray() && col.size() > 0) {
                    columns.add(col.get(0).asText());
                } else if (col.isTextual()) {
                    columns.add(col.asText());
                }
            }
        }
        if (columns.isEmpty() && node.path("head").isArray()) {
            for (JsonNode h : node.path("head")) {
                columns.add(h.asText());
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        JsonNode data = node.path("data");
        if (!data.isArray()) {
            return rows;
        }
        for (JsonNode rowNode : data) {
            Map<String, Object> row = new LinkedHashMap<>();
            if (rowNode.isArray()) {
                for (int i = 0; i < rowNode.size(); i++) {
                    // 列名缺失时以 col1、col2 兜底命名
                    String key = i < columns.size() ? columns.get(i) : ("col" + (i + 1));
                    row.put(key, JsonUtil.mapper().convertValue(rowNode.get(i), Object.class));
                }
            } else if (rowNode.isObject()) {
                row.putAll(JsonUtil.mapper().convertValue(rowNode, new TypeReference<Map<String, Object>>() {
                }));
            }
            rows.add(row);
        }
        return rows;
    }

    // ==================== REST API ====================

    /**
     * 调用 REST API 并按 JSON 响应解析为行列表。
     *
     * <p>config 支持：method（默认 GET）、headers（自定义请求头 Map）、body（字符串或对象，对象会序列化为 JSON）。
     * 响应会递归查找常见数组字段（data/rows/items/list/records/result/content）；
     * 若找到数组，数组元素为对象则直接作为一行，为标量则包装为 {"value": ...}；
     * 若未找到数组且根为对象，则整体作为一行返回。
     *
     * @param url     接口地址
     * @param user    用户名（用于 Basic 认证）
     * @param password 密码
     * @param limit   最大返回行数
     * @param config  请求配置
     * @return 数据行列表
     * @throws BusinessException HTTP 状态 &gt;= 400 时抛出 45038
     * @throws Exception 网络/解析异常
     */
    private List<Map<String, Object>> queryRest(String url, String user, String password, int limit, Map<String, Object> config) throws Exception {
        String method = JsonUtil.str(config, "method", "GET").toUpperCase(Locale.ROOT);
        Map<String, String> headers = new LinkedHashMap<>();
        Object headerObj = config.get("headers");
        if (headerObj instanceof Map<?, ?>) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) headerObj).entrySet()) {
                headers.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
        }
        // body 为对象时序列化为 JSON 字符串，为字符串时原样使用
        String body = config.get("body") == null ? null : (config.get("body") instanceof String ? String.valueOf(config.get("body")) : JsonUtil.toJson(config.get("body")));
        HttpResult http = httpRequest(method, url, user, password, headers, body);
        if (http.status >= 400) {
            throw new BusinessException(45038, "REST API 返回 HTTP " + http.status + "：" + truncate(http.body, 240));
        }
        JsonNode root = JsonUtil.mapper().readTree(http.body);
        JsonNode arr = findArray(root);
        List<Map<String, Object>> rows = new ArrayList<>();
        if (arr != null) {
            for (JsonNode item : arr) {
                if (rows.size() >= limit) {
                    break;
                }
                if (item.isObject()) {
                    rows.add(JsonUtil.mapper().convertValue(item, new TypeReference<Map<String, Object>>() {
                    }));
                } else {
                    // 标量数组元素包装为单列 value
                    Map<String, Object> one = new LinkedHashMap<>();
                    one.put("value", JsonUtil.mapper().convertValue(item, Object.class));
                    rows.add(one);
                }
            }
        } else if (root != null && root.isObject()) {
            // 响应是单个对象时，将其视为一行
            rows.add(JsonUtil.mapper().convertValue(root, new TypeReference<Map<String, Object>>() {
            }));
        }
        return rows;
    }

    /**
     * 在 JSON 节点中递归查找第一个数组节点，用于兼容不同 REST 接口的分页/包裹结构。
     *
     * <p>按固定顺序探测常见包裹字段：data、rows、items、list、records、result、content。
     *
     * @param node 待搜索的 JSON 节点
     * @return 找到的数组节点；未找到返回 null
     */
    private JsonNode findArray(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (node.isArray()) {
            return node;
        }
        if (node.isObject()) {
            for (String key : new String[]{"data", "rows", "items", "list", "records", "result", "content"}) {
                JsonNode child = node.get(key);
                if (child == null) {
                    continue;
                }
                JsonNode found = findArray(child);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /**
     * HTTP 请求结果内部载体：状态码与响应体文本。
     */
    private static class HttpResult {
        /** HTTP 状态码 */
        int status;
        /** 响应体（UTF-8 文本） */
        String body;
    }

    /**
     * 发送通用 HTTP 请求（基于 HttpURLConnection）。
     *
     * <p>连接超时 4 秒、读取超时 6 秒；默认 Accept 为 application/json, * / *，Content-Type 为 application/json；
     * 当用户名非空时附加 Basic 认证头；仅 POST/PUT/PATCH 且 body 非空时写入请求体。
     * 4xx/5xx 不抛异常，而是读取 errorStream 返回状态码与响应体供调用方判断。
     *
     * @param method       HTTP 方法
     * @param url          请求地址
     * @param user         用户名（为空则不附加认证头）
     * @param password     密码
     * @param extraHeaders 额外请求头，可为 null
     * @param body         请求体，可为 null
     * @return 包含状态码与响应体的 HttpResult
     * @throws Exception 网络异常
     */
    private HttpResult httpRequest(String method, String url, String user, String password,
                                   Map<String, String> extraHeaders, String body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(6000);
        conn.setRequestProperty("Accept", "application/json, */*");
        conn.setRequestProperty("Content-Type", "application/json");
        if (!user.isBlank()) {
            // Basic 认证头：Base64(user:password)
            String token = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
            conn.setRequestProperty("Authorization", "Basic " + token);
        }
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        if (body != null && ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method))) {
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        HttpResult result = new HttpResult();
        result.status = conn.getResponseCode();
        // 4xx/5xx 读取 errorStream，否则读取正常输入流
        InputStream is = result.status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        result.body = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
        return result;
    }

    // ==================== 文件 / MinIO / MQTT ====================

    /**
     * 将文件内容字节解析为行列表。
     *
     * <p>解析策略：去除 UTF-8 BOM 与首尾空白；按扩展名优先选择 CSV 或 JSONL；
     * 其余情况依次尝试 JSON（整体解析并查找数组/对象）、JSONL、最后回退 CSV。
     *
     * @param bytes 文件原始字节（按 UTF-8 解码）
     * @param name  文件名（用于判断扩展名）
     * @param limit 最大行数
     * @return 数据行列表
     */
    private List<Map<String, Object>> parseRows(byte[] bytes, String name, int limit) {
        // 按 UTF-8 解码并移除 BOM
        String text = new String(bytes, StandardCharsets.UTF_8).replace("\uFEFF", "").trim();
        if (text.isEmpty()) {
            return new ArrayList<>();
        }
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".csv")) {
            return parseCsv(text, limit);
        }
        if (lower.endsWith(".jsonl") || lower.endsWith(".ndjson")) {
            return parseJsonLines(text, limit);
        }
        try {
            // 尝试整体按 JSON 解析：数组取元素，对象视为单行
            JsonNode root = JsonUtil.mapper().readTree(text);
            JsonNode arr = findArray(root);
            if (arr != null) {
                return jsonArrayRows(arr, limit);
            }
            if (root != null && root.isObject()) {
                List<Map<String, Object>> one = new ArrayList<>();
                one.add(JsonUtil.mapper().convertValue(root, new TypeReference<Map<String, Object>>() {
                }));
                return one;
            }
        } catch (Exception ignored) {
            // fall through to JSONL / CSV
        }
        try {
            // 整体 JSON 解析失败时尝试按行解析 JSONL
            List<Map<String, Object>> lines = parseJsonLines(text, limit);
            if (!lines.isEmpty()) {
                return lines;
            }
        } catch (Exception ignored) {
            // fall through to CSV
        }
        // 最终回退为 CSV 解析
        return parseCsv(text, limit);
    }

    /**
     * 将 JSON 数组节点转换为行列表；对象元素直接映射，标量元素包装为 {"value": ...}。
     *
     * @param arr   JSON 数组节点
     * @param limit 最大行数
     * @return 数据行列表
     */
    private List<Map<String, Object>> jsonArrayRows(JsonNode arr, int limit) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (JsonNode item : arr) {
            if (rows.size() >= limit) {
                break;
            }
            if (item.isObject()) {
                rows.add(JsonUtil.mapper().convertValue(item, new TypeReference<Map<String, Object>>() {
                }));
            } else {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("value", JsonUtil.mapper().convertValue(item, Object.class));
                rows.add(one);
            }
        }
        return rows;
    }

    /**
     * 逐行解析 JSON Lines 文本（每行一个 JSON 对象），跳过空行与非法行。
     *
     * @param text  JSONL 文本
     * @param limit 最大行数
     * @return 数据行列表
     * @throws BusinessException 一行有效对象都解析不出时抛出 45039
     */
    private List<Map<String, Object>> parseJsonLines(String text, int limit) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String line : text.split("\\r?\\n")) {
            if (line.isBlank()) {
                continue;
            }
            if (rows.size() >= limit) {
                break;
            }
            try {
                JsonNode node = JsonUtil.mapper().readTree(line.trim());
                if (node.isObject()) {
                    rows.add(JsonUtil.mapper().convertValue(node, new TypeReference<Map<String, Object>>() {
                    }));
                }
            } catch (Exception ignored) {
                // skip invalid line
            }
        }
        if (rows.isEmpty()) {
            throw new BusinessException(45039, "无法解析 JSON / JSONL 数据");
        }
        return rows;
    }

    /**
     * 解析 CSV 文本：首行非空行作为表头，后续非空行按表头映射为列值。
     *
     * @param text  CSV 文本
     * @param limit 最大行数
     * @return 数据行列表
     */
    private List<Map<String, Object>> parseCsv(String text, int limit) {
        // 统一换行符后按行拆分
        String[] lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n");
        int headerIdx = -1;
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].isBlank()) {
                headerIdx = i;
                break;
            }
        }
        if (headerIdx < 0) {
            return new ArrayList<>();
        }
        List<String> header = parseCsvLine(lines[headerIdx]);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = headerIdx + 1; i < lines.length && rows.size() < limit; i++) {
            if (lines[i].isBlank()) {
                continue;
            }
            List<String> cols = parseCsvLine(lines[i]);
            Map<String, Object> row = new LinkedHashMap<>();
            for (int c = 0; c < header.size(); c++) {
                String key = header.get(c).trim();
                if (key.isEmpty()) {
                    continue;
                }
                // 当前行列数不足时补空串
                row.put(key, c < cols.size() ? cols.get(c) : "");
            }
            rows.add(row);
        }
        return rows;
    }

    /**
     * 解析单行 CSV，支持双引号包裹字段及双引号转义（"" 表示一个 "）。
     *
     * @param line CSV 行文本
     * @return 字段列表
     */
    private List<String> parseCsvLine(String line) {
        List<String> cols = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                if (inQuotes && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    // 转义双引号
                    cur.append('"');
                    i++;
                } else {
                    // 切换引号状态
                    inQuotes = !inQuotes;
                }
            } else if (ch == ',' && !inQuotes) {
                // 非引号内的逗号作为字段分隔符
                cols.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        cols.add(cur.toString());
        return cols;
    }

    /**
     * 构建 MinIO 客户端；仅服务器配置的同一端点可以使用内部默认凭证。
     *
     * @param url      MinIO 端点地址
     * @param user     数据源配置的 accessKey
     * @param password 数据源配置的 secretKey
     * @return MinioClient 实例
     */
    private MinioClient minioClient(String url, String user, String password) {
        if ((user.isBlank() || password.isBlank()) && !url.equals(appProperties.getMinio().getEndpoint())) {
            throw new BusinessException(45000, "外部 MinIO 服务需要填写访问凭证");
        }
        String access = user.isBlank() ? appProperties.getMinio().getAccessKey() : user;
        String secret = password.isBlank() ? appProperties.getMinio().getSecretKey() : password;
        return MinioClient.builder().endpoint(url).credentials(access, secret).build();
    }

    /**
     * MQTT 连通性探测：使用原始 Socket 手动构造并发送 MQTT 3.1.1 CONNECT 报文，
     * 校验返回的 CONNACK 报文类型与返回码是否为 0。
     *
     * <p>协议细节：固定头 0x10 + 剩余长度（变长编码）；可变头包含协议名 "MQTT"、协议级别 4、
     * 连接标志（Clean Session 0x02，可选用户名 0x80 / 密码 0x40）、KeepAlive 60 秒；
     * 载荷为随机客户端 ID 及可选用户名、密码。连接与读取超时均为 3 秒。
     *
     * @param url      MQTT 地址，形如 mqtt://host:1883，未指定端口默认 1883
     * @param user     用户名，可为空
     * @param password 密码，可为空
     * @throws Exception 地址非法、连接失败、未收到合法 CONNACK 或返回码非 0
     */
    private void mqttProbe(String url, String user, String password) throws Exception {
        URI uri = URI.create(url);
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 1883;
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("MQTT 地址格式应为 mqtt://host:1883");
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 3000);
            socket.setSoTimeout(3000);
            // 构造 CONNECT 报文载荷：随机客户端 ID + 可选用户名/密码
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            writeMqttUtf(payload, "ontology-probe-" + UUID.randomUUID().toString().substring(0, 8));
            // 连接标志：0x02 表示 Clean Session
            int flags = 0x02;
            boolean hasUser = user != null && !user.isBlank();
            boolean hasPass = password != null && !password.isBlank();
            if (hasUser || hasPass) {
                flags |= 0x80;
                writeMqttUtf(payload, hasUser ? user : "");
                if (hasPass) {
                    flags |= 0x40;
                    writeMqttUtf(payload, password);
                }
            }
            // 构造 CONNECT 可变头：协议名、协议级别、连接标志、KeepAlive
            ByteArrayOutputStream variable = new ByteArrayOutputStream();
            writeMqttUtf(variable, "MQTT");
            variable.write(4);
            variable.write(flags);
            variable.write(0);
            variable.write(60);
            byte[] varBytes = variable.toByteArray();
            byte[] payloadBytes = payload.toByteArray();
            OutputStream out = socket.getOutputStream();
            // 固定头：报文类型 CONNECT(0x10) + 剩余长度
            out.write(0x10);
            writeMqttRemainingLength(out, varBytes.length + payloadBytes.length);
            out.write(varBytes);
            out.write(payloadBytes);
            out.flush();
            // 读取 CONNACK：固定 4 字节（报文类型 1 + 剩余长度 1 + 标志 1 + 返回码 1）
            byte[] resp = socket.getInputStream().readNBytes(4);
            if (resp.length < 4) {
                throw new IOException("未收到 MQTT CONNACK");
            }
            if ((resp[0] & 0xF0) != 0x20) {
                throw new IOException("非 MQTT CONNACK 响应");
            }
            int rc = resp[3] & 0xFF;
            if (rc != 0) {
                throw new IOException("MQTT CONNACK 返回码 " + rc + "：" + mqttReason(rc));
            }
        }
    }

    /**
     * 写入 MQTT UTF-8 编码字符串：2 字节大端长度前缀 + UTF-8 字节内容。
     *
     * @param out  输出缓冲
     * @param text 字符串
     */
    private void writeMqttUtf(ByteArrayOutputStream out, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.write((bytes.length >> 8) & 0xFF);
        out.write(bytes.length & 0xFF);
        out.write(bytes, 0, bytes.length);
    }

    /**
     * 写入 MQTT 剩余长度字段（变长编码：每字节 7 位有效数据 + 最高位续传标志）。
     *
     * @param out       输出流
     * @param remaining 剩余字节长度
     * @throws IOException 写出失败
     */
    private void writeMqttRemainingLength(OutputStream out, int remaining) throws IOException {
        do {
            int digit = remaining % 128;
            remaining /= 128;
            if (remaining > 0) {
                digit |= 0x80;
            }
            out.write(digit);
        } while (remaining > 0);
    }

    /**
     * 将 MQTT CONNACK 返回码翻译为中文说明。
     *
     * @param code CONNACK 返回码（1~5）
     * @return 中文错误描述
     */
    private String mqttReason(int code) {
        switch (code) {
            case 1:
                return "不支持的协议版本";
            case 2:
                return "客户端标识被拒绝";
            case 3:
                return "服务不可用";
            case 4:
                return "用户名或密码错误";
            case 5:
                return "未授权";
            default:
                return "未知错误";
        }
    }

    // ==================== 字段映射 ====================

    /**
     * 查询所有字段映射配置。
     *
     * @return 映射列表，每项包含 id、name、dsId、table、target、mappings（解析后的列表）、status
     */
    public List<Map<String, Object>> listMappings() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ds_mapping ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("dsId", r.get("datasource_id"));
            m.put("table", r.get("source_table"));
            m.put("target", r.get("target_object"));
            // mappings_json 反序列化为 source/target 映射对列表
            m.put("mappings", JsonUtil.parseMapList(String.valueOf(r.get("mappings_json") == null ? "" : r.get("mappings_json"))));
            m.put("status", r.get("status"));
            result.add(m);
        }
        return result;
    }

    /**
     * 新增或更新字段映射（源表字段 -> 本体对象属性）。
     *
     * <p>会校验目标对象类型（ont_object_type.code）必须存在；mappings 支持直接传字符串或对象数组。
     *
     * @param id   映射主键，大于 0 表示更新
     * @param body 请求体，兼容 dsId/datasourceId、table/sourceTable、target/targetObject 别名
     * @return 保存后的映射视图
     * @throws BusinessException 名称为空（45010）、目标对象为空（45011）或目标对象类型不存在（45012）
     */
    public Map<String, Object> saveMapping(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(45010, "映射名称不能为空");
        }
        long dsId = JsonUtil.lng(body, "dsId", JsonUtil.lng(body, "datasourceId", 0));
        String table = JsonUtil.str(body, "table", JsonUtil.str(body, "sourceTable", ""));
        String target = JsonUtil.str(body, "target", JsonUtil.str(body, "targetObject", ""));
        if (target.isEmpty()) {
            throw new BusinessException(45011, "目标对象类型不能为空");
        }
        // 校验目标本体对象类型存在
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM ont_object_type WHERE code = ?", Integer.class, target);
        if (exists == null || exists == 0) {
            throw new BusinessException(45012, "目标对象类型不存在：" + target);
        }
        Object mappingsObj = body.get("mappings");
        String mappingsJson = mappingsObj instanceof String ? String.valueOf(mappingsObj) : JsonUtil.toJson(mappingsObj == null ? new ArrayList<>() : mappingsObj);
        String status = JsonUtil.str(body, "status", "启用");
        if (id > 0) {
            jdbc.update("UPDATE ds_mapping SET name=?, datasource_id=?, source_table=?, target_object=?, mappings_json=?, status=? WHERE id=?",
                    name, dsId > 0 ? dsId : null, table, target, mappingsJson, status, id);
        } else {
            jdbc.update("INSERT INTO ds_mapping (name, datasource_id, source_table, target_object, mappings_json, status) VALUES (?,?,?,?,?,?)",
                    name, dsId > 0 ? dsId : null, table, target, mappingsJson, status);
        }
        auditService.log(id > 0 ? "更新字段映射" : "新增字段映射", name, "成功", table + " -> " + target);
        return listMappings().stream().filter(m -> name.equals(m.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除指定字段映射。
     *
     * @param id 映射主键
     */
    public void deleteMapping(long id) {
        // 被关系映射引用的字段映射禁止直接删除，避免关系映射配置悬空
        Integer refs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ds_relation_mapping WHERE subject_mapping_id = ? OR object_mapping_id = ?",
                Integer.class, id, id);
        if (refs != null && refs > 0) {
            throw new BusinessException(45035, "该字段映射已被关系映射引用，请先删除相关关系映射");
        }
        jdbc.update("DELETE FROM ds_sync_task_mapping WHERE mapping_id = ?", id);
        jdbc.update("DELETE FROM ds_mapping WHERE id = ?", id);
    }

    // ==================== 关系映射 ====================

    /**
     * 查询所有数据源关系映射配置。
     *
     * <p>返回字段包含关系映射基本信息，以及数据源名称、起点/终点字段映射名称和目标对象类型，
     * 便于前端列表直接展示与编辑回填。</p>
     *
     * @return 关系映射列表
     */
    public List<Map<String, Object>> listRelationMappings() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT r.*, d.name AS ds_name, sm.name AS subject_mapping_name, om.name AS object_mapping_name, " +
                        "sm.target_object AS subject_target, om.target_object AS object_target, " +
                        "rel.name AS relation_name, rel.subject_type AS relation_subject_type, rel.object_type AS relation_object_type, " +
                        "DATE_FORMAT(r.updated_at, '%Y-%m-%d %H:%i:%s') AS updated_fmt " +
                        "FROM ds_relation_mapping r " +
                        "LEFT JOIN ds_datasource d ON d.id = r.datasource_id " +
                        "LEFT JOIN ds_mapping sm ON sm.id = r.subject_mapping_id " +
                        "LEFT JOIN ds_mapping om ON om.id = r.object_mapping_id " +
                        "LEFT JOIN ont_relation rel ON rel.relation_key = r.relation_key " +
                        "ORDER BY r.id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", r.get("id"));
            item.put("name", r.get("name"));
            item.put("dsId", r.get("datasource_id"));
            item.put("datasourceId", r.get("datasource_id"));
            item.put("dsName", r.get("ds_name"));
            item.put("relationKey", r.get("relation_key"));
            item.put("relationName", r.get("relation_name"));
            item.put("relationSubjectType", r.get("relation_subject_type"));
            item.put("relationObjectType", r.get("relation_object_type"));
            item.put("subjectMappingId", r.get("subject_mapping_id"));
            item.put("subjectMappingName", r.get("subject_mapping_name"));
            item.put("subjectTarget", r.get("subject_target"));
            item.put("subjectColumn", r.get("subject_column"));
            item.put("objectMappingId", r.get("object_mapping_id"));
            item.put("objectMappingName", r.get("object_mapping_name"));
            item.put("objectTarget", r.get("object_target"));
            item.put("objectColumn", r.get("object_column"));
            item.put("status", r.get("status"));
            item.put("updatedAt", r.get("updated_fmt"));
            result.add(item);
        }
        return result;
    }

    /**
     * 新增或更新关系映射：把源表字段关联到 TBox 中已定义的实例关系。
     *
     * <p>校验规则：关系标识必须存在；起点/终点字段映射必须存在且属于同一数据源；
     * 两端目标对象类型必须与关系定义要求的 subject/object 类型兼容（支持子类）。</p>
     *
     * @param id   关系映射主键，大于 0 表示更新
     * @param body 请求体，兼容 dsId/datasourceId、subjectMappingId/subjectId、objectMappingId/objectId 等别名
     * @return 保存后的关系映射视图
     * @throws BusinessException 参数非法或关系/类型校验失败
     */
    public Map<String, Object> saveRelationMapping(long id, Map<String, Object> body) {
        long dsId = JsonUtil.lng(body, "dsId", JsonUtil.lng(body, "datasourceId", 0));
        String relationKey = JsonUtil.str(body, "relationKey");
        long subjectMappingId = JsonUtil.lng(body, "subjectMappingId", JsonUtil.lng(body, "subjectId", 0));
        String subjectColumn = JsonUtil.str(body, "subjectColumn").trim();
        long objectMappingId = JsonUtil.lng(body, "objectMappingId", JsonUtil.lng(body, "objectId", 0));
        String objectColumn = JsonUtil.str(body, "objectColumn").trim();
        String status = JsonUtil.str(body, "status", "启用");
        if (relationKey.isEmpty()) {
            throw new BusinessException(45030, "本体关系不能为空");
        }
        if (subjectMappingId <= 0 || objectMappingId <= 0 || subjectColumn.isEmpty() || objectColumn.isEmpty()) {
            throw new BusinessException(45031, "起点/终点字段映射及关联字段不能为空");
        }
        Map<String, Object> subjectMapping = requireMappingRow(subjectMappingId);
        Map<String, Object> objectMapping = requireMappingRow(objectMappingId);
        long subjectDsId = asLong(subjectMapping.get("datasource_id"), 0);
        long objectDsId = asLong(objectMapping.get("datasource_id"), 0);
        if (subjectDsId <= 0 || objectDsId <= 0 || subjectDsId != objectDsId) {
            throw new BusinessException(45032, "关系映射两端字段映射必须属于同一数据源");
        }
        if (dsId > 0 && dsId != subjectDsId) {
            throw new BusinessException(45032, "所选数据源与字段映射所属数据源不一致");
        }
        if (dsId <= 0) {
            dsId = subjectDsId;
        }
        // 校验 TBox 中存在该关系定义
        List<Map<String, Object>> relRows = jdbc.queryForList("SELECT * FROM ont_relation WHERE relation_key = ?", relationKey);
        if (relRows.isEmpty()) {
            throw new BusinessException(45033, "本体中不存在该关系定义：" + relationKey);
        }
        Map<String, Object> relation = relRows.get(0);
        String subjectTarget = String.valueOf(subjectMapping.get("target_object"));
        String objectTarget = String.valueOf(objectMapping.get("target_object"));
        String requiredSubject = String.valueOf(relation.get("subject_type"));
        String requiredObject = String.valueOf(relation.get("object_type"));
        if (!graphService.isTypeCompatible(subjectTarget, requiredSubject)) {
            throw new BusinessException(45034, "起点对象类型「" + subjectTarget + "」与关系要求「" + requiredSubject + "」不兼容");
        }
        if (!graphService.isTypeCompatible(objectTarget, requiredObject)) {
            throw new BusinessException(45034, "终点对象类型「" + objectTarget + "」与关系要求「" + requiredObject + "」不兼容");
        }
        String name = JsonUtil.str(body, "name").trim();
        if (name.isEmpty()) {
            // 未填写名称时自动生成可读名称，便于同步日志与列表识别
            name = String.valueOf(relation.get("name")) + "：" + subjectMapping.get("name") + "." + subjectColumn
                    + " → " + objectMapping.get("name") + "." + objectColumn;
        }
        if (name.length() > 128) {
            name = name.substring(0, 128);
        }
        if (id > 0) {
            jdbc.update("UPDATE ds_relation_mapping SET name=?, datasource_id=?, relation_key=?, subject_mapping_id=?, " +
                            "subject_column=?, object_mapping_id=?, object_column=?, status=? WHERE id=?",
                    name, dsId, relationKey, subjectMappingId, subjectColumn, objectMappingId, objectColumn, status, id);
        } else {
            jdbc.update("INSERT INTO ds_relation_mapping (name, datasource_id, relation_key, subject_mapping_id, subject_column, " +
                            "object_mapping_id, object_column, status) VALUES (?,?,?,?,?,?,?,?)",
                    name, dsId, relationKey, subjectMappingId, subjectColumn, objectMappingId, objectColumn, status);
        }
        long savedId = id;
        if (savedId <= 0) {
            // 新增后用名称+关系标识回查主键，避免跨连接使用 LAST_INSERT_ID 导致取不到值
            Long generated = jdbc.queryForObject(
                    "SELECT id FROM ds_relation_mapping WHERE name = ? AND relation_key = ? ORDER BY id DESC LIMIT 1",
                    Long.class, name, relationKey);
            savedId = generated == null ? 0 : generated;
        }
        auditService.log(id > 0 ? "更新关系映射" : "新增关系映射", name, "成功", relationKey);
        long finalSavedId = savedId;
        return listRelationMappings().stream()
                .filter(r -> asLong(r.get("id"), 0) == finalSavedId)
                .findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除关系映射配置。
     *
     * <p>历史已生成的 ABox 关系边不会立即删除，将在同步任务下次执行时按差量清理。</p>
     *
     * @param id 关系映射主键
     */
    public void deleteRelationMapping(long id) {
        jdbc.update("DELETE FROM ds_relation_mapping WHERE id = ?", id);
        auditService.log("删除关系映射", String.valueOf(id), "成功", "");
    }

    /**
     * 按主键读取字段映射行，不存在时抛出业务异常。
     *
     * @param id 字段映射主键
     * @return 字段映射表原始行
     */
    private Map<String, Object> requireMappingRow(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ds_mapping WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(45031, "字段映射不存在：" + id);
        }
        return rows.get(0);
    }

    // ==================== 同步任务 ====================

    /**
     * 查询所有同步任务列表。
     *
     * @return 任务列表，每项包含 id、name、dsId、mappingId、source、target、freq、status、lastRun、lastResult
     */
    public List<Map<String, Object>> listSyncTasks() {
        // 格式化 last_run_at 便于前端展示
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT t.*, DATE_FORMAT(t.last_run_at, '%Y-%m-%d %H:%i:%s') AS last_run_fmt FROM ds_sync_task t ORDER BY t.id");
        // 一次性读取任务与字段映射关联，避免逐条任务查询
        Map<Long, List<Long>> taskMappings = new HashMap<>();
        List<Map<String, Object>> links = jdbc.queryForList("SELECT task_id, mapping_id FROM ds_sync_task_mapping ORDER BY id");
        for (Map<String, Object> link : links) {
            long tid = asLong(link.get("task_id"), 0);
            long mid = asLong(link.get("mapping_id"), 0);
            if (tid > 0 && mid > 0) {
                taskMappings.computeIfAbsent(tid, k -> new ArrayList<>()).add(mid);
            }
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            long taskId = asLong(r.get("id"), 0);
            long legacyMappingId = asLong(r.get("mapping_id"), 0);
            List<Long> mappingIds = new ArrayList<>(taskMappings.getOrDefault(taskId, new ArrayList<>()));
            // 兼容旧任务：未写入关联表时回退到 ds_sync_task.mapping_id
            if (mappingIds.isEmpty() && legacyMappingId > 0) {
                mappingIds.add(legacyMappingId);
            }
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("dsId", r.get("datasource_id"));
            m.put("mappingId", legacyMappingId);
            m.put("mappingIds", mappingIds);
            m.put("source", r.get("source_desc"));
            m.put("target", r.get("target_desc"));
            m.put("freq", r.get("frequency"));
            m.put("status", r.get("status"));
            m.put("lastRun", r.get("last_run_fmt") == null ? "" : r.get("last_run_fmt"));
            m.put("lastResult", r.get("last_result"));
            result.add(m);
        }
        return result;
    }

    /**
     * 新增或更新同步任务配置。
     *
     * <p>支持一次绑定多个字段映射（mappingIds），同步时先写入全部节点再按关系映射生成关系边；
     * 找不到关联表记录的旧任务继续使用单 mappingId。</p>
     *
     * @param id   任务主键，大于 0 表示更新
     * @param body 请求体，兼容 freq/frequency、dsId/datasourceId、mappingIds/mappingId 别名
     * @return 保存后的任务视图
     * @throws BusinessException 任务名称为空（45020）、未选择映射（45022）或映射不存在/数据源不一致（45023）
     */
    public Map<String, Object> saveSyncTask(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(45020, "同步任务名称不能为空");
        }
        long dsId = JsonUtil.lng(body, "dsId", JsonUtil.lng(body, "datasourceId", 0));
        // 解析字段映射多选：兼容旧前端只传单个 mappingId
        Set<Long> mappingIds = new LinkedHashSet<>();
        Object mappingIdsObj = body.get("mappingIds");
        if (mappingIdsObj instanceof Collection<?> coll) {
            for (Object v : coll) {
                long mid = asLong(v, 0);
                if (mid > 0) {
                    mappingIds.add(mid);
                }
            }
        }
        long singleMappingId = JsonUtil.lng(body, "mappingId", 0);
        if (mappingIds.isEmpty() && singleMappingId > 0) {
            mappingIds.add(singleMappingId);
        }
        if (mappingIds.isEmpty()) {
            throw new BusinessException(45022, "请至少选择一个字段映射");
        }
        // 校验每个字段映射存在，且与任务数据源一致；未指定数据源时自动取首个映射所属数据源
        for (Long mid : mappingIds) {
            Map<String, Object> mapping = requireMappingRow(mid);
            long mappingDsId = asLong(mapping.get("datasource_id"), 0);
            if (dsId > 0 && mappingDsId > 0 && dsId != mappingDsId) {
                throw new BusinessException(45023, "字段映射「" + mapping.get("name") + "」不属于所选数据源");
            }
            if (dsId <= 0 && mappingDsId > 0) {
                dsId = mappingDsId;
            }
        }
        long primaryMappingId = mappingIds.iterator().next();
        String source = JsonUtil.str(body, "source");
        String target = JsonUtil.str(body, "target");
        String freq = JsonUtil.str(body, "freq", JsonUtil.str(body, "frequency", "每 10 分钟"));
        String status = JsonUtil.str(body, "status", "启用");
        long savedId = id;
        if (id > 0) {
            jdbc.update("UPDATE ds_sync_task SET name=?, datasource_id=?, mapping_id=?, source_desc=?, target_desc=?, frequency=?, status=? WHERE id=?",
                    name, dsId > 0 ? dsId : null, primaryMappingId, source, target, freq, status, id);
        } else {
            jdbc.update("INSERT INTO ds_sync_task (name, datasource_id, mapping_id, source_desc, target_desc, frequency, status) VALUES (?,?,?,?,?,?,?)",
                    name, dsId > 0 ? dsId : null, primaryMappingId, source, target, freq, status);
            Long generated = jdbc.queryForObject(
                    "SELECT id FROM ds_sync_task WHERE name = ? ORDER BY id DESC LIMIT 1", Long.class, name);
            savedId = generated == null ? 0 : generated;
        }
        // 重写任务与字段映射关联表，保证多次编辑后关联关系准确
        jdbc.update("DELETE FROM ds_sync_task_mapping WHERE task_id = ?", savedId);
        for (Long mid : mappingIds) {
            jdbc.update("INSERT INTO ds_sync_task_mapping (task_id, mapping_id) VALUES (?,?)", savedId, mid);
        }
        auditService.log(id > 0 ? "更新同步任务" : "新建同步任务", name, "成功", freq);
        long finalSavedId = savedId;
        return listSyncTasks().stream().filter(t -> asLong(t.get("id"), 0) == finalSavedId).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除同步任务及其历史同步日志。
     *
     * <p>副作用：先删除 ds_sync_log 中该任务的日志，再删除 ds_sync_task 记录。
     *
     * @param id 任务主键
     */
    public void deleteSyncTask(long id) {
        // 清理任务日志、字段映射关联及同步台账（图谱中已生成的数据不在此处自动删除）
        jdbc.update("DELETE FROM ds_sync_log WHERE task_id = ?", id);
        jdbc.update("DELETE FROM ds_sync_task_mapping WHERE task_id = ?", id);
        jdbc.update("DELETE FROM ds_sync_node WHERE task_id = ?", id);
        jdbc.update("DELETE FROM ds_sync_edge WHERE task_id = ?", id);
        jdbc.update("DELETE FROM ds_sync_task WHERE id = ?", id);
    }

    /**
     * 查询指定同步任务最近 50 条同步日志。
     *
     * @param taskId 任务主键
     * @return 日志列表，按 id 倒序，包含 taskId、status、records、message、startedAt、finishedAt
     */
    public List<Map<String, Object>> syncLogs(long taskId) {
        return jdbc.queryForList(
                "SELECT id, task_id AS taskId, status, records_count AS records, edges_count AS edges, message, " +
                        "DATE_FORMAT(started_at, '%Y-%m-%d %H:%i:%s') AS startedAt, DATE_FORMAT(finished_at, '%Y-%m-%d %H:%i:%s') AS finishedAt " +
                        "FROM ds_sync_log WHERE task_id = ? ORDER BY id DESC LIMIT 50", taskId);
    }

    /**
     * 执行一次数据同步：读取数据源行 -> 按字段映射转换属性 -> 写入 Fuseki 图谱节点 -> 记录同步日志。
     *
     * <p>前置校验依次为：任务存在、已绑定数据源、数据源存在且状态不为「异常」、映射存在且映射项非空；
     * 任一校验失败都通过 {@link #failSync} 记录失败日志并返回结果，不抛异常。
     *
     * <p>副作用：写 ds_sync_log（新增日志）、ds_sync_task（last_run_at/last_result）、
     * ds_datasource（成功时更新 last_sync_at）、Fuseki ABox（通过 graphService.addNode）、审计日志。
     *
     * @param taskId 同步任务主键
     * @return 同步结果：status、records（写入节点数）、readRows（读取行数）、message
     * @throws BusinessException 任务不存在时抛出 45021
     */
    public Map<String, Object> runSync(long taskId) {
        // 同步调用入口：租户取自当前请求上下文（后台线程调用请用 runSync(taskId, tenant)）
        return runSync(taskId, ContextUtil.tenantId());
    }

    /**
     * 触发一次异步同步：接口立即返回「运行中」，实际执行在后台线程完成。
     *
     * <p>为什么异步：一次同步要写几百个节点与关系边，每个都要与 Fuseki 做 SPARQL 往返，
     * 实测 320 行约 50 秒，同步阻塞会让页面长时间无响应。改为异步后前端先拿到「已开始」，
     * 再轮询 {@link #syncRunStatus(long)} 获取最终结果并弹出完成提示。</p>
     *
     * <p>互斥：同一任务正在执行时再次调用抛 45022，避免两次任务互相清理刚写入的节点。</p>
     *
     * @param taskId 同步任务主键
     * @return 运行中结果：status=运行中、taskId、taskName、message
     * @throws BusinessException 任务不存在 45021、任务正在执行中 45022
     */
    public Map<String, Object> triggerSync(long taskId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, name FROM ds_sync_task WHERE id = ?", taskId);
        if (rows.isEmpty()) {
            throw new BusinessException(45021, "同步任务不存在");
        }
        String taskName = String.valueOf(rows.get(0).get("name"));
        // 先占位再提交：ConcurrentHashMap.newKeySet().add 返回 false 说明已有线程在执行该任务
        if (!syncRunning.add(taskId)) {
            throw new BusinessException(45022, "同步任务正在执行中，请等待本次执行完成后再试");
        }
        // 后台线程拿不到 HttpServletRequest，必须在请求线程里先取出租户，显式传给执行方法
        String tenant = ContextUtil.tenantId();
        syncPool.submit(() -> {
            try {
                runSync(taskId, tenant);
            } catch (Exception ex) {
                // 线程池任务不能向外抛异常，失败原因已由 runSync 写入 ds_sync_log
            } finally {
                // 无论成功失败都要释放互斥标记，否则该任务将永久处于「执行中」
                syncRunning.remove(taskId);
            }
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "运行中");
        out.put("taskId", taskId);
        out.put("taskName", taskName);
        out.put("message", "同步已开始执行，完成后会自动提示，也可在「日志」中查看");
        return out;
    }

    /**
     * 查询同步任务的执行状态，供前端轮询使用。
     *
     * <p>返回 running=true 表示后台线程仍在执行；running=false 时带上最近一次执行日志的
     * status / message / records / edges / finishedAt，前端据此弹出完成或失败提示。</p>
     *
     * @param taskId 同步任务主键
     * @return 状态信息：running、以及最近一次日志的结果字段（无日志时不含这些字段）
     */
    public Map<String, Object> syncRunStatus(long taskId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", taskId);
        out.put("running", syncRunning.contains(taskId));
        List<Map<String, Object>> logs = jdbc.queryForList(
                "SELECT status, records_count, edges_count, message, finished_at FROM ds_sync_log"
                        + " WHERE task_id = ? ORDER BY id DESC LIMIT 1", taskId);
        if (!logs.isEmpty()) {
            Map<String, Object> last = logs.get(0);
            out.put("status", last.get("status"));
            out.put("records", last.get("records_count"));
            out.put("edges", last.get("edges_count"));
            out.put("message", last.get("message"));
            out.put("finishedAt", last.get("finished_at"));
        }
        return out;
    }

    /**
     * 同步执行实现（显式指定租户）。
     *
     * <p>异步入口在后台线程调用本方法，因此租户必须由调用方传入，
     * 不能依赖 {@link ContextUtil#tenantId()}（后台线程无请求上下文，会退化为 default 租户）。</p>
     *
     * @param taskId 同步任务主键
     * @param tenant 租户 ID，用于确定 ABox 命名图
     * @return 同步结果
     */
    Map<String, Object> runSync(long taskId, String tenant) {
        // 同步任务在公开演示环境放行：演示需要展示「数据源 → ABox」的完整链路，
        // 因此不再调用 sandbox.requireCustomConnection()；读取统一走 readRows（不做沙箱校验），
        // 而数据源测试、表清单、数据预览等其它外部连接仍保持原有拦截。
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ds_sync_task WHERE id = ?", taskId);
        if (rows.isEmpty()) {
            throw new BusinessException(45021, "同步任务不存在");
        }
        Map<String, Object> task = rows.get(0);
        String taskName = String.valueOf(task.get("name"));
        long dsId = asLong(task.get("datasource_id"), 0);
        long legacyMappingId = asLong(task.get("mapping_id"), 0);
        Map<String, Object> result = new LinkedHashMap<>();
        // 前置校验 1：必须绑定数据源
        if (dsId <= 0) {
            return failSync(taskId, taskName, dsId, result, "同步任务未绑定数据源");
        }
        List<Map<String, Object>> dsRows = jdbc.queryForList("SELECT * FROM ds_datasource WHERE id = ?", dsId);
        if (dsRows.isEmpty()) {
            return failSync(taskId, taskName, dsId, result, "绑定的数据源不存在");
        }
        Map<String, Object> ds = dsRows.get(0);
        String dsName = String.valueOf(ds.get("name"));
        String dsStatus = String.valueOf(ds.get("status"));
        // 前置校验 2：数据源连接状态异常时拒绝同步，提示先做连接测试
        if ("异常".equals(dsStatus)) {
            return failSync(taskId, taskName, dsId, result, "数据源「" + dsName + "」连接状态异常，请先执行连接测试");
        }
        // 前置校验 3：任务至少绑定一个字段映射（优先关联表，兼容旧任务单 mapping_id）
        List<Long> mappingIds = loadTaskMappingIds(taskId, legacyMappingId);
        if (mappingIds.isEmpty()) {
            return failSync(taskId, taskName, dsId, result, "同步任务未配置有效的字段映射");
        }
        List<Map<String, Object>> mappingRows = new ArrayList<>();
        for (Long mid : mappingIds) {
            List<Map<String, Object>> mRows = jdbc.queryForList("SELECT * FROM ds_mapping WHERE id = ?", mid);
            if (mRows.isEmpty()) {
                return failSync(taskId, taskName, dsId, result, "同步任务绑定的字段映射不存在：" + mid);
            }
            Map<String, Object> mapping = mRows.get(0);
            List<Map<String, Object>> mappingItems = JsonUtil.parseMapList(String.valueOf(
                    mapping.get("mappings_json") == null ? "" : mapping.get("mappings_json")));
            if (mappingItems.isEmpty()) {
                return failSync(taskId, taskName, dsId, result, "字段映射「" + mapping.get("name") + "」为空，无法执行同步");
            }
            mappingRows.add(mapping);
        }
        int records = 0;
        int readRows = 0;
        int edges = 0;
        String errorMsg = "";
        List<String> relationErrors = new ArrayList<>();
        // 租户来自方法参数：同步可能是后台线程执行，无法从请求上下文读取
        // 本次生成的节点：nodeId -> 追踪信息（所属映射 ID + 完整属性，用于下次清理旧属性/旧节点）
        Map<String, TrackedNode> newNodes = new LinkedHashMap<>();
        // 每个字段映射本次读取到的源行（保留原始行数据，供关系映射按关联字段匹配）
        Map<Long, List<SyncRow>> rowsByMapping = new HashMap<>();
        // 本次成功生成的关系边：relationKey|source|target -> 边追踪信息
        Map<String, EdgeTrack> successfulEdges = new LinkedHashMap<>();
        // 读取上次同步台账，用于差量清理旧节点、旧属性与旧关系边
        List<Map<String, Object>> priorNodes = jdbc.queryForList(
                "SELECT node_id, mapping_id, props_json FROM ds_sync_node WHERE task_id = ?", taskId);
        List<Map<String, Object>> priorEdges = jdbc.queryForList(
                "SELECT relation_mapping_id, relation_key, source_node_id, target_node_id FROM ds_sync_edge WHERE task_id = ?", taskId);
        try {
            // 第一阶段：同步所有字段映射，先写入全部实体节点并缓存源行数据
            for (Map<String, Object> mapping : mappingRows) {
                long mid = asLong(mapping.get("id"), 0);
                String targetObject = String.valueOf(mapping.get("target_object"));
                String sourceTable = mapping.get("source_table") == null ? "" : String.valueOf(mapping.get("source_table")).trim();
                List<Map<String, Object>> mappings = JsonUtil.parseMapList(String.valueOf(
                        mapping.get("mappings_json") == null ? "" : mapping.get("mappings_json")));
                // 最多读取 200 行源数据，避免单次同步量过大；这里用 readRows 读取，
                // 同步任务已在公开演示环境放行，不能再被 queryRows 的沙箱校验拦截
                List<Map<String, Object>> sourceRows = readRows(ds, sourceTable, 200, new LinkedHashMap<>());
                readRows += sourceRows.size();
                List<SyncRow> trackedRows = new ArrayList<>();
                for (int i = 0; i < sourceRows.size(); i++) {
                    Map<String, Object> row = sourceRows.get(i);
                    Map<String, Object> props = buildProps(row, mappings);
                    if (props.isEmpty()) {
                        continue;
                    }
                    // 节点 ID 优先级：code > id > alarmId > 任务+映射+行号兜底；标签优先级：name > label > 节点 ID
                    String fallbackId = "sync-" + taskId + "-" + mid + "-" + (i + 1);
                    String nodeId = normalizeNodeId(firstNonBlank(
                            str(props.get("code")), str(props.get("id")), str(props.get("alarmId")), fallbackId));
                    String label = firstNonBlank(str(props.get("name")), str(props.get("label")), nodeId);
                    Map<String, Object> node = new LinkedHashMap<>();
                    node.put("id", nodeId);
                    node.put("type", targetObject);
                    node.put("label", label);
                    node.put("props", props);
                    // 写入当前租户的 ABox 命名图
                    graphService.addNode(tenant, node);
                    records++;
                    newNodes.put(nodeId, new TrackedNode(mid, props));
                    trackedRows.add(new SyncRow(nodeId, row));
                }
                rowsByMapping.put(mid, trackedRows);
            }
            if (errorMsg.isEmpty()) {
                // 清理仍在本次结果中的节点上被移除的旧属性
                for (Map<String, Object> prior : priorNodes) {
                    String nodeId = String.valueOf(prior.get("node_id"));
                    TrackedNode current = newNodes.get(nodeId);
                    if (current == null) {
                        continue;
                    }
                    Map<String, Object> oldProps = JsonUtil.parseMap(
                            prior.get("props_json") == null ? "{}" : String.valueOf(prior.get("props_json")));
                    List<String> removedKeys = new ArrayList<>();
                    for (String oldKey : oldProps.keySet()) {
                        if (!current.props.containsKey(oldKey)) {
                            removedKeys.add(oldKey);
                        }
                    }
                    if (!removedKeys.isEmpty()) {
                        graphService.deleteNodeProperties(tenant, nodeId, removedKeys);
                    }
                }
                // 第二阶段：按启用的关系映射生成关系边
                List<Map<String, Object>> relMappings = jdbc.queryForList(
                        "SELECT * FROM ds_relation_mapping WHERE status = '启用' ORDER BY id");
                Map<String, EdgeTrack> candidateEdges = new LinkedHashMap<>();
                for (Map<String, Object> rel : relMappings) {
                    long relDsId = asLong(rel.get("datasource_id"), 0);
                    if (relDsId > 0 && relDsId != dsId) {
                        continue;
                    }
                    long subjMid = asLong(rel.get("subject_mapping_id"), 0);
                    long objMid = asLong(rel.get("object_mapping_id"), 0);
                    // 关系两端字段映射必须都在本任务中，才能保证两端节点均已写入
                    if (!rowsByMapping.containsKey(subjMid) || !rowsByMapping.containsKey(objMid)) {
                        continue;
                    }
                    String relationKey = JsonUtil.str(rel, "relation_key");
                    String subjectColumn = JsonUtil.str(rel, "subject_column");
                    String objectColumn = JsonUtil.str(rel, "object_column");
                    List<SyncRow> subjRows = rowsByMapping.get(subjMid);
                    List<SyncRow> objRows = rowsByMapping.get(objMid);
                    if (!subjRows.isEmpty() && !rowHasColumn(subjRows.get(0).row, subjectColumn)) {
                        throw new BusinessException(45405, "关系映射「" + rel.get("name") + "」起点关联字段不存在：" + subjectColumn);
                    }
                    if (!objRows.isEmpty() && !rowHasColumn(objRows.get(0).row, objectColumn)) {
                        throw new BusinessException(45405, "关系映射「" + rel.get("name") + "」终点关联字段不存在：" + objectColumn);
                    }
                    // 建立关联值 -> 节点 ID 索引，按等值条件匹配生成候选关系边
                    Map<String, List<String>> subjectIndex = indexRows(subjRows, subjectColumn);
                    Map<String, List<String>> objectIndex = indexRows(objRows, objectColumn);
                    long relId = asLong(rel.get("id"), 0);
                    for (Map.Entry<String, List<String>> entry : subjectIndex.entrySet()) {
                        List<String> targets = objectIndex.get(entry.getKey());
                        if (targets == null || targets.isEmpty()) {
                            continue;
                        }
                        for (String sourceNodeId : entry.getValue()) {
                            for (String targetNodeId : targets) {
                                String edgeKey = edgeKey(relationKey, sourceNodeId, targetNodeId);
                                candidateEdges.putIfAbsent(edgeKey,
                                        new EdgeTrack(relId, relationKey, sourceNodeId, targetNodeId));
                            }
                        }
                    }
                }
                // 逐条写入关系边，GraphService.createEdge 会校验关系定义、类型兼容与基数
                for (Map.Entry<String, EdgeTrack> entry : candidateEdges.entrySet()) {
                    EdgeTrack edge = entry.getValue();
                    try {
                        Map<String, Object> edgeBody = new LinkedHashMap<>();
                        edgeBody.put("source", GraphService.aboxNodeUri(tenant, edge.sourceNodeId));
                        edgeBody.put("target", GraphService.aboxNodeUri(tenant, edge.targetNodeId));
                        edgeBody.put("relationKey", edge.relationKey);
                        graphService.createEdge(tenant, edgeBody);
                        successfulEdges.put(entry.getKey(), edge);
                    } catch (Exception ex) {
                        relationErrors.add(rootMessage(ex));
                    }
                }
                edges = successfulEdges.size();
                // 第三阶段：差量清理上次生成本次不再产生的关系边（保护其他任务拥有的边）
                for (Map<String, Object> prior : priorEdges) {
                    String relationKey = String.valueOf(prior.get("relation_key"));
                    String sourceNodeId = String.valueOf(prior.get("source_node_id"));
                    String targetNodeId = String.valueOf(prior.get("target_node_id"));
                    String key = edgeKey(relationKey, sourceNodeId, targetNodeId);
                    if (successfulEdges.containsKey(key)) {
                        continue;
                    }
                    if (edgeOwnedByOtherTask(taskId, relationKey, sourceNodeId, targetNodeId)) {
                        continue;
                    }
                    try {
                        graphService.deleteEdge(tenant,
                                GraphService.aboxNodeUri(tenant, sourceNodeId),
                                GraphService.aboxNodeUri(tenant, targetNodeId),
                                relationKey);
                    } catch (Exception ex) {
                        relationErrors.add("清理旧关系边失败：" + rootMessage(ex));
                    }
                }
                // 第四阶段：清理本次不再产生的旧节点（保护其他任务仍在使用的节点）
                for (Map<String, Object> prior : priorNodes) {
                    String nodeId = String.valueOf(prior.get("node_id"));
                    if (newNodes.containsKey(nodeId) || nodeReferencedByOtherTask(taskId, nodeId)) {
                        continue;
                    }
                    try {
                        graphService.deleteNode(tenant, nodeId);
                    } catch (Exception ex) {
                        relationErrors.add("清理旧节点失败：" + rootMessage(ex));
                    }
                }
                // 第五阶段：更新同步台账，供下一次同步做差量比对
                jdbc.update("DELETE FROM ds_sync_node WHERE task_id = ?", taskId);
                for (Map.Entry<String, TrackedNode> entry : newNodes.entrySet()) {
                    jdbc.update("INSERT INTO ds_sync_node (task_id, mapping_id, node_id, props_json) VALUES (?,?,?,?)",
                            taskId, entry.getValue().mappingId, entry.getKey(), JsonUtil.toJson(entry.getValue().props));
                }
                jdbc.update("DELETE FROM ds_sync_edge WHERE task_id = ?", taskId);
                for (Map.Entry<String, EdgeTrack> entry : successfulEdges.entrySet()) {
                    EdgeTrack edge = entry.getValue();
                    jdbc.update("INSERT INTO ds_sync_edge (task_id, relation_mapping_id, relation_key, source_node_id, target_node_id, edge_hash) VALUES (?,?,?,?,?,?)",
                            taskId, edge.relationMappingId > 0 ? edge.relationMappingId : null,
                            edge.relationKey, edge.sourceNodeId, edge.targetNodeId, edgeHash(entry.getKey()));
                }
            }
        } catch (Exception e) {
            // 读取或写入异常记录到 errorMsg，后续统一落失败日志
            errorMsg = rootMessage(e);
        }
        String status = errorMsg.isEmpty() && relationErrors.isEmpty() ? "成功" : "失败";
        String message;
        if (!errorMsg.isEmpty()) {
            message = "同步失败：" + errorMsg;
        } else if (!relationErrors.isEmpty()) {
            message = "同步部分失败：" + String.join("；", relationErrors)
                    + "（已写入 " + records + " 个节点、" + edges + " 条关系）";
        } else if (edges > 0) {
            message = "同步完成：从「" + dsName + "」读取 " + readRows + " 行，写入 " + records + " 条实例，生成 " + edges + " 条关系边";
        } else {
            message = "同步完成：从「" + dsName + "」读取 " + readRows + " 行，写入 " + records + " 条实例";
        }
        // 落库同步日志、更新任务最近执行结果；成功时刷新数据源最后同步时间
        jdbc.update("INSERT INTO ds_sync_log (task_id, status, records_count, edges_count, message, started_at, finished_at) VALUES (?,?,?,?,?,NOW(),NOW())",
                taskId, status, records, edges, message);
        jdbc.update("UPDATE ds_sync_task SET last_run_at = NOW(), last_result = ? WHERE id = ?", status, taskId);
        if ("成功".equals(status)) {
            jdbc.update("UPDATE ds_datasource SET last_sync_at = NOW() WHERE id = ?", dsId);
        }
        result.put("status", status);
        result.put("records", records);
        result.put("readRows", readRows);
        result.put("edges", edges);
        result.put("message", message);
        auditService.log("执行数据同步", taskName, status, message);
        return result;
    }

    /**
     * 记录一次同步失败：写失败日志、更新任务最近执行结果、记录审计日志。
     *
     * @param taskId   任务主键
     * @param taskName 任务名称（审计用）
     * @param dsId     数据源主键（当前未使用，保留参数）
     * @param result   待填充并返回的结果 Map
     * @param msg      失败原因
     * @return 填充后的结果 Map（status=失败，records/readRows/edges=0）
     */
    private Map<String, Object> failSync(long taskId, String taskName, long dsId, Map<String, Object> result, String msg) {
        jdbc.update("INSERT INTO ds_sync_log (task_id, status, records_count, edges_count, message, started_at, finished_at) VALUES (?,?,?,?,?,NOW(),NOW())",
                taskId, "失败", 0, 0, msg);
        jdbc.update("UPDATE ds_sync_task SET last_run_at = NOW(), last_result = '失败' WHERE id = ?", taskId);
        result.put("status", "失败");
        result.put("records", 0);
        result.put("readRows", 0);
        result.put("edges", 0);
        result.put("message", msg);
        auditService.log("执行数据同步", taskName, "失败", msg);
        return result;
    }

    /**
     * 读取同步任务绑定的字段映射 ID 列表；关联表为空时回退旧字段 mapping_id。
     *
     * @param taskId          任务主键
     * @param legacyMappingId 旧单映射字段
     * @return 字段映射 ID 列表
     */
    private List<Long> loadTaskMappingIds(long taskId, long legacyMappingId) {
        List<Long> ids = jdbc.queryForList(
                "SELECT mapping_id FROM ds_sync_task_mapping WHERE task_id = ? ORDER BY id", Long.class, taskId);
        if ((ids == null || ids.isEmpty()) && legacyMappingId > 0) {
            ids = new ArrayList<>();
            ids.add(legacyMappingId);
        }
        return ids == null ? new ArrayList<>() : ids;
    }

    /**
     * 按字段映射把源行转换成节点属性（源字段名忽略大小写匹配）。
     *
     * @param row      源数据行
     * @param mappings 字段映射项列表（source/target）
     * @return 本体属性集合
     */
    private Map<String, Object> buildProps(Map<String, Object> row, List<Map<String, Object>> mappings) {
        Map<String, Object> props = new LinkedHashMap<>();
        for (Map<String, Object> m : mappings) {
            String source = JsonUtil.str(m, "source");
            String target = JsonUtil.str(m, "target");
            if (target.isEmpty()) {
                continue;
            }
            Object value = getRowValue(row, source);
            if (value != null) {
                props.put(target, value);
            }
        }
        return props;
    }

    /**
     * 规范化节点 ID：空白字符替换为下划线，与 GraphService.addNode 内部规则保持一致。
     *
     * @param rawId 原始节点 ID
     * @return 规范化后的节点 ID
     */
    private String normalizeNodeId(String rawId) {
        return rawId == null ? "" : rawId.trim().replaceAll("\\s+", "_");
    }

    /**
     * 判断源数据行中是否存在指定列名（忽略大小写）。
     *
     * @param row    源数据行
     * @param column 列名
     * @return 存在返回 true
     */
    private boolean rowHasColumn(Map<String, Object> row, String column) {
        if (row == null || column == null || column.isBlank()) {
            return false;
        }
        for (String key : row.keySet()) {
            if (key != null && key.equalsIgnoreCase(column.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按指定关联字段把同步行数据建立「关联值 -> 节点 ID 列表」索引。
     *
     * @param rows   同步行集合（含节点 ID 与原始行）
     * @param column 关联字段名
     * @return 关联值到节点 ID 列表的有序映射
     */
    private Map<String, List<String>> indexRows(List<SyncRow> rows, String column) {
        Map<String, List<String>> index = new LinkedHashMap<>();
        for (SyncRow row : rows) {
            Object value = getRowValue(row.row, column);
            String key = normalizeJoinKey(value);
            if (key.isEmpty()) {
                continue;
            }
            List<String> list = index.computeIfAbsent(key, k -> new ArrayList<>());
            if (!list.contains(row.nodeId)) {
                list.add(row.nodeId);
            }
        }
        return index;
    }

    /**
     * 规范化关联字段值：数字统一用去尾零的普通字符串，避免 1 与 1.0 无法匹配；字符串仅去首尾空白。
     *
     * @param value 源字段值
     * @return 用于等值匹配的键
     */
    private String normalizeJoinKey(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof Number) {
            try {
                return new java.math.BigDecimal(String.valueOf(value)).stripTrailingZeros().toPlainString();
            } catch (Exception ignored) {
                // 数字格式异常时回退普通字符串
            }
        }
        return String.valueOf(value).trim();
    }

    /**
     * 生成关系边唯一键：relationKey|sourceNodeId|targetNodeId。
     *
     * @param relationKey  关系标识
     * @param sourceNodeId 起点节点 ID
     * @param targetNodeId 终点节点 ID
     * @return 边唯一键
     */
    private String edgeKey(String relationKey, String sourceNodeId, String targetNodeId) {
        return relationKey + "|" + sourceNodeId + "|" + targetNodeId;
    }

    /**
     * 根据关系边唯一键生成 32 位十六进制摘要，用于 ds_sync_edge.edge_hash 唯一索引。
     *
     * @param edgeKey 边唯一键
     * @return 摘要字符串
     */
    private String edgeHash(String edgeKey) {
        return UUID.nameUUIDFromBytes(edgeKey.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
    }

    /**
     * 判断指定关系边是否仍被其他同步任务拥有（用于避免清理时误删其他任务的边）。
     *
     * @param taskId       当前任务 ID
     * @param relationKey  关系标识
     * @param sourceNodeId 起点节点 ID
     * @param targetNodeId 终点节点 ID
     * @return 其他任务仍拥有返回 true
     */
    private boolean edgeOwnedByOtherTask(long taskId, String relationKey, String sourceNodeId, String targetNodeId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ds_sync_edge WHERE task_id <> ? AND relation_key = ? AND source_node_id = ? AND target_node_id = ?",
                Integer.class, taskId, relationKey, sourceNodeId, targetNodeId);
        return count != null && count > 0;
    }

    /**
     * 判断指定节点是否仍被其他同步任务引用（节点所有者或关系边端点）。
     *
     * @param taskId 当前任务 ID
     * @param nodeId 节点 ID
     * @return 其他任务仍引用返回 true
     */
    private boolean nodeReferencedByOtherTask(long taskId, String nodeId) {
        Integer nodeCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ds_sync_node WHERE task_id <> ? AND node_id = ?",
                Integer.class, taskId, nodeId);
        if (nodeCount != null && nodeCount > 0) {
            return true;
        }
        Integer edgeCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ds_sync_edge WHERE task_id <> ? AND (source_node_id = ? OR target_node_id = ?)",
                Integer.class, taskId, nodeId, nodeId);
        return edgeCount != null && edgeCount > 0;
    }

    /**
     * 将 Object 安全转换为 long，转换失败时返回默认值。
     *
     * @param value        原始值
     * @param defaultValue 默认值
     * @return long 值
     */
    private long asLong(Object value, long defaultValue) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value == null) {
            return defaultValue;
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    /** 同步过程中写入的一条节点追踪信息：所属字段映射与完整属性。 */
    private static final class TrackedNode {
        /** 字段映射 ID */
        final long mappingId;
        /** 节点本次写入的完整属性集合 */
        final Map<String, Object> props;

        TrackedNode(long mappingId, Map<String, Object> props) {
            this.mappingId = mappingId;
            this.props = props;
        }
    }

    /** 同步过程中保留的一条源数据行及其转换出的节点 ID。 */
    private static final class SyncRow {
        /** 该行写入 ABox 后对应的节点 ID */
        final String nodeId;
        /** 源数据行原始键值，用于关系映射按关联字段取值 */
        final Map<String, Object> row;

        SyncRow(String nodeId, Map<String, Object> row) {
            this.nodeId = nodeId;
            this.row = row;
        }
    }

    /** 同步任务生成的一条关系边追踪信息。 */
    private static final class EdgeTrack {
        /** 关系映射 ID */
        final long relationMappingId;
        /** 本体关系标识 */
        final String relationKey;
        /** 起点节点 ID */
        final String sourceNodeId;
        /** 终点节点 ID */
        final String targetNodeId;

        EdgeTrack(long relationMappingId, String relationKey, String sourceNodeId, String targetNodeId) {
            this.relationMappingId = relationMappingId;
            this.relationKey = relationKey;
            this.sourceNodeId = sourceNodeId;
            this.targetNodeId = targetNodeId;
        }
    }

    // ==================== 工具方法 ====================

    /**
     * 按主键查询数据源，不存在时抛出业务异常。
     *
     * @param id 数据源主键
     * @return 数据源完整行记录（含密码，仅内部使用）
     * @throws BusinessException 数据源不存在时抛出 45001
     */
    private Map<String, Object> requireDatasource(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ds_datasource WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(45001, "数据源不存在");
        }
        return rows.get(0);
    }

    /**
     * 判断是否按 JDBC 数据源处理：URL 以 jdbc: 开头，或类型名包含 mysql/postgres/jdbc。
     *
     * @param type 数据源类型
     * @param url  连接地址
     * @return 是 JDBC 返回 true
     */
    private boolean isJdbc(String type, String url) {
        String u = url == null ? "" : url.toLowerCase(Locale.ROOT);
        if (u.startsWith("jdbc:")) {
            return true;
        }
        String t = type == null ? "" : type.toLowerCase(Locale.ROOT);
        return t.contains("mysql") || t.contains("postgres") || t.contains("jdbc");
    }

    /**
     * 判断类型是否为 TDengine（类型名包含 tdengine，忽略大小写）。
     *
     * @param type 数据源类型
     * @return 是 TDengine 返回 true
     */
    private boolean isTdengine(String type) {
        return type != null && type.toLowerCase(Locale.ROOT).contains("tdengine");
    }

    /**
     * 判断类型是否为 REST API（类型名包含 rest/http/api，忽略大小写）。
     *
     * @param type 数据源类型
     * @return 是 REST 类型返回 true
     */
    private boolean isRest(String type) {
        if (type == null) {
            return false;
        }
        String t = type.toLowerCase(Locale.ROOT);
        return t.contains("rest") || t.contains("http") || t.contains("api");
    }

    /**
     * 判断类型是否为 MinIO（类型名包含 minio，忽略大小写）。
     *
     * @param type 数据源类型
     * @return 是 MinIO 返回 true
     */
    private boolean isMinio(String type) {
        return type != null && type.toLowerCase(Locale.ROOT).contains("minio");
    }

    /**
     * 判断类型是否为 MQTT（类型名包含 mqtt，忽略大小写）。
     *
     * @param type 数据源类型
     * @return 是 MQTT 返回 true
     */
    private boolean isMqtt(String type) {
        return type != null && type.toLowerCase(Locale.ROOT).contains("mqtt");
    }

    /**
     * 判断类型是否为文件系统（类型名包含「文件」或 file）。
     *
     * @param type 数据源类型
     * @return 是文件系统类型返回 true
     */
    private boolean isFile(String type) {
        return type != null && (type.contains("文件") || type.toLowerCase(Locale.ROOT).contains("file"));
    }

    /**
     * 安全地将对象转为去首尾空白的字符串，null 转为空串。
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
     * 从数据行中按源字段名取值，先精确匹配，再忽略大小写匹配。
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
     * 沿异常 cause 链找到根因，返回其消息（消息为空时返回根因类名）。
     *
     * @param e 异常
     * @return 根因描述文本
     */
    private static String rootMessage(Throwable e) {
        Throwable cur = e;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String msg = cur.getMessage();
        return msg == null || msg.isBlank() ? cur.getClass().getSimpleName() : msg;
    }

    /**
     * 截断文本到指定长度，超出部分以 ... 表示。
     *
     * @param text 原始文本，null 按空串处理
     * @param max  最大长度
     * @return 截断后的文本
     */
    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }
}
