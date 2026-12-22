package com.ontology.platform.service;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.common.JwtUtil;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 认证服务：处理用户登录校验、JWT 签发以及当前登录用户信息查询。
 * <p>
 * 职责：
 * <ul>
 *   <li>{@link #login}：校验账号密码（SHA-256 摘要比对）、账号状态、角色信息，签发 JWT 并返回用户信息；</li>
 *   <li>{@link #me}：基于当前请求上下文中的登录态（由 JWT 过滤器解析后放入 {@link ContextUtil}），
 *       返回当前用户身份与数据库中的用户档案。</li>
 * </ul>
 * 主要依赖：{@link JdbcTemplate}、{@link JwtUtil}（SHA-256 与 JWT 生成）、{@link AuditService}（记录登录审计）、
 * {@link ContextUtil}（读取当前请求的 userId/username/roleCode/tenantId/dataScope）。
 * 涉及数据表：{@code sys_user}（读取用户与密码哈希）、{@code sys_role}（读取角色名称）、
 * 以及通过审计服务写入 {@code audit_log}。
 * 外部服务/API：无远程调用；登录成功返回 JWT Token 供后续请求鉴权。
 */
@Service
public class AuthService {

    /** JDBC 模板，用于查询 {@code sys_user} 与 {@code sys_role}。 */
    private final JdbcTemplate jdbc;
    /** JWT 工具，用于密码 SHA-256 摘要校验与登录 Token 签发。 */
    private final JwtUtil jwtUtil;
    /** 审计服务，用于记录登录成功等操作日志。 */
    private final AuditService auditService;
    private final Set<String> allowedLogins;

    /**
     * 构造认证服务。
     *
     * @param jdbc         JDBC 模板
     * @param jwtUtil      JWT 工具
     * @param auditService 审计服务
     * @param allowedLogins 共享部署允许登录的账号，逗号分隔。空值沿用数据库账号设置。
     */
    public AuthService(JdbcTemplate jdbc, JwtUtil jwtUtil, AuditService auditService,
                       @Value("${SQW_ALLOWED_LOGINS:}") String allowedLogins) {
        this.jdbc = jdbc;
        this.jwtUtil = jwtUtil;
        this.auditService = auditService;
        this.allowedLogins = Arrays.stream(allowedLogins.split(","))
                .map(String::trim).filter(name -> !name.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * 用户登录：校验账号密码并签发 JWT Token。
     * <p>
     * 处理步骤：
     * <ol>
     *   <li>校验账号、密码非空；</li>
     *   <li>按用户名查询 {@code sys_user}（不存在统一返回“账号或密码错误”）；</li>
     *   <li>校验账号状态必须为“正常”，否则返回 403 停用提示；</li>
     *   <li>将明文密码做 SHA-256 后与数据库 {@code password_hash} 比对；</li>
     *   <li>查询 {@code sys_role} 获取角色中文名（不存在则回退为角色编码）；</li>
     *   <li>构造 JWT claims（userId、username、name、roleCode、tenantId 固定为 "default"、dataScope）并签发 Token；</li>
     *   <li>记录登录审计日志，返回包含 token 与 user 信息的 Map。</li>
     * </ol>
     * 副作用：通过 {@link AuditService#log} 向 {@code audit_log} 写入一条“登录平台”成功日志。
     * 异常：{@link BusinessException}——40101（账号或密码为空）、40102（账号不存在或密码错误，HTTP 401）、
     * 40103（账号已停用，HTTP 403）。
     *
     * @param body 登录请求体，需包含 {@code username}、{@code password}
     * @return 包含 {@code token}（JWT 字符串）与 {@code user}（用户基础信息，含角色名、数据范围、租户）的 Map
     */
    public Map<String, Object> login(Map<String, Object> body) {
        String username = JsonUtil.str(body, "username");
        String password = JsonUtil.str(body, "password");
        // 基础参数非空校验
        if (username.isEmpty() || password.isEmpty()) {
            throw new BusinessException(40101, "请输入账号和密码");
        }
        if (!allowedLogins.isEmpty() && !allowedLogins.contains(username)) {
            throw new BusinessException(40102, "账号或密码错误", 401);
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, username, password_hash, name, org, role_code, data_scope, status FROM sys_user WHERE username = ?", username);
        if (rows.isEmpty() || (!allowedLogins.isEmpty() && !username.equals(rows.get(0).get("username")))) {
            // 账号不存在时与密码错误返回相同提示，避免账号枚举
            throw new BusinessException(40102, "账号或密码错误", 401);
        }
        Map<String, Object> user = rows.get(0);
        // 账号状态校验：仅“正常”状态允许登录
        if (!"正常".equals(String.valueOf(user.get("status")))) {
            throw new BusinessException(40103, "账号已停用，请联系管理员", 403);
        }
        // 密码校验：对明文做 SHA-256 后与数据库哈希比对
        String hash = JwtUtil.sha256(password);
        if (!hash.equals(String.valueOf(user.get("password_hash")))) {
            throw new BusinessException(40102, "账号或密码错误", 401);
        }
        // 令牌及用户信息使用数据库中规范化的账号名。
        username = String.valueOf(user.get("username"));
        String roleCode = String.valueOf(user.get("role_code"));
        String roleName = roleCode;
        // 查询角色中文名称，查不到则直接使用角色编码
        List<Map<String, Object>> roles = jdbc.queryForList("SELECT name FROM sys_role WHERE code = ?", roleCode);
        if (!roles.isEmpty()) {
            roleName = String.valueOf(roles.get(0).get("name"));
        }
        // 组装 JWT claims：租户当前固定为 default
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("userId", String.valueOf(user.get("id")));
        claims.put("username", username);
        claims.put("name", user.get("name"));
        claims.put("roleCode", roleCode);
        claims.put("tenantId", "default");
        claims.put("dataScope", user.get("data_scope"));
        String token = jwtUtil.createToken(claims);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("token", token);
        Map<String, Object> userInfo = new LinkedHashMap<>();
        userInfo.put("id", user.get("id"));
        userInfo.put("username", username);
        userInfo.put("name", user.get("name"));
        userInfo.put("org", user.get("org"));
        userInfo.put("roleCode", roleCode);
        userInfo.put("roleName", roleName);
        userInfo.put("dataScope", user.get("data_scope"));
        userInfo.put("tenantId", "default");
        result.put("user", userInfo);

        // 写入登录审计日志
        auditService.log("登录平台", "控制台", "成功", "账号 " + username + " 登录成功");
        return result;
    }

    /**
     * 获取当前登录用户信息。
     * <p>
     * 从请求上下文（{@link ContextUtil}）读取 JWT 解析后的身份字段（userId、username、roleCode、tenantId、dataScope），
     * 再按用户名查询 {@code sys_user} 补充档案信息（id、name、org、role_code、data_scope、status）。
     * 不写数据库、不记录审计日志。
     *
     * @return 包含上下文身份字段的 Map；若数据库查到用户档案，额外包含 {@code user} 字段
     */
    public Map<String, Object> me() {
        Map<String, Object> result = new LinkedHashMap<>();
        // 来自 JWT 解析结果的上下文身份信息
        result.put("userId", ContextUtil.userId());
        result.put("username", ContextUtil.username());
        result.put("roleCode", ContextUtil.roleCode());
        result.put("tenantId", ContextUtil.tenantId());
        result.put("dataScope", ContextUtil.dataScope());
        // 查询数据库中的最新用户档案（若存在）
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, username, name, org, role_code, data_scope, status FROM sys_user WHERE username = ?", ContextUtil.username());
        if (!rows.isEmpty()) {
            result.put("user", rows.get(0));
        }
        return result;
    }
}
