package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.service.SystemService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 系统管理接口控制器。
 *
 * <p>职责：管理系统用户（User）、角色（Role）与系统参数（Param）的增删改查，以及用户密码重置。</p>
 *
 * <p>主要依赖：{@link SystemService}。</p>
 *
 * <p>接口路径前缀：{@code /api/system}；均需登录鉴权。</p>
 */
@RestController
@RequestMapping("/api/system")
public class SystemController {

    /** 系统管理业务服务。 */
    private final SystemService service;

    /**
     * 构造器注入系统管理服务。
     *
     * @param service 系统管理业务服务
     */
    public SystemController(SystemService service) {
        this.service = service;
    }

    /**
     * 查询用户列表。
     *
     * <p>接口：{@code GET /api/system/users}。</p>
     *
     * @return 用户列表的统一成功响应
     */
    @GetMapping("/users")
    public ApiResponse<Object> users() {
        return ApiResponse.ok(service.listUsers());
    }

    /**
     * 新建用户。
     *
     * <p>接口：{@code POST /api/system/users}；id=0 表示新增。</p>
     *
     * @param body 用户信息请求体
     * @return 保存后用户数据的统一成功响应
     */
    @PostMapping("/users")
    public ApiResponse<Map<String, Object>> createUser(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveUser(0, body));
    }

    /**
     * 更新用户。
     *
     * <p>接口：{@code PUT /api/system/users/{id}}。</p>
     *
     * @param id   用户 ID
     * @param body 用户信息请求体
     * @return 更新后用户数据的统一成功响应
     */
    @PutMapping("/users/{id}")
    public ApiResponse<Map<String, Object>> updateUser(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveUser(id, body));
    }

    /**
     * 删除用户。
     *
     * <p>接口：{@code DELETE /api/system/users/{id}}。</p>
     *
     * @param id 用户 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/users/{id}")
    public ApiResponse<Void> deleteUser(@PathVariable long id) {
        service.deleteUser(id);
        return ApiResponse.ok();
    }

    /**
     * 重置用户密码。
     *
     * <p>接口：{@code POST /api/system/users/{id}/reset-password}；请求体可选，为 null 时传入空 Map。</p>
     *
     * @param id   用户 ID
     * @param body 重置请求体（如新密码，可为 null）
     * @return 重置结果的统一成功响应
     */
    @PostMapping("/users/{id}/reset-password")
    public ApiResponse<Map<String, Object>> resetPassword(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(service.resetPassword(id, body == null ? new java.util.LinkedHashMap<>() : body));
    }

    /**
     * 查询角色列表。
     *
     * <p>接口：{@code GET /api/system/roles}。</p>
     *
     * @return 角色列表的统一成功响应
     */
    @GetMapping("/roles")
    public ApiResponse<Object> roles() {
        return ApiResponse.ok(service.listRoles());
    }

    /**
     * 新建角色。
     *
     * <p>接口：{@code POST /api/system/roles}；id=0 表示新增。</p>
     *
     * @param body 角色信息请求体
     * @return 保存后角色数据的统一成功响应
     */
    @PostMapping("/roles")
    public ApiResponse<Map<String, Object>> createRole(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveRole(0, body));
    }

    /**
     * 更新角色。
     *
     * <p>接口：{@code PUT /api/system/roles/{id}}。</p>
     *
     * @param id   角色 ID
     * @param body 角色信息请求体
     * @return 更新后角色数据的统一成功响应
     */
    @PutMapping("/roles/{id}")
    public ApiResponse<Map<String, Object>> updateRole(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveRole(id, body));
    }

    /**
     * 删除角色。
     *
     * <p>接口：{@code DELETE /api/system/roles/{id}}。</p>
     *
     * @param id 角色 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/roles/{id}")
    public ApiResponse<Void> deleteRole(@PathVariable long id) {
        service.deleteRole(id);
        return ApiResponse.ok();
    }

    /**
     * 查询系统参数列表。
     *
     * <p>接口：{@code GET /api/system/params}。</p>
     *
     * @return 参数列表的统一成功响应
     */
    @GetMapping("/params")
    public ApiResponse<Object> params() {
        return ApiResponse.ok(service.listParams());
    }

    /**
     * 新建系统参数。
     *
     * <p>接口：{@code POST /api/system/params}；id=0 表示新增。</p>
     *
     * @param body 参数信息请求体
     * @return 保存后参数数据的统一成功响应
     */
    @PostMapping("/params")
    public ApiResponse<Map<String, Object>> createParam(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveParam(0, body));
    }

    /**
     * 更新系统参数。
     *
     * <p>接口：{@code PUT /api/system/params/{id}}。</p>
     *
     * @param id   参数 ID
     * @param body 参数信息请求体
     * @return 更新后参数数据的统一成功响应
     */
    @PutMapping("/params/{id}")
    public ApiResponse<Map<String, Object>> updateParam(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveParam(id, body));
    }

    /**
     * 删除系统参数。
     *
     * <p>接口：{@code DELETE /api/system/params/{id}}。</p>
     *
     * @param id 参数 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/params/{id}")
    public ApiResponse<Void> deleteParam(@PathVariable long id) {
        service.deleteParam(id);
        return ApiResponse.ok();
    }
}
