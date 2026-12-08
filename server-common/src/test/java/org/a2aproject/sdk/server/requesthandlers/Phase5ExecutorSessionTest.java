package org.a2aproject.sdk.server.requesthandlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveInputSession;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.server.tasks.PendingTaskInput;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

class Phase5ExecutorSessionTest {

    private static final String TASK_ID = "phase5-task";
    private static final String CONTEXT_ID = "phase5-context";

    @Test
    void shutdownWinsAnOutstandingAuthorityReservationWithoutWaitingUnderTheLifecycleLock() throws Exception {
        FakeAuthority authority = new FakeAuthority();
        authority.blockReservation = true;
        LiveExecutorRegistry registry = new LiveExecutorRegistry(authority);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<LiveExecutorRegistry.Lease> reservation = threads.submit(
                    () -> registry.reserve(TASK_ID, liveExecutor(), context()));
            assertTrue(authority.reserveEntered.await(2, TimeUnit.SECONDS));

            Future<?> shutdown = threads.submit(registry::close);
            shutdown.get(2, TimeUnit.SECONDS);
            assertEquals(0, authority.releaseCount(), "shutdown must not wait for an in-flight reserve callback");

            authority.allowReservation.countDown();
            ExecutionException failedReservation = assertThrows(ExecutionException.class,
                    () -> reservation.get(2, TimeUnit.SECONDS));
            assertTrue(failedReservation.getCause() instanceof IllegalStateException);
            assertTrue(authority.isUnowned(TASK_ID));
            assertEquals(1, authority.releaseCount());
        } finally {
            authority.allowReservation.countDown();
            registry.close();
            threads.shutdownNow();
        }
    }

    @Test
    void reservationsAreBoundedAndCommittedInputsArriveInReservationOrder() throws Exception {
        LiveExecutorRegistry registry = new LiveExecutorRegistry(new FakeAuthority(),
                new LiveExecutorRegistry.Limits(2, 4096));
        try {
            LiveExecutorRegistry.Lease lease = readyLease(registry, liveExecutor());
            CompletableFuture<Optional<LiveInput>> firstRead = lease.session().read().toCompletableFuture();
            assertThrows(ExecutionException.class,
                    () -> lease.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS));
            LiveExecutorRegistry.InputReservation first = registry.tryReserveInput(lease, pending("first"), "cmd-first");
            LiveExecutorRegistry.InputReservation second = registry.tryReserveInput(lease, pending("second"), "cmd-second");
            assertNotNull(first);
            assertNotNull(second);
            assertNull(registry.tryReserveInput(lease, pending("over-count"), "cmd-over-count"));

            assertTrue(second.commit(new LiveInput.BatchRange(12, 13)));
            assertFalse(firstRead.isDone(), "later commit waits behind an earlier unresolved reservation");
            assertTrue(first.commit(new LiveInput.BatchRange(10, 11)));
            assertEquals("cmd-first", firstRead.get(2, TimeUnit.SECONDS).orElseThrow().commandId());
            assertEquals(new LiveInput.BatchRange(10, 11), firstRead.getNow(Optional.empty()).orElseThrow().batchRange());
            assertEquals("cmd-second", lease.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS)
                    .orElseThrow().commandId());
            lease.session().stopAccepting();
            assertTrue(lease.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS).isEmpty());

            LiveExecutorRegistry bytesLimited = new LiveExecutorRegistry(new FakeAuthority(),
                    new LiveExecutorRegistry.Limits(4, 1));
            try {
                LiveExecutorRegistry.Lease byteLease = bytesLimited.reserve(TASK_ID, liveExecutor(), context());
                assertNull(bytesLimited.tryReserveOpeningInput(byteLease, pending("opening-too-large"), "opening"));
                assertEquals(0, byteLease.reservedCount());
            } finally {
                bytesLimited.close();
            }
        } finally {
            registry.close();
        }
    }

    @Test
    void aReadClaimTakesOneDeliveryBeforeCompletionRunsOutsideTheMailboxLock() throws Exception {
        ConcurrentLinkedQueue<Runnable> completions = new ConcurrentLinkedQueue<>();
        LiveExecutorRegistry registry = new LiveExecutorRegistry(new FakeAuthority(),
                new LiveExecutorRegistry.Limits(2, 4096), completions::add);
        try {
            LiveExecutorRegistry.Lease lease = registry.reserve(TASK_ID, liveExecutor(), context());
            lease.session().markReady();
            assertEquals(1, completions.size());
            completions.remove().run();

            CompletableFuture<Optional<LiveInput>> firstRead = lease.session().read().toCompletableFuture();
            LiveExecutorRegistry.InputReservation first = registry.tryReserveInput(lease, pending("first"), "first");
            LiveExecutorRegistry.InputReservation second = registry.tryReserveInput(lease, pending("second"), "second");
            assertNotNull(first);
            assertNotNull(second);

            assertTrue(first.commit(new LiveInput.BatchRange(1, 1)));
            assertEquals(1, completions.size(), "the first value is assigned to this read before completion dispatch");
            assertTrue(second.commit(new LiveInput.BatchRange(2, 2)));
            assertEquals(1, completions.size(), "a second commit cannot assign another value to the same claim");

            completions.remove().run();
            assertEquals("first", firstRead.get(2, TimeUnit.SECONDS).orElseThrow().commandId());
            CompletableFuture<Optional<LiveInput>> secondRead = lease.session().read().toCompletableFuture();
            assertEquals(1, completions.size());
            completions.remove().run();
            assertEquals("second", secondRead.get(2, TimeUnit.SECONDS).orElseThrow().commandId());
        } finally {
            registry.close();
        }
    }

    @Test
    void callerCannotCompleteTheWritableReadClaim() throws Exception {
        LiveExecutorRegistry registry = new LiveExecutorRegistry(new FakeAuthority());
        try {
            LiveExecutorRegistry.Lease lease = readyLease(registry, liveExecutor());
            CompletableFuture<Optional<LiveInput>> observer = lease.session().read().toCompletableFuture();
            assertTrue(observer.complete(Optional.empty()), "read returns a caller-owned observation future");
            LiveExecutorRegistry.InputReservation first = registry.tryReserveInput(lease, pending("first"), "first");
            LiveExecutorRegistry.InputReservation second = registry.tryReserveInput(lease, pending("second"), "second");
            assertNotNull(first);
            assertNotNull(second);
            assertTrue(first.commit(new LiveInput.BatchRange(1, 1)));
            assertTrue(second.commit(new LiveInput.BatchRange(2, 2)));

            assertEquals("second", lease.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS)
                    .orElseThrow().commandId());
        } finally {
            registry.close();
        }
    }

    @Test
    void releasedSlotsDropPayloadAndCannotAccumulateBehindAnEarlierReservation() {
        LiveExecutorRegistry registry = new LiveExecutorRegistry(new FakeAuthority(),
                new LiveExecutorRegistry.Limits(3, 65536));
        try {
            LiveExecutorRegistry.Lease lease = readyLease(registry, liveExecutor());
            LiveExecutorRegistry.InputReservation earlier = registry.tryReserveInput(lease, pending("head"), "head");
            assertNotNull(earlier);
            for (int i = 0; i < 100; i++) {
                LiveExecutorRegistry.InputReservation slot = registry.tryReserveInput(lease, pending("released-" + i),
                        "released-" + i);
                if (slot == null) {
                    break;
                }
                slot.release();
            }
            assertEquals(3, lease.fifoSlotCount(), "FIFO tombstones remain bounded by the count limit");
            assertEquals(2, lease.releasedPayloadFreeSlotCount());
            assertNull(registry.tryReserveInput(lease, pending("beyond-limit"), "beyond-limit"));

            earlier.release();
            assertEquals(0, lease.fifoSlotCount(), "released FIFO head compacts released followers");
            LiveExecutorRegistry.InputReservation afterCompaction = registry.tryReserveInput(lease, pending("after"),
                    "after");
            assertNotNull(afterCompaction);
            afterCompaction.release();
        } finally {
            registry.close();
        }
    }

    @Test
    void abandonedReadinessTerminalRemovalAndClosedReadsSettle() throws Exception {
        FakeAuthority authority = new FakeAuthority();
        LiveExecutorRegistry registry = new LiveExecutorRegistry(authority);
        try {
            LiveExecutorRegistry.Lease abandoned = registry.reserve(TASK_ID, liveExecutor(), context());
            CompletableFuture<Void> readiness = abandoned.session().readiness().toCompletableFuture();
            CompletableFuture<Optional<LiveInput>> readBeforeReady = abandoned.session().read().toCompletableFuture();
            registry.executorExited(abandoned);
            assertThrows(ExecutionException.class, () -> readiness.get(2, TimeUnit.SECONDS));
            assertTrue(readBeforeReady.get(2, TimeUnit.SECONDS).isEmpty());
            assertTrue(abandoned.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS).isEmpty());
            assertTrue(authority.isUnowned(TASK_ID));

            LiveExecutorRegistry.Lease terminal = readyLease(registry, liveExecutor());
            CompletableFuture<Optional<LiveInput>> terminalRead = terminal.session().read().toCompletableFuture();
            LiveExecutorRegistry.InputReservation pending = registry.tryReserveInput(terminal, pending("pending"),
                    "pending");
            assertNotNull(pending);
            registry.removeTerminal(terminal);
            assertTrue(terminalRead.get(2, TimeUnit.SECONDS).isEmpty());
            assertFalse(pending.commit(new LiveInput.BatchRange(2, 2)));
            assertNull(registry.tryReserveInput(terminal, pending("after-terminal"), "after-terminal"));
            assertTrue(authority.isUnowned(TASK_ID));
        } finally {
            registry.close();
        }
    }

    @Test
    void leaseIdentityDoesNotChangeAndStaleReleaseCannotRemoveReplacement() {
        FakeAuthority authority = new FakeAuthority();
        LiveExecutorRegistry registry = new LiveExecutorRegistry(authority);
        try {
            LiveAgentExecutor firstExecutor = liveExecutor();
            LiveExecutorRegistry.Lease first = registry.reserve(TASK_ID, firstExecutor, context());
            assertThrows(IllegalStateException.class,
                    () -> registry.reserve(TASK_ID, liveExecutor(), context()));
            assertEquals(TASK_ID, first.session().taskId());
            assertSame(firstExecutor, first.executor());

            registry.release(first);
            LiveAgentExecutor replacementExecutor = liveExecutor();
            LiveExecutorRegistry.Lease replacement = registry.reserve(TASK_ID, replacementExecutor, context());
            registry.release(first);
            assertSame(replacementExecutor, replacement.executor());
            assertFalse(replacement.session().isAccepting());
            replacement.session().markReady();
            assertTrue(replacement.session().isAccepting());
            registry.release(replacement);
            assertEquals(2, authority.releaseCount());
        } finally {
            registry.close();
        }
    }

    @Test
    void readCallbacksCanReenterRegistryAndOnlyOneReadClaimRemainsOutstanding() throws Exception {
        LiveExecutorRegistry registry = new LiveExecutorRegistry(new FakeAuthority());
        ExecutorService callbackThread = Executors.newSingleThreadExecutor();
        try {
            LiveExecutorRegistry.Lease lease = readyLease(registry, liveExecutor());
            CompletableFuture<Optional<LiveInput>> firstRead = lease.session().read().toCompletableFuture();
            CompletableFuture<Void> callbackCompleted = new CompletableFuture<>();
            firstRead.thenAccept(ignored -> {
                try {
                    callbackThread.submit(() -> registry.release(lease)).get(2, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).whenComplete((ignored, failure) -> {
                if (failure == null) {
                    callbackCompleted.complete(null);
                } else {
                    callbackCompleted.completeExceptionally(failure);
                }
            });
            LiveExecutorRegistry.InputReservation reservation = registry.tryReserveInput(lease, pending("callback"),
                    "callback");
            assertNotNull(reservation);
            assertTrue(reservation.commit(new LiveInput.BatchRange(1, 1)));
            callbackCompleted.get(2, TimeUnit.SECONDS);
        } finally {
            registry.close();
            callbackThread.shutdownNow();
        }
    }

    @Test
    void authorityReleaseCallbackRunsOutsideLifecycleLock() throws Exception {
        FakeAuthority authority = new FakeAuthority();
        LiveExecutorRegistry registry = new LiveExecutorRegistry(authority);
        ExecutorService callbackThread = Executors.newSingleThreadExecutor();
        AtomicReference<LiveExecutorRegistry.Lease> callbackLease = new AtomicReference<>();
        try {
            LiveExecutorRegistry.Lease lease = registry.reserve(TASK_ID, liveExecutor(), context());
            authority.releaseHook = () -> {
                try {
                    callbackLease.set(callbackThread.submit(() -> registry.reserve("authority-callback-task",
                            liveExecutor(), context("authority-callback-task", "authority-callback-context")))
                            .get(2, TimeUnit.SECONDS));
                } catch (Exception e) {
                    throw new IllegalStateException("authority callback could not reenter the registry", e);
                }
            };

            registry.release(lease);

            assertNotNull(callbackLease.get());
            authority.releaseHook = null;
            registry.release(callbackLease.get());
        } finally {
            registry.close();
            callbackThread.shutdownNow();
        }
    }

    @Test
    void openingInputIsCapacityChargedCommittedAtAuthorityAndDeliveredOnceInContext() throws Exception {
        LiveExecutorRegistry registry = new LiveExecutorRegistry(new FakeAuthority(),
                new LiveExecutorRegistry.Limits(2, 4096));
        try {
            LiveAgentExecutor executor = liveExecutor();
            LiveExecutorRegistry.Lease lease = registry.reserve(TASK_ID, executor, context());
            assertThrows(IllegalStateException.class, () -> registry.claimSubmission(lease));
            LiveExecutorRegistry.InputReservation opening = registry.tryReserveOpeningInput(lease, pending("opening"),
                    "opening-command");
            assertNotNull(opening);
            assertEquals(1, lease.reservedCount());
            assertThrows(IllegalStateException.class, () -> registry.claimSubmission(lease));
            assertTrue(opening.commit(new LiveInput.BatchRange(7, 9)));
            LiveInput committedOpening = lease.openingContext().getOpeningLiveInput();
            assertNotNull(committedOpening);
            assertEquals("opening-command", committedOpening.commandId());
            assertEquals(new LiveInput.BatchRange(7, 9), committedOpening.batchRange());
            assertNull(registry.tryReserveInput(lease, pending("duplicate"), "opening-command"));

            LiveExecutorRegistry.Submission submission = registry.claimSubmission(lease);
            assertSame(executor, submission.executor());
            assertSame(lease.session(), submission.session());
            assertSame(lease.openingContext(), submission.context());
            assertSame(committedOpening, submission.context().getOpeningLiveInput());
            assertEquals(0, lease.reservedCount());
            assertNull(registry.tryReserveOpeningInput(lease, pending("late-opening"), "late-opening"));
            submission.session().markReady();
            submission.session().stopAccepting();
            assertTrue(submission.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS).isEmpty());
            assertThrows(IllegalStateException.class, () -> registry.claimSubmission(lease));
        } finally {
            registry.close();
        }
    }

    @Test
    void cancelingReadinessObservationDoesNotCancelExecutionAndChainedReadsSettle() throws Exception {
        LiveExecutorRegistry registry = new LiveExecutorRegistry(new FakeAuthority());
        try {
            LiveExecutorRegistry.Lease lease = registry.reserve(TASK_ID, liveExecutor(), context());
            CompletableFuture<Void> readinessObserver = lease.session().readiness().toCompletableFuture();
            assertTrue(readinessObserver.cancel(false));
            lease.session().markReady();
            assertTrue(lease.session().isAccepting());

            LiveExecutorRegistry.InputReservation first = registry.tryReserveInput(lease, pending("first"), "first");
            LiveExecutorRegistry.InputReservation second = registry.tryReserveInput(lease, pending("second"), "second");
            assertNotNull(first);
            assertNotNull(second);
            CompletableFuture<Optional<LiveInput>> firstRead = lease.session().read().toCompletableFuture();
            CompletableFuture<Optional<LiveInput>> chainedRead = new CompletableFuture<>();
            firstRead.thenAccept(value -> lease.session().read().whenComplete((next, error) -> {
                if (error == null) {
                    chainedRead.complete(next);
                } else {
                    chainedRead.completeExceptionally(error);
                }
            }));
            assertTrue(first.commit(new LiveInput.BatchRange(1, 1)));
            assertTrue(second.commit(new LiveInput.BatchRange(2, 2)));
            assertEquals("first", firstRead.get(2, TimeUnit.SECONDS).orElseThrow().commandId());
            assertEquals("second", chainedRead.get(2, TimeUnit.SECONDS).orElseThrow().commandId());
        } finally {
            registry.close();
        }
    }

    @Test
    void shutdownAndCommitHaveOneOrderedOutcome() throws Exception {
        LiveExecutorRegistry committedFirst = new LiveExecutorRegistry(new FakeAuthority());
        try {
            LiveExecutorRegistry.Lease lease = readyLease(committedFirst, liveExecutor());
            CompletableFuture<Optional<LiveInput>> read = lease.session().read().toCompletableFuture();
            LiveExecutorRegistry.InputReservation reservation = committedFirst.tryReserveInput(lease, pending("kept"),
                    "kept");
            assertNotNull(reservation);
            assertTrue(reservation.commit(new LiveInput.BatchRange(3, 3)));
            committedFirst.close();
            assertEquals("kept", read.get(2, TimeUnit.SECONDS).orElseThrow().commandId());
        } finally {
            committedFirst.close();
        }

        LiveExecutorRegistry shutdownFirst = new LiveExecutorRegistry(new FakeAuthority());
        try {
            LiveExecutorRegistry.Lease lease = readyLease(shutdownFirst, liveExecutor());
            LiveExecutorRegistry.InputReservation reservation = shutdownFirst.tryReserveInput(lease, pending("lost"),
                    "lost");
            assertNotNull(reservation);
            shutdownFirst.close();
            assertFalse(reservation.commit(new LiveInput.BatchRange(4, 4)));
        } finally {
            shutdownFirst.close();
        }
    }

    @Test
    void shutdownStopsAdmissionAndLetsStartedWorkerDrainCommittedFifoUntilExit() throws Exception {
        FakeAuthority authority = new FakeAuthority();
        LiveExecutorRegistry registry = new LiveExecutorRegistry(authority);
        try {
            LiveExecutorRegistry.Lease lease = registry.reserve(TASK_ID, liveExecutor(), context());
            LiveExecutorRegistry.InputReservation opening = registry.tryReserveOpeningInput(lease, pending("opening"),
                    "opening-command");
            assertNotNull(opening);
            assertTrue(opening.commit(new LiveInput.BatchRange(1, 1)));
            registry.claimSubmission(lease);
            assertTrue(registry.startExecution(lease));
            lease.session().markReady();

            LiveExecutorRegistry.InputReservation first = registry.tryReserveInput(lease, pending("first"), "first");
            LiveExecutorRegistry.InputReservation second = registry.tryReserveInput(lease, pending("second"), "second");
            assertNotNull(first);
            assertNotNull(second);
            assertTrue(first.commit(new LiveInput.BatchRange(2, 2)));
            assertTrue(second.commit(new LiveInput.BatchRange(3, 3)));
            assertEquals(2, lease.queuedInputCount());

            registry.close();

            assertFalse(lease.session().isAccepting());
            assertEquals(2, lease.queuedInputCount(), "shutdown preserves committed inputs for the started worker");
            assertNull(registry.tryReserveInput(lease, pending("after-shutdown"), "after-shutdown"));
            assertThrows(IllegalStateException.class,
                    () -> registry.reserve("other-task", liveExecutor(),
                            context("other-task", "other-context")));
            assertFalse(authority.isUnowned(TASK_ID));
            assertEquals(0, authority.releaseCount(), "started worker retains its exact authority lease");

            assertEquals("first", lease.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS)
                    .orElseThrow().commandId());
            assertEquals("second", lease.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS)
                    .orElseThrow().commandId());
            assertTrue(lease.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS).isEmpty());
            assertEquals(0, authority.releaseCount(), "draining input does not release a running worker's lease");

            registry.executorExited(lease);

            assertTrue(authority.isUnowned(TASK_ID));
            assertEquals(1, authority.releaseCount());
            registry.close();
            assertEquals(1, authority.releaseCount(), "exact lease release is idempotent");
        } finally {
            registry.close();
        }
    }

    @Test
    void terminalRemovalAfterShutdownDrainClosesMailboxAndRetainsLeaseUntilWorkerExit() throws Exception {
        FakeAuthority authority = new FakeAuthority();
        LiveExecutorRegistry registry = new LiveExecutorRegistry(authority);
        try {
            LiveExecutorRegistry.Lease lease = registry.reserve(TASK_ID, liveExecutor(), context());
            LiveExecutorRegistry.InputReservation opening = registry.tryReserveOpeningInput(lease, pending("opening"),
                    "opening-command");
            assertNotNull(opening);
            assertTrue(opening.commit(new LiveInput.BatchRange(1, 1)));
            registry.claimSubmission(lease);
            assertTrue(registry.startExecution(lease));
            lease.session().markReady();

            LiveExecutorRegistry.InputReservation committed = registry.tryReserveInput(lease, pending("committed"),
                    "committed");
            assertNotNull(committed);
            assertTrue(committed.commit(new LiveInput.BatchRange(2, 2)));

            registry.close();

            assertEquals(1, lease.queuedInputCount(), "shutdown alone preserves committed FIFO input");
            assertFalse(authority.isUnowned(TASK_ID));
            assertEquals(0, authority.releaseCount());

            registry.removeTerminal(lease);

            assertEquals(0, lease.queuedInputCount(), "terminal removal discards undelivered FIFO input");
            assertTrue(lease.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS).isEmpty());
            assertFalse(authority.isUnowned(TASK_ID), "terminal removal retains the started worker's exact lease");
            assertEquals(0, authority.releaseCount());

            registry.executorExited(lease);

            assertTrue(authority.isUnowned(TASK_ID));
            assertEquals(1, authority.releaseCount());
        } finally {
            registry.close();
        }
    }

    private static LiveExecutorRegistry.Lease readyLease(LiveExecutorRegistry registry, LiveAgentExecutor executor) {
        LiveExecutorRegistry.Lease lease = registry.reserve(TASK_ID, executor, context());
        lease.session().markReady();
        return lease;
    }

    private static RequestContext context() {
        return new RequestContext.Builder().setTaskId(TASK_ID).setContextId(CONTEXT_ID).build();
    }

    private static RequestContext context(String taskId, String contextId) {
        return new RequestContext.Builder().setTaskId(taskId).setContextId(contextId).build();
    }

    private static PendingTaskInput pending(String text) {
        Message message = Message.builder().messageId("message-" + text).role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart(text))).build();
        return new PendingTaskInput(message, List.of(), null, Map.of(),
                new PendingTaskInput.Admission(TASK_ID, CONTEXT_ID, null, true, false));
    }

    private static LiveAgentExecutor liveExecutor() {
        return new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                // Legacy entry remains available to ordinary requests.
            }

            @Override
            public void executeLive(RequestContext context, AgentEmitter emitter, LiveInputSession session) {
                session.markReady();
            }
        };
    }

    private static final class FakeAuthority implements LiveExecutorRegistry.Authority {
        private final Map<String, Object> owners = new HashMap<>();
        private final CountDownLatch reserveEntered = new CountDownLatch(1);
        private final CountDownLatch allowReservation = new CountDownLatch(1);
        private final AtomicInteger releases = new AtomicInteger();
        private volatile boolean blockReservation;
        private volatile Runnable releaseHook;

        @Override
        public boolean reserve(String taskId, Object leaseIdentity) {
            reserveEntered.countDown();
            if (blockReservation) {
                try {
                    if (!allowReservation.await(2, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("reserve barrier timed out");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            synchronized (this) {
                if (owners.containsKey(taskId)) {
                    return false;
                }
                owners.put(taskId, leaseIdentity);
                return true;
            }
        }

        @Override
        public void release(String taskId, Object leaseIdentity) {
            boolean removed;
            synchronized (this) {
                removed = owners.remove(taskId, leaseIdentity);
            }
            if (removed) {
                releases.incrementAndGet();
                Runnable hook = releaseHook;
                if (hook != null) {
                    hook.run();
                }
            }
        }

        synchronized boolean isUnowned(String taskId) {
            return !owners.containsKey(taskId);
        }

        int releaseCount() {
            return releases.get();
        }
    }
}
