package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.service.OpenApiKeyService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 对外开放 API Key 管理接口（需登录鉴权）。
 *
 * <p>接口清单：</p>
 * <ul>
 *   <li>{@code GET /api/open/keys} 查询当前租户的密钥列表（可筛选绑定目标）；</li>
 *   <li>{@code POST /api/open/keys} 创建密钥（响应中的 {@code key} 明文仅返回一次）；</li>
 *   <li>{@code POST /api/open/keys/{id}/toggle} 启停密钥；</li>
 *   <li>{@code DELETE /api/open/keys/{id}} 吊销（删除）密钥。</li>
 * </ul>
 *
 * <p>鉴权：走平台 JWT 登录态（AuthFilter），写操作仅系统管理员 / 本体工程师可执行（由服务层校验）。</p>
 */
@RestController
@RequestMapping("/api/open/keys")
public class OpenKeyController {

    /** 密钥管理服务。 */
    private final OpenApiKeyService openApiKeyService;

    /**
     * 构造器注入。
     *
     * @param openApiKeyService 密钥管理服务
     */
    public OpenKeyController(OpenApiKeyService openApiKeyService) {
        this.openApiKeyService = openApiKeyService;
    }

    @GetMapping("/energy/status")
    public ApiResponse<Map<String, Boolean>> energyStatus() {
        return ApiResponse.ok(Map.of("enabled", openApiKeyService.energyKeyEnabled()));
    }

    /**
     * 查询 API Key 列表（脱敏视图）。
     *
     * @param targetType 绑定目标类型过滤（agent/app/workflow），可选
     * @param targetId   绑定目标 ID 过滤，可选
     * @return 密钥视图列表
     */
    @GetMapping
    public ApiResponse<Object> list(@RequestParam(required = false) String targetType,
                                    @RequestParam(required = false) Long targetId) {
        return ApiResponse.ok(openApiKeyService.list(targetType, targetId));
    }

    /**
     * 创建 API Key；返回体中 {@code key} 字段为一次性明文，调用方需妥善保存。
     *
     * @param body 请求体（name、targetType、targetId、targetKey、expiresInDays）
     * @return 新建密钥视图（含一次性明文）
     */
    @PostMapping
    public ApiResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(openApiKeyService.create(body));
    }

    /**
     * 启停指定 API Key。
     *
     * @param id 密钥 ID
     * @return 切换后的脱敏视图
     */
    @PostMapping("/{id}/toggle")
    public ApiResponse<Map<String, Object>> toggle(@PathVariable long id) {
        return ApiResponse.ok(openApiKeyService.toggle(id));
    }

    /**
     * 吊销指定 API Key（物理删除，立即失效）。
     *
     * @param id 密钥 ID
     * @return 空数据的统一成功响应
     */
    @DeleteMapping("/{id}")
    public ApiResponse<Object> revoke(@PathVariable long id) {
        openApiKeyService.revoke(id);
        return ApiResponse.ok(null);
    }
}
