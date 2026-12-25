package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.common.SseUtil;
import com.ontology.platform.service.AgentService;
import com.ontology.platform.service.WorkflowService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.util.Map;

/**
 * 工作流接口控制器。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>工作流定义（defs）的增删查、校验、发布与版本查询。</li>
 *   <li>工作流运行（runs）记录与节点执行详情查询，以及流式执行（SSE）与审批恢复（SSE）。</li>
 *   <li>审批列表查询、统计信息查询。</li>
 *   <li>手动触发定义、事件触发、以及供智能体调用的工单创建工具接口。</li>
 * </ul>
 *
 * <p>主要依赖：{@link WorkflowService}（工作流核心业务）、{@link AgentService}（工单创建工具）。</p>
 *
 * <p>接口路径前缀：{@code /api/workflow}；其中 {@code POST /api/workflow/tools/workorder}
 * 在 {@code AuthFilter} 中被列为内部放行接口（供 ai-service 调用）。</p>
 *
 * <p>SSE 与审计：{@code POST /api/workflow/run} 属于流式接口，{@code AuditInterceptor} 会跳过自动审计，
 * 由业务服务显式记录审计日志；{@code POST /api/workflow/approvals/{id}/resume} 同样返回 SSE 流。</p>
 */
@RestController
@RequestMapping("/api/workflow")
public class WorkflowController {

    /** 日志记录器，用于记录流式执行中的未预期异常。 */
    private static final Logger log = LoggerFactory.getLogger(WorkflowController.class);
    /** 工作流业务服务。 */
    private final WorkflowService workflowService;
    /** 智能体业务服务，用于工单创建工具接口。 */
    private final AgentService agentService;

    /**
     * 构造器注入工作流服务与智能体服务。
     *
     * @param workflowService 工作流业务服务
     * @param agentService    智能体业务服务
     */
    public WorkflowController(WorkflowService workflowService, AgentService agentService) {
        this.workflowService = workflowService;
        this.agentService = agentService;
    }

    /**
     * 查询工作流定义列表。
     *
     * <p>接口：{@code GET /api/workflow/defs}。</p>
     *
     * @return 定义列表的统一成功响应
     */
    @GetMapping("/defs")
    public ApiResponse<Object> listDefs() {
        return ApiResponse.ok(workflowService.listDefs());
    }

    /** 仅列出可供业务智能体引用的已发布快照。 */
    @GetMapping("/published")
    public ApiResponse<Object> publishedOptions() {
        return ApiResponse.ok(workflowService.publishedOptions());
    }

    /**
     * 保存工作流定义（新建或更新）。
     *
     * <p>接口：{@code POST /api/workflow/defs}。</p>
     *
     * @param body 工作流定义请求体
     * @return 保存后定义数据的统一成功响应
     */
    @PostMapping("/defs")
    public ApiResponse<Map<String, Object>> saveDef(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(workflowService.saveDef(body));
    }

    /**
     * 查询工作流定义详情。
     *
     * <p>接口：{@code GET /api/workflow/defs/{id}}。</p>
     *
     * @param id 工作流定义 ID
     * @return 定义详情的统一成功响应
     */
    @GetMapping("/defs/{id}")
    public ApiResponse<Map<String, Object>> getDef(@PathVariable long id) {
        return ApiResponse.ok(workflowService.getDef(id));
    }

    /**
     * 删除工作流定义。
     *
     * <p>接口：{@code DELETE /api/workflow/defs/{id}}。</p>
     *
     * @param id 工作流定义 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/defs/{id}")
    public ApiResponse<Void> deleteDef(@PathVariable long id) {
        workflowService.deleteDef(id);
        return ApiResponse.ok();
    }

    /**
     * 校验工作流定义图结构。
     *
     * <p>接口：{@code POST /api/workflow/validate}；优先取请求体中的 {@code definition} 对象作为定义，
     * 若其为空 Map（或不存在）则直接使用整个请求体。</p>
     *
     * @param body 校验请求体（可包含 definition 字段，或直接就是定义内容）
     * @return 校验结果的统一成功响应
     */
    @PostMapping("/validate")
    public ApiResponse<Map<String, Object>> validate(@RequestBody Map<String, Object> body) {
        // 优先使用 body.definition，若不存在或为空则回退为整个 body
        Map<String, Object> definition = JsonUtil.asMap(body.get("definition"));
        if (definition.isEmpty()) {
            definition = body;
        }
        return ApiResponse.ok(workflowService.validateGraph(definition));
    }

