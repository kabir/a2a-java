package org.a2aproject.sdk.client.transport.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.util.JsonFormat;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.a2aproject.sdk.client.http.JdkA2AHttpClient;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallInterceptor;
import org.a2aproject.sdk.client.transport.spi.interceptors.PayloadAndHeaders;
import org.a2aproject.sdk.grpc.mapper.TaskMessageUpdateEventMapper;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.spec.A2AClientHTTPError;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskGenerationMismatchError;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.TimelineEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Controlled REST peer evidence for the no-cursor {@code observe} companion added in P3-T18, including peers a correct
 * server must never emulate (generation zero, equal consecutive generations) and the HTTP 409 mapping rule: a typed
 * mismatch requires the protocol detail, never the status alone. The peer is not a substitute for the real server path;
 * see {@code RestMutationTest}. The transport reports frames faithfully; the reducer and the Client-owned
 * reliability registry (client/base) judge and taint them.
 */
class ClientGenerationTest {

    private static final String MISMATCH_BODY = "{\"error\":{\"code\":409,\"message\":\"generation mismatch\","
            + "\"details\":[{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\","
            + "\"reason\":\"TASK_GENERATION_MISMATCH\",\"metadata\":{\"taskId\":\"task-409\"}}]}}";

    private HttpServer server;
    private volatile Reply reply = Reply.sse("");
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private volatile CountDownLatch heldOpen;
    private final CountDownLatch released = new CountDownLatch(1);
    private final CountDownLatch peerSawDisconnect = new CountDownLatch(1);

    private record Request(String method, String path, String query, Headers headers, String body) {
    }

    private record Reply(int status, String contentType, String body) {
        static Reply sse(String... events) {
            StringBuilder body = new StringBuilder();
            for (String event : events) {
                body.append("data: ").append(event).append("\n\n");
            }
            return new Reply(200, "text/event-stream", body.toString());
        }

