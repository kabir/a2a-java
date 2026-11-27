package org.a2aproject.sdk.client.transport.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.a2aproject.sdk.client.http.JdkA2AHttpClient;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.TaskGenerationMismatchError;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * D6 at the REST consumer: an HTTP-error subscription fails its observation with the typed error, the transport then
 * cancels the finished call, and a mutating unary request issued from the failure callback on the same shared
 * {@link JdkA2AHttpClient} (so the same pooled connection) must still be answered with its own typed error.
 *
 * <p>The interleaving is forced: the first response is held until the callback is registered, the callback starts
 * the follow-up and waits for the peer to hold it on the first call's connection, and the peer releases the
 * follow-up body only after a margin that is long compared with the cancel that follows the callback. The strict
 * deterministic regression is {@code JdkA2AHttpClientConnectionReuseTest} in the http-client module; this test
 * proves the same property through the real REST listener and cancel path, and its release is time-based.
 */
class Phase3HttpErrorFollowUpTest {

    private static final String NOT_FOUND = "{\"error\":{\"code\":404,\"message\":\"Task not found\",\"details\":["
            + "{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\",\"reason\":\"TASK_NOT_FOUND\"}]}}";
    private static final String MISMATCH = "{\"error\":{\"code\":409,\"message\":\"generation mismatch\","
            + "\"details\":[{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\","
            + "\"reason\":\"TASK_GENERATION_MISMATCH\",\"metadata\":{\"taskId\":\"task-409\"}}]}}";
    private static final long CANCEL_MARGIN_MILLIS = 500;

    private HttpServer server;
    private ExecutorService followUpExecutor;
    private final CountDownLatch callbackRegistered = new CountDownLatch(1);
    private final CountDownLatch followUpHeadersSent = new CountDownLatch(1);
    private final CountDownLatch callbackFinished = new CountDownLatch(1);
    private final AtomicInteger subscribePort = new AtomicInteger(-1);
    private final AtomicInteger followUpPort = new AtomicInteger(-1);
    private final AtomicInteger subscribeRequests = new AtomicInteger();
    private final AtomicInteger followUpRequests = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        followUpExecutor = Executors.newCachedThreadPool();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void tearDown() {
        callbackRegistered.countDown();
        server.stop(0);
        followUpExecutor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        boolean subscribe = exchange.getRequestURI().getPath().endsWith(":subscribe");
        try {
            if (subscribe) {
                subscribeRequests.incrementAndGet();
                subscribePort.set(exchange.getRemoteAddress().getPort());
                // Answer only once the failure callback is registered, so it runs on the completing thread.
                callbackRegistered.await(5, TimeUnit.SECONDS);
                reply(exchange, 404, NOT_FOUND);
                return;
            }
            followUpRequests.incrementAndGet();
            followUpPort.set(exchange.getRemoteAddress().getPort());
            byte[] bytes = MISMATCH.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(409, bytes.length);
            exchange.getResponseBody().flush();
            followUpHeadersSent.countDown();
            // Hold the body well past the cancel that follows the callback; a closed connection fails the read.
            Thread.sleep(CANCEL_MARGIN_MILLIS);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } catch (IOException clientGone) {
            // The client closed the connection; the client-side assertions report that.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Test
    void aMutatingFollowUpIssuedFromTheErrorCallbackIsNotBrokenByTheCancelThatEndsTheObservation() throws Exception {
        RestTransport selected = transport();
        SendInputParams input = SendInputParams.builder().message(message()).build();
        AtomicBoolean followUpReachedThePeerBeforeTheCancel = new AtomicBoolean();
        AtomicInteger callbacks = new AtomicInteger();
        CompletableFuture<Object> followUp = new CompletableFuture<>();

        TransportObservation observation = selected.observe(new ObserveTaskParams("missing", null, null),
                SpiCallOptions.defaults(), null);
        observation.completion().whenComplete((end, failure) -> {
            callbacks.incrementAndGet();
            followUpExecutor.execute(() -> {
                try {
                    followUp.complete(selected.sendInput(input, SpiCallOptions.defaults(), null).result()
                            .toCompletableFuture().get(10, TimeUnit.SECONDS));
                } catch (ExecutionException failed) {
                    followUp.complete(failed.getCause());
                } catch (Throwable other) {
                    followUp.complete(other);
                }
            });
            try {
                followUpReachedThePeerBeforeTheCancel.set(followUpHeadersSent.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                callbackFinished.countDown();
            }
        });
        callbackRegistered.countDown();

        TransportEnd end = observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportEnd.Kind.FAILED, end.kind());
        assertTrue(hasCause(end.cause(), TaskNotFoundError.class), () -> "typed error expected: " + end.cause());
        assertTrue(callbackFinished.await(10, TimeUnit.SECONDS), "the failure callback did not finish");
        assertEquals(1, callbacks.get());
        assertTrue(followUpReachedThePeerBeforeTheCancel.get(), "the follow-up must be in flight before the cancel");

        Object outcome = followUp.get(10, TimeUnit.SECONDS);
        assertNotNull(outcome);
        Throwable failure = assertInstanceOf(Throwable.class, outcome, "the follow-up unexpectedly succeeded");
        assertTrue(hasCause(failure, TaskGenerationMismatchError.class),
                () -> "typed mismatch replaced by: " + failure);
        assertEquals(1, subscribeRequests.get());
        assertEquals(1, followUpRequests.get(), "the mutating follow-up is sent exactly once");
        assertEquals(subscribePort.get(), followUpPort.get(), "the follow-up must reuse the subscription's connection");
        selected.close();
    }

    private RestTransport transport() {
        AgentInterface descriptor = new AgentInterface("HTTP+JSON",
                "http://127.0.0.1:" + server.getAddress().getPort(), null, "1.1");
        AgentCard card = AgentCard.builder().name("test").description("test").version("1")
                .supportedInterfaces(List.of(descriptor))
                .capabilities(AgentCapabilities.builder().build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of()).build();
        return new RestTransport(new JdkA2AHttpClient(), card, descriptor, null);
    }

    private static Message message() {
        return Message.builder().messageId("input-1").taskId("task-409").contextId("context-409")
                .role(Message.Role.ROLE_USER).parts(List.of(new TextPart("payload"))).build();
    }

    private static boolean hasCause(Throwable failure, Class<? extends Throwable> type) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }
}
