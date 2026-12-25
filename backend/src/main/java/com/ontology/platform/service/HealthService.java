package com.ontology.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.client.FusekiClient;
import com.ontology.platform.client.MinioClientService;
import com.ontology.platform.client.TikaClient;
import com.ontology.platform.client.VectorJdbc;
import com.ontology.platform.config.PublicSandbox;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 健康探测服务：并行探测平台依赖的各基础设施与外部服务，汇总返回整体健康状态。
 * <p>
 * 职责：同时探测 7 个组件——MySQL 元数据库、Redis 缓存、Fuseki 图谱库、pgvector 向量库、
 * MinIO 对象存储、Apache Tika 文档解析服务、ai-service（模型/向量服务），
 * 为每个组件返回 UP/DOWN 状态、详情与耗时，并在全部 UP 时返回整体 {@code UP}，否则返回 {@code DEGRADED}。
 * <p>
 * 主要依赖：
 * <ul>
 *   <li>{@link JdbcTemplate}：MySQL 探测（执行 {@code SELECT 1}）</li>
 *   <li>{@link StringRedisTemplate}：Redis 探测（PING）</li>
 *   <li>{@link FusekiClient}：图谱库探测（ping / 获取数据集地址）</li>
 *   <li>{@link VectorJdbc}：pgvector 向量库探测（ping）</li>
 *   <li>{@link MinioClientService}：对象存储探测（ping）</li>
 *   <li>{@link TikaClient}：文档解析服务探测（ping）</li>
 *   <li>{@link AiServiceClient}：AI 服务探测（GET {@code /health}，读取 llm_configured / embedding_configured）</li>
 * </ul>
 * 涉及数据表/外部服务：MySQL（{@code SELECT 1}，不读业务表）、Redis、Fuseki、pgvector、MinIO、Tika、
 * ai-service {@code GET /health}。
 * 并发模型：使用固定 7 线程的线程池并行执行各探测，每个探测最多等待 6 秒。
 */
@Service
public class HealthService {

    /** JDBC 模板，用于探测 MySQL 元数据库。 */
    private final JdbcTemplate jdbc;
    /** Redis 模板，用于 PING 探测缓存可用性。 */
    private final StringRedisTemplate redisTemplate;
    /** Fuseki 客户端，用于探测图谱库。 */
    private final FusekiClient fusekiClient;
    /** pgvector JDBC 封装，用于探测向量库。 */
    private final VectorJdbc vectorJdbc;
    /** MinIO 客户端服务，用于探测对象存储。 */
    private final MinioClientService minioService;
    /** Tika 客户端，用于探测文档解析服务。 */
    private final TikaClient tikaClient;
    /** AI 服务客户端，用于探测 ai-service 健康接口。 */
    private final AiServiceClient aiServiceClient;
    private final PublicSandbox sandbox;
    /** 固定 7 线程的探测线程池（对应 7 个组件），线程数不足时任务会排队。 */
    private final ExecutorService executor = Executors.newFixedThreadPool(7);

    /**
     * 构造健康探测服务。
     *
     * @param jdbc            MySQL 元数据库 JDBC 模板
     * @param redisTemplate   Redis 模板
     * @param fusekiClient    Fuseki 图谱库客户端
     * @param vectorJdbc      pgvector 向量库访问封装
     * @param minioService    MinIO 对象存储服务
     * @param tikaClient      Tika 文档解析客户端
     * @param aiServiceClient ai-service 客户端
     */
    public HealthService(JdbcTemplate jdbc, StringRedisTemplate redisTemplate, FusekiClient fusekiClient,
                         VectorJdbc vectorJdbc, MinioClientService minioService, TikaClient tikaClient,
                         AiServiceClient aiServiceClient, PublicSandbox sandbox) {
        this.jdbc = jdbc;
        this.redisTemplate = redisTemplate;
        this.fusekiClient = fusekiClient;
        this.vectorJdbc = vectorJdbc;
        this.minioService = minioService;
        this.tikaClient = tikaClient;
        this.aiServiceClient = aiServiceClient;
        this.sandbox = sandbox;
    }

