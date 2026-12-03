package org.a2aproject.sdk.client.transport.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.util.JsonFormat;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.a2aproject.sdk.client.http.JdkA2AHttpClient;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportCall;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.TransportResult;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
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
 * P4-T08 C1-C4 (REST): the transport carries {@code currentGeneration} and an explicit webhook delivery version for
 * a selected 1.1 transport, and bounds a long-poll with the opening deadline it is given.
 */
class RestLongPollTransportTest {

    private record Request(String method, String path, String query, String body) {
    }

    private HttpServer server;
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private volatile Function<Request, String> reply = request -> "";
    private volatile String replyContentType = "application/json";
    private volatile long replyDelayMillis;
    private final CountDownLatch peerLostTheClient = new CountDownLatch(1);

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
        reply = request -> taskJson("task-1", 5);
        RestTransport transport = transport("1.1");

        TransportResult<Task> read = transport.getTaskDecoded(
                new TaskQueryParams("task-1", null, null, 4L, null), null);

        assertEquals(5L, read.value().generation());
        assertEquals("GET", requests.get(0).method());
        assertEquals("/tasks/task-1", requests.get(0).path());
        assertEquals("currentGeneration=4", requests.get(0).query());
        transport.close();
    }

    @Test
    void getTaskAsyncSendsCurrentGenerationAndAnOmittedValueStaysOmitted() throws Exception {
        reply = request -> taskJson("task-1", 5);
        RestTransport transport = transport("1.1");

        transport.getTaskAsync(new TaskQueryParams("task-1", 2, null, 0L, 3), SpiCallOptions.defaults(), null)
                .result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        transport.getTaskAsync(new TaskQueryParams("task-1"), SpiCallOptions.defaults(), null)
                .result().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertTrue(requests.get(0).query().contains("currentGeneration=0"),
                "generation zero is a value, not an absent parameter: " + requests.get(0).query());
        assertTrue(requests.get(0).query().contains("historyLength=2"));
        assertTrue(requests.get(0).query().contains("timelineLength=3"));
        assertFalse(String.valueOf(requests.get(1).query()).contains("currentGeneration"));
        transport.close();
    }

    @Test
    void selectedOneZeroStillRejectsDecodedReadsLocallyBeforeAnyRequest() {
        RestTransport transport = transport("1.0");

        assertThrows(UnsupportedOperationException.class, () -> transport.getTaskDecoded(
                new TaskQueryParams("task-1", null, null, 4L, null), null));
        assertThrows(UnsupportedOperationException.class, () -> transport.getTaskAsync(
                new TaskQueryParams("task-1", null, null, 4L, null), SpiCallOptions.defaults(), null));
        assertEquals(0, requests.size());
        transport.close();
    }

    // C3: explicit delivery version on the wire (selected 1.1)

    @Test
    void anExplicitDeliveryVersionIsSentForCreateConfigAndRoundTripsFromTheAnswer() throws Exception {
        reply = request -> request.body();
        RestTransport transport = transport("1.1");

        TaskPushNotificationConfig created = transport.createTaskPushNotificationConfiguration(
                new TaskPushNotificationConfig("cfg", "task-1", "https://example.com/hook", null, null, null, "1.1"),
                null);

        assertEquals("POST", requests.get(0).method());
        assertEquals("/tasks/task-1/pushNotificationConfigs", requests.get(0).path());
        assertEquals("1.1", JsonParser.parseString(requests.get(0).body()).getAsJsonObject()
                .get("protocolVersion").getAsString());
        assertEquals("1.1", created.protocolVersion());
        transport.close();
    }

    @Test
    void anExplicitDeliveryVersionInASendConfigurationIsSentForUnaryAndStreamingSend() throws Exception {
        reply = request -> request.path().endsWith(":stream") ? "" : sendResponseJson("task-1", 2);
        RestTransport transport = transport("1.1");
        SendInputParams input = versionedInput();

        transport.sendInput(input, SpiCallOptions.defaults(), null).result().toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
        replyContentType = "text/event-stream";
        TransportObservation streamed = transport.streamInput(input, SpiCallOptions.defaults(), null);
        streamed.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertEquals("/message:send", requests.get(0).path());
        assertEquals("/message:stream", requests.get(1).path());
        for (Request sent : requests) {
            JsonObject configuration = JsonParser.parseString(sent.body()).getAsJsonObject()
                    .getAsJsonObject("configuration");
            assertEquals("1.1", configuration.getAsJsonObject("taskPushNotificationConfig")
                    .get("protocolVersion").getAsString(), sent.path());
        }
        transport.close();
    }

    // C4: the opening deadline bounds the long-poll

    @Test
    void aPollThatTheServerAnswersInsideTheDeadlineReturnsTheTask() throws Exception {
        replyDelayMillis = 250;
        reply = request -> taskJson("task-1", 4);
        RestTransport transport = transport("1.1");
        SpiCallOptions options = deadline(Duration.ofSeconds(5));

        TransportResult<Task> answered = transport.getTaskAsync(
                new TaskQueryParams("task-1", null, null, 4L, null), options, null)
                .result().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertEquals(4L, answered.value().generation());
        transport.close();
    }

    @Test
    void aPollThatOutlivesItsDeadlineFailsWithATypedTimeoutAndDropsTheConnection() throws Exception {
        replyDelayMillis = 2_000;
        reply = request -> taskJson("task-1", 4);
        RestTransport transport = transport("1.1");
        SpiCallOptions options = deadline(Duration.ofMillis(300));
        long started = System.nanoTime();

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> transport.getTaskAsync(new TaskQueryParams("task-1"), options, null)
                        .result().toCompletableFuture().get(5, TimeUnit.SECONDS));

        assertInstanceOf(A2AClientException.class, failure.getCause());
        assertTrue(failure.getCause().getMessage().contains("deadline"),
                () -> "message should name the deadline: " + failure.getCause().getMessage());
        assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 1_800,
                "the local deadline must end the call before the peer answers");
        assertTrue(peerLostTheClient.await(5, TimeUnit.SECONDS),
                "expiry must cancel the HTTP call so the server sees the client go away");
        transport.close();
    }

    @Test
    void aCancelledPollReleasesTheConnectionWithoutAnotherRequest() throws Exception {
        replyDelayMillis = 1_000;
        reply = request -> taskJson("task-1", 4);
        RestTransport transport = transport("1.1");

        TransportCall<TransportResult<Task>> call = transport.getTaskAsync(
                new TaskQueryParams("task-1", null, null, 4L, null), SpiCallOptions.longPoll(), null);
        long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (requests.isEmpty() && System.nanoTime() < waitUntil) {
            Thread.sleep(10);
        }
        assertEquals(1, requests.size(), "the poll must reach the server before it is cancelled");
        call.cancel();

        assertTrue(peerLostTheClient.await(5, TimeUnit.SECONDS), "cancelling must detach the HTTP read");
        assertThrows(ExecutionException.class, () -> call.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(1, requests.size());
        transport.close();
    }

    private static SpiCallOptions deadline(Duration after) {
        return new SpiCallOptions(Instant.now().plus(after), SpiCallOptions.DEFAULT_MAX_BUFFERED_FRAMES,
                SpiCallOptions.DEFAULT_MAX_BUFFERED_BYTES);
    }

    private static SendInputParams versionedInput() {
        TaskPushNotificationConfig versioned = new TaskPushNotificationConfig(null, null, "https://example.com/hook",
                null, null, null, "1.1");
        Message message = Message.builder().messageId("m-1").taskId("task-1").role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart("hello"))).build();
        return SendInputParams.builder().message(message)
                .configuration(MessageSendConfiguration.builder().taskPushNotificationConfig(versioned).build())
                .build();
    }

    private RestTransport transport(String version) {
        AgentInterface descriptor = new AgentInterface("HTTP+JSON",
                "http://127.0.0.1:" + server.getAddress().getPort(), null, version);
        AgentCard card = AgentCard.builder().name("test").description("test").version("1")
                .supportedInterfaces(List.of(descriptor))
                .capabilities(AgentCapabilities.builder().build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of()).build();
        return new RestTransport(new JdkA2AHttpClient(), card, descriptor, null);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Request request = new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestURI().getQuery(), body);
        requests.add(request);
        long delay = replyDelayMillis;
        if (delay > 0) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        // A delayed reply is padded with insignificant whitespace: a few bytes written to a socket that the peer
        // already closed can be swallowed by the kernel, a large body cannot, so the server reliably sees the loss.
        String answer = reply.apply(request);
        if (delay > 0) {
            answer = answer + " ".repeat(8 * 1024 * 1024);
        }
        byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", replyContentType);
        try {
            exchange.sendResponseHeaders(200, bytes.length == 0 ? -1 : bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
                output.flush();
            }
        } catch (IOException clientGone) {
            peerLostTheClient.countDown();
        } finally {
            exchange.close();
        }
    }

    private static Task task(String id, long generation) {
        return new Task(id, "ctx-" + id, new TaskStatus(TaskState.TASK_STATE_WORKING),
                List.of(), List.of(), Map.of(), generation, List.of());
    }

    private static String taskJson(String id, long generation) {
        try {
            return JsonFormat.printer().omittingInsignificantWhitespace()
                    .print(ProtoUtils.ToProto.task(task(id, generation)));
        } catch (com.google.protobuf.InvalidProtocolBufferException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String sendResponseJson(String id, long generation) {
        try {
            return JsonFormat.printer().omittingInsignificantWhitespace().print(
                    org.a2aproject.sdk.grpc.SendMessageResponse.newBuilder()
                            .setTask(ProtoUtils.ToProto.task(task(id, generation))));
        } catch (com.google.protobuf.InvalidProtocolBufferException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
