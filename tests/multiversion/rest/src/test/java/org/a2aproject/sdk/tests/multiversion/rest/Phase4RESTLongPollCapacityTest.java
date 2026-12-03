package org.a2aproject.sdk.tests.multiversion.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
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
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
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

    private HttpRequest poll(String taskId, long currentGeneration) {
        return HttpRequest.newBuilder()
                .uri(URI.create(transportUrl() + "/tasks/" + taskId + "?currentGeneration=" + currentGeneration))
                .header("A2A-Version", "1.1").GET().build();
    }
}
