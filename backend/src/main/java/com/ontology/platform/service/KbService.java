package com.ontology.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.client.MinioClientService;
import com.ontology.platform.client.TikaClient;
import com.ontology.platform.client.VectorJdbc;
import com.ontology.platform.config.PublicSandbox;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 知识库服务。
 *
 * <p>职责：管理知识库空间；处理文档上传（存 MinIO、Tika 解析文本、文本切片落库、调用 AI 服务构建向量索引）；
 * 支持重新索引、文档编辑/删除/批量操作、切片预览、向量召回测试与知识库统计。
 *
 * <p>主要依赖：
 * <ul>
 *   <li>{@link JdbcTemplate}：读写平台元数据库，涉及 kb_space、kb_doc、kb_chunk 表</li>
 *   <li>{@link MinioClientService}：上传/下载/删除文档原始文件（桶由 AppProperties 配置）</li>
 *   <li>{@link TikaClient}：调用文档解析服务将二进制文件转为纯文本</li>
 *   <li>{@link AiServiceClient}：调用 AI 服务 /api/ai/kb/index（向量索引）、/api/ai/kb/delete（删除向量）、/api/ai/recall（向量召回）</li>
 *   <li>{@link AppProperties}：MinIO 文档桶名、默认向量模型、切片大小与重叠长度等配置</li>
 *   <li>{@link AuditService}：记录知识库与文档操作审计日志</li>
 *   <li>{@link ModelConfigService}：获取默认 embedding 配置随请求发送给 AI 服务</li>
 * </ul>
 *
 * <p>多租户：通过 {@link ContextUtil#tenantId()} 获取当前租户，在空间查询与 AI 调用中隔离数据。
 */
@Service
public class KbService {

    private static final Logger log = LoggerFactory.getLogger(KbService.class);
    /** 平台元数据库访问模板 */
    private final JdbcTemplate jdbc;
    /** MinIO 对象存储服务 */
    private final MinioClientService minioService;
    /** Tika 文档解析客户端 */
    private final TikaClient tikaClient;
    /** AI 服务客户端：向量索引/删除/召回 */
    private final AiServiceClient aiClient;
    /** 应用配置：MinIO 桶、embedding 模型、切片参数 */
    private final AppProperties props;
    /** 审计日志服务 */
    private final AuditService auditService;
    /** 模型配置服务：提供默认 embedding 配置 */
    private final ModelConfigService modelConfigService;
    private final PublicSandbox sandbox;
    private final VectorJdbc vectors;

    private static final double MANAGED_THRESHOLD = 0.35;
    private static final String DOC_SELECT = "SELECT d.*, (SELECT COUNT(*) FROM kb_chunk c WHERE c.doc_id=d.id) AS actual_chunks " +
            "FROM kb_doc d WHERE d.space_id IN (SELECT id FROM kb_space WHERE tenant_id = ?) ";

    /**
     * 构造注入依赖。
     *
     * @param jdbc              平台元数据库 JdbcTemplate
     * @param minioService      MinIO 服务
     * @param tikaClient        Tika 解析客户端
     * @param aiClient          AI 服务客户端
     * @param props             应用配置
     * @param auditService      审计日志服务
     * @param modelConfigService 模型配置服务
     */
    public KbService(JdbcTemplate jdbc, MinioClientService minioService, TikaClient tikaClient,
                     AiServiceClient aiClient, AppProperties props, AuditService auditService,
                     ModelConfigService modelConfigService, PublicSandbox sandbox, VectorJdbc vectors) {
        this.jdbc = jdbc;
        this.minioService = minioService;
        this.tikaClient = tikaClient;
        this.aiClient = aiClient;
        this.props = props;
        this.auditService = auditService;
        this.modelConfigService = modelConfigService;
        this.sandbox = sandbox;
        this.vectors = vectors;
    }

    /**
     * 获取当前请求上下文的租户 ID。
     *
     * @return 租户标识
     */
    private String tenant() {
        return ContextUtil.tenantId();
    }

    private boolean canApproveManaged() {
        return sandbox.managedQa() && "system".equals(ContextUtil.attr("roleCode", ""))
                && "admin".equals(ContextUtil.attr("username", ""));
    }

    private boolean managedApproval(byte[] bytes, boolean confirmed) {
        return (confirmed && canApproveManaged()) || sandbox.approvedQaSample(bytes);
    }

    // ==================== 知识库空间 ====================

    /**
     * 查询当前租户下的所有知识库空间，并统计每个空间的文档数与切片总数。
     *
     * @return 空间列表，包含 id、name、desc/description、color、cfg（topK/threshold/model/rerank）、
     *         docsCount、chunksCount
     */
    public List<Map<String, Object>> listSpaces() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM kb_space WHERE tenant_id = ? ORDER BY id", tenant());
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> s : rows) {
            long id = ((Number) s.get("id")).longValue();
            // 统计该空间下的文档数量与切片总数
            Integer docCount = jdbc.queryForObject("SELECT COUNT(*) FROM kb_doc WHERE space_id = ?", Integer.class, id);
            Integer chunkCount = jdbc.queryForObject("SELECT COUNT(*) FROM kb_chunk WHERE space_id = ?", Integer.class, id);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", s.get("name"));
            m.put("desc", s.get("description"));
            m.put("description", s.get("description"));
            m.put("color", s.get("color"));
            // 检索配置聚合为 cfg 对象返回
            Map<String, Object> cfg = new LinkedHashMap<>();
            cfg.put("topK", s.get("top_k"));
            cfg.put("threshold", ((Number) s.get("threshold_val")).doubleValue());
            cfg.put("model", sandbox.managedQa() ? props.getEmbeddingModel() : s.get("embedding_model"));
            cfg.put("rerank", s.get("rerank"));
            m.put("cfg", cfg);
            m.put("docsCount", docCount == null ? 0 : docCount);
            m.put("chunksCount", chunkCount == null ? 0 : chunkCount);
            result.add(m);
        }
        return result;
    }

    /**
     * 新增或更新知识库空间配置。
     *
     * <p>检索参数兼容两种入参结构：优先读取 body.cfg 对象内的 topK/threshold/model/rerank，
     * 若 cfg 为空则读取顶层同名字段；默认 topK=5、托管阈值 0.35，自托管阈值 0.72、model 取应用配置默认向量模型、rerank=开启。
     *
     * <p>副作用：写 kb_space（带 tenant_id 隔离），记录审计日志。
     *
     * @param existingId 空间主键，大于 0 表示更新
     * @param body       空间配置
     * @return 保存后的空间视图
     * @throws BusinessException 名称为空时抛出 44000
     */
    public Map<String, Object> saveSpace(long existingId, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(44000, "知识库名称不能为空");
        }
        String desc = JsonUtil.str(body, "desc");
        if (desc.isEmpty()) {
            desc = JsonUtil.str(body, "description");
        }
        String color = JsonUtil.str(body, "color", "#7C5CFC");
        Map<String, Object> cfg = JsonUtil.asMap(body.get("cfg"));
        int topK = cfg.isEmpty() ? JsonUtil.intVal(body, "topK", 5) : JsonUtil.intVal(cfg, "topK", 5);
        double threshold = JsonUtil.dbl(cfg.isEmpty() ? body : cfg, "threshold", sandbox.managedQa() ? MANAGED_THRESHOLD : 0.72);
        String model = cfg.isEmpty() ? JsonUtil.str(body, "model", props.getEmbeddingModel()) : JsonUtil.str(cfg, "model", props.getEmbeddingModel());
        String rerank = cfg.isEmpty() ? JsonUtil.str(body, "rerank", "开启") : JsonUtil.str(cfg, "rerank", "开启");
        if (existingId > 0) {
            jdbc.update("UPDATE kb_space SET name=?, description=?, color=?, top_k=?, threshold_val=?, embedding_model=?, rerank=? WHERE id=? AND tenant_id=?",
                    name, desc, color, topK, threshold, model, rerank, existingId, tenant());
            auditService.log("更新知识库", name, "成功", "");
        } else {
            jdbc.update("INSERT INTO kb_space (name, description, color, top_k, threshold_val, embedding_model, rerank, tenant_id) VALUES (?,?,?,?,?,?,?,?)",
                    name, desc, color, topK, threshold, model, rerank, tenant());
            auditService.log("新建知识库", name, "成功", "");
        }
        return listSpaces().stream().filter(s -> name.equals(s.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除知识库空间：先级联删除空间下所有文档（含向量、MinIO 文件、切片），再删除空间本身。
     *
     * <p>限制：每个租户至少保留一个空间，否则抛出异常。
     *
     * @param id 空间主键
     * @throws BusinessException 只剩一个空间时抛出 44001
     */
    public void deleteSpace(long id) {
        // 至少保留一个知识库空间
        Integer spaces = jdbc.queryForObject("SELECT COUNT(*) FROM kb_space WHERE tenant_id = ?", Integer.class, tenant());
        if (spaces != null && spaces <= 1) {
            throw new BusinessException(44001, "至少保留一个知识库空间");
        }
        List<Long> docIds = jdbc.queryForList("SELECT id FROM kb_doc WHERE space_id = ? " +
                "AND space_id IN (SELECT id FROM kb_space WHERE tenant_id = ?)", Long.class, id, tenant());
        // 逐个删除文档（会同时清理向量索引、MinIO 原始文件与切片）
        for (Long docId : docIds) {
            deleteDoc(docId);
        }
        jdbc.update("DELETE FROM kb_space WHERE id = ? AND tenant_id = ?", id, tenant());
        auditService.log("删除知识库", String.valueOf(id), "成功", "");
    }

    // ==================== 文档 ====================

    /**
     * 按空间查询文档列表，支持按分类、状态过滤及名称/描述关键字模糊搜索。
     *
     * @param spaceId  知识库空间主键
     * @param category 分类过滤（null、空或 all 表示不过滤）
     * @param status   状态过滤（null、空或 all 表示不过滤）
     * @param keyword  关键字（匹配 name 或 description）
     * @return 文档视图列表，按更新时间、id 倒序
     */
    public List<Map<String, Object>> listDocs(long spaceId, String category, String status, String keyword) {
        // 动态拼接查询条件并使用参数化占位符防注入
        StringBuilder sql = new StringBuilder(DOC_SELECT + "AND d.space_id = ? ");
        List<Object> args = new ArrayList<>();
        args.add(tenant());
        args.add(spaceId);
        if (category != null && !category.isBlank() && !"all".equals(category)) {
            sql.append("AND category = ? ");
            args.add(category);
        }
        if (status != null && !status.isBlank() && !"all".equals(status)) {
            sql.append("AND status = ? ");
            args.add(status);
        }
        if (keyword != null && !keyword.isBlank()) {
            sql.append("AND (name LIKE ? OR description LIKE ?) ");
            String like = "%" + keyword.trim() + "%";
            args.add(like);
            args.add(like);
        }
        sql.append("ORDER BY updated_at DESC, id DESC");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            result.add(docMap(row));
        }
        return result;
    }

    /**
     * 将 kb_doc 数据行映射为前端文档视图对象（字段名兼容多种别名）。
     *
     * @param row kb_doc 表行记录
     * @return 文档视图 Map
     */
    private Map<String, Object> docMap(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.get("id"));
        m.put("spaceId", row.get("space_id"));
        m.put("name", row.get("name"));
        m.put("cat", row.get("category"));
        m.put("category", row.get("category"));
        m.put("version", row.get("version"));
        m.put("status", row.get("status"));
        m.put("hasOriginal", !JsonUtil.str(row, "bucket").isBlank() && !JsonUtil.str(row, "object_key").isBlank());
        m.put("chunks", row.get("actual_chunks"));
        m.put("chunkCount", row.get("actual_chunks"));
        m.put("owner", row.get("owner"));
        m.put("updated", row.get("updated_at") == null ? "" : String.valueOf(row.get("updated_at")));
        // 文件大小同时提供可读文本与字节数
        m.put("size", humanSize(row.get("size_bytes") == null ? 0L : ((Number) row.get("size_bytes")).longValue()));
        m.put("sizeBytes", row.get("size_bytes"));
        m.put("desc", row.get("description"));
        m.put("description", row.get("description"));
        m.put("objectName", row.get("object_name"));
        m.put("bucket", row.get("bucket"));
        m.put("objectKey", row.get("object_key"));
        m.put("errorMsg", row.get("error_msg"));
        return m;
    }

    /**
     * 将字节数格式化为人类可读大小（B / KB / MB）。
     *
     * @param bytes 字节数
     * @return 可读字符串；&lt;= 0 时返回「—」
     */
    private String humanSize(long bytes) {
        if (bytes <= 0) {
            return "—";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        }
        return String.format("%.1f MB", bytes / 1024.0 / 1024.0);
    }

    /**
     * 获取单个文档详情（格式化 updated_at）。
     *
     * @param id 文档主键
     * @return 文档视图
     * @throws BusinessException 文档不存在时抛出 44010
     */
    public Map<String, Object> getDoc(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                DOC_SELECT + "AND d.id = ?", tenant(), id);
        if (rows.isEmpty()) {
            throw new BusinessException(44010, "文档不存在");
        }
        return docMap(rows.get(0));
    }

    /**
     * 上传知识文档并完成解析、切片与向量索引。
     *
     * <p>流程：
     * <ol>
     *   <li>校验文件非空、知识库空间存在</li>
     *   <li>读取文件字节，生成对象键 {@code space-{spaceId}/{uuid}-{安全文件名}}，写入 kb_doc（状态「处理中」）</li>
     *   <li>确保 MinIO 桶存在并上传原始文件；失败则标记「解析失败」并抛出异常</li>
     *   <li>调用 {@link #processAndIndex} 完成 Tika 解析、切片落库与向量索引</li>
     * </ol>
     *
     * @param spaceId 知识库空间主键
     * @param file    上传文件
     * @param params  可选元数据：name、cat/category、version、desc/description、objectName
     * @return 处理后的文档详情（含状态与切片数）
     * @throws BusinessException 文件为空（44002）、空间不存在（44011）、存储失败（44003）
     */
    public Map<String, Object> upload(long spaceId, MultipartFile file, Map<String, Object> params) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(44002, "请选择要上传的文件");
        }
        // 校验知识库空间存在
        Integer spaceExists = jdbc.queryForObject("SELECT COUNT(*) FROM kb_space WHERE id = ? AND tenant_id = ?", Integer.class, spaceId, tenant());
        if (spaceExists == null || spaceExists == 0) {
            throw new BusinessException(44011, "知识库空间不存在");
        }
        String originalName = file.getOriginalFilename() == null ? "未命名文件" : file.getOriginalFilename();
        String name = JsonUtil.str(params, "name", originalName);
        String category = JsonUtil.str(params, "cat", JsonUtil.str(params, "category", "设备手册"));
        String version = JsonUtil.str(params, "version", "V1.0");
        String description = JsonUtil.str(params, "desc", JsonUtil.str(params, "description", ""));
        String objectName = JsonUtil.str(params, "objectName", "");
        String owner = ContextUtil.username();
        String bucket = props.getMinio().getBucketDocs();
        // 对象键按空间分目录，UUID 防冲突，并清洗文件名中的非法字符
        String objectKey = "space-" + spaceId + "/" + UUID.randomUUID().toString().replace("-", "") + "-" + originalName.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new BusinessException(44002, "读取上传文件失败：" + e.getMessage());
        }
        // 先插入文档元数据（状态：处理中），获取自增主键
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO kb_doc (space_id, name, category, version, status, description, object_name, bucket, object_key, size_bytes, chunk_count, owner) VALUES (?,?,?,?,?,?,?,?,?,?,0,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, spaceId);
            ps.setString(2, name);
            ps.setString(3, category);
            ps.setString(4, version);
            ps.setString(5, "处理中");
            ps.setString(6, description);
            ps.setString(7, objectName);
            ps.setString(8, bucket);
            ps.setString(9, objectKey);
            ps.setLong(10, bytes.length);
            ps.setString(11, owner);
            return ps;
        }, kh);
        long docId = kh.getKey() == null ? 0 : kh.getKey().longValue();
        try {
            // 确保桶存在并上传文件到 MinIO
            minioService.ensureBuckets();
            minioService.putObject(bucket, objectKey, bytes, file.getContentType());
        } catch (Exception e) {
            // 存储失败：回写文档状态并抛出业务异常
            jdbc.update("UPDATE kb_doc SET status='解析失败', error_msg=? WHERE id=?", "文件存储失败：" + e.getMessage(), docId);
            throw e instanceof BusinessException ? (BusinessException) e : new BusinessException(44003, "文件存储失败：" + e.getMessage());
        }
        // 解析文本 -> 切片 -> 调用 AI 服务建向量索引
        boolean approved = managedApproval(bytes, Boolean.parseBoolean(JsonUtil.str(params, "managedApproved")));
        processAndIndex(docId, spaceId, bytes, originalName, approved);
        auditService.log("上传知识文件", name, "成功", "空间 " + spaceId);
        return getDoc(docId);
    }

    /**
     * 文档处理流水线：Tika 解析文本 -> 按配置切片并写入 kb_chunk -> 调用 AI 服务 /api/ai/kb/index 建向量索引。
     *
     * <p>状态流转（回写 kb_doc）：
     * <ul>
     *   <li>Tika 解析失败：status=解析失败，记录 error_msg</li>
     *   <li>索引接口返回 code != 0 或调用异常：status=索引失败，chunk_count 仍记录切片数</li>
     *   <li>索引成功：切片数与实际向量数一致，status=已索引，清空 error_msg</li>
     * </ul>
     *
     * @param docId    文档主键
     * @param spaceId  空间主键
     * @param bytes    原始文件字节
     * @param filename 原始文件名（供 Tika 判断格式）
     */
    private void processAndIndex(long docId, long spaceId, byte[] bytes, String filename, boolean approved) {
        String text;
        try {
            // 1. 调用 Tika 解析文档为纯文本
            text = tikaClient.parse(bytes, filename);
        } catch (Exception e) {
            jdbc.update("UPDATE kb_doc SET status='解析失败', error_msg=? WHERE id=?", trim(e.getMessage(), 900), docId);
            return;
        }
        // 2. 文本切片并全量替换 kb_chunk
        List<String> chunks = chunkText(text);
        jdbc.update("DELETE FROM kb_chunk WHERE doc_id = ?", docId);
        int idx = 0;
        for (String chunk : chunks) {
            jdbc.update("INSERT INTO kb_chunk (doc_id, space_id, chunk_index, content, char_count) VALUES (?,?,?,?,?)",
                    docId, spaceId, idx++, chunk, chunk.length());
        }
        if (sandbox.managedQa() && !approved) {
            jdbc.update("UPDATE kb_doc SET status='待复核', chunk_count=?, error_msg=? WHERE id=?",
                    chunks.size(), "文档仅在本地解析，需管理员确认可公开后才能进行云端向量化", docId);
            return;
        }
        // 3. 回查切片主键，组装给 AI 服务的索引载荷
        List<Map<String, Object>> chunkRows = jdbc.queryForList(
                "SELECT id, chunk_index, content FROM kb_chunk WHERE doc_id = ? ORDER BY chunk_index, id", docId);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> c : chunkRows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("chunk_id", c.get("id"));
            item.put("chunk_index", c.get("chunk_index"));
            item.put("content", c.get("content"));
            items.add(item);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tenant_id", tenant());
        payload.put("space_id", spaceId);
        payload.put("doc_id", docId);
        payload.put("chunks", items);
        payload.put("managed_approved", approved);
        payload.put("embedding_config", modelConfigService.defaultEmbeddingConfig());
        payload.put("trace_id", ContextUtil.traceId());
        try {
            // 4. 调用 AI 服务进行向量化并入库
            JsonNode node = aiClient.postJsonRaw("/api/ai/kb/index", payload);
            int code = node.path("code").asInt(-1);
            int count = node.path("count").asInt(-1);
            if (code != 0 || count <= 0 || count != chunks.size()) {
                String msg = code != 0 ? node.path("message").asText("向量化失败") : "向量索引为空或与实际切片数量不符，请重试";
                jdbc.update("UPDATE kb_doc SET status='索引失败', chunk_count=?, error_msg=? WHERE id=?", chunks.size(), trim(msg, 900), docId);
            } else {
                jdbc.update("UPDATE kb_doc SET status='已索引', chunk_count=?, error_msg='' WHERE id=?", count, docId);
            }
        } catch (Exception e) {
            // 调用 AI 服务异常：标记索引失败但保留切片数据，便于后续重试
            log.warn("kb index failed doc={}: {}", docId, e.getMessage());
            jdbc.update("UPDATE kb_doc SET status='索引失败', chunk_count=?, error_msg=? WHERE id=?", chunks.size(), trim(e.getMessage(), 900), docId);
        }
    }

    /**
     * 重新索引指定文档：从 MinIO 取回原始文件，重新执行解析、切片与向量索引。
     *
     * <p>未上传原件或未通过托管审批时拒绝重建，保留旧向量。
     *
     * @param docId 文档主键
     * @return 重新处理后的文档详情
     * @throws BusinessException 文档不存在时抛出 44010
     */
    public Map<String, Object> reindex(long docId, boolean managedApproved) {
        Map<String, Object> doc = getDoc(docId);
        String bucket = String.valueOf(doc.get("bucket"));
        String objectKey = String.valueOf(doc.get("objectKey"));
        if (!Boolean.TRUE.equals(doc.get("hasOriginal"))) {
            throw new BusinessException(44012, "未上传原件，请上传原始文档后再索引");
        }
        byte[] bytes;
        try {
            bytes = minioService.getObjectBytes(bucket, objectKey);
        } catch (Exception e) {
            jdbc.update("UPDATE kb_doc SET status='解析失败', error_msg=? WHERE id=?", trim("读取原始文件失败：" + e.getMessage(), 900), docId);
            return getDoc(docId);
        }
        long spaceId = ((Number) doc.get("spaceId")).longValue();
        boolean approved = managedApproval(bytes, managedApproved);
        if (sandbox.managedQa() && !approved) {
            throw new BusinessException(40311, "该文件需管理员确认可公开后才能进行云端向量化", 403);
        }
        processAndIndex(docId, spaceId, bytes, String.valueOf(doc.get("name")), approved);
        Map<String, Object> result = getDoc(docId);
        auditService.log("重新索引知识文件", String.valueOf(doc.get("name")),
                "已索引".equals(result.get("status")) ? "成功" : "失败", "文档 " + docId);
        return result;
    }

    /**
     * 更新文档元数据（仅非空字段生效，利用 COALESCE(NULLIF(?, ''), col) 保留原值）。
     *
     * @param docId 文档主键
     * @param body  可更新字段：name、cat/category、version、status、desc/description、objectName
     * @return 更新后的文档详情
     * @throws BusinessException 文档不存在时抛出 44010
     */
    public Map<String, Object> updateDoc(long docId, Map<String, Object> body) {
        getDoc(docId);
        String name = JsonUtil.str(body, "name");
        String category = JsonUtil.str(body, "cat", JsonUtil.str(body, "category"));
        String version = JsonUtil.str(body, "version");
        String status = JsonUtil.str(body, "status");
        String description = JsonUtil.str(body, "desc", JsonUtil.str(body, "description"));
        String objectName = JsonUtil.str(body, "objectName");
        jdbc.update("UPDATE kb_doc SET name = COALESCE(NULLIF(?, ''), name), category = COALESCE(NULLIF(?, ''), category), " +
                        "version = COALESCE(NULLIF(?, ''), version), status = COALESCE(NULLIF(?, ''), status), " +
                        "description = COALESCE(NULLIF(?, ''), description), object_name = COALESCE(NULLIF(?, ''), object_name) WHERE id = ?",
                name, category, version, status, description, objectName, docId);
        auditService.log("编辑知识文件", String.valueOf(name), "成功", "文档 " + docId);
        return getDoc(docId);
    }

    /**
     * 删除文档：通知 AI 服务删除向量索引 -> 删除 MinIO 原始文件 -> 删除 kb_chunk 与 kb_doc 记录。
     *
     * <p>容错：托管模式下，向量删除未经确认时保留文档和原件，阻止继续删除所属空间。
     *
     * @param docId 文档主键
     */
    public void deleteDoc(long docId) {
        List<Map<String, Object>> rows = jdbc.queryForList(DOC_SELECT + "AND d.id = ?", tenant(), docId);
        if (rows.isEmpty()) {
            return;
        }
        Map<String, Object> row = rows.get(0);
        // 1. 通知 AI 服务删除该文档的向量
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tenant_id", tenant());
        payload.put("doc_id", docId);
        try {
            JsonNode response = aiClient.postJsonRaw("/api/ai/kb/delete", payload);
            if (response.path("code").asInt(-1) != 0) {
                throw new IllegalStateException("向量服务未确认删除");
            }
        } catch (Exception e) {
            log.warn("delete vectors failed doc={}: {}", docId, e.getMessage());
            if (sandbox.managedQa()) {
                throw new BusinessException(50042, "向量删除未确认，已停止删除。请稍后重试", 502);
            }
        }
        // 2. 删除 MinIO 原始文件
        minioService.removeObject(String.valueOf(row.get("bucket")), String.valueOf(row.get("object_key")));
        // 3. 删除切片与文档记录
        jdbc.update("DELETE FROM kb_chunk WHERE doc_id = ?", docId);
        jdbc.update("DELETE FROM kb_doc WHERE id = ?", docId);
        auditService.log("删除知识文件", String.valueOf(row.get("name")), "成功", "文档 " + docId);
    }

    /**
     * 批量操作文档：支持 action=publish（批量置为已发布）与 action=delete（批量删除）。
     *
     * <p>非法的 id 会被跳过；无法解析的 id 忽略。
     *
     * @param body 包含 action 与 ids 列表
     * @return 包含 affected（受影响数量）与 action 的结果
     */
    public Map<String, Object> batch(Map<String, Object> body) {
        String action = JsonUtil.str(body, "action");
        List<Object> ids = JsonUtil.parseList(JsonUtil.toJson(body.get("ids")));
        int affected = 0;
        for (Object rawId : ids) {
            long id;
            try {
                id = Long.parseLong(String.valueOf(rawId));
            } catch (Exception e) {
                continue;
            }
            if ("publish".equalsIgnoreCase(action)) {
                jdbc.update("UPDATE kb_doc SET status='已发布' WHERE id=?", id);
                affected++;
            } else if ("delete".equalsIgnoreCase(action)) {
                deleteDoc(id);
                affected++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("affected", affected);
        result.put("action", action);
        return result;
    }

    /**
     * 文档切片预览：返回文档信息及前 20 条切片（切片序号从 1 开始展示）。
     *
     * @param docId 文档主键
     * @return 包含 doc 与 chunks 的结果
     * @throws BusinessException 文档不存在时抛出 44010
     */
    public Map<String, Object> preview(long docId) {
        Map<String, Object> doc = getDoc(docId);
        List<Map<String, Object>> chunks = jdbc.queryForList(
                "SELECT chunk_index, content, char_count FROM kb_chunk WHERE doc_id = ? ORDER BY chunk_index, id LIMIT 20", docId);
        List<Map<String, Object>> slices = new ArrayList<>();
        for (Map<String, Object> c : chunks) {
            Map<String, Object> m = new LinkedHashMap<>();
            // chunk_index 从 0 开始存储，展示时 +1
            m.put("index", ((Number) c.get("chunk_index")).intValue() + 1);
            m.put("content", c.get("content"));
            m.put("charCount", c.get("char_count"));
            slices.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("doc", doc);
        result.put("chunks", slices);
        return result;
    }

    /**
     * 向量召回测试：将问题发送给 AI 服务 /api/ai/recall，返回命中片段并补充文档名称与分类。
     *
     * <p>参数解析：spaceIds 列表或 spaceId 单值，均未提供时取当前租户全部空间；
     * topK / threshold 未指定（topK &lt;= 0、threshold &lt; 0）时依次取首个空间的配置值，
     * 仍无效则回退 topK=5、threshold=0.3。命中结果额外生成最长 160 字符的 snippet。
     *
     * @param body 请求体：query（必填）、spaceIds/spaceId、topK、threshold
     * @return 包含 hits、topK、threshold、spaceIds、message 的召回结果
     * @throws BusinessException 问题为空（44020）或 AI 服务返回错误码
     */
    public Map<String, Object> recall(Map<String, Object> body) {
        String query = JsonUtil.str(body, "query");
        if (query.isEmpty()) {
            throw new BusinessException(44020, "请输入测试问题");
        }
        // 解析空间范围：spaceIds 列表 -> spaceId 单值 -> 当前租户全部空间
        List<Long> spaceIds = new ArrayList<>();
        Object rawSpaceIds = body.get("spaceIds");
        if (rawSpaceIds instanceof List<?>) {
            for (Object o : (List<?>) rawSpaceIds) {
                try {
                    spaceIds.add(Long.parseLong(String.valueOf(o)));
                } catch (Exception ignored) {
                    // skip
                }
            }
        }
        long spaceId = JsonUtil.lng(body, "spaceId", 0);
        if (spaceIds.isEmpty() && spaceId > 0) {
            spaceIds.add(spaceId);
        }
        if (spaceIds.isEmpty()) {
            spaceIds.addAll(jdbc.queryForList("SELECT id FROM kb_space WHERE tenant_id = ?", Long.class, tenant()));
        }
        // 解析召回参数，缺省时使用空间配置，再兜底默认值
        int topK = JsonUtil.intVal(body, "topK", 0);
        double threshold = JsonUtil.dbl(body, "threshold", sandbox.managedQa() ? MANAGED_THRESHOLD : -1);
        if (!spaceIds.isEmpty()) {
            List<Map<String, Object>> spaces = jdbc.queryForList("SELECT * FROM kb_space WHERE id = ? AND tenant_id = ?", spaceIds.get(0), tenant());
            if (!spaces.isEmpty()) {
                if (topK <= 0) {
                    topK = ((Number) spaces.get(0).get("top_k")).intValue();
                }
                if (threshold < 0) {
                    threshold = ((Number) spaces.get(0).get("threshold_val")).doubleValue();
                }
            }
        }
        if (topK <= 0) {
            topK = 5;
        }
        if (threshold < 0) {
            threshold = 0.3;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", query);
        // 内部工具会复用本方法，只有知识库页面的独立召回请求允许托管检索。
        var request = ContextUtil.request();
        if (sandbox.managedQa() && request != null && "/api/kb/recall".equals(request.getRequestURI())) {
            payload.put("managed_approved", true);
        }
        payload.put("space_ids", spaceIds);
        payload.put("top_k", topK);
        payload.put("threshold", threshold);
        payload.put("tenant_id", tenant());
        payload.put("embedding_config", modelConfigService.defaultEmbeddingConfig());
        payload.put("trace_id", ContextUtil.traceId());
        JsonNode node = aiClient.postJsonRaw("/api/ai/recall", payload);
        int code = node.path("code").asInt(0);
        if (code != 0) {
            throw new BusinessException(code, node.path("message").asText("向量召回失败"));
        }
        // 转换命中结果，并回查文档名称/分类补充展示信息
        List<Map<String, Object>> hits = new ArrayList<>();
        JsonNode hitsNode = node.path("hits");
        if (hitsNode.isArray()) {
            for (JsonNode h : hitsNode) {
                Map<String, Object> hit = new LinkedHashMap<>();
                long docId = h.path("doc_id").asLong();
                hit.put("docId", docId);
                hit.put("doc_id", docId);
                hit.put("chunkId", h.path("chunk_id").asLong());
                hit.put("chunkIndex", h.path("chunk_index").asInt());
                hit.put("spaceId", h.path("space_id").asLong());
                hit.put("content", h.path("content").asText());
                hit.put("snippet", h.path("content").asText().length() > 160 ? h.path("content").asText().substring(0, 160) + "..." : h.path("content").asText());
                hit.put("score", h.path("score").asDouble());
                List<Map<String, Object>> docRows = jdbc.queryForList("SELECT name, category FROM kb_doc WHERE id = ?", docId);
                if (!docRows.isEmpty()) {
                    hit.put("docName", docRows.get(0).get("name"));
                    hit.put("category", docRows.get(0).get("category"));
                } else {
                    hit.put("docName", "文档 #" + docId);
                    hit.put("category", "");
                }
                hits.add(hit);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("hits", hits);
        result.put("topK", node.path("top_k").asInt(topK));
        result.put("threshold", node.path("threshold").asDouble(threshold));
        result.put("spaceIds", spaceIds);
        result.put("message", hits.isEmpty() ? "未召回命中结果（所有片段相似度低于阈值）" : "召回 " + hits.size() + " 条结果");
        return result;
    }

    /**
     * 知识库统计：文档数、切片数、空间数、默认向量模型和实际向量数。
     *
     * @return 统计结果
     */
    public Map<String, Object> stats() {
        Map<String, Object> result = new LinkedHashMap<>();
        String scope = " WHERE space_id IN (SELECT id FROM kb_space WHERE tenant_id = ?)";
        Integer docs = jdbc.queryForObject("SELECT COUNT(*) FROM kb_doc" + scope, Integer.class, tenant());
        Integer chunks = jdbc.queryForObject("SELECT COUNT(*) FROM kb_chunk" + scope, Integer.class, tenant());
        Integer spaces = jdbc.queryForObject("SELECT COUNT(*) FROM kb_space WHERE tenant_id = ?", Integer.class, tenant());
        result.put("docs", docs == null ? 0 : docs);
        result.put("chunks", chunks == null ? 0 : chunks);
        result.put("spaces", spaces == null ? 0 : spaces);
        result.put("embeddingModel", props.getEmbeddingModel());
        result.put("vectorChunks", vectors.countChunks(tenant()));
        result.put("managedQa", sandbox.managedQa());
        result.put("canApproveManaged", canApproveManaged());
        return result;
    }

    /**
     * 文本切片：按段落聚合到目标大小，超长段落按滑动窗口切分。
     *
     * <p>参数来自 AppProperties：size 取 chunkSize（最小 120），overlap 取 chunkOverlap 且不超过 size 的一半。
     * 段落间用换行拼接；单段落超过 size 时先冲刷当前缓冲，再按 step=size-overlap 滑动切分。
     *
     * @param text 原始文本
     * @return 切片列表（text 为 null 或空白时返回空列表）
     */
    private List<String> chunkText(String text) {
        List<String> chunks = new ArrayList<>();
        if (text == null) {
            return chunks;
        }
        // 统一换行符并去除首尾空白
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (normalized.isEmpty()) {
            return chunks;
        }
        int size = Math.max(120, props.getChunkSize());
        int overlap = Math.max(0, Math.min(props.getChunkOverlap(), size / 2));
        String[] paras = normalized.split("\\n+");
        StringBuilder cur = new StringBuilder();
        for (String p : paras) {
            p = p.trim();
            if (p.isEmpty()) {
                continue;
            }
            if (p.length() > size) {
                // 超长段落：先输出已有缓冲，再按滑动窗口切分该段落
                if (cur.length() > 0) {
                    chunks.add(cur.toString());
                    cur.setLength(0);
                }
                int step = Math.max(1, size - overlap);
                for (int i = 0; i < p.length(); i += step) {
                    int end = Math.min(p.length(), i + size);
                    chunks.add(p.substring(i, end));
                    if (end >= p.length()) {
                        break;
                    }
                }
            } else if (cur.length() + p.length() + 1 > size) {
                // 当前缓冲加上本段会超出 size：冲刷缓冲后以本段开启新切片
                chunks.add(cur.toString());
                cur.setLength(0);
                cur.append(p);
            } else {
                // 正常追加段落（非空缓冲时以换行分隔）
                if (cur.length() > 0) {
                    cur.append("\n");
                }
                cur.append(p);
            }
        }
        if (cur.length() > 0) {
            chunks.add(cur.toString());
        }
        return chunks;
    }

    /**
     * 截断字符串到指定最大长度，null 返回空串。
     *
     * @param s   原始字符串
     * @param max 最大长度
     * @return 截断后的字符串
     */
    private String trim(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) : s;
    }
}