        static Reply json(int status, String body) {
            return new Reply(status, "application/json", body);
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void tearDown() {
        released.countDown();
        server.stop(0);
    }

    @Test
    void observeWithoutCursorSendsOneGetSubscribeAndDeliversKnownFramesOverOneStream() throws Exception {
        reply = Reply.sse(stream(task("task-observe", "context-observe", 1)),
                stream(status("task-observe", "context-observe", 2)));

        RestTransport selected = transport("1.1");
        List<TransportFrame> frames = new CopyOnWriteArrayList<>();
        TransportObservation observation = selected.observe(new ObserveTaskParams("task-observe", null, null),
                SpiCallOptions.defaults(), null);
        assertTrue(collect(observation, frames).await(5, TimeUnit.SECONDS));

        assertEquals(TransportEnd.Kind.COMPLETED,
                observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
        assertEquals(2, frames.size());
        assertInstanceOf(Task.class, frames.get(0).event());
        assertEquals(1L, ((Task) frames.get(0).event()).generation());
        assertEquals(2L, assertInstanceOf(TaskStatusUpdateEvent.class, frames.get(1).event()).generation());
        assertEquals(1, requests.size(), "one observation is exactly one request");
        Request sent = requests.get(0);
        assertEquals("GET", sent.method());
        assertEquals("/tasks/task-observe:subscribe", sent.path());
        assertFalse(String.valueOf(sent.query()).contains("lastSeenGeneration"),
                "A no-cursor observation must not send a generation cursor");
        assertEquals("1.1", sent.headers().getFirst("A2A-Version"));
        selected.close();
    }

    @Test
    void observeUsesTheTenantPathAndKeepsAnUnknownFrameAsSkippedEvidenceBetweenKnownFrames() throws Exception {
        reply = Reply.sse(stream(task("task-tenant", "context-tenant", 1)), "{\"futureEvent\":{\"payload\":true}}",
                stream(status("task-tenant", "context-tenant", 2)));

        RestTransport selected = transport("1.1");
        List<TransportFrame> frames = new CopyOnWriteArrayList<>();
        TransportObservation observation = selected.observe(new ObserveTaskParams("task-tenant", null, "tenant-a"),
                SpiCallOptions.defaults(), null);
        assertTrue(collect(observation, frames).await(5, TimeUnit.SECONDS));

        assertEquals("/tenant-a/tasks/task-tenant:subscribe", requests.get(0).path());
        assertEquals(3, frames.size());
        assertInstanceOf(Task.class, frames.get(0).event());
        assertTrue(frames.get(1).unknownSkipped());
        assertNull(frames.get(1).event(), "an unknown variant is skipped evidence, never a fabricated event");
        assertInstanceOf(TaskStatusUpdateEvent.class, frames.get(2).event());
        selected.close();
    }

    @Test
    void invalidGenerationPeersAreReportedFaithfullyForTheReducerToTaint() throws Exception {
        // A correct server never sends generation zero or equal consecutive generations; the transport must not
        // normalise them away, because the Client-owned reliability registry needs to see them.
        reply = Reply.sse(stream(task("task-bad", "context-bad", 0)),
                stream(messageUpdate("task-bad", "context-bad", 2, "m2")),
                stream(messageUpdate("task-bad", "context-bad", 2, "m3")));

        RestTransport selected = transport("1.1");
        List<TransportFrame> frames = new CopyOnWriteArrayList<>();
        TransportObservation observation = selected.observe(new ObserveTaskParams("task-bad", null, null),
                SpiCallOptions.defaults(), null);
        assertTrue(collect(observation, frames).await(5, TimeUnit.SECONDS));

        assertEquals(3, frames.size());
        assertEquals(0L, ((Task) frames.get(0).event()).generation());
        TaskMessageUpdateEvent first = assertInstanceOf(TaskMessageUpdateEvent.class, frames.get(1).event());
        TaskMessageUpdateEvent second = assertInstanceOf(TaskMessageUpdateEvent.class, frames.get(2).event());
        assertEquals(first.generation(), second.generation());
        selected.close();
    }

    @Test
    void anInStreamHttpErrorEnvelopeFailsTheObservationWithItsTypedErrorAndIsNotAStreamError() throws Exception {
        reply = Reply.sse(stream(task("task-in-stream", "context-in-stream", 1)), MISMATCH_BODY);

        RestTransport selected = transport("1.1");
        List<TransportFrame> frames = new CopyOnWriteArrayList<>();
        TransportObservation observation = selected.observe(new ObserveTaskParams("task-in-stream", null, null),
                SpiCallOptions.defaults(), null);
        assertTrue(collect(observation, frames).await(5, TimeUnit.SECONDS));

        TransportEnd end = observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportEnd.Kind.FAILED, end.kind());
        assertTrue(hasCause(end.cause(), TaskGenerationMismatchError.class), String.valueOf(end.cause()));
        assertEquals(1, frames.size(), "only the frame before the error is delivered");
        selected.close();
    }

    @Test
    void int64GenerationsBeyondDoublePrecisionSurviveTheStringEncodingExactly() throws Exception {
        long beyondDouble = 9_007_199_254_740_993L;
        reply = Reply.sse(stream(task("task-int64", "context-int64", beyondDouble)),
                stream(status("task-int64", "context-int64", beyondDouble + 1)));

        RestTransport selected = transport("1.1");
        List<TransportFrame> frames = new CopyOnWriteArrayList<>();
        TransportObservation observation = selected.observe(new ObserveTaskParams("task-int64", null, null),
                SpiCallOptions.defaults(), null);
        assertTrue(collect(observation, frames).await(5, TimeUnit.SECONDS));

        assertEquals(2, frames.size());
        assertEquals(beyondDouble, ((Task) frames.get(0).event()).generation());
        assertEquals(beyondDouble + 1, assertInstanceOf(TaskStatusUpdateEvent.class, frames.get(1).event()).generation());
        selected.close();
    }

    @Test
    void aMalformedKnownFrameFailsTheObservationInsteadOfBecomingSkippedEvidence() throws Exception {
        reply = Reply.sse("{\"message\":{\"messageId\":\"m\"}}");

        RestTransport selected = transport("1.1");
        TransportObservation observation = selected.observe(new ObserveTaskParams("task-malformed", null, null),
                SpiCallOptions.defaults(), null);
        List<TransportFrame> frames = new CopyOnWriteArrayList<>();
        assertTrue(collect(observation, frames).await(5, TimeUnit.SECONDS));

        TransportEnd end = observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportEnd.Kind.FAILED, end.kind());
        assertInstanceOf(IllegalArgumentException.class, end.cause());
        assertTrue(frames.isEmpty());
        selected.close();
    }

