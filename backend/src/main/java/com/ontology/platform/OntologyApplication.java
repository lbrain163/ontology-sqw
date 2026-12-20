package com.ontology.platform;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;
import com.ontology.platform.config.AppProperties;

/**
 * 本体平台后端服务启动类。
 *
 * <p>职责：作为 Spring Boot 应用的入口，负责引导整个后端应用上下文的启动与装配。</p>
 *
 * <p>主要注解说明：</p>
 * <ul>
 *   <li>{@link SpringBootApplication}：组合注解，开启自动配置、组件扫描（当前包及其子包）与配置类识别，
 *       扫描范围覆盖 {@code com.ontology.platform} 下的 controller、service、common、client、config 等组件。</li>
 *   <li>{@link EnableScheduling}：开启 Spring 定时任务支持，供平台内基于 {@code @Scheduled} 的定时任务生效。</li>
 *   <li>{@link EnableConfigurationProperties}：将 {@link AppProperties} 注册为配置属性 Bean，
 *       绑定 {@code application.yml/properties} 中 {@code app} 前缀下的配置项。</li>
 * </ul>
 */
@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(AppProperties.class)
public class OntologyApplication {

    /**
     * 应用主入口方法。
     *
     * <p>作用：启动 Spring Boot 应用，初始化 Spring 容器、内嵌 Web 服务器以及各业务组件。</p>
     *
     * <p>副作用：会启动 HTTP 服务并占用配置的端口（默认由 Spring Boot 配置决定）。</p>
     *
     * @param args 命令行参数，会原样传递给 Spring Boot 应用上下文（如 {@code --server.port=8080}）
     */
    public static void main(String[] args) {
        SpringApplication.run(OntologyApplication.class, args);
    }
}
