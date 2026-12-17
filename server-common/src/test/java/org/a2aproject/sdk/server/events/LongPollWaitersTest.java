package org.a2aproject.sdk.server.events;

import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.User;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskManager;
import org.a2aproject.sdk.server.tasks.TaskRevision;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/**
 * The long-poll registry (traces L1-L6 at the server-common level). Time, the scheduler and the authority head are
 * injected; every wait is a blocking take or a future with a generous timeout, never a sleep.
 */
class LongPollWaitersTest {

    private static final String TASK_ID = "poll-task";
    private static final long START_NANOS = 1_000_000_000_000L;
    private static final int WAIT_SECONDS = 10;
    private static final LongPollWaiters.Limits LIMITS = new LongPollWaiters.Limits(Duration.ofSeconds(30),
            Duration.ofSeconds(5), Duration.ofSeconds(5), 4);

    // ---- L1: below / equal / above the current generation ----

    @Test
    void aTaskAlreadyNewerThanTheCallerReturnsAtOnceAndRegistersNothing() throws Exception {
        try (Rig rig = new Rig()) {
            rig.state.set(task(6, TASK_STATE_WORKING));
            Task result = rig.registry.poll(TASK_ID, 5, rig.reader, null);
            assertEquals(6, result.generation());
            assertEquals(1, rig.reads.get());
            assertEquals(0, rig.registry.waiterCount());
            verify(rig.scheduler, never()).scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(),
                    any(TimeUnit.class));
        }
    }

    @Test
    void aTerminalTaskReturnsAtOnceEvenWhenItIsNotNewer() throws Exception {
        try (Rig rig = new Rig()) {
            rig.state.set(task(5, TASK_STATE_COMPLETED));
            Task result = rig.registry.poll(TASK_ID, 9, rig.reader, null);
            assertEquals(5, result.generation());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void anEqualGenerationWaitsUntilTheTapReportsANewerOne() throws Exception {
        try (Rig rig = new Rig()) {
            Future<Task> poll = rig.poll(5, null);
            rig.awaitReads(2);                       // check, then the recheck after the waiter registered
            assertEquals(1, rig.registry.waiterCount());
            rig.commitAndTap(6, TASK_STATE_WORKING);
            assertEquals(6, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void aCallerAheadOfTheServerWaitsAndIsAnsweredWithTheCurrentStateAtItsDeadline() throws Exception {
        try (Rig rig = new Rig()) {
            Future<Task> poll = rig.poll(9, null);
            rig.awaitReads(2);
            rig.clock.addAndGet(LIMITS.maxWait().toNanos());
            rig.registry.tick();
            Task result = poll.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(5, result.generation());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    // ---- L2: a commit between the check and the registration is never lost ----

    @Test
    void aCommitBetweenTheCheckAndTheRegistrationIsSeenByTheRecheck() throws Exception {
        try (Rig rig = new Rig()) {
            // The first read returns the old state; the commit and its tap land before the waiter exists.
            rig.afterRead = n -> {
                if (n == 1) {
                    rig.commitAndTap(6, TASK_STATE_WORKING);
                }
            };
            Task result = rig.registry.poll(TASK_ID, 5, rig.reader, null);
            assertEquals(6, result.generation());
            assertEquals(2, rig.reads.get());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void aCommitBetweenTheRecheckAndTheWaitWakesTheWaiterWithoutBlocking() throws Exception {
        try (Rig rig = new Rig()) {
            // The recheck reads the old state; the tap fires after the waiter is registered but before it waits.
            AtomicInteger signalled = new AtomicInteger();
            rig.afterRead = n -> {
                if (n == 2) {
                    rig.state.set(task(6, TASK_STATE_WORKING));
                    signalled.set(rig.registry.signalFor(batch(6, TASK_STATE_WORKING)));
                }
            };
            Task result = rig.registry.poll(TASK_ID, 5, rig.reader, null);
            assertEquals(1, signalled.get());
            assertEquals(6, result.generation());
            assertEquals(3, rig.reads.get());
        }
    }

    // ---- L3: finite deadline; cancel, disconnect, terminal and close release the waiter ----

    @Test
    void theDeadlineReturnsTheCurrentStateReleasesTheWaiterAndStopsTheScheduler() throws Exception {
        try (Rig rig = new Rig()) {
            Future<Task> poll = rig.poll(5, null);
            rig.awaitReads(2);
            rig.clock.addAndGet(LIMITS.maxWait().toNanos() - 1);
            rig.registry.tick();
            assertFalse(poll.isDone(), "one nanosecond before the deadline");
            rig.clock.addAndGet(1);
            rig.registry.tick();
            assertEquals(5, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(0, rig.registry.waiterCount());
            verify(rig.scheduled).cancel(false);
        }
    }

    @Test
    void aDisconnectThroughTheCallContextEndsTheWaitAndReleasesTheWaiter() throws Exception {
        try (Rig rig = new Rig()) {
            ServerCallContext context = context();
            Future<Task> poll = rig.poll(5, context);
            rig.awaitReads(2);
            context.invokeEventConsumerCancelCallback();
            assertEquals(5, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(0, rig.registry.waiterCount());
            // A late disconnect after the waiter left is harmless.
            context.invokeEventConsumerCancelCallback();
            verify(rig.scheduled).cancel(false);
        }
    }

    @Test
    void aDisconnectBeforeRegistrationReturnsPromptlyAndLeavesNoWaiter() throws Exception {
        try (Rig rig = new Rig()) {
            ServerCallContext context = context();
            rig.beforeRead = n -> {
                if (n == 1) {
                    context.invokeEventConsumerCancelCallback();
                }
            };
            Future<Task> poll = rig.poll(5, context);
            Task result = poll.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(5, result.generation());
            assertEquals(1, rig.reads.get(), "no recheck read was needed because it never waited");
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void aDisconnectDuringRegistrationEndsTheWaitAfterRecheckAndLeavesNoWaiter() throws Exception {
        ServerCallContext context = context();
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> scheduled = mock(ScheduledFuture.class);
        doAnswer(invocation -> {
            context.invokeEventConsumerCancelCallback();
            return scheduled;
        }).when(scheduler).scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));

        LongPollWaiters registry = new LongPollWaiters(LIMITS, new Head(), () -> START_NANOS, scheduler);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            AtomicInteger reads = new AtomicInteger();
            Future<Task> poll = executor.submit(() -> registry.poll(TASK_ID, 5, () -> {
                reads.incrementAndGet();
                return task(5, TASK_STATE_WORKING);
            }, context));

            Task result = poll.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(5, result.generation());
            assertEquals(2, reads.get(), "initial check and recheck read occurred before ending on cancel");
            assertEquals(0, registry.waiterCount());
        } finally {
            executor.shutdownNow();
            registry.close();
        }
    }

    @Test
    void aTerminalBatchWakesEveryWaiterOfTheTaskEvenOneAheadOfIt() throws Exception {
        try (Rig rig = new Rig()) {
            Future<Task> poll = rig.poll(9, null);
            rig.awaitReads(2);
            rig.commitAndTap(6, TASK_STATE_COMPLETED);
            Task result = poll.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(TASK_STATE_COMPLETED, result.status().state());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void anInterruptReleasesTheWaiterKeepsTheFlagAndFailsBounded() throws Exception {
        try (Rig rig = new Rig()) {
            AtomicBoolean flagKept = new AtomicBoolean();
            Future<Throwable> poll = rig.executor.submit(() -> {
                try {
                    rig.registry.poll(TASK_ID, 5, rig.reader, null);
                    return null;
                } catch (InternalError interrupted) {
                    flagKept.set(Thread.currentThread().isInterrupted());
                    return interrupted;
                }
            });
            rig.awaitReads(2);
            rig.executor.shutdownNow();
            assertInstanceOf(InternalError.class, poll.get(WAIT_SECONDS, TimeUnit.SECONDS));
            assertTrue(flagKept.get());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void closingTheRegistryReleasesWaitersAndRefusesNewOnes() throws Exception {
        try (Rig rig = new Rig()) {
            Future<Task> poll = rig.poll(5, null);
            rig.awaitReads(2);
            rig.registry.close();
            assertEquals(5, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(0, rig.registry.waiterCount());
            assertThrows(InternalError.class, () -> rig.registry.poll(TASK_ID, 5, rig.reader, null));
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void withTheRealSchedulerTheDeadlineHoldsAndNoThreadOrWaiterIsLeftBehind() throws Exception {
        LongPollWaiters.Limits quick = new LongPollWaiters.Limits(Duration.ofMillis(400), Duration.ofMillis(100),
                Duration.ofMillis(100), 4);
        AtomicReference<Task> state = new AtomicReference<>(task(5, TASK_STATE_WORKING));
        try (LongPollWaiters registry = new LongPollWaiters(quick, id -> CompletableFuture.completedFuture(
                OptionalLong.of(state.get().generation())))) {
            long start = System.nanoTime();
            Task result = registry.poll(TASK_ID, 5, state::get, null);
            long elapsedNanos = System.nanoTime() - start;
            assertEquals(5, result.generation());
            assertTrue(elapsedNanos >= Duration.ofMillis(300).toNanos(),
                    "waited at least about the 400ms configured deadline: " + TimeUnit.NANOSECONDS.toMillis(elapsedNanos) + "ms");
            assertTrue(elapsedNanos < Duration.ofMillis(1200).toNanos(),
                    "ended clearly below the 1500ms backstop: " + TimeUnit.NANOSECONDS.toMillis(elapsedNanos) + "ms");
            assertEquals(0, registry.waiterCount());
            Awaitility.await().atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                    .until(() -> Thread.getAllStackTraces().keySet().stream()
                            .noneMatch(thread -> thread.isAlive() && "a2a-long-poll".equals(thread.getName())));
        }
    }

    // ---- L4: authorization on register and on wake ----

    @Test
    void aDeniedFirstReadFailsBeforeAnythingIsRegistered() throws Exception {
        try (Rig rig = new Rig()) {
            rig.beforeRead = n -> {
                throw new TaskNotFoundError();
            };
            assertThrows(TaskNotFoundError.class, () -> rig.registry.poll(TASK_ID, 5, rig.reader, null));
            assertEquals(0, rig.registry.waiterCount());
            verify(rig.scheduler, never()).scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(),
                    any(TimeUnit.class));
        }
    }

    @Test
    void aReadDeniedByTheRecheckAfterRegistrationReleasesTheWaiter() throws Exception {
        try (Rig rig = new Rig()) {
            rig.beforeRead = n -> {
                if (n == 2) {
                    throw new TaskNotFoundError();
                }
            };
            assertThrows(TaskNotFoundError.class, () -> rig.registry.poll(TASK_ID, 5, rig.reader, null));
            assertEquals(0, rig.registry.waiterCount());
            verify(rig.scheduled).cancel(false);
        }
    }

    @Test
    void anAuthorizationRevokedWhileWaitingIsEnforcedOnWakeAndNoStateIsReturned() throws Exception {
        try (Rig rig = new Rig()) {
            rig.beforeRead = n -> {
                if (n >= 3) {
                    throw new TaskNotFoundError();
                }
            };
            Future<Task> poll = rig.poll(5, null);
            rig.awaitReads(2);
            rig.commitAndTap(6, TASK_STATE_WORKING);
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> poll.get(WAIT_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(TaskNotFoundError.class, failure.getCause());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    // ---- L5: bounded waiter capacity ----

    @Test
    void theWaiterCapacityIsBoundedAndFreesUpWhenAWaiterLeaves() throws Exception {
        LongPollWaiters.Limits two = new LongPollWaiters.Limits(Duration.ofSeconds(30), Duration.ofSeconds(5),
                Duration.ofSeconds(5), 2);
        try (Rig rig = new Rig(two)) {
            Future<Task> first = rig.poll(5, null);
            Future<Task> second = rig.poll(5, null);
            rig.awaitReads(4);
            assertEquals(2, rig.registry.waiterCount());
            InternalError refused = assertThrows(InternalError.class,
                    () -> rig.registry.poll(TASK_ID, 5, rig.reader, null));
            assertTrue(refused.getMessage().contains("Too many"));
            assertEquals(2, rig.registry.waiterCount());

            rig.commitAndTap(6, TASK_STATE_WORKING);
            first.get(WAIT_SECONDS, TimeUnit.SECONDS);
            second.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(0, rig.registry.waiterCount());

            rig.readEvents.clear();
            Future<Task> again = rig.poll(6, null);
            rig.awaitReads(2);
            rig.commitAndTap(7, TASK_STATE_WORKING);
            assertEquals(7, again.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
        }
    }

    // ---- L6 (stub authority): the tap is node-local, the periodic recheck is the cluster bound ----

    @Test
    void aGenerationChangeThatNeverProducesATappedBatchIsFoundByTheAuthorityRecheck() throws Exception {
        try (Rig rig = new Rig()) {
            Future<Task> poll = rig.poll(5, null);
            rig.awaitReads(2);
            // Another node commits (or a compat bootstrap changes the generation): no batch reaches this tap.
            rig.state.set(task(6, TASK_STATE_WORKING));
            rig.clock.addAndGet(LIMITS.recheckInterval().toNanos() - 1);
            rig.registry.tick();
            assertEquals(0, rig.head.requests(), "not due one nanosecond early");
            rig.clock.addAndGet(1);
            rig.registry.tick();
            assertEquals(1, rig.head.requests());
            rig.head.complete(OptionalLong.of(6));
            assertEquals(6, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void theRecheckIsCoalescedPerTaskAndNotRepeatedWhileOneIsInFlight() throws Exception {
        try (Rig rig = new Rig()) {
            Future<Task> first = rig.poll(5, null);
            Future<Task> second = rig.poll(5, null);
            rig.awaitReads(4);
            rig.clock.addAndGet(LIMITS.recheckInterval().toNanos());
            rig.registry.tick();
            rig.registry.tick();
            assertEquals(1, rig.head.requests(), "one read serves both waiters; none starts while one is in flight");
            rig.state.set(task(6, TASK_STATE_WORKING));
            rig.head.complete(OptionalLong.of(6));
            assertEquals(6, first.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(6, second.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
        }
    }

    @Test
    void anUnchangedHeadKeepsTheWaiterAndTheNextRecheckIsAFullIntervalLater() throws Exception {
        try (Rig rig = new Rig()) {
            Future<Task> poll = rig.poll(5, null);
            rig.awaitReads(2);
            rig.clock.addAndGet(LIMITS.recheckInterval().toNanos());
            rig.registry.tick();
            rig.head.complete(OptionalLong.of(5));
            rig.clock.addAndGet(LIMITS.recheckInterval().toNanos() - 1);
            rig.registry.tick();
            assertEquals(1, rig.head.requests());
            rig.clock.addAndGet(1);
            rig.registry.tick();
            assertEquals(2, rig.head.requests());
            assertFalse(poll.isDone());
            rig.clock.addAndGet(LIMITS.maxWait().toNanos());
            rig.registry.tick();
            assertEquals(5, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
        }
    }

    @Test
    void anUnavailableAuthorityLeavesTheWaiterToItsOwnDeadlineAndTheCurrentState() throws Exception {
        try (Rig rig = new Rig()) {
            Future<Task> poll = rig.poll(5, null);
            rig.awaitReads(2);
            rig.clock.addAndGet(LIMITS.recheckInterval().toNanos());
            rig.registry.tick();
            rig.head.fail(new IllegalStateException("database down"));
            assertFalse(poll.isDone());
            rig.clock.addAndGet(LIMITS.maxWait().toNanos());
            rig.registry.tick();
            assertEquals(5, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void aReadThatNeverAnswersIsAbandonedAtItsDeadlineAndALateAnswerIsIgnored() throws Exception {
        try (Rig rig = new Rig()) {
            Future<Task> poll = rig.poll(5, null);
            rig.awaitReads(2);
            rig.clock.addAndGet(LIMITS.recheckInterval().toNanos());
            rig.registry.tick();
            assertEquals(1, rig.head.requests());
            rig.clock.addAndGet(LIMITS.authorityReadDeadline().toNanos());
            rig.registry.tick();
            assertEquals(2, rig.head.requests(), "the stuck read was abandoned and a new one started");
            rig.head.completeRequest(0, OptionalLong.of(99));
            assertFalse(poll.isDone(), "the abandoned read's late answer is ignored");
            rig.state.set(task(6, TASK_STATE_WORKING));
            rig.head.completeRequest(1, OptionalLong.of(6));
            assertEquals(6, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
        }
    }

    @Test
    void anOldReadFromAPreviousEntryForSameTaskIsIgnoredByTokenWhenNewEntryExists() throws Exception {
        try (Rig rig = new Rig()) {
            ServerCallContext context = context();
            Future<Task> firstPoll = rig.poll(5, context);
            rig.awaitReads(2);
            rig.clock.addAndGet(LIMITS.recheckInterval().toNanos());
            rig.registry.tick();
            assertEquals(1, rig.head.requests(), "first read in flight");

            // Cancel the first waiter while its read is still in flight, removing the TaskEntry
            context.invokeEventConsumerCancelCallback();
            assertEquals(5, firstPoll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(0, rig.registry.waiterCount());

            // Poll again for the same task; this creates a new TaskEntry
            int readsBeforeSecondPoll = rig.reads.get();
            Future<Task> secondPoll = rig.poll(5, null);
            Awaitility.await().atMost(Duration.ofSeconds(WAIT_SECONDS))
                    .until(() -> rig.reads.get() - readsBeforeSecondPoll >= 2);
            assertEquals(1, rig.registry.waiterCount());

            // Start a new read for the second entry
            rig.clock.addAndGet(LIMITS.recheckInterval().toNanos());
            rig.registry.tick();
            assertEquals(2, rig.head.requests(), "second read in flight");

            // Complete the OLD read (request 0) with a different head (e.g. 99)
            rig.head.completeRequest(0, OptionalLong.of(99));
            assertFalse(secondPoll.isDone(), "the old read's late answer is ignored by token");

            // Complete the NEW read (request 1) with head 6
            rig.state.set(task(6, TASK_STATE_WORKING));
            rig.head.completeRequest(1, OptionalLong.of(6));
            assertEquals(6, secondPoll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
        }
    }

    @Test
    void aTaskThatDisappearsWakesItsWaitersSoTheNextReadReportsIt() throws Exception {
        try (Rig rig = new Rig()) {
            rig.beforeRead = n -> {
                if (n >= 3) {
                    throw new TaskNotFoundError();
                }
            };
            Future<Task> poll = rig.poll(5, null);
            rig.awaitReads(2);
            rig.clock.addAndGet(LIMITS.recheckInterval().toNanos());
            rig.registry.tick();
            rig.head.complete(OptionalLong.empty());
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> poll.get(WAIT_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(TaskNotFoundError.class, failure.getCause());
        }
    }

    // ---- the tap tolerates out-of-order batches and other tasks ----

    @Test
    void anOlderBatchDeliveredOutOfOrderDoesNotWakeAndALaterOneDoes() throws Exception {
        try (Rig rig = new Rig()) {
            Future<Task> poll = rig.poll(6, null);
            rig.awaitReads(2);
            assertEquals(0, rig.registry.signalFor(batch(6, TASK_STATE_WORKING)), "not newer than the caller");
            assertEquals(0, rig.registry.signalFor(batch(4, TASK_STATE_WORKING)), "stale and out of order");
            assertEquals(0, rig.registry.signalFor(batch(TASK_ID + "-other", 9, TASK_STATE_WORKING)));
            assertFalse(poll.isDone());
            rig.state.set(task(8, TASK_STATE_WORKING));
            assertEquals(1, rig.registry.signalFor(batch(8, TASK_STATE_WORKING)));
            assertEquals(8, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
        }
    }

    @Test
    void aWakeWhoseStoreReadIsNotYetNewerKeepsTheWaiterWaiting() throws Exception {
        try (Rig rig = new Rig()) {
            Future<Task> poll = rig.poll(5, null);
            rig.awaitReads(2);
            // The tap reports 6 but this node's store read still shows 5: the waiter must go back to waiting.
            assertEquals(1, rig.registry.signalFor(batch(6, TASK_STATE_WORKING)));
            rig.awaitReads(1);
            assertFalse(poll.isDone());
            assertEquals(1, rig.registry.waiterCount());
            rig.commitAndTap(7, TASK_STATE_WORKING);
            assertEquals(7, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
        }
    }

    // ---- L6 (in-memory store): a write by another node is found without any tap ----

    @Test
    void aWriteMadeOnAnotherNodeToTheSharedStoreWakesTheWaiterThroughTheAuthorityRecheck() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore();
        store.save(Task.builder().id(TASK_ID).contextId("ctx").status(new TaskStatus(TASK_STATE_WORKING))
                .generation(5).history(List.of()).artifacts(List.of()).build(), false);
        AtomicLong clock = new AtomicLong(START_NANOS);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> scheduled = mock(ScheduledFuture.class);
        doReturn(scheduled).when(scheduler)
                .scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
        BlockingQueue<Integer> reads = new LinkedBlockingQueue<>();
        AtomicInteger readCount = new AtomicInteger();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        // The tap is never connected: this registry is "node B" and the write below is "node A".
        try (LongPollWaiters registry = LongPollWaiters.forTaskStore(store, LIMITS, clock::get, scheduler)) {
            Future<Task> poll = executor.submit(() -> registry.poll(TASK_ID, 5, () -> {
                Task read = TaskManager.readAuthoritativeTask(store, TASK_ID);
                reads.add(readCount.incrementAndGet());
                return read;
            }, null));
            assertEquals(1, (int) reads.poll(WAIT_SECONDS, TimeUnit.SECONDS));
            assertEquals(2, (int) reads.poll(WAIT_SECONDS, TimeUnit.SECONDS));
            store.save(Task.builder().id(TASK_ID).contextId("ctx").status(new TaskStatus(TASK_STATE_WORKING))
                    .generation(7).history(List.of()).artifacts(List.of()).build(), false);
            clock.addAndGet(LIMITS.recheckInterval().toNanos());
            registry.tick();
            assertEquals(7, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(0, registry.waiterCount());
        } finally {
            executor.shutdownNow();
        }
    }

    // ---- helpers ----

    private static Task task(long generation, TaskState state) {
        return Task.builder().id(TASK_ID).contextId("ctx").status(new TaskStatus(state)).generation(generation)
                .history(List.of()).artifacts(List.of()).build();
    }

    private static CommittedTaskBatch batch(long generation, TaskState state) {
        return batch(TASK_ID, generation, state);
    }

    private static CommittedTaskBatch batch(String taskId, long generation, TaskState state) {
        Task task = Task.builder().id(taskId).contextId("ctx").status(new TaskStatus(state)).generation(generation)
                .history(List.of()).artifacts(List.of()).build();
        TaskStatusUpdateEvent event = new TaskStatusUpdateEvent(taskId, new TaskStatus(state), "ctx", null,
                generation);
        return new CommittedTaskBatch(new TaskSnapshot(task, new TaskRevision(generation)),
                List.<StreamingEventKind>of(event));
    }

    private static ServerCallContext context() {
        return new ServerCallContext(new User() {
            @Override
            public boolean isAuthenticated() {
                return true;
            }

            @Override
            public String getUsername() {
                return "poller";
            }
        }, Map.of(), Set.of());
    }

    /** A manual authority head: each read is a pending future the test completes. */
    private static final class Head implements PublicationReconciler.AuthorityHead {

        private final List<CompletableFuture<OptionalLong>> pending = new ArrayList<>();

        @Override
        public synchronized CompletionStage<OptionalLong> read(String taskId) {
            CompletableFuture<OptionalLong> future = new CompletableFuture<>();
            pending.add(future);
            return future;
        }

        synchronized int requests() {
            return pending.size();
        }

        synchronized void complete(OptionalLong head) {
            completeRequest(pending.size() - 1, head);
        }

        synchronized void completeRequest(int index, OptionalLong head) {
            pending.get(index).complete(head);
        }

        synchronized void fail(Throwable failure) {
            pending.get(pending.size() - 1).completeExceptionally(failure);
        }
    }

    private static final class Rig implements AutoCloseable {

        private final AtomicLong clock = new AtomicLong(START_NANOS);
        private final AtomicReference<Task> state = new AtomicReference<>(task(5, TASK_STATE_WORKING));
        private final AtomicInteger reads = new AtomicInteger();
        private final BlockingQueue<Integer> readEvents = new LinkedBlockingQueue<>();
        private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        private final ScheduledFuture<?> scheduled = mock(ScheduledFuture.class);
        private final Head head = new Head();
        private final LongPollWaiters registry;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private volatile IntConsumer beforeRead = n -> { };
        private volatile IntConsumer afterRead = n -> { };
        private final LongPollWaiters.TaskReader reader = () -> {
            int n = reads.incrementAndGet();
            beforeRead.accept(n);
            Task read = state.get();
            afterRead.accept(n);
            readEvents.add(n);
            return read;
        };

        private Rig() {
            this(LIMITS);
        }

        private Rig(LongPollWaiters.Limits limits) {
            doReturn(scheduled).when(scheduler)
                    .scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
            registry = new LongPollWaiters(limits, head, clock::get, scheduler);
        }

        private Future<Task> poll(long currentGeneration, ServerCallContext context) {
            return executor.submit(() -> registry.poll(TASK_ID, currentGeneration, reader, context));
        }

        /** Blocks until the reader has completed {@code count} more reads, from any poll. */
        private void awaitReads(int count) throws InterruptedException {
            for (int i = 0; i < count; i++) {
                assertTrue(readEvents.poll(WAIT_SECONDS, TimeUnit.SECONDS) != null, "timed out waiting for a read");
            }
        }

        /** Commits {@code generation} to the store and reports it to the tap. */
        private void commitAndTap(long generation, TaskState taskState) {
            state.set(task(generation, taskState));
            registry.onCommittedBatch(batch(generation, taskState));
        }

        @Override
        public void close() {
            executor.shutdownNow();
            registry.close();
        }
    }
}
