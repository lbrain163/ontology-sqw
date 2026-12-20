package com.ontology.platform.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * 链路追踪 ID 过滤器。
 *
 * <p>职责：为每个 HTTP 请求分配或透传一个 traceId，并写入日志 MDC、请求属性与响应头，
 * 以便日志关联和前后端链路追踪。</p>
 *
 * <p>执行顺序：通过 {@code @Order(Ordered.HIGHEST_PRECEDENCE)} 设为最高优先级，
 * 确保在鉴权等其它过滤器之前执行，使后续所有日志都能带上 traceId。</p>
 *
 * <p>行为：</p>
 * <ul>
 *   <li>优先读取请求头 {@code X-Trace-Id}；缺失或空白时生成 16 位随机十六进制 ID。</li>
 *   <li>写入 MDC 的 {@code traceId} 键、请求属性 {@code traceId}，并回写响应头 {@code X-Trace-Id}。</li>
 *   <li>请求处理结束后在 finally 中清理 MDC，避免线程复用导致串号。</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    /**
     * 过滤器核心逻辑：解析/生成 traceId 并透传到 MDC、请求与响应。
     *
     * @param request     当前 HTTP 请求
     * @param response    当前 HTTP 响应
     * @param filterChain 过滤器链，负责继续向后传递请求
     * @throws ServletException 下游处理抛出 Servlet 异常时向上传递
     * @throws IOException      下游处理发生 IO 异常时向上传递
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        // 1. 优先从请求头获取上游传入的 traceId
        String traceId = request.getHeader("X-Trace-Id");
        if (traceId == null || traceId.isBlank()) {
            // 2. 缺失时生成 16 位随机十六进制 ID（去掉 UUID 中的连字符后截取前 16 位）
            traceId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        // 3. 写入 MDC 供日志输出、写入请求属性供业务读取、回写响应头供前端读取
        MDC.put("traceId", traceId);
        request.setAttribute("traceId", traceId);
        response.setHeader("X-Trace-Id", traceId);
        try {
            // 4. 继续执行后续过滤器和业务处理
            filterChain.doFilter(request, response);
        } finally {
            // 5. 请求结束清理 MDC，防止线程池复用造成 traceId 串用
            MDC.remove("traceId");
        }
    }
}
