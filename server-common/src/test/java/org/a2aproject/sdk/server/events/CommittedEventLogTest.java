package org.a2aproject.sdk.server.events;

import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskRevision;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.junit.jupiter.api.Test;

/**
 * The bounded replay log (trace R4): deterministic eviction for an injected clock and sizer, the resume decision, and the
 * fallback to the snapshot whenever the cursor range is not provably retained. Nothing sleeps.
 */
class CommittedEventLogTest {

    private static final String TASK_ID = "log-task";
    private static final String CONTEXT_ID = "log-context";
    private static final long START_NANOS = 1_000_000_000_000L;
    private static final Duration RETENTION = Duration.ofMinutes(10);

    // ---- retention and eviction ----

    @Test
    void retainedContiguousRangeReplaysStrictlyAfterTheCursorWithoutASnapshot() {
        try (Rig rig = new Rig(limits(10, 10_000, 4))) {
            rig.commit(5, 6, 7);
            Observer observer = rig.observe();

            assertTrue(rig.log.completeAttach(observer.attachment, 4, 7), "resumed from the cursor");

            assertEquals(List.of(5L, 6L, 7L), generations(drain(observer.child)));
            assertEquals(3, rig.log.retainedEvents(TASK_ID));
        }
    }

    @Test
    void cursorAtTheHeadResumesWithNothingToReplayThenDeliversLaterEvents() {
        try (Rig rig = new Rig(limits(10, 10_000, 4))) {
            rig.commit(5, 6);
            Observer observer = rig.observe();

            assertTrue(rig.log.completeAttach(observer.attachment, 6, 6));
            assertTrue(drain(observer.child).isEmpty(), "the client already holds generation 6");

            rig.publish(7);
            assertEquals(List.of(7L), generations(drain(observer.child)));
        }
    }

    @Test
    void eventBoundEvictsTheOldestEventsAndAnEvictedRangeFallsBackToTheSnapshot() {
        try (Rig rig = new Rig(limits(3, 10_000, 4))) {
            rig.commit(5, 6, 7, 8, 9);
            assertEquals(3, rig.log.retainedEvents(TASK_ID), "generations 7..9 remain");

            Observer evicted = rig.observe();
            assertFalse(rig.log.completeAttach(evicted.attachment, 5, 9), "generation 6 was evicted");
            assertTrue(drain(evicted.child).isEmpty(), "the snapshot at 9 is the caller's to send");

            Observer retained = rig.observe();
            assertTrue(rig.log.completeAttach(retained.attachment, 6, 9));
            assertEquals(List.of(7L, 8L, 9L), generations(drain(retained.child)));
        }
    }

    @Test
    void byteBoundEvictsTheOldestEventsFirst() {
        try (Rig rig = new Rig(limits(100, 250, 4))) {
            rig.commit(5, 6, 7);
            assertEquals(2, rig.log.retainedEvents(TASK_ID), "three 100-byte events do not fit in 250 bytes");

            Observer observer = rig.observe();
            assertFalse(rig.log.completeAttach(observer.attachment, 4, 7), "generation 5 was evicted");
            Observer second = rig.observe();
            assertTrue(rig.log.completeAttach(second.attachment, 5, 7));
            assertEquals(List.of(6L, 7L), generations(drain(second.child)));
        }
    }

    @Test
    void anEventIsDroppedOnceItsRetentionHasElapsed() {
        try (Rig rig = new Rig(limits(10, 10_000, 4))) {
            rig.commit(5, 6);
            rig.clock.addAndGet(RETENTION.toNanos() - 1);
            rig.commit(7);
            assertEquals(3, rig.log.retainedEvents(TASK_ID), "nothing has expired yet");

            rig.clock.addAndGet(1);
            rig.commit(8);

            assertEquals(2, rig.log.retainedEvents(TASK_ID), "5 and 6 expired exactly at the retention");
            Observer observer = rig.observe();
            assertFalse(rig.log.completeAttach(observer.attachment, 4, 8));
        }
    }