    /**
     * 发布工作流定义。
     *
     * <p>接口：{@code POST /api/workflow/defs/{id}/publish}；请求体可选，为空时传入空 Map。</p>
     *
     * @param id   工作流定义 ID
     * @param body 发布请求体（可选）
     * @return 发布结果的统一成功响应
     */
    @PostMapping("/defs/{id}/publish")
    public ApiResponse<Map<String, Object>> publish(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(workflowService.publishDef(id, body == null ? new java.util.LinkedHashMap<>() : body));
    }

    /**
     * 查询工作流定义的版本列表。
     *
     * <p>接口：{@code GET /api/workflow/defs/{id}/versions}。</p>
     *
     * @param id 工作流定义 ID
     * @return 版本列表的统一成功响应
     */
    @GetMapping("/defs/{id}/versions")
    public ApiResponse<Object> versions(@PathVariable long id) {
        return ApiResponse.ok(workflowService.versions(id));
    }

    /**
     * 查询工作流运行记录列表。
     *
     * <p>接口：{@code GET /api/workflow/runs}。</p>
     *
     * @param defId 按工作流定义 ID 过滤（可选）
     * @param limit 返回条数上限，默认 50
     * @return 运行记录列表的统一成功响应
     */
    @GetMapping("/runs")
    public ApiResponse<Object> runs(@RequestParam(required = false) Long defId,
                                    @RequestParam(required = false, defaultValue = "50") int limit) {
        return ApiResponse.ok(workflowService.listRuns(defId, limit));
    }

    /**
     * 查询单次运行详情。
     *
     * <p>接口：{@code GET /api/workflow/runs/{id}}。</p>
     *
     * @param id 运行记录 ID
     * @return 运行详情的统一成功响应
     */
    @GetMapping("/runs/{id}")
    public ApiResponse<Map<String, Object>> runDetail(@PathVariable long id) {
        return ApiResponse.ok(workflowService.runDetail(id));
    }

    /**
     * 查询单次运行的节点执行记录。
     *
     * <p>接口：{@code GET /api/workflow/runs/{id}/nodes}。</p>
     *
     * @param id 运行记录 ID
     * @return 节点执行记录列表的统一成功响应
     */
    @GetMapping("/runs/{id}/nodes")
    public ApiResponse<Object> runNodes(@PathVariable long id) {
        return ApiResponse.ok(workflowService.nodeRuns(id));
    }

    /**
     * 流式执行工作流（SSE）。
     *
     * <p>接口：{@code POST /api/workflow/run}。将 {@link WorkflowService#runStream} 的流式输出
     * 通过 {@link SseUtil#response} 返回；流内业务异常转为 {@code error} 事件，
     * 其它异常记录日志后以错误码 50000 写回。</p>
     *
     * @param body 工作流执行请求体（如定义 ID、输入参数等）
     * @return SSE 流式响应实体
     */
    @PostMapping("/run")
    public ResponseEntity<StreamingResponseBody> run(@RequestBody Map<String, Object> body) {
        StreamingResponseBody stream = out -> {
            try {
                workflowService.runStream(body, out);
            } catch (BusinessException e) {
                // 业务异常转换为 SSE error 事件
                SseUtil.writeError(out, e.getCode(), e.getMessage());
            } catch (Exception e) {
                log.error("workflow run failed", e);
                SseUtil.writeError(out, 50000, "工作流执行失败：" + e.getMessage());
            }
        };
        return SseUtil.response(stream);
    }

    /**
     * 预览指定 LLM 节点最终发给模型的输入（不调用大模型）。
     *
     * <p>接口：{@code POST /api/workflow/preview}。</p>
     *
     * @param body 预览请求体：definition/graph 或 defId、nodeId、inputs
     * @return 包含 system、user、messages、model、modelSource、contextSources、contextCounts 等字段的预览结果
     */
    @PostMapping("/preview")
    public ApiResponse<Map<String, Object>> preview(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(workflowService.previewPrompt(body));
    }

    /**
     * 查询审批列表。
     *
     * <p>接口：{@code GET /api/workflow/approvals}。</p>
     *
     * @param status 按审批状态过滤（可选）
     * @return 审批列表的统一成功响应
     */
    @GetMapping("/approvals")
    public ApiResponse<Object> approvals(@RequestParam(required = false) String status) {
        return ApiResponse.ok(workflowService.listApprovals(status));
    }

