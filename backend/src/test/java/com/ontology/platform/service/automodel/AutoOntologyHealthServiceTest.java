package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.config.PublicSandbox;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AutoOntologyHealthServiceTest {
    private static final String LOCAL = "http://127.0.0.1:18891";
    private static final String MANAGED = "http://sqw-auto-model:18891";
    private static final String TOKEN = "a".repeat(64);
    private final ModelAccess access = mock(ModelAccess.class);
    private final HttpClient http = mock(HttpClient.class);

    private AutoOntologyHealthService service(ScopedClient client, boolean sandbox, boolean enabled) {
        ReflectionTestUtils.setField(client, "client", http);
        return new AutoOntologyHealthService(client, access, new PublicSandbox(sandbox), enabled);
    }

    @SuppressWarnings("unchecked")
    private void respond(String json) {
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(json.getBytes(StandardCharsets.UTF_8));
        doReturn(CompletableFuture.completedFuture(response)).when(http).sendAsync(any(), any());
    }

    private HttpRequest onlyGet() {
        var captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(captor.capture(), any());
        verifyNoMoreInteractions(http);
        assertThat(captor.getValue().method()).isEqualTo("GET");
        return captor.getValue();
    }

    @Test void nativeReadinessWorksIndependentlyOfModelCredentials() {
        var client = new ScopedClient(LOCAL, "", false);
        var service = service(client, false, false);
        respond("""
                {"status":"ok","postgres":{"status":"ok"}}
                """);
        var result = service.check();
        assertThat(result.status()).isEqualTo("UP");
        assertThat(result.detail()).contains("未启用");
        assertThat(result.latencyMs()).isNotNegative();
        assertThat(result.checkedAt()).isNotNull();
        assertThat(service.check()).isSameAs(result);
        assertThat(client.ready()).isFalse();
        assertThatThrownBy(() -> client.get("/catalog")).isInstanceOf(BusinessException.class);
        var request = onlyGet();
        assertThat(request.uri().toString()).isEqualTo("http://127.0.0.1:18800/api/health");
        assertThat(request.headers().map()).doesNotContainKey("X-Auto-Model-Token");
    }

    @Test void nativeLivenessAloneDoesNotProveReadinessOrReceiveTheToken() {
        respond("{\"status\":\"ok\"}");
        var result = service(new ScopedClient(LOCAL, TOKEN, false), false, true).check();
        assertThat(result.status()).isEqualTo("DOWN");
        assertThat(onlyGet().headers().map()).doesNotContainKey("X-Auto-Model-Token");
    }

    @Test void onlyAuthorizedUsersCanInitiateACatalogProbeAndOnlyStatusIsCached() {
        var service = service(new ScopedClient(MANAGED, TOKEN, true), true, true);
        assertThat(service.check().status()).isEqualTo("RESTRICTED");
        verifyNoInteractions(http);
        when(access.enabled()).thenReturn(true);
        respond("""
                {"sources":[{"bindingId":"energy","available":true,"tables":[{"name":"private_table"}]}]}
                """);
        var result = service.check();
        assertThat(result.status()).isEqualTo("UP");
        assertThat(result.toString()).doesNotContain(TOKEN, "private_table");
        when(access.enabled()).thenReturn(false);
        assertThat(service.check()).isSameAs(result);
        ReflectionTestUtils.setField(service, "completed", System.nanoTime() - TimeUnit.SECONDS.toNanos(31));
        assertThat(service.check().status()).isEqualTo("RESTRICTED");
        var request = onlyGet();
        assertThat(request.uri().toString()).isEqualTo(MANAGED + "/scoped/catalog");
        assertThat(request.headers().firstValue("X-Auto-Model-Token")).contains(TOKEN);
    }

    @Test void unavailableCatalogIsNotHealthyEvenWithHttp200() {
        when(access.enabled()).thenReturn(true);
        respond("""
                {"sources":[{"bindingId":"energy","available":false,"reason":"private_error"}]}
                """);
        var result = service(new ScopedClient(MANAGED, TOKEN, true), true, true).check();
        assertThat(result.status()).isEqualTo("DOWN");
        assertThat(result.toString()).doesNotContain("private_error");
    }

    @Test void disabledInvalidOrWrongDeploymentDoesNotAttemptARequest() {
        var disabled = service(new ScopedClient("", "", false), false, false).check();
        assertThat(disabled.status()).isEqualTo("DISABLED");
        assertThat(disabled.latencyMs()).isNull();
        assertThat(disabled.checkedAt()).isNull();
        assertThat(service(new ScopedClient(MANAGED, "", true), true, true).check().status()).isEqualTo("UNCONFIGURED");
        assertThat(service(new ScopedClient(LOCAL, TOKEN, false), true, true).check().status()).isEqualTo("UNCONFIGURED");
        verifyNoInteractions(http, access);
    }

    @Test void timeoutIsSanitizedAndCached() throws Exception {
        var client = mock(ScopedClient.class);
        when(client.local()).thenReturn(true);
        when(client.probe()).thenThrow(new TimeoutException("private_address"));
        var service = new AutoOntologyHealthService(client, access, new PublicSandbox(false), true);
        var result = service.check();
        assertThat(result.status()).isEqualTo("DOWN");
        assertThat(result.detail()).contains("超时").doesNotContain("private_address");
        assertThat(service.check()).isSameAs(result);
        verify(client).probe();
    }
}
