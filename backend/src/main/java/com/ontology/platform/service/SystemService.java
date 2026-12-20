package com.ontology.platform.service;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.common.JwtUtil;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 系统管理服务：维护系统用户、角色与系统参数等基础配置数据。
 * <p>
 * 职责：
 * <ul>
 *   <li>用户管理：查询用户列表（关联角色名）、新建/更新用户（新建时须设置初始密码）、
 *       删除用户（内置 admin 账号禁止删除）、重置密码；</li>
 *   <li>角色管理：查询角色列表、新建/更新角色、删除角色（角色下仍有用户时禁止删除）；</li>
 *   <li>参数管理：查询系统参数、新建/更新参数（新建时若键已存在则改为更新）、删除参数。</li>
 * </ul>
 * 主要依赖：{@link JdbcTemplate}、{@link AuditService}（记录用户/角色/参数变更审计）、
 * {@link JwtUtil}（密码 SHA-256 哈希）、{@link ContextUtil}（记录操作人用户名）。
 * 涉及数据表：{@code sys_user}（读写）、{@code sys_role}（读写）、{@code sys_param}（读写）、
 * {@code audit_log}（通过审计服务写入）。
 * 外部服务/API：无。
 */
@Service
public class SystemService {

    /** JDBC 模板，用于读写系统用户、角色与参数表。 */
    private final JdbcTemplate jdbc;
    /** 审计服务，用于记录系统管理操作日志。 */
    private final AuditService auditService;

    /**
     * 构造系统管理服务。
     *
     * @param jdbc         JDBC 模板
     * @param auditService 审计服务
     */
    public SystemService(JdbcTemplate jdbc, AuditService auditService) {
        this.jdbc = jdbc;
        this.auditService = auditService;
    }

    // ==================== 用户 ====================

    private static void validateNewPassword(String password) {
        if (password.isBlank() || password.length() < 12) {
            throw new BusinessException(49000, "密码至少需要 12 个字符");
        }
    }

