package org.a2aproject.sdk.server.apps.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.ObservationEnd;
import org.a2aproject.sdk.client.ObservationUpdate;
import org.a2aproject.sdk.client.TaskObservation;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * P4-T07 public-client scenarios for cursor observation and mixed-version delivery: trace rows R2, R3, R5, R7 and R8
 * of the Phase 4 plan. The L1 long-poll scenario lives in {@link LongPollScenarios} and is not repeated here.
 */
public abstract class CursorPaginationScenarios extends LongPollScenarioSupport {

    /** The same recovery bound the Phase 3 lost-publication scenario asserts against the shortened test profile. */
    private static final long RECOVERY_BOUND_MILLIS = 15_000;

    protected abstract void commitWithoutPublication(Task task);

    protected abstract OldVersionObserver<?> observeUnderFiniteDemand(String version, String taskId) throws Exception;

    protected static final class ObservationCollector implements Flow.Subscriber<ObservationUpdate> {
        public final List<ObservationUpdate> updates = new CopyOnWriteArrayList<>();
        public final AtomicReference<Throwable> error = new AtomicReference<>();
        public final CountDownLatch completed = new CountDownLatch(1);
        private Flow.Subscription subscription;

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(ObservationUpdate item) {
            updates.add(item);
        }

        @Override
        public void onError(Throwable throwable) {
            error.set(throwable);
            completed.countDown();
        }

        @Override
        public void onComplete() {
            completed.countDown();
        }

        public boolean awaitUpdates(int count, long timeoutMillis) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (updates.size() < count && error.get() == null && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            return updates.size() >= count;
        }

        /** The largest generation stamped on a delivered event, or -1 if nothing was delivered. */
        public long maxGeneration() {
            return updates.stream().mapToLong(update -> generationOf(update.event())).max().orElse(-1);
        }

        public boolean awaitGeneration(long generation, long timeoutMillis) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (maxGeneration() < generation && error.get() == null && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            return maxGeneration() >= generation;
        }

        /** Generations of the delivered events from {@code fromIndex}, in delivery order. */
        public List<Long> generationsFrom(int fromIndex) {
            List<ObservationUpdate> copy = List.copyOf(updates);
            return copy.subList(fromIndex, copy.size()).stream()
                    .map(update -> generationOf(update.event())).toList();
        }
    }

    /** The generation stamped on a streamed event or task; -1 for an event that carries none. */
    protected static long generationOf(@Nullable StreamingEventKind event) {
        if (event instanceof Task task) {
            return task.generation();
        }
        if (event instanceof TaskStatusUpdateEvent status) {
            return status.generation();
        }
        if (event instanceof TaskArtifactUpdateEvent artifact) {
            return artifact.generation();
        }
        if (event instanceof TaskMessageUpdateEvent message) {
            return message.generation();
        }
        return -1;
    }

    private static boolean isTerminal(@Nullable StreamingEventKind event) {
        if (event instanceof Task task) {
            return task.status().state().isFinal();
        }
        return event instanceof TaskStatusUpdateEvent status && status.status().state().isFinal();
    }

    protected static void assertOrderedAbove(List<Long> generations, long floor, String what) {
        long previous = floor;
        for (long generation : generations) {
            assertTrue(generation > floor, what + ": every generation must be above " + floor + ": " + generations);
            assertTrue(generation >= previous, what + ": generations must not go backwards: " + generations);
            previous = generation;
        }
    }

    // ---- R2: retained cursor replays strictly after cursor, no opening Task, then live ----

