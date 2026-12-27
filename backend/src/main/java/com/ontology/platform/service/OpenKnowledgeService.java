package com.ontology.platform.service;

import com.ontology.platform.client.MinioClientService;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.AppProperties;
import com.ontology.platform.config.PublicSandbox;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 门户开放的知识库视图。上传只进独立暂存区，不复用自动索引及平台管理员写入流程。 */
@Service
public class OpenKnowledgeService {
    private final JdbcTemplate db;
    private final MinioClientService storage;
    private final PublicSandbox sandbox;
    private final String bucket;

    public OpenKnowledgeService(JdbcTemplate db, MinioClientService storage, PublicSandbox sandbox, AppProperties props) {
        this.db = db;
        this.storage = storage;
        this.sandbox = sandbox;
        this.bucket = props.getMinio().getBucketDocs();
    }

    public record SpaceInfo(long id, String name, String description, long docsCount) {}
    public record FileInfo(String id, long spaceId, String name, String category, String status,
                           long sizeBytes, String updated, String description, String snippet,
                           boolean hasOriginal, boolean owned, boolean canDelete, boolean canAsk) {}
    public record Download(String name, byte[] content) {}

    private static final String PUBLIC_SCOPE = """
            FROM kb_doc d JOIN kb_space s ON s.id=d.space_id
            WHERE s.tenant_id=? AND d.status IN ('已发布','已索引')
            """;
    private static final String PRIVATE_SCOPE =
            "FROM energy_knowledge_upload WHERE tenant_id=? AND client_id=?";
    private static final String PRIVATE_FIELDS = """
            SELECT id, space_id, name, size_bytes, snippet, DATE_FORMAT(created_at,'%Y-%m-%d %H:%i:%s') AS updated
            """;

    public List<SpaceInfo> spaces(String client) {
        // 与文件目录采用相同可见性条件，计数不包含其他客户端、草稿、未复核记录。
        Map<Long, Long> counts = files(client, null, "").stream()
                .collect(Collectors.groupingBy(FileInfo::spaceId, Collectors.counting()));
        return db.queryForList("SELECT id,name,description FROM kb_space WHERE tenant_id=? ORDER BY id",
                        ContextUtil.tenantId()).stream()
                .map(row -> new SpaceInfo(number(row, "id"), JsonUtil.str(row, "name"),
                        JsonUtil.str(row, "description"), counts.getOrDefault(number(row, "id"), 0L)))
                .filter(space -> space.docsCount() > 0)
                .toList();
    }

    public List<FileInfo> files(String client, Long spaceId, String query) {
        if (spaceId != null && spaceId <= 0) throw new BusinessException(40000, "知识库编号无效");
        if (query.length() > 128) throw new BusinessException(40000, "搜索词最多 128 字");
        String q = query.strip();
        // LOCATE 做字面匹配。优先展示命中切片，只有目录说明的条目不虚构全文。
        String sql = """
                SELECT d.id, d.space_id, d.name, d.category, d.status, d.size_bytes, d.description,
                       d.bucket, d.object_key, DATE_FORMAT(d.updated_at,'%Y-%m-%d %H:%i:%s') AS updated,
                       (SELECT SUBSTRING(c.content, GREATEST(1, LOCATE(?, c.content)-80), 720)
                          FROM kb_chunk c WHERE c.doc_id=d.id AND c.space_id=d.space_id
                         ORDER BY (LOCATE(?, c.content)>0) DESC, c.chunk_index, c.id LIMIT 1) AS snippet
                """ + PUBLIC_SCOPE + """
                AND (? IS NULL OR d.space_id=?)
                HAVING ?='' OR LOCATE(?, name)>0 OR LOCATE(?, description)>0
                    OR LOCATE(?, category)>0 OR LOCATE(?, snippet)>0
                """;
        List<FileInfo> files = new ArrayList<>();
        for (var row : db.queryForList(sql, q, q, ContextUtil.tenantId(), spaceId, spaceId, q, q, q, q, q)) {
            boolean original = hasOriginal(row);
            if (!isPublished(row) && (!original || approvedSample(row) == null)) continue;
            String description = JsonUtil.str(row, "description");
            String snippet = JsonUtil.str(row, "snippet");
            files.add(new FileInfo(String.valueOf(row.get("id")), number(row, "space_id"), JsonUtil.str(row, "name"),
                    JsonUtil.str(row, "category"), JsonUtil.str(row, "status"), number(row, "size_bytes"),
                    JsonUtil.str(row, "updated"), description, snippet.isEmpty() ? description : snippet,
                    original, false, false, !snippet.isEmpty() || !description.isEmpty()));
        }
        for (var row : db.queryForList(PRIVATE_FIELDS + PRIVATE_SCOPE + " " + """
                AND (? IS NULL OR space_id=?) AND (?='' OR LOCATE(?,name)>0 OR LOCATE(?,snippet)>0)
                """, ContextUtil.tenantId(), client, spaceId, spaceId, q, q, q)) {
            files.add(privateInfo(row));
        }
        files.sort(Comparator.comparing(FileInfo::updated).reversed());
        return files;
    }

