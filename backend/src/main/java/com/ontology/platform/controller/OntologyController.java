package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.service.OntologyService;
import com.ontology.platform.service.automodel.VersionOperationService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 本体管理接口控制器。
 *
 * <p>职责：管理本体版本（Version）、对象类型（Object）、关系（Relation）、规则（Rule）、
 * 数据类型（Dtype）、术语（Term）与枚举（Enum），并提供 AI 建议与建议应用接口。</p>
 *
 * <p>主要依赖：{@link OntologyService}、{@link JsonUtil}（请求体取值）。</p>
 *
 * <p>接口路径前缀：{@code /api/ontology}；均需登录鉴权。</p>
 */
@RestController
@RequestMapping("/api/ontology")
public class OntologyController {

    /** 本体业务服务。 */
    private final OntologyService ontologyService;
    private final VersionOperationService operations;

    /**
     * 构造器注入本体服务。
     *
     * @param ontologyService 本体业务服务
     */
    public OntologyController(OntologyService ontologyService, VersionOperationService operations) {
        this.operations = operations;
        this.ontologyService = ontologyService;
    }

    /**
     * 查询本体概览信息。
     *
     * <p>接口：{@code GET /api/ontology/overview}。</p>
     *
     * @return 本体概览数据的统一成功响应
     */
    @GetMapping("/overview")
    public ApiResponse<Map<String, Object>> overview() {
        return ApiResponse.ok(ontologyService.overview());
    }

    /**
     * 查询本体版本列表。
     *
     * <p>接口：{@code GET /api/ontology/versions}。</p>
     *
     * @return 版本列表的统一成功响应
     */
    @GetMapping("/versions")
    public ApiResponse<Object> versions() {
        return ApiResponse.ok(ontologyService.versions());
    }

