package com.ontology.platform.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 请求上下文工具类。
 *
 * <p>职责：从当前线程绑定的 HTTP 请求（{@link RequestContextHolder}）中读取
 * {@link AuthFilter}、{@link TraceIdFilter} 写入的租户、用户、角色、数据权限与链路追踪信息，
 * 供 Service、Client 等非 Controller 层获取当前请求上下文。</p>
 *
 * <p>说明：当不存在请求上下文（例如定时任务、异步线程）时，各方法返回默认值，保证调用不抛异常。</p>
 */
public final class ContextUtil {

    /**
     * 私有构造器，禁止实例化工具类。
     */
    private ContextUtil() {
    }

    /**
     * 获取当前线程绑定的 HTTP 请求对象。
     *
     * <p>若当前不在请求线程中、请求属性为空或类型不匹配，则返回 null。</p>
     *
     * @return 当前 HttpServletRequest，无法获取时返回 null
     */
    public static HttpServletRequest request() {
        try {
            ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            return attrs == null ? null : attrs.getRequest();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 读取当前请求中的指定属性并转为字符串。
     *
     * @param name         请求属性名
     * @param defaultValue 属性不存在或请求为空时的默认值
     * @return 属性值的字符串形式，不存在时返回 defaultValue
     */
    public static String attr(String name, String defaultValue) {
        HttpServletRequest req = request();
        if (req == null) {
            return defaultValue;
        }
        Object v = req.getAttribute(name);
        return v == null ? defaultValue : String.valueOf(v);
    }

    /**
     * 获取当前租户 ID。
     *
     * @return 租户 ID，默认 "default"
     */
    public static String tenantId() {
        return attr("tenantId", "default");
    }

    /**
     * 获取当前用户 ID。
     *
     * @return 用户 ID，默认 "system"
     */
    public static String userId() {
        return attr("userId", "system");
    }

    /**
     * 获取当前用户名。
     *
     * @return 用户名，默认 "系统"
     */
    public static String username() {
        return attr("username", "系统");
    }

    /**
     * 获取当前用户角色编码。
     *
     * @return 角色编码，默认 "system"
     */
    public static String roleCode() {
        return attr("roleCode", "system");
    }

    /**
     * 获取当前用户的数据权限范围描述。
     *
     * @return 数据范围，默认 "全部数据"
     */
    public static String dataScope() {
        return attr("dataScope", "全部数据");
    }

    /**
     * 获取当前请求的链路追踪 ID。
     *
     * <p>若请求属性中未写入 traceId，则临时生成一个以 {@code trace-} 开头、基于当前毫秒时间戳的兜底值。</p>
     *
     * @return 链路追踪 ID
     */
    public static String traceId() {
        String trace = attr("traceId", "");
        return trace.isEmpty() ? "trace-" + System.currentTimeMillis() : trace;
    }
}
