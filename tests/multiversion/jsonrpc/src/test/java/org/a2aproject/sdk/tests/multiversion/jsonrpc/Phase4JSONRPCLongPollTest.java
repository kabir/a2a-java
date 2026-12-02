package org.a2aproject.sdk.tests.multiversion.jsonrpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import jakarta.inject.Inject;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import org.a2aproject.sdk.client.ClientBuilder;
import org.a2aproject.sdk.client.http.vertx.VertxA2AHttpClient;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransport;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransportConfigBuilder;
import org.a2aproject.sdk.server.apps.common.Phase3Webhook;
import org.a2aproject.sdk.server.apps.common.Phase4LongPollScenarios;
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * P4-T06 JSON-RPC slice: the shared long-poll and delivery-version scenarios against the real reference server,
 * plus the raw wire cases that only the JSON-RPC binding has (error codes of a selected-1.0 caller).
 */
@QuarkusTest
@TestProfile(Phase3JSONRPCTestProfile.class)
public class Phase4JSONRPCLongPollTest extends Phase4LongPollScenarios {

    @Inject
    TestUtilsBean testUtils;

    @Inject
    Vertx vertx;

    @Inject
    RequestHandler requestHandler;

    @Override
    protected String transportProtocol() {
        return TransportProtocol.JSONRPC.asString();
    }

    @Override
    protected String transportUrl() {
        return "http://localhost:8081";
    }

    @Override
    protected void configureTransport(ClientBuilder builder) {
        builder.withTransport(JSONRPCTransport.class,
                new JSONRPCTransportConfigBuilder().httpClient(new VertxA2AHttpClient(vertx)));
    }

    @Override
    protected @Nullable Task storedTask(String taskId) {
        return testUtils.getTask(taskId);
    }

    @Override
    protected void deleteStoredTask(String taskId) {
        testUtils.deleteTask(taskId);
    }

    @Override
    protected int childQueueCount(String taskId) {
        return testUtils.getChildQueueCount(taskId);
    }

    @Override
    protected int pushConfigCount(String taskId) {
        return testUtils.pushConfigCount(taskId);
    }

    @Override
    protected int longPollWaiterCount() {
        return waitersOf(requestHandler);
    }

    /**
     * B2: the reference run decorates the request handler with the OpenTelemetry decorator, so every scenario here
     * and in the Phase 3 mutation tests runs through it. A decorated bean is served through a generated subclass.
     */
    @Test
    public void theReferenceRunDecoratesTheRequestHandlerWithOpenTelemetry() {
        Object target = ClientProxy.unwrap(requestHandler);

        assertTrue(target.getClass().getSimpleName().endsWith("_Subclass"),
                "the request handler must be decorated in the reference run: " + target.getClass());
    }

    // ---- JSON-RPC-specific: raw wire results -------------------------------------------------------------------------

    @Test
    public void rawSelectedOneZeroKeepsUnsupportedOperationForCurrentGenerationAndDeliveryVersion() throws Exception {
        Task base = createWorkingTask();

        JsonObject longPoll = raw("1.0", "GetTask", "{\"id\":\"%s\",\"currentGeneration\":0}".formatted(base.id()));
        assertEquals(-32004, code(longPoll), longPoll.toString());

        JsonObject versioned = raw("1.0", "CreateTaskPushNotificationConfig",
                "{\"taskId\":\"%s\",\"id\":\"raw-10\",\"url\":\"%s\",\"protocolVersion\":\"1.1\"}"
                        .formatted(base.id(), Phase3Webhook.url()));
        assertEquals(-32004, code(versioned), versioned.toString());
        assertEquals(0, pushConfigCount(base.id()), "a rejected request stores nothing");
        assertEquals(0, longPollWaiterCount());
    }

    @Test
    public void rawSelectedOneOnePassesCurrentGenerationAndDeliveryVersionAndRejectsInvalidValues() throws Exception {
        Task base = createWorkingTask();

        JsonObject behind = raw("1.1", "GetTask", "{\"id\":\"%s\",\"currentGeneration\":%d}"
                .formatted(base.id(), base.generation() - 1));
        assertFalse(behind.has("error"), behind.toString());
        assertEquals(base.id(), behind.getAsJsonObject("result").get("id").getAsString());

        JsonObject negative = raw("1.1", "GetTask", "{\"id\":\"%s\",\"currentGeneration\":-1}".formatted(base.id()));
        assertEquals(-32602, code(negative), negative.toString());

        JsonObject versioned = raw("1.1", "CreateTaskPushNotificationConfig",
                "{\"taskId\":\"%s\",\"id\":\"raw-11\",\"url\":\"%s\",\"protocolVersion\":\"1.0\"}"
                        .formatted(base.id(), Phase3Webhook.url()));
        assertFalse(versioned.has("error"), versioned.toString());
        assertEquals("1.0", versioned.getAsJsonObject("result").get("protocolVersion").getAsString());

        JsonObject invalid = raw("1.1", "CreateTaskPushNotificationConfig",
                "{\"taskId\":\"%s\",\"id\":\"raw-bad\",\"url\":\"%s\",\"protocolVersion\":\"2.0\"}"
                        .formatted(base.id(), Phase3Webhook.url()));
        assertEquals(-32602, code(invalid), invalid.toString());
        assertEquals(1, pushConfigCount(base.id()), "only the valid configuration is stored");
        assertEquals(0, longPollWaiterCount());
    }

    private static int code(JsonObject response) {
        assertTrue(response.has("error"), "an error response was expected: " + response);
        return response.getAsJsonObject("error").get("code").getAsInt();
    }

    private JsonObject raw(String version, String method, String params) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"p4-raw\",\"method\":\"%s\",\"params\":%s}".formatted(method, params);
        HttpRequest request = HttpRequest.newBuilder().uri(URI.create(transportUrl() + "/"))
                .header("Content-Type", "application/json").header("A2A-Version", version)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }
}
