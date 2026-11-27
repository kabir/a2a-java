package org.a2aproject.sdk.client.http;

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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.a2aproject.sdk.spec.A2AClientHTTPError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Regression for the follow-up request race after a terminal SSE response (D6).
 *
 * <p>The JDK client returns an HTTP/1.1 connection to its pool when the last response byte has been
 * parsed, <em>before</em> it completes the body subscriber. A terminal callback (error or completion)
 * therefore runs while the connection is already reusable. A consumer that wakes a follow-up request and
 * then cancels the call must not close the connection that follow-up request has meanwhile taken.
 *
 * <p>The interleaving is forced rather than left to chance: the terminal callback starts the follow-up
 * request, waits until the peer has received it <em>on the same connection</em>, and only then cancels the
 * finished call. The peer holds the follow-up response until the cancel returned.
 */
public class JdkA2AHttpClientConnectionReuseTest {

    private static final String JSON = "application/json";
    private static final String NOT_FOUND = "{\"error\":{\"code\":404,\"message\":\"Task not found\","
            + "\"details\":[{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\",\"reason\":\"TASK_NOT_FOUND\"}]}}";
    private static final String MISMATCH = "{\"error\":{\"code\":409,\"message\":\"generation mismatch\","
            + "\"details\":[{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\","
            + "\"reason\":\"TASK_GENERATION_MISMATCH\",\"metadata\":{\"taskId\":\"task-409\"}}]}}";
    private static final String OK = "{\"ok\":true}";

    /** The follow-up request issued from the terminal callback of the first call. */
    enum FollowUp {
        /** Mutating unary POST (the JSON-RPC and REST unary requests). */
        UNARY_POST(200, OK),
        /** Status-aware GET SSE (REST subscribe) answered by a typed HTTP error. */
        STATUS_AWARE_GET_SSE(409, MISMATCH),
        /** Status-aware POST SSE (JSON-RPC and REST streaming send) answered by a typed HTTP error. */
        STATUS_AWARE_POST_SSE(409, MISMATCH);

        final int status;
        final String body;

