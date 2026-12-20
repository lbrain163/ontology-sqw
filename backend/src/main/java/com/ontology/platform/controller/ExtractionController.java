package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.service.ExtractionService;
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
 * 知识抽取接口控制器。
 *
 * <p>职责：管理抽取任务（Task），查询抽取日志与候选抽取结果（Candidate），
 * 对候选结果进行人工审核（Review），以及查询抽取统计信息。</p>
 *
 * <p>主要依赖：{@link ExtractionService}。</p>
 *
 * <p>接口路径前缀：{@code /api/extract}；均需登录鉴权。</p>
 */
@RestController
@RequestMapping("/api/extract")
public class ExtractionController {

    /** 抽取业务服务。 */
    private final ExtractionService service;

    /**
     * 构造器注入抽取服务。
     *
     * @param service 抽取业务服务
     */
    public ExtractionController(ExtractionService service) {
        this.service = service;
    }

    /**
     * 查询抽取任务列表。
     *
     * <p>接口：{@code GET /api/extract/tasks}。</p>
     *
     * @return 任务列表的统一成功响应
     */
    @GetMapping("/tasks")
    public ApiResponse<Object> listTasks() {
        return ApiResponse.ok(service.listTasks());
    }

    /**
     * 新建抽取任务。
     *
     * <p>接口：{@code POST /api/extract/tasks}；id=0 表示新增。</p>
     *
     * @param body 任务配置请求体
     * @return 保存后任务数据的统一成功响应
     */
    @PostMapping("/tasks")
    public ApiResponse<Map<String, Object>> createTask(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveTask(0, body));
    }

    /**
     * 更新抽取任务。
     *
     * <p>接口：{@code PUT /api/extract/tasks/{id}}。</p>
     *
     * @param id   任务 ID
     * @param body 任务配置请求体
     * @return 更新后任务数据的统一成功响应
     */
    @PutMapping("/tasks/{id}")
    public ApiResponse<Map<String, Object>> updateTask(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveTask(id, body));
    }

    /**
     * 删除抽取任务。
     *
     * <p>接口：{@code DELETE /api/extract/tasks/{id}}。</p>
     *
     * @param id 任务 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/tasks/{id}")
    public ApiResponse<Void> deleteTask(@PathVariable long id) {
        service.deleteTask(id);
        return ApiResponse.ok();
    }

    /**
     * 执行抽取任务。
     *
     * <p>接口：{@code POST /api/extract/tasks/{id}/run}。</p>
     *
     * @param id 任务 ID
     * @return 执行结果的统一成功响应
     */
    @PostMapping("/tasks/{id}/run")
    public ApiResponse<Map<String, Object>> runTask(@PathVariable long id) {
        return ApiResponse.ok(service.runTask(id));
    }

    /**
     * 查询抽取日志。
     *
     * <p>接口：{@code GET /api/extract/logs}，可按任务 ID 过滤。</p>
     *
     * @param taskId 任务 ID 过滤条件（可选）
     * @return 日志列表的统一成功响应
     */
    @GetMapping("/logs")
    public ApiResponse<Object> logs(@RequestParam(required = false) Long taskId) {
        return ApiResponse.ok(service.listLogs(taskId));
    }

    /**
     * 查询抽取候选结果列表。
     *
     * <p>接口：{@code GET /api/extract/candidates}，可按任务 ID 与审核状态过滤。</p>
     *
     * @param taskId 任务 ID 过滤条件（可选）
     * @param status 候选结果状态过滤条件（可选）
     * @return 候选结果列表的统一成功响应
     */
    @GetMapping("/candidates")
    public ApiResponse<Object> candidates(@RequestParam(required = false) Long taskId,
                                          @RequestParam(required = false) String status) {
        return ApiResponse.ok(service.listCandidates(taskId, status));
    }

    /**
     * 审核抽取候选结果。
     *
     * <p>接口：{@code POST /api/extract/candidates/{id}/review}；根据请求体执行通过/驳回等审核动作。</p>
     *
     * @param id   候选结果 ID
     * @param body 审核请求体
     * @return 审核结果的统一成功响应
     */
    @PostMapping("/candidates/{id}/review")
    public ApiResponse<Map<String, Object>> review(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.reviewCandidate(id, body));
    }

    /**
     * 获取抽取统计信息。
     *
     * <p>接口：{@code GET /api/extract/stats}。</p>
     *
     * @return 统计数据的统一成功响应
     */
    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> stats() {
        return ApiResponse.ok(service.stats());
    }
}
