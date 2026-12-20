package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.service.OverviewService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 平台总览接口控制器。
 *
 * <p>职责：提供平台首页/总览页所需的汇总统计数据查询接口。</p>
 *
 * <p>主要依赖：{@link OverviewService}。</p>
 *
 * <p>接口路径前缀：{@code /api/overview}，实际接口为 {@code GET /api/overview}；需要登录鉴权。</p>
 */
@RestController
@RequestMapping("/api/overview")
public class OverviewController {

    /** 总览统计业务服务。 */
    private final OverviewService overviewService;

    /**
     * 构造器注入总览服务。
     *
     * @param overviewService 总览统计业务服务
     */
    public OverviewController(OverviewService overviewService) {
        this.overviewService = overviewService;
    }

    /**
     * 获取平台总览统计数据。
     *
     * <p>接口：{@code GET /api/overview}。</p>
     *
     * @return 总览统计数据的统一成功响应
     */
    @GetMapping
    public ApiResponse<Map<String, Object>> overview() {
        return ApiResponse.ok(overviewService.overview());
    }
}