    @Test
    void httpErrorBodiesFailTheObservationWithTheirTypedErrorAndStatusAloneIsNeverTyped() throws Exception {
        // One shared transport (one HTTP client and connection pool) for every case: each observation ends with the
        // client cancelling its finished error response, and the next request must not be hurt by it (D6).
        RestTransport selected = transport("1.1");
        reply = Reply.json(404, "{\"error\":{\"code\":404,\"message\":\"Task not found\",\"details\":["
                + "{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\",\"reason\":\"TASK_NOT_FOUND\"}]}}");
        TransportEnd notFound = observeToEnd(selected, "missing");
        assertEquals(TransportEnd.Kind.FAILED, notFound.kind());
        assertTrue(hasCause(notFound.cause(), TaskNotFoundError.class), () -> "typed error expected: " + notFound.cause());

        reply = Reply.json(409, MISMATCH_BODY);
        TransportEnd mismatch = observeToEnd(selected, "task-409");
        assertEquals(TransportEnd.Kind.FAILED, mismatch.kind());
        assertTrue(hasCause(mismatch.cause(), TaskGenerationMismatchError.class),
                () -> "protocol details give the typed mismatch: " + mismatch.cause());

        reply = Reply.json(409, "{\"error\":{\"code\":409,\"message\":\"conflict without protocol details\"}}");
        TransportEnd statusOnly = observeToEnd(selected, "task-409");
        assertEquals(TransportEnd.Kind.FAILED, statusOnly.kind());
        assertFalse(hasCause(statusOnly.cause(), TaskGenerationMismatchError.class),
                "the HTTP status alone must not invent a typed mismatch");
        A2AClientHTTPError http = findCause(statusOnly.cause(), A2AClientHTTPError.class);
        assertEquals(409, http.getCode());
        assertEquals(3, requests.size(), "each observation is one request; no retry after an HTTP error");
        selected.close();
    }

    @Test
    void unarySendMapsHttp409ByProtocolDetailOnlyAndNeverRetries() throws Exception {
        RestTransport selected = transport("1.1");
        SendInputParams input = SendInputParams.builder().message(message("task-409", "context-409", "input-1")).build();

        reply = Reply.json(409, MISMATCH_BODY);
        ExecutionException mismatch = assertThrows(ExecutionException.class, () -> selected.sendInput(input,
                SpiCallOptions.defaults(), null).result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertTrue(hasCause(mismatch, TaskGenerationMismatchError.class), () -> "typed mismatch expected: " + mismatch);

        reply = Reply.json(409, "{\"error\":{\"code\":409,\"message\":\"conflict without protocol details\"}}");
        ExecutionException statusOnly = assertThrows(ExecutionException.class, () -> selected.sendInput(input,
                SpiCallOptions.defaults(), null).result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertFalse(hasCause(statusOnly, TaskGenerationMismatchError.class),
                "the HTTP status alone must not invent a typed mismatch");
        assertEquals(409, findCause(statusOnly, A2AClientHTTPError.class).getCode());
        assertEquals(2, requests.size(), "two calls are exactly two requests; nothing is resent or rebased");
        selected.close();
    }

    @Test
    void streamInputMapsAnHttp409BodyToTheTypedMismatchWithoutSseDecoding() throws Exception {
        reply = Reply.json(409, MISMATCH_BODY);
        RestTransport selected = transport("1.1");

        TransportObservation observation = selected.streamInput(
                SendInputParams.builder().message(message("task-409", "context-409", "input-1")).build(),
                SpiCallOptions.defaults(), null);
        List<TransportFrame> frames = new CopyOnWriteArrayList<>();
        assertTrue(collect(observation, frames).await(5, TimeUnit.SECONDS));

        TransportEnd end = observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportEnd.Kind.FAILED, end.kind());
        assertTrue(hasCause(end.cause(), TaskGenerationMismatchError.class), () -> "typed error expected: " + end.cause());
        assertTrue(frames.isEmpty());
        assertEquals(1, requests.size());
        selected.close();
    }

    @Test
    void cancellingAHeldOpenObservationClosesItWithoutAnotherRequest() throws Exception {
        heldOpen = new CountDownLatch(1);
        RestTransport selected = transport("1.1");
        TransportObservation observation = selected.observe(new ObserveTaskParams("task-held", null, null),
                SpiCallOptions.defaults(), null);
        collect(observation, new CopyOnWriteArrayList<>());
        assertTrue(heldOpen.await(5, TimeUnit.SECONDS), "the peer must have opened the stream");

        observation.cancel();

        TransportEnd end = observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportEnd.Kind.CANCELLED, end.kind());
        assertTrue(peerSawDisconnect.await(5, TimeUnit.SECONDS), "cancelling must detach the HTTP read");
        assertEquals(1, requests.size(), "cancellation must not resend or open a second stream");
        selected.close();
    }

