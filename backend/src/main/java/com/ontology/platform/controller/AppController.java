package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.SseUtil;
import com.ontology.platform.service.AppService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.util.Map;

/**
 * 应用中心接口控制器。
 *
 * <p>职责：管理平台的智能应用（App）、应用场景（Scene）、应用 API 定义，以及应用的流式对话、
 * 告警研判与编译等能力。</p>
 *
 * <p>主要依赖：{@link AppService}。</p>
 *
 * <p>接口路径前缀：{@code /api/apps}；均需登录鉴权。</p>
 *
 * <p>SSE 说明：{@code POST /api/apps/{id}/chat} 返回 SSE 流式响应，使用 {@link SseUtil#response}
 * 包装 {@link StreamingResponseBody}，流内业务异常以 {@code error} 事件写回。</p>
 */
@RestController
@RequestMapping("/api/apps")
public class AppController {

    /** 日志记录器，用于记录流式对话中的未预期异常。 */
    private static final Logger log = LoggerFactory.getLogger(AppController.class);
    /** 应用业务服务。 */
    private final AppService appService;

    /**
     * 构造器注入应用服务。
     *
     * @param appService 应用业务服务
     */
    public AppController(AppService appService) {
        this.appService = appService;
    }

    /**
     * 查询应用列表。
     *
     * <p>接口：{@code GET /api/apps}。</p>
     *
     * @return 应用列表的统一成功响应
     */
    @GetMapping
    public ApiResponse<Object> listApps() {
        return ApiResponse.ok(appService.listApps());
    }

    /**
     * 新建应用。
     *
     * <p>接口：{@code POST /api/apps}；以 id=0 调用保存逻辑表示新增。</p>
     *
     * @param body 应用信息请求体
     * @return 保存后应用数据的统一成功响应
     */
    @PostMapping
    public ApiResponse<Map<String, Object>> createApp(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(appService.saveApp(0, body));
    }

    /**
     * 更新应用。
     *
     * <p>接口：{@code PUT /api/apps/{id}}。</p>
     *
     * @param id   应用 ID
     * @param body 应用信息请求体
     * @return 更新后应用数据的统一成功响应
     */
    @PutMapping("/{id}")
    public ApiResponse<Map<String, Object>> updateApp(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(appService.saveApp(id, body));
    }

    /**
     * 删除应用。
     *
     * <p>接口：{@code DELETE /api/apps/{id}}。</p>
     *
     * @param id 应用 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/{id}")
    public ApiResponse<Void> deleteApp(@PathVariable long id) {
        appService.deleteApp(id);
        return ApiResponse.ok();
    }

    /**
     * 应用流式对话（SSE）。
     *
     * <p>接口：{@code POST /api/apps/{id}/chat}。将业务服务 {@link AppService#chatStream} 的流式输出
     * 通过 {@link SseUtil#response} 以 {@code text/event-stream} 返回前端。</p>
     *
     * <p>错误处理：流式写出期间捕获的业务异常通过 {@link SseUtil#writeError} 以 {@code error} 事件写回；
     * 其它异常记录错误日志后以错误码 50000 写回。</p>
     *
     * @param id   应用 ID
     * @param body 对话请求体（如消息内容、会话 ID 等）
     * @return SSE 流式响应实体
     */
    @PostMapping("/{id}/chat")
    public ResponseEntity<StreamingResponseBody> chat(@PathVariable long id, @RequestBody Map<String, Object> body) {
        // 构造流式响应体：实际写出在流式线程中执行
        StreamingResponseBody stream = out -> {
            try {
                appService.chatStream(id, body, out);
            } catch (BusinessException e) {
                // 业务异常转换为 SSE error 事件
                SseUtil.writeError(out, e.getCode(), e.getMessage());
            } catch (Exception e) {
                log.error("app chat failed", e);
                SseUtil.writeError(out, 50000, "应用对话失败：" + e.getMessage());
            }
        };
        // 包装为带 SSE 响应头的 ResponseEntity
        return SseUtil.response(stream);
    }

