package com.ontology.platform.common;

import com.ontology.platform.service.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 操作审计拦截器。
 *
 * <p>职责：在请求处理完成（{@code afterCompletion}）后，对 {@code /api/**} 下的写操作请求
 * 自动记录操作审计日志（操作名、请求路径、成功/失败结果及 HTTP 状态详情）。</p>
 *
 * <p>注册方式：由 {@code WebConfig#addInterceptors} 注册到 {@code /api/**} 路径。</p>
 *
 * <p>过滤规则：</p>
 * <ul>
 *   <li>跳过 {@code OPTIONS} 预检请求与 {@code GET} 查询请求（仅审计写操作）。</li>
 *   <li>跳过非 {@code /api/} 路径、登录接口 {@code /api/auth/login} 与健康检查 {@code /api/health}。</li>
 *   <li>跳过 {@code /api/qa/ask} 以及 {@code /api/workflow/} 前缀下以 {@code /run} 结尾的 SSE 流式请求，
 *       因为流式响应由业务服务显式记录审计，避免重复记录。</li>
 * </ul>
 *
 * <p>容错：审计写入失败时静默忽略，不影响主业务流程。</p>
 */
@Component
public class AuditInterceptor implements HandlerInterceptor {

    /** 审计服务，用于持久化审计日志。 */
    private final AuditService auditService;

    /**
     * 构造器注入审计服务。
     *
     * @param auditService 审计服务实例
     */
    public AuditInterceptor(AuditService auditService) {
        this.auditService = auditService;
    }

    /**
     * 请求处理完成后的回调，用于记录操作审计日志。
     *
     * <p>判定结果：当无异常且响应状态码小于 400 时记为“成功”，否则记为“失败”；
     * 详情记录 HTTP 状态码及异常消息（如有）。</p>
     *
     * <p>副作用：调用 {@link AuditService#log} 写入一条审计记录；写入异常被捕获忽略。</p>
     *
     * @param request  当前 HTTP 请求
     * @param response 当前 HTTP 响应
     * @param handler  被调用的处理器对象
     * @param ex       处理过程中抛出的异常，正常结束时为 null
     */
    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        String method = request.getMethod();
        String path = request.getRequestURI();
        // 1. 跳过预检请求与 GET 查询，仅审计写操作
        if ("OPTIONS".equalsIgnoreCase(method) || "GET".equalsIgnoreCase(method)) {
            return;
        }
        // 2. 跳过非 API 路径以及登录、健康检查接口
        if (!path.startsWith("/api/") || path.equals("/api/auth/login") || path.equals("/api/health")) {
            return;
        }
        // 3. 跳过 SSE 流式接口：这些请求由业务服务显式记录审计，避免流式响应结束后重复记录
        if (path.startsWith("/api/qa/ask") || path.startsWith("/api/workflow/") && path.endsWith("/run")) {
            // SSE 请求由业务服务显式记录审计，避免流式响应结束后重复记录
            return;
        }
        try {
            // 4. 根据异常与 HTTP 状态判定操作结果
            String result = (ex == null && response.getStatus() < 400) ? "成功" : "失败";
            String detail = "HTTP " + response.getStatus() + (ex != null ? " " + ex.getMessage() : "");
            // 5. 写入审计日志：操作名为 "METHOD path"
            auditService.log(method + " " + path, path, result, detail);
        } catch (Exception ignored) {
            // 审计失败不影响主流程
        }
    }
}
