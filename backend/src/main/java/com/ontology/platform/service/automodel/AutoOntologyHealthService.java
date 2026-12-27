package com.ontology.platform.service.automodel;

import com.ontology.platform.config.PublicSandbox;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 可选服务单独探测，不参与平台存活检查。只缓存状态，不留存目录或上游错误。 */
@Service
public class AutoOntologyHealthService {
    private static final long CACHE_NANOS = TimeUnit.SECONDS.toNanos(30);
    private final ScopedClient client;
    private final ModelAccess access;
    private final PublicSandbox sandbox;
    private final boolean enabled;
    private Reading last;
    private long completed;

    public AutoOntologyHealthService(ScopedClient client, ModelAccess access, PublicSandbox sandbox,
                                     @Value("${AUTO_MODEL_ENABLED:false}") boolean enabled) {
        this.client = client;
        this.access = access;
        this.sandbox = sandbox;
        this.enabled = enabled;
    }

    public record Reading(String name, String label, String status, String detail, Long latencyMs, Instant checkedAt) {
        private Reading(String status, String detail, Long latencyMs) {
            this("auto-ontology", "NVIDIA Auto Ontology", status, detail, latencyMs,
                    latencyMs == null ? null : Instant.now());
        }
    }

    /** 并发刷新共用一次探测，托管环境仅管理员能触发新的目录请求。 */
    public synchronized Reading check() {
        if (!client.local() && !enabled) {
            return new Reading("DISABLED", "数据源建模未启用", null);
        }
        if (sandbox.enabled() != client.managed() || (!client.local() && !client.ready())) {
            return new Reading("UNCONFIGURED", "请检查自动建模服务配置", null);
        }
        if (last != null && System.nanoTime() - completed < CACHE_NANOS) return last;
        if (client.managed() && !access.enabled()) {
            return new Reading("RESTRICTED", "仅管理员可发起探测", null);
        }

        long start = System.nanoTime();
        boolean up = false;
        String detail = client.local() ? "本机 API 或数据库不可用" : "托管建模目录不可用";
        try {
            up = client.probe();
            if (up) {
                detail = client.local() ? "本机 API 和数据库就绪" : "托管建模目录可用";
                if (!enabled) detail += "，数据源建模未启用";
                else if (!client.ready()) detail += "，建模连接未配置";
            }
        } catch (TimeoutException ex) {
            detail = client.local() ? "本机 API 探测超时" : "托管建模目录探测超时";
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new Reading("DOWN", "探测中断", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        } catch (ExecutionException | RuntimeException ex) {
            // 错误可能携带内网地址、目录内容或认证信息，保留上面的通用提示。
        }
        completed = System.nanoTime();
        last = new Reading(up ? "UP" : "DOWN", detail, TimeUnit.NANOSECONDS.toMillis(completed - start));
        return last;
    }
}
