package com.ontology.platform.client;

import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.config.AppProperties;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class AiServiceClientTest {
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private HttpServer server;
    private AiServiceClient client;
    private volatile Headers received;
    private volatile String payload;

    @BeforeEach
    void setUp() throws IOException {
        request.setAttribute("tenantId", "default");
        request.setAttribute("userId", "17");
        request.setAttribute("traceId", "qa-test");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        // 使用真实 HTTP 边界，确保能捕获 JDK 在发送前拒绝非法请求头的情况。
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                received = exchange.getRequestHeaders();
                payload = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
                boolean stream = exchange.getRequestURI().getPath().equals("/api/ai/rag/ask");
                String type = stream ? "text/event-stream" : "application/json";
                String body = stream ? "event: delta\ndata: {\"content\":\"结果\"}\n\nevent: end\ndata: {}\n\n" : "{\"code\":0}";
                byte[] bytes = body.getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", type);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        AppProperties properties = new AppProperties();
        properties.setAiServiceUrl("http://127.0.0.1:" + server.getAddress().getPort());
        client = new AiServiceClient(new RestTemplate(), properties);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
        server.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"全部数据", "授权项目", "山东 A+B/50%\r\n分区", "project-17"})
    void forwardsScopeAndChineseQuestionOverSse(String scope) {
        request.setAttribute("dataScope", scope);
        String question = "山东今年光伏发电量日期排名情况";
        var out = new ByteArrayOutputStream();
        client.streamSse("/api/ai/rag/ask", Map.of("question", question), out, null);

        assertEquals("event: delta\ndata: {\"content\":\"结果\"}\n\nevent: end\ndata: {}\n\n", out.toString(UTF_8));
        assertTrue(payload.contains(question));
        assertNull(received.getFirst("Upgrade"), "Uvicorn does not accept h2c upgrades");
        assertHeaders("text/event-stream", scope);
        assertEquals(scope, ContextUtil.dataScope());
    }

    @Test
    void jsonGetAndPostUseTheSameEncodingForDefaultScope() {
        assertEquals(0, client.getJson("/health").path("code").asInt());
        assertHeaders("application/json", "全部数据");
        assertEquals(0, client.postJson("/api/ai/recall", Map.of("query", "巡检")).path("code").asInt());
        assertHeaders("application/json", "全部数据");
    }

    @Test
    void httpFailureReachesTheEventHandlerWithoutExposingTheUpstreamPage() {
        server.createContext("/unavailable", exchange -> {
            try (exchange) {
                byte[] bytes = "<html>internal diagnostics</html>".getBytes(UTF_8);
                exchange.sendResponseHeaders(503, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        var out = new ByteArrayOutputStream();
        client.streamSse("/unavailable", Map.of(), out, (event, data) -> {
            assertEquals("error", event);
            assertTrue(data.contains("50021"));
            assertTrue(data.contains("503"));
            assertFalse(data.contains("internal diagnostics"));
            return "{\"handled\":true}";
        });
        assertEquals("event: error\ndata: {\"handled\":true}\n\n", out.toString(UTF_8));
    }

    private void assertHeaders(String accept, String scope) {
        assertEquals(accept, received.getFirst("Accept"));
        assertEquals("application/json", received.getFirst("Content-Type"));
        assertEquals("default", received.getFirst("X-Tenant-Id"));
        assertEquals("17", received.getFirst("X-User-Id"));
        assertEquals("qa-test", received.getFirst("X-Trace-Id"));
        String encoded = received.getFirst("X-Data-Scope");
        assertTrue(encoded.matches("[A-Za-z0-9._~%-]+"), encoded);
        assertEquals(scope, URLDecoder.decode(encoded, UTF_8));
    }
}
