package com.vanta.vanta_auditor_api;

import com.sun.net.httpserver.HttpServer;
import com.vanta.vanta_auditor_api.models.components.FinalizeAuditorFileUploadInput;
import com.vanta.vanta_auditor_api.models.errors.APIException;
import com.vanta.vanta_auditor_api.models.errors.AsyncAPIException;
import com.vanta.vanta_auditor_api.models.errors.OutboundError;
import com.vanta.vanta_auditor_api.models.errors.ResponseBodyLimitExceededException;
import com.vanta.vanta_auditor_api.models.errors.VantaError;
import com.vanta.vanta_auditor_api.utils.HTTPClient;
import com.vanta.vanta_auditor_api.utils.Hook;
import com.vanta.vanta_auditor_api.utils.SpeakeasyHTTPClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class ResponseBodyLimitTest {
    private static final byte[] ERROR = "{\"message\":\"Fixture error\"}".getBytes(StandardCharsets.UTF_8);
    private HttpServer server;

    private Vanta.Builder respond(int status, byte[] body, long length) throws IOException {
        return respond(status, body, length, new CountDownLatch(0));
    }

    private Vanta.Builder respond(int status, byte[] body, long length, CountDownLatch finish) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("X-Fixture", "response");
                exchange.sendResponseHeaders(status, length);
                exchange.getResponseBody().write(body);
                exchange.getResponseBody().flush();
                finish.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        return Vanta.builder().serverURL("http://127.0.0.1:" + server.getAddress().getPort()).bearerAuth("fixture");
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 400, 409, 500, 302})
    void rejectsChunkedResponsesAcrossStatusCodes(int status) throws IOException {
        Vanta sdk = respond(status, ERROR, 0).maxResponseBodyBytes(ERROR.length - 1).build();
        assertLimit(sdk, status, ERROR.length - 1);
    }

    @Test
    void rejectsOversizedDeclaredLengthBeforeReadingBody() throws IOException {
        Vanta sdk = respond(400, new byte[0], 16 * 1024 * 1024 + 1).build();
        assertLimit(sdk, 400, 16 * 1024 * 1024);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void preservesModeledErrorsOnlyWithinTheLimit(boolean debug) throws IOException {
        Vanta.Builder builder = respond(409, ERROR, 0).enableHTTPDebugLogging(debug);
        assertLimit(builder.maxResponseBodyBytes(ERROR.length - 1).build(), 409, ERROR.length - 1);
        Vanta exact = builder.maxResponseBodyBytes(ERROR.length).build();
        OutboundError error = assertInstanceOf(OutboundError.class, syncFailure(exact, 409));
        assertEquals("Fixture error", error.data().orElseThrow().message());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsChunkedBodyBeforeEndOfStream(boolean async) throws IOException {
        CountDownLatch finish = new CountDownLatch(1);
        Vanta sdk = respond(400, ERROR, 0, finish).maxResponseBodyBytes(ERROR.length - 1).build();
        try {
            VantaError failure = async ? asyncFailure(sdk, 400) : syncFailure(sdk, 400);
            assertInstanceOf(ResponseBodyLimitExceededException.class, failure.getCause());
        } finally {
            finish.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void acceptsExactLimitAndKeepsEachBuildIndependent(boolean debug) throws IOException {
        Vanta.Builder builder = respond(400, ERROR, 0).enableHTTPDebugLogging(debug);
        Vanta smaller = builder.maxResponseBodyBytes(ERROR.length - 1).build();
        Vanta exact = builder.maxResponseBodyBytes(ERROR.length).build();
        assertLimit(smaller, 400, ERROR.length - 1);
        assertArrayEquals(ERROR, syncFailure(exact, 400).body().orElseThrow());
        assertArrayEquals(ERROR, asyncFailure(exact, 400).body().orElseThrow());
    }

    @Test
    void acceptsValidJsonAtTheLimit() throws IOException {
        byte[] body = "{\"results\":{\"data\":[],\"pageInfo\":{\"hasNextPage\":false,\"hasPreviousPage\":false}}}"
                .getBytes(StandardCharsets.UTF_8);
        Vanta sdk = respond(200, body, body.length).maxResponseBodyBytes(body.length).build();
        assertEquals(200, sdk.audits().list().call().statusCode());
        assertEquals(200, sdk.async().audits().list().call().join().statusCode());
    }

    @Test
    void rejectsInvalidLimits() {
        assertThrows(IllegalArgumentException.class, () -> Vanta.builder().maxResponseBodyBytes(0).build());
        assertThrows(IllegalArgumentException.class, () -> Vanta.builder().maxResponseBodyBytes(-1).build());
        assertThrows(IllegalArgumentException.class, () -> Vanta.builder().maxResponseBodyBytes(Integer.MAX_VALUE).build());
        Vanta.builder().maxResponseBodyBytes(Integer.MAX_VALUE - 8).build();
    }

    @Test
    void requiresTheConfiguredClientForAnExplicitLimit() {
        HTTPClient custom = new HTTPClient() {};
        Vanta.builder().client(custom).build();
        assertThrows(IllegalStateException.class, () -> Vanta.builder().client(custom).maxResponseBodyBytes(4).build());
        assertThrows(IllegalStateException.class, () -> Vanta.builder().maxResponseBodyBytes(4).client(custom).build());
        Vanta.Builder builder = Vanta.builder()._hooks(hooks ->
                hooks.registerSdkInit(data -> new Hook.SdkInitData(data.baseUrl(), new SpeakeasyHTTPClient())));
        assertThrows(IllegalStateException.class, () -> builder.maxResponseBodyBytes(4).build());
    }

    private static void assertLimit(Vanta sdk, int status, int limit) {
        APIException sync = assertInstanceOf(APIException.class, syncFailure(sdk, status));
        AsyncAPIException async = asyncFailure(sdk, status);
        for (VantaError failure : new VantaError[]{sync, async}) {
            assertEquals(status, failure.code());
            assertEquals("response", failure.rawResponse().headers().firstValue("X-Fixture").orElseThrow());
            assertTrue(failure.body().isEmpty());
            assertEquals(limit, assertInstanceOf(ResponseBodyLimitExceededException.class, failure.getCause()).limitBytes());
        }
    }

    private static VantaError syncFailure(Vanta sdk, int status) {
        return assertThrows(VantaError.class, () -> {
            if (status == 409) {
                sdk.audits().finalizeInformationRequestAuditorFileUpload(
                        "audit", "request", new FinalizeAuditorFileUploadInput("upload"));
            } else {
                sdk.audits().getInformationRequest("audit", "request");
            }
        });
    }

    private static AsyncAPIException asyncFailure(Vanta sdk, int status) {
        CompletionException failure = assertThrows(CompletionException.class, () -> {
            if (status == 409) {
                sdk.async().audits().finalizeInformationRequestAuditorFileUpload(
                        "audit", "request", new FinalizeAuditorFileUploadInput("upload")).join();
            } else {
                sdk.async().audits().getInformationRequest("audit", "request").join();
            }
        });
        return assertInstanceOf(AsyncAPIException.class, failure.getCause());
    }
}
