package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.ontology.platform.service.automodel.ModelData.*;

@Component
public class ScopedClient {
    private static final String LOCAL = "http://127.0.0.1:18891";
    private static final String MANAGED = "http://sqw-auto-model:18891";
    private static final URI LOCAL_READINESS = URI.create("http://127.0.0.1:18800/api/health");
    private static final int MAX = 8*1024*1024;
    private final boolean managed;
    private final boolean local;
    private final boolean ready;
    private final String token;
    private final HttpClient client;

    public ScopedClient(@Value("${PV_M1_BASE_URL:}") String endpoint, @Value("${AUTO_MODEL_TOKEN:}") String token,
                        @Value("${AUTO_MODEL_MANAGED:false}") boolean managed) {
        this.managed = managed;
        this.token = token;
        // Compare deployment settings, never construct a URL from them or from a user configuration.
        this.local = !managed && LOCAL.equals(endpoint);
        this.ready = managed ? MANAGED.equals(endpoint) && token.matches("[a-f0-9]{64}")
                             : local && !token.isBlank();
        this.client = !ready && !local ? null :
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                        .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER)
                        .version(HttpClient.Version.HTTP_1_1).build();
    }

    boolean managed() { return managed; }
    boolean local() { return local; }
    boolean ready() { return ready; }

    Map<String,Object> get(String path) { return call(path,null,null); }
    Map<String,Object> start(Map<String,Object> job) {
        return call("/jobs",json(job).getBytes(StandardCharsets.UTF_8),"application/json");
    }
    Map<String,Object> review(byte[] data) { return call("/reviews", data,"application/yaml"); }

    private HttpRequest.Builder scopedRequest(String path) {
        if (!ready) throw unavailable();
        check(path.matches("/(catalog|existing/(pv|energy)|(?:jobs|reviews)(?:/[0-9a-f]{32})?)"));
        if (managed && !path.matches("/(catalog|jobs(?:/[0-9a-f]{32})?)")) throw missing();
        return HttpRequest.newBuilder(URI.create((managed ? MANAGED : LOCAL)+"/scoped"+path))
                .header("X-Auto-Model-Token",token);
    }

    /** 本机仅访问 NVIDIA 就绪接口，不发送协调器凭证。托管环境通过原有只读目录验证授权链路。 */
    boolean probe() throws InterruptedException, ExecutionException, TimeoutException {
        var request = local ? HttpRequest.newBuilder(LOCAL_READINESS) : scopedRequest("/catalog");
        var pending = client.sendAsync(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        try {
            var response = pending.get(3, TimeUnit.SECONDS);
            if (response.statusCode() != 200 || response.body().length > MAX) return false;
            var data = parse(new String(response.body(), StandardCharsets.UTF_8));
            if (local) return "ok".equals(data.get("status"))
                    && "ok".equals(map(data.get("postgres")).get("status"));
            return rows(data.get("sources")).stream().anyMatch(source ->
                    "energy".equals(source.get("bindingId")) && Boolean.TRUE.equals(source.get("available"))
                            && !rows(source.get("tables")).isEmpty());
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    private Map<String,Object> call(String path, byte[] data, String type) {
        var builder = scopedRequest(path).timeout(Duration.ofSeconds(25));
        if (data != null) builder.header("Content-Type",type).POST(HttpRequest.BodyPublishers.ofByteArray(data));
        try {
            var res = client.send(builder.build(),HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() == 404) throw missing();
            if (res.statusCode() == 409) throw stale();
            if (res.statusCode() == 413) throw new BusinessException(42904,"本次范围过大，请减少所选表",413);
            if (res.statusCode() == 400 || res.statusCode() == 422)
                throw new BusinessException(42902, path.equals("/reviews") ? "请核对文件内容和光伏目录" : "请检查建模范围");
            if (res.statusCode() != 200 || res.body().length > MAX) throw unavailable();
            return parse(new String(res.body(),StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (java.io.IOException e) { throw unavailable(); }
    }
}