    /** “已索引”单独不足以授权公开。只接受经运维按原件字节复核的样例。 */
    private byte[] approvedSample(Map<String, Object> row) {
        if (!sandbox.managedQa() || !"已索引".equals(row.get("status"))) return null;
        try {
            byte[] bytes = readOriginal(row);
            return sandbox.approvedQaSample(bytes) ? bytes : null;
        } catch (BusinessException unavailable) {
            return null;
        }
    }

    private static boolean isPublished(Map<String, Object> row) {
        return "已发布".equals(row.get("status"));
    }

    private boolean hasOriginal(Map<String, Object> row) {
        String key = JsonUtil.str(row, "object_key");
        long size = number(row, "size_bytes");
        return bucket.equals(row.get("bucket")) && key.startsWith("space-" + number(row, "space_id") + "/")
                && !key.contains("../") && !key.contains("\\") && size > 0 && size <= KnowledgeUpload.MAX_BYTES
                && KnowledgeUpload.validName(JsonUtil.str(row, "name"));
    }

    private byte[] readOriginal(Map<String, Object> row) {
        try {
            return storage.getObjectBytes(bucket, JsonUtil.str(row, "object_key"));
        } catch (RuntimeException ex) {
            throw new BusinessException(50032, "知识库原件暂时不可用", 502);
        }
    }

    public FileInfo upload(String client, long spaceId, MultipartFile file) {
        KnowledgeUpload upload = KnowledgeUpload.read(file);
        if (files(client, spaceId, "").isEmpty()) {
            throw new BusinessException(44011, "知识库不存在", 404);
        }
        var key = new GeneratedKeyHolder();
        String tenant = ContextUtil.tenantId();
        db.update(con -> {
            var ps = con.prepareStatement("""
                    INSERT INTO energy_knowledge_upload (tenant_id,client_id,space_id,name,snippet,size_bytes,content)
                    VALUES (?,?,?,?,?,?,?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, tenant);
            ps.setString(2, client);
            ps.setLong(3, spaceId);
            ps.setString(4, upload.name());
            ps.setString(5, upload.snippet());
            ps.setInt(6, upload.content().length);
            ps.setBytes(7, upload.content());
            return ps;
        }, key);
        return privateInfo(db.queryForMap(PRIVATE_FIELDS + PRIVATE_SCOPE + " AND id=?", tenant, client, key.getKey()));
    }

    private static FileInfo privateInfo(Map<String, Object> row) {
        return new FileInfo("u" + row.get("id"), number(row, "space_id"), JsonUtil.str(row, "name"),
                "我的上传", "待复核", number(row, "size_bytes"), JsonUtil.str(row, "updated"),
                "", JsonUtil.str(row, "snippet"), true, true, true, false);
    }

    public Download download(String client, String id) {
        long key = fileKey(id);
        if (id.startsWith("u")) {
            var rows = db.queryForList("SELECT name,content " + PRIVATE_SCOPE + " AND id=?",
                    ContextUtil.tenantId(), client, key);
            if (rows.isEmpty()) throw missing();
            var row = rows.get(0);
            return new Download(JsonUtil.str(row, "name"), (byte[]) row.get("content"));
        }
        var rows = db.queryForList("SELECT d.space_id,d.name,d.status,d.bucket,d.object_key,d.size_bytes "
                + PUBLIC_SCOPE + " AND d.id=?", ContextUtil.tenantId(), key);
        if (rows.isEmpty() || !hasOriginal(rows.get(0))) throw missing();
        var row = rows.get(0);
        byte[] bytes = isPublished(row) ? readOriginal(row) : approvedSample(row);
        if (bytes == null) throw missing();
        return new Download(JsonUtil.str(row, "name"), bytes);
    }

    public void delete(String client, String id) {
        long key = fileKey(id);
        if (!id.startsWith("u")) throw new BusinessException(40300, "只能删除自己上传的文件", 403);
        int deleted = db.update("DELETE " + PRIVATE_SCOPE + " AND id=?", ContextUtil.tenantId(), client, key);
        if (deleted == 0) throw missing();
    }

    private static long fileKey(String id) {
        if (!id.matches("u?[1-9][0-9]{0,18}")) throw missing();
        try {
            return Long.parseLong(id.startsWith("u") ? id.substring(1) : id);
        } catch (NumberFormatException ex) {
            throw missing();
        }
    }

    private static long number(Map<String, Object> row, String key) {
        return JsonUtil.lng(row, key, 0);
    }

    private static BusinessException missing() {
        return new BusinessException(44010, "文件不存在或没有可下载的原件", 404);
    }
}
