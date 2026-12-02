package org.a2aproject.sdk.client.transport.jsonrpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportCall;
import org.a2aproject.sdk.client.transport.spi.TransportResult;
import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * P4-T06 C1-C3: the JSON-RPC transport carries {@code currentGeneration} and an explicit webhook delivery version
 * for a selected 1.1 transport, and bounds a long-poll with the opening deadline it is given.
 */
class JSONRPCLongPollTransportTest {

    private HttpServer server;
    private final List<JsonObject> requests = new CopyOnWriteArrayList<>();
    private volatile Function<JsonObject, String> reply = body -> "";
    private volatile long replyDelayMillis;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    // C1: currentGeneration on the wire

    @Test
    void getTaskDecodedSendsCurrentGeneration() throws Exception {
        reply = body -> result(body, taskJson("task-1", 5));
        JSONRPCTransport transport = new JSONRPCTransport(serverUrl(), "1.1");

        TransportResult<Task> read = transport.getTaskDecoded(
                new TaskQueryParams("task-1", null, null, 4L, null), null);

        assertEquals(5L, read.value().generation());
        JsonObject params = requests.get(0).getAsJsonObject("params");
        assertEquals("GetTask", requests.get(0).get("method").getAsString());
        assertEquals("4", params.get("currentGeneration").getAsString());
        transport.close();
    }

    @Test
    void getTaskAsyncSendsCurrentGenerationAndAnOmittedValueStaysOmitted() throws Exception {
        reply = body -> result(body, taskJson("task-1", 5));
        JSONRPCTransport transport = new JSONRPCTransport(serverUrl(), "1.1");

        TransportCall<TransportResult<Task>> withGeneration = transport.getTaskAsync(
                new TaskQueryParams("task-1", null, null, 0L, null), SpiCallOptions.defaults(), null);
        withGeneration.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        TransportCall<TransportResult<Task>> without = transport.getTaskAsync(
                new TaskQueryParams("task-1"), SpiCallOptions.defaults(), null);
        without.result().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertEquals("0", requests.get(0).getAsJsonObject("params").get("currentGeneration").getAsString(),
                "generation zero is a value, not an absent field");
        assertFalse(requests.get(1).getAsJsonObject("params").has("currentGeneration"));
        transport.close();
    }

    // C2: explicit delivery version on the wire (selected 1.1)

    @Test
    void anExplicitDeliveryVersionIsSentForCreateConfigAndRoundTripsFromTheAnswer() throws Exception {
        reply = body -> result(body, body.getAsJsonObject("params").deepCopy());
        JSONRPCTransport transport = new JSONRPCTransport(serverUrl(), "1.1");

        TaskPushNotificationConfig created = transport.createTaskPushNotificationConfiguration(
                new TaskPushNotificationConfig("cfg", "task-1", "https://example.com/hook", null, null, null, "1.1"),
                null);

        assertEquals("1.1", requests.get(0).getAsJsonObject("params").get("protocolVersion").getAsString());
        assertEquals("1.1", created.protocolVersion());
        transport.close();
    }