    /**
     * 执行整体健康检查：并行探测全部依赖组件并汇总结果。
     * <p>
     * 执行流程：
     * <ol>
     *   <li>为 7 个组件分别提交异步探测任务（通过 {@link #probe} 提交到固定线程池）；</li>
     *   <li>逐个等待探测结果，单个探测最多等待 6 秒；任一探测超时或异常即视为非 UP；</li>
     *   <li>所有组件均返回 {@code UP} 时整体状态为 {@code UP}，否则为 {@code DEGRADED}；</li>
     *   <li>返回包含整体状态、服务名、版本号、当前时间和各组件明细的结果 Map。</li>
     * </ol>
     * 外部调用：MySQL {@code SELECT 1}、Redis PING、Fuseki ping、pgvector ping、MinIO ping、Tika ping、
     * ai-service {@code GET /health}。
     * 副作用：仅执行只读探测，不写数据库、不记录审计日志。
     * 异常处理：单个组件探测异常会被捕获并记为 {@code DOWN}；等待超时的组件不会出现在 {@code components} 列表中，
     * 但会使整体状态降级为 {@code DEGRADED}。
     *
     * @return 健康检查结果 Map：{@code status}、{@code service}、{@code version}、{@code time}、{@code components}
     */
    public Map<String, Object> health() {
        List<CompletableFuture<Map<String, Object>>> futures = new ArrayList<>();
        // 1. MySQL：执行 SELECT 1 验证连接
        futures.add(probe("mysql", "MySQL 元数据库", () -> {
            Integer one = jdbc.queryForObject("SELECT 1", Integer.class);
            return one != null && one == 1 ? "连接正常" : "探测异常";
        }));
        // 2. Redis：获取连接执行 PING，期望返回 PONG，finally 中确保关闭连接
        futures.add(probe("redis", "Redis 缓存", () -> {
            RedisConnection conn = redisTemplate.getConnectionFactory().getConnection();
            try {
                return "PONG".equalsIgnoreCase(conn.ping()) ? "连接正常" : "PING 异常";
            } finally {
                conn.close();
            }
        }));
        // 3. Fuseki 图谱库：ping 成功后返回数据集地址
        futures.add(probe("fuseki", "Fuseki 图谱库", () -> {
            fusekiClient.ping();
            return "数据集 " + fusekiClient.getDatasetUrl();
        }));
        // 4. pgvector 向量库：ping 验证扩展可用
        futures.add(probe("pgvector", "pgvector 向量库", () -> {
            vectorJdbc.ping();
            return "向量扩展可用";
        }));
        // 5. MinIO 对象存储：ping 验证存储桶可用
        futures.add(probe("minio", "MinIO 对象存储", () -> {
            minioService.ping();
            return "存储桶可用";
        }));
        // 6. Apache Tika 文档解析服务：ping 验证可用
        futures.add(probe("tika", "Apache Tika 文档解析", () -> {
            tikaClient.ping();
            return "解析服务可用";
        }));
        // 7. ai-service：读取 /health 中的模型与 Embedding 配置状态
        futures.add(probe("ai-service", "AI 服务（模型/向量）", () -> modelDetail(aiServiceClient.getJson("/health"))));

        List<Map<String, Object>> components = new ArrayList<>();
        boolean allUp = true;
        // 汇总各探测结果：单组件最多等待 6 秒，非 UP 或超时/异常都将整体状态标记为降级
        for (CompletableFuture<Map<String, Object>> future : futures) {
            try {
                Map<String, Object> comp = future.get(6, TimeUnit.SECONDS);
                components.add(comp);
                if (!"UP".equals(comp.get("status"))) {
                    allUp = false;
                }
            } catch (Exception e) {
                // 探测超时或执行异常：不计入组件明细，但整体降级
                allUp = false;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", allUp ? "UP" : "DEGRADED");
        result.put("service", "ontology-backend");
        result.put("version", "1.0.0");
        result.put("time", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")));
        result.put("components", components);
        return result;
    }

    /** 健康检查只核对配置，不触发计费的模型请求。 */
    String modelDetail(JsonNode node) {
        boolean managed = node.path("managed_qa_configured").asBoolean(false);
        if (sandbox.managedQa() != managed) {
            return "受控问答未就绪，请核对后端和 AI 服务授权配置";
        }
        if (managed) {
            return "受控对话 " + node.path("llm_model").asText(PublicSandbox.MANAGED_MODEL)
                    + " 已配置 · 向量 " + node.path("embedding_model").asText("BAAI/bge-m3") + " 已配置";
        }
        boolean llm = node.path("llm_configured").asBoolean(false);
        boolean emb = node.path("embedding_configured").asBoolean(false);
        return "模型：" + (llm ? "已配置" : "未配置") + " · Embedding：" + (emb ? "已配置" : "未配置");
    }

    /**
     * 提交单个组件的异步探测任务，并统一封装探测结果。
     * <p>
     * 探测成功时状态记为 {@code UP} 并携带检查函数返回的详情；抛出异常时状态记为 {@code DOWN}，
     * 详情取异常消息（为 null 时取 {@code toString()}，并截断到 240 字符以内）。
     * 无论成功失败均记录探测耗时 {@code latencyMs}。
     *
     * @param name  组件标识（如 {@code mysql}、{@code redis}）
     * @param label 组件中文名称（用于前端展示）
     * @param check 具体探测逻辑，返回成功时的详情文本；失败应抛出异常
     * @return 异步探测结果 Future，完成后为包含 {@code name/label/status/detail/latencyMs} 的 Map
     */
    private CompletableFuture<Map<String, Object>> probe(String name, String label, Supplier<String> check) {
        return CompletableFuture.supplyAsync(() -> {
            long start = System.currentTimeMillis();
            Map<String, Object> comp = new LinkedHashMap<>();
            comp.put("name", name);
            comp.put("label", label);
            try {
                String detail = check.get();
                comp.put("status", "UP");
                comp.put("detail", detail);
            } catch (Exception e) {
                // 探测失败：记录 DOWN 状态与截断后的异常信息
                comp.put("status", "DOWN");
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                comp.put("detail", msg.length() > 240 ? msg.substring(0, 240) : msg);
            }
            comp.put("latencyMs", System.currentTimeMillis() - start);
            return comp;
        }, executor);
    }
}
