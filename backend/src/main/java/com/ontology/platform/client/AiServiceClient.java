package com.ontology.platform.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * AI 服务（ai-service）HTTP 客户端。
 *
 * <p>职责：封装对 Python 侧 ai-service 的调用，包括：</p>
 * <ul>
 *   <li>GET 请求获取 JSON 数据（{@link #getJson}）。</li>
 *   <li>POST JSON 请求并解析返回（{@link #postJsonRaw}、{@link #postJson}）。</li>
 *   <li>调用 SSE 流式接口并把事件解析后转发到响应输出流（{@link #streamSse}）。</li>
 * </ul>
 *
 * <p>上下文透传：所有请求都会带上 {@code X-Tenant-Id}、{@code X-User-Id}、{@code X-Data-Scope}、
 * {@code X-Trace-Id} 请求头，取值来自 {@link ContextUtil} 与日志 MDC，便于 ai-service 侧做租户隔离与链路追踪。</p>
 *
 * <p>主要依赖：</p>
 * <ul>
 *   <li>{@link RestTemplate}：用于普通 JSON 请求（全局共享 Bean，带 3s/8s 超时）。</li>
 *   <li>{@link java.net.http.HttpClient}：用于 SSE 流式请求（连接超时 5 秒，请求超时 180 秒）。</li>
 *   <li>{@link AppProperties#getAiServiceUrl()}：ai-service 基础地址。</li>
 * </ul>
 *
 * <p>说明：本类不提供 HTTP 接口，属于基础设施客户端组件。</p>
 */
@Component
public class AiServiceClient {

    /** 日志记录器。 */
    private static final Logger log = LoggerFactory.getLogger(AiServiceClient.class);
    /** 复用的 JSON 解析器。 */
    private static final ObjectMapper MAPPER = JsonUtil.mapper();

    /**
     * SSE 事件处理器接口。
     *
     * <p>用于在转发 ai-service 返回的每个 SSE 事件前进行加工（如改写、过滤、记录），
     * 由调用方实现后传入 {@link #streamSse}。</p>
     */
    public interface SseEventHandler {
        /**
         * 处理一个 SSE 事件，返回要转发给前端的数据；返回 null 表示丢弃该事件。
         */
        String handle(String event, String data);
    }

    /** 普通 JSON 请求使用的 RestTemplate（全局共享 Bean）。 */
    private final RestTemplate restTemplate;
    private final RestTemplate indexClient = timedClient(55_000);
    private final RestTemplate recallClient = timedClient(30_000);
    private final RestTemplate judgeClient = timedClient(95_000);

    private static RestTemplate timedClient(int readTimeout) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3_000);
        factory.setReadTimeout(readTimeout);
        return new RestTemplate(factory);
    }

    /** 应用配置属性，提供 ai-service 地址。 */
    private final AppProperties properties;
    /** SSE 流式请求使用的 JDK HttpClient。 */
    private final HttpClient httpClient;

    /**
     * 构造器：注入 RestTemplate 与配置，并初始化 JDK HttpClient（连接超时 5 秒）。
     *
     * @param restTemplate 全局共享的 RestTemplate
     * @param properties   应用配置属性
     */
    public AiServiceClient(RestTemplate restTemplate, AppProperties properties) {
        this.restTemplate = restTemplate;
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                // Uvicorn 不支持 JDK 明文 HTTP/2 升级，带请求体的 h2c 请求会返回 400。
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /**
     * 拼接 ai-service 的完整请求地址。
     *
     * @param path 以 "/" 开头的接口路径
     * @return 去掉基础地址末尾斜杠后拼接 path 的完整 URL
     */
    private String url(String path) {
        return properties.getAiServiceUrl().replaceAll("/+$", "") + path;
    }

    /**
     * 普通请求与 SSE 共用同一组上下文请求头。
     *
     * <p>数据范围是可编辑的中文描述。仅在 HTTP 边界按 UTF-8 百分号编码，
     * 避免 JDK 拒绝中文头值。下游如需读取原文，应解码一次。</p>
     *
     * @return 请求头对象
     */
    private HttpHeaders contextHeaders(MediaType accept) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(accept));
        headers.set("X-Tenant-Id", ContextUtil.tenantId());
        headers.set("X-User-Id", ContextUtil.userId());
        headers.set("X-Data-Scope", UriUtils.encode(ContextUtil.dataScope(), StandardCharsets.UTF_8));
        String traceId = MDC.get("traceId");
        headers.set("X-Trace-Id", traceId == null ? ContextUtil.traceId() : traceId);
        return headers;
    }

    /**
     * 向 ai-service 发送 GET 请求并解析返回 JSON。
     *
     * <p>响应体为空时按空 JSON 对象 {@code {}} 解析。</p>
     *
     * @param path 接口路径
     * @return 解析后的 JSON 树
     * @throws BusinessException 调用失败时抛出，错误码 50020，HTTP 状态 502
     */
    public JsonNode getJson(String path) {
        try {
            ResponseEntity<String> response = restTemplate.exchange(url(path), HttpMethod.GET,
                    new HttpEntity<>(contextHeaders(MediaType.APPLICATION_JSON)), String.class);
            return MAPPER.readTree(response.getBody() == null ? "{}" : response.getBody());
        } catch (Exception e) {
            throw new BusinessException(50020, "AI 服务不可用：" + e.getMessage(), 502);
        }
    }

    /**
     * 向 ai-service 发送 POST JSON 请求，返回原始 JSON 节点（不按 code 抛业务异常）。
     *
     * <p>错误处理：</p>
     * <ul>
     *   <li>若服务返回非 2xx 状态（{@link HttpStatusCodeException}），先尝试把响应体解析为 JSON；
     *       若包含 {@code code} 字段则直接返回该节点，交由上层按业务码处理；否则抛出 50020 异常。</li>
     *   <li>其它调用异常统一抛出 50020 异常（HTTP 502）。</li>
     * </ul>
     *
     * @param path 接口路径
     * @param body 请求体对象（将被序列化为 JSON）
     * @return 解析后的 JSON 树
     * @throws BusinessException 调用失败时抛出
     */
    public JsonNode postJsonRaw(String path, Object body) {
        try {
            HttpEntity<String> entity = new HttpEntity<>(MAPPER.writeValueAsString(body), contextHeaders(MediaType.APPLICATION_JSON));
            RestTemplate client = switch (path) {
                case "/api/ai/kb/index" -> indexClient;
                case "/api/ai/recall", "/api/ai/workflow/preview" -> recallClient;
                case "/api/ai/alarm/judge" -> judgeClient;
                default -> restTemplate;
            };
            ResponseEntity<String> response = client.exchange(url(path), HttpMethod.POST, entity, String.class);
            return MAPPER.readTree(response.getBody() == null ? "{}" : response.getBody());
        } catch (HttpStatusCodeException e) {
            try {
                // 非 2xx 响应体若本身是带 code 的标准业务 JSON，则原样返回给调用方
                JsonNode node = MAPPER.readTree(e.getResponseBodyAsString());
                if (node.has("code")) {
                    return node;
                }
            } catch (Exception ignored) {
                // ignore parse error
            }
            throw new BusinessException(50020, "AI 服务调用失败：" + e.getResponseBodyAsString(), 502);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(50020, "AI 服务不可用：" + e.getMessage(), 502);
        }
    }

    /**
     * 向 ai-service 发送 POST JSON 请求，并按业务码校验结果。
     *
     * <p>校验规则：读取响应 JSON 的 {@code code} 字段（默认 0），若不为 0 则抛出
     * {@link BusinessException}：code >= 60000 时 HTTP 状态取 400（业务校验类错误），否则取 502（依赖服务错误）。</p>
     *
     * @param path 接口路径
     * @param body 请求体对象
     * @return 业务成功（code=0）时的 JSON 响应节点
     * @throws BusinessException 调用失败或业务码非 0 时抛出
     */
    public JsonNode postJson(String path, Object body) {
        JsonNode node = postJsonRaw(path, body);
        int code = node.path("code").asInt(0);
        if (code != 0) {
            String message = node.path("message").asText("AI 服务返回错误");
            throw new BusinessException(code, message, code >= 60000 ? 400 : 502);
        }
        return node;
    }

    /**
     * 调用 ai-service 的 SSE 接口并把事件转发到输出流。
     *
     * <p>处理流程：</p>
     * <ol>
     *   <li>将请求体序列化为 JSON，失败抛出错误码 50021 的业务异常。</li>
     *   <li>使用 JDK HttpClient 发送 POST 请求，请求超时 180 秒，Accept 为 {@code text/event-stream}，
     *       并透传租户、用户、数据范围与 traceId 请求头。</li>
     *   <li>若响应状态码非 200：向事件处理器分发 {@code error}，不向前端回显原始错误页面。</li>
     *   <li>若响应状态码为 200：按 SSE 协议逐行解析上游事件流——遇到 {@code event:} 记录事件名，
     *       遇到 {@code data:} 拼接数据（多行数据以换行连接，去掉冒号后的一个可选空格），
     *       遇到空行时将累积的事件通过 {@link #dispatchSse} 分发出去；流结束时再分发剩余事件。</li>
     *   <li>发生其它异常时记录错误日志，并向输出流写入一条 {@code error} 事件（错误码 50021）。</li>
     * </ol>
     *
     * <p>副作用：直接向 {@code out} 写出 SSE 文本并 flush；客户端断开等写出异常会在内部被捕获处理。</p>
     *
     * @param path     ai-service 的 SSE 接口路径
     * @param body     请求体对象
     * @param out      当前响应输出流（用于向前端转发 SSE 事件）
     * @param handler  可选的事件处理器，可为 null；返回 null 表示丢弃该事件
     * @throws BusinessException 请求体序列化失败时抛出，错误码 50021
     */
    public void streamSse(String path, Object body, OutputStream out, SseEventHandler handler) {
        String payload;
        try {
            payload = MAPPER.writeValueAsString(body);
        } catch (Exception e) {
            throw new BusinessException(50021, "请求序列化失败：" + e.getMessage());
        }
        try {
            // 1. 构建流式 POST 请求：超时 180 秒，透传上下文请求头
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url(path)))
                    .timeout(Duration.ofSeconds(180))
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            contextHeaders(MediaType.TEXT_EVENT_STREAM).toSingleValueMap().forEach(builder::header);
            HttpResponse<InputStream> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            // 2. HTTP 错误也经过事件处理器，使调用方能关联会话并记录失败。
            if (response.statusCode() != 200) {
                response.body().close();
                log.warn("AI SSE request failed path={} status={} traceId={}", path, response.statusCode(), ContextUtil.traceId());
                dispatchSse(out, handler, "error", JsonUtil.toJson(Map.of(
                        "code", 50021, "message", "AI 服务请求失败（HTTP " + response.statusCode() + "），请联系管理员。")));
                return;
            }
            // 3. 200 响应：逐行解析 SSE 协议并转发事件
            try (InputStream is = response.body();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String currentEvent = null;
                StringBuilder dataBuf = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    // 空行表示一个事件结束，分发累积的事件并重置状态
                    if (line.isEmpty()) {
                        dispatchSse(out, handler, currentEvent, dataBuf);
                        currentEvent = null;
                        dataBuf.setLength(0);
                        continue;
                    }
                    // 解析 event 行
                    if (line.startsWith("event:")) {
                        currentEvent = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        // 解析 data 行：去掉前缀及紧随其后的一个可选空格，多行数据以换行拼接
                        String d = line.substring(5);
                        if (d.startsWith(" ")) {
                            d = d.substring(1);
                        }
                        if (dataBuf.length() > 0) {
                            dataBuf.append("\n");
                        }
                        dataBuf.append(d);
                    }
                }
                // 流结束时分发最后一个未以空行终止的事件
                dispatchSse(out, handler, currentEvent, dataBuf);
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            // 4. 兜底：记录错误日志并向前端写出 error 事件
            log.error("AI SSE stream failed path={} traceId={}", path, ContextUtil.traceId(), e);
            try {
                dispatchSse(out, handler, "error", JsonUtil.toJson(Map.of(
                        "code", 50021, "message", "AI 服务连接异常，请稍后重试。")));
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    /**
     * 分发单个已解析完成的 SSE 事件。
     *
     * <p>数据为空时直接忽略；事件名为空时默认为 {@code message}。
     * 若提供了处理器，则先经处理器转换（处理器抛异常时记录日志并回退为原始数据）；
     * 处理器返回 null 表示丢弃该事件，否则把事件写出发送给前端。</p>
     *
     * @param out      响应输出流
     * @param handler  事件处理器，可为 null
     * @param event    事件名，可为 null
     * @param dataBuf  事件数据缓冲区
     * @throws IOException 写出事件失败时抛出
     */
    private void dispatchSse(OutputStream out, SseEventHandler handler, String event, CharSequence dataBuf) throws IOException {
        if (dataBuf.length() == 0) {
            return;
        }
        String evt = event == null ? "message" : event;
        String data = dataBuf.toString();
        String modified = data;
        if (handler != null) {
            try {
                modified = handler.handle(evt, data);
            } catch (Exception e) {
                // 处理器异常不影响流式转发，回退为原始数据
                log.error("SSE event handler failed event={}", evt, e);
                modified = data;
            }
        }
        if (modified != null) {
            writeSse(out, evt, modified);
        }
    }

    /**
     * 按 SSE 协议格式向输出流写入一个事件并立即 flush。
     *
     * <p>输出格式为一行 {@code event: <event>}、一行 {@code data: <data>}，再以一个空行结束事件块。</p>
     *
     * @param out   响应输出流
     * @param event 事件名
     * @param data  事件数据（通常为 JSON 字符串）
     * @throws IOException 写出失败时抛出
     */
    private void writeSse(OutputStream out, String event, String data) throws IOException {
        String block = "event: " + event + "\n" + "data: " + data + "\n\n";
        out.write(block.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
