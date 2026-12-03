package org.a2aproject.sdk.tests.multiversion.rest;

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
import org.a2aproject.sdk.client.transport.rest.RestTransport;
import org.a2aproject.sdk.client.transport.rest.RestTransportConfigBuilder;
import org.a2aproject.sdk.server.apps.common.Phase3Webhook;
import org.a2aproject.sdk.server.apps.common.Phase4LongPollScenarios;
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * P4-T08 REST slice: the shared long-poll and delivery-version scenarios against the real reference server, plus the
 * raw wire cases that the public client can hide (HTTP status and error reason of a selected-1.0 caller).
 */
@QuarkusTest
@TestProfile(Phase3RestTestProfile.class)
public class Phase4RESTLongPollTest extends Phase4LongPollScenarios {

    @Inject
    TestUtilsBean testUtils;

    @Inject
    Vertx vertx;

    @Inject
    RequestHandler requestHandler;

    @Override
    protected String transportProtocol() {
        return TransportProtocol.HTTP_JSON.asString();
    }

    @Override
    protected String transportUrl() {
        return "http://localhost:8081";
    }

    @Override
    protected void configureTransport(ClientBuilder builder) {
        builder.withTransport(RestTransport.class,
                new RestTransportConfigBuilder().httpClient(new VertxA2AHttpClient(vertx)));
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

    /** B2: the reference run decorates the request handler with the OpenTelemetry decorator. */
    @Test
    public void theReferenceRunDecoratesTheRequestHandlerWithOpenTelemetry() {
        Object target = ClientProxy.unwrap(requestHandler);

        assertTrue(target.getClass().getSimpleName().endsWith("_Subclass"),
                "the request handler must be decorated in the reference run: " + target.getClass());
    }

    // ---- REST-specific: raw wire results ---------------------------------------------------------------------------

    @Test
    public void rawSelectedOneZeroKeepsUnsupportedOperationForCurrentGenerationAndDeliveryVersion() throws Exception {
        Task base = createWorkingTask();

        Raw longPoll = get("1.0", "/tasks/" + base.id() + "?currentGeneration=0");
        assertEquals("UNSUPPORTED_OPERATION", longPoll.reason(), longPoll.toString());
        assertEquals(400, longPoll.status(), longPoll.toString());

        Raw versioned = post("1.0", "/tasks/" + base.id() + "/pushNotificationConfigs",
                "{\"id\":\"raw-10\",\"url\":\"%s\",\"protocolVersion\":\"1.1\"}".formatted(Phase3Webhook.url()));
        assertEquals("UNSUPPORTED_OPERATION", versioned.reason(), versioned.toString());
        assertEquals(longPoll.status(), versioned.status(), "both rejections use the same HTTP status");
        assertEquals(0, pushConfigCount(base.id()), "a rejected request stores nothing");
        assertEquals(0, longPollWaiterCount());
    }

    @Test
    public void rawSelectedOneOnePassesCurrentGenerationAndDeliveryVersionAndRejectsInvalidValues() throws Exception {
        Task base = createWorkingTask();

        Raw behind = get("1.1", "/tasks/" + base.id() + "?currentGeneration=" + (base.generation() - 1));
        assertEquals(200, behind.status(), behind.toString());
        assertEquals(base.id(), behind.body().get("id").getAsString());

        Raw negative = get("1.1", "/tasks/" + base.id() + "?currentGeneration=-1");
        assertEquals(422, negative.status(), negative.toString());
        assertEquals("INVALID_PARAMS", negative.reason(), negative.toString());

        Raw versioned = post("1.1", "/tasks/" + base.id() + "/pushNotificationConfigs",
                "{\"id\":\"raw-11\",\"url\":\"%s\",\"protocolVersion\":\"1.0\"}".formatted(Phase3Webhook.url()));
        assertEquals(201, versioned.status(), versioned.toString());
        assertEquals("1.0", versioned.body().get("protocolVersion").getAsString());

        Raw invalid = post("1.1", "/tasks/" + base.id() + "/pushNotificationConfigs",
                "{\"id\":\"raw-bad\",\"url\":\"%s\",\"protocolVersion\":\"2.0\"}".formatted(Phase3Webhook.url()));
        assertEquals(422, invalid.status(), invalid.toString());
        assertEquals("INVALID_PARAMS", invalid.reason(), invalid.toString());
        assertEquals(1, pushConfigCount(base.id()), "only the valid configuration is stored");
        assertEquals(0, longPollWaiterCount());
    }

    private record Raw(int status, JsonObject body) {
        String reason() {
            if (!body.has("error")) {
                return "";
            }
            return body.getAsJsonObject("error").getAsJsonArray("details").get(0).getAsJsonObject()
                    .get("reason").getAsString();
        }

        @Override
        public String toString() {
            return "HTTP " + status + " " + body;
        }
    }

    private Raw get(String version, String path) throws Exception {
        return send(HttpRequest.newBuilder().uri(URI.create(transportUrl() + path)).header("A2A-Version", version)
                .GET().build());
    }

    private Raw post(String version, String path, String body) throws Exception {
        return send(HttpRequest.newBuilder().uri(URI.create(transportUrl() + path))
                .header("Content-Type", "application/json").header("A2A-Version", version)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    private static Raw send(HttpRequest request) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertFalse(response.body().isBlank(), "HTTP " + response.statusCode() + " carried no body");
        return new Raw(response.statusCode(), JsonParser.parseString(response.body()).getAsJsonObject());
    }
}
