package org.a2aproject.sdk.tests.multiversion.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import jakarta.inject.Inject;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import org.a2aproject.sdk.client.ClientBuilder;
import org.a2aproject.sdk.client.http.vertx.VertxA2AHttpClient;
import org.a2aproject.sdk.client.transport.rest.RestTransport;
import org.a2aproject.sdk.client.transport.rest.RestTransportConfigBuilder;
import org.a2aproject.sdk.server.apps.common.Phase4ScenarioSupport;
import org.a2aproject.sdk.server.apps.common.Phase5WaiterRegistrationProbe;
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
import org.a2aproject.sdk.server.common.quarkus.ReferenceLongPollAdmission;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * P4-T09 (T08 review carry-over): the long-poll capacity error on the real REST wire. With
 * {@code a2a.long-poll.max-waiters=1} one waiter fills the registry. The next poll fails at once with the transport's
 * own HTTP 500 {@code INTERNAL} (by decision there is no spec error for "busy", see the P4-T03 handoff), the held
 * waiter is unaffected, and the waiter count returns to 0 when it ends.
 */
@QuarkusTest
@TestProfile(Phase4RESTLongPollCapacityTest.CapacityOneProfile.class)
public class Phase4RESTLongPollCapacityTest extends Phase4ScenarioSupport {

    /** The Phase 3 REST profile with a registry that holds a single waiter. */
    public static class CapacityOneProfile extends Phase3RestTestProfile {
        @Override
        protected List<String> extraAlternatives() {
            List<String> alternatives = new ArrayList<>(super.extraAlternatives());
            alternatives.add(Phase5MixedTransportAgentCardProducer.class.getName());
            return alternatives;
        }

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
    Phase5BarrierTaskStore barrierTaskStore;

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
    protected int longPollWaiterCount() {
        return waitersOf(requestHandler);
    }

