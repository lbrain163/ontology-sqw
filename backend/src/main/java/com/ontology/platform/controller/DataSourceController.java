package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.service.DataSourceService;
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
 * 数据源接入接口控制器。
 *
 * <p>职责：管理外部数据源（Datasource）及其表信息/数据预览，管理数据映射（Mapping）与同步任务（Sync Task），
 * 并提供同步任务执行与日志查询。</p>
 *
 * <p>主要依赖：{@link DataSourceService}。</p>
 *
 * <p>接口路径前缀：{@code /api/datasource}；均需登录鉴权。</p>
 */
@RestController
@RequestMapping("/api/datasource")
public class DataSourceController {

    /** 数据源业务服务。 */
    private final DataSourceService service;

    /**
     * 构造器注入数据源服务。
     *
     * @param service 数据源业务服务
     */
    public DataSourceController(DataSourceService service) {
        this.service = service;
    }

    /**
     * 查询数据源列表。
     *
     * <p>接口：{@code GET /api/datasource/datasources}。</p>
     *
     * @return 数据源列表的统一成功响应
     */
    @GetMapping("/datasources")
    public ApiResponse<Object> listDatasources() {
        return ApiResponse.ok(service.listDatasources());
    }

    /**
     * 新建数据源。
     *
     * <p>接口：{@code POST /api/datasource/datasources}；id=0 表示新增。</p>
     *
     * @param body 数据源配置请求体
     * @return 保存后数据源数据的统一成功响应
     */
    @PostMapping("/datasources")
    public ApiResponse<Map<String, Object>> createDatasource(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveDatasource(0, body));
    }

    /**
     * 更新数据源。
     *
     * <p>接口：{@code PUT /api/datasource/datasources/{id}}。</p>
     *
     * @param id   数据源 ID
     * @param body 数据源配置请求体
     * @return 更新后数据源数据的统一成功响应
     */
    @PutMapping("/datasources/{id}")
    public ApiResponse<Map<String, Object>> updateDatasource(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveDatasource(id, body));
    }

    /**
     * 删除数据源。
     *
     * <p>接口：{@code DELETE /api/datasource/datasources/{id}}。</p>
     *
     * @param id 数据源 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/datasources/{id}")
    public ApiResponse<Void> deleteDatasource(@PathVariable long id) {
        service.deleteDatasource(id);
        return ApiResponse.ok();
    }

    /**
     * 测试数据源连通性。
     *
     * <p>接口：{@code POST /api/datasource/datasources/{id}/test}。</p>
     *
     * @param id 数据源 ID
     * @return 测试结果的统一成功响应
     */
    @PostMapping("/datasources/{id}/test")
    public ApiResponse<Map<String, Object>> testDatasource(@PathVariable long id) {
        return ApiResponse.ok(service.testDatasource(id));
    }

    /**
     * 查询数据源下的表列表。
     *
     * <p>接口：{@code GET /api/datasource/datasources/{id}/tables}。</p>
     *
     * @param id 数据源 ID
     * @return 表列表的统一成功响应
     */
    @GetMapping("/datasources/{id}/tables")
    public ApiResponse<Object> listTables(@PathVariable long id) {
        return ApiResponse.ok(service.listTables(id));
    }

    /**
     * 预览数据源表数据。
     *
     * <p>接口：{@code GET /api/datasource/datasources/{id}/preview}。</p>
     *
     * @param id    数据源 ID
     * @param table 表名（可选）
     * @param limit 预览行数上限，默认 10
     * @return 预览数据的统一成功响应
     */
    @GetMapping("/datasources/{id}/preview")
    public ApiResponse<Map<String, Object>> preview(@PathVariable long id,
                                                    @RequestParam(required = false) String table,
                                                    @RequestParam(required = false, defaultValue = "10") int limit) {
        return ApiResponse.ok(service.preview(id, table, limit));
    }

    /**
     * 查询数据映射列表。
     *
     * <p>接口：{@code GET /api/datasource/mappings}。</p>
     *
     * @return 映射列表的统一成功响应
     */
    @GetMapping("/mappings")
    public ApiResponse<Object> listMappings() {
        return ApiResponse.ok(service.listMappings());
    }

    /**
     * 新建数据映射。
     *
     * <p>接口：{@code POST /api/datasource/mappings}；id=0 表示新增。</p>
     *
     * @param body 映射配置请求体
     * @return 保存后映射数据的统一成功响应
     */
    @PostMapping("/mappings")
    public ApiResponse<Map<String, Object>> createMapping(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveMapping(0, body));
    }

    /**
     * 更新数据映射。
     *
     * <p>接口：{@code PUT /api/datasource/mappings/{id}}。</p>
     *
     * @param id   映射 ID
     * @param body 映射配置请求体
     * @return 更新后映射数据的统一成功响应
     */
    @PutMapping("/mappings/{id}")
    public ApiResponse<Map<String, Object>> updateMapping(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveMapping(id, body));
    }

    /**
     * 删除数据映射。
     *
     * <p>接口：{@code DELETE /api/datasource/mappings/{id}}。</p>
     *
     * @param id 映射 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/mappings/{id}")
    public ApiResponse<Void> deleteMapping(@PathVariable long id) {
        service.deleteMapping(id);
        return ApiResponse.ok();
    }

    /**
     * 查询关系映射列表。
     *
     * <p>接口：{@code GET /api/datasource/relation-mappings}。</p>
     *
     * @return 关系映射列表的统一成功响应
     */
    @GetMapping("/relation-mappings")
    public ApiResponse<Object> listRelationMappings() {
        return ApiResponse.ok(service.listRelationMappings());
    }

    /**
     * 新建关系映射。
     *
     * <p>接口：{@code POST /api/datasource/relation-mappings}；id=0 表示新增。</p>
     *
     * @param body 关系映射配置请求体
     * @return 保存后关系映射数据的统一成功响应
     */
    @PostMapping("/relation-mappings")
    public ApiResponse<Map<String, Object>> createRelationMapping(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveRelationMapping(0, body));
    }

    /**
     * 更新关系映射。
     *
     * <p>接口：{@code PUT /api/datasource/relation-mappings/{id}}。</p>
     *
     * @param id   关系映射 ID
     * @param body 关系映射配置请求体
     * @return 更新后关系映射数据的统一成功响应
     */
    @PutMapping("/relation-mappings/{id}")
    public ApiResponse<Map<String, Object>> updateRelationMapping(@PathVariable long id,
                                                                  @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveRelationMapping(id, body));
    }

    /**
     * 删除关系映射。
     *
     * <p>接口：{@code DELETE /api/datasource/relation-mappings/{id}}。</p>
     *
     * @param id 关系映射 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/relation-mappings/{id}")
    public ApiResponse<Void> deleteRelationMapping(@PathVariable long id) {
        service.deleteRelationMapping(id);
        return ApiResponse.ok();
    }

    /**
     * 查询同步任务列表。
     *
     * <p>接口：{@code GET /api/datasource/sync-tasks}。</p>
     *
     * @return 同步任务列表的统一成功响应
     */
    @GetMapping("/sync-tasks")
    public ApiResponse<Object> listTasks() {
        return ApiResponse.ok(service.listSyncTasks());
    }

    /**
     * 新建同步任务。
     *
     * <p>接口：{@code POST /api/datasource/sync-tasks}；id=0 表示新增。</p>
     *
     * @param body 同步任务配置请求体
     * @return 保存后任务数据的统一成功响应
     */
    @PostMapping("/sync-tasks")
    public ApiResponse<Map<String, Object>> createTask(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveSyncTask(0, body));
    }

    /**
     * 更新同步任务。
     *
     * <p>接口：{@code PUT /api/datasource/sync-tasks/{id}}。</p>
     *
     * @param id   同步任务 ID
     * @param body 同步任务配置请求体
     * @return 更新后任务数据的统一成功响应
     */
    @PutMapping("/sync-tasks/{id}")
    public ApiResponse<Map<String, Object>> updateTask(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.saveSyncTask(id, body));
    }

    /**
     * 删除同步任务。
     *
     * <p>接口：{@code DELETE /api/datasource/sync-tasks/{id}}。</p>
     *
     * @param id 同步任务 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/sync-tasks/{id}")
    public ApiResponse<Void> deleteTask(@PathVariable long id) {
        service.deleteSyncTask(id);
        return ApiResponse.ok();
    }

    /**
     * 立即执行同步任务。
     *
     * <p>接口：{@code POST /api/datasource/sync-tasks/{id}/run}。</p>
     *
     * @param id 同步任务 ID
     * @return 同步执行结果的统一成功响应
     */
    @PostMapping("/sync-tasks/{id}/run")
    public ApiResponse<Map<String, Object>> runTask(@PathVariable long id) {
        return ApiResponse.ok(service.triggerSync(id));
    }

    /**
     * 查询同步任务的执行状态（异步执行的轮询接口）。
     *
     * <p>接口：{@code GET /api/datasource/sync-tasks/{id}/run-status}。返回 running 表示是否仍在执行，
     * 结束后附带最近一次执行日志的 status / message / records / edges，前端据此弹出完成或失败提示。</p>
     *
     * @param id 同步任务 ID
     * @return 执行状态的统一成功响应
     */
    @GetMapping("/sync-tasks/{id}/run-status")
    public ApiResponse<Map<String, Object>> runStatus(@PathVariable long id) {
        return ApiResponse.ok(service.syncRunStatus(id));
    }

    /**
     * 查询同步任务执行日志。
     *
     * <p>接口：{@code GET /api/datasource/sync-tasks/{id}/logs}。</p>
     *
     * @param id 同步任务 ID
     * @return 同步日志列表的统一成功响应
     */
    @GetMapping("/sync-tasks/{id}/logs")
    public ApiResponse<Object> logs(@PathVariable long id) {
        return ApiResponse.ok(service.syncLogs(id));
    }
}
