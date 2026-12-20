package com.ontology.platform.common;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * SSE（Server-Sent Events）流式响应工具类。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>{@link #response(StreamingResponseBody)}：把业务流式写出逻辑包装为带 SSE 响应头的
 *       {@link ResponseEntity}，并在异步写出线程中恢复请求上下文。</li>
 *   <li>{@link #writeError(OutputStream, int, String)}：向 SSE 输出流写入一条 {@code error} 事件。</li>
 * </ul>
 *
 * <p>关键点：Spring 的流式响应可能在不同于请求线程的线程中执行写出逻辑，
 * 因此 {@code response} 方法会捕获创建时的 {@link RequestAttributes}，并在写出前绑定到当前线程，
 * 以便写出过程中通过 {@link ContextUtil} 仍能读取租户、用户等上下文。</p>
 */
public final class SseUtil {

    /**
     * 私有构造器，禁止实例化工具类。
     */
    private SseUtil() {
    }

    /**
     * 将流式写出逻辑包装为 SSE 响应实体。
     *
     * <p>响应头设置：</p>
     * <ul>
     *   <li>{@code Content-Type: text/event-stream}</li>
     *   <li>{@code Cache-Control: no-cache, no-transform}</li>
     *   <li>{@code X-Accel-Buffering: no}（禁用 Nginx 等反向代理缓冲，保证实时推送）</li>
     *   <li>{@code Connection: keep-alive}</li>
     * </ul>
     *
     * <p>上下文处理：捕获调用线程的请求属性，在流式写出时重新绑定到写出线程，写出结束后恢复原状态
     * （原状态为 null 时重置），避免异步线程丢失请求上下文或造成上下文泄漏。</p>
     *
     * @param body 业务流式写出逻辑，接收响应输出流
     * @return HTTP 200 的 SSE 响应实体
     */
    public static ResponseEntity<StreamingResponseBody> response(StreamingResponseBody body) {
        // 捕获当前请求线程的上下文属性，供异步写出线程恢复
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        StreamingResponseBody wrapped = out -> {
            RequestAttributes previous = RequestContextHolder.getRequestAttributes();
            try {
                // 绑定请求上下文到当前写出线程
                if (attrs != null) {
                    RequestContextHolder.setRequestAttributes(attrs);
                }
                // 执行真正的业务流式写出
                body.writeTo(out);
            } finally {
                // 恢复写出前的上下文状态，防止线程复用导致上下文泄漏
                if (previous != null) {
                    RequestContextHolder.setRequestAttributes(previous);
                } else {
                    RequestContextHolder.resetRequestAttributes();
                }
            }
        };
        // 设置标准 SSE 响应头
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.TEXT_EVENT_STREAM);
        headers.setCacheControl("no-cache, no-transform");
        headers.set("X-Accel-Buffering", "no");
        headers.set("Connection", "keep-alive");
        return new ResponseEntity<>(wrapped, headers, HttpStatus.OK);
    }

    /**
     * 向 SSE 输出流写入一条错误事件。
     *
     * <p>事件格式为：</p>
     * <pre>
     * event: error
     * data: {"code":...,"message":"..."}
     *
     * </pre>
     * <p>写入后会立即 flush；若写出发生 IO 异常（如客户端已断开）则静默忽略。</p>
     *
     * @param out     SSE 响应输出流
     * @param code    业务错误码
     * @param message 错误描述
     */
    public static void writeError(OutputStream out, int code, String message) {
        try {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("code", code);
            data.put("message", message);
            // 按 SSE 协议拼接事件块，以空行结束
            String block = "event: error\ndata: " + JsonUtil.toJson(data) + "\n\n";
            out.write(block.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException ignored) {
            // 客户端可能已断开连接，忽略写出异常
        }
    }
}
