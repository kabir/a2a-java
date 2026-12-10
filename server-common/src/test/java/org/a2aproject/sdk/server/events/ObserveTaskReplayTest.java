package org.a2aproject.sdk.server.events;

import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_INPUT_REQUIRED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.auth.User;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenParams;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.MutationPlan;
import org.a2aproject.sdk.server.tasks.TaskManager;
import org.a2aproject.sdk.server.tasks.TaskMutationAuthority;
import org.a2aproject.sdk.server.tasks.TaskMutationPlanner;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.server.version.VersionedOutputProjector;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Cursor attach through {@code onObserveTask} (traces R1-R6 and R8): the observation resumes strictly after a retained
 * cursor, falls back to the snapshot otherwise, never mutates, and is authorized and finite. Time is injected and every
 * wait is a blocking take with a generous timeout on a latch-backed queue, never a sleep.
 */
class ObserveTaskReplayTest {

    private static final String TASK_ID = "replay-task";
    private static final String CONTEXT_ID = "replay-context";
    private static final long START_NANOS = 1_000_000_000_000L;
    private static final int WAIT_SECONDS = 10;

    // ---- R1: a commit may land before registration, between registration and the snapshot, or after attach ----

    @Test
    void commitsBeforeRegistrationAreReplayedThenLiveEventsFollowLocally() throws Exception {
        beforeRegistration(false);
    }

    @Test
    void commitsBeforeRegistrationAreReplayedThenLiveEventsFollowWhenInjectedAsRemote() throws Exception {
        beforeRegistration(true);
    }

