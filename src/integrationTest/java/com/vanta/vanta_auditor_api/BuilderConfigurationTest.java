package com.vanta.vanta_auditor_api;

import com.vanta.vanta_auditor_api.models.operations.async.ListAuditsResponse;
import com.vanta.vanta_auditor_api.utils.Blob;
import com.vanta.vanta_auditor_api.utils.HTTPClient;
import com.vanta.vanta_auditor_api.utils.Helpers;
import com.vanta.vanta_auditor_api.utils.SpeakeasyHTTPClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.ThrowingConsumer;

import javax.net.ssl.SSLSession;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuilderConfigurationTest {
    private static final byte[] AUDIT_LIST = ("{\"results\":{\"data\":[],\"pageInfo\":"
            + "{\"hasNextPage\":false,\"hasPreviousPage\":false}}}").getBytes(StandardCharsets.UTF_8);

    @Test
    void syncClientsKeepTheirOwnRequestSettings() throws Throwable {
        assertRequestIsolation(client -> assertEquals(200, client.audits().list().call().statusCode()));
    }

    @Test
    void asyncClientsKeepTheirOwnRequestSettings() throws Throwable {
        assertRequestIsolation(client -> assertEquals(200,
                client.async().audits().list().call().get(5, TimeUnit.SECONDS).statusCode()));
    }

    @Test
    void overlappingAsyncRequestsKeepTheirOwnClientSettings() throws Exception {
        CompletableFuture<Void> releaseFirstResponse = new CompletableFuture<>();
        RequestRecorder firstTransport = new RequestRecorder(releaseFirstResponse);
        RequestRecorder secondTransport = new RequestRecorder();
        Vanta.Builder builder = Vanta.builder();
        Vanta first = builder
                .serverURL("https://first.invalid/v1")
                .bearerAuth("fixture-first")
                .client(firstTransport)
                .timeout(Duration.ofSeconds(2))
                .build();
        Vanta second = builder
                .serverURL("https://second.invalid/v1")
                .bearerAuth("fixture-second")
                .client(secondTransport)
                .timeout(Duration.ofSeconds(3))
                .build();

        CompletableFuture<ListAuditsResponse> firstResponse = first.async().audits().list().call();
        firstTransport.requestReceived.get(5, TimeUnit.SECONDS);
        assertEquals(200, second.async().audits().list().call().get(5, TimeUnit.SECONDS).statusCode());
        assertFalse(firstResponse.isDone(), "First request should still be in flight");
        releaseFirstResponse.complete(null);
        assertEquals(200, firstResponse.get(5, TimeUnit.SECONDS).statusCode());

        firstTransport.assertRequest("https://first.invalid/v1/audits", "fixture-first", Duration.ofSeconds(2));
        secondTransport.assertRequest("https://second.invalid/v1/audits", "fixture-second", Duration.ofSeconds(3));
    }

    private static void assertRequestIsolation(ThrowingConsumer<Vanta> call) throws Throwable {
        RequestRecorder firstTransport = new RequestRecorder();
        RequestRecorder secondTransport = new RequestRecorder();
        Vanta.Builder builder = Vanta.builder();
        Vanta first = builder
                .serverURL("https://first.invalid/v1")
                .bearerAuth("fixture-first")
                .client(firstTransport)
                .timeout(Duration.ofSeconds(2))
                .build();
        Vanta second = builder
                .serverURL("https://second.invalid/v1")
                .bearerAuth("fixture-second")
                .client(secondTransport)
                .timeout(Duration.ofSeconds(3))
                .build();

        call.accept(first);
        call.accept(second);

        firstTransport.assertRequest("https://first.invalid/v1/audits", "fixture-first", Duration.ofSeconds(2));
        secondTransport.assertRequest("https://second.invalid/v1/audits", "fixture-second", Duration.ofSeconds(3));
    }

    @Test
    void builtInTransportKeepsItsDebugSetting() {
        List<HTTPClient> initialized = new ArrayList<>();
        Vanta.Builder builder = Vanta.builder()._hooks(hooks -> hooks.registerSdkInit(data -> {
            initialized.add(data.client());
            return data;
        }));

        builder.enableHTTPDebugLogging(true).build();
        builder.enableHTTPDebugLogging(false).build();

        assertTrue(initialized.get(0).isDebugLoggingEnabled());
        assertFalse(initialized.get(1).isDebugLoggingEnabled());
    }

    @Test
    void explicitlySuppliedTransportRetainsCallerControlOfDebugLogging() {
        SpeakeasyHTTPClient transport = new SpeakeasyHTTPClient();
        transport.enableDebugLogging(false);
        List<HTTPClient> initialized = new ArrayList<>();
        Vanta.Builder builder = Vanta.builder().client(transport)._hooks(hooks -> hooks.registerSdkInit(data -> {
            initialized.add(data.client());
            return data;
        }));

        builder.build();
        builder.enableHTTPDebugLogging(true).build();

        assertSame(transport, initialized.get(0));
        assertFalse(initialized.get(0).isDebugLoggingEnabled());
        assertTrue(initialized.get(1).isDebugLoggingEnabled());
        transport.enableDebugLogging(true);
        assertTrue(initialized.get(0).isDebugLoggingEnabled());
    }

    @Test
    void laterHookRegistrationsApplyOnlyToSubsequentClients() throws Exception {
        Vanta.Builder builder = Vanta.builder().bearerAuth("fixture").client(new RequestRecorder());
        Vanta first = builder.build();
        Vanta second = builder._hooks(hooks -> hooks.registerBeforeRequest(
                (context, request) -> Helpers.copy(request).header("X-Fixture-Hook", "registered").build())).build();

        HttpHeaders firstHeaders = first.audits().list().call().rawResponse().request().headers();
        HttpHeaders secondHeaders = second.audits().list().call().rawResponse().request().headers();

        assertEquals(Optional.empty(), firstHeaders.firstValue("X-Fixture-Hook"));
        assertEquals(Optional.of("registered"), secondHeaders.firstValue("X-Fixture-Hook"));
    }

    private static final class RequestRecorder implements HTTPClient {
        private final CompletableFuture<HttpRequest> requestReceived = new CompletableFuture<>();
        private final CompletableFuture<Void> responseReady;

        private RequestRecorder() {
            this(CompletableFuture.completedFuture(null));
        }

        private RequestRecorder(CompletableFuture<Void> responseReady) {
            this.responseReady = responseReady;
        }

        @Override
        public HttpResponse<InputStream> send(HttpRequest request) {
            requestReceived.complete(request);
            return new AuditListResponse<>(request, new ByteArrayInputStream(AUDIT_LIST));
        }

        @Override
        public CompletableFuture<HttpResponse<Blob>> sendAsync(HttpRequest request) {
            requestReceived.complete(request);
            return responseReady.thenApply(ignored -> new AuditListResponse<>(request, Blob.from(AUDIT_LIST)));
        }

        private void assertRequest(String url, String token, Duration timeout) {
            HttpRequest request = requestReceived.getNow(null);
            assertNotNull(request, "Expected the client's configured transport to receive the request");
            URI expected = URI.create(url);
            assertEquals(expected.getScheme(), request.uri().getScheme());
            assertEquals(expected.getAuthority(), request.uri().getAuthority());
            assertEquals(expected.getPath(), request.uri().getPath());
            assertEquals(Optional.of("Bearer " + token), request.headers().firstValue("Authorization"));
            assertEquals(Optional.of(timeout), request.timeout());
        }
    }

    private static final class AuditListResponse<T> implements HttpResponse<T> {
        private static final HttpHeaders HEADERS = HttpHeaders.of(
                Map.of("Content-Type", List.of("application/json")), (name, value) -> true);
        private final HttpRequest request;
        private final T body;

        private AuditListResponse(HttpRequest request, T body) {
            this.request = request;
            this.body = body;
        }

        @Override
        public int statusCode() {
            return 200;
        }

        @Override
        public HttpRequest request() {
            return request;
        }

        @Override
        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HEADERS;
        }

        @Override
        public T body() {
            return body;
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return request.uri();
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
