package org.a2aproject.sdk.client.transport.jsonrpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.spec.A2AClientHTTPError;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * D6 at the JSON-RPC consumer: a streaming POST answered by an HTTP error fails its observation, the transport then
 * cancels the finished call, and a unary POST issued from the failure callback on the same shared JDK client (so the
 * same pooled connection) must still be answered with its own HTTP error rather than an I/O failure.
 *
 * <p>The interleaving is forced as in the REST counterpart; the strict deterministic regression is
 * {@code JdkA2AHttpClientConnectionReuseTest} in the http-client module, and this test's release is time-based.
 */
class Phase3HttpErrorFollowUpTest {

    private static final String STREAM_ERROR = "{\"error\":\"stream unavailable\"}";
    private static final String UNARY_ERROR = "{\"error\":\"unary unavailable\"}";
    private static final long CANCEL_MARGIN_MILLIS = 500;

    private HttpServer server;
    private ExecutorService followUpExecutor;
    private final CountDownLatch callbackRegistered = new CountDownLatch(1);
    private final CountDownLatch followUpHeadersSent = new CountDownLatch(1);
    private final CountDownLatch callbackFinished = new CountDownLatch(1);
    private final AtomicInteger streamPort = new AtomicInteger(-1);
    private final AtomicInteger followUpPort = new AtomicInteger(-1);
    private final AtomicInteger streamRequests = new AtomicInteger();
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
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        try {
            if (body.contains("SubscribeToTask")) {
                streamRequests.incrementAndGet();
                streamPort.set(exchange.getRemoteAddress().getPort());
                // Answer only once the failure callback is registered, so it runs on the completing thread.
                callbackRegistered.await(5, TimeUnit.SECONDS);
                byte[] bytes = STREAM_ERROR.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(503, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
                return;
            }
            followUpRequests.incrementAndGet();
            followUpPort.set(exchange.getRemoteAddress().getPort());
            byte[] bytes = UNARY_ERROR.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(502, bytes.length);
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

    @Test
    void aUnaryFollowUpIssuedFromTheErrorCallbackIsNotBrokenByTheCancelThatEndsTheObservation() throws Exception {
        JSONRPCTransport selected = new JSONRPCTransport("http://127.0.0.1:" + server.getAddress().getPort(), "1.1");
        AtomicBoolean followUpReachedThePeerBeforeTheCancel = new AtomicBoolean();
        AtomicInteger callbacks = new AtomicInteger();
        CompletableFuture<Throwable> followUp = new CompletableFuture<>();

        TransportObservation observation = selected.observe(new ObserveTaskParams("task-x", null, null),
                SpiCallOptions.defaults(), null);
        observation.completion().whenComplete((end, failure) -> {
            callbacks.incrementAndGet();
            followUpExecutor.execute(() -> {
                try {
                    selected.getTask(new TaskQueryParams("task-x", null, null), null);
                    followUp.complete(null);
                } catch (Throwable failed) {
                    followUp.complete(failed);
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
        A2AClientHTTPError streamError = findCause(end.cause());
        assertEquals(503, streamError.getCode(), () -> "typed HTTP error expected: " + end.cause());
        assertEquals(STREAM_ERROR, streamError.getResponseBody());
        assertTrue(callbackFinished.await(10, TimeUnit.SECONDS), "the failure callback did not finish");
        assertEquals(1, callbacks.get());
        assertTrue(followUpReachedThePeerBeforeTheCancel.get(), "the follow-up must be in flight before the cancel");

        Throwable failure = followUp.get(10, TimeUnit.SECONDS);
        assertNotNull(failure, "the unary follow-up unexpectedly succeeded");
        A2AClientHTTPError unaryError = findCause(failure);
        assertEquals(502, unaryError.getCode(), () -> "HTTP error replaced by: " + failure);
        assertEquals(UNARY_ERROR, unaryError.getResponseBody());
        assertEquals(1, streamRequests.get());
        assertEquals(1, followUpRequests.get(), "the follow-up is sent exactly once");
        assertEquals(streamPort.get(), followUpPort.get(), "the follow-up must reuse the stream request's connection");
        selected.close();
    }

    private static A2AClientHTTPError findCause(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof A2AClientHTTPError typed) {
                return typed;
            }
        }
        throw new AssertionError("no A2AClientHTTPError in " + failure, failure);
    }
}