    @Test
    void eventsEvictedBetweenAttachAndTheLogReadFallBackToTheSnapshotWithoutLoss() {
        try (Rig rig = new Rig(limits(10, 10_000, 4))) {
            rig.commit(5, 6, 7);
            Observer observer = rig.observe();       // the sink is registered before the snapshot is read at 7
            rig.publish(8);                          // a commit racing the attach reaches the sink as a held event
            rig.clock.addAndGet(RETENTION.toNanos()); // and the retained range expires before the log is read

            assertFalse(rig.log.completeAttach(observer.attachment, 4, 7));

            assertEquals(List.of(8L), generations(drain(observer.child)),
                    "the snapshot at 7 replaces the range and generation 8 is delivered exactly once");
            rig.publish(9);
            assertEquals(List.of(9L), generations(drain(observer.child)));
        }
    }

    @Test
    void aGapInTheLogIsNeverReplayedAcrossBecauseTheRangeIsNotContiguous() {
        try (Rig rig = new Rig(limits(10, 10_000, 4))) {
            rig.commit(5, 7);
            Observer observer = rig.observe();

            assertFalse(rig.log.completeAttach(observer.attachment, 4, 7));
            assertTrue(drain(observer.child).isEmpty());
        }
    }

    @Test
    void aReplayThatDoesNotFitTheObserverBufferFallsBackToTheSnapshotAndKeepsTheObserverHealthy() {
        PublicationReconciler.Limits tight = new PublicationReconciler.Limits(Duration.ofSeconds(5),
                Duration.ofSeconds(5), Duration.ofSeconds(10), 2, 4L * 1024 * 1024);
        try (Rig rig = new Rig(limits(10, 10_000, 4), tight)) {
            rig.commit(5, 6, 7);
            Observer observer = rig.observe();

            assertFalse(rig.log.completeAttach(observer.attachment, 4, 7), "three events exceed a two-event buffer");

            assertNull(observer.observation().failureReason(), "the observer must not be failed by the fallback");
            assertEquals(0, observer.observation().bufferedEvents(), "nothing stays charged");
            assertTrue(drain(observer.child).isEmpty());
            rig.publish(8);
            assertEquals(List.of(8L), generations(drain(observer.child)));
        }
    }

    @Test
    void anAttachThatFailsAfterTheReplayWasHeldTellsTheObserverToSendTheSnapshot() {
        PublicationReconciler.Limits oneEvent = new PublicationReconciler.Limits(Duration.ofSeconds(5),
                Duration.ofSeconds(5), Duration.ofSeconds(10), 1, 4L * 1024 * 1024);
        try (Rig rig = new Rig(limits(10, 10_000, 4), oneEvent)) {
            rig.commit(5);
            EventQueue.ChildQueue child = (EventQueue.ChildQueue) rig.mainQueue.tap();
            rig.publish(6);                                   // queued on the child before its observation exists
            PublicationReconciler.Attachment attachment = rig.reconciler.attach(child);

            assertFalse(rig.log.completeAttach(attachment, 4, 5),
                    "the replay was held, but the later queued event overflowed the one-event buffer");

            assertEquals(PublicationReconciler.FailureReason.BUFFER_OVERFLOW,
                    ((PublicationReconciler.Observation) attachment).failureReason());
        }
    }

