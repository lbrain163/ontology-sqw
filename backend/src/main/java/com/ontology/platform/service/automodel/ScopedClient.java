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

import static com.ontology.platform.service.automodel.ModelData.*;

@Component
public class ScopedClient {
    private static final String LOCAL = "http://127.0.0.1:18891";
    private static final int MAX = 8*1024*1024;
    private final String token;
    private final HttpClient client;

    public ScopedClient(@Value("${PV_M1_BASE_URL:}") String endpoint, @Value("${AUTO_MODEL_TOKEN:}") String token) {
        this.token = token;
        this.client = !LOCAL.equals(endpoint) || token.isBlank() ? null :
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                        .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER)
                        .version(HttpClient.Version.HTTP_1_1).build();
    }

    Map<String,Object> get(String path) { return call(path,null,null); }
    Map<String,Object> start(Map<String,Object> job) {
        return call("/jobs",json(job).getBytes(StandardCharsets.UTF_8),"application/json");
    }
    Map<String,Object> review(byte[] data) { return call("/reviews", data,"application/yaml"); }

    private Map<String,Object> call(String path, byte[] data, String type) {
        if (client == null) throw unavailable();
        check(path.matches("/(catalog|existing/(pv|energy)|(?:jobs|reviews)(?:/[0-9a-f]{32})?)"));
        var builder = HttpRequest.newBuilder(URI.create(LOCAL+"/scoped"+path))
                .timeout(Duration.ofSeconds(25)).header("X-Auto-Model-Token",token);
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
