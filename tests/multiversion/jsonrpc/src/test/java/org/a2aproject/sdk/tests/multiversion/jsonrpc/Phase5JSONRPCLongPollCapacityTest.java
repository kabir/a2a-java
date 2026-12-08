package org.a2aproject.sdk.tests.multiversion.jsonrpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.inject.Inject;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import org.a2aproject.sdk.client.ClientBuilder;
import org.a2aproject.sdk.client.http.vertx.VertxA2AHttpClient;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransport;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransportConfigBuilder;
import org.a2aproject.sdk.server.apps.common.Phase4ScenarioSupport;
import org.a2aproject.sdk.server.apps.common.Phase5WaiterRegistrationProbe;
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
import org.a2aproject.sdk.server.common.quarkus.ReferenceLongPollAdmission;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Deterministic shared-lane, validation and disconnect checks on the multiversion JSON-RPC front door. */
@QuarkusTest
@TestProfile(Phase5JSONRPCLongPollCapacityTest.CapacityOneProfile.class)
class Phase5JSONRPCLongPollCapacityTest extends Phase4ScenarioSupport {

    public static class CapacityOneProfile extends Phase3JSONRPCTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("a2a.long-poll.max-waiters", "1");
            return overrides;
        }
    }

    @Inject
    TestUtilsBean testUtils;

    @Inject
    Vertx vertx;

    @Inject
    RequestHandler requestHandler;

    @Inject
    ReferenceLongPollAdmission pollAdmission;

    @Inject
    Phase5JSONRPCBarrierTaskStore barrierTaskStore;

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
    protected int longPollWaiterCount() {
        return waitersOf(requestHandler);
    }

    @Test
    void blockedInitialReadRefusesWithinCapacityAndDisconnectCancelsBeforeWaiterRegistration() throws Exception {
        Task base = createWorkingTask();
        Phase5WaiterRegistrationProbe registrations = Phase5WaiterRegistrationProbe.install(requestHandler, base.id());
        barrierTaskStore.blockNextSnapshot(base.id());
        Socket disconnected = null;
        try {
            disconnected = new Socket("localhost", 8081);
            OutputStream output = disconnected.getOutputStream();
            output.write(requestBytes(base.id(), base.generation()));
            output.flush();
            assertTrue(barrierTaskStore.awaitBlockedRead(5, TimeUnit.SECONDS), "the initial authority read is blocked");
            assertEquals(1, pollAdmission.admittedCount());
            assertEquals(0, longPollWaiterCount(), "the first read is before waiter registration");

            JsonObject refused = rawGetTask(base.id(), base.generation());
            assertEquals(-32603, refused.getAsJsonObject("error").get("code").getAsInt(), refused.toString());
            assertTrue(refused.getAsJsonObject("error").get("message").getAsString()
                    .contains("Too many concurrent long-poll requests"), refused.toString());

            JsonObject ordinary = rawGetTask(base.id(), null);
            assertTrue(ordinary.has("result"), ordinary.toString());

            JsonObject invalid = rawGetTask(base.id(), -1L);
            assertEquals(-32602, invalid.getAsJsonObject("error").get("code").getAsInt(), invalid.toString());
            disconnected.close();
            assertTrue(awaitBlockedCallDisconnect(5000),
                    "this request's retained request-scoped evidence records its response close");
            assertTrue(barrierTaskStore.blockedCallCancelled(), "cancellation reached this call before releasing its worker");
            assertEquals(1, pollAdmission.admittedCount(), "the permit stays held while the read is blocked");
            assertEquals(0, longPollWaiterCount(), "the disconnected poll has no waiter registration");
            assertEquals(0, barrierTaskStore.blockedCallDestructions(),
                    "request-scoped state stays alive while the initial read is blocked");
            barrierTaskStore.releaseBlockedRead();
            assertTrue(barrierTaskStore.awaitReadExit(5, TimeUnit.SECONDS));
            assertTrue(awaitAdmission(0, 5000), "the permit is held until the worker exits");
            assertTrue(awaitWaiters(0, 3000), "disconnect before registration creates no waiter");
            assertTrue(barrierTaskStore.contextWasPreserved(),
                    "the request-scoped context remains valid through the blocked worker's exit");
            assertTrue(barrierTaskStore.disconnectWasObservedAtReadExit(),
                    "the blocked poll worker sees close evidence for its own call");
            assertEquals(0, registrations.registrations(), "no transient waiter registration occurred for this task");
            assertEquals(1, barrierTaskStore.blockedCallSnapshotReads(),
                    "the disconnected call performs no post-initial authority read");
            assertEquals(1, barrierTaskStore.blockedCallDestructions(),
                    "the request context is destroyed exactly once after worker exit");
        } finally {
            try {
                if (disconnected != null) {
                    disconnected.close();
                }
                barrierTaskStore.releaseBlockedRead();
                if (barrierTaskStore.awaitBlockedRead(0, TimeUnit.MILLISECONDS)) {
                    assertTrue(barrierTaskStore.awaitReadExit(5, TimeUnit.SECONDS), "blocked worker must exit");
                    assertTrue(awaitAdmission(0, 5000), "blocked worker must release its permit");
                }
            } finally {
                registrations.close();
            }
        }
    }

    @Test
    void registrationProbeCountsAnActualWaiter() throws Exception {
        Task base = createWorkingTask();
        try (Phase5WaiterRegistrationProbe registrations = Phase5WaiterRegistrationProbe.install(requestHandler, base.id());
                Socket poll = new Socket("localhost", 8081)) {
            try {
                poll.getOutputStream().write(requestBytes(base.id(), base.generation()));
                poll.getOutputStream().flush();
                assertTrue(awaitWaiters(1, 5000), "the control request registers a waiter");
                assertEquals(1, registrations.registrations());
            } finally {
                poll.close();
                assertTrue(awaitWaiters(0, 5000));
                assertTrue(awaitAdmission(0, 5000));
            }
        }
    }

    @Test
    void negativeGenerationKeepsInvalidParamsPrecedenceEvenWhenLaneIsOccupied() throws Exception {
        Task base = createWorkingTask();
        barrierTaskStore.blockNextSnapshot(base.id());
        Socket held = new Socket("localhost", 8081);
        try {
            held.getOutputStream().write(requestBytes(base.id(), base.generation()));
            held.getOutputStream().flush();
            assertTrue(barrierTaskStore.awaitBlockedRead(5, TimeUnit.SECONDS));
            HttpResponse<String> invalid = HttpClient.newHttpClient().send(rawRequest(base.id(), "-1"),
                    HttpResponse.BodyHandlers.ofString());
            JsonObject result = JsonParser.parseString(invalid.body()).getAsJsonObject();
            assertEquals(-32602, result.getAsJsonObject("error").get("code").getAsInt(), result.toString());
        } finally {
            held.close();
            barrierTaskStore.releaseBlockedRead();
            assertTrue(barrierTaskStore.awaitReadExit(5, TimeUnit.SECONDS));
            assertTrue(awaitAdmission(0, 5000));
        }
    }

    @Test
    void deferredSerializationFailureReturnsOneErrorAndCleansUpContextAndPermit() throws Exception {
        Task base = createWorkingTask();
        barrierTaskStore.failSerializationForTask(base.id());
        AtomicInteger terminalResponses = new AtomicInteger();
        HttpResponse<String> response = HttpClient.newHttpClient().send(rawRequest(base.id(), "0"), responseInfo -> {
            terminalResponses.incrementAndGet();
            return HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
        });

        assertEquals(200, response.statusCode(), response.body());
        JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
        assertEquals("p5-capacity", json.get("id").getAsString(), json.toString());
        assertEquals(-32603, json.getAsJsonObject("error").get("code").getAsInt(), json.toString());
        assertEquals(1, terminalResponses.get(), "the connected caller receives one terminal HTTP response");
        assertTrue(awaitAdmission(0, 5000), "serialization failure releases the shared poll permit");
        assertTrue(barrierTaskStore.awaitSerializationCallDestruction(5, TimeUnit.SECONDS),
                "the response end releases its request context exactly once");
        assertEquals(1, barrierTaskStore.serializationCallDestructions());
    }

    private JsonObject rawGetTask(String taskId, @Nullable Long generation) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                rawRequest(taskId, generation == null ? null : generation.toString()),
                HttpResponse.BodyHandlers.ofString());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private HttpRequest rawRequest(String taskId, @Nullable String generation) {
        String params = "{\"id\":\"" + taskId + "\""
                + (generation == null ? "" : ",\"currentGeneration\":" + generation) + "}";
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"p5-capacity\",\"method\":\"GetTask\",\"params\":"
                + params + "}";
        return HttpRequest.newBuilder().uri(URI.create(transportUrl() + "/"))
                .header("Content-Type", "application/json").header("A2A-Version", "1.1")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private byte[] requestBytes(String taskId, long generation) {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"p5-disconnect\",\"method\":\"GetTask\",\"params\":{\"id\":\""
                + taskId + "\",\"currentGeneration\":" + generation + "}}";
        String request = "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                + "A2A-Version: 1.1\r\nConnection: close\r\nContent-Length: "
                + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + body;
        return request.getBytes(StandardCharsets.UTF_8);
    }

    private boolean awaitAdmission(int expected, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (pollAdmission.admittedCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        return pollAdmission.admittedCount() == expected;
    }

    private boolean awaitBlockedCallDisconnect(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while ((!barrierTaskStore.blockedCallDisconnected() || !barrierTaskStore.blockedCallCancelled())
                && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        return barrierTaskStore.blockedCallDisconnected() && barrierTaskStore.blockedCallCancelled();
    }
}