    /**
     * 查询系统用户列表。
     * <p>
     * 联表 {@code sys_user} 与 {@code sys_role} 获取角色名称（角色不存在时回退显示角色编码），
     * 并格式化创建时间；返回字段包含 id、username、name、org、roleCode、role、scope、status、createdAt。
     * 只读操作，无副作用。
     *
     * @return 用户列表（按 id 升序）
     */
    public List<Map<String, Object>> listUsers() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT u.id, u.username, u.name, u.org, u.role_code, r.name AS role_name, u.data_scope, u.status, " +
                        "DATE_FORMAT(u.created_at, '%Y-%m-%d %H:%i:%s') AS created_at " +
                        "FROM sys_user u LEFT JOIN sys_role r ON u.role_code = r.code ORDER BY u.id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("username", r.get("username"));
            m.put("name", r.get("name"));
            m.put("org", r.get("org"));
            m.put("roleCode", r.get("role_code"));
            m.put("role", r.get("role_name") == null ? r.get("role_code") : r.get("role_name"));
            m.put("scope", r.get("data_scope"));
            m.put("status", r.get("status"));
            m.put("createdAt", r.get("created_at"));
            result.add(m);
        }
        return result;
    }

    /**
     * 新建或更新系统用户。
     * <p>
     * 校验账号与姓名非空；对账号唯一性做重复检查（更新时排除自身 id）。
     * 更新场景：若密码为空则保持原密码不变，非空则以 SHA-256 摘要更新 {@code password_hash}。
     * 新建时须填写初始密码。初始密码和修改后的密码均至少需要 12 个字符。
     * <p>
     * 副作用：写入/更新 {@code sys_user} 表，并通过 {@link AuditService#log} 记录“新建系统用户”或“更新系统用户”审计。
     * 异常：{@link BusinessException}——49000（必填字段为空或密码长度不足）、49001（账号已存在）。
     *
     * @param id   用户 ID；大于 0 表示更新，否则为新建
     * @param body 用户信息体：username、name、org、roleCode/role、scope/dataScope、status、password
     * @return 更新/新建后的用户视图（按 username 从用户列表中回查）；未查到返回空 Map
     */
    public Map<String, Object> saveUser(long id, Map<String, Object> body) {
        String username = JsonUtil.str(body, "username");
        String name = JsonUtil.str(body, "name");
        if (username.isEmpty() || name.isEmpty()) {
            throw new BusinessException(49000, "账号与姓名不能为空");
        }
        String org = JsonUtil.str(body, "org", "");
        String roleCode = JsonUtil.str(body, "roleCode", JsonUtil.str(body, "role", "biz_user"));
        String scope = JsonUtil.str(body, "scope", JsonUtil.str(body, "dataScope", "授权项目"));
        String status = JsonUtil.str(body, "status", "正常");
        String password = JsonUtil.str(body, "password");
        if (id <= 0 || !password.isBlank()) {
            validateNewPassword(password);
        }
        if (id > 0) {
            // 更新：校验用户名唯一（排除当前用户自身）
            Integer dup = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE username = ? AND id <> ?", Integer.class, username, id);
            if (dup != null && dup > 0) {
                throw new BusinessException(49001, "账号已存在：" + username);
            }
            // 密码留空时不修改密码，仅更新基础资料
            if (password.isBlank()) {
                jdbc.update("UPDATE sys_user SET username=?, name=?, org=?, role_code=?, data_scope=?, status=? WHERE id=?",
                        username, name, org, roleCode, scope, status, id);
            } else {
                jdbc.update("UPDATE sys_user SET username=?, name=?, org=?, role_code=?, data_scope=?, status=?, password_hash=? WHERE id=?",
                        username, name, org, roleCode, scope, status, JwtUtil.sha256(password), id);
            }
        } else {
            // 新建：校验用户名唯一
            Integer dup = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE username = ?", Integer.class, username);
            if (dup != null && dup > 0) {
                throw new BusinessException(49001, "账号已存在：" + username);
            }
            jdbc.update("INSERT INTO sys_user (username, password_hash, name, org, role_code, data_scope, status) VALUES (?,?,?,?,?,?,?)",
                    username, JwtUtil.sha256(password), name, org, roleCode, scope, status);
        }
        auditService.log(id > 0 ? "更新系统用户" : "新建系统用户", username, "成功", roleCode);
        return listUsers().stream().filter(u -> username.equals(u.get("username"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除系统用户。
     * <p>
     * 内置管理员账号 {@code admin} 受保护不允许删除；其余用户直接物理删除。
     * 副作用：删除 {@code sys_user} 记录，并写入审计日志“删除系统用户”。
     * 异常：{@link BusinessException}——49002（内置管理员账号不允许删除）。
     *
     * @param id 用户 ID
     */
    public void deleteUser(long id) {
        List<String> names = jdbc.queryForList("SELECT username FROM sys_user WHERE id = ?", String.class, id);
        // 保护内置 admin 账号
        if (!names.isEmpty() && "admin".equals(names.get(0))) {
            throw new BusinessException(49002, "内置管理员账号不允许删除");
        }
        jdbc.update("DELETE FROM sys_user WHERE id = ?", id);
        auditService.log("删除系统用户", String.valueOf(id), "成功", "");
    }

    /**
     * 重置指定用户的密码。
     * <p>
     * 新密码少于 12 个字符时拒绝重置，保留原密码。
     * 副作用：更新 {@code sys_user}，写入审计日志“重置用户密码”（记录操作人用户名）。
     *
     * @param id   用户 ID
     * @param body 请求体，必须包含非空的 {@code password} 新密码
     * @return 包含 {@code id} 与 {@code reset=true} 的结果 Map
     */
    public Map<String, Object> resetPassword(long id, Map<String, Object> body) {
        String password = JsonUtil.str(body, "password");
        validateNewPassword(password);
        jdbc.update("UPDATE sys_user SET password_hash = ? WHERE id = ?", JwtUtil.sha256(password), id);
        auditService.log("重置用户密码", String.valueOf(id), "成功", "操作人 " + ContextUtil.username());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("reset", true);
        return result;
    }

    // ==================== 角色 ====================

    /**
     * 查询系统角色列表。
     * <p>
     * 读取 {@code sys_role} 全量记录并按 id 升序返回，字段映射为：id、code、name、menus、
     * dataScope（来自 data_scope）、level（来自 scope_level）、desc（来自 description）。
     * 只读操作，无副作用。
     *
     * @return 角色列表
     */
    public List<Map<String, Object>> listRoles() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM sys_role ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("code", r.get("code"));
            m.put("name", r.get("name"));
            m.put("menus", r.get("menus"));
            m.put("dataScope", r.get("data_scope"));
            m.put("level", r.get("scope_level"));
            m.put("desc", r.get("description"));
            result.add(m);
        }
        return result;
    }

    /**
     * 新建或更新系统角色。
     * <p>
     * 校验角色编码与名称非空；id 大于 0 时更新 {@code sys_role}，否则新增记录。
     * 副作用：写入/更新 {@code sys_role}，并记录审计日志“新建角色”或“更新角色”。
     * 异常：{@link BusinessException}——49010（角色编码或名称为空）。
     *
     * @param id   角色 ID；大于 0 表示更新，否则为新建
     * @param body 角色信息体：code、name、menus、dataScope、level、desc
     * @return 按角色编码从列表中回查的角色视图；未查到返回空 Map
     */
    public Map<String, Object> saveRole(long id, Map<String, Object> body) {
        String code = JsonUtil.str(body, "code");
        String name = JsonUtil.str(body, "name");
        if (code.isEmpty() || name.isEmpty()) {
            throw new BusinessException(49010, "角色编码与名称不能为空");
        }
        String menus = JsonUtil.str(body, "menus");
        String dataScope = JsonUtil.str(body, "dataScope");
        String level = JsonUtil.str(body, "level");
        String desc = JsonUtil.str(body, "desc");
        if (id > 0) {
            jdbc.update("UPDATE sys_role SET code=?, name=?, menus=?, data_scope=?, scope_level=?, description=? WHERE id=?",
                    code, name, menus, dataScope, level, desc, id);
        } else {
            jdbc.update("INSERT INTO sys_role (code, name, menus, data_scope, scope_level, description) VALUES (?,?,?,?,?,?)",
                    code, name, menus, dataScope, level, desc);
        }
        auditService.log(id > 0 ? "更新角色" : "新建角色", name, "成功", "");
        return listRoles().stream().filter(r -> code.equals(r.get("code"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除系统角色。
     * <p>
     * 先检查该角色编码是否仍被 {@code sys_user.role_code} 引用；若仍有用户绑定该角色则禁止删除。
     * 副作用：删除 {@code sys_role} 记录，并写入审计日志“删除角色”。
     * 异常：{@link BusinessException}——49011（角色下仍有用户，无法删除）。
     *
     * @param id 角色 ID
     */
    public void deleteRole(long id) {
        List<String> codes = jdbc.queryForList("SELECT code FROM sys_role WHERE id = ?", String.class, id);
        if (!codes.isEmpty()) {
            // 校验角色是否仍被用户引用
            Integer users = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE role_code = ?", Integer.class, codes.get(0));
            if (users != null && users > 0) {
                throw new BusinessException(49011, "角色下仍有 " + users + " 个用户，无法删除");
            }
        }
        jdbc.update("DELETE FROM sys_role WHERE id = ?", id);
        auditService.log("删除角色", String.valueOf(id), "成功", "");
    }

    // ==================== 参数 ====================

    /**
     * 查询系统参数列表。
     * <p>
     * 读取 {@code sys_param} 全量记录，按 id 升序返回，字段别名为 paramKey、paramValue、description、updatedAt
     * （updatedAt 格式化为 yyyy-MM-dd HH:mm:ss）。只读操作，无副作用。
     *
     * @return 系统参数列表
     */
    public List<Map<String, Object>> listParams() {
        return jdbc.queryForList(
                "SELECT id, param_key AS paramKey, param_value AS paramValue, description, " +
                        "DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') AS updatedAt FROM sys_param ORDER BY id");
    }

    /**
     * 新建或更新系统参数。
     * <p>
     * 校验参数键非空。id 大于 0 时按主键更新；id 为 0 时先按 {@code param_key} 查询是否已存在，
     * 存在则改为更新其值/描述（幂等 upsert），不存在则插入新记录。
     * 副作用：写入/更新 {@code sys_param}，并写入审计日志“更新系统参数”（参数值超过 80 字符会截断）。
     * 异常：{@link BusinessException}——49020（参数键为空）。
     *
     * @param id   参数记录 ID；大于 0 表示更新，否则按参数键 upsert
     * @param body 参数信息体：paramKey/key、paramValue/value、description/desc
     * @return 按参数键回查的参数视图；未查到返回空 Map
     */
    public Map<String, Object> saveParam(long id, Map<String, Object> body) {
        String key = JsonUtil.str(body, "paramKey", JsonUtil.str(body, "key"));
        if (key.isEmpty()) {
            throw new BusinessException(49020, "参数键不能为空");
        }
        String value = JsonUtil.str(body, "paramValue", JsonUtil.str(body, "value"));
        String desc = JsonUtil.str(body, "description", JsonUtil.str(body, "desc", ""));
        if (id > 0) {
            jdbc.update("UPDATE sys_param SET param_key=?, param_value=?, description=? WHERE id=?", key, value, desc, id);
        } else {
            // 未指定 id：按参数键判断是否已存在，存在则更新，不存在则插入
            Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM sys_param WHERE param_key = ?", Integer.class, key);
            if (exists != null && exists > 0) {
                jdbc.update("UPDATE sys_param SET param_value=?, description=? WHERE param_key=?", value, desc, key);
            } else {
                jdbc.update("INSERT INTO sys_param (param_key, param_value, description) VALUES (?,?,?)", key, value, desc);
            }
        }
        auditService.log("更新系统参数", key, "成功", value.length() > 80 ? value.substring(0, 80) : value);
        return listParams().stream().filter(p -> key.equals(p.get("paramKey"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除系统参数。
     * <p>
     * 按主键删除 {@code sys_param} 记录，并写入审计日志“删除系统参数”。
     *
     * @param id 参数记录 ID
     */
    public void deleteParam(long id) {
        jdbc.update("DELETE FROM sys_param WHERE id = ?", id);
        auditService.log("删除系统参数", String.valueOf(id), "成功", "");
    }
}