        FollowUp(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    /** The first call, whose terminal callback issues the follow-up request. */
    enum First {
        GET_ERROR_FIXED_LENGTH(false, 404, true, false),
        POST_ERROR_FIXED_LENGTH(true, 404, true, false),
        POST_ERROR_CHUNKED(true, 404, false, false),
        GET_SSE_COMPLETION_FIXED_LENGTH(false, 200, true, true),
        POST_SSE_COMPLETION_CHUNKED(true, 200, false, true);

        final boolean post;
        final int status;
        final boolean fixedLength;
        final boolean sse;

        First(boolean post, int status, boolean fixedLength, boolean sse) {
            this.post = post;
            this.status = status;
            this.fixedLength = fixedLength;
            this.sse = sse;
        }
    }

    private HttpServer peer;
    private ExecutorService followUpExecutor;
    private volatile FollowUp followUp;
    private final AtomicInteger firstPort = new AtomicInteger(-1);
    private final AtomicInteger followUpPort = new AtomicInteger(-1);
    private final AtomicInteger followUpRequests = new AtomicInteger();
    private final CountDownLatch followUpArrived = new CountDownLatch(1);
    private final CountDownLatch followUpMayAnswer = new CountDownLatch(1);
    private final CountDownLatch streamOpened = new CountDownLatch(1);
    private final CountDownLatch peerSawDisconnect = new CountDownLatch(1);

    @BeforeEach
    public void startPeer() throws IOException {
        followUpExecutor = Executors.newCachedThreadPool();
        peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.setExecutor(Executors.newCachedThreadPool());
        peer.createContext("/first", exchange -> answerFirst(exchange));
        peer.createContext("/follow", exchange -> answerFollowUp(exchange));
        peer.createContext("/open", exchange -> holdStreamOpen(exchange));
        peer.start();
    }

    @AfterEach
    public void stopPeer() {
        followUpMayAnswer.countDown();
        peer.stop(0);
        followUpExecutor.shutdownNow();
    }

    private String url(String path) {
        return "http://127.0.0.1:" + peer.getAddress().getPort() + path;
    }

    private void answerFirst(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        firstPort.set(exchange.getRemoteAddress().getPort());
        First first = First.valueOf(exchange.getRequestURI().getQuery());
        String body = first.sse ? "data: {\"ok\":true}\n\n" : NOT_FOUND;
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", first.sse ? "text/event-stream" : JSON);
        exchange.sendResponseHeaders(first.status, first.fixedLength ? bytes.length : 0);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void answerFollowUp(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        followUpRequests.incrementAndGet();
        followUpPort.set(exchange.getRemoteAddress().getPort());
        byte[] bytes = followUp.body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", JSON);
        try {
            // Send the status line and headers at once, then hold the body until the first call has been
            // cancelled. A cancel that closes the connection this request travels on then interrupts the
            // body read with "fixed content-length: N, bytes received: 0", the signature seen in D6.
            exchange.sendResponseHeaders(followUp.status, bytes.length);
            exchange.getResponseBody().flush();
            followUpArrived.countDown();
            followUpMayAnswer.await(10, TimeUnit.SECONDS);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } catch (IOException clientGone) {
            // The client closed the connection; the client-side assertions report that.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Starts the follow-up request on another thread and returns its outcome (response or error). */
    private CompletableFuture<Object> startFollowUp(A2AHttpClient client) {
        CompletableFuture<Object> outcome = new CompletableFuture<>();
        followUpExecutor.execute(() -> {
            try {
                switch (followUp) {
                    case UNARY_POST -> outcome.complete(
                            client.createPost().url(url("/follow")).body("{\"mutate\":true}").post());
                    case STATUS_AWARE_GET_SSE -> {
                        A2AHttpClient.AsyncSSECall call = client.createGet().url(url("/follow"))
                                .getAsyncSSECallStatusAware(event -> { }, outcome::complete, () -> { });
                        call.completion().whenComplete((ignored, failure) -> outcome.complete("completed"));
                    }
                    case STATUS_AWARE_POST_SSE -> {
                        A2AHttpClient.AsyncSSECall call = client.createPost().url(url("/follow")).body("{}")
                                .postAsyncSSECallStatusAware(event -> { }, outcome::complete, () -> { });
                        call.completion().whenComplete((ignored, failure) -> outcome.complete("completed"));
                    }
                }
            } catch (Throwable failure) {
                outcome.complete(failure);
            }
        });
        return outcome;
    }

    private static boolean sameFollowUpConnection(AtomicInteger first, AtomicInteger followUp) {
        return first.get() > 0 && first.get() == followUp.get();
    }

    @ParameterizedTest
    @EnumSource(First.class)
    public void terminalCancelDoesNotCloseConnectionTakenByFollowUpUnaryPost(First first) throws Exception {
        assertFollowUpSurvivesTerminalCancel(first, FollowUp.UNARY_POST);
    }

    @ParameterizedTest
    @EnumSource(First.class)
    public void terminalCancelDoesNotCloseConnectionTakenByFollowUpStatusAwareGet(First first) throws Exception {
        assertFollowUpSurvivesTerminalCancel(first, FollowUp.STATUS_AWARE_GET_SSE);
    }

    @ParameterizedTest
    @EnumSource(First.class)
    public void terminalCancelDoesNotCloseConnectionTakenByFollowUpStatusAwarePost(First first) throws Exception {
        assertFollowUpSurvivesTerminalCancel(first, FollowUp.STATUS_AWARE_POST_SSE);
    }

    private void assertFollowUpSurvivesTerminalCancel(First first, FollowUp followUp) throws Exception {
        this.followUp = followUp;
        A2AHttpClient client = new JdkA2AHttpClient();
        AtomicReference<A2AHttpClient.AsyncSSECall> call = new AtomicReference<>();
        CountDownLatch callSet = new CountDownLatch(1);
        AtomicReference<CompletableFuture<Object>> followUpOutcome = new AtomicReference<>();
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicInteger firstFailures = new AtomicInteger();
        AtomicInteger firstCompletions = new AtomicInteger();
        AtomicBoolean followUpArrivedBeforeCancel = new AtomicBoolean();

        // The terminal callback of the first call: wake the follow-up, wait until the peer holds it on the
        // reused connection, then cancel the (already finished) first call, as AbstractSSEEventListener does.
        Runnable terminal = () -> {
            try {
                callSet.await(5, TimeUnit.SECONDS);
                followUpOutcome.set(startFollowUp(client));
                followUpArrivedBeforeCancel.set(followUpArrived.await(5, TimeUnit.SECONDS));
                call.get().cancel();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                followUpMayAnswer.countDown();
            }
        };

        String firstUrl = url("/first?" + first.name());
        A2AHttpClient.AsyncSSECall created;
        if (first.post) {
            created = client.createPost().url(firstUrl).body("{}").postAsyncSSECallStatusAware(
                    event -> { }, failure -> {
                        firstFailure.set(failure);
                        firstFailures.incrementAndGet();
                        terminal.run();
                    }, () -> {
                        firstCompletions.incrementAndGet();
                        terminal.run();
                    });
        } else {
            created = client.createGet().url(firstUrl).getAsyncSSECallStatusAware(
                    event -> { }, failure -> {
                        firstFailure.set(failure);
                        firstFailures.incrementAndGet();
                        terminal.run();
                    }, () -> {
                        firstCompletions.incrementAndGet();
                        terminal.run();
                    });
        }
        call.set(created);
        callSet.countDown();

        try {
            created.completion().handle((ignored, failure) -> null).get(10, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            throw new AssertionError("first call neither completed nor was cancelled", timeout);
        }
        CompletableFuture<Object> outcome = followUpOutcome.get();
        assertNotNull(outcome, "the terminal callback of the first call did not run");

        // Preconditions: the race window was really exercised.
        assertTrue(followUpArrivedBeforeCancel.get(), "the peer did not receive the follow-up before the cancel");
        assertTrue(sameFollowUpConnection(firstPort, followUpPort),
                "the follow-up did not reuse the first request's connection: " + firstPort + " vs " + followUpPort);

        // The first call delivered exactly one terminal callback, typed when it is an HTTP error.
        if (first.sse) {
            assertEquals(1, firstCompletions.get());
            assertEquals(0, firstFailures.get());
        } else {
            assertEquals(0, firstCompletions.get());
            assertEquals(1, firstFailures.get());
            A2AClientHTTPError typed = assertInstanceOf(A2AClientHTTPError.class, firstFailure.get().getCause());
            assertEquals(404, typed.getCode());
            assertEquals(NOT_FOUND, typed.getResponseBody());
        }

        // The follow-up request on the shared client was answered, not replaced by an I/O failure.
        Object result = outcome.get(10, TimeUnit.SECONDS);
        assertEquals(1, followUpRequests.get(), "the follow-up must be sent exactly once, never retried");
        if (followUp == FollowUp.UNARY_POST) {
            A2AHttpResponse response = assertInstanceOf(A2AHttpResponse.class, result,
                    "unary follow-up failed: " + result);
            assertEquals(200, response.status());
            assertEquals(OK, response.body());
        } else {
            Throwable failure = assertInstanceOf(Throwable.class, result, "follow-up was not an error: " + result);
            A2AClientHTTPError typed = assertInstanceOf(A2AClientHTTPError.class, failure.getCause(),
                    "typed 409 replaced by: " + failure);
            assertEquals(409, typed.getCode());
            assertEquals(MISMATCH, typed.getResponseBody());
        }
    }

    @Test
    public void cancelAfterTerminalStillCompletesTheCallWithoutSecondTerminalCallback() throws Exception {
        this.followUp = FollowUp.UNARY_POST;
        followUpMayAnswer.countDown();
        A2AHttpClient client = new JdkA2AHttpClient();
        AtomicInteger failures = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger completions = new AtomicInteger();

        A2AHttpClient.AsyncSSECall call = client.createGet().url(url("/first?" + First.GET_ERROR_FIXED_LENGTH))
                .getAsyncSSECallStatusAware(event -> { }, error -> {
                    failures.incrementAndGet();
                    failure.set(error);
                }, completions::incrementAndGet);
        call.completion().get(10, TimeUnit.SECONDS);
        call.cancel();
        call.cancel();

        assertEquals(1, failures.get());
        assertEquals(0, completions.get());
        assertInstanceOf(A2AClientHTTPError.class, failure.get().getCause());
        // The shared client is still usable for a further request.
        A2AHttpResponse response = client.createPost().url(url("/follow")).body("{}").post();
        assertEquals(200, response.status());
    }

    @Test
    public void cancelMidStreamStillClosesTheOpenConnectionAndALaterRequestSucceeds() throws Exception {
        this.followUp = FollowUp.UNARY_POST;
        followUpMayAnswer.countDown();
        A2AHttpClient client = new JdkA2AHttpClient();

        A2AHttpClient.AsyncSSECall call = client.createGet().url(url("/open")).getAsyncSSECallStatusAware(
                event -> { }, failure -> { }, () -> { });
        assertTrue(streamOpened.await(5, TimeUnit.SECONDS), "the peer did not open the stream");

        call.cancel();

        assertTrue(call.completion().isCancelled(), "a cancelled live call completes as cancelled");
        assertTrue(peerSawDisconnect.await(5, TimeUnit.SECONDS), "cancelling a live stream must close its connection");
        A2AHttpResponse response = client.createPost().url(url("/follow")).body("{}").post();
        assertEquals(200, response.status());
        assertEquals(OK, response.body());
    }

    private void holdStreamOpen(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        try {
            out.write(": open\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            streamOpened.countDown();
            while (!Thread.currentThread().isInterrupted()) {
                Thread.sleep(50);
                out.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (IOException disconnected) {
            peerSawDisconnect.countDown();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }
}
