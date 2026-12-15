package org.a2aproject.sdk.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportInput;
import org.a2aproject.sdk.client.transport.spi.TransportInputResult;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamError;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TimelineEntry;
import org.a2aproject.sdk.spec.TextPart;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Phase5LiveSessionTest {
    private static final String TASK = "task-live";
    private static final String CONTEXT = "context-live";

    @Test
    void halfCloseNotificationCapacityDefaultsAndSaturationPermitRetry() throws Exception {
        assertEquals(16, new ClientConfig.Builder().build().getMaxOutstandingHalfCloseNotifications());
        assertThrows(IllegalArgumentException.class,
                () -> new ClientConfig.Builder().setMaxOutstandingHalfCloseNotifications(0));
        ClientConfig config = new ClientConfig.Builder().setMaxOutstandingHalfCloseNotifications(1).build();
        assertEquals(1, config.getMaxOutstandingHalfCloseNotifications());
        ScriptedTransport peer = new ScriptedTransport(true);
        ReadinessNotifier lane = new ReadinessNotifier(1);
        Client client = clientWithHalfLane(peer, lane);
        LiveSession first = client.openLive(subscribe(), null);
        LiveSession second = client.openLive(subscribe(), null);
        try {
            CompletableFuture<Void> pending = first.halfCloseInput().toCompletableFuture();
            CompletableFuture<Void> saturated = second.halfCloseInput().toCompletableFuture();
            assertThrows(java.util.concurrent.ExecutionException.class, () -> saturated.get(1, TimeUnit.SECONDS));
            InputHandle admitted = second.sendInput(input("retry-capacity", TASK, null), null);
            assertFalse(admitted.result().toCompletableFuture().isDone());
            first.close();
            assertThrows(java.util.concurrent.ExecutionException.class, () -> pending.get(1, TimeUnit.SECONDS));
            assertTrue(lane.awaitIdle(1, TimeUnit.SECONDS));
            CompletableFuture<Void> retry = second.halfCloseInput().toCompletableFuture();
            assertFalse(retry.isCompletedExceptionally());
        } finally {
            client.close();
        }
    }

    @Test
    void twoCommonPoolCancellersProgressWithGatedHalfClosePublication(@TempDir Path directory) throws Exception {
        Path output = directory.resolve("common-pool-cancellation.log");
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.util.concurrent.ForkJoinPool.common.parallelism=2",
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                CommonPoolCancellationProbe.class.getName()).redirectErrorStream(true)
                .redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Cancellation probe exceeded its finite deadline");
            assertEquals(0, process.exitValue(), Files.readString(output));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(2, TimeUnit.SECONDS));
            }
        }
    }

    /** The common pool is initialized once per JVM. Restrict only the cancellation scenario to two workers. */
    public static final class CommonPoolCancellationProbe {
        public static void main(String[] args) throws Exception {
            verifyTwoCommonPoolCancellers();
        }
    }

    private static void verifyTwoCommonPoolCancellers() throws Exception {
        assertEquals(2, ForkJoinPool.getCommonPoolParallelism());
        CountDownLatch releasePublishers = new CountDownLatch(1);
        ReadinessNotifier halfLane = gatedNotifier(2, releasePublishers);
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = clientWithHalfLane(peer, halfLane);
        LiveSession[] live = {client.openLive(subscribe(), null), client.openLive(subscribe(), null)};
        CountDownLatch observationCallbacks = new CountDownLatch(2);
        CountDownLatch bothRunning = new CountDownLatch(2);
        CountDownLatch[] releases = {new CountDownLatch(1), new CountDownLatch(1)};
        Set<String> workerNames = java.util.concurrent.ConcurrentHashMap.newKeySet();
        CompletableFuture<?>[] cancellations = new CompletableFuture<?>[2];
        try {
            for (int i = 0; i < live.length; i++) {
                int index = i;
                live[i].halfCloseInput().whenComplete((ignored, failure) -> releases[index].countDown());
                live[i].observation().completion().whenComplete((ignored, failure) -> {
                    observationCallbacks.countDown();
                    await(releases[index]);
                });
                cancellations[i] = CompletableFuture.runAsync(() -> {
                    assertTrue(Thread.currentThread() instanceof java.util.concurrent.ForkJoinWorkerThread worker
                            && worker.getPool() == ForkJoinPool.commonPool());
                    workerNames.add(Thread.currentThread().getName());
                    bothRunning.countDown();
                    await(bothRunning);
                    live[index].observation().cancel();
                });
            }
            assertTrue(observationCallbacks.await(2, TimeUnit.SECONDS));
            assertEquals(2, workerNames.size());
            releasePublishers.countDown();
            for (int i = 0; i < live.length; i++) {
                int index = i;
                cancellations[i].get(2, TimeUnit.SECONDS);
                assertEquals(ObservationEnd.Kind.CANCELLED,
                        live[i].observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
                assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> live[index].halfCloseInput().toCompletableFuture()
                                .get(1, TimeUnit.SECONDS));
                assertEquals(1, peer.live(i).closeCount);
                assertEquals(0, peer.live(i).halfCloseCount);
            }
        } finally {
            releasePublishers.countDown();
            for (CountDownLatch release : releases) {
                release.countDown();
            }
            client.close();
        }
    }

    @Test
    void halfCloseOutcomeIsClaimedBeforeGatedPublication() throws Exception {
        for (boolean successFirst : List.of(false, true)) {
            CountDownLatch release = new CountDownLatch(1);
            ScriptedTransport peer = new ScriptedTransport(true);
            Client client = clientWithHalfLane(peer, gatedNotifier(1, release));
            LiveSession live = client.openLive(subscribe(), null);
            try {
                ScriptedLiveSession exchange = peer.live(0);
                markReady(live, exchange);
                CompletableFuture<Void> outcome = live.halfCloseInput().toCompletableFuture();
                assertEquals(1, exchange.halfCloseCount);
                if (successFirst) {
                    exchange.halfClose.complete(null);
                    live.close();
                } else {
                    live.close();
                    exchange.halfClose.complete(null);
                }
                assertFalse(outcome.isDone());
                release.countDown();
                if (successFirst) {
                    outcome.get(1, TimeUnit.SECONDS);
                } else {
                    assertThrows(java.util.concurrent.ExecutionException.class, () -> outcome.get(1, TimeUnit.SECONDS));
                }
                assertEquals(1, exchange.closeCount);
            } finally {
                release.countDown();
                client.close();
            }
        }
    }

    @Test
    void halfCloseWorkerProvisionFailureLeavesInputAdmissionOpen() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        ReadinessNotifier lane = new ReadinessNotifier(1, worker -> {
            throw new RejectedExecutionException("publisher unavailable");
        });
        Client client = clientWithHalfLane(peer, lane);
        LiveSession live = client.openLive(subscribe(), null);
        try {
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> live.halfCloseInput().toCompletableFuture().get(1, TimeUnit.SECONDS));
            InputHandle admitted = live.sendInput(input("provision-retry", TASK, null), null);
            assertFalse(admitted.result().toCompletableFuture().isDone());
            assertEquals(0, peer.live(0).halfCloseCount);
        } finally {
            client.close();
        }
    }

    @Test
    void cancellingAnOpeningInputDoesNotTerminateTheExchangeOrOtherInputs() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession live = client.openLive(LiveOpenParams.sendInput(input("cancel-only-opener", TASK, null)), null);
        try {
            InputHandle other = live.sendInput(input("still-admitted", TASK, null), null);
            live.openingInput().cancel();
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertFalse(other.result().toCompletableFuture().isDone());
            assertFalse(live.observation().completion().toCompletableFuture().isDone());
            assertEquals(0, peer.live(0).closeCount);
        } finally {
            client.close();
        }
    }

    @Test
    void halfCloseReservationSurvivesBlockedSynchronousContinuation() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        ReadinessNotifier lane = new ReadinessNotifier(1);
        Client client = clientWithHalfLane(peer, lane);
        LiveSession first = client.openLive(subscribe(), null);
        LiveSession second = client.openLive(subscribe(), null);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            markReady(first, peer.live(0));
            first.halfCloseInput().whenComplete((ignored, failure) -> {
                entered.countDown();
                await(release);
            });
            peer.live(0).halfClose.complete(null);
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> second.halfCloseInput().toCompletableFuture().get(1, TimeUnit.SECONDS));
            release.countDown();
            assertTrue(lane.awaitIdle(1, TimeUnit.SECONDS));
            assertFalse(second.halfCloseInput().toCompletableFuture().isCompletedExceptionally());
        } finally {
            release.countDown();
            client.close();
        }
    }

    @Test
    void bufferedFrameIsReducedBeforeCleanCompletionAndInputSettlement() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession live = client.openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread publisher = null;
        try {
            markReady(live, exchange);
            InputHandle matched = live.sendInput(input("buffered-exact", TASK, null), null);
            InputHandle unknown = live.sendInput(input("buffered-unknown", TASK, null), null);
            TransportInput first = exchange.submitted.get(0);
            assertTrue(first.markDispatched());
            assertTrue(exchange.submitted.get(1).markDispatched());
            assertTrue(first.complete(TransportInputResult.committed(TASK, "buffered-exact",
                    TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE)));
            live.observation().updates().subscribe(new Flow.Subscriber<>() {
                @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                @Override public void onNext(ObservationUpdate update) {
                    if (update.event() instanceof TaskStatusUpdateEvent status && status.generation() == 2) {
                        callbackEntered.countDown();
                        await(release);
                    }
                }
                @Override public void onError(Throwable failure) { }
                @Override public void onComplete() { }
            });
            publisher = new Thread(() -> exchange.observation.publish(frame(status(2))), "p5-frame-gate");
            publisher.setDaemon(true);
            publisher.start();
            assertTrue(callbackEntered.await(1, TimeUnit.SECONDS));
            assertTrue(exchange.observation.publish(frame(messageUpdate("buffered-exact", 3))));
            assertTrue(exchange.observation.complete());
            assertFalse(live.observation().completion().toCompletableFuture().isDone());
            assertFalse(matched.result().toCompletableFuture().isDone());
            release.countDown();
            publisher.join(1000);
            assertFalse(publisher.isAlive());
            assertEquals(InputOutcome.Kind.COMMITTED, matched.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(InputOutcome.Kind.INDETERMINATE, unknown.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            ObservationEnd end = live.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertEquals(ObservationEnd.Kind.COMPLETED, end.kind());
            assertTrue(end.finalView().task().history().stream()
                    .anyMatch(message -> "buffered-exact".equals(message.messageId())));
        } finally {
            release.countDown();
            if (publisher != null) {
                publisher.join(1000);
            }
            client.close();
        }
    }

    @Test
    void uplinkHalfCloseDoesNotWaitForInputResult() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession live = client.openLive(subscribe(), null);
        try {
            ScriptedLiveSession exchange = peer.live(0);
            markReady(live, exchange);
            InputHandle input = live.sendInput(input("reply-after-eof", TASK, null), null);
            TransportInput sent = exchange.submitted.get(0);
            assertTrue(sent.markDispatched());
            CompletableFuture<Void> eof = live.halfCloseInput().toCompletableFuture();
            assertEquals(1, exchange.halfCloseCount);
            assertFalse(input.result().toCompletableFuture().isDone());
            exchange.observation.publish(frame(messageUpdate("reply-after-eof", 2)));
            assertTrue(sent.complete(TransportInputResult.committed(TASK, "reply-after-eof",
                    TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE)));
            assertEquals(InputOutcome.Kind.COMMITTED, input.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            exchange.halfClose.complete(null);
            eof.get(1, TimeUnit.SECONDS);
        } finally {
            client.close();
        }
    }

    @Test
    void sustainedWritesRetireUplinkWithoutHalfCloseAndCloseClearsPending() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession live = client.openLive(subscribe(), null);
        java.lang.reflect.Field uplinkField = LiveSessionImpl.class.getDeclaredField("uplink");
        uplinkField.setAccessible(true);
        Set<?> uplink = (Set<?>) uplinkField.get(live);
        try {
            ScriptedLiveSession exchange = peer.live(0);
            markReady(live, exchange);
            for (int i = 0; i < 200; i++) {
                String reference = "sustained-" + i;
                InputHandle handle = live.sendInput(input(reference, TASK, null), null);
                TransportInput sent = exchange.submitted.get(i);
                assertEquals(1, uplink.size());
                assertTrue(sent.markDispatched());
                assertTrue(uplink.isEmpty(), "write drain must not wait for the input result or half-close");
                assertFalse(handle.result().toCompletableFuture().isDone());
                assertTrue(sent.complete(TransportInputResult.committed(TASK, reference,
                        TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT)));
                assertEquals(InputOutcome.Kind.COMMITTED, handle.result().toCompletableFuture()
                        .get(1, TimeUnit.SECONDS).kind());
            }
            InputHandle pending = live.sendInput(input("pending-on-close", TASK, null), null);
            assertEquals(1, uplink.size());
            live.close();
            assertTrue(uplink.isEmpty());
            assertEquals(InputOutcome.Kind.NOT_SENT, pending.result().toCompletableFuture()
                    .get(1, TimeUnit.SECONDS).kind());
        } finally {
            client.close();
        }
    }

    @Test
    void uplinkHalfCloseWaitsForAdapterHandoffToReturn() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession live = client.openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);
        exchange.dispatchOnSubmit = true;
        exchange.pauseSubmitReturn();
        Thread sender = new Thread(() -> live.sendInput(input("held-handoff", TASK, null), null), "p5-held-handoff");
        sender.setDaemon(true);
        try {
            sender.start();
            assertTrue(exchange.awaitSubmitEntered());
            CompletableFuture<Void> eof = live.halfCloseInput().toCompletableFuture();
            assertEquals(0, exchange.halfCloseCount);
            exchange.allowSubmitReturn();
            sender.join(1000);
            assertFalse(sender.isAlive());
            assertEquals(1, exchange.halfCloseCount);
            exchange.halfClose.complete(null);
            eof.get(1, TimeUnit.SECONDS);
        } finally {
            exchange.allowSubmitReturn();
            sender.join(1000);
            client.close();
        }
    }

    @Test
    void delayedDispatchDrainsEvenWhenCommonPoolIsOccupied() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession live = client.openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);
        live.sendInput(input("delayed-permit", TASK, null), null);
        CompletableFuture<Void> eof = live.halfCloseInput().toCompletableFuture();
        try (NotificationPause ignored = pauseNotifications()) {
            assertTrue(exchange.submitted.get(0).markDispatched());
            assertTrue(exchange.halfCloseCalled.await(1, TimeUnit.SECONDS));
            exchange.halfClose.complete(null);
            eof.get(1, TimeUnit.SECONDS);
        } finally {
            client.close();
        }
    }

    @Test
    void clientCloseRacingSpiOpenDoesNotExposeLateSession() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        peer.openEntered = new CountDownLatch(1);
        peer.openRelease = new CountDownLatch(1);
        Client client = client(peer, true, true, "1.1");
        CompletableFuture<LiveSession> opened = new CompletableFuture<>();
        Thread opener = new Thread(() -> {
            try {
                opened.complete(client.openLive(subscribe(), null));
            } catch (Throwable failure) {
                opened.completeExceptionally(failure);
            }
        }, "p5-gated-spi-open");
        opener.setDaemon(true);
        try {
            opener.start();
            assertTrue(peer.openEntered.await(1, TimeUnit.SECONDS));
            client.close();
            assertFalse(opened.isDone());
            peer.openRelease.countDown();
            assertThrows(java.util.concurrent.ExecutionException.class, () -> opened.get(1, TimeUnit.SECONDS));
            assertEquals(1, peer.live(0).closeCount);
            assertEquals(1, peer.transportCloseCount);
        } finally {
            peer.openRelease.countDown();
            opener.join(1000);
            client.close();
        }
    }

    @Test
    void clientCloseDetachesEveryOwnedExchangeBeforeObservationCallbacks() throws Exception {
        ScriptedChannel channel = new ScriptedChannel();
        ScriptedTransport peer = new ScriptedTransport(true, channel);
        Client client = client(peer, true, true, "1.1");
        LiveSession one = client.openLive(subscribe(), null);
        LiveSession two = client.openLive(subscribe(), null);
        ScriptedTransport otherPeer = new ScriptedTransport(true, channel);
        Client other = client(otherPeer, true, true, "1.1");
        try {
            LiveSession independent = other.openLive(subscribe(), null);
            markReady(independent, otherPeer.live(0));
            AtomicBoolean allDetached = new AtomicBoolean();
            one.observation().completion().thenRun(() ->
                    allDetached.set(peer.live(0).closeCount == 1 && peer.live(1).closeCount == 1));
            client.close();
            assertTrue(allDetached.get());
            one.close();
            two.close();
            client.close();
            assertEquals(1, peer.live(0).closeCount);
            assertEquals(1, peer.live(1).closeCount);
            assertEquals(1, peer.transportCloseCount);
            assertTrue(channel.open.get());
            InputHandle input = independent.sendInput(input("shared-channel", TASK, null), null);
            TransportInput sent = otherPeer.live(0).submitted.get(0);
            assertTrue(sent.markDispatched());
            sent.complete(TransportInputResult.committed(TASK, "shared-channel",
                    TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT));
            assertEquals(InputOutcome.Kind.COMMITTED, input.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            otherPeer.live(0).observation.complete();
            independent.close();
            assertEquals(1, otherPeer.live(0).closeCount);
        } finally {
            client.close();
            other.close();
            channel.close();
        }
    }

    @Test
    void clientCloseStillClosesTransportAndOtherExchangesAfterDetachFailure() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession one = client.openLive(subscribe(), null);
        LiveSession two = client.openLive(subscribe(), null);
        peer.live(0).closeFailure = new IllegalStateException("detach failed");
        assertThrows(IllegalStateException.class, client::close);
        assertEquals(1, peer.live(0).closeCount);
        assertEquals(1, peer.live(1).closeCount);
        assertEquals(1, peer.transportCloseCount);
        assertEquals(ObservationEnd.Kind.CANCELLED,
                one.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertEquals(ObservationEnd.Kind.CANCELLED,
                two.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
    }

    @Test
    void clientClosePublishesSiblingReadinessAndHalfCloseBeforeObservationCallbacks() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession[] sessions = {client.openLive(subscribe(), null), client.openLive(subscribe(), null)};
        List<CompletableFuture<Void>> halfCloses = List.of(
                sessions[0].halfCloseInput().toCompletableFuture(), sessions[1].halfCloseInput().toCompletableFuture());
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        CountDownLatch callbacks = new CountDownLatch(sessions.length);
        for (int i = 0; i < sessions.length; i++) {
            int sibling = 1 - i;
            sessions[i].observation().completion().thenRun(() -> {
                try {
                    assertThrows(java.util.concurrent.ExecutionException.class,
                            () -> sessions[sibling].ready().toCompletableFuture().get(2, TimeUnit.SECONDS));
                    assertThrows(java.util.concurrent.ExecutionException.class,
                            () -> halfCloses.get(sibling).get(2, TimeUnit.SECONDS));
                } catch (Throwable failure) {
                    callbackFailure.compareAndSet(null, failure);
                } finally {
                    callbacks.countDown();
                }
            });
        }
        client.close();
        assertTrue(callbacks.await(1, TimeUnit.SECONDS));
        assertNull(callbackFailure.get());
        for (int i = 0; i < sessions.length; i++) {
            assertEquals(1, peer.live(i).closeCount);
            assertEquals(ObservationEnd.Kind.CANCELLED,
                    sessions[i].observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        }
        assertEquals(1, peer.transportCloseCount);
    }

    @Test
    void clientClosePublishesSiblingInputResultsBeforeObservationCallbacks() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession[] sessions = {client.openLive(subscribe(), null), client.openLive(subscribe(), null)};
        InputHandle[] inputs = {sessions[0].sendInput(input("sibling-one", TASK, null), null),
                sessions[1].sendInput(input("sibling-two", TASK, null), null)};
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        CountDownLatch callbacks = new CountDownLatch(sessions.length);
        for (int i = 0; i < sessions.length; i++) {
            int sibling = 1 - i;
            sessions[i].observation().completion().thenRun(() -> {
                try {
                    assertEquals(InputOutcome.Kind.NOT_SENT,
                            inputs[sibling].result().toCompletableFuture().get(2, TimeUnit.SECONDS).kind());
                } catch (Throwable failure) {
                    callbackFailure.compareAndSet(null, failure);
                } finally {
                    callbacks.countDown();
                }
            });
        }
        client.close();
        assertTrue(callbacks.await(1, TimeUnit.SECONDS));
        assertNull(callbackFailure.get());
        for (int i = 0; i < sessions.length; i++) {
            assertEquals(InputOutcome.Kind.NOT_SENT, inputs[i].result().toCompletableFuture()
                    .get(1, TimeUnit.SECONDS).kind());
            assertEquals(ObservationEnd.Kind.CANCELLED,
                    sessions[i].observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(1, peer.live(i).closeCount);
        }
        assertEquals(1, peer.transportCloseCount);
    }

    @Test
    void clientCloseContinuesWhenDetachesThrowSameExceptionInstance() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession[] sessions = {client.openLive(subscribe(), null), client.openLive(subscribe(), null),
                client.openLive(subscribe(), null)};
        IllegalStateException shared = new IllegalStateException("shared detach failure");
        peer.live(0).closeFailure = shared;
        peer.live(1).closeFailure = shared;
        List<CompletableFuture<Void>> halfCloses = List.of(sessions[0].halfCloseInput().toCompletableFuture(),
                sessions[1].halfCloseInput().toCompletableFuture(), sessions[2].halfCloseInput().toCompletableFuture());
        assertTrue(assertThrows(IllegalStateException.class, client::close) == shared);
        assertEquals(0, shared.getSuppressed().length);
        for (int i = 0; i < sessions.length; i++) {
            int index = i;
            assertEquals(1, peer.live(i).closeCount);
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> sessions[index].ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> halfCloses.get(index).get(1, TimeUnit.SECONDS));
            assertEquals(ObservationEnd.Kind.CANCELLED,
                    sessions[i].observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        }
        assertEquals(1, peer.transportCloseCount);
    }

    @Test
    void readinessNotificationBoundDefaultsToSixteenAndRejectsNonpositiveOverrides() {
        assertEquals(16, new ClientConfig.Builder().build().getMaxOutstandingReadinessNotifications());
        assertEquals(3, new ClientConfig.Builder().setMaxOutstandingReadinessNotifications(3).build()
                .getMaxOutstandingReadinessNotifications());
        assertThrows(IllegalArgumentException.class,
                () -> new ClientConfig.Builder().setMaxOutstandingReadinessNotifications(0));
    }

    @Test
    void readinessReservationsAreIsolatedPerClientAndCallbacksHaveDedicatedWorkers() throws Exception {
        ClientConfig sharedConfig = new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true)
                .setMaxOutstandingReadinessNotifications(1).build();
        ReadinessNotifier notifierA = new ReadinessNotifier(1);
        ReadinessNotifier notifierB = new ReadinessNotifier(1);
        ScriptedTransport peerA = new ScriptedTransport(true);
        ScriptedTransport peerB = new ScriptedTransport(true);
        Client clientA = new Client(streamingCard(true), sharedConfig, peerA, List.of(), null, notifierA);
        Client clientB = new Client(streamingCard(true), sharedConfig, peerB, List.of(), null, notifierB);
        LiveSession a = clientA.openLive(subscribe(), null);
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        LiveSession a2 = null;
        a.ready().thenRun(() -> {
            callbackEntered.countDown();
            await(releaseCallback);
        });
        try {
            assertThrows(A2AClientException.class, () -> clientA.openLive(subscribe(), null));
            assertEquals(1, peerA.openCount, "saturated admission must fail before the SPI opener");

            LiveSession b = clientB.openLive(subscribe(), null);
            peerB.live(0).observation.markReady();
            b.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertTrue(notifierB.awaitIdle(1, TimeUnit.SECONDS));

            peerA.live(0).observation.markReady();
            assertTrue(callbackEntered.await(1, TimeUnit.SECONDS));
            LiveSession b2 = clientB.openLive(subscribe(), null);
            peerB.live(1).observation.markReady();
            b2.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertFalse(notifierA.awaitIdle(20, TimeUnit.MILLISECONDS),
                    "A retains its reservation while its synchronous callback is blocked");
            releaseCallback.countDown();
            assertTrue(notifierA.awaitIdle(1, TimeUnit.SECONDS));
            a2 = clientA.openLive(subscribe(), null);
            peerA.live(1).observation.markReady();
            a2.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
        } finally {
            releaseCallback.countDown();
            clientA.close();
            clientB.close();
            a.close();
            if (a2 != null) {
                a2.close();
            }
            for (int i = 0; i < peerB.sessions.size(); i++) {
                peerB.live(i).close();
            }
        }
        assertTrue(notifierA.awaitIdle(1, TimeUnit.SECONDS));
        assertTrue(notifierB.awaitIdle(1, TimeUnit.SECONDS));
        assertEquals(2, peerA.openCount);
    }

    @Test
    void workerProvisionFailureIsCheckedBeforeOpenAndDoesNotDamageAcceptedReservation() throws Exception {
        java.util.concurrent.atomic.AtomicInteger starts = new java.util.concurrent.atomic.AtomicInteger();
        ReadinessNotifier notifier = new ReadinessNotifier(2, thread -> {
            if (starts.incrementAndGet() == 2) {
                throw new RejectedExecutionException("injected worker-start rejection");
            }
            thread.start();
        });
        ClientConfig config = new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true)
                .setMaxOutstandingReadinessNotifications(2).build();
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = new Client(streamingCard(true), config, peer, List.of(), null, notifier);
        LiveSession accepted = client.openLive(subscribe(), null);
        try {
            assertThrows(A2AClientException.class, () -> client.openLive(subscribe(), null));
            assertEquals(1, peer.openCount);
            assertEquals(0, peer.live(0).writeCount, "failed admission cannot write or damage the accepted exchange");
            peer.live(0).observation.markReady();
            accepted.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertTrue(notifier.awaitIdle(1, TimeUnit.SECONDS));
        } finally {
            accepted.close();
            client.close();
        }
    }

    @Test
    void workerOutOfMemoryIsCheckedAtAdmissionAndSpiOpenFailureRollsBackReservation() throws Exception {
        java.util.concurrent.atomic.AtomicInteger oomStarts = new java.util.concurrent.atomic.AtomicInteger();
        ReadinessNotifier exhausted = new ReadinessNotifier(2, thread -> {
            if (oomStarts.incrementAndGet() == 1) {
                thread.start();
            } else {
                throw new OutOfMemoryError("injected worker-start failure");
            }
        });
        ScriptedTransport noIoPeer = new ScriptedTransport(true);
        ClientConfig twoSlots = new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true)
                .setMaxOutstandingReadinessNotifications(2).build();
        Client exhaustedClient = new Client(streamingCard(true), twoSlots, noIoPeer, List.of(), null, exhausted);
        LiveSession accepted = exhaustedClient.openLive(subscribe(), null);
        assertThrows(A2AClientException.class, () -> exhaustedClient.openLive(subscribe(), null));
        assertEquals(1, noIoPeer.openCount);
        assertEquals(0, noIoPeer.live(0).writeCount);

        ScriptedTransport peer = new ScriptedTransport(true);
        peer.nextOpenFailure = new IllegalStateException("injected SPI open failure");
        Client client = new Client(streamingCard(true), new ClientConfig.Builder().setProtocolVersion("1.1")
                .setStreaming(true).setMaxOutstandingReadinessNotifications(1).build(), peer, List.of(), null);
        assertThrows(A2AClientException.class, () -> client.openLive(subscribe(), null));
        LiveSession next = client.openLive(subscribe(), null);
        try {
            assertEquals(2, peer.openCount);
            peer.live(0).observation.markReady();
            next.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
            noIoPeer.live(0).observation.markReady();
            accepted.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
        } finally {
            next.close();
            client.close();
            accepted.close();
            exhaustedClient.close();
        }
    }

    @Test
    void initializationFailureCancelsOpeningAndInputDeadlinesAndClientClosesExchangeOnce() throws Exception {
        LiveOpenParams params = LiveOpenParams.sendInput(inputWithoutTask("failed-initialization", null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        exchange.observationFailure = new IllegalStateException("observation initialization failed");
        ControlledDeadlines deadlines = new ControlledDeadlines();
        ReadinessNotifier notifier = new ReadinessNotifier(1);
        ReadinessNotifier.Reservation reservation = notifier.reserve();

        assertThrows(IllegalStateException.class, () -> new LiveSessionImpl(exchange, params,
                new GenerationReliability(), streamingCard(true), "1.1", Duration.ofSeconds(30),
                Duration.ofSeconds(30), deadlines, () -> { }, () -> { }, reservation));
        assertEquals(2, deadlines.scheduledFutures.size(), "opening and initial-input deadlines were scheduled");
        assertTrue(deadlines.scheduledFutures.stream().allMatch(ScheduledFuture::isCancelled),
                "failed construction cancels every deadline owned by the partial session");
        assertEquals(0, notifier.outstandingReservations(), "failed construction releases its reservation");
        assertEquals(0, exchange.closeCount, "constructor rollback leaves exchange close ownership to Client");
        assertTrue(notifier.awaitIdle(1, TimeUnit.SECONDS));
        deadlines.shutdownNow();

        ScriptedLiveSession missingOpeningInput = new ScriptedLiveSession(params);
        missingOpeningInput.hideOpeningInput = true;
        ControlledDeadlines missingHandleDeadlines = new ControlledDeadlines();
        ReadinessNotifier missingHandleNotifier = new ReadinessNotifier(1);
        ReadinessNotifier.Reservation missingHandleReservation = missingHandleNotifier.reserve();
        assertThrows(A2AClientException.class, () -> new LiveSessionImpl(missingOpeningInput, params,
                new GenerationReliability(), streamingCard(true), "1.1", Duration.ofSeconds(30),
                Duration.ofSeconds(30), missingHandleDeadlines, () -> { }, () -> { }, missingHandleReservation));
        assertEquals(1, missingHandleDeadlines.scheduledFutures.size());
        assertTrue(missingHandleDeadlines.scheduledFutures.get(0).isCancelled());
        assertEquals(0, missingHandleNotifier.outstandingReservations());
        assertEquals(0, missingOpeningInput.closeCount,
                "a missing opening handle also leaves exchange close ownership to Client");
        missingHandleDeadlines.shutdownNow();

        ScriptedTransport peer = new ScriptedTransport(true);
        peer.nextObservationFailure = new IllegalStateException("observation initialization failed");
        ReadinessNotifier clientNotifier = new ReadinessNotifier(1);
        Client client = new Client(streamingCard(true), new ClientConfig.Builder().setProtocolVersion("1.1")
                .setStreaming(true).setMaxOutstandingReadinessNotifications(1).build(), peer, List.of(), null,
                clientNotifier);
        assertThrows(A2AClientException.class, () -> client.openLive(params, null));
        assertEquals(1, peer.live(0).closeCount, "Client closes an acquired SPI exchange exactly once");
        LiveSession recovered = client.openLive(subscribe(), null);
        try {
            assertEquals(2, peer.openCount, "failed initialization returns the reservation to the client");
        } finally {
            recovered.close();
            client.close();
        }
        assertTrue(clientNotifier.awaitIdle(1, TimeUnit.SECONDS));
    }

    @Test
    void recordedNotSentOpenerRacingObservationFailureClosesExchangeOnceAndReleasesResources() throws Exception {
        LiveOpenParams params = LiveOpenParams.sendInput(inputWithoutTask("recorded-not-sent-init-race", null));
        IllegalStateException observationFailure = new IllegalStateException("observation initialization failed");
        IllegalStateException notSentCause = new IllegalStateException("SPI opener was not sent");
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch allowSettlement = new CountDownLatch(1);
        CountDownLatch observationEntered = new CountDownLatch(1);
        CountDownLatch allowObservationFailure = new CountDownLatch(1);
        ControlledDeadlines deadlines = new ControlledDeadlines();
        ReadinessNotifier notifier = new ReadinessNotifier(1);
        ScriptedTransport peer = new ScriptedTransport(true);
        peer.nextOpeningResult = TransportInputResult.notSent(TASK, notSentCause);
        peer.nextObservationFailure = observationFailure;
        peer.nextObservationEntered = observationEntered;
        peer.allowFirstObservationFailure = allowObservationFailure;
        Client client = new Client(streamingCard(true), new ClientConfig.Builder().setProtocolVersion("1.1")
                .setStreaming(true).setMaxOutstandingReadinessNotifications(1).build(), peer, List.of(), null,
                notifier, deadlines, () -> {
                    callbackEntered.countDown();
                    await(allowSettlement);
                });
        AtomicReference<Throwable> openFailure = new AtomicReference<>();
        Thread opener = new Thread(() -> {
            try {
                client.openLive(params, null);
                openFailure.set(new AssertionError("initialization unexpectedly succeeded"));
            } catch (Throwable failure) {
                openFailure.set(failure);
            }
        }, "p5-recorded-not-sent-initialization-race");
        opener.setDaemon(true);
        try {
            opener.start();
            assertTrue(observationEntered.await(1, TimeUnit.SECONDS), "constructor acquired and queried SPI exchange");
            assertTrue(callbackEntered.await(1, TimeUnit.SECONDS), "recorded NOT_SENT result reached its observer");
            allowSettlement.countDown();
            assertTrue(peer.live(0).exchangeClosed.await(1, TimeUnit.SECONDS),
                    "the opener result races constructor rollback while observation() is blocked");
            assertEquals(1, peer.live(0).closeCount, "the session and rollback share one transport close owner");
            allowObservationFailure.countDown();
            opener.join(1000);
            assertFalse(opener.isAlive());
            assertTrue(openFailure.get() instanceof A2AClientException);
            assertEquals("observation initialization failed", openFailure.get().getCause().getMessage());
            assertEquals(2, deadlines.scheduledFutures.size());
            assertTrue(deadlines.scheduledFutures.stream().allMatch(ScheduledFuture::isCancelled),
                    "rollback cancels opening and opener deadlines even after the result callback removed its state");
            assertTrue(notifier.awaitIdle(1, TimeUnit.SECONDS));
            assertEquals(0, notifier.outstandingReservations());
            assertEquals(1, peer.live(0).closeCount);
        } finally {
            allowSettlement.countDown();
            allowObservationFailure.countDown();
            opener.join(1000);
            client.close();
            deadlines.shutdownNow();
        }
    }

    @Test
    void mailboxCommitAndHalfCloseGateAreOneLifecycleTransition() throws Exception {
        CountDownLatch commitEntered = new CountDownLatch(1);
        CountDownLatch allowCommit = new CountDownLatch(1);
        ReadinessNotifier notifier = new ReadinessNotifier(1, Thread::start, () -> {
            commitEntered.countDown();
            await(allowCommit);
        });
        ReadinessNotifier.Reservation reservation = notifier.reserve();
        ScriptedLiveSession exchange = new ScriptedLiveSession(null);
        ControlledDeadlines deadlines = new ControlledDeadlines();
        LiveSessionImpl live = new LiveSessionImpl(exchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2),
                deadlines, () -> { }, () -> { }, reservation);
        Thread readyPublisher = new Thread(exchange.observation::markReady, "p5-mailbox-commit-publication");
        CountDownLatch halfCloseCallStarted = new CountDownLatch(1);
        Thread halfClose = new Thread(() -> {
            halfCloseCallStarted.countDown();
            live.halfCloseInput();
        }, "p5-mailbox-commit-half-close");
        try {
            readyPublisher.start();
            assertTrue(commitEntered.await(1, TimeUnit.SECONDS), "readiness publication reaches mailbox commit");
            halfClose.start();
            assertTrue(halfCloseCallStarted.await(1, TimeUnit.SECONDS));
            awaitThreadBlocked(halfClose, 1000);
            assertEquals(0, exchange.halfCloseCount, "half-close cannot reach the SPI before mailbox commit");
            allowCommit.countDown();
            readyPublisher.join(1000);
            halfClose.join(1000);
            assertFalse(readyPublisher.isAlive());
            assertFalse(halfClose.isAlive());
            assertEquals(1, exchange.halfCloseCount);
        } finally {
            allowCommit.countDown();
            live.close();
            deadlines.shutdownNow();
        }
        assertTrue(notifier.awaitIdle(1, TimeUnit.SECONDS));
    }

    @Test
    void actualClientCloseSealsAdmissionAndPublishesExistingReservationWithoutJoiningCallback() throws Exception {
        ClientConfig config = new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true)
                .setMaxOutstandingReadinessNotifications(1).build();
        ReadinessNotifier notifier = new ReadinessNotifier(1);
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = new Client(streamingCard(true), config, peer, List.of(), null, notifier);
        LiveSession live = client.openLive(subscribe(), null);
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        live.ready().whenComplete((ignored, failure) -> {
            callbackEntered.countDown();
            await(releaseCallback);
        });
        try {
            client.close();
            assertEquals(1, peer.transportCloseCount);
            assertThrows(A2AClientException.class, () -> client.openLive(subscribe(), null));
            assertEquals(1, peer.openCount, "client close seals readiness admission before another SPI open");

            live.close();
            assertTrue(callbackEntered.await(1, TimeUnit.SECONDS));
            assertFalse(notifier.awaitIdle(20, TimeUnit.MILLISECONDS),
                    "client close does not wait for user readiness continuations");
        } finally {
            releaseCallback.countDown();
            live.close();
        }
        assertTrue(notifier.awaitIdle(1, TimeUnit.SECONDS));
        assertEquals(1, peer.live(0).closeCount);
    }

    @Test
    void blockedReadinessCallbacksDoNotStarveInputResultPublicationOrAnotherAdmittedSession() throws Exception {
        ClientConfig config = new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true)
                .setMaxOutstandingReadinessNotifications(3).build();
        ReadinessNotifier notifier = new ReadinessNotifier(3);
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = new Client(streamingCard(true), config, peer, List.of(), null, notifier);
        LiveSession[] sessions = new LiveSession[] {
                client.openLive(subscribe(), null), client.openLive(subscribe(), null), client.openLive(subscribe(), null)
        };
        String[] references = {"readiness-input-1", "readiness-input-2"};
        CountDownLatch submitted = new CountDownLatch(2);
        CountDownLatch[] releaseReadinessCallback = {new CountDownLatch(1), new CountDownLatch(1)};
        CountDownLatch[] resultContinuation = {new CountDownLatch(1), new CountDownLatch(1)};
        CountDownLatch thirdReady = new CountDownLatch(1);
        List<CompletableFuture<InputOutcome>> outcomes = List.of(new CompletableFuture<>(), new CompletableFuture<>());
        List<AtomicReference<InputHandle>> handles = List.of(new AtomicReference<>(), new AtomicReference<>());
        try {
            peer.live(0).dispatchOnSubmit = true;
            peer.live(1).dispatchOnSubmit = true;
            for (int i = 0; i < 2; i++) {
                final int index = i;
                sessions[i].ready().thenRun(() -> {
                    try {
                        InputHandle handle = sessions[index].sendInput(input(references[index], TASK, null), null);
                        handles.get(index).set(handle);
                        handle.result().whenComplete((outcome, failure) -> {
                            if (failure == null) {
                                outcomes.get(index).complete(outcome);
                            } else {
                                outcomes.get(index).completeExceptionally(failure);
                            }
                            resultContinuation[index].countDown();
                            releaseReadinessCallback[index].countDown();
                        });
                        submitted.countDown();
                        await(releaseReadinessCallback[index]);
                    } catch (Throwable failure) {
                        outcomes.get(index).completeExceptionally(failure);
                    }
                });
            }
            sessions[2].ready().thenRun(thirdReady::countDown);
            peer.live(0).observation.markReady();
            peer.live(1).observation.markReady();
            peer.live(0).observation.publish(frame(status(1)));
            peer.live(1).observation.publish(frame(status(1)));
            assertTrue(submitted.await(1, TimeUnit.SECONDS), "callbacks should submit input; callback outcomes="
                    + outcomes.stream().map(result -> result.isCompletedExceptionally() ? "failed" : "pending").toList());
            peer.live(2).observation.markReady();
            assertTrue(thirdReady.await(1, TimeUnit.SECONDS),
                    "third admitted readiness publication runs while two continuations await input results");
            assertEquals(1L, releaseReadinessCallback[0].getCount());
            assertEquals(1L, releaseReadinessCallback[1].getCount());

            for (int i = 0; i < 2; i++) {
                TransportInput transportInput = peer.live(i).submitted.get(0);
                assertNotNull(handles.get(i).get());
                assertTrue(transportInput.wasDispatched());
                assertTrue(transportInput.complete(TransportInputResult.committed(TASK, references[i],
                        TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE)));
                peer.live(i).observation.publish(frame(messageUpdate(references[i], 2)));
            }
            assertTrue(resultContinuation[0].await(1, TimeUnit.SECONDS),
                    "input-result continuations release their readiness callbacks");
            assertTrue(resultContinuation[1].await(1, TimeUnit.SECONDS),
                    "input-result continuations release their readiness callbacks");
            for (CompletableFuture<InputOutcome> outcome : outcomes) {
                assertEquals(InputOutcome.Kind.COMMITTED, outcome.get(2, TimeUnit.SECONDS).kind());
            }
        } finally {
            releaseReadinessCallback[0].countDown();
            releaseReadinessCallback[1].countDown();
            client.close();
            for (LiveSession session : sessions) {
                session.close();
            }
        }
        assertTrue(notifier.awaitIdle(2, TimeUnit.SECONDS));
    }

    @Test
    void preReadyObservationCancellationDetachesBeforeBlockingCompletionCallbacks() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        ReadinessNotifier notifier = new ReadinessNotifier(1);
        Client client = new Client(streamingCard(true), new ClientConfig.Builder().setProtocolVersion("1.1")
                .setStreaming(true).build(), peer, List.of(), null, notifier);
        LiveSession live = client.openLive(subscribe(), null);
        CountDownLatch completionCallbackEntered = new CountDownLatch(1);
        AtomicReference<Throwable> readinessFailure = new AtomicReference<>();
        live.observation().completion().thenRun(() -> {
            completionCallbackEntered.countDown();
            try {
                live.ready().toCompletableFuture().join();
            } catch (java.util.concurrent.CompletionException expected) {
                readinessFailure.set(expected.getCause());
            }
        });
        Thread cancellation = new Thread(live.observation()::cancel, "p5-pre-ready-observation-cancel");
        cancellation.setDaemon(true);
        try {
            cancellation.start();
            assertTrue(completionCallbackEntered.await(1, TimeUnit.SECONDS));
            cancellation.join(1000);
            assertFalse(cancellation.isAlive(), "detach settles readiness before completion callbacks can wait on it");
            assertNotNull(readinessFailure.get());
            assertEquals(ObservationEnd.Kind.CANCELLED,
                    live.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(1, peer.live(0).closeCount);
        } finally {
            cancellation.join(1000);
            live.close();
            client.close();
        }
        assertTrue(notifier.awaitIdle(1, TimeUnit.SECONDS));
    }

    @Test
    void preReadyCancellationAndHalfCloseCallbacksCanWaitForEachOther() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        ReadinessNotifier notifier = new ReadinessNotifier(1);
        Client client = new Client(streamingCard(true), new ClientConfig.Builder().setProtocolVersion("1.1")
                .setStreaming(true).build(), peer, List.of(), null, notifier);
        LiveSession live = client.openLive(subscribe(), null);
        java.util.concurrent.CompletionStage<Void> halfClose = live.halfCloseInput();
        CountDownLatch halfCloseCallbackEntered = new CountDownLatch(1);
        CountDownLatch observationCallbackEntered = new CountDownLatch(1);
        CompletableFuture<Void> halfCloseCallbackReturned = new CompletableFuture<>();
        CompletableFuture<Void> observationCallbackReturned = new CompletableFuture<>();
        halfClose.whenComplete((ignored, failure) -> {
            halfCloseCallbackEntered.countDown();
            try {
                live.observation().completion().toCompletableFuture().join();
                halfCloseCallbackReturned.complete(null);
            } catch (Throwable callbackFailure) {
                halfCloseCallbackReturned.completeExceptionally(callbackFailure);
            }
        });
        live.observation().completion().whenComplete((ignored, failure) -> {
            observationCallbackEntered.countDown();
            try {
                halfClose.toCompletableFuture().join();
                observationCallbackReturned.complete(null);
            } catch (java.util.concurrent.CompletionException expectedFailure) {
                observationCallbackReturned.complete(null);
            } catch (Throwable callbackFailure) {
                observationCallbackReturned.completeExceptionally(callbackFailure);
            }
        });
        Thread cancellation = new Thread(live.observation()::cancel, "p5-pre-ready-cancel-half-close-cycle");
        cancellation.setDaemon(true);
        try {
            cancellation.start();
            cancellation.join(1000);
            assertFalse(cancellation.isAlive(), "detach cannot wait inline for the half-close callback");
            assertTrue(halfCloseCallbackEntered.await(1, TimeUnit.SECONDS));
            assertTrue(observationCallbackEntered.await(1, TimeUnit.SECONDS));
            halfCloseCallbackReturned.get(1, TimeUnit.SECONDS);
            observationCallbackReturned.get(1, TimeUnit.SECONDS);
            assertEquals(ObservationEnd.Kind.CANCELLED,
                    live.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> halfClose.toCompletableFuture().get(1, TimeUnit.SECONDS));
            assertEquals(0, peer.live(0).halfCloseCount,
                    "pre-ready cancellation settles half-close locally without sending it to the peer");
            assertEquals(1, peer.live(0).closeCount);
        } finally {
            cancellation.join(1000);
            live.close();
            client.close();
        }
        assertTrue(notifier.awaitIdle(1, TimeUnit.SECONDS));
    }

    @Test
    void explicitCloseClaimsReadinessFailureBeforeConcurrentOpeningRejection() throws Exception {
        LiveOpenParams params = LiveOpenParams.sendInput(inputWithoutTask("close-claim-race", null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        ControlledDeadlines deadlines = new ControlledDeadlines();
        ReadinessNotifier notifier = new ReadinessNotifier(1);
        CountDownLatch closeClaimed = new CountDownLatch(1);
        CountDownLatch allowCleanup = new CountDownLatch(1);
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(30), Duration.ofSeconds(30), deadlines,
                () -> { }, () -> { }, () -> {
                    closeClaimed.countDown();
                    await(allowCleanup);
                }, notifier.reserve());
        Thread closer = new Thread(live::close, "p5-close-readiness-claim");
        closer.setDaemon(true);
        try {
            closer.start();
            assertTrue(closeClaimed.await(1, TimeUnit.SECONDS), "close claimed readiness while holding lifecycle lock");
            assertFalse(exchange.openingInput.complete(TransportInputResult.rejected(TASK, "close-claim-race",
                    new IllegalStateException("late opener rejection"))));
            allowCleanup.countDown();
            closer.join(1000);
            assertFalse(closer.isAlive());
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals("Live session closed before ready", failureOf(live.ready()).getMessage());
            assertEquals("Live session closed before ready", failureOf(live.observation().ready()).getMessage());
            assertEquals(1, exchange.closeCount);
        } finally {
            allowCleanup.countDown();
            closer.join(1000);
            live.close();
            deadlines.shutdownNow();
        }
        assertTrue(notifier.awaitIdle(1, TimeUnit.SECONDS));
    }

    @Test
    void normalBuilderForwardsLiveAndHonorsWrapperCapabilityIntersection() throws Exception {
        ScriptedTransport capablePeer = new ScriptedTransport(true);
        Phase5TestClientTransportProvider.nextTransport = capablePeer;
        Phase5TestClientTransportWrapper.mode = Phase5TestClientTransportWrapper.Mode.FORWARD_LIVE;
        ClientConfig config = new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true).build();
        Client built = Client.builder(streamingCard(Phase5TestClientTransportProvider.PROTOCOL, true))
                .clientConfig(config)
                .withTransport(ScriptedTransport.class, new Phase5TestClientTransportConfig())
                .build();
        LiveSession session = built.openLive(subscribe(), null);
        assertEquals(1, capablePeer.openCount);
        markReady(session, capablePeer.live(0));
        session.close();

        ScriptedTransport restrictedPeer = new ScriptedTransport(true);
        Phase5TestClientTransportProvider.nextTransport = restrictedPeer;
        Phase5TestClientTransportWrapper.mode = Phase5TestClientTransportWrapper.Mode.REMOVE_LIVE;
        Client restricted = Client.builder(streamingCard(Phase5TestClientTransportProvider.PROTOCOL, true))
                .clientConfig(config)
                .withTransport(ScriptedTransport.class, new Phase5TestClientTransportConfig())
                .build();
        assertThrows(A2AClientException.class, () -> restricted.openLive(subscribe(), null));
        assertEquals(0, restrictedPeer.openCount);
        Phase5TestClientTransportWrapper.mode = Phase5TestClientTransportWrapper.Mode.OFF;
        Phase5TestClientTransportProvider.nextTransport = null;
    }

    @Test
    void subscribeReadinessDoesNotInventABaselineAndOwnsOnlyItsExchange() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession live = client.openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);

        assertNull(live.openingInput());
        exchange.observation.markReady();
        live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
        live.observation().ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(ViewSync.NO_BASELINE, live.observation().currentView().sync());
        exchange.observation.publish(frame(status(1)));
        assertEquals(ViewSync.NO_BASELINE, live.observation().currentView().sync());
        assertEquals(0, exchange.submitted.size());

        live.close();
        assertEquals(1, exchange.closeCount);
        assertEquals(0, peer.transportCloseCount);
    }

    @Test
    void silentAttachReadiesWithoutBaselineButKeepsUplinkGatedUntilInputExpiry() throws Exception {
        ScriptedLiveSession exchange = new ScriptedLiveSession(null);
        LiveSessionImpl live = new LiveSessionImpl(exchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofMillis(40), Duration.ofSeconds(2));
        exchange.observation.markReady();
        live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
        live.observation().ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(ViewSync.NO_BASELINE, live.observation().currentView().sync());
        InputHandle queued = live.sendInput(input("silent-attach", TASK, null), null);
        assertEquals(InputOutcome.Kind.NOT_SENT,
                queued.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertTrue(exchange.submitted.isEmpty());
        assertEquals(0, exchange.closeCount, "readiness must cancel the opening deadline for a silent attach");
        live.close();
    }

    @Test
    void queuedWrongTaskTargetIsRevalidatedWhenServerBindingArrives() throws Exception {
        ScriptedLiveSession exchange = new ScriptedLiveSession(null);
        LiveSessionImpl live = new LiveSessionImpl(exchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        exchange.observation.markReady();
        InputHandle wrongTask = live.sendInput(input("wrong-target", "another-task", null), null);
        assertTrue(exchange.submitted.isEmpty());
        exchange.observation.publish(frame(status(1)));
        live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.NOT_SENT,
                wrongTask.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertTrue(exchange.submitted.isEmpty());
        live.close();
    }

    @Test
    void explicitOneZeroDisabledStreamingAndMissingLiveCapabilityFailBeforeIo() {
        ScriptedTransport oneZeroPeer = new ScriptedTransport(true);
        Client oneZero = client(oneZeroPeer, true, true, "1.0");
        assertThrows(A2AClientException.class, () -> oneZero.openLive(subscribe(), null));
        assertEquals(0, oneZeroPeer.openCount);

        ScriptedTransport cardDisabledPeer = new ScriptedTransport(true);
        Client cardDisabled = client(cardDisabledPeer, true, false, "1.1");
        assertThrows(A2AClientException.class, () -> cardDisabled.openLive(subscribe(), null));
        assertEquals(0, cardDisabledPeer.openCount);

        ScriptedTransport clientDisabledPeer = new ScriptedTransport(true);
        Client clientDisabled = client(clientDisabledPeer, false, true, "1.1");
        assertThrows(A2AClientException.class, () -> clientDisabled.openLive(subscribe(), null));
        assertEquals(0, clientDisabledPeer.openCount);

        ScriptedTransport noLivePeer = new ScriptedTransport(false);
        Client noLive = client(noLivePeer, true, true, "1.1");
        assertThrows(A2AClientException.class, () -> noLive.openLive(subscribe(), null));
        assertEquals(0, noLivePeer.openCount);
        assertThrows(UnsupportedOperationException.class, () -> new StubVersionedTransport("1.1")
                .openLive(subscribe(), SpiCallOptions.defaults(), null));

        ScriptedTransport wrappedPeer = new ScriptedTransport(true);
        MissingLiveWrapper wrapper = new MissingLiveWrapper(wrappedPeer);
        ClientConfig wrappedConfig = new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true).build();
        Client wrappedClient = new Client(streamingCard(true), wrappedConfig, wrapper, List.of(), null);
        assertThrows(A2AClientException.class, () -> wrappedClient.openLive(subscribe(), null));
        assertEquals(0, wrapper.openCount);
        assertEquals(0, wrappedPeer.openCount);
    }

    @Test
    void correlatedOpeningRejectionBeforeAndAfterReadinessHasDifferentSessionEffect() throws Exception {
        ScriptedTransport beforePeer = new ScriptedTransport(true);
        LiveSession before = client(beforePeer, true, true, "1.1")
                .openLive(LiveOpenParams.sendInput(input("open-before", TASK, null)), null);
        ScriptedLiveSession beforeExchange = beforePeer.live(0);
        beforeExchange.openingInput.complete(TransportInputResult.rejected(TASK, "open-before",
                new A2AClientException("rejected before readiness")));

        assertEquals(InputOutcome.Kind.REJECTED,
                before.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> before.ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
        assertEquals(ObservationEnd.Kind.FAILED,
                before.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());

        ScriptedTransport afterPeer = new ScriptedTransport(true);
        LiveSession after = client(afterPeer, true, true, "1.1")
                .openLive(LiveOpenParams.sendInput(input("open-after", TASK, null)), null);
        ScriptedLiveSession afterExchange = afterPeer.live(0);
        afterExchange.openingInput.markDispatched();
        afterExchange.observation.markReady();
        afterExchange.observation.publish(frame(status(1)));
        after.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
        afterExchange.openingInput.complete(TransportInputResult.rejected(TASK, "open-after",
                new A2AClientException("late opener rejection")));

        assertEquals(InputOutcome.Kind.REJECTED,
                after.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertEquals(ObservationEnd.Kind.FAILED,
                after.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
    }

    @Test
    void cancellationReconcilesRecordedCommitWhileNotificationsArePaused() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);
        InputHandle handle = live.sendInput(input("paused-commit", TASK, null), null);
        TransportInput input = exchange.submitted.get(0);

        try (NotificationPause ignored = pauseNotifications()) {
            assertTrue(input.markDispatched());
            assertTrue(input.complete(TransportInputResult.committed(TASK, "paused-commit",
                    TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT)));
            TransportInputResult recorded = input.currentResult();
            assertNotNull(recorded);
            assertEquals(TransportInputResult.Kind.COMMITTED, recorded.kind());
            assertFalse(input.result().toCompletableFuture().isDone(), "result notification must still be paused");
            assertFalse(input.dispatchDecision().toCompletableFuture().isDone(),
                    "dispatch notification must still be paused");

            handle.cancel();
            assertTrue(handle.isDone(), "cancellation must settle from the recorded commit");
        }
        try {
            assertEquals(InputOutcome.Kind.COMMITTED,
                    handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        } finally {
            live.close();
        }
    }

    @Test
    void openingTaskUsesRecordedPermitBeforeDelayedDispatchNotification() throws Exception {
        LiveOpenParams params = LiveOpenParams.sendInput(input("opening-paused", TASK, null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        InputHandle queued = live.sendInput(input("queued-after-opening", TASK, null), null);
        exchange.observation.markReady();
        live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);

        try (NotificationPause ignored = pauseNotifications()) {
            TransportInput opener = exchange.openingInput;
            assertNotNull(opener);
            assertTrue(opener.markDispatched());
            assertFalse(opener.dispatchDecision().toCompletableFuture().isDone(),
                    "opening dispatch notification must still be paused");
            exchange.observation.publish(frame(openingTask()));
            assertEquals(1, exchange.submitted.size(),
                    "the frame's authoritative pre-write decision must bind and release queued input");
            assertFalse(queued.result().toCompletableFuture().isDone());
        } finally {
            live.close();
        }
    }

    @Test
    void openerStreamErrorUsesDispatchProvenanceCapturedAtFrameAdmission() throws Exception {
        LiveOpenParams params = LiveOpenParams.sendInput(input("opener-error", TASK, null));

        ScriptedLiveSession beforePeer = new ScriptedLiveSession(params);
        LiveSessionImpl before = new LiveSessionImpl(beforePeer, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        try {
            beforePeer.observation.markReady();
            before.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
            TransportFrame matchingError = streamErrorFrame("opener-error");

            before.beforeFrame(matchingError);
            assertTrue(beforePeer.openingInput.markDispatched());
            before.afterFrame(matchingError);

            assertNull(beforePeer.openingInput.currentResult(),
                    "a matching error admitted before dispatch is not rejection evidence");
            assertFalse(before.openingInput().result().toCompletableFuture().isDone());
            assertFalse(before.observation().completion().toCompletableFuture().isDone(),
                    "an ineligible opening error must leave the exchange usable");
        } finally {
            before.close();
        }

        ScriptedLiveSession afterPeer = new ScriptedLiveSession(params);
        LiveSessionImpl after = new LiveSessionImpl(afterPeer, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        try {
            afterPeer.observation.markReady();
            after.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertTrue(afterPeer.openingInput.markDispatched());
            TransportFrame matchingError = streamErrorFrame("opener-error");

            after.beforeFrame(matchingError);
            after.afterFrame(matchingError);

            assertEquals(InputOutcome.Kind.REJECTED,
                    after.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(ObservationEnd.Kind.FAILED,
                    after.observation().completion().toCompletableFuture()
                            .get(1, TimeUnit.SECONDS).kind(),
                    "a definitive dispatched opener error fails the established exchange");
        } finally {
            after.close();
        }
    }

    @Test
    void openerCancellationAndExpirySettleWithoutPeerTerminalResults() throws Exception {
        ScriptedLiveSession cancelledPeer = new ScriptedLiveSession(
                LiveOpenParams.sendInput(input("cancel-opener", TASK, null)));
        LiveSessionImpl cancelled = new LiveSessionImpl(cancelledPeer,
                LiveOpenParams.sendInput(input("cancel-opener", TASK, null)), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        cancelled.openingInput().cancel();
        InputOutcome cancelledOutcome = cancelled.openingInput().result().toCompletableFuture()
                .get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.NOT_SENT, cancelledOutcome.kind());
        assertTrue(cancelledOutcome.cause() instanceof java.util.concurrent.CancellationException);
        assertFalse(cancelled.ready().toCompletableFuture().isDone());
        assertEquals(0, cancelledPeer.closeCount);
        cancelled.close();

        LiveOpenParams expiringParams = LiveOpenParams.sendInput(input("expire-opener", TASK, null));
        ScriptedLiveSession expiredPeer = new ScriptedLiveSession(expiringParams);
        LiveSessionImpl expired = new LiveSessionImpl(expiredPeer, expiringParams, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofMillis(40), Duration.ofSeconds(2));
        InputOutcome expiredOutcome = expired.openingInput().result().toCompletableFuture()
                .get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.NOT_SENT, expiredOutcome.kind());
        assertTrue(expiredOutcome.cause() instanceof java.util.concurrent.TimeoutException);
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> expired.ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
        assertTrue(expiredPeer.awaitClosed(1, TimeUnit.SECONDS));
        assertEquals(1, expiredPeer.closeCount);
    }

    @Test
    void deferredInputKeepsCallContextCapturedAtAdmissionAcrossReadinessCallback() throws Exception {
        ScriptedLiveSession exchange = new ScriptedLiveSession(null);
        ThreadLocal<String> callbackContext = new ThreadLocal<>();
        exchange.callbackContext = callbackContext;
        LiveSessionImpl live = new LiveSessionImpl(exchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        ClientCallContext admission = new ClientCallContext(Map.of("admission", "A"), Map.of());
        exchange.pauseSubmitReturn();
        callbackContext.set("A");
        InputHandle handle = live.sendInput(input("context-capture", TASK, null), admission);
        String admissionThread = exchange.captureThreadName;
        callbackContext.remove();
        assertTrue(exchange.submitted.isEmpty(), "input remains deferred until readiness");

        Thread readinessCallback = new Thread(() -> {
            callbackContext.set("B");
            exchange.observation.markReady();
            exchange.observation.publish(frame(status(1)));
            callbackContext.remove();
        }, "p5-context-readiness-callback");
        try {
            readinessCallback.start();
            live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertTrue(exchange.awaitSubmitEntered());
            assertEquals("A", exchange.captureContextMarker);
            assertEquals("B", exchange.dispatchContextMarker);
            assertFalse(admissionThread.equals(exchange.dispatchThreadName));
            assertSame(admission, exchange.lastSubmittedContext);
            assertFalse(handle.result().toCompletableFuture().isDone());
        } finally {
            exchange.allowSubmitReturn();
            readinessCallback.join(1000);
            live.close();
        }
        assertEquals(InputOutcome.Kind.NOT_SENT, handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
    }

    @Test
    void repeatedAcceptedHalfCloseReturnsEstablishedOutcomeWithoutRecapturingContext() throws Exception {
        ScriptedLiveSession exchange = new ScriptedLiveSession(null);
        LiveSessionImpl live = new LiveSessionImpl(exchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        markReady(live, exchange);
        CompletionStage<Void> accepted = live.halfCloseInput();
        assertTrue(exchange.halfCloseCalled.await(1, TimeUnit.SECONDS));
        int captures = exchange.captureCallCount;
        exchange.halfClose.complete(null);
        accepted.toCompletableFuture().get(1, TimeUnit.SECONDS);

        exchange.captureFailure = new IllegalStateException("context capture must not run again");
        CompletionStage<Void> repeated = live.halfCloseInput();
        repeated.toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(captures, exchange.captureCallCount);
        live.close();
    }

    @Test
    void submittedInputExpiryKeepsTimeoutCauseWhenPeerReturnsNoResult() throws Exception {
        ScriptedLiveSession exchange = new ScriptedLiveSession(null);
        LiveSessionImpl live = new LiveSessionImpl(exchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofMillis(80), Duration.ofSeconds(2));
        markReady(live, exchange);
        InputHandle submitted = live.sendInput(input("expire-submitted", TASK, null), null);
        TransportInput peerInput = exchange.submitted.get(0);
        InputOutcome result = submitted.result().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.NOT_SENT, result.kind());
        assertTrue(result.cause() instanceof java.util.concurrent.TimeoutException);
        assertEquals(TransportInput.DispatchDecision.DEADLINE_EXPIRED, peerInput.currentDispatchDecision());
        live.close();
    }

    @Test
    void openerAcknowledgementMustMatchReferenceBeforeItBindsAndFlushesQueuedInput() throws Exception {
        LiveOpenParams params = LiveOpenParams.sendInput(input("opener-reference", TASK, null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        InputHandle queued = live.sendInput(input("queued-after-headers", TASK, null), null);
        exchange.observation.markReady();
        live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertTrue(exchange.submitted.isEmpty());

        exchange.openingInput.markDispatched();
        exchange.openingInput.complete(TransportInputResult.committed(TASK, "wrong-reference",
                TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT));
        assertTrue(exchange.submitted.isEmpty(), "uncorrelated opener acknowledgement must not release uplink");
        assertFalse(queued.result().toCompletableFuture().isDone());

        exchange.observation.publish(frame(status(1)));
        assertTrue(exchange.submitted.isEmpty(), "a later status update cannot prove a send opener was accepted");
        assertFalse(queued.result().toCompletableFuture().isDone());

        exchange.observation.publish(frame(openingTask()));
        assertEquals(1, exchange.submitted.size());
        assertTrue(exchange.submitted.get(0).markDispatched());
        live.close();
    }

    @Test
    void failureBeforeSubmitReturnsClosesPermitAndSettlesNotSent() throws Exception {
        ScriptedLiveSession exchange = new ScriptedLiveSession(null);
        LiveSessionImpl live = new LiveSessionImpl(exchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        markReady(live, exchange);
        IllegalStateException peerFailure = new IllegalStateException("submit failed before return");
        exchange.failNextInputBeforeReturn = peerFailure;

        InputHandle handle = live.sendInput(input("fail-before-permit", TASK, null), null);
        TransportInput input = exchange.submitted.get(0);
        InputOutcome result = handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.NOT_SENT, result.kind());
        assertEquals(peerFailure, result.cause());
        assertEquals(TransportInput.DispatchDecision.INVALID, input.currentDispatchDecision());
        assertFalse(input.markDispatched(), "a terminal pre-dispatch failure must close the SPI permit");
        live.close();
    }

    @Test
    void terminalNotSentBeforeSubmitReturnsClosesPermitAndPreventsWrite() throws Exception {
        ScriptedLiveSession exchange = new ScriptedLiveSession(null);
        LiveSessionImpl live = new LiveSessionImpl(exchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        markReady(live, exchange);
        IllegalStateException noWrite = new IllegalStateException("input was not submitted");
        exchange.completeNextInputBeforeReturn = TransportInputResult.notSent(TASK, noWrite);

        InputHandle handle = live.sendInput(input("not-sent-before-return", TASK, null), null);
        TransportInput input = exchange.submitted.get(0);
        InputOutcome result = handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.NOT_SENT, result.kind());
        assertEquals(noWrite, result.cause());
        assertFalse(exchange.attemptWrite(input));
        assertEquals(0, exchange.writeCount);
        live.close();
    }

    @Test
    void localSettlementAndExactResultsAreOrderedWhileSubmissionIsStillBlocked() throws Exception {
        for (TransportInput.DispatchDecision denial : List.of(TransportInput.DispatchDecision.CANCELLED,
                TransportInput.DispatchDecision.DEADLINE_EXPIRED, TransportInput.DispatchDecision.SESSION_CLOSED)) {
            assertSettlementWhileSubmitBlocked(denial, false, null);
            assertSettlementWhileSubmitBlocked(denial, true, null);
            assertSettlementWhileSubmitBlocked(denial, true, TransportInputResult.Kind.COMMITTED);
            assertSettlementWhileSubmitBlocked(denial, true, TransportInputResult.Kind.REJECTED);
        }
    }

    private void assertSettlementWhileSubmitBlocked(TransportInput.DispatchDecision denial, boolean permitFirst,
            TransportInputResult.@Nullable Kind exactFirst) throws Exception {
        String reference = "blocked-input";
        ControlledDeadlines deadlines = new ControlledDeadlines();
        ScriptedLiveSession exchange = new ScriptedLiveSession(null);
        exchange.dispatchOnSubmit = permitFirst;
        exchange.pauseSubmitReturn();
        TransportInputResult commit = TransportInputResult.committed(TASK, reference,
                TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT);
        if (exactFirst != null) {
            exchange.completeNextInputBeforeReturn = exactFirst == TransportInputResult.Kind.COMMITTED ? commit
                    : TransportInputResult.rejected(TASK, reference, new IllegalArgumentException("Peer rejected"));
        }

        LiveSessionImpl live = new LiveSessionImpl(exchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(10), Duration.ofSeconds(10), deadlines);
        exchange.observation.markReady();
        InputHandle handle = live.sendInput(input(reference, TASK, null), null);
        CompletableFuture<Void> submitting = new CompletableFuture<>();
        Thread submitter = new Thread(() -> {
            try {
                exchange.observation.publish(frame(status(1)));
                submitting.complete(null);
            } catch (RuntimeException | Error failure) {
                submitting.completeExceptionally(failure);
            }
        }, "p5-submit-blocked");
        submitter.setDaemon(true);
        TransportInput input;
        TransportInputResult.Kind expectedSpi;
        InputOutcome.Kind expectedPublic;
        try {
            try (NotificationPause ignored = pauseNotifications()) {
                submitter.start();
                assertTrue(exchange.awaitSubmitEntered());
                input = exchange.submitted.get(0);
                assertFalse(submitting.isDone());
                assertFalse(input.dispatchDecision().toCompletableFuture().isDone());
                assertFalse(input.result().toCompletableFuture().isDone());
                switch (denial) {
                    case CANCELLED -> handle.cancel();
                    case DEADLINE_EXPIRED -> deadlines.fireLast();
                    case SESSION_CLOSED -> live.close();
                    default -> throw new AssertionError(denial);
                }

                assertTrue(handle.isDone(), "public outcome must be recorded before submit exits or SPI notifies");
                assertEquals(permitFirst ? TransportInput.DispatchDecision.PERMITTED : denial,
                        input.currentDispatchDecision());
                expectedSpi = exactFirst != null ? exactFirst
                        : permitFirst ? TransportInputResult.Kind.INDETERMINATE : TransportInputResult.Kind.NOT_SENT;
                expectedPublic = InputOutcome.Kind.valueOf(expectedSpi.name());
                TransportInputResult recorded = input.currentResult();
                assertNotNull(recorded);
                assertEquals(expectedSpi, recorded.kind());
                assertFalse(exchange.attemptWrite(input), "the settled input grants no additional write");
                assertEquals(permitFirst ? 1 : 0, exchange.writeCount);
                assertFalse(input.complete(commit));
                assertFalse(input.fail(new IllegalStateException("Late failure")));
            }

            assertFalse(submitting.isDone());
            assertEquals(expectedSpi, input.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(permitFirst ? TransportInput.DispatchDecision.PERMITTED : denial,
                    input.dispatchDecision().toCompletableFuture().get(1, TimeUnit.SECONDS));
            if (permitFirst) {
                input.dispatched().toCompletableFuture().get(1, TimeUnit.SECONDS);
            } else {
                assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> input.dispatched().toCompletableFuture().get(1, TimeUnit.SECONDS));
            }
            InputOutcome result = handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertEquals(expectedPublic, result.kind());
            if (denial == TransportInput.DispatchDecision.DEADLINE_EXPIRED && exactFirst == null) {
                assertTrue(result.cause() instanceof TimeoutException);
            }
        } finally {
            exchange.allowSubmitReturn();
            live.close();
            deadlines.shutdownNow();
        }
        submitting.get(1, TimeUnit.SECONDS);
    }

    @Test
    void spiAndPublicResultContinuationsCanWaitOnEachOther() throws Exception {
        ScriptedLiveSession exchange = new ScriptedLiveSession(null);
        LiveSessionImpl live = new LiveSessionImpl(exchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        try {
            markReady(live, exchange);
            InputHandle handle = live.sendInput(input("cross-stage", TASK, null), null);
            TransportInput input = exchange.submitted.get(0);
            var awaitedPublic = handle.result().toCompletableFuture();
            var awaitedSpi = input.result().toCompletableFuture();
            try {
                var spiThenPublic = input.result().thenApply(result -> awaitedPublic.join());
                var publicThenSpi = handle.result().thenApply(result -> awaitedSpi.join());
                assertTrue(input.markDispatched());
                assertTrue(input.complete(TransportInputResult.committed(TASK, "cross-stage",
                        TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT)));
                assertEquals(InputOutcome.Kind.COMMITTED,
                        spiThenPublic.toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
                assertEquals(TransportInputResult.Kind.COMMITTED,
                        publicThenSpi.toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            } finally {
                awaitedPublic.cancel(false);
                awaitedSpi.cancel(false);
            }
        } finally {
            live.close();
        }
    }

    @Test
    void currentFrameTaintIsAppliedBeforeItsBindingCanReleaseQueuedSends() throws Exception {
        GenerationReliability reliability = new GenerationReliability();
        ScriptedLiveSession exchange = new ScriptedLiveSession(null);
        LiveSessionImpl live = new LiveSessionImpl(exchange, subscribe(), reliability,
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        exchange.observation.markReady();
        InputHandle guarded = live.sendInput(inputWithoutTask("frame-taint-before-bind", 1L), null);
        assertTrue(exchange.submitted.isEmpty());

        TransportFrame taintingFrame = frame(status(0));
        live.beforeFrame(taintingFrame);
        assertTrue(exchange.submitted.isEmpty(), "identity validation alone cannot release the queue");
        reliability.reduceFrame(new ClientTaskReducer(), taintingFrame);
        exchange.dispatchOnSubmit = true;
        live.afterFrame(taintingFrame);

        assertEquals(TransportInput.DispatchDecision.GENERATION_TAINTED,
                exchange.submitted.get(0).currentDispatchDecision());
        assertEquals(InputOutcome.Kind.NOT_SENT,
                guarded.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        live.close();
    }

    @Test
    void preWriteDecisionIsSharedWithFailureClassificationAndChecksExpiryAfterTaskLock() throws Exception {
        ScriptedLiveSession gapExchange = new ScriptedLiveSession(null);
        LiveSessionImpl gapSession = new LiveSessionImpl(gapExchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        markReady(gapSession, gapExchange);
        gapExchange.pauseAfterPermitReturn();
        InputHandle uncertain = gapSession.sendInput(input("fail-in-permit-publication-gap", TASK, null), null);
        TransportInput gapInput = gapExchange.submitted.get(0);
        AtomicBoolean marked = new AtomicBoolean();
        Thread writer = new Thread(() -> marked.set(gapExchange.attemptWrite(gapInput)), "p5-permit-gap-writer");
        writer.start();
        try {
            assertTrue(gapExchange.awaitPermitAcquired());
            assertEquals(TransportInput.DispatchDecision.PERMITTED, gapInput.currentDispatchDecision());
            assertTrue(gapInput.fail(new IllegalStateException("uncertain write failure")));
        } finally {
            gapExchange.allowPermitReturn();
            writer.join(1000);
        }
        assertTrue(marked.get(), "the terminal failure cannot undo the granted write");
        assertFalse(uncertain.result().toCompletableFuture().isDone(),
                "ambiguous post-permit failure remains unresolved while the exchange is open");
        gapExchange.observation.complete();
        assertEquals(InputOutcome.Kind.INDETERMINATE,
                uncertain.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        gapSession.close();

        GenerationReliability reliability = new GenerationReliability();
        ScriptedLiveSession deadlineExchange = new ScriptedLiveSession(null);
        LiveSessionImpl deadlineSession = new LiveSessionImpl(deadlineExchange, subscribe(), reliability,
                streamingCard(true), "1.1", Duration.ofMillis(250), Duration.ofSeconds(2));
        markReady(deadlineSession, deadlineExchange);
        InputHandle expiring = deadlineSession.sendInput(input("permit-after-lock-deadline", TASK, null), null);
        TransportInput delayedInput = deadlineExchange.submitted.get(0);
        CountDownLatch taskLockHeld = new CountDownLatch(1);
        CountDownLatch releaseTaskLock = new CountDownLatch(1);
        Thread taskEvidence = new Thread(() -> reliability.whileTaskLocked(TASK, () -> {
            taskLockHeld.countDown();
            await(releaseTaskLock);
            return true;
        }), "p5-hold-generation-record");
        taskEvidence.start();
        assertTrue(taskLockHeld.await(1, TimeUnit.SECONDS));
        AtomicBoolean delayedMark = new AtomicBoolean(true);
        Thread delayedWriter = new Thread(() -> delayedMark.set(delayedInput.markDispatched()),
                "p5-deadline-writer");
        delayedWriter.start();
        awaitThreadBlockedOnTaskRecord(delayedWriter, 1000);
        Thread.sleep(350);
        releaseTaskLock.countDown();
        delayedWriter.join(1000);
        taskEvidence.join(1000);
        assertFalse(delayedMark.get());
        assertEquals(TransportInput.DispatchDecision.DEADLINE_EXPIRED,
                delayedInput.currentDispatchDecision());
        InputOutcome expired = expiring.result().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.NOT_SENT, expired.kind());
        assertTrue(expired.cause() instanceof java.util.concurrent.TimeoutException);
        deadlineSession.close();
    }

    @Test
    void actualPreWritePermitRechecksGenerationTaintAndCandidateClassification() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession live = client.openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);

        InputHandle guarded = live.sendInput(inputWithoutTask("held-guard", 1L), null);
        TransportInput heldAtWrite = exchange.submitted.get(0);
        assertTrue(exchange.remainingDeadlines.get(0).compareTo(Duration.ZERO) > 0);
        TransportObservation ordinarySource = peer.addOrdinaryObservation();
        TaskObservation ordinary = client.observeTask(new ObserveTaskParams(TASK, null, null), null);
        ordinarySource.markReady();
        ordinarySource.publish(frame(status(0)));
        assertFalse(heldAtWrite.markDispatched(), "generation taint must deny the actual pre-write permit");
        assertEquals(InputOutcome.Kind.NOT_SENT,
                guarded.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertEquals(TransportInput.DispatchDecision.GENERATION_TAINTED, heldAtWrite.currentDispatchDecision());
        assertEquals(1, exchange.submitted.size());
        ordinary.close();
        live.close();

        ScriptedTransport candidatePeer = new ScriptedTransport(true);
        Client candidateClient = client(candidatePeer, true, true, "1.1");
        LiveSession candidateLive = candidateClient.openLive(subscribe(), null);
        ScriptedLiveSession candidateExchange = candidatePeer.live(0);
        markReady(candidateLive, candidateExchange);
        InputHandle candidate = candidateLive.sendInput(input("candidate-before-classification", TASK, null), null);
        TransportInput candidateInput = candidateExchange.submitted.get(0);
        assertTrue(candidateInput.markDispatched());
        candidateExchange.observation.publish(new TransportFrame(messageUpdate(
                "candidate-before-classification", 2), false, List.of(), null, 64));
        TransportObservation taintSource = candidatePeer.addOrdinaryObservation();
        TaskObservation taintObservation = candidateClient.observeTask(new ObserveTaskParams(TASK, null, null), null);
        taintSource.markReady();
        taintSource.publish(frame(status(4)));
        taintSource.publish(frame(status(4)));
        candidateInput.complete(TransportInputResult.committed(TASK, "candidate-before-classification",
                TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE));
        assertFalse(candidate.result().toCompletableFuture().isDone(),
                "an exact candidate cannot commit after task generation taint");
        candidateExchange.observation.complete();
        assertEquals(InputOutcome.Kind.INDETERMINATE,
                candidate.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        taintObservation.close();
    }

    @Test
    void queuedInputDeadlineAndCancellationAtDispatchAreClassifiedOnce() throws Exception {
        ScriptedLiveSession queuedExchange = new ScriptedLiveSession(null);
        LiveSessionImpl queued = new LiveSessionImpl(queuedExchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofMillis(35), Duration.ofSeconds(2));
        InputHandle expires = queued.sendInput(input("queued-timeout", TASK, null), null);
        assertEquals(InputOutcome.Kind.NOT_SENT,
                expires.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertEquals(0, queuedExchange.submitted.size());
        queued.close();

        ScriptedTransport peer = new ScriptedTransport(true);
        LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);

        InputHandle beforeDispatch = live.sendInput(input("cancel-before", TASK, null), null);
        TransportInput beforeTransport = exchange.submitted.get(0);
        beforeDispatch.cancel();
        assertEquals(InputOutcome.Kind.NOT_SENT,
                beforeDispatch.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertFalse(beforeTransport.markDispatched(), "cancellation wins the queued-to-dispatched transition");

        InputHandle afterDispatch = live.sendInput(input("cancel-after", TASK, null), null);
        TransportInput afterTransport = exchange.submitted.get(1);
        assertTrue(afterTransport.markDispatched());
        afterDispatch.cancel();
        assertEquals(InputOutcome.Kind.INDETERMINATE,
                afterDispatch.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
    }

    @Test
    void queuedAdmissionBoundsPendingCountAndBytes() {
        ScriptedLiveSession countExchange = new ScriptedLiveSession(null);
        LiveSessionImpl countLimited = new LiveSessionImpl(countExchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(30), Duration.ofSeconds(2));
        for (int index = 0; index < 16; index++) {
            countLimited.sendInput(input("count-" + index, TASK, null), null);
        }
        InputHandle overCount = countLimited.sendInput(input("count-overflow", TASK, null), null);
        assertEquals(InputOutcome.Kind.NOT_SENT, overCount.result().toCompletableFuture().join().kind());
        assertTrue(countExchange.submitted.isEmpty());
        countLimited.close();

        ScriptedLiveSession byteExchange = new ScriptedLiveSession(null);
        LiveSessionImpl byteLimited = new LiveSessionImpl(byteExchange, subscribe(), new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(30), Duration.ofSeconds(2));
        String largePayload = "x".repeat(900 * 1024);
        for (int index = 0; index < 4; index++) {
            byteLimited.sendInput(input("bytes-" + index, TASK, null, largePayload), null);
        }
        InputHandle overBytes = byteLimited.sendInput(input("bytes-overflow", TASK, null, largePayload), null);
        assertEquals(InputOutcome.Kind.NOT_SENT, overBytes.result().toCompletableFuture().join().kind());
        assertTrue(byteExchange.submitted.isEmpty());
        byteLimited.close();

        ScriptedLiveSession encodedByteExchange = new ScriptedLiveSession(null);
        LiveSessionImpl encodedByteLimited = new LiveSessionImpl(encodedByteExchange, subscribe(),
                new GenerationReliability(), streamingCard(true), "1.1", Duration.ofSeconds(30), Duration.ofSeconds(2));
        Message fileMessage = Message.builder().role(Message.Role.ROLE_USER).messageId("large-file")
                .taskId(TASK).contextId(CONTEXT)
                .parts(new FilePart(new FileWithBytes("application/octet-stream", "large.bin",
                        "x".repeat(1024 * 1024 + 1))))
                .build();
        InputHandle overEncodedBytes = encodedByteLimited.sendInput(
                SendInputParams.builder().message(fileMessage).build(), null);
        assertEquals(InputOutcome.Kind.NOT_SENT,
                overEncodedBytes.result().toCompletableFuture().join().kind());
        assertTrue(encodedByteExchange.submitted.isEmpty());
        encodedByteLimited.close();
    }

    @Test
    void liveOptionsDefaultAndOverrideReceiveInputAndDeadlineLimits() throws Exception {
        LiveSessionOptions defaults = LiveSessionOptions.defaults();
        assertEquals(16, defaults.maxPendingInputs());
        assertEquals(1024L * 1024, defaults.maxInputBytes());
        assertEquals(4L * 1024 * 1024, defaults.maxPendingBytes());
        assertEquals(4096, defaults.maxTrackedReferences());
        assertEquals(64, defaults.maxBufferedFrames());
        assertEquals(4L * 1024 * 1024, defaults.maxBufferedBytes());
        assertEquals(Duration.ofSeconds(30), defaults.openingTimeout());
        assertEquals(Duration.ofSeconds(30), defaults.inputTimeout());

        ScriptedTransport defaultPeer = new ScriptedTransport(true);
        Client defaultClient = client(defaultPeer, true, true, "1.1");
        LiveSession defaultSession = defaultClient.openLive(subscribe(), null);
        try {
            assertEquals(64, defaultPeer.lastOpenOptions.maxBufferedFrames());
            assertEquals(4L * 1024 * 1024, defaultPeer.lastOpenOptions.maxBufferedBytes());
        } finally {
            defaultSession.close();
            defaultClient.close();
        }

        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSessionOptions options = LiveSessionOptions.builder().maxPendingInputs(1)
                .maxInputBytes(4096).maxPendingBytes(4096).maxTrackedReferences(8)
                .maxBufferedFrames(2).maxBufferedBytes(256)
                .openingTimeout(Duration.ofSeconds(2)).inputTimeout(Duration.ofMillis(50)).build();
        LiveSession live = client.openLive(subscribe(), null, options);
        ScriptedLiveSession exchange = peer.live(0);
        try {
            assertEquals(2, peer.lastOpenOptions.maxBufferedFrames());
            assertEquals(256, peer.lastOpenOptions.maxBufferedBytes());
            assertTrue(peer.lastOpenOptions.openingDeadline().isAfter(java.time.Instant.now()));

            markReady(live, exchange);
            InputHandle expires = live.sendInput(input("override-deadline", TASK, null), null);
            InputHandle atCountLimit = live.sendInput(input("override-count", TASK, null), null);
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    atCountLimit.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    expires.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertTrue(exchange.remainingDeadlines.get(0).compareTo(Duration.ofMillis(50)) <= 0);

            TransportObservation rawReceive = TransportObservation.create(peer.lastOpenOptions, () -> { });
            rawReceive.markReady();
            assertTrue(rawReceive.publish(new TransportFrame(status(1), false, List.of(), null, 128)));
            assertTrue(rawReceive.publish(new TransportFrame(status(2), false, List.of(), null, 128)));
            assertFalse(rawReceive.publish(new TransportFrame(status(3), false, List.of(), null, 1)),
                    "the raw SPI receive stage honors the overridden frame and byte capacities");
            assertEquals(TransportEnd.Kind.FAILED, rawReceive.completion().toCompletableFuture().join().kind());
        } finally {
            live.close();
            client.close();
        }
    }

    @Test
    void oversizedOpeningInputIsRejectedBeforeTransportOpen() {
        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveOpenParams params = LiveOpenParams.sendInput(
                inputWithoutTask("oversized-opener", null, "x".repeat(1024 * 1024 + 1)));
        try {
            assertThrows(A2AClientException.class, () -> client.openLive(params, null));
            assertEquals(0, peer.openCount, "opener validation must precede SPI I/O");
        } finally {
            client.close();
        }
    }

    @Test
    void openingInputReservationCountsAndReleasesBytesExactlyOnce() throws Exception {
        SendInputParams openerParams = input("opening-capacity", TASK, null, "opening payload");
        SendInputParams laterParams = input("after-opening-capacity", TASK, null, "later payload");
        long openerBytes = LiveSessionImpl.sizeOf(openerParams, 4096);
        long laterBytes = LiveSessionImpl.sizeOf(laterParams, 4096);
        long pendingLimit = Math.max(openerBytes, laterBytes);
        LiveSessionOptions options = LiveSessionOptions.builder().maxPendingInputs(2).maxInputBytes(4096)
                .maxPendingBytes(pendingLimit).build();

        ScriptedTransport peer = new ScriptedTransport(true);
        Client client = client(peer, true, true, "1.1");
        LiveSession live = client.openLive(LiveOpenParams.sendInput(openerParams), null, options);
        ScriptedLiveSession exchange = peer.live(0);
        try {
            InputHandle beforeRelease = live.sendInput(laterParams, null);
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    beforeRelease.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind(),
                    "the opening input consumes its byte reservation while pending");

            assertTrue(exchange.openingInput.markDispatched());
            exchange.observation.markReady();
            Message openerMessage = openerParams.message();
            assertNotNull(openerMessage);
            Task openingTask = new Task(TASK, CONTEXT, new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(),
                    List.of(openerMessage), Map.of(), 1, List.of());
            exchange.observation.publish(frame(openingTask));
            assertEquals(InputOutcome.Kind.COMMITTED,
                    live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);

            InputHandle afterRelease = live.sendInput(laterParams, null);
            assertEquals(1, exchange.submitted.size(),
                    "the opening reservation is released once and the same byte budget can be reused");
            assertFalse(afterRelease.result().toCompletableFuture().isDone());
        } finally {
            live.close();
            client.close();
        }
    }

    @Test
    void readinessTimeoutAndOpeningHandleRegistrationAreOrdered() throws Exception {
        ScriptedTransport registeredPeer = new ScriptedTransport(true);
        ControlledDeadlines registeredTimer = new ControlledDeadlines();
        Client registeredClient = clientWithTimer(registeredPeer, registeredTimer);
        LiveSession registered = registeredClient.openLive(
                LiveOpenParams.sendInput(input("registered-opener", TASK, null)), null);
        try {
            assertEquals(2, registeredTimer.scheduledFutures.size(),
                    "registration installs the opener deadline after the readiness deadline");
            registeredTimer.fireAt(0);
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    registered.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> registered.ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
            assertTrue(registeredTimer.scheduledFutures.get(1).isCancelled(),
                    "readiness timeout cancels the already-registered opener deadline");
            assertEquals(1, registeredPeer.live(0).closeCount);
            InputHandle afterClose = registered.sendInput(input("after-timeout", TASK, null), null);
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    afterClose.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(2, registeredTimer.scheduledFutures.size(),
                    "a closed session must not add another input deadline");
        } finally {
            registeredClient.close();
            registeredTimer.shutdownNow();
        }

        assertLateOpeningSettlement(TransportInput.DispatchDecision.PENDING, null, InputOutcome.Kind.NOT_SENT);
        assertLateOpeningSettlement(TransportInput.DispatchDecision.PERMITTED, null,
                InputOutcome.Kind.INDETERMINATE);
        assertLateOpeningSettlement(TransportInput.DispatchDecision.PERMITTED,
                TransportInputResult.committed(TASK, "late-opener",
                        TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT),
                InputOutcome.Kind.COMMITTED);
    }

    @Test
    void readinessTimeoutBeforeOpeningTimerHandleReturnsStillClosesAndSettles() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        ControlledDeadlines timer = new ControlledDeadlines();
        CountDownLatch scheduleEntered = new CountDownLatch(1);
        CountDownLatch allowScheduleReturn = new CountDownLatch(1);
        timer.gateNextSchedule(scheduleEntered, allowScheduleReturn);
        Client client = clientWithTimer(peer, timer);
        CompletableFuture<LiveSession> opening = CompletableFuture.supplyAsync(() -> client.openLive(
                LiveOpenParams.sendInput(input("timer-install-opener", TASK, null)), null));
        try {
            assertTrue(scheduleEntered.await(1, TimeUnit.SECONDS), "scheduler must hold the opening handle");
            ScriptedLiveSession exchange = peer.live(0);
            assertEquals(1, timer.scheduledFutures.size());

            timer.fireAt(0);

            assertEquals(1, exchange.closeCount, "timeout must close transport before schedule returns its handle");
            allowScheduleReturn.countDown();
            LiveSession live = opening.get(1, TimeUnit.SECONDS);
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(1, exchange.closeCount, "late initialization must not close transport twice");
            assertTrue(timer.scheduledFutures.get(0).isCancelled(),
                    "the timer handle must be cancelled when it arrives after timeout cleanup");
            assertNull(fieldValue(live, "openingDeadline"), "the closed session must not retain the timer handle");
            assertEquals(0L, fieldValue(live, "pendingBytes"),
                    "a timed-out opener must not retain its byte reservation");
            assertTrue(((java.util.Map<?, ?>) fieldValue(live, "active")).isEmpty(),
                    "the timed-out opener must not remain active");
            assertEquals(1, timer.scheduledFutures.size(), "late initialization must not add an input deadline");
        } finally {
            allowScheduleReturn.countDown();
            opening.cancel(true);
            client.close();
            timer.shutdownNow();
        }
    }

    private static Object fieldValue(LiveSession live, String fieldName) throws ReflectiveOperationException {
        java.lang.reflect.Field field = LiveSessionImpl.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(live);
    }

    private static void assertLateOpeningSettlement(TransportInput.DispatchDecision decision,
            @Nullable TransportInputResult result, InputOutcome.Kind expected) throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        CountDownLatch accessorEntered = new CountDownLatch(1);
        CountDownLatch allowAccessor = new CountDownLatch(1);
        peer.nextOpeningAccessorEntered = accessorEntered;
        peer.allowNextOpeningAccessor = allowAccessor;
        ControlledDeadlines timer = new ControlledDeadlines();
        Client client = clientWithTimer(peer, timer);
        CompletableFuture<LiveSession> opening = CompletableFuture.supplyAsync(() -> client.openLive(
                LiveOpenParams.sendInput(input("late-opener", TASK, null)), null));
        try {
            assertTrue(accessorEntered.await(1, TimeUnit.SECONDS), "opening handle accessor must be held");
            ScriptedLiveSession exchange = peer.live(0);
            if (decision == TransportInput.DispatchDecision.PERMITTED) {
                assertTrue(exchange.openingInput.markDispatched());
            }
            if (result != null) {
                assertTrue(exchange.openingInput.complete(result));
            }
            assertEquals(1, timer.scheduledFutures.size(), "only the readiness timer exists before registration");
            timer.fireAt(0);
            assertEquals(1, exchange.closeCount, "readiness timeout closes the exchange while accessor is held");
            allowAccessor.countDown();

            LiveSession live = opening.get(1, TimeUnit.SECONDS);
            assertEquals(expected,
                    live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
            assertEquals(1, timer.scheduledFutures.size(),
                    "late registration must not install an opener deadline on a closed session");
            assertEquals(1, exchange.closeCount, "late registration must not reopen or recancel the exchange");
            InputHandle afterClose = live.sendInput(input("late-after-timeout", TASK, null), null);
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    afterClose.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(1, timer.scheduledFutures.size(), "closed session has no active input deadline");
        } finally {
            allowAccessor.countDown();
            opening.cancel(true);
            client.close();
            timer.shutdownNow();
        }
    }

    @Test
    void exactMessageEvidenceCommitsOnceAndLateRepliesCannotRewriteIt() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);

        InputHandle input = live.sendInput(input("commit-me", TASK, null), null);
        TransportInput transportInput = exchange.submitted.get(0);
        transportInput.markDispatched();
        exchange.observation.publish(new TransportFrame(messageUpdate("commit-me", 2), false,
                List.of(), null, 64));
        transportInput.complete(TransportInputResult.committed(TASK, "commit-me",
                TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE));
        assertEquals(InputOutcome.Kind.COMMITTED,
                input.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());

        exchange.error("commit-me", TASK);
        assertEquals(InputOutcome.Kind.COMMITTED, input.result().toCompletableFuture().join().kind());
    }

    @Test
    void exactMessageEvidenceJoinsRawFrameAndSpiResultInEitherOrder() throws Exception {
        for (boolean frameFirst : List.of(false, true)) {
            ScriptedTransport peer = new ScriptedTransport(true);
            LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
            ScriptedLiveSession exchange = peer.live(0);
            markReady(live, exchange);

            String reference = frameFirst ? "frame-first" : "spi-first";
            InputHandle handle = live.sendInput(input(reference, TASK, null), null);
            TransportInput transportInput = exchange.submitted.get(0);
            assertTrue(transportInput.markDispatched());
            if (frameFirst) {
                exchange.observation.publish(frame(messageUpdate(reference, 2)));
                assertFalse(handle.result().toCompletableFuture().isDone());
            }
            transportInput.complete(TransportInputResult.committed(TASK, reference,
                    TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE));
            if (!frameFirst) {
                assertFalse(handle.result().toCompletableFuture().isDone());
                exchange.observation.publish(frame(messageUpdate(reference, 2)));
            }

            assertEquals(InputOutcome.Kind.COMMITTED,
                    handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            live.close();
        }
    }

    @Test
    void referenceObservedAfterAdmissionDeniesTheAtomicWritePermit() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);

        InputHandle handle = live.sendInput(input("late-known-reference", TASK, null), null);
        TransportInput transportInput = exchange.submitted.get(0);
        exchange.observation.publish(frame(taskWithHistory("late-known-reference")));

        assertFalse(transportInput.markDispatched(), "a newly observed ID must fail closed at the write permit");
        assertEquals(TransportInput.DispatchDecision.INVALID, transportInput.currentDispatchDecision());
        assertEquals(InputOutcome.Kind.NOT_SENT,
                handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertEquals(0, exchange.writeCount);
        live.close();
    }

    @Test
    void taskAndTimelineStatusMessagesAreTrackedBeforeTheWritePermit() throws Exception {
        for (boolean timelineStatus : List.of(false, true)) {
            String reference = timelineStatus ? "timeline-status-reference" : "current-status-reference";
            ScriptedTransport peer = new ScriptedTransport(true);
            LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
            ScriptedLiveSession exchange = peer.live(0);
            markReady(live, exchange);

            InputHandle handle = live.sendInput(input(reference, TASK, null), null);
            TransportInput transportInput = exchange.submitted.get(0);
            Message statusMessage = Message.builder().role(Message.Role.ROLE_USER).messageId(reference)
                    .taskId(TASK).contextId(CONTEXT).parts(new TextPart("status reference")).build();
            TaskStatus timelineValue = new TaskStatus(TaskState.TASK_STATE_WORKING, statusMessage, null);
            Task task = new Task(TASK, CONTEXT,
                    new TaskStatus(TaskState.TASK_STATE_WORKING, timelineStatus ? null : statusMessage, null),
                    List.of(), List.of(), Map.of(), 1,
                    timelineStatus ? List.of(new TimelineEntry(1, new TimelineEntry.StatusValue(timelineValue)))
                            : List.of());
            exchange.observation.publish(frame(task));

            assertFalse(transportInput.markDispatched(), "status-carried IDs must fail the atomic write permit");
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(0, exchange.writeCount);
            live.close();
        }
    }

    @Test
    void staleReducerMessageFrameCannotProveCommit() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        exchange.observation.markReady();
        Task baseline = new Task(TASK, CONTEXT, new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(),
                List.of(), Map.of(), 10, List.of());
        exchange.observation.publish(frame(baseline));
        live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);

        InputHandle handle = live.sendInput(input("stale-generation-reference", TASK, null), null);
        TransportInput transportInput = exchange.submitted.get(0);
        assertTrue(transportInput.markDispatched());
        exchange.observation.publish(frame(messageUpdate("stale-generation-reference", 3)));
        transportInput.complete(TransportInputResult.committed(TASK, "stale-generation-reference",
                TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE));
        exchange.observation.complete();

        assertEquals(InputOutcome.Kind.INDETERMINATE,
                handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        live.close();
    }

    @Test
    void staleTimelineCopyBeyondReferenceScanCutoffCannotProveCommit() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);

        String reference = "stale-copy-beyond-cutoff";
        InputHandle handle = live.sendInput(input(reference, TASK, null), null);
        TransportInput transportInput = exchange.submitted.get(0);
        assertTrue(transportInput.markDispatched());

        Message historicalCopy = messageUpdate(reference, 3).message();
        List<Message> history = java.util.stream.IntStream.range(0, 4097)
                .mapToObj(index -> Message.builder().role(Message.Role.ROLE_USER)
                        .messageId(index == 4096 ? reference : "cutoff-history-" + index)
                        .taskId(TASK).contextId(CONTEXT).parts(new TextPart("prior")).build())
                .toList();
        Task snapshot = new Task(TASK, CONTEXT, new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(), history,
                Map.of(), 10, List.of(new TimelineEntry(3, new TimelineEntry.MessageValue(historicalCopy))));
        exchange.observation.publish(frame(snapshot));
        exchange.observation.publish(frame(messageUpdate(reference, 3)));
        transportInput.complete(TransportInputResult.committed(TASK, reference,
                TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE));
        exchange.observation.complete();

        assertEquals(InputOutcome.Kind.INDETERMINATE,
                handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind(),
                "a stale duplicate must not use the historical timeline copy as current-frame evidence");
        live.close();
    }

    @Test
    void rawDefinitiveRejectionSettlesAfterAmbiguousSpiFailureInEitherOrder() throws Exception {
        for (boolean spiFirst : List.of(false, true)) {
            ScriptedTransport peer = new ScriptedTransport(true);
            LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
            ScriptedLiveSession exchange = peer.live(0);
            markReady(live, exchange);

            InputHandle handle = live.sendInput(input("raw-rejection-" + spiFirst, TASK, null), null);
            TransportInput transportInput = exchange.submitted.get(0);
            assertTrue(transportInput.markDispatched());
            if (spiFirst) {
                transportInput.fail(new IllegalStateException("ambiguous response"));
            }
            exchange.error("raw-rejection-" + spiFirst, TASK);
            if (!spiFirst) {
                transportInput.fail(new IllegalStateException("late ambiguous response"));
            }

            assertEquals(InputOutcome.Kind.REJECTED,
                    handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            exchange.observation.complete();
            assertEquals(InputOutcome.Kind.REJECTED, handle.result().toCompletableFuture().join().kind());
            live.close();
        }
    }

    @Test
    void messageEventAndStreamErrorCannotSettleWholeBatch() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        ClientConfig config = new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true).build();
        AgentCard batchCard = AgentCard.builder().name("phase5-batch").description("scripted batch client")
                .version("test").capabilities(AgentCapabilities.builder().streaming(true)
                        .userArtifacts(true).build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://localhost", null, "1.1")))
                .build();
        LiveSession live = new Client(batchCard, config, peer, List.of(), null).openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);

        InputHandle batch = live.sendInput(batchInput("batch-scope"), null);
        TransportInput transportInput = exchange.submitted.get(0);
        assertTrue(transportInput.markDispatched());
        transportInput.complete(TransportInputResult.committed(TASK, "batch-scope",
                TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE));
        exchange.observation.publish(frame(messageUpdate("batch-scope", 2)));
        assertFalse(batch.result().toCompletableFuture().isDone(),
                "an exact message occurrence cannot prove the artifact part of a batch");

        exchange.error("batch-scope", TASK);
        assertFalse(batch.result().toCompletableFuture().isDone(),
                "a message-scoped rejection cannot prove whole-batch noncommit");
        exchange.observation.complete();
        assertEquals(InputOutcome.Kind.INDETERMINATE,
                batch.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
    }

    @Test
    void openingTaskSettlesAMixedOpenerBatchWhileAnArtifactOnlyOpenerStaysIndeterminate() throws Exception {
        ClientConfig config = new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true).build();
        AgentCard batchCard = AgentCard.builder().name("phase5-opening").description("scripted opening client")
                .version("test").capabilities(AgentCapabilities.builder().streaming(true)
                        .userArtifacts(true).build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://localhost", null, "1.1")))
                .build();

        // T07b draft: the batch-final opening Task acknowledges a dispatched message-plus-artifacts opener.
        ScriptedTransport mixedPeer = new ScriptedTransport(true);
        Client mixedClient = new Client(batchCard, config, mixedPeer, List.of(), null);
        TaskArtifactUpdateEvent openingArtifact = new TaskArtifactUpdateEvent(TASK,
                new Artifact("opening-artifact", null, null, List.of(new TextPart("opening")), null, null),
                CONTEXT, false, true, null);
        SendInputParams mixedOpener = SendInputParams.builder()
                .message(input("mixed-opening", TASK, null).message())
                .artifactUpdates(List.of(openingArtifact)).build();
        LiveSession mixed = mixedClient.openLive(LiveOpenParams.sendInput(mixedOpener), null);
        ScriptedLiveSession mixedExchange = mixedPeer.live(0);
        try {
            assertTrue(mixedExchange.openingInput.markDispatched());
            mixedExchange.observation.markReady();
            mixedExchange.observation.publish(frame(taskWithHistory("mixed-opening")));
            InputOutcome mixedOutcome = mixed.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.COMMITTED, mixedOutcome.kind());
            assertEquals(InputOutcome.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT, mixedOutcome.evidence());
            mixed.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);

            InputHandle followUp = mixed.sendInput(input("mixed-opened-follow-up", TASK, null), null);
            TransportInput followUpTransport = mixedExchange.submitted.get(0);
            assertTrue(followUpTransport.markDispatched());
            followUpTransport.complete(TransportInputResult.committed(TASK, "mixed-opened-follow-up",
                    TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE));
            mixedExchange.observation.publish(frame(messageUpdate("mixed-opened-follow-up", 2)));
            InputOutcome followUpOutcome = followUp.result().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.COMMITTED, followUpOutcome.kind());
            assertEquals(InputOutcome.Evidence.EXACT_MESSAGE_UPDATE, followUpOutcome.evidence());
        } finally {
            mixedClient.close();
        }

        // An artifact-only opener has no message reference: its handle stays bounded INDETERMINATE while the
        // opening Task still binds the exchange for later exact message inputs.
        ScriptedTransport artifactPeer = new ScriptedTransport(true);
        Client artifactClient = new Client(batchCard, config, artifactPeer, List.of(), null);
        SendInputParams artifactOpener = SendInputParams.builder()
                .artifactUpdates(List.of(new TaskArtifactUpdateEvent(TASK,
                        new Artifact("artifact-only-opening", null, null, List.of(new TextPart("chunk")), null, null),
                        CONTEXT, false, true, null)))
                .build();
        LiveSession artifactOnly = artifactClient.openLive(LiveOpenParams.sendInput(artifactOpener), null);
        ScriptedLiveSession artifactExchange = artifactPeer.live(0);
        try {
            assertTrue(artifactExchange.openingInput.markDispatched());
            artifactExchange.observation.markReady();
            artifactExchange.observation.publish(frame(taskWithHistory("unrelated-prior")));
            artifactOnly.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertFalse(artifactOnly.openingInput().result().toCompletableFuture().isDone(),
                    "an artifact-only opener has no unambiguous whole-batch receipt");

            InputHandle later = artifactOnly.sendInput(input("artifact-opened-follow-up", TASK, null), null);
            TransportInput laterTransport = artifactExchange.submitted.get(0);
            assertTrue(laterTransport.markDispatched());
            laterTransport.complete(TransportInputResult.committed(TASK, "artifact-opened-follow-up",
                    TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE));
            artifactExchange.observation.publish(frame(messageUpdate("artifact-opened-follow-up", 2)));
            assertEquals(InputOutcome.Kind.COMMITTED,
                    later.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        } finally {
            artifactClient.close();
        }
        InputOutcome artifactOutcome = artifactOnly.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.INDETERMINATE, artifactOutcome.kind(),
                "closing settles the unattributed opening batch as INDETERMINATE, never REJECTED");
    }

    @Test
    void openingTaskHistoryProvesMessageOnlyOpenerAndCallLocalErrorRejectsBeforeBinding() throws Exception {
        String reference = "opening-task-proof";
        ScriptedTransport proofPeer = new ScriptedTransport(true);
        LiveSession proof = client(proofPeer, true, true, "1.1")
                .openLive(LiveOpenParams.sendInput(inputWithoutTask(reference, null)), null);
        ScriptedLiveSession proofExchange = proofPeer.live(0);
        assertTrue(proofExchange.openingInput.markDispatched());
        proofExchange.observation.markReady();
        Message openingMessage = inputWithoutTask(reference, null).message();
        assertNotNull(openingMessage);
        Task opening = new Task(TASK, CONTEXT, new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(),
                List.of(openingMessage), Map.of(), 1, List.of());
        proofExchange.observation.publish(frame(opening));

        assertEquals(InputOutcome.Kind.COMMITTED,
                proof.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertEquals(InputOutcome.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT,
                proof.openingInput().result().toCompletableFuture().join().evidence());
        proof.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(TransportInputResult.Kind.COMMITTED, proofExchange.openingInput.currentResult().kind());
        proof.close();
        assertFalse(proofExchange.openingInput.complete(TransportInputResult.rejected(TASK, reference,
                new IllegalStateException("late rejection"))), "opening Task proof closes the shared SPI result slot");

        String rejectedReference = "opening-call-local-rejection";
        ScriptedTransport rejectionPeer = new ScriptedTransport(true);
        LiveSession rejected = client(rejectionPeer, true, true, "1.1")
                .openLive(LiveOpenParams.sendInput(inputWithoutTask(rejectedReference, null)), null);
        ScriptedLiveSession rejectionExchange = rejectionPeer.live(0);
        assertTrue(rejectionExchange.openingInput.markDispatched());
        rejectionExchange.observation.markReady();
        rejectionExchange.observation.publish(new TransportFrame(null, false, List.of(),
                new StreamError(null, "INVALID_ARGUMENT", "rejected opener", rejectedReference, Map.of()), 32));

        InputOutcome rejection = rejected.openingInput().result().toCompletableFuture()
                .get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.REJECTED, rejection.kind());
        assertNull(rejection.taskId(), "the exact call-local reference can reject before task identity exists");
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> rejected.ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
    }

    @Test
    void openingTaskProofPublishesBeforeQueuedSubmissionCanBlock() throws Exception {
        String reference = "opening-proof-before-flush";
        LiveOpenParams params = LiveOpenParams.sendInput(inputWithoutTask(reference, null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        InputHandle queued = live.sendInput(input("held-opening-followup", TASK, null), null);
        assertEquals(0, exchange.submitted.size());
        assertTrue(exchange.openingInput.markDispatched());
        exchange.observation.markReady();
        exchange.pauseSubmitReturn();
        Message openingMessage = inputWithoutTask(reference, null).message();
        assertNotNull(openingMessage);
        Task opening = new Task(TASK, CONTEXT, new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(),
                List.of(openingMessage), Map.of(), 1, List.of());
        Thread publisher = new Thread(() -> exchange.observation.publish(frame(opening)),
                "p5-opening-proof-held-submit");
        publisher.setDaemon(true);
        publisher.start();
        try {
            assertTrue(exchange.awaitSubmitEntered(), "binding should proceed to the queued prepared submission");
            assertTrue(live.openingInput().isDone(), "the opener outcome must publish before queued submission blocks");
            assertEquals(TransportInputResult.Kind.COMMITTED, exchange.openingInput.currentResult().kind());
            assertFalse(queued.result().toCompletableFuture().isDone());
        } finally {
            exchange.allowSubmitReturn();
            publisher.join(1000);
            live.close();
        }
        assertFalse(publisher.isAlive());
    }

    @Test
    void winningOpeningSpiRejectionIsPublishedBeforeQueuedSendsCanFlush() throws Exception {
        String reference = "opening-proof-racing-rejection";
        LiveOpenParams params = LiveOpenParams.sendInput(inputWithoutTask(reference, null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        InputHandle queued = live.sendInput(input("held-after-opening-rejection", TASK, null), null);
        assertTrue(exchange.submitted.isEmpty());
        assertTrue(exchange.openingInput.markDispatched());
        exchange.observation.markReady();
        Message openingMessage = inputWithoutTask(reference, null).message();
        assertNotNull(openingMessage);
        Task opening = new Task(TASK, CONTEXT, new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(),
                List.of(openingMessage), Map.of(), 1, List.of());

        try (NotificationPause ignored = pauseNotifications()) {
            assertTrue(exchange.openingInput.complete(TransportInputResult.rejected(TASK, reference,
                    new IllegalStateException("exact opener rejection"))));
            exchange.observation.publish(frame(opening));

            assertTrue(live.openingInput().isDone(), "the rejection must publish before callback workers resume");
            assertEquals(TransportInputResult.Kind.REJECTED, exchange.openingInput.currentResult().kind());
            assertEquals(0, exchange.submitted.size(), "rejected opening proof must not release queued inputs");
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> live.observation().ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
        } finally {
            live.close();
        }
        InputOutcome rejection = live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.REJECTED, rejection.kind());
        assertEquals(InputOutcome.Evidence.EXACT_REQUEST_REJECTION, rejection.evidence());
        assertEquals(InputOutcome.Kind.NOT_SENT,
                queued.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
    }

    @Test
    void openingSuccessPublicationGatesConcurrentSendAndHalfCloseFlushes() throws Exception {
        String reference = "opening-success-publication-gate";
        LiveOpenParams params = LiveOpenParams.sendInput(input(reference, TASK, null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        CountDownLatch openingClaimed = new CountDownLatch(1);
        CountDownLatch allowPublication = new CountDownLatch(1);
        ControlledDeadlines deadlines = new ControlledDeadlines();
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2), deadlines,
                () -> {
                    openingClaimed.countDown();
                    await(allowPublication);
                }, () -> { });
        InputHandle firstQueued = live.sendInput(input("queued-before-opening-publication", TASK, null), null);
        exchange.dispatchOnSubmit = true;
        exchange.pauseSubmitReturn();
        assertTrue(exchange.openingInput.markDispatched());
        exchange.observation.markReady();
        Thread opener = new Thread(() -> exchange.openingInput.complete(TransportInputResult.committed(TASK,
                reference, TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT)),
                "p5-opening-success-publication-pause");
        opener.setDaemon(true);
        Thread concurrentFlushes = null;
        try {
            opener.start();
            assertTrue(openingClaimed.await(1, TimeUnit.SECONDS), "opener settlement must be claimed before pausing");
            assertFalse(live.openingInput().isDone(), "the opener result is still unpublished");

            CountDownLatch flushCallsReturned = new CountDownLatch(1);
            concurrentFlushes = new Thread(() -> {
                live.sendInput(input("queued-during-opening-publication", TASK, null), null);
                live.halfCloseInput();
                flushCallsReturned.countDown();
            }, "p5-concurrent-opening-flushes");
            concurrentFlushes.setDaemon(true);
            concurrentFlushes.start();
            assertTrue(flushCallsReturned.await(1, TimeUnit.SECONDS),
                    "sendInput and halfCloseInput should return while opening publication is paused");
            assertTrue(exchange.submitted.isEmpty(), "neither flush caller may submit before opener publication");
            assertEquals(0, exchange.writeCount, "no queued write may pass the publication gate");

            allowPublication.countDown();
            assertTrue(exchange.awaitSubmitEntered(), "queued submissions should resume after outcome publication");
            assertTrue(live.openingInput().isDone(), "opener result must publish before any queued dispatch");
            assertEquals(1, exchange.writeCount, "the first queued dispatch can write after publication");
            assertEquals(TransportInputResult.Kind.COMMITTED, exchange.openingInput.currentResult().kind());
            assertFalse(firstQueued.result().toCompletableFuture().isDone());
        } finally {
            allowPublication.countDown();
            exchange.allowSubmitReturn();
            if (concurrentFlushes != null) {
                concurrentFlushes.join(1000);
            }
            opener.join(1000);
            live.close();
            deadlines.shutdownNow();
        }
        assertFalse(opener.isAlive());
        assertFalse(concurrentFlushes != null && concurrentFlushes.isAlive());
    }

    @Test
    void readinessClaimedByHeadersSurvivesConcurrentOpeningRejection() throws Exception {
        String reference = "headers-readiness-claim-before-rejection";
        LiveOpenParams params = LiveOpenParams.sendInput(input(reference, TASK, null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        CountDownLatch readinessClaimed = new CountDownLatch(1);
        CountDownLatch allowReadinessPublication = new CountDownLatch(1);
        ControlledDeadlines deadlines = new ControlledDeadlines();
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2), deadlines,
                () -> { }, () -> {
                    readinessClaimed.countDown();
                    await(allowReadinessPublication);
                });
        InputHandle queued = live.sendInput(input("queued-during-header-rejection-race", TASK, null), null);
        assertTrue(exchange.openingInput.markDispatched());
        Thread headers = new Thread(exchange.observation::markReady, "p5-headers-readiness-claim");
        headers.setDaemon(true);
        Thread rejectionPublisher = new Thread(() -> exchange.openingInput.complete(
                TransportInputResult.rejected(TASK, reference,
                        new IllegalStateException("opening rejected after headers claimed readiness"))),
                "p5-opening-rejection-after-header-claim");
        rejectionPublisher.setDaemon(true);
        try {
            headers.start();
            assertTrue(readinessClaimed.await(1, TimeUnit.SECONDS),
                    "header readiness must claim its decision before pausing publication");
            assertFalse(live.ready().toCompletableFuture().isDone(), "ready is not publicly completed yet");

            rejectionPublisher.start();
            InputOutcome rejection = live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.REJECTED, rejection.kind());

            allowReadinessPublication.countDown();
            headers.join(1000);
            rejectionPublisher.join(1000);
            assertFalse(headers.isAlive());
            assertFalse(rejectionPublisher.isAlive());
            live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertEquals(ObservationEnd.Kind.FAILED,
                    live.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(0, exchange.submitted.size(), "rejection must keep queued sends gated");
            assertEquals(0, exchange.writeCount);
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    queued.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        } finally {
            allowReadinessPublication.countDown();
            headers.join(1000);
            rejectionPublisher.join(1000);
            live.close();
            deadlines.shutdownNow();
        }
        assertFalse(headers.isAlive());
        live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
    }

    @Test
    void readinessContinuationCanSubmitAndAwaitInputAfterOpeningCommit() throws Exception {
        String openingReference = "opening-before-ready-continuation-input";
        String continuationReference = "input-from-ready-continuation";
        LiveOpenParams params = LiveOpenParams.sendInput(inputWithoutTask(openingReference, null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        ControlledDeadlines deadlines = new ControlledDeadlines();
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2), deadlines);
        CompletableFuture<InputOutcome> continuationResult = new CompletableFuture<>();
        CountDownLatch continuationSubmitted = new CountDownLatch(1);
        AtomicReference<InputHandle> continuationInput = new AtomicReference<>();
        exchange.dispatchOnSubmit = true;
        live.ready().thenAccept(ignored -> {
            try {
                InputHandle input = live.sendInput(input(continuationReference, TASK, null), null);
                continuationInput.set(input);
                continuationSubmitted.countDown();
                continuationResult.complete(input.result().toCompletableFuture().get(1, TimeUnit.SECONDS));
            } catch (Throwable failure) {
                continuationResult.completeExceptionally(failure);
            }
        });
        try {
            assertTrue(exchange.openingInput.markDispatched());
            exchange.observation.markReady();
            Message openingMessage = inputWithoutTask(openingReference, null).message();
            assertNotNull(openingMessage);
            Task opening = new Task(TASK, CONTEXT, new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(),
                    List.of(openingMessage), Map.of(), 1, List.of());
            exchange.observation.publish(frame(opening));
            assertEquals(InputOutcome.Kind.COMMITTED,
                    live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertTrue(continuationSubmitted.await(1, TimeUnit.SECONDS),
                    "readiness callback should submit after opening Task proof publishes");

            TransportInput downlink = exchange.submitted.get(0);
            assertTrue(downlink.wasDispatched());
            assertTrue(downlink.complete(TransportInputResult.committed(TASK, continuationReference,
                    TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE)));
            assertFalse(continuationInput.get().result().toCompletableFuture().isDone(),
                    "message-scoped SPI evidence waits for the matching downlink frame");
            exchange.observation.publish(frame(messageUpdate(continuationReference, 2)));

            InputOutcome continuation = continuationResult.get(2, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.COMMITTED, continuation.kind());
            assertEquals(InputOutcome.Evidence.EXACT_MESSAGE_UPDATE, continuation.evidence());
            assertEquals(1, exchange.submitted.size());
            assertEquals(1, exchange.writeCount);
        } finally {
            live.close();
            deadlines.shutdownNow();
        }
    }

    @Test
    void readinessFailureCallbackWaitingForObservationDoesNotBlockTimeoutCleanup() throws Exception {
        LiveOpenParams params = LiveOpenParams.sendInput(inputWithoutTask("timeout-cleanup-callback", null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        ControlledDeadlines deadlines = new ControlledDeadlines();
        ReadinessNotifier notifier = new ReadinessNotifier(1);
        ReadinessNotifier.Reservation reservation = notifier.reserve();
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2), deadlines,
                () -> { }, () -> { }, reservation);
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch observationViewFailed = new CountDownLatch(1);
        CompletableFuture<ObservationEnd> callbackObservationEnd = new CompletableFuture<>();
        CompletableFuture<Throwable> callbackHalfCloseFailure = new CompletableFuture<>();
        java.util.concurrent.CompletionStage<Void> halfClose = live.halfCloseInput();
        live.ready().whenComplete((ignored, failure) -> {
            if (failure == null) {
                callbackObservationEnd.completeExceptionally(
                        new AssertionError("readiness unexpectedly succeeded"));
            } else {
                callbackEntered.countDown();
                try {
                    callbackObservationEnd.complete(
                            live.observation().completion().toCompletableFuture().get(2, TimeUnit.SECONDS));
                    try {
                        halfClose.toCompletableFuture().get(2, TimeUnit.SECONDS);
                        callbackHalfCloseFailure.completeExceptionally(
                                new AssertionError("failed readiness unexpectedly completed half-close"));
                    } catch (java.util.concurrent.ExecutionException halfCloseFailure) {
                        callbackHalfCloseFailure.complete(halfCloseFailure.getCause());
                    }
                } catch (Throwable callbackFailure) {
                    callbackObservationEnd.completeExceptionally(callbackFailure);
                }
            }
        });
        live.observation().ready().whenComplete((ignored, failure) -> observationViewFailed.countDown());
        CountDownLatch timeoutReturned = new CountDownLatch(1);
        Thread timeout = new Thread(() -> {
            deadlines.fireLast();
            timeoutReturned.countDown();
        }, "p5-readiness-timeout-cleanup");
        timeout.setDaemon(true);
        try {
            timeout.start();
            assertTrue(timeoutReturned.await(1, TimeUnit.SECONDS),
                    "timeout cleanup must proceed while the readiness callback waits for observation completion");
            assertTrue(callbackEntered.await(1, TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
            assertTrue(observationViewFailed.await(1, TimeUnit.SECONDS));
            assertEquals(ObservationEnd.Kind.FAILED,
                    live.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(ObservationEnd.Kind.FAILED,
                    callbackObservationEnd.get(1, TimeUnit.SECONDS).kind());
            assertNotNull(callbackHalfCloseFailure.get(1, TimeUnit.SECONDS));
            assertEquals(1, exchange.closeCount, "the timeout must close its transport");
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> halfClose.toCompletableFuture().get(1, TimeUnit.SECONDS));
            assertEquals(0, exchange.halfCloseCount,
                    "a failed readiness deadline completes local half-close without sending it to the peer");
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertFalse(exchange.observation.markReady(), "a late transport-ready signal cannot reopen the session");
        } finally {
            timeout.join(1000);
            live.close();
            deadlines.shutdownNow();
        }
        assertFalse(timeout.isAlive());
        assertTrue(notifier.awaitIdle(1, TimeUnit.SECONDS));
        deadlines.shutdownNow();
    }

    @Test
    void explicitCloseFailureCallbackCanWaitForObservationAndHalfCloseWhileCleanupContinues() throws Exception {
        LiveOpenParams params = LiveOpenParams.sendInput(inputWithoutTask("close-cleanup-callback", null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        ControlledDeadlines deadlines = new ControlledDeadlines();
        ReadinessNotifier notifier = new ReadinessNotifier(1);
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2), deadlines,
                () -> { }, () -> { }, notifier.reserve());
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CompletableFuture<ObservationEnd> callbackObservationEnd = new CompletableFuture<>();
        CompletableFuture<Void> callbackHalfCloseSettled = new CompletableFuture<>();
        java.util.concurrent.CompletionStage<Void> halfClose = live.halfCloseInput();
        live.ready().whenComplete((ignored, failure) -> {
            callbackEntered.countDown();
            try {
                callbackObservationEnd.complete(
                        live.observation().completion().toCompletableFuture().get(2, TimeUnit.SECONDS));
                try {
                    halfClose.toCompletableFuture().get(2, TimeUnit.SECONDS);
                    callbackHalfCloseSettled.completeExceptionally(
                            new AssertionError("closed readiness unexpectedly completed half-close"));
                } catch (java.util.concurrent.ExecutionException expected) {
                    callbackHalfCloseSettled.complete(null);
                }
            } catch (Throwable callbackFailure) {
                callbackObservationEnd.completeExceptionally(callbackFailure);
                callbackHalfCloseSettled.completeExceptionally(callbackFailure);
            }
        });
        CountDownLatch closeReturned = new CountDownLatch(1);
        Thread closer = new Thread(() -> {
            live.close();
            closeReturned.countDown();
        }, "p5-readiness-explicit-close");
        closer.setDaemon(true);
        try {
            closer.start();
            assertTrue(closeReturned.await(1, TimeUnit.SECONDS),
                    "explicit close must finish cleanup while the readiness callback waits");
            assertTrue(callbackEntered.await(1, TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> live.observation().ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
            assertEquals(ObservationEnd.Kind.CANCELLED,
                    live.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(ObservationEnd.Kind.CANCELLED,
                    callbackObservationEnd.get(1, TimeUnit.SECONDS).kind());
            callbackHalfCloseSettled.get(1, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(1, exchange.closeCount);
            assertEquals(0, exchange.halfCloseCount);
            assertEquals(0, exchange.writeCount);
        } finally {
            closer.join(1000);
            live.close();
            deadlines.shutdownNow();
        }
        assertFalse(closer.isAlive());
        assertTrue(notifier.awaitIdle(1, TimeUnit.SECONDS));
    }

    @Test
    void readinessSuccessClaimBeatsDeadlineBeforePublication() throws Exception {
        String reference = "opening-success-before-deadline-publication";
        LiveOpenParams params = LiveOpenParams.sendInput(inputWithoutTask(reference, null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        CountDownLatch readinessClaimed = new CountDownLatch(1);
        CountDownLatch allowReadinessPublication = new CountDownLatch(1);
        ControlledDeadlines deadlines = new ControlledDeadlines();
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2), deadlines,
                () -> { }, () -> {
                    readinessClaimed.countDown();
                    await(allowReadinessPublication);
                });
        Thread opener = new Thread(() -> exchange.openingInput.complete(TransportInputResult.committed(TASK,
                reference, TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT)),
                "p5-readiness-success-claimed-before-deadline");
        opener.setDaemon(true);
        try {
            assertTrue(exchange.openingInput.markDispatched());
            exchange.observation.markReady();
            opener.start();
            assertTrue(readinessClaimed.await(1, TimeUnit.SECONDS),
                    "readiness success must be claimed before publication is paused");
            assertTrue(live.openingInput().isDone(), "the opener outcome is already public");
            assertFalse(live.ready().toCompletableFuture().isDone(), "readiness is claimed but unpublished");

            deadlines.fireLast();

            assertEquals(0, exchange.closeCount, "a deadline must not close an exchange after success won");
            assertFalse(exchange.observation.completion().toCompletableFuture().isDone());
            assertFalse(live.ready().toCompletableFuture().isDone());

            allowReadinessPublication.countDown();
            live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
            opener.join(1000);
            assertFalse(opener.isAlive());
            assertEquals(0, exchange.closeCount);
        } finally {
            allowReadinessPublication.countDown();
            opener.join(1000);
            live.close();
            deadlines.shutdownNow();
        }
    }

    @Test
    void readinessDeadlineClaimedFirstClosesExchangeAndRejectsLaterReadySignal() throws Exception {
        LiveOpenParams params = LiveOpenParams.sendInput(inputWithoutTask("timeout-before-ready", null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        ControlledDeadlines deadlines = new ControlledDeadlines();
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2), deadlines);
        try {
            deadlines.fireLast();

            assertEquals(1, exchange.closeCount);
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS));
            assertEquals(ObservationEnd.Kind.FAILED,
                    live.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertEquals(InputOutcome.Kind.NOT_SENT,
                    live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
            assertFalse(exchange.observation.markReady(), "a late transport-ready signal cannot reverse timeout");
            assertEquals(1, exchange.closeCount);
        } finally {
            live.close();
            deadlines.shutdownNow();
        }
    }

    @Test
    void openingTaskProofClassifiesExactRejectionWithoutTaskIdForKnownTask() throws Exception {
        String reference = "known-task-opener-rejection-without-id";
        LiveOpenParams params = LiveOpenParams.sendInput(input(reference, TASK, null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        InputHandle queued = live.sendInput(input("queued-after-taskless-rejection", TASK, null), null);
        assertTrue(exchange.openingInput.markDispatched());
        exchange.observation.markReady();
        Message openingMessage = input(reference, TASK, null).message();
        assertNotNull(openingMessage);
        Task opening = new Task(TASK, CONTEXT, new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(),
                List.of(openingMessage), Map.of(), 1, List.of());
        TransportInputResult rejection = new TransportInputResult(TransportInputResult.Kind.REJECTED,
                TransportInputResult.Evidence.EXACT_REQUEST_REJECTION, null, reference, true, false,
                new IllegalStateException("call-local rejection without task ID"));

        try (NotificationPause ignored = pauseNotifications()) {
            assertTrue(exchange.openingInput.complete(rejection));
            exchange.observation.publish(frame(opening));

            assertTrue(live.openingInput().isDone());
            assertEquals(0, exchange.submitted.size());
            assertEquals(0, exchange.writeCount);
        }

        InputOutcome result = live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.REJECTED, result.kind());
        assertEquals(ObservationEnd.Kind.FAILED,
                live.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertEquals(InputOutcome.Kind.NOT_SENT,
                queued.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        live.close();
    }

    @Test
    void conflictingTaskIdOnOpeningRejectionDoesNotOverrideTaskProof() throws Exception {
        String reference = "known-task-opener-conflicting-rejection-id";
        LiveOpenParams params = LiveOpenParams.sendInput(input(reference, TASK, null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, new GenerationReliability(),
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2));
        InputHandle queued = live.sendInput(input("queued-after-conflicting-rejection", TASK, null), null);
        assertTrue(exchange.openingInput.markDispatched());
        exchange.observation.markReady();
        assertTrue(exchange.openingInput.complete(TransportInputResult.rejected("different-task", reference,
                new IllegalStateException("conflicting task ID"))));
        Message openingMessage = input(reference, TASK, null).message();
        assertNotNull(openingMessage);
        Task opening = new Task(TASK, CONTEXT, new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(),
                List.of(openingMessage), Map.of(), 1, List.of());

        exchange.observation.publish(frame(opening));

        InputOutcome openerResult = live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.COMMITTED, openerResult.kind());
        assertEquals(InputOutcome.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT, openerResult.evidence());
        assertEquals(TransportInputResult.Kind.REJECTED, exchange.openingInput.currentResult().kind(),
                "Task proof must not overwrite the SPI terminal slot");
        assertEquals(1, exchange.submitted.size(), "valid Task proof still binds and releases queued input");
        TransportInput queuedInput = exchange.submitted.get(0);
        assertTrue(queuedInput.markDispatched());
        queuedInput.complete(TransportInputResult.committed(TASK, "queued-after-conflicting-rejection",
                TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT));
        assertEquals(InputOutcome.Kind.COMMITTED,
                queued.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        live.close();
    }

    @Test
    void callbackClaimedOpeningRejectionClosesFrameBindingBeforePublicNotification() throws Exception {
        String reference = "opening-rejection-claim-before-notification";
        LiveOpenParams params = LiveOpenParams.sendInput(inputWithoutTask(reference, null));
        ScriptedLiveSession exchange = new ScriptedLiveSession(params);
        GenerationReliability reliability = new GenerationReliability();
        CountDownLatch rejectionClaimed = new CountDownLatch(1);
        CountDownLatch allowCallbackPublication = new CountDownLatch(1);
        ControlledDeadlines deadlines = new ControlledDeadlines();
        LiveSessionImpl live = new LiveSessionImpl(exchange, params, reliability,
                streamingCard(true), "1.1", Duration.ofSeconds(2), Duration.ofSeconds(2),
                deadlines, () -> {
                    rejectionClaimed.countDown();
                    await(allowCallbackPublication);
                });
        InputHandle queued = live.sendInput(input("queued-after-claimed-rejection", TASK, null), null);
        try {
            assertTrue(exchange.openingInput.markDispatched());
            exchange.observation.markReady();
            Message openingMessage = inputWithoutTask(reference, null).message();
            assertNotNull(openingMessage);
            TransportFrame openingFrame = frame(new Task(TASK, CONTEXT,
                    new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(), List.of(openingMessage), Map.of(), 1,
                    List.of()));
            live.beforeFrame(openingFrame);
            reliability.reduceFrame(new ClientTaskReducer(), openingFrame);

            assertTrue(exchange.openingInput.complete(TransportInputResult.rejected(TASK, reference,
                    new IllegalStateException("callback-owned exact rejection"))));
            assertTrue(rejectionClaimed.await(1, TimeUnit.SECONDS), "callback must claim before it pauses");
            assertFalse(live.openingInput().isDone(), "the callback is paused before public notification");
            live.afterFrame(openingFrame);

            assertTrue(live.openingInput().isDone(), "the Task path must publish the shared claimed decision");
            assertEquals(0, exchange.submitted.size());
            assertEquals(0, exchange.writeCount);
            assertEquals(ObservationEnd.Kind.FAILED,
                    live.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        } finally {
            allowCallbackPublication.countDown();
            live.close();
            deadlines.shutdownNow();
        }

        InputOutcome result = live.openingInput().result().toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.REJECTED, result.kind());
        assertEquals(InputOutcome.Kind.NOT_SENT,
                queued.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertEquals(0, exchange.writeCount);
    }

    @Test
    void replayReuseAndDelayedRejectionDoNotSettleAnotherInput() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);

        exchange.observation.publish(new TransportFrame(messageUpdate("replayed", 4), false,
                List.of(), null, 64));
        exchange.observation.publish(frame(taskWithHistory("snapshot-history")));
        InputHandle replayed = live.sendInput(input("replayed", TASK, null), null);
        assertEquals(InputOutcome.Kind.NOT_SENT, replayed.result().toCompletableFuture().join().kind());
        InputHandle reused = live.sendInput(input("replayed", TASK, null), null);
        assertEquals(InputOutcome.Kind.NOT_SENT, reused.result().toCompletableFuture().join().kind());
        InputHandle historyReuse = live.sendInput(input("snapshot-history", TASK, null), null);
        assertEquals(InputOutcome.Kind.NOT_SENT, historyReuse.result().toCompletableFuture().join().kind());
        assertEquals(0, exchange.submitted.size(), "known replay references are rejected before transport submission");

        InputHandle old = live.sendInput(input("old-reference", TASK, null), null);
        TransportInput oldTransport = exchange.submitted.get(0);
        oldTransport.markDispatched();
        oldTransport.complete(TransportInputResult.committed(TASK, "old-reference",
                TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT));
        assertEquals(InputOutcome.Kind.COMMITTED, old.result().toCompletableFuture().join().kind());

        InputHandle current = live.sendInput(input("current-reference", TASK, null), null);
        TransportInput currentTransport = exchange.submitted.get(1);
        currentTransport.markDispatched();
        exchange.error("old-reference", TASK);
        assertFalse(current.result().toCompletableFuture().isDone());
        exchange.error("current-reference", TASK);
        assertEquals(InputOutcome.Kind.REJECTED, current.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());

        exchange.observation.complete();
        assertEquals(InputOutcome.Kind.NOT_SENT, replayed.result().toCompletableFuture().join().kind());
    }

    @Test
    void observedReferenceBudgetClosesFurtherInputAdmissionWithoutEviction() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        exchange.observation.markReady();
        List<Message> history = java.util.stream.IntStream.range(0, 4097)
                .mapToObj(index -> Message.builder().role(Message.Role.ROLE_USER)
                        .messageId("history-" + index).taskId(TASK).contextId(CONTEXT)
                        .parts(new TextPart("prior")).build())
                .toList();
        exchange.observation.publish(frame(new Task(TASK, CONTEXT,
                new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(), history, Map.of(), 1, List.of())));
        live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);

        InputHandle afterLimit = live.sendInput(input("after-reference-limit", TASK, null), null);
        assertEquals(InputOutcome.Kind.NOT_SENT,
                afterLimit.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertTrue(exchange.submitted.isEmpty(), "admission stops instead of evicting known message references");
        live.close();
    }

    @Test
    void liveRawErrorsAndUnknownFramesDoNotEnterTaskReduction() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);
        TaskView before = live.observation().currentView();

        exchange.observation.publish(new TransportFrame(null, true, List.of(4L), null, 32));
        TaskView afterUnknown = live.observation().currentView();
        assertEquals(before.task(), afterUnknown.task());
        assertEquals(ViewSync.NO_BASELINE, afterUnknown.sync());
        assertTrue(afterUnknown.timeline().flags().contains(HistoryCoverage.Flag.UNKNOWN_SKIPPED));
        exchange.error("unowned-request", TASK);
        assertEquals(afterUnknown, live.observation().currentView());
        assertFalse(afterUnknown.equals(before));
        assertFalse(live.observation().completion().toCompletableFuture().isDone());
    }

    @Test
    void cleanEndMakesUnresolvedDispatchedInputIndeterminateAndHalfCloseDrains() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);
        InputHandle unresolved = live.sendInput(input("clean-end", TASK, null), null);
        exchange.submitted.get(0).markDispatched();
        CompletableFuture<Void> interruptedHalfClose = live.halfCloseInput().toCompletableFuture();
        exchange.observation.complete();
        assertEquals(InputOutcome.Kind.INDETERMINATE,
                unresolved.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> interruptedHalfClose.get(1, TimeUnit.SECONDS));
        assertEquals(1, exchange.closeCount);

        ScriptedTransport drainPeer = new ScriptedTransport(true);
        LiveSession drain = client(drainPeer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession drainExchange = drainPeer.live(0);
        InputHandle queued = drain.sendInput(input("drain-me", TASK, null), null);
        CompletableFuture<Void> drained = drain.halfCloseInput().toCompletableFuture();
        assertFalse(drained.isDone());
        markReady(drain, drainExchange);
        TransportInput transportInput = drainExchange.submitted.get(0);
        transportInput.markDispatched();
        transportInput.complete(TransportInputResult.committed(TASK, "drain-me",
                TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT));
        assertEquals(InputOutcome.Kind.COMMITTED, queued.result().toCompletableFuture().join().kind());
        drainExchange.halfClose.complete(null);
        drained.get(1, TimeUnit.SECONDS);
        assertEquals(1, drainExchange.halfCloseCount);
    }

    @Test
    void liveAndOrdinaryGenerationFaultsTaintSharedGuardsEvenWithIdleLiveSubscriber() throws Exception {
        ScriptedTransport liveFaultPeer = new ScriptedTransport(true);
        Client liveFaultClient = client(liveFaultPeer, true, true, "1.1");
        LiveSession liveFault = liveFaultClient.openLive(subscribe(), null);
        ScriptedLiveSession liveExchange = liveFaultPeer.live(0);
        markReady(liveFault, liveExchange);
        liveExchange.observation.publish(frame(status(0)));
        liveExchange.observation.publish(frame(status(0)));

        InputHandle queuedGuard = liveFault.sendInput(input("queued-guard", TASK, 1L), null);
        assertEquals(InputOutcome.Kind.NOT_SENT, queuedGuard.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertEquals(0, liveExchange.submitted.size());
        assertThrows(A2AClientException.class, () -> liveFaultClient.sendInput(input("ordinary-guard", TASK, 1L), null));
        assertThrows(A2AClientException.class,
                () -> liveFaultClient.observeTask(new ObserveTaskParams(TASK, 1L, null), null));
        assertEquals(0, liveFaultPeer.ordinaryObserveCount);
        assertThrows(A2AClientException.class,
                () -> liveFaultClient.getTask(new TaskQueryParams(TASK, null, null, 1L, null), null));
        assertEquals(0, liveExchange.submitted.size());

        InputHandle taintedCandidate = liveFault.sendInput(input("tainted-candidate", TASK, null), null);
        TransportInput candidateTransport = liveExchange.submitted.get(0);
        candidateTransport.markDispatched();
        liveExchange.observation.publish(new TransportFrame(messageUpdate("tainted-candidate", 1), false,
                List.of(), null, 64));
        candidateTransport.complete(TransportInputResult.committed(TASK, "tainted-candidate",
                TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE));
        liveExchange.observation.complete();
        assertEquals(InputOutcome.Kind.INDETERMINATE,
                taintedCandidate.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());

        LiveSession reconnected = liveFaultClient.openLive(subscribe(), null);
        ScriptedLiveSession reconnectExchange = liveFaultPeer.live(1);
        markReady(reconnected, reconnectExchange);
        InputHandle reconnectGuard = reconnected.sendInput(input("reconnect-guard", TASK, 1L), null);
        assertEquals(InputOutcome.Kind.NOT_SENT,
                reconnectGuard.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertEquals(0, reconnectExchange.submitted.size());

        ScriptedTransport ordinaryFaultPeer = new ScriptedTransport(true);
        Client ordinaryFaultClient = client(ordinaryFaultPeer, true, true, "1.1");
        LiveSession idleLive = ordinaryFaultClient.openLive(subscribe(), null);
        ScriptedLiveSession idleExchange = ordinaryFaultPeer.live(0);
        markReady(idleLive, idleExchange);
        TransportObservation ordinarySource = ordinaryFaultPeer.addOrdinaryObservation();
        TaskObservation ordinary = ordinaryFaultClient.observeTask(new ObserveTaskParams(TASK, null, null), null);
        ordinarySource.markReady();
        ordinarySource.publish(frame(status(0)));
        ordinarySource.publish(frame(status(0)));
        ordinarySource.publish(frame(status(7)));
        ordinarySource.publish(frame(status(7)));
        InputHandle ordinaryGuard = idleLive.sendInput(input("guard-after-ordinary-fault", TASK, 7L), null);
        assertEquals(InputOutcome.Kind.NOT_SENT,
                ordinaryGuard.result().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
        assertEquals(0, idleExchange.submitted.size());
        ordinary.close();
    }

    @Test
    void noSubscriberStillProcessesFramesAndTerminatesAtFrameAndByteBounds() throws Exception {
        ScriptedTransport peer = new ScriptedTransport(true);
        LiveSession live = client(peer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession exchange = peer.live(0);
        markReady(live, exchange);
        int accepted = 0;
        for (int index = 1; index <= 513; index++) {
            if (!exchange.observation.publish(frame(status(index)))) {
                break;
            }
            accepted++;
        }
        assertTrue(accepted < 513, "receive backpressure must end in bounded termination, never dropped frames");
        assertNotNull(live.observation().currentView().task(), "frames are reduced with no public Flow subscriber");
        assertEquals(ObservationEnd.Kind.FAILED,
                live.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());

        ScriptedTransport bytesPeer = new ScriptedTransport(true);
        LiveSession bytesLive = client(bytesPeer, true, true, "1.1").openLive(subscribe(), null);
        ScriptedLiveSession bytesExchange = bytesPeer.live(0);
        markReady(bytesLive, bytesExchange);
        TransportFrame oversized = new TransportFrame(status(1), false, List.of(), null,
                SpiCallOptions.DEFAULT_MAX_BUFFERED_BYTES + 1);
        assertFalse(bytesExchange.observation.publish(oversized));
        assertEquals(ObservationEnd.Kind.FAILED,
                bytesLive.observation().completion().toCompletableFuture().get(1, TimeUnit.SECONDS).kind());
    }

    private static LiveOpenParams subscribe() {
        return LiveOpenParams.subscribe(new ObserveTaskParams(TASK, null, null));
    }

    private static SendInputParams input(String id, String taskId, Long guard) {
        return input(id, taskId, guard, "input");
    }

    private static SendInputParams input(String id, String taskId, Long guard, String text) {
        Message message = Message.builder().role(Message.Role.ROLE_USER).messageId(id).taskId(taskId)
                .contextId(CONTEXT).parts(new TextPart(text)).build();
        MessageSendConfiguration configuration = guard == null ? null
                : MessageSendConfiguration.builder().ifGenerationMatch(guard).build();
        return SendInputParams.builder().message(message).configuration(configuration).build();
    }

    private static SendInputParams inputWithoutTask(String id, Long guard) {
        return inputWithoutTask(id, guard, "input");
    }

    private static SendInputParams inputWithoutTask(String id, Long guard, String text) {
        Message message = Message.builder().role(Message.Role.ROLE_USER).messageId(id)
                .contextId(CONTEXT).parts(new TextPart(text)).build();
        MessageSendConfiguration configuration = guard == null ? null
                : MessageSendConfiguration.builder().ifGenerationMatch(guard).build();
        return SendInputParams.builder().message(message).configuration(configuration).build();
    }

    private static SendInputParams batchInput(String id) {
        Message message = Message.builder().role(Message.Role.ROLE_USER).messageId(id).taskId(TASK)
                .contextId(CONTEXT).parts(new TextPart("input")).build();
        TaskArtifactUpdateEvent artifactUpdate = new TaskArtifactUpdateEvent(TASK,
                new Artifact("batch-artifact", null, null, List.of(new TextPart("artifact")), null, null),
                CONTEXT, false, true, null);
        return SendInputParams.builder().message(message).artifactUpdates(List.of(artifactUpdate)).build();
    }

    private static Task taskWithHistory(String messageId) {
        Message message = Message.builder().role(Message.Role.ROLE_USER).messageId(messageId).taskId(TASK)
                .contextId(CONTEXT).parts(new TextPart("prior")).build();
        return new Task(TASK, CONTEXT, new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(), List.of(message),
                Map.of(), 1, List.of());
    }

    private static TaskMessageUpdateEvent messageUpdate(String id, long generation) {
        return new TaskMessageUpdateEvent(TASK, CONTEXT,
                Message.builder().role(Message.Role.ROLE_USER).messageId(id).taskId(TASK)
                        .contextId(CONTEXT).parts(new TextPart("input")).build(), null, generation);
    }

    private static TaskStatusUpdateEvent status(long generation) {
        return new TaskStatusUpdateEvent(TASK, new TaskStatus(TaskState.TASK_STATE_WORKING), CONTEXT, null, generation);
    }

    private static Task openingTask() {
        return new Task(TASK, CONTEXT, new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(), List.of(), Map.of());
    }

    private static void markReady(LiveSession live, ScriptedLiveSession exchange) throws Exception {
        exchange.observation.markReady();
        exchange.observation.publish(frame(status(1)));
        live.ready().toCompletableFuture().get(1, TimeUnit.SECONDS);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Test coordination timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Test coordination interrupted", interrupted);
        }
    }

    private static NotificationPause pauseNotifications() throws InterruptedException {
        int workerCount = Math.max(1, ForkJoinPool.getCommonPoolParallelism());
        CountDownLatch entered = new CountDownLatch(workerCount);
        CountDownLatch release = new CountDownLatch(1);
        java.util.ArrayList<CompletableFuture<Void>> blockers = new java.util.ArrayList<>();
        for (int index = 0; index < workerCount; index++) {
            blockers.add(CompletableFuture.runAsync(() -> {
                entered.countDown();
                await(release);
            }));
        }
        if (!entered.await(1, TimeUnit.SECONDS)) {
            release.countDown();
            throw new AssertionError("common-pool notification workers did not pause");
        }
        return new NotificationPause(release, blockers);
    }

    private static final class ControlledDeadlines extends ScheduledThreadPoolExecutor {
        private final java.util.List<Runnable> scheduledCommands = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final java.util.List<ScheduledFuture<?>> scheduledFutures = new java.util.concurrent.CopyOnWriteArrayList<>();
        private volatile @Nullable CountDownLatch nextScheduleEntered;
        private volatile @Nullable CountDownLatch allowNextScheduleReturn;

        private ControlledDeadlines() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            scheduledCommands.add(command);
            ScheduledFuture<?> scheduled = super.schedule(command, 1, TimeUnit.DAYS);
            scheduledFutures.add(scheduled);
            CountDownLatch entered = nextScheduleEntered;
            CountDownLatch release = allowNextScheduleReturn;
            nextScheduleEntered = null;
            allowNextScheduleReturn = null;
            if (entered != null && release != null) {
                entered.countDown();
                await(release);
            }
            return scheduled;
        }

        private void gateNextSchedule(CountDownLatch entered, CountDownLatch release) {
            nextScheduleEntered = entered;
            allowNextScheduleReturn = release;
        }

        private void fireAt(int index) {
            scheduledCommands.get(index).run();
        }

        private void fireLast() {
            scheduledCommands.get(scheduledCommands.size() - 1).run();
        }
    }

    private static final class NotificationPause implements AutoCloseable {
        private final CountDownLatch release;
        private final List<CompletableFuture<Void>> blockers;

        private NotificationPause(CountDownLatch release, List<CompletableFuture<Void>> blockers) {
            this.release = release;
            this.blockers = blockers;
        }

        @Override
        public void close() {
            release.countDown();
            for (CompletableFuture<Void> blocker : blockers) {
                blocker.join();
            }
        }
    }

    private static void awaitThreadBlockedOnTaskRecord(Thread thread, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            java.lang.management.ThreadInfo info = java.lang.management.ManagementFactory.getThreadMXBean()
                    .getThreadInfo(thread.getId());
            if (info != null && thread.getState() == Thread.State.BLOCKED
                    && info.getLockName() != null && info.getLockName().contains("TaskRecord")) {
                return;
            }
            Thread.sleep(1);
        }
        throw new AssertionError("Writer did not block on the task reliability record");
    }

    private static void awaitThreadBlocked(Thread thread, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (thread.getState() == Thread.State.BLOCKED) {
                return;
            }
            Thread.sleep(1);
        }
        assertEquals(Thread.State.BLOCKED, thread.getState(), "thread must be blocked on the lifecycle monitor");
    }

    private static Throwable failureOf(java.util.concurrent.CompletionStage<Void> stage) throws Exception {
        try {
            stage.toCompletableFuture().get(1, TimeUnit.SECONDS);
            throw new AssertionError("expected readiness failure");
        } catch (java.util.concurrent.ExecutionException failure) {
            return failure.getCause();
        }
    }

    private static TransportFrame frame(StreamingEventKind event) {
        return new TransportFrame(event, false, List.of(), null, 64);
    }

    private static TransportFrame streamErrorFrame(String reference) {
        return new TransportFrame(null, false, List.of(),
                new StreamError(TASK, "INVALID_ARGUMENT", "rejected", reference, Map.of()), 32);
    }

    private static AgentCard streamingCard(boolean streaming) {
        return streamingCard("JSONRPC", streaming);
    }

    private static AgentCard streamingCard(String protocolBinding, boolean streaming) {
        return AgentCard.builder().name("phase5-live").description("scripted live client")
                .version("test").capabilities(AgentCapabilities.builder().streaming(streaming).build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .supportedInterfaces(List.of(new AgentInterface(protocolBinding, "http://localhost", null, "1.1")))
                .build();
    }

    private static Client client(ScriptedTransport transport, boolean clientStreaming, boolean cardStreaming,
            String version) {
        ClientConfig config = new ClientConfig.Builder().setProtocolVersion(version)
                .setStreaming(clientStreaming).build();
        return new Client(streamingCard(cardStreaming), config, transport, List.of(), null);
    }

    private static Client clientWithHalfLane(ScriptedTransport transport, ReadinessNotifier halfLane) {
        ClientConfig config = new ClientConfig.Builder().setProtocolVersion("1.1").build();
        return new Client(streamingCard(true), config, transport, List.of(), null,
                new ReadinessNotifier(16), null, () -> { }, halfLane);
    }

    private static Client clientWithTimer(ScriptedTransport transport, ControlledDeadlines timer) {
        ClientConfig config = new ClientConfig.Builder().setProtocolVersion("1.1").build();
        return new Client(streamingCard(true), config, transport, List.of(), null,
                new ReadinessNotifier(16), timer);
    }

    private static ReadinessNotifier gatedNotifier(int capacity, CountDownLatch gate) {
        return new ReadinessNotifier(capacity, worker -> {
            Thread gated = new Thread(() -> {
                await(gate);
                worker.run();
            }, "p5-gated-half-close-publisher");
            gated.setDaemon(true);
            gated.start();
        });
    }

    static final class ScriptedTransport extends StubVersionedTransport {
        private final boolean liveCapability;
        private final @Nullable ScriptedChannel channel;
        private final java.util.ArrayList<ScriptedLiveSession> sessions = new java.util.ArrayList<>();
        private final java.util.ArrayDeque<TransportObservation> ordinaryObservations = new java.util.ArrayDeque<>();
        private int openCount;
        private SpiCallOptions lastOpenOptions = SpiCallOptions.defaults();
        private int transportCloseCount;
        private int ordinaryObserveCount;
        private @Nullable RuntimeException nextOpenFailure;
        private @Nullable RuntimeException nextObservationFailure;
        private @Nullable TransportInputResult nextOpeningResult;
        private @Nullable CountDownLatch nextObservationEntered;
        private @Nullable CountDownLatch allowFirstObservationFailure;
        private @Nullable CountDownLatch openEntered;
        private @Nullable CountDownLatch openRelease;
        private @Nullable CountDownLatch nextOpeningAccessorEntered;
        private @Nullable CountDownLatch allowNextOpeningAccessor;

        private ScriptedTransport(boolean liveCapability) {
            this(liveCapability, null);
        }

        private ScriptedTransport(boolean liveCapability, @Nullable ScriptedChannel channel) {
            super("1.1");
            this.liveCapability = liveCapability;
            this.channel = channel;
        }

        @Override
        public Set<ClientFeature> capabilities() {
            return liveCapability ? Set.of(ClientFeature.ORDINARY, ClientFeature.LIVE,
                    ClientFeature.GUARDED_INPUT, ClientFeature.ARTIFACT_INPUT, ClientFeature.UNKNOWN_VARIANT_SKIP)
                    : Set.of(ClientFeature.ORDINARY, ClientFeature.UNKNOWN_VARIANT_SKIP);
        }

        @Override
        public TransportLiveSession openLive(LiveOpenParams params, SpiCallOptions options,
                @Nullable ClientCallContext context) {
            if (channel != null && !channel.open.get()) {
                throw new IllegalStateException("Caller-owned channel is closed");
            }
            openCount++;
            RuntimeException openFailure = nextOpenFailure;
            nextOpenFailure = null;
            if (openFailure != null) {
                throw openFailure;
            }
            lastOpenOptions = options;
            ScriptedLiveSession session = new ScriptedLiveSession(params, options);
            session.openingAccessorEntered = nextOpeningAccessorEntered;
            nextOpeningAccessorEntered = null;
            session.allowOpeningAccessor = allowNextOpeningAccessor;
            allowNextOpeningAccessor = null;
            session.observationFailure = nextObservationFailure;
            nextObservationFailure = null;
            session.observationEntered = nextObservationEntered;
            nextObservationEntered = null;
            session.allowFirstObservationFailure = allowFirstObservationFailure;
            allowFirstObservationFailure = null;
            TransportInputResult openingResult = nextOpeningResult;
            nextOpeningResult = null;
            if (openingResult != null) {
                if (session.openingInput == null) {
                    throw new IllegalStateException("opening result requires a configured input");
                }
                session.openingInput.complete(openingResult);
            }
            sessions.add(session);
            if (openEntered != null && openRelease != null) {
                openEntered.countDown();
                await(openRelease);
            }
            return session;
        }

        @Override
        public TransportObservation observe(ObserveTaskParams params, SpiCallOptions options,
                @Nullable ClientCallContext context) {
            ordinaryObserveCount++;
            return ordinaryObservations.removeFirst();
        }

        private ScriptedLiveSession live(int index) {
            return sessions.get(index);
        }

        private TransportObservation addOrdinaryObservation() {
            TransportObservation observation = TransportObservation.create(SpiCallOptions.defaults(), () -> { });
            ordinaryObservations.add(observation);
            return observation;
        }

        @Override
        public void close() {
            transportCloseCount++;
        }
    }

    private static final class ScriptedChannel implements AutoCloseable {
        private final AtomicBoolean open = new AtomicBoolean(true);

        @Override
        public void close() {
            open.set(false);
        }
    }

    private static final class MissingLiveWrapper extends StubVersionedTransport {
        private final ScriptedTransport delegate;
        private int openCount;

        private MissingLiveWrapper(ScriptedTransport delegate) {
            super("1.1");
            this.delegate = delegate;
        }

        @Override
        public Set<ClientFeature> capabilities() {
            return Set.of(ClientFeature.ORDINARY, ClientFeature.UNKNOWN_VARIANT_SKIP);
        }

        @Override
        public TransportLiveSession openLive(LiveOpenParams params, SpiCallOptions options,
                @Nullable ClientCallContext context) {
            openCount++;
            return delegate.openLive(params, options, context);
        }
    }

    private static final class ScriptedLiveSession implements TransportLiveSession {
        private final TransportObservation observation;
        private final @Nullable TransportInput openingInput;
        private @Nullable RuntimeException observationFailure;
        private final java.util.concurrent.atomic.AtomicInteger observationCalls =
                new java.util.concurrent.atomic.AtomicInteger();
        private @Nullable CountDownLatch observationEntered;
        private @Nullable CountDownLatch allowFirstObservationFailure;
        private boolean hideOpeningInput;
        private final java.util.ArrayList<TransportInput> submitted = new java.util.ArrayList<>();
        private @Nullable ThreadLocal<String> callbackContext;
        private @Nullable String captureContextMarker;
        private @Nullable String dispatchContextMarker;
        private @Nullable String captureThreadName;
        private @Nullable String dispatchThreadName;
        private int captureCallCount;
        private @Nullable RuntimeException captureFailure;
        private @Nullable ClientCallContext lastSubmittedContext;
        private final java.util.ArrayList<Duration> remainingDeadlines = new java.util.ArrayList<>();
        private final CompletableFuture<Void> halfClose = new CompletableFuture<>();
        private final CountDownLatch halfCloseCalled = new CountDownLatch(1);
        private final CountDownLatch exchangeClosed = new CountDownLatch(1);
        private volatile @Nullable CountDownLatch permitAcquired;
        private volatile @Nullable CountDownLatch permitReturn;
        private volatile @Nullable CountDownLatch submitEntered;
        private volatile @Nullable CountDownLatch submitReturn;
        private volatile boolean dispatchOnSubmit;
        private volatile @Nullable Throwable failNextInputBeforeReturn;
        private @Nullable RuntimeException closeFailure;
        private volatile @Nullable CountDownLatch openingAccessorEntered;
        private volatile @Nullable CountDownLatch allowOpeningAccessor;
        private volatile @Nullable TransportInputResult completeNextInputBeforeReturn;
        private int closeCount;
        private int halfCloseCount;
        private int writeCount;

        private ScriptedLiveSession(@Nullable LiveOpenParams params) {
            this(params, SpiCallOptions.defaults());
        }

        private ScriptedLiveSession(@Nullable LiveOpenParams params, SpiCallOptions options) {
            observation = TransportObservation.create(options, () -> { });
            openingInput = params != null && params.input() != null
                    ? TransportInput.create("opening-input", () -> { }) : null;
        }

        @Override
        public TransportObservation observation() {
            RuntimeException failure = observationFailure;
            if (failure != null && observationCalls.incrementAndGet() == 1) {
                CountDownLatch entered = observationEntered;
                CountDownLatch release = allowFirstObservationFailure;
                if (entered != null && release != null) {
                    entered.countDown();
                    await(release);
                }
                throw failure;
            }
            return observation;
        }

        @Override
        public @Nullable ClientCallContext captureCallContext(@Nullable ClientCallContext context) {
            captureCallCount++;
            if (captureFailure != null) {
                throw captureFailure;
            }
            captureThreadName = Thread.currentThread().getName();
            captureContextMarker = callbackContext == null ? null : callbackContext.get();
            return context;
        }

        @Override
        public @Nullable TransportInput openingInput() {
            CountDownLatch entered = openingAccessorEntered;
            CountDownLatch release = allowOpeningAccessor;
            if (entered != null && release != null) {
                entered.countDown();
                await(release);
            }
            return hideOpeningInput ? null : openingInput;
        }

        @Override
        public TransportInput submitInput(SendInputParams params, SpiCallOptions options,
                @Nullable ClientCallContext context) {
            throw new UnsupportedOperationException("Scripted live peer requires a prepared input");
        }

        @Override
        public void submitPreparedInput(SendInputParams params, SpiCallOptions options,
                @Nullable ClientCallContext context, Duration remainingAdmissionDeadline, TransportInput input) {
            submitted.add(input);
            lastSubmittedContext = context;
            dispatchThreadName = Thread.currentThread().getName();
            dispatchContextMarker = callbackContext == null ? null : callbackContext.get();
            remainingDeadlines.add(remainingAdmissionDeadline);
            if (dispatchOnSubmit) {
                attemptWrite(input);
            }
            Throwable failure = failNextInputBeforeReturn;
            if (failure != null) {
                failNextInputBeforeReturn = null;
                input.fail(failure);
            }
            TransportInputResult terminalResult = completeNextInputBeforeReturn;
            if (terminalResult != null) {
                completeNextInputBeforeReturn = null;
                input.complete(terminalResult);
            }
            CountDownLatch acquired = submitEntered;
            CountDownLatch release = submitReturn;
            if (acquired != null && release != null) {
                acquired.countDown();
                await(release);
            }
        }

        private boolean attemptWrite(TransportInput input) {
            if (!input.markDispatched()) {
                return false;
            }
            CountDownLatch entered = permitAcquired;
            CountDownLatch release = permitReturn;
            if (entered != null && release != null) {
                entered.countDown();
                await(release);
            }
            writeCount++;
            return true;
        }

        private void pauseSubmitReturn() {
            submitEntered = new CountDownLatch(1);
            submitReturn = new CountDownLatch(1);
        }

        private boolean awaitSubmitEntered() throws InterruptedException {
            CountDownLatch acquired = submitEntered;
            return acquired != null && acquired.await(1, TimeUnit.SECONDS);
        }

        private boolean awaitClosed(long timeout, TimeUnit unit) throws InterruptedException {
            return exchangeClosed.await(timeout, unit);
        }

        private void allowSubmitReturn() {
            CountDownLatch release = submitReturn;
            if (release != null) {
                release.countDown();
            }
        }

        private void pauseAfterPermitReturn() {
            permitAcquired = new CountDownLatch(1);
            permitReturn = new CountDownLatch(1);
        }

        private void allowPermitReturn() {
            CountDownLatch release = permitReturn;
            if (release != null) {
                release.countDown();
            }
        }

        private boolean awaitPermitAcquired() throws InterruptedException {
            CountDownLatch entered = permitAcquired;
            return entered != null && entered.await(1, TimeUnit.SECONDS);
        }

        @Override
        public CompletableFuture<Void> halfCloseInput() {
            halfCloseCount++;
            halfCloseCalled.countDown();
            return halfClose;
        }

        private void error(String reference, String taskId) {
            observation.publish(new TransportFrame(null, false, List.of(),
                    new StreamError(taskId, "INVALID_ARGUMENT", "rejected", reference, Map.of()), 32));
        }

        @Override
        public void close() {
            closeCount++;
            exchangeClosed.countDown();
            if (closeFailure != null) {
                throw closeFailure;
            }
            observation.cancel();
        }
    }
}