    @Test
    void observeWithCursorSendsTheCursorIncludingZero() throws Exception {
        reply = Reply.sse(stream(task("task-cursor", "context-cursor", 5)));
        RestTransport selected = transport("1.1");

        for (long cursor : new long[] {4L, 0L}) {
            requests.clear();
            TransportObservation observation = selected.observe(new ObserveTaskParams("task-cursor", cursor, null),
                    SpiCallOptions.defaults(), null);
            assertTrue(collect(observation, new CopyOnWriteArrayList<>()).await(5, TimeUnit.SECONDS));
            assertEquals(1, requests.size(), "one observation is exactly one request");
            Request sent = requests.get(0);
            assertEquals("GET", sent.method());
            assertEquals("/tasks/task-cursor:subscribe", sent.path());
            assertEquals("lastSeenGeneration=" + cursor, sent.query());
        }
        selected.close();
    }

    @Test
    void selectedOneZeroObserveIsUnsupportedBeforeAnyRequestAndKeepsThePostCallbackSubscription() {
        RestTransport selected = transport("1.0");
        assertThrows(UnsupportedOperationException.class, () -> selected.observe(
                new ObserveTaskParams("task-legacy", null, null), SpiCallOptions.defaults(), null));
        assertEquals(0, requests.size());
        selected.close();
    }

    @Test
    void observeAppliesInterceptorsOnceAndAnInterceptorFailureFailsTheObservationBeforeIo() throws Exception {
        AtomicInteger intercepted = new AtomicInteger();
        ClientCallInterceptor stamping = interceptor((method, payload, headers) -> {
            intercepted.incrementAndGet();
            assertEquals("SubscribeToTask", method);
            Map<String, String> copy = new HashMap<>(headers);
            copy.put("X-Phase3", "observed");
            return new PayloadAndHeaders(payload, copy);
        });
        reply = Reply.sse(stream(task("task-intercept", "context-intercept", 1)));
        RestTransport stamped = transport("1.1", List.of(stamping));
        TransportObservation observation = stamped.observe(new ObserveTaskParams("task-intercept", null, null),
                SpiCallOptions.defaults(), null);
        assertTrue(collect(observation, new CopyOnWriteArrayList<>()).await(5, TimeUnit.SECONDS));
        assertEquals(1, intercepted.get());
        assertEquals("observed", requests.get(0).headers().getFirst("X-Phase3"));
        stamped.close();

        ClientCallInterceptor failing = interceptor((method, payload, headers) -> {
            throw new IllegalStateException("interceptor rejected");
        });
        RestTransport rejected = transport("1.1", List.of(failing));
        TransportObservation failed = rejected.observe(new ObserveTaskParams("task-intercept", null, null),
                SpiCallOptions.defaults(), null);
        collect(failed, new CopyOnWriteArrayList<>());
        TransportEnd end = failed.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportEnd.Kind.FAILED, end.kind());
        assertEquals(1, requests.size(), "a failing interceptor must stop before any I/O");
        rejected.close();
    }

    private interface Intercept {
        PayloadAndHeaders apply(String method, Object payload, Map<String, String> headers);
    }

    private static ClientCallInterceptor interceptor(Intercept intercept) {
        return new ClientCallInterceptor() {
            @Override
            public PayloadAndHeaders intercept(String methodName, Object payload, Map<String, String> headers,
                    AgentCard agentCard, ClientCallContext clientCallContext, String tenant) {
                return intercept.apply(methodName, payload, headers);
            }
        };
    }

