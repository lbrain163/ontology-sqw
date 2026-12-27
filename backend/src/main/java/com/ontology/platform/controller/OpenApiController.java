package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.common.SseUtil;
import com.ontology.platform.service.AgentService;
import com.ontology.platform.service.AppService;
import com.ontology.platform.service.OpenApiKeyService;
import com.ontology.platform.service.WorkflowService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 对外开放网关控制器（API Key 鉴权，不依赖平台登录态）。
 *
 * <p>接口清单：</p>
 * <ul>
 *   <li>{@code POST /open/v1/agents/{id}/chat}：外部系统调用业务智能体对话（SSE 流式）；</li>
 *   <li>{@code POST /open/v1/apps/{id}/chat}：外部系统调用智能体应用对话（SSE 流式）；</li>
 *   <li>{@code POST /open/v1/workflows/{eventKey}/trigger}：外部系统按事件标识触发工作流。</li>
 * </ul>
 *
 * <p>鉴权方式：{@code Authorization: Bearer <API Key>} 或 {@code X-API-Key: <API Key>}。
 * 密钥在 {@code /api/open/keys} 中签发，并绑定到唯一的智能体 / 应用 / 工作流事件；
 * 越权访问其他目标或使用停用 / 过期密钥分别返回 403 / 401 的 JSON 响应（不会进入 SSE 流）。</p>
 *
 * <p>路由说明：路径前缀为 {@code /open/} 而非 {@code /api/}，因此 AuthFilter 不会按 JWT 拦截，
 * 由本控制器自行完成 API Key 鉴权并切换租户上下文。网关需将 {@code /open/} 反向代理到后端。</p>
 */
@RestController
@RequestMapping("/open/v1")
public class OpenApiController {

    /** 日志记录器，用于记录开放接口流式阶段的未预期异常。 */
    private static final Logger log = LoggerFactory.getLogger(OpenApiController.class);

    /** API Key 鉴权服务。 */
    private final OpenApiKeyService openApiKeyService;
    /** 业务智能体服务（智能体对话）。 */
    private final AgentService agentService;
    /** 智能应用服务（应用对话）。 */
    private final AppService appService;
    /** 工作流服务（事件触发）。 */
    private final WorkflowService workflowService;

    /**
     * 构造器注入依赖。
     *
     * @param openApiKeyService API Key 鉴权服务
     * @param agentService      业务智能体服务
     * @param appService        智能应用服务
     * @param workflowService   工作流服务
     */
    public OpenApiController(OpenApiKeyService openApiKeyService, AgentService agentService,
                             AppService appService, WorkflowService workflowService) {
        this.openApiKeyService = openApiKeyService;
        this.agentService = agentService;
        this.appService = appService;
        this.workflowService = workflowService;
    }

    /**
     * 外部调用业务智能体对话（SSE 流式）。
     *
     * @param id      业务智能体 ID
     * @param body    对话请求体（question、sessionId 等，与页面内对话一致）
     * @param request 当前请求（用于提取 API Key 并写入租户上下文）
     * @return 鉴权失败时为 JSON 错误响应；成功时为 SSE 流
     */
    @PostMapping("/agents/{id}/chat")
    public ResponseEntity<StreamingResponseBody> agentChat(@PathVariable long id,
                                                           @RequestBody(required = false) Map<String, Object> body,
                                                           HttpServletRequest request) {
        try {
            // 1. 鉴权 + 校验密钥是否绑定到该智能体 + 切换租户上下文 + 记录审计
            Map<String, Object> key = openApiKeyService.authenticate(request);
            openApiKeyService.verifyTarget(key, "agent", id);
            openApiKeyService.applyContext(request, key);
            openApiKeyService.logCall(key, "/open/v1/agents/" + id + "/chat", "agentId=" + id);
        } catch (BusinessException e) {
            // 鉴权失败在进入 SSE 之前以标准 JSON + HTTP 状态码返回，便于外部系统处理
            return errorResponse(e);
        }
        // 2. 组装与页面内业务智能体对话一致的请求体（补充 agentId / agentType）
        Map<String, Object> payload = new LinkedHashMap<>();
        if (body != null) {
            payload.putAll(body);
        }
        payload.put("agentId", id);
        payload.put("agentType", "biz");
        // 3. 以 SSE 流式返回，流内异常转换为 error 事件
        StreamingResponseBody stream = out -> {
            try {
                agentService.chatStream(payload, out);
            } catch (BusinessException e) {
                SseUtil.writeError(out, e.getCode(), e.getMessage());
            } catch (Exception e) {
                log.error("open agent chat failed", e);
                SseUtil.writeError(out, 50000, "智能体对话失败：" + e.getMessage());
            }
        };
        return SseUtil.response(stream);
    }