    @Test
    public void aFullRegistryAnswersTheSecondPollWithHttp500AndFreesItsCapacityAgain() throws Exception {
        Task base = createWorkingTask();
        HttpClient http = HttpClient.newHttpClient();
        HttpRequest atHead = poll(base.id(), base.generation());

        // The first poll takes the only slot.
        CompletableFuture<HttpResponse<String>> held = http.sendAsync(atHead, HttpResponse.BodyHandlers.ofString());
        assertTrue(awaitWaiters(1, 3000), "the first poll must hold the only waiter slot");

        long start = System.nanoTime();
        HttpResponse<String> full = http.send(atHead, HttpResponse.BodyHandlers.ofString());
        long elapsed = elapsedSince(start);
        assertEquals(500, full.statusCode(), full.body());
        JsonObject error = JsonParser.parseString(full.body()).getAsJsonObject().getAsJsonObject("error");
        assertEquals("INTERNAL", error.get("status").getAsString(), full.body());
        assertTrue(error.get("message").getAsString().contains("Too many concurrent long-poll requests"),
                "the capacity message must reach the client: " + full.body());
        assertTrue(elapsed < MAX_WAIT_MILLIS - 1000, "a full registry fails at once, it does not wait: " + elapsed);
        assertEquals(1, longPollWaiterCount(), "the rejected poll registers nothing and the held waiter stays");
        assertFalse(held.isDone(), "the held poll is unaffected by the rejected one");

        // Commit an update: the held waiter is woken, and the count returns to zero.
        assertNull(observe(open("1.1", false, false), input(base, "p4-cap-wake", "phase3:work", null)).failure());
        HttpResponse<String> woken = held.get(MAX_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        assertEquals(200, woken.statusCode(), woken.body());
        assertTrue(JsonParser.parseString(woken.body()).getAsJsonObject().get("generation").getAsLong()
                > base.generation(), "the commit woke the held poll: " + woken.body());
        assertTrue(awaitWaiters(0, 3000), "the waiter count must return to 0");

        // The slot is free again: a new poll registers and ends at the maximum wait.
        Task current = storedTask(base.id());
        assertNotNull(current);
        CompletableFuture<HttpResponse<String>> again = http.sendAsync(poll(base.id(), current.generation()),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(awaitWaiters(1, 3000), "the freed slot must be usable");
        HttpResponse<String> unchanged = again.get(MAX_WAIT_MILLIS + 6000, TimeUnit.MILLISECONDS);
        assertEquals(200, unchanged.statusCode(), unchanged.body());
        assertTrue(awaitWaiters(0, 3000), "no waiter may be left behind");
    }

    @Test
    public void blockedInitialReadUsesTheLaneAndDisconnectBeforeRegistrationPreservesWorkerContext() throws Exception {
        Task base = createWorkingTask();
        Phase5WaiterRegistrationProbe registrations = Phase5WaiterRegistrationProbe.install(requestHandler, base.id());
        barrierTaskStore.blockNextSnapshot(base.id());
        Socket disconnected = null;
        try {
            disconnected = new Socket("localhost", 8081);
            OutputStream output = disconnected.getOutputStream();
            output.write(("GET /tasks/" + base.id() + "?currentGeneration=" + base.generation()
                    + " HTTP/1.1\r\nHost: localhost\r\nA2A-Version: 1.1\r\nConnection: close\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            output.flush();
            assertTrue(barrierTaskStore.awaitBlockedRead(5, TimeUnit.SECONDS), "the initial authority read is blocked");
            assertEquals(1, pollAdmission.admittedCount());
            assertEquals(0, longPollWaiterCount(), "the waiter is not registered until the blocked read returns");

            int resolutionsBeforeInvalidHistory = Phase5MixedTransportAgentCardProducer.RESOLUTIONS.get();
            HttpResponse<String> invalidHistory = HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                    .uri(URI.create(transportUrl() + "/tasks/" + base.id() + "?historyLength=-1&currentGeneration="
                            + base.generation()))
                    .header("A2A-Version", "1.1").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(422, invalidHistory.statusCode(), invalidHistory.body());
            assertTrue(invalidHistory.body().contains("Invalid history length"), invalidHistory.body());
            assertEquals(resolutionsBeforeInvalidHistory + 1,
                    Phase5MixedTransportAgentCardProducer.RESOLUTIONS.get(),
                    "a dynamic card resolver is not retried after guarded validation fails");

            HttpResponse<String> malformedHistory = HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                    .uri(URI.create(transportUrl() + "/tasks/" + base.id() + "?historyLength=abc&currentGeneration="
                            + base.generation()))
                    .header("A2A-Version", "1.1").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(422, malformedHistory.statusCode(), malformedHistory.body());
            assertTrue(malformedHistory.body().contains("bad historyLength"), malformedHistory.body());
            assertEquals(resolutionsBeforeInvalidHistory + 1,
                    Phase5MixedTransportAgentCardProducer.RESOLUTIONS.get(),
                    "malformed history is rejected before card resolution");

            HttpResponse<String> invalid = HttpClient.newHttpClient().send(poll(base.id(), -1),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(422, invalid.statusCode(), invalid.body());
            assertTrue(invalid.body().contains("INVALID_PARAMS"), invalid.body());

            HttpResponse<String> refused = HttpClient.newHttpClient().send(poll(base.id(), base.generation()),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(500, refused.statusCode(), refused.body());
            assertTrue(refused.body().contains("Too many concurrent long-poll requests"), refused.body());

            HttpResponse<String> ordinary = HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                    .uri(URI.create(transportUrl() + "/tasks/" + base.id()))
                    .header("A2A-Version", "1.1").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ordinary.statusCode(), ordinary.body());

            disconnected.close();
            assertTrue(awaitBlockedCallDisconnect(5000),
                    "this request's retained request-scoped evidence records its response close");
            assertTrue(barrierTaskStore.blockedCallCancelled(), "cancellation reached this call before releasing its worker");
            assertEquals(1, pollAdmission.admittedCount(), "the worker keeps its permit while the read is blocked");
            assertEquals(0, longPollWaiterCount(), "the cancelled request has not registered a waiter");
            assertEquals(0, barrierTaskStore.blockedCallDestructions(),
                    "the request context remains alive while the initial read is blocked");
            barrierTaskStore.releaseBlockedRead();
            assertTrue(barrierTaskStore.awaitReadExit(5, TimeUnit.SECONDS),
                    "the worker retains its request-scoped context through exit");
            assertTrue(awaitAdmission(0, 5000), "the admission permit is released after the worker exits");
            assertTrue(awaitWaiters(0, 3000), "a disconnect before waiter registration leaves no waiter");
            assertTrue(barrierTaskStore.contextWasPreserved(), "request-scoped state remains valid through worker exit");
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
    public void restAndJsonRpcFrontDoorsShareTheSameProcessAdmissionLane() throws Exception {
        Task base = createWorkingTask();
        barrierTaskStore.blockNextSnapshot(base.id());
        Socket heldRestPoll = new Socket("localhost", 8081);
        try {
            OutputStream output = heldRestPoll.getOutputStream();
            output.write(("GET /tasks/" + base.id() + "?currentGeneration=" + base.generation()
                    + " HTTP/1.1\r\nHost: localhost\r\nA2A-Version: 1.1\r\nConnection: close\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            output.flush();
            assertTrue(barrierTaskStore.awaitBlockedRead(5, TimeUnit.SECONDS), "the REST initial read is blocked");
            assertEquals(1, pollAdmission.admittedCount());

            String body = "{\"jsonrpc\":\"2.0\",\"id\":\"p5-mixed\",\"method\":\"GetTask\",\"params\":"
                    + "{\"id\":\"" + base.id() + "\",\"currentGeneration\":" + base.generation() + "}}";
            HttpResponse<String> refusedJsonRpc = HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                    .uri(URI.create(transportUrl() + "/"))
                    .header("Content-Type", "application/json").header("A2A-Version", "1.1")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            JsonObject response = JsonParser.parseString(refusedJsonRpc.body()).getAsJsonObject();
            assertEquals(-32603, response.getAsJsonObject("error").get("code").getAsInt(), response.toString());
            assertTrue(response.getAsJsonObject("error").get("message").getAsString()
                    .contains("Too many concurrent long-poll requests"), response.toString());
            assertEquals(1, pollAdmission.admittedCount(), "the refused JSON-RPC request owns no permit");

            HttpResponse<String> ordinary = HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                    .uri(URI.create(transportUrl() + "/tasks/" + base.id()))
                    .header("A2A-Version", "1.1").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ordinary.statusCode(), ordinary.body());
        } finally {
            heldRestPoll.close();
            barrierTaskStore.releaseBlockedRead();
        }
        assertTrue(barrierTaskStore.awaitReadExit(5, TimeUnit.SECONDS));
        assertTrue(awaitAdmission(0, 5000));
        assertTrue(awaitWaiters(0, 3000));
        assertTrue(barrierTaskStore.contextWasPreserved());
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

    private HttpRequest poll(String taskId, long currentGeneration) {
        return HttpRequest.newBuilder()
                .uri(URI.create(transportUrl() + "/tasks/" + taskId + "?currentGeneration=" + currentGeneration))
                .header("A2A-Version", "1.1").GET().build();
    }
}