    @Test
    void concurrentCommitsAndReadsKeepEveryBound() throws Exception {
        int threads = 8;
        int tasks = 5;
        int rounds = 200;
        CommittedEventLog.Limits bounds = new CommittedEventLog.Limits(10, 600, 1_500, 3, RETENTION);
        CommittedEventLog log = new CommittedEventLog(bounds, () -> START_NANOS, event -> 100L);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int thread = 0; thread < threads; thread++) {
                int offset = thread;
                done.add(pool.submit(() -> {
                    assertTrue(start.await(30, TimeUnit.SECONDS));
                    for (int round = 1; round <= rounds; round++) {
                        String task = "task-" + ((round + offset) % tasks);
                        long generation = round;   // shared by all threads, so generations are replaced concurrently
                        log.onCommittedBatch(batch(task, generation));
                        log.retained(task, generation - 3, generation);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : done) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertTrue(log.retainedBytes() <= bounds.maxTotalBytes(), "bytes: " + log.retainedBytes());
        assertTrue(log.retainedTasks() <= bounds.maxTasks(), "tasks: " + log.retainedTasks());
        long events = 0;
        for (int task = 0; task < tasks; task++) {
            int retained = log.retainedEvents("task-" + task);
            assertTrue(retained <= bounds.maxEventsPerTask());
            events += retained;
        }
        assertEquals(events * 100, log.retainedBytes(), "no byte drift after concurrent replacements and evictions");
    }

    @Test
    void taskCountIsBoundedLeastRecentlyUsedFirst() {
        try (Rig rig = new Rig(limits(10, 10_000, 2))) {
            rig.log.onCommittedBatch(batch("a", 5));
            rig.log.onCommittedBatch(batch("b", 5));
            rig.log.onCommittedBatch(batch("a", 6));
            rig.log.onCommittedBatch(batch("c", 5));

            assertEquals(2, rig.log.retainedTasks());
            assertEquals(2, rig.log.retainedEvents("a"), "a was used most recently before c arrived");
            assertEquals(0, rig.log.retainedEvents("b"), "b was the least recently used");
            assertEquals(1, rig.log.retainedEvents("c"));
        }
    }

    @Test
    void theTotalByteBoundEvictsWholeTasksLeastRecentlyUsedFirst() {
        try (Rig rig = new Rig(limits(10, 10_000, 250, 10))) {
            rig.log.onCommittedBatch(batch("a", 5));
            rig.log.onCommittedBatch(batch("b", 5));
            rig.log.onCommittedBatch(batch("a", 6));   // a is now the most recently used; 300 bytes > 250

            assertEquals(0, rig.log.retainedEvents("b"), "b is the least recently used and goes as a whole");
            assertEquals(2, rig.log.retainedEvents("a"));
            assertEquals(1, rig.log.retainedTasks());
        }
    }

    @Test
    void anIdleTaskWhoseEventsAllExpiredIsSweptWhenAnyOtherTaskCommits() {
        try (Rig rig = new Rig(limits(10, 10_000, 4))) {
            rig.log.onCommittedBatch(batch("idle", 5));
            assertEquals(1, rig.log.retainedTasks());
            rig.clock.addAndGet(RETENTION.toNanos());

            rig.log.onCommittedBatch(batch("busy", 5));

            assertEquals(0, rig.log.retainedEvents("idle"));
            assertEquals(1, rig.log.retainedTasks(), "only the busy task is tracked");
        }
    }

    @Test
    void retainedBytesAreExactAcrossReplacementTerminalDropAndClear() {
        try (Rig rig = new Rig(limits(10, 10_000, 4))) {
            rig.commit(5, 6);
            assertEquals(200, rig.log.retainedBytes());
            rig.commit(6);   // the same generation again replaces its entry
            assertEquals(200, rig.log.retainedBytes());
            rig.log.onCommittedBatch(batch("other", 5));
            assertEquals(300, rig.log.retainedBytes());
            rig.log.onCommittedBatch(batch(TASK_ID, 7, TASK_STATE_COMPLETED));   // terminal drop
            assertEquals(100, rig.log.retainedBytes());
            rig.log.clear();
            assertEquals(0, rig.log.retainedBytes());
        }
    }

    @Test
    void aSingleEventLargerThanThePerTaskBoundLeavesNoEmptyEntryBehind() {
        try (Rig rig = new Rig(limits(10, 50, 4))) {   // every 100-byte event exceeds 50 bytes
            rig.commit(5);

            assertEquals(0, rig.log.retainedEvents(TASK_ID));
            assertEquals(0, rig.log.retainedTasks(), "no empty entry may use up the task bound");
            assertEquals(0, rig.log.retainedBytes());
        }
    }

    @Test
    void aTerminalBatchForgetsTheTaskAndStoresNothing() {
        try (Rig rig = new Rig(limits(10, 10_000, 4))) {
            rig.commit(5, 6);
            rig.log.onCommittedBatch(batch(TASK_ID, 7, TASK_STATE_COMPLETED));

            assertEquals(0, rig.log.retainedEvents(TASK_ID));
            assertEquals(0, rig.log.retainedTasks());
        }
    }

    @Test
    void clearForgetsEverything() {
        try (Rig rig = new Rig(limits(10, 10_000, 4))) {
            rig.commit(5, 6);
            rig.log.clear();

            assertEquals(0, rig.log.retainedTasks());
        }
    }

    // ---- cursors the log can never serve ----

    @Test
    void aCursorAboveTheHeadOrNegativeIsCompletedFromTheSnapshot() {
        try (Rig rig = new Rig(limits(10, 10_000, 4))) {
            rig.commit(5, 6);

            Observer above = rig.observe();
            assertFalse(rig.log.completeAttach(above.attachment, 9, 6));
            Observer negative = rig.observe();
            assertFalse(rig.log.completeAttach(negative.attachment, -1, 6));

            assertTrue(drain(above.child).isEmpty());
            assertTrue(drain(negative.child).isEmpty());
        }
    }

    @Test
    void aCursorForATaskThisNodeNeverSawIsCompletedFromTheSnapshot() {
        try (Rig rig = new Rig(limits(10, 10_000, 4))) {
            Observer observer = rig.observe();

            assertFalse(rig.log.completeAttach(observer.attachment, 3, 6), "restart: an empty log proves nothing");
            assertTrue(drain(observer.child).isEmpty());
        }
    }

    @Test
    void anAttachmentThatIsNotAnObservationIsCompletedFromTheSnapshot() {
        CommittedEventLog log = new CommittedEventLog(limits(10, 10_000, 4));
        List<Long> completed = new ArrayList<>();
        PublicationReconciler.Attachment attachment = new PublicationReconciler.Attachment() {
            @Override
            public void complete(long snapshotGeneration) {
                completed.add(snapshotGeneration);
            }

            @Override
            public void completeWithoutSnapshot(long snapshotGeneration) {
                throw new AssertionError("not expected");
            }

            @Override
            public void detach() {
            }
        };

        assertFalse(log.completeAttach(attachment, 3, 6));
        assertEquals(List.of(6L), completed);
    }

    @Test
    void limitsMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> new CommittedEventLog.Limits(0, 1, 1, 1, RETENTION));
        assertThrows(IllegalArgumentException.class, () -> new CommittedEventLog.Limits(1, 0, 1, 1, RETENTION));
        assertThrows(IllegalArgumentException.class, () -> new CommittedEventLog.Limits(1, 1, 0, 1, RETENTION));
        assertThrows(IllegalArgumentException.class, () -> new CommittedEventLog.Limits(1, 1, 1, 0, RETENTION));
        assertThrows(IllegalArgumentException.class,
                () -> new CommittedEventLog.Limits(1, 1, 1, 1, Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class,
                () -> new CommittedEventLog.Limits(1, 1, 1, 1, Duration.ofSeconds(Long.MAX_VALUE)));
        assertThrows(IllegalArgumentException.class, () -> new CommittedEventLog.Limits(1, 1, 1, 1, Duration.ZERO));
        assertEquals(128, CommittedEventLog.Limits.DEFAULTS.maxEventsPerTask());
        assertEquals(2L * 1024 * 1024, CommittedEventLog.Limits.DEFAULTS.maxBytesPerTask());
        assertEquals(64L * 1024 * 1024, CommittedEventLog.Limits.DEFAULTS.maxTotalBytes());
        assertEquals(1024, CommittedEventLog.Limits.DEFAULTS.maxTasks());
        assertEquals(Duration.ofMinutes(10), CommittedEventLog.Limits.DEFAULTS.retention());
    }

    // ---- helpers ----

    private static CommittedEventLog.Limits limits(int events, long bytes, int tasks) {
        return limits(events, bytes, Long.MAX_VALUE, tasks);
    }

    private static CommittedEventLog.Limits limits(int events, long bytes, long totalBytes, int tasks) {
        return new CommittedEventLog.Limits(events, bytes, totalBytes, tasks, RETENTION);
    }

    private static CommittedTaskBatch batch(String taskId, long generation) {
        return batch(taskId, generation, TASK_STATE_WORKING);
    }

    private static CommittedTaskBatch batch(String taskId, long generation, TaskState state) {
        Task task = Task.builder().id(taskId).contextId(CONTEXT_ID).status(new TaskStatus(state))
                .generation(generation).build();
        TaskStatusUpdateEvent event = TaskStatusUpdateEvent.builder().taskId(taskId).contextId(CONTEXT_ID)
                .status(new TaskStatus(state)).generation(generation).build();
        return new CommittedTaskBatch(new TaskSnapshot(task, new TaskRevision(generation)), List.of(event));
    }

    private static long generationOf(Event event) {
        if (event instanceof Task task) {
            return task.generation();
        }
        if (event instanceof TaskStatusUpdateEvent update) {
            return update.generation();
        }
        return -1;
    }

    private static List<Long> generations(List<EventQueueItem> items) {
        return items.stream().map(item -> generationOf(item.getEvent())).toList();
    }

    private static List<EventQueueItem> drain(EventQueue child) {
        List<EventQueueItem> items = new ArrayList<>();
        try {
            EventQueueItem next;
            while ((next = child.dequeueEventItem(0)) != null) {
                items.add(next);
            }
        } catch (EventQueueClosedException closed) {
            // The child finished after delivering what it held.
        }
        return items;
    }

    private static LocalEventQueueItem liveItem(long generation) {
        TaskStatusUpdateEvent event = TaskStatusUpdateEvent.builder().taskId(TASK_ID).contextId(CONTEXT_ID)
                .status(new TaskStatus(TASK_STATE_WORKING)).generation(generation).build();
        Task task = Task.builder().id(TASK_ID).contextId(CONTEXT_ID).status(new TaskStatus(TASK_STATE_WORKING))
                .generation(generation).build();
        return new LocalEventQueueItem(event, new TaskSnapshot(task, new TaskRevision(generation)), false, task,
                false, false, -1, generation);
    }

    private record Observer(EventQueue.ChildQueue child, PublicationReconciler.Attachment attachment) {

        PublicationReconciler.Observation observation() {
            return (PublicationReconciler.Observation) attachment;
        }
    }

    private static final class Rig implements AutoCloseable {

        private final AtomicLong clock = new AtomicLong(START_NANOS);
        private final CommittedEventLog log;
        private final PublicationReconciler reconciler;
        private final EventQueue.MainQueue mainQueue;
        private final EventQueue keepAlive;

        private Rig(CommittedEventLog.Limits limits) {
            this(limits, PublicationReconciler.Limits.DEFAULTS);
        }

        private Rig(CommittedEventLog.Limits limits, PublicationReconciler.Limits reconcilerLimits) {
            log = new CommittedEventLog(limits, clock::get, event -> 100L);
            ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
            ScheduledFuture<?> scheduled = mock(ScheduledFuture.class);
            doReturn(scheduled).when(scheduler)
                    .scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
            PublicationReconciler.AuthorityHead head = new PublicationReconciler.AuthorityHead() {
                @Override
                public CompletionStage<OptionalLong> read(String taskId) {
                    return CompletableFuture.completedFuture(OptionalLong.empty());
                }
            };
            reconciler = new PublicationReconciler(reconcilerLimits, head, clock::get, scheduler, event -> 100L);
            mainQueue = (EventQueue.MainQueue) EventQueue.builder(new MainEventBus())
                    .taskId(TASK_ID)
                    .taskStateProvider(new InMemoryTaskStore())
                    .build();
            keepAlive = mainQueue.tap();
        }

        private void commit(long... generations) {
            for (long generation : generations) {
                log.onCommittedBatch(batch(TASK_ID, generation));
            }
        }

        private Observer observe() {
            EventQueue.ChildQueue child = (EventQueue.ChildQueue) mainQueue.tap();
            return new Observer(child, reconciler.attach(child));
        }

        private void publish(long generation) {
            commit(generation);
            mainQueue.distributeToChildren(liveItem(generation));
        }

        @Override
        public void close() {
            reconciler.close();
            mainQueue.close(true);
            keepAlive.close(true);
        }
    }
}