    /**
     * 外部调用智能应用对话（SSE 流式）。
     *
     * @param id      应用 ID
     * @param body    对话请求体
     * @param request 当前请求
     * @return 鉴权失败时为 JSON 错误响应；成功时为 SSE 流
     */
    @PostMapping("/apps/{id}/chat")
    public ResponseEntity<StreamingResponseBody> appChat(@PathVariable long id,
                                                         @RequestBody(required = false) Map<String, Object> body,
                                                         HttpServletRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        try {
            Map<String, Object> key = openApiKeyService.authenticate(request);
            openApiKeyService.verifyTarget(key, "app", id);
            openApiKeyService.applyContext(request, key);
            // 在建立 SSE 之前预检应用存在性、累计配额与分钟限流：
            // 超限时直接返回标准 JSON 4xx（429），而不是 HTTP 200 的 SSE error 事件，便于外部系统处理。
            appService.precheckChat(id);
            openApiKeyService.logCall(key, "/open/v1/apps/" + id + "/chat", "appId=" + id);
        } catch (BusinessException e) {
            return errorResponse(e);
        }
        if (body != null) {
            payload.putAll(body);
        }
        StreamingResponseBody stream = out -> {
            try {
                appService.chatStream(id, payload, out);
            } catch (BusinessException e) {
                SseUtil.writeError(out, e.getCode(), e.getMessage());
            } catch (Exception e) {
                log.error("open app chat failed", e);
                SseUtil.writeError(out, 50000, "应用对话失败：" + e.getMessage());
            }
        };
        return SseUtil.response(stream);
    }

    /**
     * 外部按事件标识触发工作流。
     *
     * <p>请求体支持两种形式：直接传 inputs 键值（{@code {"question":"..."}}），
     * 或包裹在 {@code inputs} 字段内（{@code {"inputs":{"question":"..."}}}）。</p>
     *
     * @param eventKey 工作流事件标识（需已在 AI 工作台开启事件触发）
     * @param body     输入参数
     * @param request  当前请求
     * @return 鉴权失败时为对应状态码的 JSON；成功时返回触发数量
     */
    @PostMapping("/workflows/{eventKey}/trigger")
    public ResponseEntity<?> trigger(@PathVariable String eventKey,
                                     @RequestBody(required = false) Map<String, Object> body,
                                     HttpServletRequest request) {
        try {
            // 1. 鉴权 + 校验密钥绑定的工作流事件 + 切换上下文 + 记录审计
            Map<String, Object> key = openApiKeyService.authenticate(request);
            openApiKeyService.verifyWorkflowKey(key, eventKey);
            openApiKeyService.applyContext(request, key);
            openApiKeyService.logCall(key, "/open/v1/workflows/" + eventKey + "/trigger", "eventKey=" + eventKey);
        } catch (BusinessException e) {
            return errorResponse(e);
        }
        // 2. 解析输入：优先取 inputs 子对象，否则整个请求体作为 inputs
        Map<String, Object> inputs = new LinkedHashMap<>();
        if (body != null) {
            Object nested = body.get("inputs");
            if (nested instanceof Map<?, ?>) {
                inputs.putAll(JsonUtil.asMap(nested));
            } else {
                inputs.putAll(body);
            }
        }
        // 3. 触发事件（内部按事件订阅与租户规则计数）
        int triggered = workflowService.triggerEvent(eventKey, inputs);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("eventKey", eventKey);
        result.put("triggered", triggered);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    /**
     * 将业务异常转换为对应 HTTP 状态码的统一 JSON 响应。
     *
     * <p>说明：对话接口统一声明返回 {@code ResponseEntity<StreamingResponseBody>}（Spring 只有在
     * 方法返回类型明确为 {@code StreamingResponseBody} 时才会走流式处理器；使用通配符
     * {@code ResponseEntity<?>} 会被当成普通响应体交给消息转换器，导致 SSE 返回 500）。
     * 因此错误响应也以流式回调写出 JSON 字节，并显式携带 HTTP 状态码与 {@code application/json}。</p>
     *
     * @param e 业务异常
     * @return 带 HTTP 状态码的 JSON 错误响应
     */
    private ResponseEntity<StreamingResponseBody> errorResponse(BusinessException e) {
        byte[] bytes = JsonUtil.toJson(ApiResponse.error(e.getCode(), e.getMessage())).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.status(e.getHttpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(out -> {
                    out.write(bytes);
                    out.flush();
                });
    }
}
