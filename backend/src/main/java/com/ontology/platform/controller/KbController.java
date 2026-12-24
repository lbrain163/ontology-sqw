package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.service.KbService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

/**
 * 知识库接口控制器。
 *
 * <p>职责：管理知识空间（Space）与文档（Doc），提供文档上传、查询、更新、删除、重建索引、
 * 预览、批量操作、召回以及知识库统计接口。</p>
 *
 * <p>主要依赖：{@link KbService}。</p>
 *
 * <p>接口路径前缀：{@code /api/kb}；均需登录鉴权。</p>
 */
@RestController
@RequestMapping("/api/kb")
public class KbController {

    /** 知识库业务服务。 */
    private final KbService kbService;

    /**
     * 构造器注入知识库服务。
     *
     * @param kbService 知识库业务服务
     */
    public KbController(KbService kbService) {
        this.kbService = kbService;
    }

    /**
     * 查询知识空间列表。
     *
     * <p>接口：{@code GET /api/kb/spaces}。</p>
     *
     * @return 知识空间列表的统一成功响应
     */
    @GetMapping("/spaces")
    public ApiResponse<Object> listSpaces() {
        return ApiResponse.ok(kbService.listSpaces());
    }

    /**
     * 新建知识空间。
     *
     * <p>接口：{@code POST /api/kb/spaces}；id=0 表示新增。</p>
     *
     * @param body 知识空间信息请求体
     * @return 保存后空间数据的统一成功响应
     */
    @PostMapping("/spaces")
    public ApiResponse<Map<String, Object>> createSpace(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(kbService.saveSpace(0, body));
    }

    /**
     * 更新知识空间。
     *
     * <p>接口：{@code PUT /api/kb/spaces/{id}}。</p>
     *
     * @param id   知识空间 ID
     * @param body 知识空间信息请求体
     * @return 更新后空间数据的统一成功响应
     */
    @PutMapping("/spaces/{id}")
    public ApiResponse<Map<String, Object>> updateSpace(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(kbService.saveSpace(id, body));
    }

    /**
     * 删除知识空间。
     *
     * <p>接口：{@code DELETE /api/kb/spaces/{id}}。</p>
     *
     * @param id 知识空间 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/spaces/{id}")
    public ApiResponse<Void> deleteSpace(@PathVariable long id) {
        kbService.deleteSpace(id);
        return ApiResponse.ok();
    }

    /**
     * 查询指定知识空间下的文档列表。
     *
     * <p>接口：{@code GET /api/kb/spaces/{id}/docs}，支持按分类、状态与关键字过滤。</p>
     *
     * @param id      知识空间 ID
     * @param cat     分类过滤条件（可选）
     * @param status  状态过滤条件（可选）
     * @param keyword 关键字过滤条件（可选）
     * @return 文档列表的统一成功响应
     */
    @GetMapping("/spaces/{id}/docs")
    public ApiResponse<Object> listDocs(@PathVariable long id,
                                        @RequestParam(required = false) String cat,
                                        @RequestParam(required = false) String status,
                                        @RequestParam(required = false) String keyword) {
        return ApiResponse.ok(kbService.listDocs(id, cat, status, keyword));
    }

    /**
     * 上传文档到指定知识空间。
     *
     * <p>接口：{@code POST /api/kb/spaces/{id}/docs}，multipart 表单请求：
     * 文件参数名为 {@code file}，其余表单参数统一收集为 Map 传给业务服务（如分类、描述等）。</p>
     *
     * @param id     知识空间 ID
     * @param file   上传的文件
     * @param params 其它表单参数
     * @return 上传处理结果的统一成功响应
     */
    @PostMapping("/spaces/{id}/docs")
    public ApiResponse<Map<String, Object>> upload(@PathVariable long id,
                                                   @RequestParam("file") MultipartFile file,
                                                   @RequestParam Map<String, String> params) {
        return ApiResponse.ok(kbService.upload(id, file, new java.util.LinkedHashMap<String, Object>(params)));
    }

    /**
     * 查询文档详情。
     *
     * <p>接口：{@code GET /api/kb/docs/{id}}。</p>
     *
     * @param id 文档 ID
     * @return 文档详情的统一成功响应
     */
    @GetMapping("/docs/{id}")
    public ApiResponse<Map<String, Object>> getDoc(@PathVariable long id) {
        return ApiResponse.ok(kbService.getDoc(id));
    }

    /**
     * 更新文档信息。
     *
     * <p>接口：{@code PUT /api/kb/docs/{id}}。</p>
     *
     * @param id   文档 ID
     * @param body 文档更新请求体
     * @return 更新后文档数据的统一成功响应
     */
    @PutMapping("/docs/{id}")
    public ApiResponse<Map<String, Object>> updateDoc(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(kbService.updateDoc(id, body));
    }

    /**
     * 删除文档。
     *
     * <p>接口：{@code DELETE /api/kb/docs/{id}}。</p>
     *
     * @param id 文档 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/docs/{id}")
    public ApiResponse<Void> deleteDoc(@PathVariable long id) {
        kbService.deleteDoc(id);
        return ApiResponse.ok();
    }

    /**
     * 重建文档索引。
     *
     * <p>接口：{@code POST /api/kb/docs/{id}/reindex}；重新解析、分块并向量化文档。</p>
     *
     * @param id 文档 ID
     * @return 重建索引结果的统一成功响应
     */
    @PostMapping("/docs/{id}/reindex")
    public ApiResponse<Map<String, Object>> reindex(@PathVariable long id,
                                                    @RequestParam(defaultValue = "false") boolean managedApproved) {
        return ApiResponse.ok(kbService.reindex(id, managedApproved));
    }

    /**
     * 预览文档解析内容。
     *
     * <p>接口：{@code GET /api/kb/docs/{id}/preview}。</p>
     *
     * @param id 文档 ID
     * @return 文档预览数据的统一成功响应
     */
    @GetMapping("/docs/{id}/preview")
    public ApiResponse<Map<String, Object>> preview(@PathVariable long id) {
        return ApiResponse.ok(kbService.preview(id));
    }

    /**
     * 批量操作文档。
     *
     * <p>接口：{@code POST /api/kb/docs/batch}；具体批量动作（如批量删除、批量重建索引等）由请求体指定。</p>
     *
     * @param body 批量操作请求体
     * @return 批量操作结果的统一成功响应
     */
    @PostMapping("/docs/batch")
    public ApiResponse<Map<String, Object>> batch(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(kbService.batch(body));
    }

    /**
     * 知识库召回。
     *
     * <p>接口：{@code POST /api/kb/recall}；根据查询文本召回相关文档片段。</p>
     *
     * @param body 召回请求体
     * @return 召回结果的统一成功响应
     */
    @PostMapping("/recall")
    public ApiResponse<Map<String, Object>> recall(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(kbService.recall(body));
    }

    /**
     * 获取知识库统计信息。
     *
     * <p>接口：{@code GET /api/kb/stats}。</p>
     *
     * @return 统计数据的统一成功响应
     */
    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> stats() {
        return ApiResponse.ok(kbService.stats());
    }
}