    private static void beforeRegistration(boolean remote) throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, remote);         // 5
            rig.commitAndPublish(TASK_STATE_WORKING, remote);                // 6

            Collector observer = rig.observe(4L, "1.1");
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, remote);         // 7, after attach

            assertEquals(List.of(5L, 6L, 7L), observer.takeGenerations(3));
            assertTrue(observer.events.stream().noneMatch(event -> event instanceof Task), "no opening Task");
            assertNull(observer.failure.get());
        }
    }

    @Test
    void aCommitBetweenRegistrationAndTheSnapshotReadIsDeliveredOnceLocally() throws Exception {
        betweenRegistrationAndSnapshot(false);
    }

    @Test
    void aCommitBetweenRegistrationAndTheSnapshotReadIsDeliveredOnceWhenInjectedAsRemote() throws Exception {
        betweenRegistrationAndSnapshot(true);
    }

    private static void betweenRegistrationAndSnapshot(boolean remote) throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, remote);         // 5
            rig.store.beforeRead.set(() -> rig.commitAndPublish(TASK_STATE_WORKING, remote)); // 6 races the attach

            Collector observer = rig.observe(4L, "1.1");
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, remote);         // 7

            assertEquals(List.of(5L, 6L, 7L), observer.takeGenerations(3), "no gap and no duplicate");
            assertTrue(observer.events.stream().noneMatch(event -> event instanceof Task));
        }
    }

    @Test
    void aBatchCommittedButNotYetTappedAtTheSnapshotReadIsServedByTheSnapshotAndNeverRepeated() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5
            AtomicReference<CommittedTaskBatch> late = new AtomicReference<>();
            rig.store.beforeRead.set(() -> late.set(rig.commit(TASK_STATE_WORKING))); // 6 is stored, not yet published

            Collector observer = rig.observe(4L, "1.1");
            rig.processor.deliverCommittedBatch(rig.mainQueue, late.get(), false);   // the slow writer publishes 6
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 7

            assertEquals(List.of(6L, 7L), observer.takeGenerations(2),
                    "the log lacks generation 6, so the snapshot at 6 serves the cursor and the late copy is dropped");
            assertInstanceOf(Task.class, observer.events.get(0));
        }
    }

    @Test
    void aSubscriberThatAttachesWhileABatchIsTappedButNotYetDistributedSeesItOnce() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5
            AtomicReference<Collector> attached = new AtomicReference<>();
            // Registered after the replay log, so the log already holds the batch when this runs.
            rig.processor.addCommittedBatchListener(batch -> {
                if (batch.generationPositions().contains(6L) && attached.get() == null) {
                    attached.set(rig.observe(4L, "1.1"));
                }
            });

            rig.commitAndPublish(TASK_STATE_WORKING, false);                 // 6: tapped, then distributed
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 7

            Collector observer = attached.get();
            assertNotNull(observer, "the observer attached from inside the tap");
            assertEquals(List.of(5L, 6L, 7L), observer.takeGenerations(3), "6 is replayed and its live copy dropped");
            assertTrue(observer.events.stream().noneMatch(event -> event instanceof Task));
        }
    }

    @Test
    void aTerminalCommitBeforeTheSnapshotReadRejectsTheCursorAndLeavesNothingBehind() {
        for (boolean published : List.of(false, true)) {
            try (Rig rig = new Rig()) {
                rig.save(4, TASK_STATE_WORKING);
                rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);      // 5
                rig.store.beforeRead.set(() -> {
                    if (published) {
                        rig.commitAndPublish(TASK_STATE_COMPLETED, false);
                    } else {
                        rig.commit(TASK_STATE_COMPLETED);
                    }
                });

                assertThrows(UnsupportedOperationError.class, () -> rig.observe(4L, "1.1"));

                assertEquals(1, rig.queueManager.getActiveChildQueueCount(TASK_ID), "no observing child may remain");
                assertEquals(0, rig.reconciler.activeObservationCount());
                assertFalse(rig.reconciler.isScheduled());
            }
        }
    }

    // ---- R2: a retained cursor resumes strictly after it ----

    @Test
    void aRetainedCursorReplaysOnlyWhatFollowsItWithoutAnOpeningTask() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5
            rig.commitAndPublish(TASK_STATE_WORKING, false);                 // 6
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 7

            Collector observer = rig.observe(5L, "1.1");

            assertEquals(List.of(6L, 7L), observer.takeGenerations(2), "strictly after the cursor");
        }
    }

    @Test
    void liveExchangeRetainedCursorUsesTheCoordinatedReplayAttachment() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5
            rig.commitAndPublish(TASK_STATE_WORKING, false);                 // 6
            ServerCallContext context = rig.context("1.1");

            try (var exchange = rig.handler.onOpenLiveExchange(context)) {
                var result = exchange.open(LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, 4L, null)));
                Collector observer = rig.collect(exchange.observation(), context);
                rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);      // 7

                assertEquals(TASK_ID, result.taskId());
                assertNull(result.baseline(), "a retained cursor already has the prior task state");
                assertEquals(6, result.generation());
                assertEquals(List.of(5L, 6L, 7L), observer.takeGenerations(3));
                assertTrue(observer.events.stream().noneMatch(event -> event instanceof Task));
            }
        }
    }

    @Test
    void liveExchangeUnavailableCursorFallsBackToTheSnapshotThenLaterEvents() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5
            rig.commitAndPublish(TASK_STATE_WORKING, false);                 // 6
            rig.clock.addAndGet(Duration.ofMinutes(10).toNanos());
            ServerCallContext context = rig.context("1.1");

            try (var exchange = rig.handler.onOpenLiveExchange(context)) {
                var result = exchange.open(LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, 4L, null)));
                Collector observer = rig.collect(exchange.observation(), context);
                rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);      // 7

                assertEquals(6, result.generation());
                assertEquals(6, result.baseline().generation());
                assertEquals(List.of(6L, 7L), observer.takeGenerations(2));
                assertInstanceOf(Task.class, observer.events.get(0));
            }
        }
    }

    @Test
    void aCursorAtTheHeadSendsNothingUntilTheNextCommit() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5

            Collector observer = rig.observe(5L, "1.1");
            rig.commitAndPublish(TASK_STATE_WORKING, false);                 // 6

            assertEquals(List.of(6L), observer.takeGenerations(1), "the first event is the next commit, not a Task");
        }
    }

    // ---- R3: an unavailable cursor gets a replacement snapshot at its stored generation ----

    @Test
    void anExpiredCursorGetsTheSnapshotThenLaterEvents() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5
            rig.commitAndPublish(TASK_STATE_WORKING, false);                 // 6
            rig.clock.addAndGet(Duration.ofMinutes(10).toNanos());           // retention elapsed

            Collector observer = rig.observe(4L, "1.1");
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 7

            assertEquals(List.of(6L, 7L), observer.takeGenerations(2), "snapshot at 6, then only the later event");
            assertInstanceOf(Task.class, observer.events.get(0));
        }
    }

    @Test
    void aCursorThisNodeNeverSawBecauseItRestartedGetsTheSnapshot() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5
            rig.log.clear();                                                 // a restart empties the in-memory log

            Collector observer = rig.observe(4L, "1.1");
            rig.commitAndPublish(TASK_STATE_WORKING, false);                 // 6

            assertEquals(List.of(5L, 6L), observer.takeGenerations(2));
            assertInstanceOf(Task.class, observer.events.get(0));
        }
    }

    @Test
    void aCursorAboveTheHeadGetsTheSnapshotAtTheStoredGeneration() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5

            Collector observer = rig.observe(99L, "1.1");

            assertEquals(List.of(5L), observer.takeGenerations(1));
            assertInstanceOf(Task.class, observer.events.get(0));
        }
    }

    @Test
    void aNegativeCursorGetsTheSnapshot() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5

            Collector observer = rig.observe(-1L, "1.1");

            assertEquals(List.of(5L), observer.takeGenerations(1));
            assertInstanceOf(Task.class, observer.events.get(0));
        }
    }

    @Test
    void withoutAReplayLogACursorStartsFromTheSnapshot() throws Exception {
        try (Rig rig = new Rig(Mode.NO_LOG)) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5
            rig.commitAndPublish(TASK_STATE_WORKING, false);                 // 6

            Collector observer = rig.observe(4L, "1.1");

            assertEquals(List.of(6L), observer.takeGenerations(1));
            assertInstanceOf(Task.class, observer.events.get(0));
        }
    }

    @Test
    void aStoreWithoutAnAuthoritativeGenerationStartsACursorFromTheSnapshot() throws Exception {
        try (Rig rig = new Rig(Mode.PLAIN_STORE)) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5

            Collector observer = rig.observe(4L, "1.1");

            assertEquals(List.of(5L), observer.takeGenerations(1));
            assertInstanceOf(Task.class, observer.events.get(0));
        }
    }

    @Test
    void anObserverWithNoConfiguredReconcilerStillReplaysThroughItsOwnDefault() throws Exception {
        try (Rig rig = new Rig(Mode.NO_RECONCILER)) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5
            rig.commitAndPublish(TASK_STATE_WORKING, false);                 // 6

            Collector observer = rig.observe(4L, "1.1");
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 7

            assertEquals(List.of(5L, 6L, 7L), observer.takeGenerations(3));
            assertTrue(observer.events.stream().noneMatch(event -> event instanceof Task));
        }
    }

    @Test
    void withoutACursorTheObservationIsExactlyTheSubscriptionWithItsOpeningTask() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5

            Collector observer = rig.observe(null, "1.1");
            rig.commitAndPublish(TASK_STATE_WORKING, false);                 // 6

            assertEquals(List.of(5L, 6L), observer.takeGenerations(2));
            assertInstanceOf(Task.class, observer.events.get(0));
            Collector subscribed = rig.subscribe("1.1");
            assertEquals(List.of(6L), subscribed.takeGenerations(1));
        }
    }

    // ---- R4 (handler leg): the replay must fit the observer buffer, and nothing stays charged ----

    @Test
    void aCancelledReplayObservationIsDetachedAndLeavesNothingBehind() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5
            rig.commitAndPublish(TASK_STATE_WORKING, false);                 // 6
            Collector observer = rig.observe(4L, "1.1");
            assertEquals(List.of(5L, 6L), observer.takeGenerations(2));
            assertEquals(1, rig.reconciler.activeObservationCount());

            observer.cancel();
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 7 wakes the cancelled consumer

            Awaitility.await().atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                    .until(() -> rig.queueManager.getActiveChildQueueCount(TASK_ID) == 1
                            && rig.reconciler.activeObservationCount() == 0);
            assertFalse(rig.reconciler.isScheduled());
        }
    }

    // ---- R5: terminal ----

    @Test
    void aTerminalTaskIsRejectedEvenWithACursor() {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_COMPLETED, false);               // 5, terminal

            assertThrows(UnsupportedOperationError.class, () -> rig.observe(4L, "1.1"));

            assertEquals(1, rig.queueManager.getActiveChildQueueCount(TASK_ID), "no observing child may remain");
            assertEquals(0, rig.reconciler.activeObservationCount());
            assertEquals(0, rig.log.retainedEvents(TASK_ID), "a terminal batch is not retained");
        }
    }

    @Test
    void aTerminalCommitArrivingAfterTheReplayIsDeliveredAndEndsTheStream() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5
            Collector observer = rig.observe(4L, "1.1");
            rig.commitAndPublish(TASK_STATE_COMPLETED, false);               // 6, terminal

            assertEquals(List.of(5L, 6L), observer.takeGenerations(2));
            assertTrue(observer.completed.await(WAIT_SECONDS, TimeUnit.SECONDS), "the terminal event ends the stream");
            assertEquals(0, rig.log.retainedEvents(TASK_ID), "the finished task's log is dropped");
            assertEquals(0, rig.reconciler.activeObservationCount());
        }
    }

    // ---- R6: replay reads; it never mutates, notifies or replicates ----

    @Test
    void replayCreatesNoMutationWebhookReplicationOrGeneration() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5
            rig.commitAndPublish(TASK_STATE_WORKING, false);                 // 6
            assertFalse(rig.pushes.isEmpty(), "local commits do dispatch a webhook, so the check below can fail");
            assertFalse(rig.replications.isEmpty(), "local commits do reach the replication hook, so it can fail too");
            TaskSnapshot before = rig.store.readSnapshot(TASK_ID);
            int pushesBefore = rig.pushes.size();
            int replicationsBefore = rig.replications.size();

            Collector observer = rig.observe(4L, "1.1");
            assertEquals(List.of(5L, 6L), observer.takeGenerations(2));
            Collector snapshotObserver = rig.observe(99L, "1.1");
            assertEquals(List.of(6L), snapshotObserver.takeGenerations(1));

            assertEquals(before, rig.store.readSnapshot(TASK_ID), "same task, generation and revision");
            assertEquals(pushesBefore, rig.pushes.size(), "no webhook from replay");
            assertEquals(replicationsBefore, rig.replications.size(), "no replication from replay");
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 7: the next generation is still 7
            assertEquals(List.of(7L), observer.takeGenerations(1));
        }
    }

    // ---- R8: older protocol views ----

    @Test
    void anOlderViewReplaysOnlyWhatItCanSeeAndHiddenGenerationsStillAdvanceAccounting() throws Exception {
        for (String version : List.of("0.3", "1.0")) {
            try (Rig rig = new Rig()) {
                rig.save(4, TASK_STATE_WORKING);
                rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);      // 5
                rig.commitMessageUpdateAndPublish();                         // 6, hidden from the older view
                rig.commitAndPublish(TASK_STATE_WORKING, false);             // 7

                Collector older = rig.observe(4L, version);
                Collector canonical = rig.observe(4L, "1.1");
                rig.commitMessageUpdateAndPublish();                         // 8, hidden
                rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);      // 9

                assertEquals(List.of(5L, 6L, 7L, 8L, 9L), canonical.takeGenerations(5));
                List<StreamingEventKind> seen = older.take(3);
                assertTrue(seen.stream().allMatch(event -> event instanceof TaskStatusUpdateEvent),
                        version + " sees no message updates and no opening Task");
                assertEquals(List.of(0L, 0L, 0L), seen.stream().map(ObserveTaskReplayTest::generationOf).toList(),
                        version + " events carry no generation");
                assertNull(older.failure.get(), "hidden generations 6 and 8 must not look like a gap");
                assertEquals(2, rig.reconciler.activeObservationCount());
            }
        }
    }

    @Test
    void anOlderViewWithAnUnavailableCursorStartsFromTheProjectedSnapshot() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5

            Collector older = rig.observe(99L, "0.3");

            Task opening = assertInstanceOf(Task.class, older.take(1).get(0));
            assertEquals(0, opening.generation(), "an older view never carries the generation");
            assertEquals(TASK_STATE_INPUT_REQUIRED, opening.status().state());
        }
    }

    // ---- authorization on every leg ----

    @Test
    void aDeniedCursorAttachFailsBeforeAnyReplayOrQueueTap() {
        try (Rig rig = new Rig(Mode.DENYING)) {
            rig.save(4, TASK_STATE_WORKING);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED, false);          // 5, retained in the log
            assertEquals(1, rig.log.retainedEvents(TASK_ID));

            assertThrows(TaskNotFoundError.class, () -> rig.observe(4L, "1.1"));

            assertEquals(1, rig.queueManager.getActiveChildQueueCount(TASK_ID), "no child was tapped");
            assertEquals(0, rig.reconciler.activeObservationCount());
            assertEquals(List.of(TaskOperation.SUBSCRIBE_TO_TASK), rig.deniedOperations);
        }
    }

    @Test
    void anUnknownTaskIsNotFoundWithACursor() {
        try (Rig rig = new Rig()) {
            assertThrows(TaskNotFoundError.class, () -> rig.observe(4L, "1.1"));
        }
    }

    // ---- helpers ----

    private static long generationOf(Event event) {
        if (event instanceof Task task) {
            return task.generation();
        }
        if (event instanceof TaskStatusUpdateEvent update) {
            return update.generation();
        }
        if (event instanceof TaskMessageUpdateEvent update) {
            return update.generation();
        }
        return -1;
    }

    private static Task saved(long generation, TaskState state) {
        return Task.builder().id(TASK_ID).contextId(CONTEXT_ID).status(new TaskStatus(state)).generation(generation)
                .history(List.of()).artifacts(List.of()).build();
    }

    private enum Mode {
        STANDARD, NO_LOG, NO_RECONCILER, PLAIN_STORE, DENYING
    }

    private static final class Rig implements AutoCloseable {

        private final AtomicLong clock = new AtomicLong(START_NANOS);
        private final RacingStore store = new RacingStore();
        private final MainEventBus bus = new MainEventBus();
        private final InMemoryQueueManager queueManager = new InMemoryQueueManager(store, bus);
        private final List<Event> pushes = new CopyOnWriteArrayList<>();
        private final List<Event> replications = new CopyOnWriteArrayList<>();
        private final List<TaskOperation> deniedOperations = new CopyOnWriteArrayList<>();
        private final MainEventBusProcessor processor = new MainEventBusProcessor(bus, store,
                (event, snapshot) -> {
                    pushes.add(event);
                    return true;
                }, queueManager);
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final TaskMutationAuthority authority = new TaskMutationAuthority(store);
        private final CommittedEventLog log = new CommittedEventLog(
                new CommittedEventLog.Limits(128, 2L * 1024 * 1024, 64L * 1024 * 1024, 16, Duration.ofMinutes(10)), clock::get,
                event -> 100L);
        private final PublicationReconciler reconciler;
        private final EventQueue.MainQueue mainQueue;
        private final EventQueue keepAlive;
        private final RequestHandler handler;
        private final List<Collector> collectors = new ArrayList<>();

        private Rig() {
            this(Mode.STANDARD);
        }

        private Rig(Mode mode) {
            ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
            ScheduledFuture<?> scheduled = mock(ScheduledFuture.class);
            doReturn(scheduled).when(scheduler)
                    .scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
            reconciler = new PublicationReconciler(PublicationReconciler.Limits.DEFAULTS,
                    id -> CompletableFuture.completedFuture(
                            OptionalLong.of(TaskManager.readAuthoritativeTask(store, id).generation())),
                    clock::get, scheduler, event -> 100L);
            processor.setPushNotificationExecutor(Runnable::run);
            mainQueue = (EventQueue.MainQueue) EventQueue.builder(bus)
                    .taskId(TASK_ID)
                    .taskStateProvider(store)
                    .hook(item -> replications.add(item.getEvent()))
                    .build();
            queueManager.add(TASK_ID, mainQueue);
            keepAlive = mainQueue.tap();
            DefaultRequestHandler.Builder builder = DefaultRequestHandler.builder()
                    .agentExecutor(new AgentExecutor() {
                        @Override
                        public void execute(RequestContext context, AgentEmitter emitter) throws A2AError {
                        }

                        @Override
                        public void cancel(RequestContext context, AgentEmitter emitter) throws A2AError {
                        }
                    })
                    .taskStore(mode == Mode.PLAIN_STORE ? new PlainStore(store) : store)
                    .queueManager(queueManager)
                    .pushConfigStore(new InMemoryPushNotificationConfigStore())
                    .mainEventBusProcessor(processor)
                    .executor(executor)
                    .eventConsumerExecutor(executor)
                    .authorizationRequired(mode == Mode.DENYING);
            if (mode != Mode.NO_RECONCILER && mode != Mode.PLAIN_STORE) {
                builder.publicationReconciler(reconciler);
            }
            builder.committedEventLog(mode == Mode.NO_LOG ? null : log);
            if (mode == Mode.DENYING) {
                builder.authorizationProvider(new DenyingProvider(deniedOperations));
            }
            handler = builder.build();
        }

        private void save(long generation, TaskState state) {
            store.save(saved(generation, state), false);
        }

        private ServerCallContext context(String version) {
            return new ServerCallContext(new TestUser(), Map.of(), Set.of(), version);
        }

        /** Observes as a transport does: the handler publishes canonical events and the version policy projects them. */
        private Collector observe(@Nullable Long cursor, String version) throws A2AError {
            ServerCallContext context = context(version);
            return collect(handler.onObserveTask(new ObserveTaskParams(TASK_ID, cursor, null), context), context);
        }

        private Collector subscribe(String version) throws A2AError {
            ServerCallContext context = context(version);
            return collect(handler.onSubscribeToTask(new TaskIdParams(TASK_ID), context),
                    context);
        }

        private Collector collect(Flow.Publisher<StreamingEventKind> publisher, ServerCallContext context) {
            Collector collector = new Collector();
            VersionedOutputProjector.projectStream(publisher, context.getVersionPolicy()).subscribe(collector);
            collector.disconnect = context::invokeEventConsumerCancelCallback;
            collectors.add(collector);
            return collector;
        }

        private CommittedTaskBatch commit(TaskState state) {
            CommittedMutation mutation = authority.mutate(TASK_ID, current -> TaskMutationPlanner.planStatus(
                    Objects.requireNonNull(current), TaskStatusUpdateEvent.builder().taskId(TASK_ID)
                            .contextId(CONTEXT_ID).status(new TaskStatus(state)).build()));
            return new CommittedTaskBatch(mutation.snapshot(), mutation.events());
        }

        private void commitAndPublish(TaskState state, boolean remote) {
            processor.deliverCommittedBatch(mainQueue, commit(state), remote);
        }

        /** A message update is a generation the 0.3 and 1.0 views never show. */
        private void commitMessageUpdateAndPublish() {
            CommittedMutation mutation = authority.mutate(TASK_ID, current -> {
                Task task = Objects.requireNonNull(current).task();
                long generation = task.generation() + 1;
                Message update = new Message(Message.Role.ROLE_AGENT, List.of(new TextPart("update")),
                        "update-" + generation, CONTEXT_ID, TASK_ID, null, null, null);
                return new MutationPlan(Task.builder(task).generation(generation).build(),
                        List.of(new TaskMessageUpdateEvent(TASK_ID, CONTEXT_ID, update, null, generation)), true);
            });
            processor.deliverCommittedBatch(mainQueue, new CommittedTaskBatch(mutation.snapshot(),
                    mutation.events()), false);
        }

        @Override
        public void close() {
            collectors.forEach(Collector::cancel);
            reconciler.close();
            try {
                queueManager.close(TASK_ID);
            } catch (NoTaskQueueException alreadyClosed) {
                // The last observer already closed the queue.
            }
            executor.shutdownNow();
        }
    }

    /** A store that runs a hook once, after the reader attached its sink and before it reads the snapshot. */
    private static final class RacingStore extends InMemoryTaskStore {

        private final AtomicReference<Runnable> beforeRead = new AtomicReference<>();

        @Override
        public TaskSnapshot readSnapshot(String taskId) {
            Runnable hook = beforeRead.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            return Objects.requireNonNull(super.readSnapshot(taskId));
        }
    }

    /** A task store that is not an authoritative one: reads are plain, so a cursor has no head to attach against. */
    private static final class PlainStore implements TaskStore {

        private final InMemoryTaskStore delegate;

        private PlainStore(InMemoryTaskStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public void save(Task task, boolean isReplicated) {
            delegate.save(task, isReplicated);
        }

        @Override
        public @Nullable Task get(String taskId) {
            return delegate.get(taskId);
        }

        @Override
        public void delete(String taskId) {
            delegate.delete(taskId);
        }

        @Override
        public ListTasksResult list(ListTasksParams params, @Nullable ServerCallContext context) {
            return delegate.list(params, context);
        }
    }

    private static final class DenyingProvider implements TaskAuthorizationProvider {

        private final List<TaskOperation> denied;

        private DenyingProvider(List<TaskOperation> denied) {
            this.denied = denied;
        }

        @Override
        public boolean checkRead(ServerCallContext context, String taskId, TaskOperation operation) {
            denied.add(operation);
            return false;
        }

        @Override
        public boolean checkWrite(ServerCallContext context, String taskId, TaskOperation operation) {
            return false;
        }

        @Override
        public boolean checkCreate(ServerCallContext context, TaskOperation operation) {
            return false;
        }

        @Override
        public boolean isTaskRecorded(String taskId) {
            return true;
        }

        @Override
        public void recordOwnership(ServerCallContext context, String taskId, TaskOperation operation) {
        }
    }

    private static final class Collector implements Flow.Subscriber<StreamingEventKind> {

        private final List<StreamingEventKind> events = new CopyOnWriteArrayList<>();
        private final LinkedBlockingQueue<StreamingEventKind> arrivals = new LinkedBlockingQueue<>();
        private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        private final CountDownLatch completed = new CountDownLatch(1);
        private final CountDownLatch closedLatch = new CountDownLatch(1);
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private volatile Flow.@Nullable Subscription subscription;
        private volatile @Nullable Runnable disconnect;

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(StreamingEventKind event) {
            events.add(event);
            arrivals.add(event);
        }

        @Override
        public void onError(Throwable throwable) {
            failure.set(throwable);
            closedLatch.countDown();
        }

        @Override
        public void onComplete() {
            completed.countDown();
            closedLatch.countDown();
        }

        private void cancel() {
            Flow.Subscription current = subscription;
            Runnable transportDisconnect = disconnect;
            if (transportDisconnect != null && cancelled.compareAndSet(false, true)) {
                transportDisconnect.run();
            }
            if (current != null) {
                current.cancel();
            }
        }

        private List<StreamingEventKind> take(int count) throws InterruptedException {
            List<StreamingEventKind> taken = new ArrayList<>();
            for (int index = 0; index < count; index++) {
                StreamingEventKind next = arrivals.poll(WAIT_SECONDS, TimeUnit.SECONDS);
                assertNotNull(next, "expected event " + (index + 1) + " of " + count + " but got " + taken);
                taken.add(next);
            }
            return taken;
        }

        private List<Long> takeGenerations(int count) throws InterruptedException {
            return take(count).stream().map(ObserveTaskReplayTest::generationOf).toList();
        }
    }

    private record TestUser() implements User {

        @Override
        public boolean isAuthenticated() {
            return true;
        }

        @Override
        public String getUsername() {
            return "replay-user";
        }
    }
}