    @Test
    public void retainedCursorReplaysStrictlyAfterCursorWithoutOpeningTaskThenLive() throws Exception {
        Task base = createWorkingTask();
        long cursor = base.generation();
        Outcome m1 = observe(open("1.1", false, false), input(base, "r2-m1", "phase3:work", null));
        assertNull(m1.failure(), String.valueOf(m1.failure()));
        Task afterM1 = storedTask(base.id());
        assertNotNull(afterM1);
        long head = afterM1.generation();
        assertTrue(head > cursor, "the first mutation must advance the task past the cursor");

        Client observerClient = open("1.1", true, false);
        TaskObservation observation = observerClient.observeTask(new ObserveTaskParams(base.id(), cursor, null), null);
        ObservationCollector collector = new ObservationCollector();
        observation.updates().subscribe(collector);
        observation.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertTrue(collector.awaitGeneration(head, 5000), "the replay must reach the head generation " + head);
        int replayed = collector.updates.size();
        for (ObservationUpdate update : collector.updates) {
            assertFalse(update.event() instanceof Task, "a retained cursor must not emit an opening Task: "
                    + update.event());
        }
        assertOrderedAbove(collector.generationsFrom(0), cursor, "replay");
        assertEquals(head, collector.maxGeneration(), "the replay must stop at the head the observation attached at");

        // Live update: later than everything replayed.
        Outcome m2 = observe(open("1.1", false, false), input(base, "r2-m2", "phase3:work", null));
        assertNull(m2.failure(), String.valueOf(m2.failure()));
        Task afterM2 = storedTask(base.id());
        assertNotNull(afterM2);
        assertTrue(afterM2.generation() > head, "the second mutation must advance the task");

        assertTrue(collector.awaitGeneration(afterM2.generation(), 5000), "the live update must arrive");
        assertTrue(collector.updates.size() > replayed, "live events must follow the replayed ones");
        for (ObservationUpdate update : collector.updates) {
            assertFalse(update.event() instanceof Task, "live events must not be Task snapshots: " + update.event());
        }
        assertOrderedAbove(collector.generationsFrom(0), cursor, "replay then live");
        assertEquals(afterM2.generation(), collector.maxGeneration());

        observation.close();
    }

    // ---- R3: cursor above head falls back to a replacement snapshot at the stored generation ----

    @Test
    public void cursorAboveHeadFallsBackToReplacementSnapshotAtStoredGenerationThenLive() throws Exception {
        Task base = createWorkingTask();
        Outcome m1 = observe(open("1.1", false, false), input(base, "r3-m1", "phase3:work", null));
        assertNull(m1.failure(), String.valueOf(m1.failure()));
        Task current = storedTask(base.id());
        assertNotNull(current);
        long cursor = current.generation() + 1000;

        Client observerClient = open("1.1", true, false);
        TaskObservation observation = observerClient.observeTask(new ObserveTaskParams(base.id(), cursor, null), null);
        ObservationCollector collector = new ObservationCollector();
        observation.updates().subscribe(collector);
        observation.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertTrue(collector.awaitUpdates(1, 5000), "the snapshot must arrive");
        Task snapshot = assertInstanceOf(Task.class, collector.updates.get(0).event(),
                "a cursor above the head must fall back to an opening Task");
        assertEquals(current.generation(), snapshot.generation(), "the snapshot is at the stored generation");
        assertEquals(1, collector.updates.size(), "nothing but the snapshot before a later mutation");

        Outcome m2 = observe(open("1.1", false, false), input(base, "r3-m2", "phase3:work", null));
        assertNull(m2.failure(), String.valueOf(m2.failure()));
        Task afterM2 = storedTask(base.id());
        assertNotNull(afterM2);
        assertTrue(afterM2.generation() > current.generation());

        assertTrue(collector.awaitGeneration(afterM2.generation(), 5000), "the live update must arrive");
        assertOrderedAbove(collector.generationsFrom(1), current.generation(), "live after the snapshot");
        for (ObservationUpdate update : List.copyOf(collector.updates).subList(1, collector.updates.size())) {
            assertFalse(update.event() instanceof Task, "live events must not be Task snapshots: " + update.event());
        }
        observation.close();
    }

    // ---- R5: terminal rejection / terminal during an attached observation ----