    @Test
    void anExplicitDeliveryVersionInASendConfigurationIsSentForUnarySend() throws Exception {
        reply = body -> result(body, "{\"task\":" + taskJson("task-1", 2) + "}");
        JSONRPCTransport transport = new JSONRPCTransport(serverUrl(), "1.1");
        TaskPushNotificationConfig versioned = new TaskPushNotificationConfig(null, null, "https://example.com/hook",
                null, null, null, "1.1");
        Message message = Message.builder().messageId("m-1").taskId("task-1").role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart("hello"))).build();
        SendInputParams input = SendInputParams.builder().message(message)
                .configuration(MessageSendConfiguration.builder().taskPushNotificationConfig(versioned).build())
                .build();

        transport.sendInput(input, SpiCallOptions.defaults(), null).result().toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

        JsonObject configuration = requests.get(0).getAsJsonObject("params").getAsJsonObject("configuration");
        assertEquals("1.1", configuration.getAsJsonObject("taskPushNotificationConfig")
                .get("protocolVersion").getAsString());
        transport.close();
    }

    // C3: the opening deadline bounds the long-poll

    @Test
    void aPollThatTheServerAnswersInsideTheDeadlineReturnsTheTask() throws Exception {
        replyDelayMillis = 250;
        reply = body -> result(body, taskJson("task-1", 4));
        JSONRPCTransport transport = new JSONRPCTransport(serverUrl(), "1.1");
        SpiCallOptions options = new SpiCallOptions(Instant.now().plus(Duration.ofSeconds(5)),
                SpiCallOptions.DEFAULT_MAX_BUFFERED_FRAMES, SpiCallOptions.DEFAULT_MAX_BUFFERED_BYTES);

        TransportResult<Task> answered = transport.getTaskAsync(
                new TaskQueryParams("task-1", null, null, 4L, null), options, null)
                .result().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertEquals(4L, answered.value().generation());
        transport.close();
    }

    @Test
    void aPollThatOutlivesItsDeadlineFailsWithATypedTimeoutInsteadOfWaitingForever() throws Exception {
        replyDelayMillis = 2_000;
        reply = body -> result(body, taskJson("task-1", 4));
        JSONRPCTransport transport = new JSONRPCTransport(serverUrl(), "1.1");
        SpiCallOptions options = new SpiCallOptions(Instant.now().plus(Duration.ofMillis(300)),
                SpiCallOptions.DEFAULT_MAX_BUFFERED_FRAMES, SpiCallOptions.DEFAULT_MAX_BUFFERED_BYTES);
        long started = System.nanoTime();

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> transport.getTaskAsync(new TaskQueryParams("task-1", null, null, 4L, null), options, null)
                        .result().toCompletableFuture().get(5, TimeUnit.SECONDS));

        assertInstanceOf(A2AClientException.class, failure.getCause());
        assertTrue(failure.getCause().getMessage().contains("deadline"),
                () -> "message should name the deadline: " + failure.getCause().getMessage());
        assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 1_800,
                "the local deadline must end the call before the peer answers");
        transport.close();
    }

    @Test
    void theLongPollDefaultDeadlineExceedsTheServerDefaultMaximumWaitWithAMargin() {
        // The server default maxWait is 30 s (LongPollWaiters.Limits.defaults); a poll that waits the whole
        // maximum must still be answered, not timed out, so the client deadline is well above it.
        Duration serverDefaultMaxWait = Duration.ofSeconds(30);
        Duration margin = Duration.between(Instant.now().plus(serverDefaultMaxWait),
                SpiCallOptions.longPoll().openingDeadline());
        assertTrue(margin.compareTo(Duration.ofSeconds(20)) > 0, () -> "margin above the server maximum: " + margin);
        assertEquals(SpiCallOptions.DEFAULT_MAX_BUFFERED_FRAMES, SpiCallOptions.longPoll().maxBufferedFrames());
    }

    private String serverUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        JsonObject body = JsonParser.parseString(
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        requests.add(body.deepCopy());
        long delay = replyDelayMillis;
        if (delay > 0) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] bytes = reply.apply(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        try {
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        } catch (IOException clientGone) {
            // The client abandoned the call at its deadline.
        } finally {
            exchange.close();
        }
    }

    private static String result(JsonObject request, Object result) {
        JsonObject envelope = new JsonObject();
        envelope.addProperty("jsonrpc", "2.0");
        envelope.add("id", request.get("id").deepCopy());
        envelope.add("result", result instanceof JsonObject json ? json : JsonParser.parseString(result.toString()));
        return envelope.toString();
    }

    private static String taskJson(String id, long generation) {
        try {
            return JsonUtil.toJson(new Task(id, "ctx-" + id, new TaskStatus(TaskState.TASK_STATE_WORKING),
                    List.of(), List.of(), Map.of(), generation, List.of()));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
