package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.service.QualityService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 数据质量接口控制器。
 *
 * <p>职责：管理质量规则（Rule）、查询与处理质量问题（Issue）、触发质量检查以及查询质量统计。</p>
 *
 * <p>主要依赖：{@link QualityService}。</p>
 *
 * <p>接口路径前缀：{@code /api/quality}；均需登录鉴权。</p>
 */
@RestController
@RequestMapping("/api/quality")
public class QualityController {

    /** 质量业务服务。 */
    private final QualityService service;

    /**
     * 构造器注入质量服务。
     *
     * @param service 质量业务服务
     */
    public QualityController(QualityService service) {
        this.service = service;
    }

    /**
     * 查询质量规则列表。
     *
     * <p>接口：{@code GET /api/quality/rules}。</p>
     *
     * @return 规则列表的统一成功响应
     */
    @GetMapping("/rules")
    public ApiResponse<Object> rules() {
        return ApiResponse.ok(service.listRules());
    }

    /**
     * 新建质量规则。
     *
     * <p>接口：{@code POST /api/quality/rules}；id=0 表示新增。</p>
     *
     * @param body 规则配置请求体
     * @return 保存后规则数据的统一成功响应
     */
    @PostMapping("/rules")
    public ApiResponse<Map<String, Object>> createRule(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveRule(0, body));
    }

    /**
     * 更新质量规则。
     *
     * <p>接口：{@code PUT /api/quality/rules/{id}}。</p>
     *
     * @param id   规则 ID
     * @param body 规则配置请求体
     * @return 更新后规则数据的统一成功响应
     */
    @PutMapping("/rules/{id}")
    public ApiResponse<Map<String, Object>> updateRule(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveRule(id, body));
    }

    /**
     * 删除质量规则。
     *
     * <p>接口：{@code DELETE /api/quality/rules/{id}}。</p>
     *
     * @param id 规则 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/rules/{id}")
    public ApiResponse<Void> deleteRule(@PathVariable long id) {
        service.deleteRule(id);
        return ApiResponse.ok();
    }

    /**
     * 切换质量规则启用/禁用状态。
     *
     * <p>接口：{@code POST /api/quality/rules/{id}/toggle}。</p>
     *
     * @param id 规则 ID
     * @return 切换后规则数据的统一成功响应
     */
    @PostMapping("/rules/{id}/toggle")
    public ApiResponse<Map<String, Object>> toggleRule(@PathVariable long id) {
        return ApiResponse.ok(service.toggleRule(id));
    }

    /**
     * 查询质量问题列表。
     *
     * <p>接口：{@code GET /api/quality/issues}，可按状态过滤。</p>
     *
     * @param status 问题状态过滤条件（可选）
     * @return 问题列表的统一成功响应
     */
    @GetMapping("/issues")
    public ApiResponse<Object> issues(@RequestParam(required = false) String status) {
        return ApiResponse.ok(service.listIssues(status));
    }

    /**
     * 更新质量问题（如处理状态、处理说明）。
     *
     * <p>接口：{@code PUT /api/quality/issues/{id}}。</p>
     *
     * @param id   问题 ID
     * @param body 问题更新请求体
     * @return 更新后问题数据的统一成功响应
     */
    @PutMapping("/issues/{id}")
    public ApiResponse<Map<String, Object>> updateIssue(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.updateIssue(id, body));
    }

    /**
     * 触发质量检查。
     *
     * <p>接口：{@code POST /api/quality/run}；执行全部启用的质量规则并生成问题记录。</p>
     *
     * @return 检查执行结果的统一成功响应
     */
    @PostMapping("/run")
    public ApiResponse<Map<String, Object>> run() {
        return ApiResponse.ok(service.runChecks());
    }

    /**
     * 获取质量统计信息。
     *
     * <p>接口：{@code GET /api/quality/stats}。</p>
     *
     * @return 统计数据的统一成功响应
     */
    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> stats() {
        return ApiResponse.ok(service.stats());
    }
}
