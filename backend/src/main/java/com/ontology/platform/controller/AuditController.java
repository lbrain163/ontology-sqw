package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.service.AuditService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审计日志查询接口控制器。
 *
 * <p>职责：提供操作审计日志的列表查询、统计与趋势查询接口。</p>
 *
 * <p>主要依赖：{@link AuditService}。</p>
 *
 * <p>接口路径前缀：{@code /api/audit}；所有接口均为 GET 查询（不需要登录鉴权以外的前置条件，
 * 但会被 {@code AuthFilter} 要求携带访问令牌，且不会被 {@code AuditInterceptor} 记录为写操作）。</p>
 */
@RestController
@RequestMapping("/api/audit")
public class AuditController {

    /** 审计业务服务。 */
    private final AuditService auditService;

    /**
     * 构造器注入审计服务。
     *
     * @param auditService 审计业务服务
     */
    public AuditController(AuditService auditService) {
        this.auditService = auditService;
    }

    /**
     * 分页/条件查询审计日志列表。
     *
     * <p>接口：{@code GET /api/audit/logs}。</p>
     *
     * @param keyword 关键字过滤条件（可选）
     * @param result  操作结果过滤条件（可选，如“成功/失败”）
     * @param limit   返回条数上限，默认 100
     * @return 审计日志列表的统一成功响应
     */
    @GetMapping("/logs")
    public ApiResponse<Object> logs(@RequestParam(required = false) String keyword,
                                    @RequestParam(required = false) String result,
                                    @RequestParam(required = false, defaultValue = "100") int limit) {
        return ApiResponse.ok(auditService.list(keyword, result, limit));
    }

    /**
     * 获取审计日志统计信息。
     *
     * <p>接口：{@code GET /api/audit/stats}。</p>
     *
     * @return 审计统计数据的统一成功响应
     */
    @GetMapping("/stats")
    public ApiResponse<Object> stats() {
        return ApiResponse.ok(auditService.stats());
    }

    /**
     * 获取审计日志趋势数据。
     *
     * <p>接口：{@code GET /api/audit/trend}。</p>
     *
     * @param days 统计天数，默认 7 天
     * @return 趋势数据的统一成功响应
     */
    @GetMapping("/trend")
    public ApiResponse<Object> trend(@RequestParam(required = false, defaultValue = "7") int days) {
        return ApiResponse.ok(auditService.trend(days));
    }
}
