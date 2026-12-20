package com.ontology.platform.config;

import com.ontology.platform.common.AuditInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web 层全局配置类。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>注册全局共享的 {@link RestTemplate} Bean（供 Fuseki、AI 服务等 HTTP 客户端复用），
 *       统一设置连接与读取超时。</li>
 *   <li>将审计拦截器 {@link AuditInterceptor} 注册到 {@code /api/**} 路径上，用于在请求完成后记录操作审计日志。</li>
 *   <li>配置全局 CORS 跨域规则，供前端开发服务器等跨域场景访问后端接口。</li>
 * </ul>
 *
 * <p>主要依赖：{@link AuditInterceptor}，通过构造器注入。</p>
 *
 * <p>接口路径说明：本类不直接提供接口，但通过拦截器与跨域配置影响所有 {@code /api/**} 接口的行为。</p>
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    /** 审计拦截器，用于在非 GET/OPTIONS 的写操作请求完成后记录审计日志。 */
    private final AuditInterceptor auditInterceptor;

    /**
     * 构造器注入审计拦截器。
     *
     * @param auditInterceptor Spring 容器中的审计拦截器 Bean
     */
    public WebConfig(AuditInterceptor auditInterceptor) {
        this.auditInterceptor = auditInterceptor;
    }

    /**
     * 创建并注册全局 {@link RestTemplate} Bean。
     *
     * <p>使用 {@link SimpleClientHttpRequestFactory} 设置超时：连接超时 3 秒、读取超时 8 秒，
     * 避免调用外部服务时线程被长时间阻塞。</p>
     *
     * @return 配置好超时的 RestTemplate 实例，供各客户端组件注入使用
     */
    @Bean
    public RestTemplate restTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        // 连接超时：3 秒
        factory.setConnectTimeout(3000);
        // 读取超时：8 秒
        factory.setReadTimeout(8000);
        return new RestTemplate(factory);
    }

    /**
     * 注册 MVC 拦截器。
     *
     * <p>将审计拦截器挂载到所有 {@code /api/**} 路径，请求完成（视图渲染后/响应结束后）触发
     * {@code afterCompletion} 回调记录审计日志。</p>
     *
     * @param registry Spring MVC 拦截器注册表
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(auditInterceptor).addPathPatterns("/api/**");
    }

    /**
     * 配置全局跨域（CORS）规则。
     *
     * <p>规则说明：允许所有来源模式、常用 HTTP 方法（GET/POST/PUT/DELETE/OPTIONS）与所有请求头；
     * 暴露响应头 {@code X-Trace-Id} 供前端读取链路追踪 ID；允许携带凭证；预检结果缓存 3600 秒。</p>
     *
     * @param registry Spring MVC 跨域配置注册表
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOriginPatterns("*")
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                // 暴露链路追踪响应头，便于前端读取并透传
                .exposedHeaders("X-Trace-Id")
                .allowCredentials(true)
                .maxAge(3600);
    }
}
