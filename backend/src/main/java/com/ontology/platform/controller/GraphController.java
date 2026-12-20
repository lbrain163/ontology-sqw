package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.service.GraphService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * 知识图谱接口控制器。
 *
 * <p>职责：提供概念图谱、实例图谱查询，节点展开与新增、边新增、边定义查询、路径查找、
 * SPARQL 查询以及图谱统计等接口。</p>
 *
 * <p>主要依赖：{@link GraphService}、{@link ContextUtil}（获取当前租户）、{@link JsonUtil}（请求体取值）。</p>
 *
 * <p>接口路径前缀：{@code /api/graph}；除 {@code POST /api/graph/sparql} 在 {@code AuthFilter} 中被列为内部放行接口外，
 * 其余接口均需登录鉴权。</p>
 */
@RestController
@RequestMapping("/api/graph")
public class GraphController {

    /** 图谱业务服务。 */
    private final GraphService graphService;

    /**
     * 构造器注入图谱服务。
     *
     * @param graphService 图谱业务服务
     */
    public GraphController(GraphService graphService) {
        this.graphService = graphService;
    }

    /**
     * 解析请求体中的租户 ID。
     *
     * <p>优先取请求体中的 {@code tenantId} 字段，若不存在或为空白则回退为当前请求上下文中的租户
     * （{@link ContextUtil#tenantId()}）。</p>
     *
     * @param body 请求体，可为 null
     * @return 租户 ID
     */
    private String tenant(Map<String, Object> body) {
        if (body != null) {
            String t = JsonUtil.str(body, "tenantId");
            if (!t.isEmpty()) {
                return t;
            }
        }
        return ContextUtil.tenantId();
    }

    /**
     * 查询概念图谱。
     *
     * <p>接口：{@code GET /api/graph/concept}；使用当前请求上下文的租户 ID。</p>
     *
     * @return 概念图谱数据的统一成功响应
     */
    @GetMapping("/concept")
    public ApiResponse<Map<String, Object>> concept() {
        return ApiResponse.ok(graphService.conceptGraph(ContextUtil.tenantId()));
    }

    /**
     * 查询实例图谱。
     *
     * <p>接口：{@code GET /api/graph/instances}；{@code types} 为英文逗号分隔的类型编码列表，
     * 空白时不按类型过滤。</p>
     *
     * @param types 类型编码列表（逗号分隔，可选）
     * @param limit 返回节点数量上限，默认 300
     * @return 实例图谱数据的统一成功响应
     */
    @GetMapping("/instances")
    public ApiResponse<Map<String, Object>> instances(@RequestParam(required = false) String types,
                                                      @RequestParam(required = false, defaultValue = "300") int limit) {
        List<String> typeList = new ArrayList<>();
        // 将逗号分隔的 types 拆分为类型列表
        if (types != null && !types.isBlank()) {
            typeList.addAll(Arrays.asList(types.split(",")));
        }
        return ApiResponse.ok(graphService.instanceGraph(ContextUtil.tenantId(), typeList, limit));
    }

    /**
     * 展开图谱节点（查询某节点的邻接关系）。
     *
     * <p>接口：{@code POST /api/graph/expand}；节点标识优先取请求体 {@code nodeId} 字段，
     * 缺失时回退取 {@code id} 字段；租户由 {@link #tenant(Map)} 解析。</p>
     *
     * @param body 请求体（包含 nodeId 或 id、可选 tenantId）
     * @return 展开结果的统一成功响应
     */
    @PostMapping("/expand")
    public ApiResponse<Map<String, Object>> expand(@RequestBody Map<String, Object> body) {
        String nodeId = JsonUtil.str(body, "nodeId");
        if (nodeId.isEmpty()) {
            nodeId = JsonUtil.str(body, "id");
        }
        return ApiResponse.ok(graphService.expandNode(tenant(body), nodeId));
    }

    /**
     * 新增图谱节点。
     *
     * <p>接口：{@code POST /api/graph/nodes}。</p>
     *
     * @param body 节点信息请求体
     * @return 新增结果的统一成功响应
     */
    @PostMapping("/nodes")
    public ApiResponse<Map<String, Object>> addNode(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(graphService.addNode(tenant(body), body));
    }

    /**
     * 新增图谱边（关系）。
     *
     * <p>接口：{@code POST /api/graph/edges}。</p>
     *
     * @param body 边信息请求体
     * @return 新增结果的统一成功响应
     */
    @PostMapping("/edges")
    public ApiResponse<Map<String, Object>> addEdge(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(graphService.createEdge(tenant(body), body));
    }

    /**
     * 查询边（关系）定义。
     *
     * <p>接口：{@code GET /api/graph/edge-definition}。</p>
     *
     * @param relationKey 关系键（必填）
     * @return 边定义数据的统一成功响应
     */
    @GetMapping("/edge-definition")
    public ApiResponse<Map<String, Object>> edgeDefinition(@RequestParam String relationKey) {
        return ApiResponse.ok(graphService.edgeDefinition(ContextUtil.tenantId(), relationKey));
    }

    /**
     * 查找两节点之间的路径。
     *
     * <p>接口：{@code GET /api/graph/path}。</p>
     *
     * @param from 起始节点标识（必填）
     * @param to   目标节点标识（必填）
     * @return 路径查找结果的统一成功响应
     */
    @GetMapping("/path")
    public ApiResponse<Map<String, Object>> path(@RequestParam String from, @RequestParam String to) {
        return ApiResponse.ok(graphService.findPath(ContextUtil.tenantId(), from, to));
    }

    /**
     * 执行 SPARQL 查询。
     *
     * <p>接口：{@code POST /api/graph/sparql}；该路径在 {@code AuthFilter} 中作为内部接口放行
     * （供 ai-service 智能体运行时调用），租户优先取请求体 {@code tenantId}，否则取上下文租户。</p>
     *
     * @param body 请求体（包含 query 与可选 tenantId）
     * @return SPARQL 查询结果的统一成功响应
     */
    @PostMapping("/sparql")
    public ApiResponse<Map<String, Object>> sparql(@RequestBody Map<String, Object> body) {
        String query = JsonUtil.str(body, "query");
        String tenant = JsonUtil.str(body, "tenantId", ContextUtil.tenantId());
        return ApiResponse.ok(graphService.sparql(query, tenant));
    }

    /**
     * 获取图谱统计数据。
     *
     * <p>接口：{@code GET /api/graph/stats}。</p>
     *
     * @return 图谱统计数据的统一成功响应
     */
    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> stats() {
        return ApiResponse.ok(graphService.stats(ContextUtil.tenantId()));
    }
}
