package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.service.HealthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 健康检查接口控制器。
 *
 * <p>职责：提供平台及各依赖服务（如 Fuseki、MinIO、Tika、pgvector、AI 服务等）的健康状态查询接口。</p>
 *
 * <p>主要依赖：{@link HealthService}。</p>
 *
 * <p>接口路径前缀：{@code /api}，实际接口为 {@code GET /api/health}；该路径在 {@code AuthFilter} 中免鉴权放行。</p>
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    /** 健康检查业务服务。 */
    private final HealthService healthService;

    /**
     * 构造器注入健康检查服务。
     *
     * @param healthService 健康检查业务服务
     */
    public HealthController(HealthService healthService) {
        this.healthService = healthService;
    }

    /**
     * 平台健康检查接口。
     *
     * <p>接口：{@code GET /api/health}，免鉴权，通常用于前端或运维探测各依赖组件状态。</p>
     *
     * @return 各依赖组件健康状态数据的统一成功响应
     */
    @GetMapping("/health")
    public ApiResponse<Map<String, Object>> health() {
        return ApiResponse.ok(healthService.health());
    }
}