    private TransportEnd observeToEnd(RestTransport selected, String taskId) throws Exception {
        TransportObservation observation = selected.observe(new ObserveTaskParams(taskId, null, null),
                SpiCallOptions.defaults(), null);
        collect(observation, new CopyOnWriteArrayList<>());
        return observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static boolean hasCause(Throwable failure, Class<? extends Throwable> type) {
        return findCause(failure, type) != null;
    }

    private static <T extends Throwable> T findCause(Throwable failure, Class<T> type) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return type.cast(cause);
            }
        }
        return null;
    }

    private static CountDownLatch collect(TransportObservation observation, List<TransportFrame> frames) {
        CountDownLatch completed = new CountDownLatch(1);
        observation.frames().subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(TransportFrame frame) { frames.add(frame); }
            @Override public void onError(Throwable failure) { completed.countDown(); }
            @Override public void onComplete() { completed.countDown(); }
        });
        return completed;
    }

    private RestTransport transport(String version) {
        return transport(version, null);
    }

    private RestTransport transport(String version, List<ClientCallInterceptor> interceptors) {
        AgentInterface descriptor = new AgentInterface("HTTP+JSON",
                "http://127.0.0.1:" + server.getAddress().getPort(), null, version);
        AgentCard card = AgentCard.builder().name("test").description("test").version("1")
                .supportedInterfaces(List.of(descriptor))
                .capabilities(AgentCapabilities.builder().build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of()).build();
        return new RestTransport(new JdkA2AHttpClient(), card, descriptor, interceptors);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestURI().getQuery(), exchange.getRequestHeaders(), body));
        CountDownLatch held = heldOpen;
        if (held != null) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream output = exchange.getResponseBody();
            try {
                output.write(": open\n\n".getBytes(StandardCharsets.UTF_8));
                output.flush();
                held.countDown();
                while (!released.await(50, TimeUnit.MILLISECONDS)) {
                    output.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                    output.flush();
                }
            } catch (IOException disconnected) {
                peerSawDisconnect.countDown();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
            return;
        }
        Reply current = reply;
        byte[] payload = current.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", current.contentType());
        exchange.sendResponseHeaders(current.status(), payload.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(payload);
        }
    }

    private static String stream(org.a2aproject.sdk.grpc.StreamResponse.Builder builder) {
        try {
            return JsonFormat.printer().omittingInsignificantWhitespace().print(builder.build());
        } catch (com.google.protobuf.InvalidProtocolBufferException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static org.a2aproject.sdk.grpc.StreamResponse.Builder task(String id, String contextId, long generation) {
        return org.a2aproject.sdk.grpc.StreamResponse.newBuilder()
                .setTask(ProtoUtils.ToProto.task(taskValue(id, contextId, generation)));
    }

    private static org.a2aproject.sdk.grpc.StreamResponse.Builder status(String id, String contextId, long generation) {
        return org.a2aproject.sdk.grpc.StreamResponse.newBuilder().setStatusUpdate(
                ProtoUtils.ToProto.taskStatusUpdateEvent(new TaskStatusUpdateEvent(id,
                        new TaskStatus(TaskState.TASK_STATE_WORKING), contextId, null, generation)));
    }

    private static org.a2aproject.sdk.grpc.StreamResponse.Builder messageUpdate(String id, String contextId,
            long generation, String messageId) {
        return org.a2aproject.sdk.grpc.StreamResponse.newBuilder().setMessageUpdate(
                TaskMessageUpdateEventMapper.INSTANCE.toProto(new TaskMessageUpdateEvent(id, contextId,
                        message(id, contextId, messageId), null, generation)));
    }

    private static Message message(String taskId, String contextId, String messageId) {
        return Message.builder().messageId(messageId).taskId(taskId).contextId(contextId)
                .role(Message.Role.ROLE_AGENT).parts(List.of(new TextPart("payload-" + messageId))).build();
    }

    private static Task taskValue(String id, String contextId, long generation) {
        List<TimelineEntry> timeline = generation == 0 ? List.of()
                : List.of(new TimelineEntry(generation,
                        new TimelineEntry.MessageValue(message(id, contextId, id + "-m" + generation))));
        return new Task(id, contextId, new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(), List.of(), Map.of(),
                generation, timeline);
    }
}
