package org.a2aproject.sdk.client.transport.jsonrpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * P4-T07 C1: JSON-RPC client transport passes {@code lastSeenGeneration} for cursor observation under 1.1.
 */
class JSONRPCCursorTransportTest {

    private HttpServer server;
    private ExecutorService serverExecutor;
    private final List<JsonObject> requests = new CopyOnWriteArrayList<>();
    private volatile CountDownLatch requestLatch = new CountDownLatch(1);

    @BeforeEach
    void setUp() throws IOException {
        requests.clear();
        requestLatch = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        serverExecutor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (!body.isBlank()) {
            requests.add(JsonParser.parseString(body).getAsJsonObject());
            requestLatch.countDown();
        }
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(": started\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    private String serverUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void observeSendsLastSeenGenerationOnWire() throws Exception {
        JSONRPCTransport transport = new JSONRPCTransport(serverUrl(), "1.1");

        TransportObservation observation = transport.observe(
                new ObserveTaskParams("task-1", 4L, null), SpiCallOptions.defaults(), null);

        assertNotNull(observation);
        assertTrue(requestLatch.await(5, TimeUnit.SECONDS));
        assertEquals(1, requests.size());
        JsonObject req = requests.get(0);
        assertEquals("SubscribeToTask", req.get("method").getAsString());
        JsonObject params = req.getAsJsonObject("params");
        assertEquals("task-1", params.get("id").getAsString());
        assertEquals("4", params.get("lastSeenGeneration").getAsString());

        observation.cancel();
        transport.close();
    }

    @Test
    void observeWithoutCursorSendsNoLastSeenGeneration() throws Exception {
        JSONRPCTransport transport = new JSONRPCTransport(serverUrl(), "1.1");

        TransportObservation observation = transport.observe(
                new ObserveTaskParams("task-1", null, null), SpiCallOptions.defaults(), null);

        assertNotNull(observation);
        assertTrue(requestLatch.await(5, TimeUnit.SECONDS));
        assertEquals(1, requests.size());
        JsonObject req = requests.get(0);
        assertEquals("SubscribeToTask", req.get("method").getAsString());
        JsonObject params = req.getAsJsonObject("params");
        assertEquals("task-1", params.get("id").getAsString());
        assertFalse(params.has("lastSeenGeneration"));

        observation.cancel();
        transport.close();
    }

    @Test
    void observeWithOneZeroTransportFails() throws Exception {
        JSONRPCTransport transport = new JSONRPCTransport(serverUrl(), "1.0");

        assertThrows(UnsupportedOperationException.class, () ->
                transport.observe(new ObserveTaskParams("task-1", 4L, null), SpiCallOptions.defaults(), null));

        transport.close();
    }
}
