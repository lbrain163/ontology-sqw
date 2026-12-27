package com.ontology.platform.service;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 对外开放 API Key 管理与校验服务。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>密钥管理（{@link #list} / {@link #create} / {@link #toggle} / {@link #revoke}）：
 *       按当前登录租户创建、查询、启停与吊销 API Key；明文只在创建时返回一次；</li>
 *   <li>开放网关鉴权（{@link #authenticate}）：按 {@code Authorization: Bearer <key>} 或
 *       {@code X-API-Key: <key>} 校验密钥摘要、启停状态与过期时间，并累计调用次数；</li>
 *   <li>授权范围校验（{@link #verifyTarget} / {@link #verifyWorkflowKey}）：密钥只能调用其绑定的
 *       智能体 / 应用 / 工作流事件；</li>
 *   <li>上下文切换（{@link #applyContext}）：把请求上下文切换为密钥所属租户与创建人，
 *       保证多租户隔离与会话归属。</li>
 * </ul>
 *
 * <p>涉及数据表：{@code app_api_key}；关联校验读取 {@code biz_agent}、{@code app_def}、{@code wf_def}。</p>
 */
@Service
public class OpenApiKeyService {

    /** 生成的明文密钥前缀，便于识别来源并防止被其他系统的令牌误用。 */
    private static final String KEY_PREFIX = "sqw_";
    /** 允许管理 API Key 的角色编码集合：系统管理员、本体工程师与演示操作员（demo 账号）。 */
    private static final Set<String> KEY_ADMIN_ROLES = Set.of("system", "om_engineer", "demo_operator");
    /** 允许创建的密钥绑定目标类型。 */
    private static final Set<String> TARGET_TYPES = Set.of("agent", "app", "workflow");
    /** 安全随机数生成器，用于生成不可预测的密钥正文。 */
    private static final SecureRandom RANDOM = new SecureRandom();
    /** 仅在服务端配置的能源门户凭据。独立于可在平台签发、绑定单个目标的密钥。 */
    private static final Map<String, Object> ENERGY_KEY = Map.of(
            "id", "energy", "name", "能源门户", "tenant_id", "default", "target_type", "energy");
    private final byte[] energyKeyDigest;

    /** JDBC 模板，用于读写 app_api_key 及校验绑定目标是否存在。 */
    private final JdbcTemplate jdbc;
    /** 审计服务，用于记录密钥创建 / 变更 / 吊销与开放接口调用。 */
    private final AuditService auditService;

    /**
     * 构造器注入依赖。
     *
     * @param jdbc         JDBC 模板
     * @param auditService 审计服务
     * @param energyKey 服务端随机密钥，未配置或不足 32 位时关闭门户访问
     */
    public OpenApiKeyService(JdbcTemplate jdbc, AuditService auditService,
                             @Value("${ENERGY_OPEN_API_KEY:}") String energyKey) {
        this.jdbc = jdbc;
        this.auditService = auditService;
        this.energyKeyDigest = energyKey.matches("[!-~]{32,}")
                ? sha256Hex(energyKey).getBytes(StandardCharsets.US_ASCII) : null;
    }

    /** 管理页只显示是否启用，不提供前缀、摘要或明文。 */
    public boolean energyKeyEnabled() {
        requireKeyAdmin();
        return energyKeyDigest != null;
    }

    /**
     * 查询当前租户的 API Key 列表（只返回脱敏信息，不含明文与密钥摘要）。
     *
     * @param targetType 绑定目标类型过滤（agent/app/workflow），为空表示不过滤
     * @param targetId   绑定目标 ID 过滤，为空或 ≤0 表示不过滤
     * @return 密钥视图列表，按 id 倒序
     */
    public List<Map<String, Object>> list(String targetType, Long targetId) {
        StringBuilder sql = new StringBuilder(
                "SELECT id, name, key_prefix, target_type, target_id, target_key, enabled, "
                        + "DATE_FORMAT(expires_at, '%Y-%m-%d %H:%i:%s') AS expires_at, "
                        + "DATE_FORMAT(last_used_at, '%Y-%m-%d %H:%i:%s') AS last_used_at, call_count, created_by, "
                        + "DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS created_at FROM app_api_key WHERE tenant_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(ContextUtil.tenantId());
        if (targetType != null && !targetType.isBlank()) {
            sql.append(" AND target_type = ?");
            args.add(targetType.trim());
        }
        if (targetId != null && targetId > 0) {
            sql.append(" AND target_id = ?");
            args.add(targetId);
        }
        sql.append(" ORDER BY id DESC");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            result.add(view(r));
        }
        return result;
    }

    /**
     * 创建 API Key：校验角色、绑定目标存在性后生成明文密钥，仅落库 SHA-256 摘要与展示前缀。
     *
     * @param body 请求体：name、targetType（agent/app/workflow）、targetId、targetKey（workflow 必填）、expiresInDays
     * @return 包含 {@code key}（一次性明文）与脱敏信息的视图；明文不写入审计与数据库
     * @throws BusinessException 40300 无管理权限、43220 参数或绑定目标不合法
     */
    public Map<String, Object> create(Map<String, Object> body) {
        // 1. 角色校验：只有系统管理员与本体工程师可签发对外密钥
        if (!KEY_ADMIN_ROLES.contains(ContextUtil.roleCode())) {
            throw new BusinessException(40300, "仅系统管理员或本体工程师可管理 API Key", 403);
        }
        // 2. 基础字段校验
        String name = JsonUtil.str(body, "name").trim();
        if (name.isEmpty() || name.length() > 128) {
            throw new BusinessException(43220, "密钥名称不能为空且不超过 128 字");
        }
        String targetType = JsonUtil.str(body, "targetType", "agent").trim().toLowerCase();
        if (!TARGET_TYPES.contains(targetType)) {
            throw new BusinessException(43220, "绑定目标类型仅支持 agent、app、workflow");
        }
        long targetId = JsonUtil.lng(body, "targetId", 0);
        String targetKey = JsonUtil.str(body, "targetKey").trim();
        // 3. 按类型校验收敛目标：workflow 用事件标识绑定，agent/app 用 ID 绑定
        if ("agent".equals(targetType)) {
            if (targetId <= 0) {
                throw new BusinessException(43220, "请选择要绑定的业务智能体");
            }
            if (jdbc.queryForList("SELECT id FROM biz_agent WHERE id = ?", targetId).isEmpty()) {
                throw new BusinessException(43221, "绑定的业务智能体不存在");
            }
        } else if ("app".equals(targetType)) {
            if (targetId <= 0) {
                throw new BusinessException(43220, "请选择要绑定的应用");
            }
            if (jdbc.queryForList("SELECT id FROM app_def WHERE id = ?", targetId).isEmpty()) {
                throw new BusinessException(43221, "绑定的应用不存在");
            }
        } else {
            // workflow：必须填写已启用的事件标识，避免签发出永远无法触发的密钥
            if (targetKey.isEmpty()) {
                throw new BusinessException(43220, "工作流事件标识不能为空");
            }
            List<Map<String, Object>> defs = jdbc.queryForList(
                    "SELECT id FROM wf_def WHERE event_key = ? AND event_enabled = 1 ORDER BY id", targetKey);
            if (defs.isEmpty()) {
                throw new BusinessException(43222, "未找到启用该事件标识的工作流，请先在 AI 工作台开启事件触发");
            }
            targetId = 0;
        }
        // 4. 过期时间：expiresInDays 大于 0 才设置；超过 3650 天按 3650 天处理
        int expiresInDays = JsonUtil.intVal(body, "expiresInDays", 0);
        Timestamp expiresAt = null;
        if (expiresInDays > 0) {
            int days = Math.min(expiresInDays, 3650);
            expiresAt = Timestamp.valueOf(LocalDateTime.now().plusDays(days));
        }
        // 5. 生成密钥：sqw_ + 32 字节安全随机数的 URL 安全 Base64（无填充），只保存 SHA-256 摘要与前 12 位前缀
        byte[] randomBytes = new byte[32];
        RANDOM.nextBytes(randomBytes);
        String token = KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        String hash = sha256Hex(token);
        String prefix = token.substring(0, Math.min(12, token.length()));
        final String finalType = targetType;
        final long finalTargetId = targetId;
        final String finalTargetKey = targetKey;
        final Timestamp finalExpiresAt = expiresAt;
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO app_api_key (tenant_id, name, key_prefix, key_hash, target_type, target_id, target_key, "
                            + "enabled, expires_at, created_by) VALUES (?,?,?,?,?,?,?,1,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, ContextUtil.tenantId());
            ps.setString(2, name);
            ps.setString(3, prefix);
            ps.setString(4, hash);
            ps.setString(5, finalType);
            ps.setLong(6, finalTargetId);
            ps.setString(7, finalTargetKey);
            ps.setTimestamp(8, finalExpiresAt);
            ps.setString(9, ContextUtil.userId());
            return ps;
        }, keys);
        long id = keys.getKey() == null ? 0 : keys.getKey().longValue();
        // 6. 审计只记录脱敏前缀，绝不记录明文
        auditService.log("创建 API Key", name, "成功", targetType + " " + (targetId > 0 ? targetId : targetKey) + " · " + prefix + "...");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("name", name);
        result.put("keyPrefix", prefix);
        // 一次性明文：仅本次响应返回，后续列表接口不再回显
        result.put("key", token);
        result.put("targetType", targetType);
        result.put("targetId", targetId);
        result.put("targetKey", targetKey);
        result.put("enabled", true);
        result.put("expiresAt", expiresAt == null ? null : expiresAt.toLocalDateTime().toString().replace('T', ' '));
        result.put("callCount", 0);
        result.put("lastUsedAt", null);
        return result;
    }

    /**
     * 启停切换当前租户的 API Key。
     *
     * @param id 密钥 ID
     * @return 切换后的脱敏视图
     * @throws BusinessException 43223（密钥不存在）
     */
    public Map<String, Object> toggle(long id) {
        requireKeyAdmin();
        int updated = jdbc.update("UPDATE app_api_key SET enabled = IF(enabled = 1, 0, 1) WHERE id = ? AND tenant_id = ?",
                id, ContextUtil.tenantId());
        if (updated == 0) {
            throw new BusinessException(43223, "API Key 不存在", 404);
        }
        Map<String, Object> row = findById(id);
        auditService.log("切换 API Key 状态", String.valueOf(id), "成功", Boolean.TRUE.equals(view(row).get("enabled")) ? "启用" : "停用");
        return view(row);
    }

    /**
     * 吊销（物理删除）当前租户的 API Key；删除后立即失效。
     *
     * @param id 密钥 ID
     * @throws BusinessException 43223（密钥不存在）
     */
    public void revoke(long id) {
        requireKeyAdmin();
        int deleted = jdbc.update("DELETE FROM app_api_key WHERE id = ? AND tenant_id = ?", id, ContextUtil.tenantId());
        if (deleted == 0) {
            throw new BusinessException(43223, "API Key 不存在", 404);
        }
        auditService.log("吊销 API Key", String.valueOf(id), "成功", "");
    }

    /**
     * 开放网关鉴权：从请求头读取 API Key，校验摘要、启停与过期状态，并累计调用次数。
     *
     * @param request 当前 HTTP 请求（支持 {@code Authorization: Bearer <key>} 或 {@code X-API-Key}）
     * @return 密钥数据行（含 tenant_id / created_by / target_type / target_id / target_key 等）
     * @throws BusinessException 40101（缺少或无效密钥）、40301（已停用或已过期）
     */
    public Map<String, Object> authenticate(HttpServletRequest request) {
        // 1. 提取密钥：优先 X-API-Key，其次 Authorization: Bearer
        String token = request.getHeader("X-API-Key");
        if (token == null || token.isBlank()) {
            String auth = request.getHeader("Authorization");
            if (auth != null && auth.startsWith("Bearer ")) {
                token = auth.substring(7).trim();
            }
        }
        if (token == null || token.isBlank()) {
            throw new BusinessException(40101, "缺少 API Key（请使用 Authorization: Bearer <key> 或 X-API-Key 请求头）", 401);
        }
        // 2. 按摘要查库；查不到统一提示无效，避免泄露密钥是否存在
        String hash = sha256Hex(token);
        if (energyKeyDigest != null && MessageDigest.isEqual(energyKeyDigest, hash.getBytes(StandardCharsets.US_ASCII))) {
            return ENERGY_KEY;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM app_api_key WHERE key_hash = ?", hash);
        if (rows.isEmpty()) {
            throw new BusinessException(40101, "API Key 无效", 401);
        }
        Map<String, Object> key = rows.get(0);
        // 3. 启停状态校验
        if (key.get("enabled") == null || ((Number) key.get("enabled")).intValue() != 1) {
            throw new BusinessException(40301, "API Key 已停用", 403);
        }
        // 4. 过期时间校验：expires_at 非空且早于当前时间则拒绝
        Object expireObj = key.get("expires_at");
        if (expireObj instanceof Timestamp ts && ts.toLocalDateTime().isBefore(LocalDateTime.now())) {
            throw new BusinessException(40301, "API Key 已过期", 403);
        } else if (expireObj instanceof java.util.Date date && date.toInstant().isBefore(java.time.Instant.now())) {
            throw new BusinessException(40301, "API Key 已过期", 403);
        }
        // 5. 累计调用次数与最近使用时间
        jdbc.update("UPDATE app_api_key SET last_used_at = NOW(), call_count = call_count + 1 WHERE id = ?", key.get("id"));
        return key;
    }

    /**
     * 校验密钥是否授权调用指定智能体 / 应用。
     *
     * @param key        已鉴权的密钥数据行
     * @param targetType 期望的目标类型（agent/app）
     * @param targetId   期望的目标 ID
     * @throws BusinessException 40300（越权访问其他目标）
     */
    public void verifyTarget(Map<String, Object> key, String targetType, long targetId) {
        if (isEnergyKey(key) && "agent".equals(targetType) && targetId > 0) {
            if (jdbc.queryForList("SELECT a.id FROM biz_agent a WHERE a.id = ? AND " +
                    OpenAgentService.AVAILABLE_AGENT, targetId).isEmpty()) {
                throw new BusinessException(43206, "业务智能体不存在或不可用", 404);
            }
            return;
        }
        String boundType = String.valueOf(key.get("target_type"));
        long boundId = key.get("target_id") instanceof Number n ? n.longValue() : 0L;
        if (!targetType.equals(boundType) || boundId <= 0 || boundId != targetId) {
            throw new BusinessException(40300, "该 API Key 未授权调用此目标", 403);
        }
    }

    /**
     * 校验密钥是否授权触发指定工作流事件。
     *
     * @param key      已鉴权的密钥数据行
     * @param eventKey 请求中的事件标识
     * @throws BusinessException 40300（未授权的事件）
     */
    public void verifyWorkflowKey(Map<String, Object> key, String eventKey) {
        String boundType = String.valueOf(key.get("target_type"));
        String boundKey = key.get("target_key") == null ? "" : String.valueOf(key.get("target_key"));
        if (!"workflow".equals(boundType) || boundKey.isEmpty() || !boundKey.equals(eventKey)) {
            throw new BusinessException(40300, "该 API Key 未授权触发此工作流事件", 403);
        }
    }

    /**
     * 将当前请求上下文切换为密钥所属租户与创建人。
     *
     * <p>说明：{@code userId} 取创建人的用户 ID（需为数字串，供本体关联查询校验）；
     * 会话归属到创建人名下，便于在页面历史会话中查看由 API 发起的对话。</p>
     *
     * @param request 当前 HTTP 请求
     * @param key     已鉴权的密钥数据行
     */
    public void applyContext(HttpServletRequest request, Map<String, Object> key) {
        String createdBy = key.get("created_by") == null ? "" : String.valueOf(key.get("created_by")).trim();
        // 创建人缺失或非数字时回退为 0，保证 ai-service 关联查询的 isdigit 校验通过
        if (!createdBy.matches("\\d+")) {
            createdBy = "0";
        }
        if (isEnergyKey(key)) {
            String client = request.getHeader("X-Energy-Client");
            if (client == null || !client.matches("[0-9a-f]{64}")) {
                throw new BusinessException(40000, "缺少或无效的 X-Energy-Client");
            }
            // 数字串兼容工作流关联查询。固定高位使其超出平台 BIGINT 用户的取值范围，
            // 同时可放入现有 VARCHAR(64)，不把原始客户端标识写入会话或审计日志。
            createdBy = new BigInteger("1" + sha256Hex("energy:" + client).substring(0, 48), 16).toString();
            request.setAttribute("energyClient", true);
        }
        applyPrincipal(request, key, createdBy);
    }

    private void applyPrincipal(HttpServletRequest request, Map<String, Object> key, String createdBy) {
        request.setAttribute("tenantId", key.get("tenant_id") == null ? "default" : key.get("tenant_id"));
        request.setAttribute("userId", createdBy);
        request.setAttribute("username", "API Key:" + key.get("name"));
        request.setAttribute("roleCode", "open_api");
        // 数据范围沿用创建人的口径；外部密钥只在绑定的目标内使用，不提供范围收窄配置
        request.setAttribute("dataScope", "全部数据");
        request.setAttribute("traceId", "open-" + UUID.randomUUID());
    }

    /** 只有服务端凭据经过摘要比对后才能获得该身份，数据库密钥不能提升为门户密钥。 */
    public static boolean isEnergyKey(Map<String, Object> key) {
        return key == ENERGY_KEY;
    }

    /** 门户可以浏览完整目录，单智能体密钥只能查看自身卡片。无需浏览器标识。 */
    public Long agentCatalogScope(HttpServletRequest request) {
        Map<String, Object> key = authenticate(request);
        Long agentId = null;
        if (isEnergyKey(key)) {
            applyPrincipal(request, key, "0");
        } else {
            agentId = JsonUtil.lng(key, "target_id", 0);
            verifyTarget(key, "agent", agentId);
            applyContext(request, key);
        }
        logCall(key, "/open/v1/agents", "");
        return agentId;
    }

    /** 门户专用接口统一鉴权。代理在服务端生成并覆盖客户端标识，不能透传浏览器自定义请求头。 */
    public String requireEnergyClient(HttpServletRequest request) {
        Map<String, Object> key = authenticate(request);
        if (!isEnergyKey(key)) {
            throw new BusinessException(40300, "该 API Key 未授权访问此接口", 403);
        }
        applyContext(request, key);
        logCall(key, request.getRequestURI(), "");
        return request.getHeader("X-Energy-Client");
    }

    /**
     * 记录一次开放接口调用审计。
     *
     * @param key    已鉴权的密钥数据行
     * @param path   开放接口路径
     * @param detail 补充说明
     */
    public void logCall(Map<String, Object> key, String path, String detail) {
        auditService.log("开放接口调用", path, "成功", "Key#" + key.get("id") + " " + (detail == null ? "" : detail));
    }

    /**
     * 校验当前登录角色是否具备 API Key 管理权限。
     */
    private void requireKeyAdmin() {
        if (!KEY_ADMIN_ROLES.contains(ContextUtil.roleCode())) {
            throw new BusinessException(40300, "仅系统管理员或本体工程师可管理 API Key", 403);
        }
    }

    /**
     * 按主键查询当前租户的密钥脱敏行。
     *
     * @param id 密钥 ID
     * @return 查询结果行；不存在时返回空 Map
     */
    private Map<String, Object> findById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, name, key_prefix, target_type, target_id, target_key, enabled, "
                        + "DATE_FORMAT(expires_at, '%Y-%m-%d %H:%i:%s') AS expires_at, "
                        + "DATE_FORMAT(last_used_at, '%Y-%m-%d %H:%i:%s') AS last_used_at, call_count, created_by, "
                        + "DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS created_at "
                        + "FROM app_api_key WHERE id = ? AND tenant_id = ?", id, ContextUtil.tenantId());
        return rows.isEmpty() ? new LinkedHashMap<>() : rows.get(0);
    }

    /**
     * 数据行转前端视图（不含明文与摘要）。
     *
     * @param r 数据库行
     * @return 脱敏视图 Map
     */
    private Map<String, Object> view(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("name", r.get("name"));
        m.put("keyPrefix", r.get("key_prefix"));
        m.put("targetType", r.get("target_type"));
        m.put("targetId", r.get("target_id"));
        m.put("targetKey", r.get("target_key") == null ? "" : r.get("target_key"));
        Object enabled = r.get("enabled");
        m.put("enabled", enabled instanceof Number n && n.intValue() == 1);
        m.put("expiresAt", r.get("expires_at"));
        m.put("lastUsedAt", r.get("last_used_at"));
        m.put("callCount", r.get("call_count") == null ? 0 : r.get("call_count"));
        m.put("createdBy", r.get("created_by"));
        m.put("createdAt", r.get("created_at"));
        return m;
    }

    /**
     * 计算字符串的 SHA-256 十六进制摘要（小写）。
     *
     * @param text 原始文本
     * @return 64 位十六进制摘要
     */
    static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 算法不可用", e);
        }
    }
}