    /**
     * 告警研判接口。
     *
     * <p>接口：{@code POST /api/apps/alarm-judge}；从请求体中读取 {@code device} 字段（缺失时为空字符串）
     * 并交由业务服务进行告警研判。</p>
     *
     * @param body 请求体，通常包含设备标识 {@code device}
     * @return 研判结果的统一成功响应
     */
    @PostMapping("/alarm-judge")
    public ApiResponse<Map<String, Object>> alarmJudge(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(appService.alarmJudge(String.valueOf(body.getOrDefault("device", ""))));
    }

    /**
     * 查询应用场景列表。
     *
     * <p>接口：{@code GET /api/apps/scenes}。</p>
     *
     * @return 场景列表的统一成功响应
     */
    @GetMapping("/scenes")
    public ApiResponse<Object> listScenes() {
        return ApiResponse.ok(appService.listScenes());
    }

    /**
     * 新建应用场景。
     *
     * <p>接口：{@code POST /api/apps/scenes}；id=0 表示新增。</p>
     *
     * @param body 场景信息请求体
     * @return 保存后场景数据的统一成功响应
     */
    @PostMapping("/scenes")
    public ApiResponse<Map<String, Object>> createScene(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(appService.saveScene(0, body));
    }

    /**
     * 更新应用场景。
     *
     * <p>接口：{@code PUT /api/apps/scenes/{id}}。</p>
     *
     * @param id   场景 ID
     * @param body 场景信息请求体
     * @return 更新后场景数据的统一成功响应
     */
    @PutMapping("/scenes/{id}")
    public ApiResponse<Map<String, Object>> updateScene(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(appService.saveScene(id, body));
    }

    /**
     * 删除应用场景。
     *
     * <p>接口：{@code DELETE /api/apps/scenes/{id}}。</p>
     *
     * @param id 场景 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/scenes/{id}")
    public ApiResponse<Void> deleteScene(@PathVariable long id) {
        appService.deleteScene(id);
        return ApiResponse.ok();
    }

    /**
     * 查询应用 API 定义列表。
     *
     * <p>接口：{@code GET /api/apps/apis}。</p>
     *
     * @return API 定义列表的统一成功响应
     */
    @GetMapping("/apis")
    public ApiResponse<Object> listApis() {
        return ApiResponse.ok(appService.listApis());
    }

    /**
     * 新建应用 API 定义。
     *
     * <p>接口：{@code POST /api/apps/apis}；id=0 表示新增。</p>
     *
     * @param body API 定义请求体
     * @return 保存后 API 定义数据的统一成功响应
     */
    @PostMapping("/apis")
    public ApiResponse<Map<String, Object>> createApi(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(appService.saveApi(0, body));
    }

    /**
     * 更新应用 API 定义。
     *
     * <p>接口：{@code PUT /api/apps/apis/{id}}。</p>
     *
     * @param id   API 定义 ID
     * @param body API 定义请求体
     * @return 更新后 API 定义数据的统一成功响应
     */
    @PutMapping("/apis/{id}")
    public ApiResponse<Map<String, Object>> updateApi(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(appService.saveApi(id, body));
    }

    /**
     * 删除应用 API 定义。
     *
     * <p>接口：{@code DELETE /api/apps/apis/{id}}。</p>
     *
     * @param id API 定义 ID
     * @return 无数据的统一成功响应
     */
    @DeleteMapping("/apis/{id}")
    public ApiResponse<Void> deleteApi(@PathVariable long id) {
        appService.deleteApi(id);
        return ApiResponse.ok();
    }

    /**
     * 编译应用配置。
     *
     * <p>接口：{@code POST /api/apps/compile}；将应用定义编译为可执行配置/代码，具体逻辑由业务服务实现。</p>
     *
     * @param body 编译请求体
     * @return 编译结果的统一成功响应
     */
    @PostMapping("/compile")
    public ApiResponse<Map<String, Object>> compile(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(appService.compile(body));
    }
}