    /**
     * 创建本体版本。
     *
     * <p>接口：{@code POST /api/ontology/versions}。</p>
     *
     * @param body 版本信息请求体
     * @return 创建后版本数据的统一成功响应
     */
    @PostMapping("/versions")
    public ApiResponse<Map<String, Object>> createVersion(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.createVersion(body));
    }

    /**
     * 发布本体版本。
     *
     * <p>接口：{@code POST /api/ontology/versions/{id}/publish}。</p>
     *
     * @param id 版本 ID
     * @return 发布结果的统一成功响应
     */
    @PostMapping("/versions/{id}/publish")
    public ApiResponse<Map<String, Object>> publishVersion(@PathVariable long id) {
        return ApiResponse.ok(operations.publish(id));
    }

    /**
     * 回滚到指定本体版本。
     *
     * <p>接口：{@code POST /api/ontology/versions/{id}/rollback}。</p>
     *
     * @param id 版本 ID
     * @return 回滚结果的统一成功响应
     */
    @PostMapping("/versions/{id}/rollback")
    public ApiResponse<Map<String, Object>> rollbackVersion(@PathVariable long id) {
        return ApiResponse.ok(operations.rollback(id));
    }

    /**
     * 查询对象类型列表。
     *
     * <p>接口：{@code GET /api/ontology/objects}。</p>
     *
     * @return 对象类型列表的统一成功响应
     */
    @GetMapping("/objects")
    public ApiResponse<Object> listObjects() {
        return ApiResponse.ok(ontologyService.listObjects());
    }

    /**
     * 新建或保存对象类型。
     *
     * <p>接口：{@code POST /api/ontology/objects}。</p>
     *
     * @param body 对象类型请求体
     * @return 保存后对象类型数据的统一成功响应
     */
    @PostMapping("/objects")
    public ApiResponse<Map<String, Object>> saveObject(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.saveObject(body));
    }

    /**
     * 更新对象类型。
     *
     * <p>接口：{@code PUT /api/ontology/objects/{code}}；将路径中的对象编码写入请求体
     * {@code code} 字段后统一调用保存逻辑。</p>
     *
     * @param code 对象类型编码
     * @param body 对象类型请求体
     * @return 更新后对象类型数据的统一成功响应
     */
    @PutMapping("/objects/{code}")
    public ApiResponse<Map<String, Object>> updateObject(@PathVariable String code, @RequestBody Map<String, Object> body) {
        // 以路径中的 code 覆盖请求体中的 code，保证更新目标一致
        body.put("code", code);
        return ApiResponse.ok(ontologyService.saveObject(body));
    }

    /**
     * 删除对象类型。
     *
     * <p>接口：{@code DELETE /api/ontology/objects/{code}}。</p>
     *
     * @param code 对象类型编码
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/objects/{code}")
    public ApiResponse<Void> deleteObject(@PathVariable String code) {
        ontologyService.deleteObject(code);
        return ApiResponse.ok();
    }

    /**
     * 查询关系列表。
     *
     * <p>接口：{@code GET /api/ontology/relations}。</p>
     *
     * @return 关系列表的统一成功响应
     */
    @GetMapping("/relations")
    public ApiResponse<Object> listRelations() {
        return ApiResponse.ok(ontologyService.listRelations());
    }

    /**
     * 新建关系。
     *
     * <p>接口：{@code POST /api/ontology/relations}；以 null 作为原关系键调用保存逻辑表示新增。</p>
     *
     * @param body 关系请求体
     * @return 保存后关系数据的统一成功响应
     */
    @PostMapping("/relations")
    public ApiResponse<Map<String, Object>> saveRelation(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.saveRelation(null, body));
    }

    /**
     * 更新关系。
     *
     * <p>接口：{@code PUT /api/ontology/relations/{key}}。</p>
     *
     * @param key  关系键
     * @param body 关系请求体
     * @return 更新后关系数据的统一成功响应
     */
    @PutMapping("/relations/{key}")
    public ApiResponse<Map<String, Object>> updateRelation(@PathVariable String key, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.saveRelation(key, body));
    }

    /**
     * 删除关系。
     *
     * <p>接口：{@code DELETE /api/ontology/relations/{key}}。</p>
     *
     * @param key 关系键
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/relations/{key}")
    public ApiResponse<Void> deleteRelation(@PathVariable String key) {
        ontologyService.deleteRelation(key);
        return ApiResponse.ok();
    }

    /**
     * 查询本体规则列表。
     *
     * <p>接口：{@code GET /api/ontology/rules}。</p>
     *
     * @return 规则列表的统一成功响应
     */
    @GetMapping("/rules")
    public ApiResponse<Object> listRules() {
        return ApiResponse.ok(ontologyService.listRules());
    }

    /**
     * 新建本体规则。
     *
     * <p>接口：{@code POST /api/ontology/rules}；id=0 表示新增。</p>
     *
     * @param body 规则请求体
     * @return 保存后规则数据的统一成功响应
     */
    @PostMapping("/rules")
    public ApiResponse<Map<String, Object>> saveRule(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.saveRule(0, body));
    }

    /**
     * 更新本体规则。
     *
     * <p>接口：{@code PUT /api/ontology/rules/{id}}。</p>
     *
     * @param id   规则 ID
     * @param body 规则请求体
     * @return 更新后规则数据的统一成功响应
     */
    @PutMapping("/rules/{id}")
    public ApiResponse<Map<String, Object>> updateRule(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.saveRule(id, body));
    }

    /**
     * 删除本体规则。
     *
     * <p>接口：{@code DELETE /api/ontology/rules/{id}}。</p>
     *
     * @param id 规则 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/rules/{id}")
    public ApiResponse<Void> deleteRule(@PathVariable long id) {
        ontologyService.deleteRule(id);
        return ApiResponse.ok();
    }

    /**
     * 切换本体规则启用状态。
     *
     * <p>接口：{@code POST /api/ontology/rules/{id}/toggle}；请求体可选，
     * {@code enabled} 字段默认 true（即请求体为空或未指定时启用规则）。</p>
     *
     * @param id   规则 ID
     * @param body 切换请求体（可选）
     * @return 切换后规则数据的统一成功响应
     */
    @PostMapping("/rules/{id}/toggle")
    public ApiResponse<Map<String, Object>> toggleRule(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        // 请求体为空或未指定 enabled 时默认启用
        boolean enabled = body == null || JsonUtil.bool(body, "enabled", true);
        return ApiResponse.ok(ontologyService.toggleRule(id, enabled));
    }

    /**
     * 查询数据类型列表。
     *
     * <p>接口：{@code GET /api/ontology/dtypes}。</p>
     *
     * @return 数据类型列表的统一成功响应
     */
    @GetMapping("/dtypes")
    public ApiResponse<Object> listDtypes() {
        return ApiResponse.ok(ontologyService.listDtypes());
    }

    /**
     * 新建数据类型。
     *
     * <p>接口：{@code POST /api/ontology/dtypes}；id=0 表示新增。</p>
     *
     * @param body 数据类型请求体
     * @return 保存后数据类型数据的统一成功响应
     */
    @PostMapping("/dtypes")
    public ApiResponse<Map<String, Object>> saveDtype(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.saveDtype(0, body));
    }

    /**
     * 更新数据类型。
     *
     * <p>接口：{@code PUT /api/ontology/dtypes/{id}}。</p>
     *
     * @param id   数据类型 ID
     * @param body 数据类型请求体
     * @return 更新后数据类型数据的统一成功响应
     */
    @PutMapping("/dtypes/{id}")
    public ApiResponse<Map<String, Object>> updateDtype(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.saveDtype(id, body));
    }

    /**
     * 删除数据类型。
     *
     * <p>接口：{@code DELETE /api/ontology/dtypes/{id}}。</p>
     *
     * @param id 数据类型 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/dtypes/{id}")
    public ApiResponse<Void> deleteDtype(@PathVariable long id) {
        ontologyService.deleteDtype(id);
        return ApiResponse.ok();
    }

    /**
     * 查询术语列表。
     *
     * <p>接口：{@code GET /api/ontology/terms}。</p>
     *
     * @return 术语列表的统一成功响应
     */
    @GetMapping("/terms")
    public ApiResponse<Object> listTerms() {
        return ApiResponse.ok(ontologyService.listTerms());
    }

    /**
     * 新建术语。
     *
     * <p>接口：{@code POST /api/ontology/terms}；id=0 表示新增。</p>
     *
     * @param body 术语请求体
     * @return 保存后术语数据的统一成功响应
     */
    @PostMapping("/terms")
    public ApiResponse<Map<String, Object>> saveTerm(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.saveTerm(0, body));
    }

    /**
     * 更新术语。
     *
     * <p>接口：{@code PUT /api/ontology/terms/{id}}。</p>
     *
     * @param id   术语 ID
     * @param body 术语请求体
     * @return 更新后术语数据的统一成功响应
     */
    @PutMapping("/terms/{id}")
    public ApiResponse<Map<String, Object>> updateTerm(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.saveTerm(id, body));
    }

    /**
     * 删除术语。
     *
     * <p>接口：{@code DELETE /api/ontology/terms/{id}}。</p>
     *
     * @param id 术语 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/terms/{id}")
    public ApiResponse<Void> deleteTerm(@PathVariable long id) {
        ontologyService.deleteTerm(id);
        return ApiResponse.ok();
    }

    /**
     * 查询枚举列表。
     *
     * <p>接口：{@code GET /api/ontology/enums}。</p>
     *
     * @return 枚举列表的统一成功响应
     */
    @GetMapping("/enums")
    public ApiResponse<Object> listEnums() {
        return ApiResponse.ok(ontologyService.listEnums());
    }

    /**
     * 新建枚举。
     *
     * <p>接口：{@code POST /api/ontology/enums}；id=0 表示新增。</p>
     *
     * @param body 枚举请求体
     * @return 保存后枚举数据的统一成功响应
     */
    @PostMapping("/enums")
    public ApiResponse<Map<String, Object>> saveEnum(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.saveEnum(0, body));
    }

    /**
     * 更新枚举。
     *
     * <p>接口：{@code PUT /api/ontology/enums/{id}}。</p>
     *
     * @param id   枚举 ID
     * @param body 枚举请求体
     * @return 更新后枚举数据的统一成功响应
     */
    @PutMapping("/enums/{id}")
    public ApiResponse<Map<String, Object>> updateEnum(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.saveEnum(id, body));
    }

    /**
     * 删除枚举。
     *
     * <p>接口：{@code DELETE /api/ontology/enums/{id}}。</p>
     *
     * @param id 枚举 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/enums/{id}")
    public ApiResponse<Void> deleteEnum(@PathVariable long id) {
        ontologyService.deleteEnum(id);
        return ApiResponse.ok();
    }

    /**
     * 请求 AI 生成本体建模建议。
     *
     * <p>接口：{@code POST /api/ontology/ai/suggest}。</p>
     *
     * @param body 建议请求体（如业务描述、素材等）
     * @return AI 建议结果的统一成功响应
     */
    @PostMapping("/ai/suggest")
    public ApiResponse<Map<String, Object>> aiSuggest(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.aiSuggest(body));
    }

    /**
     * 应用 AI 生成的本体建议。
     *
     * <p>接口：{@code POST /api/ontology/ai/apply}；将选中的 AI 建议落库为本体元素。</p>
     *
     * @param body 待应用建议请求体
     * @return 应用结果的统一成功响应
     */
    @PostMapping("/ai/apply")
    public ApiResponse<Map<String, Object>> aiApply(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontologyService.applyAiSuggestions(body));
    }
}