    /**
     * 恢复被审批暂停的工作流（SSE）。
     *
     * <p>接口：{@code POST /api/workflow/approvals/{id}/resume}；请求体可选，为空时传入空 Map。
     * 将 {@link WorkflowService#resumeApproval} 的流式输出通过 {@link SseUtil#response} 返回；
     * 流内业务异常转为 {@code error} 事件，其它异常记录日志后以错误码 50000 写回。</p>
     *
     * @param id   审批记录 ID
     * @param body 恢复请求体（如审批意见、补充参数，可为 null）
     * @return SSE 流式响应实体
     */
    @PostMapping("/approvals/{id}/resume")
    public ResponseEntity<StreamingResponseBody> resume(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> payload = body == null ? new java.util.LinkedHashMap<>() : body;
        StreamingResponseBody stream = out -> {
            try {
                workflowService.resumeApproval(id, payload, out);
            } catch (BusinessException e) {
                // 业务异常转换为 SSE error 事件
                SseUtil.writeError(out, e.getCode(), e.getMessage());
            } catch (Exception e) {
                log.error("workflow resume failed", e);
                SseUtil.writeError(out, 50000, "恢复工作流执行失败：" + e.getMessage());
            }
        };
        return SseUtil.response(stream);
    }

    /**
     * 获取工作流统计信息。
     *
     * <p>接口：{@code GET /api/workflow/stats}。</p>
     *
     * @return 统计数据的统一成功响应
     */
    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> stats() {
        return ApiResponse.ok(workflowService.stats());
    }

    /**
     * 手动触发指定工作流定义。
     *
     * <p>接口：{@code POST /api/workflow/defs/{id}/trigger}；请求体可选。
     * 若请求体包含 Map 类型的 {@code inputs} 字段则取其作为输入参数，否则整个请求体作为输入；
     * 触发类型取 {@code triggerType}，默认“手动触发”。触发后返回已受理标识。</p>
     *
     * @param id   工作流定义 ID
     * @param body 触发请求体（可选）
     * @return 包含 accepted=true 与 defId 的统一成功响应
     */
    @PostMapping("/defs/{id}/trigger")
    public ApiResponse<Map<String, Object>> triggerDef(@PathVariable long id,
                                                       @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> payload = body == null ? new java.util.LinkedHashMap<>() : body;
        // inputs 字段为 Map 时取其内容，否则使用整个请求体作为输入
        Map<String, Object> inputs = payload.get("inputs") instanceof Map<?, ?>
                ? JsonUtil.asMap(payload.get("inputs")) : payload;
        workflowService.triggerDef(id, inputs, JsonUtil.str(payload, "triggerType", "手动触发"));
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("accepted", true);
        result.put("defId", id);
        return ApiResponse.ok(result);
    }

    /**
     * 按事件键触发工作流。
     *
     * <p>接口：{@code POST /api/workflow/events/{eventKey}}；请求体可选。
     * 输入参数解析规则同 {@link #triggerDef}：优先取 Map 类型的 {@code inputs} 字段，否则使用整个请求体。
     * 返回实际触发的数量。</p>
     *
     * @param eventKey 事件键
     * @param body     触发请求体（可选）
     * @return 包含 eventKey 与 triggered 数量的统一成功响应
     */
    @PostMapping("/events/{eventKey}")
    public ApiResponse<Map<String, Object>> triggerEvent(@PathVariable String eventKey,
                                                         @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> payload = body == null ? new java.util.LinkedHashMap<>() : body;
        // inputs 字段为 Map 时取其内容，否则使用整个请求体作为输入
        Map<String, Object> inputs = payload.get("inputs") instanceof Map<?, ?>
                ? JsonUtil.asMap(payload.get("inputs")) : payload;
        int triggered = workflowService.triggerEvent(eventKey, inputs);
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("eventKey", eventKey);
        result.put("triggered", triggered);
        return ApiResponse.ok(result);
    }

    /**
     * 工单创建工具接口（供智能体调用）。
     *
     * <p>接口：{@code POST /api/workflow/tools/workorder}；该路径在 {@code AuthFilter} 中作为内部接口放行。
     * 委托 {@link AgentService#createWorkOrder(Map)} 创建工单。</p>
     *
     * @param body 工单信息请求体
     * @return 创建结果的统一成功响应
     */
    @PostMapping("/tools/workorder")
    public ApiResponse<Map<String, Object>> createWorkOrder(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(agentService.createWorkOrder(body));
    }
}
