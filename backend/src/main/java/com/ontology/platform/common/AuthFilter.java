package com.ontology.platform.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 接口鉴权过滤器。
 *
 * <p>职责：对受保护的 {@code /api/**} 接口校验 {@code Authorization: Bearer <JWT>} 访问令牌，
 * 校验通过后将令牌中的租户、用户、角色、数据范围等声明写入请求属性，
 * 供 {@link ContextUtil} 及业务层读取；校验失败则直接返回 HTTP 401 的 JSON 响应。</p>
 *
 * <p>放行规则：</p>
 * <ul>
 *   <li>所有 {@code OPTIONS} 预检请求直接放行。</li>
 *   <li>非 {@code /api/} 路径（如静态资源）直接放行。</li>
 *   <li>登录接口 {@code /api/auth/login}、健康检查 {@code /api/health} 直接放行。</li>
 *   <li>内部接口：{@code /api/graph/sparql}、{@code /api/workflow/tools/workorder}、{@code /api/internal/**}
 *       直接放行，但会写入系统身份属性（租户优先取请求头 {@code X-Tenant-Id}）。</li>
 *   <li>Actuator、OpenAPI 文档（{@code /v3/api-docs}、{@code /swagger-ui}）直接放行。</li>
 * </ul>
 *
 * <p>执行顺序：{@code @Order(2)}，位于 {@link TraceIdFilter} 之后。</p>
 */
@Component
@Order(2)
public class AuthFilter extends OncePerRequestFilter {

    /** 复用的 JSON 序列化器，用于输出 401 错误响应体。 */
    private static final ObjectMapper MAPPER = JsonUtil.mapper();
    /** JWT 工具，用于解析与校验访问令牌。 */
    private final JwtUtil jwtUtil;

    /**
     * 构造器注入 JWT 工具。
     *
     * @param jwtUtil JWT 工具实例
     */
    public AuthFilter(JwtUtil jwtUtil) {
        this.jwtUtil = jwtUtil;
    }

    /**
     * 过滤器核心逻辑：按放行规则决定直接放行或执行 JWT 鉴权。
     *
     * <p>鉴权通过后写入的请求属性包括：tenantId、userId、username、roleCode、dataScope。</p>
     *
     * @param request     当前 HTTP 请求
     * @param response    当前 HTTP 响应
     * @param filterChain 过滤器链
     * @throws ServletException 下游处理抛出 Servlet 异常时向上传递
     * @throws IOException      下游处理或写出 401 响应发生 IO 异常时向上传递
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        String method = request.getMethod();
        // 1. 预检请求（OPTIONS）直接放行，避免跨域预检被鉴权拦截
        if ("OPTIONS".equalsIgnoreCase(method)) {
            filterChain.doFilter(request, response);
            return;
        }
        // 2. 判断是否为 /api/ 接口路径
        boolean isApi = path.startsWith("/api/");
        // 3. 识别内部接口（供 ai-service 智能体运行时等内部调用，无需登录令牌）
        boolean internal = (path.equals("/api/graph/sparql") && request.getHeader("X-Public-Request") == null)
                || path.equals("/api/workflow/tools/workorder")
                || path.startsWith("/api/internal/");
        // 4. 汇总免鉴权路径：登录、健康检查、内部接口、Actuator、OpenAPI/Swagger
        boolean open = path.equals("/api/auth/login") || (path.equals("/api/health") && request.getHeader("X-Public-Request") == null) || internal
                || path.startsWith("/actuator/") || path.startsWith("/v3/api-docs") || path.startsWith("/swagger-ui");

        // 5. 非 API 路径或命中放行规则：直接放行；内部接口额外注入系统身份上下文
        if (!isApi || open) {
            if (internal) {
                request.setAttribute("tenantId", headerOr(request, "X-Tenant-Id", "default"));
                request.setAttribute("userId", "system");
                request.setAttribute("username", "系统");
                request.setAttribute("roleCode", "system");
                request.setAttribute("dataScope", "全部数据");
            }
            filterChain.doFilter(request, response);
            return;
        }

        // 6. 受保护接口：必须携带 Bearer 令牌
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            writeUnauthorized(response, "未登录或缺少访问令牌");
            return;
        }
        // 7. 解析并校验令牌（签名与过期时间），无效则返回 401
        Map<String, Object> claims = jwtUtil.parseToken(auth.substring(7).trim());
        if (claims == null) {
            writeUnauthorized(response, "访问令牌无效或已过期");
            return;
        }
        // 8. 从请求头或令牌声明中解析上下文信息（请求头优先，便于内部透传/切换）
        // 只读账号仅放行浏览和图谱展开。
        if ("readonly".equals(claims.get("roleCode")) || "demo".equals(claims.get("username"))) {
            boolean permitted = ("GET".equals(method)
                  && !path.startsWith("/api/system/")
                  && !path.startsWith("/api/datasource/")
                  && !path.startsWith("/api/audit/")
                  && !path.contains("/sessions")
                  && !path.startsWith("/api/agent/mcps")
                  && !path.startsWith("/api/agent/models"))
                  || ("POST".equals(method) && path.equals("/api/graph/expand"));
            if (!permitted) {
                response.setStatus(403);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write(MAPPER.writeValueAsString(ApiResponse.error(40300, "演示访客仅可浏览，当前操作需要管理员权限")));
                return;
            }
        }
        String tenant = headerOr(request, "X-Tenant-Id", String.valueOf(claims.getOrDefault("tenantId", "default")));
        String dataScope = headerOr(request, "X-Data-Scope", String.valueOf(claims.getOrDefault("dataScope", "全部数据")));
        // 9. 将上下文写入请求属性，供 ContextUtil 读取
        request.setAttribute("tenantId", tenant);
        request.setAttribute("userId", String.valueOf(claims.getOrDefault("userId", "0")));
        request.setAttribute("username", String.valueOf(claims.getOrDefault("username", "用户")));
        request.setAttribute("roleCode", String.valueOf(claims.getOrDefault("roleCode", "biz_user")));
        request.setAttribute("dataScope", dataScope);
        // 10. 鉴权通过，继续执行后续过滤器与业务逻辑
        filterChain.doFilter(request, response);
    }

    /**
     * 读取指定请求头的值，若缺失或为空白则返回默认值。
     *
     * @param request      当前 HTTP 请求
     * @param name         请求头名称
     * @param defaultValue 请求头缺失或空白时的默认值
     * @return 请求头值或默认值
     */
    private String headerOr(HttpServletRequest request, String name, String defaultValue) {
        String v = request.getHeader(name);
        return (v == null || v.isBlank()) ? defaultValue : v;
    }

    /**
     * 向响应写出 401 未授权 JSON 结果。
     *
     * <p>响应状态码为 401，Content-Type 为 {@code application/json;charset=UTF-8}，
     * 响应体为 {@code ApiResponse.error(40100, message)} 的 JSON 序列化结果。</p>
     *
     * <p>副作用：直接写出并结束当前响应，不再调用后续过滤器链。</p>
     *
     * @param response HTTP 响应
     * @param message  错误提示信息
     * @throws IOException 写出响应体失败时抛出
     */
    private void writeUnauthorized(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(MAPPER.writeValueAsString(ApiResponse.error(40100, message)));
    }
}