    @Test
    public void alreadyTerminalTaskRejectsCursorObservationWithUnsupportedOperation() throws Exception {
        Task base = createWorkingTask();
        Outcome done = observe(open("1.1", false, false), input(base, "r5-done", "phase3:artifacts-complete", null));
        assertNull(done.failure(), String.valueOf(done.failure()));
        Task stored = storedTask(base.id());
        assertNotNull(stored);
        assertTrue(stored.status().state().isFinal(), "the task must be terminal");

        Client client = open("1.1", true, false);
        TaskObservation observation = client.observeTask(new ObserveTaskParams(base.id(), base.generation(), null), null);
        ExecutionException ex = assertThrows(ExecutionException.class, () ->
                observation.ready().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertTypedFailure(ex, UnsupportedOperationError.class, "terminal");
        observation.close();
    }

    @Test
    public void terminalEventAfterCursorAttachDeliversTerminalThenCompletes() throws Exception {
        Task base = createWorkingTask();
        long cursor = base.generation();
        Outcome m1 = observe(open("1.1", false, false), input(base, "r5-m1", "phase3:work", null));
        assertNull(m1.failure(), String.valueOf(m1.failure()));

        Client client = open("1.1", true, false);
        TaskObservation observation = client.observeTask(new ObserveTaskParams(base.id(), cursor, null), null);
        ObservationCollector collector = new ObservationCollector();
        observation.updates().subscribe(collector);
        observation.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
        Task afterM1 = storedTask(base.id());
        assertNotNull(afterM1);
        assertTrue(collector.awaitGeneration(afterM1.generation(), 5000), "the replay must arrive first");
        int beforeTerminal = collector.updates.size();

        Outcome done = observe(open("1.1", false, false), input(base, "r5-done", "phase3:artifacts-complete", null));
        assertNull(done.failure(), String.valueOf(done.failure()));
        Task stored = storedTask(base.id());
        assertNotNull(stored);
        assertTrue(stored.status().state().isFinal(), "the task must be terminal");

        ObservationEnd end = observation.completion().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertEquals(ObservationEnd.Kind.COMPLETED, end.kind(), String.valueOf(end.cause()));
        assertTrue(collector.updates.size() > beforeTerminal, "the terminal events must arrive before completion");
        assertOrderedAbove(collector.generationsFrom(0), cursor, "replay then terminal");
        assertEquals(stored.generation(), collector.maxGeneration(), "the stream ends at the terminal generation");
        assertNotNull(end.finalView().task());
        assertTrue(end.finalView().task().status().state().isFinal(), "the final view must be terminal");
        observation.close();
    }

    // ---- R7: lost terminal publication ends the observation within the bound ----

    @Test
    public void lostTerminalPublicationEndsObservationWithinBoundAndGetTaskShowsTerminal() throws Exception {
        Task base = createWorkingTask();
        Client client = open("1.1", true, false);
        TaskObservation observation = client.observeTask(new ObserveTaskParams(base.id(), null, null), null);
        ObservationCollector collector = new ObservationCollector();
        observation.updates().subscribe(collector);
        observation.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);

        Task current = storedTask(base.id());
        assertNotNull(current);
        Task terminal = Task.builder(current)
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED))
                .generation(current.generation() + 1)
                .build();
        long lostAt = System.nanoTime();
        commitWithoutPublication(terminal);

        // The test profile shortens the recovery bounds, as for the Phase 3 lost-publication scenario.
        ObservationEnd end = observation.completion().toCompletableFuture().get(20, TimeUnit.SECONDS);
        long closedAfterMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lostAt);
        assertTrue(closedAfterMillis < RECOVERY_BOUND_MILLIS, "closed after " + closedAfterMillis + " ms");
        // Recorded in the test output so a run states which branch it took (P4-T08, R7).
        System.out.println("P4-R7 branch " + transportProtocol() + ": " + (end.kind() == ObservationEnd.Kind.COMPLETED
                ? "replayed terminal" : "InternalError mentioning GetTask") + " after " + closedAfterMillis + " ms");
        if (end.kind() == ObservationEnd.Kind.COMPLETED) {
            assertNotNull(end.finalView().task());
            assertTrue(end.finalView().task().status().state().isFinal(), "a recovered observation shows the terminal");
        } else {
            // The documented bounded close: the client resynchronizes with GetTask, and a lost final state is never
            // invented.
            assertEquals(ObservationEnd.Kind.FAILED, end.kind(), String.valueOf(end.cause()));
            assertTypedFailure(end.cause(), org.a2aproject.sdk.spec.InternalError.class, "GetTask");
            assertFalse(collector.updates.stream().anyMatch(update -> isTerminal(update.event())),
                    "the lost final state is never invented: " + collector.updates);
        }
        Task read = open("1.1", false, true).getTask(TaskQueryParams.builder().id(base.id()).build(), null);
        assertEquals(TaskState.TASK_STATE_COMPLETED, read.status().state(), "GetTask must show the committed terminal");
        observation.close();
    }

    // ---- R8: mixed version observers on the same task ----

    @Test
    public void mixedVersionObserversOnSameTaskSeeTheSameUpdatesAndCursorIsRejectedForOlderVersions() throws Exception {
        Task base = createWorkingTask();
        long cursor = base.generation();

        // 1.0 client rejects a cursor locally, before any I/O
        Client client10 = open("1.0", true, false);
        assertThrows(A2AClientException.class, () ->
                client10.observeTask(new ObserveTaskParams(base.id(), cursor, null), null));

        // 1.1 observer with a cursor at the head: nothing to replay, then live
        Client client11 = open("1.1", true, false);
        TaskObservation obs11 = client11.observeTask(new ObserveTaskParams(base.id(), cursor, null), null);
        ObservationCollector collector11 = new ObservationCollector();
        obs11.updates().subscribe(collector11);

        // 1.0 subscriber without a cursor, and 0.3 observer under finite demand, both open with the task
        OldVersionObserver<?> observer10 = observeUnderFiniteDemand("1.0", base.id());
        OldVersionObserver<?> observer03 = observeUnderFiniteDemand("0.3", base.id());
        try {
            assertTrue(observer10.awaitFrames(1, 5), "1.0 observer must receive the opening task");
            assertTrue(observer03.awaitFrames(1, 5), "0.3 observer must receive the opening task");
            assertEquals("task", observer10.frames().get(0).kind());
            assertEquals("task", observer03.frames().get(0).kind());

            Outcome m = observe(open("1.1", false, false), input(base, "r8-m1", "phase3:work", null));
            assertNull(m.failure(), String.valueOf(m.failure()));
            Task after = storedTask(base.id());
            assertNotNull(after);
            assertTrue(after.generation() > cursor);

            // A cursor at the head opens with no frame, so the observation is ready only with the first live event.
            obs11.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(collector11.awaitGeneration(after.generation(), 5000), "1.1 observer must reach the new head");
            assertOrderedAbove(collector11.generationsFrom(0), cursor, "1.1 observer");
            for (ObservationUpdate update : collector11.updates) {
                assertFalse(update.event() instanceof Task, "a cursor at the head opens without a Task");
            }

            // The older observers see the same status and artifact updates, in the same order. Their contracts do
            // not carry generations and message updates, which are filtered.
            List<String> kinds11 = collector11.updates.stream()
                    .map(update -> update.event() instanceof TaskStatusUpdateEvent ? "status"
                            : update.event() instanceof TaskArtifactUpdateEvent ? "artifact" : "other")
                    .filter(kind -> !kind.equals("other")).toList();
            assertFalse(kinds11.isEmpty(), "the mutation must produce a status or artifact update");
            assertTrue(awaitNonTaskFrames(observer10, kinds11.size()), "1.0 observer must receive the updates");
            assertTrue(awaitNonTaskFrames(observer03, kinds11.size()), "0.3 observer must receive the updates");
            List<String> kinds10 = observer10.frames().stream().filter(frame -> !frame.kind().equals("task"))
                    .map(OldVersionObserver.Frame::kind).toList();
            List<String> kinds03 = observer03.frames().stream().filter(frame -> !frame.kind().equals("task"))
                    .map(OldVersionObserver.Frame::kind).toList();
            assertEquals(kinds11, kinds10, "the 1.0 observer sees the same updates as the 1.1 observer");
            assertEquals(kinds10, kinds03, "the 0.3 observer sees the same kinds of update as the 1.0 observer");
            assertNull(observer10.failure());
            assertNull(observer03.failure());
        } finally {
            obs11.close();
            observer10.close();
            observer03.close();
        }
    }

    private static boolean awaitNonTaskFrames(OldVersionObserver<?> observer, int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (observer.frames().stream().filter(frame -> !frame.kind().equals("task")).count() >= count) {
                return true;
            }
            Thread.sleep(25);
        }
        return false;
    }
}
