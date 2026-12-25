package com.ontology.platform.controller;

import com.ontology.platform.common.ApiResponse;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.SseUtil;
import com.ontology.platform.service.QaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.util.Map;

/**
 * 知识问答接口控制器。
 *
 * <p>职责：提供问答会话管理、流式提问（SSE）、回答反馈与问答统计接口。</p>
 *
 * <p>主要依赖：{@link QaService}。</p>
 *
 * <p>接口路径前缀：{@code /api/qa}；均需登录鉴权。</p>
 *
 * <p>审计说明：{@code POST /api/qa/ask} 属于 SSE 流式接口，{@code AuditInterceptor} 会跳过自动审计，
 * 由业务服务显式记录审计日志。</p>
 */
@RestController
@RequestMapping("/api/qa")
public class QaController {

    /** 日志记录器，用于记录流式问答中的未预期异常。 */
    private static final Logger log = LoggerFactory.getLogger(QaController.class);
    /** 问答业务服务。 */
    private final QaService qaService;

    /**
     * 构造器注入问答服务。
     *
     * @param qaService 问答业务服务
     */
    public QaController(QaService qaService) {
        this.qaService = qaService;
    }

    /**
     * 查询问答会话列表。
     *
     * <p>接口：{@code GET /api/qa/sessions}。</p>
     *
     * @return 会话列表的统一成功响应
     */
    @GetMapping("/sessions")
    public ApiResponse<Object> sessions() {
        return ApiResponse.ok(qaService.listSessions());
    }

    /**
     * 创建问答会话。
     *
     * <p>接口：{@code POST /api/qa/sessions}；请求体可为空，为空时传入空 Map。</p>
     *
     * @param body 会话创建请求体（可为 null）
     * @return 新建会话数据的统一成功响应
     */
    @PostMapping("/sessions")
    public ApiResponse<Map<String, Object>> createSession(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(qaService.createSession(body == null ? new java.util.LinkedHashMap<>() : body));
    }

    /**
     * 查询指定会话的消息列表。
     *
     * <p>接口：{@code GET /api/qa/sessions/{id}/messages}。</p>
     *
     * @param id 会话 ID
     * @return 消息列表的统一成功响应
     */
    @GetMapping("/sessions/{id}/messages")
    public ApiResponse<Object> messages(@PathVariable long id) {
        return ApiResponse.ok(qaService.getMessages(id));
    }

    /**
     * 删除问答会话（P2-06 / T31）。
     *
     * <p>接口：{@code DELETE /api/qa/sessions/{id}}；仅可删除当前租户、当前用户自己的会话，
     * 同时清理该会话下的消息与反馈记录。</p>
     *
     * @param id 会话 ID
     * @return 空数据的统一成功响应
     */
    @DeleteMapping("/sessions/{id}")
    public ApiResponse<Object> deleteSession(@PathVariable long id) {
        qaService.deleteSession(id);
        return ApiResponse.ok(null);
    }

    /**
     * 流式问答提问（SSE）。
     *
     * <p>接口：{@code POST /api/qa/ask}。将 {@link QaService#askStream} 的流式输出通过
     * {@link SseUtil#response} 以 SSE 返回；流内业务异常转为 {@code error} 事件，
     * 其它异常记录日志后以错误码 50000 写回。</p>
     *
     * @param body 提问请求体（如问题内容、会话 ID 等）
     * @return SSE 流式响应实体
     */
    @PostMapping("/ask")
    public ResponseEntity<StreamingResponseBody> ask(@RequestBody Map<String, Object> body) {
        StreamingResponseBody stream = out -> {
            try {
                qaService.askStream(body, out);
            } catch (BusinessException e) {
                // 业务异常转换为 SSE error 事件
                SseUtil.writeError(out, e.getCode(), e.getMessage());
            } catch (Exception e) {
                log.error("qa ask stream failed", e);
                SseUtil.writeError(out, 50000, "问答执行失败：" + e.getMessage());
            }
        };
        return SseUtil.response(stream);
    }

    /**
     * 提交回答反馈。
     *
     * <p>接口：{@code POST /api/qa/feedback}。</p>
     *
     * @param body 反馈请求体（如消息 ID、评价内容）
     * @return 反馈处理结果的统一成功响应
     */
    @PostMapping("/feedback")
    public ApiResponse<Map<String, Object>> feedback(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(qaService.feedback(body));
    }

    /**
     * 获取问答统计信息。
     *
     * <p>接口：{@code GET /api/qa/stats}。</p>
     *
     * @return 问答统计数据的统一成功响应
     */
    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> stats() {
        return ApiResponse.ok(qaService.stats());
    }
}
