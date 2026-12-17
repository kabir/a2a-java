package org.a2aproject.sdk.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TaskDecodeEvidence;
import org.a2aproject.sdk.client.transport.spi.TransportCall;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.TransportResult;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.TimelineEntry;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Client-side cursor observation and long-poll against a fake {@code VersionedClientTransport} (traces C1–C5).
 * No server and no sleeps: latches, barriers and an already-expired opening deadline drive every race.
 */
class ClientObservationCoreTest {

    private static final String TASK = "task";
    private static final String CTX = "ctx";

    // ---- C1: cursor with no baseline -------------------------------------------------------------------------

    @Test
    void cursorReplayWithoutBaselineExposesRawUpdatesAsPartialViewUntilASnapshotEstablishesOne() throws Exception {
        Fixture fixture = new Fixture("1.1", true);
        ObserveTaskParams params = new ObserveTaskParams(TASK, 4L, "tenant-a");
        ClientCallContext context = new ClientCallContext(Map.of("k", "v"), Map.of());

        TaskObservation observation = fixture.client.observeTask(params, context);
        Collector collector = Collector.attach(observation);
        fixture.source(0).publish(frame(status(5)));
        fixture.source(0).publish(frame(status(6)));

        assertSame(params, fixture.transport.observeParams.get(0), "the cursor reaches the transport untouched");
        assertSame(context, fixture.transport.observeContext.get(0));
        assertEquals(2, collector.updates.size());
        for (ObservationUpdate update : collector.updates) {
            TaskView view = update.view();
            assertEquals(ViewSync.NO_BASELINE, view.sync());
            assertNull(view.throughGeneration(), "a cursor is not a saved Task baseline");
            assertNotNull(view.task(), "a partial task is exposed");
            assertNotNull(update.event(), "the known raw event is exposed");
            assertTrue(view.history().flags().contains(HistoryCoverage.Flag.NOT_ASSERTED));
            assertTrue(view.timeline().flags().contains(HistoryCoverage.Flag.NOT_ASSERTED));
        }

        fixture.source(0).publish(frame(snapshot(7)));

        TaskView established = collector.last().view();
        assertEquals(ViewSync.SYNCHRONIZED, established.sync());
        assertEquals(7L, established.throughGeneration());
        assertTrue(established.history().flags().contains(HistoryCoverage.Flag.WINDOW_ONLY));
        assertFalse(established.history().flags().contains(HistoryCoverage.Flag.NOT_ASSERTED));
        assertEquals(1, fixture.transport.count("observe"));
    }

    // ---- C2: windows -----------------------------------------------------------------------------------------

    @Test
    void longPollDeadlineExceedsTheServerDefaultMaximumWaitSoAFullWaitIsNotATimeout() throws Exception {
        Fixture fixture = new Fixture("1.1", false);
        Instant before = Instant.now();

        TaskObservation poll = fixture.client.pollTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(4L).build(), null);
        fixture.transport.completeNextPoll(snapshot(4));
        end(poll);

        // The server holds a poll for up to its maxWait (default 30 s) and then answers; the client must still be
        // waiting. The default opening allowance (30 s) would expire exactly as the server answers.
        Instant deadline = fixture.transport.pollOptions.get(0).openingDeadline();
        assertTrue(deadline.isAfter(before.plusSeconds(30 + 20)),
                () -> "long-poll deadline must leave a margin above the 30 s server maximum: " + deadline);
    }

    @Test
    void longPollRecordsZeroFiniteAndUnknownWindowsAndNeverClaimsLifetimeHistory() throws Exception {
        Fixture fixture = new Fixture("1.1", false);
        for (Integer[] limits : new Integer[][] {{0, 0}, {2, 3}, {null, null}}) {
            TaskQueryParams params = TaskQueryParams.builder().id(TASK).currentGeneration(4L)
                    .historyLength(limits[0]).timelineLength(limits[1]).build();

            TaskObservation poll = fixture.client.pollTask(params, null);
            fixture.transport.completeNextPoll(snapshot(5));

            TaskView view = end(poll).finalView();
            assertEquals(limits[0], view.history().requestedLimit());
            assertEquals(limits[1], view.timeline().requestedLimit());
            assertEquals(Set.of(HistoryCoverage.Flag.WINDOW_ONLY), view.history().flags());
            assertEquals(Set.of(HistoryCoverage.Flag.WINDOW_ONLY), view.timeline().flags());
            assertEquals(5L, view.throughGeneration());
        }
    }

    @Test
    void longPollSnapshotWithoutTimelineStaysNotAssertedAndSkippedEntriesStayUnknown() throws Exception {
        Fixture fixture = new Fixture("1.1", false);
        TaskObservation poll = fixture.client.pollTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(1L).build(), null);

        Task noTimeline = Task.builder().id(TASK).contextId(CTX).status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .generation(2).history(List.of()).artifacts(List.of()).build();
        fixture.transport.completeNextPoll(noTimeline, new TaskDecodeEvidence(TASK, List.of(2L), true));

        TaskView view = end(poll).finalView();
        assertEquals(ViewSync.INCOMPLETE, view.sync(), "an uninterpretable entry cannot be cleared by the snapshot");
        assertTrue(view.timeline().flags().contains(HistoryCoverage.Flag.NOT_ASSERTED));
        assertTrue(view.timeline().flags().contains(HistoryCoverage.Flag.UNKNOWN_SKIPPED));
        assertTrue(view.history().flags().contains(HistoryCoverage.Flag.UNKNOWN_SKIPPED));
    }

    // ---- C3: unknown entries and frames ------------------------------------------------------------------------

    @Test
    void knownGenerationWithUnknownTimelineEntryIsIncompleteWithoutASequenceGap() throws Exception {
        Fixture fixture = new Fixture("1.1", true);
        TaskObservation observation = fixture.client.observeTask(new ObserveTaskParams(TASK, 2L, null), null);
        Collector collector = Collector.attach(observation);
        fixture.source(0).publish(frame(snapshot(3)));
        // generation 4 was an unknown timeline kind; generation 5 is known: there is no gap between 3 and 5
        fixture.source(0).publish(new TransportFrame(status(5), true, List.of(4L), null, 1));

        TaskView view = collector.last().view();
        assertEquals(ViewSync.INCOMPLETE, view.sync());
        assertEquals(3L, view.throughGeneration(), "the last safely interpreted generation is preserved");
        assertTrue(view.timeline().flags().contains(HistoryCoverage.Flag.UNKNOWN_SKIPPED));
        assertFalse(view.timeline().flags().contains(HistoryCoverage.Flag.NOT_ASSERTED),
                "a skipped entry with a known generation is not a sequence gap");
        assertNotNull(collector.last().event());
    }

    @Test
    void unknownWholeFrameIsViewOnlyAndNeverFabricatesAnEventOrCursor() throws Exception {
        Fixture fixture = new Fixture("1.1", true);
        TaskObservation observation = fixture.client.observeTask(new ObserveTaskParams(TASK, 2L, null), null);
        Collector collector = Collector.attach(observation);
        fixture.source(0).publish(frame(snapshot(3)));

        fixture.source(0).publish(new TransportFrame(null, true, List.of(), null, 1));

        ObservationUpdate unknown = collector.last();
        assertNull(unknown.event());
        assertNull(OrdinaryInputObservation.toClientEvent(unknown));
        assertEquals(ViewSync.INCOMPLETE, unknown.view().sync());
        assertEquals(3L, unknown.view().throughGeneration(), "no cursor is fabricated over unknown information");
        // the observation stays open and bounded: cancel finishes it exactly once
        observation.cancel();
        assertEquals(ObservationEnd.Kind.CANCELLED, end(observation).kind());
        assertTrue(fixture.detachedLatch.await(5, TimeUnit.SECONDS));
        assertEquals(1, fixture.detached.get());
    }

    // ---- C4: replacement snapshots and taint ----------------------------------------------------------------------

    @Test
    void replacementSnapshotReplacesExposedWindowsAndNeverAppendsOrDuplicates() throws Exception {
        Fixture fixture = new Fixture("1.1", true);
        TaskObservation observation = fixture.client.observeTask(new ObserveTaskParams(TASK, 90L, null), null);
        Collector collector = Collector.attach(observation);
        Message m1 = message("m1");
        Message m2 = message("m2");
        Message m9 = message("m9");
        fixture.source(0).publish(frame(snapshotWith(3, List.of(m1), 3)));
        fixture.source(0).publish(frame(new TaskStatusUpdateEvent(TASK,
                new TaskStatus(TaskState.TASK_STATE_WORKING, m2, null), CTX, null, 4)));
        fixture.source(0).publish(frame(new TaskStatusUpdateEvent(TASK,
                new TaskStatus(TaskState.TASK_STATE_WORKING, null, null), CTX, null, 5)));
        assertEquals(List.of("m1", "m2"), texts(collector.last().view().task().history()));

        // the replacement snapshot at a later generation replaces history and timeline, not appends
        fixture.source(0).publish(frame(snapshotWith(10, List.of(m9), 10)));

        Task replaced = collector.last().view().task();
        assertEquals(List.of("m9"), texts(replaced.history()));
        assertEquals(List.of(10L), replaced.timeline().stream().map(TimelineEntry::generation).toList());
        assertEquals(10L, collector.last().view().throughGeneration());

        // the same replacement observed again changes nothing (no duplicate history or chunks)
        fixture.source(0).publish(frame(snapshotWith(10, List.of(m9), 10)));
        assertEquals(List.of("m9"), texts(collector.last().view().task().history()));
        fixture.source(0).publish(frame(new TaskStatusUpdateEvent(TASK,
                new TaskStatus(TaskState.TASK_STATE_WORKING), CTX, null, 10)));
        assertEquals(List.of("m9"), texts(collector.last().view().task().history()));
    }

    @Test
    void zeroAndEqualGenerationTaintSurvivesSnapshotsAndBlocksCursorAndLongPollLocally() throws Exception {
        List<List<StreamingEventKind>> taintingStreams = List.of(
                List.<StreamingEventKind>of(snapshot(0)),
                List.<StreamingEventKind>of(snapshot(5), status(6), status(6)));
        for (List<StreamingEventKind> stream : taintingStreams) {
            Fixture fixture = new Fixture("1.1", true);
            TaskObservation observation = fixture.client.observeTask(new ObserveTaskParams(TASK, 1L, null), null);
            Collector collector = Collector.attach(observation);
            for (StreamingEventKind event : stream) {
                fixture.source(0).publish(frame(event));
            }
            assertEquals(ViewSync.INCOMPLETE, collector.last().view().sync());

            fixture.source(0).publish(frame(snapshot(40)));

            assertEquals(ViewSync.INCOMPLETE, collector.last().view().sync(), "a later snapshot never clears taint");
            int ioBefore = fixture.transport.io();
            assertThrows(A2AClientException.class,
                    () -> fixture.client.observeTask(new ObserveTaskParams(TASK, 40L, null), null));
            assertThrows(A2AClientException.class, () -> fixture.client.pollTask(
                    TaskQueryParams.builder().id(TASK).currentGeneration(40L).build(), null));
            assertThrows(A2AClientException.class, () -> fixture.client.getTask(
                    TaskQueryParams.builder().id(TASK).currentGeneration(40L).build()));
            assertEquals(ioBefore, fixture.transport.io(), "tainted reliance is rejected before any I/O");
            // another task on the same client is unaffected
            fixture.client.observeTask(new ObserveTaskParams("other", 1L, null), null).cancel();
        }
    }

    // ---- C5: lifecycle races -----------------------------------------------------------------------------------

    @Test
    void cancelBeforeReadyFailsReadinessCompletesCancelledOnceAndNeverCancelsTheTask() throws Exception {
        Fixture fixture = new Fixture("1.1", true);
        TaskObservation observation = fixture.client.observeTask(new ObserveTaskParams(TASK, 4L, null), null);
        Collector collector = Collector.attach(observation);

        observation.cancel();
        observation.close();
        observation.cancel();
        fixture.source(0).markReady();
        fixture.source(0).publish(frame(status(5)));

        assertEquals(ObservationEnd.Kind.CANCELLED, end(observation).kind());
        collector.awaitTerminal();
        ExecutionException unready = assertThrows(ExecutionException.class,
                () -> observation.ready().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, unready.getCause());
        assertTrue(fixture.detachedLatch.await(5, TimeUnit.SECONDS));
        assertEquals(1, fixture.detached.get(), "the owned stream is detached exactly once");
        assertEquals(1, collector.completions.get());
        assertEquals(0, collector.errors.get());
        assertEquals(0, fixture.transport.count("cancelTask"), "closing an observation never cancels the task");
    }

    @Test
    void openingDeadlineEndsAnUnreadyObservationOnceAsDeadlineAndDetaches() throws Exception {
        Fixture fixture = new Fixture("1.1", true);
        fixture.transport.openingDeadline = Instant.now().minusSeconds(1);
        TaskObservation observation = fixture.client.observeTask(new ObserveTaskParams(TASK, 4L, null), null);
        Collector collector = Collector.attach(observation);

        ObservationEnd end = end(observation);

        assertEquals(ObservationEnd.Kind.DEADLINE, end.kind());
        assertInstanceOf(TimeoutException.class, end.cause());
        assertTrue(observation.ready().toCompletableFuture().isCompletedExceptionally());
        assertTrue(fixture.detachedLatch.await(5, TimeUnit.SECONDS));
        assertEquals(1, fixture.detached.get());
        collector.awaitTerminal();
        assertEquals(1, collector.errors.get() + collector.completions.get());
        observation.cancel();
        assertSame(end, end(observation), "a later cancel never rewrites the recorded terminal outcome");
        assertEquals(0, fixture.transport.count("cancelTask"));
    }

    @Test
    void readyCancelAndCompleteRaceRecordsOneTerminalOutcomeAndNoLeakedHandles() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            for (int round = 0; round < 100; round++) {
                Fixture fixture = new Fixture("1.1", true);
                TaskObservation observation = fixture.client.observeTask(new ObserveTaskParams(TASK, 4L, null), null);
                Collector collector = Collector.attach(observation);
                TransportObservation source = fixture.source(0);
                CountDownLatch start = new CountDownLatch(1);
                List<CompletableFuture<?>> racers = List.of(
                        CompletableFuture.runAsync(() -> {
                            await(start);
                            source.markReady();
                        }, executor),
                        CompletableFuture.runAsync(() -> {
                            await(start);
                            observation.cancel();
                        }, executor),
                        CompletableFuture.runAsync(() -> {
                            await(start);
                            source.complete();
                        }, executor));
                start.countDown();
                for (CompletableFuture<?> racer : racers) {
                    racer.get(5, TimeUnit.SECONDS);
                }

                ObservationEnd end = end(observation);
                collector.awaitTerminal();
                assertEquals(1, collector.completions.get() + collector.errors.get(), "exactly one downstream signal");
                // The source's own end decides: a cancel that won the source detaches the owned stream exactly once;
                // a source that completed first has nothing left to detach, even when the client's cancel then
                // landed second and the observation records CANCELLED. That the client's own cancel detaches is
                // proven deterministically, exactly once, by the cancel-before-ready and long-poll cancel tests
                // (the opening-deadline test proves the deadline path detaches exactly once); this loop adds the
                // no-double-detach and no-leak property under races.
                TransportEnd sourceEnd = source.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(sourceEnd.kind() == TransportEnd.Kind.CANCELLED ? 1 : 0, fixture.detached.get(),
                        "detach count must match how the source ended: " + sourceEnd.kind());
                if (sourceEnd.kind() == TransportEnd.Kind.CANCELLED) {
                    assertEquals(ObservationEnd.Kind.CANCELLED, end.kind());
                }
                assertSame(end, end(observation));
                assertEquals(0, fixture.transport.count("cancelTask"));
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void streamEndedByItsSourceNeedsNoDetachAndALaterCancelNeverDetachesOrCancelsTheTask() throws Exception {
        for (boolean fail : new boolean[] {false, true}) {
            Fixture fixture = new Fixture("1.1", true);
            TaskObservation observation = fixture.client.observeTask(new ObserveTaskParams(TASK, 4L, null), null);
            Collector collector = Collector.attach(observation);
            fixture.source(0).publish(frame(status(5)));

            if (fail) {
                fixture.source(0).fail(new IllegalStateException("peer failed"));
            } else {
                fixture.source(0).complete();
            }

            ObservationEnd end = end(observation);
            collector.awaitTerminal();
            assertEquals(fail ? ObservationEnd.Kind.FAILED : ObservationEnd.Kind.COMPLETED, end.kind());
            assertEquals(1, collector.updates.size(), "the update published before the end is still delivered");
            assertEquals(fail ? 1 : 0, collector.errors.get());
            assertEquals(fail ? 0 : 1, collector.completions.get());
            observation.cancel();
            observation.close();
            assertSame(end, end(observation), "a late cancel never rewrites the recorded terminal outcome");
            assertEquals(0, fixture.detached.get(), "the source already ended; there is no read left to detach");
            assertEquals(0, fixture.transport.count("cancelTask"));
        }
    }

    @Test
    void longPollCancelCancelsTheOwnedCallOnceAndIgnoresALateResult() throws Exception {
        Fixture fixture = new Fixture("1.1", false);
        TaskQueryParams params = TaskQueryParams.builder().id(TASK).currentGeneration(7L).tenant("t").build();
        ClientCallContext context = new ClientCallContext(Map.of("k", "v"), Map.of());

        TaskObservation poll = fixture.client.pollTask(params, context);
        Collector collector = Collector.attach(poll);
        poll.cancel();
        poll.cancel();
        fixture.transport.completeNextPoll(snapshot(8)); // late result of the cancelled call

        assertSame(params, fixture.transport.pollParams.get(0));
        assertSame(context, fixture.transport.pollContext.get(0));
        assertEquals(ObservationEnd.Kind.CANCELLED, end(poll).kind());
        assertEquals(1, fixture.transport.pollCancels.get());
        assertEquals(1, collector.completions.get());
        assertTrue(collector.updates.isEmpty());
        assertTrue(poll.ready().toCompletableFuture().isCompletedExceptionally());
        assertEquals(0, fixture.transport.count("cancelTask"));
    }

    @Test
    void longPollResultIsOneReducedTaskUpdateThenCompletesAndTimeoutKeepsReliability() throws Exception {
        Fixture fixture = new Fixture("1.1", true);
        for (int round = 0; round < 3; round++) {
            // a timeout returns the unchanged state: the same generation on every poll is not a taint
            TaskObservation poll = fixture.client.pollTask(
                    TaskQueryParams.builder().id(TASK).currentGeneration(5L).build(), null);
            Collector collector = Collector.attach(poll);
            Task current = snapshot(5);
            fixture.transport.completeNextPoll(current);

            assertEquals(1, collector.updates.size());
            assertSame(current, collector.updates.get(0).event());
            assertEquals(1, collector.completions.get());
            assertEquals(ObservationEnd.Kind.COMPLETED, end(poll).kind());
            assertEquals(5L, poll.currentView().throughGeneration());
            assertTrue(poll.ready().toCompletableFuture().isDone());
            poll.cancel();
            poll.close();
            assertEquals(0, fixture.transport.pollCancels.get(), "an answered call has nothing left to cancel");
        }
        // still reliable: a later cursor observation of the task is not rejected locally
        fixture.client.observeTask(new ObserveTaskParams(TASK, 5L, null), null).cancel();
    }

    @Test
    void generationZeroPollAnswerTaintsTheTaskForEveryLaterCursorAndLongPollRoute() throws Exception {
        Fixture fixture = new Fixture("1.1", true);
        TaskObservation poll = fixture.client.pollTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(3L).build(), null);
        fixture.transport.completeNextPoll(snapshot(0));
        end(poll);

        int ioBefore = fixture.transport.io();
        assertThrows(A2AClientException.class,
                () -> fixture.client.observeTask(new ObserveTaskParams(TASK, 3L, null), null));
        assertThrows(A2AClientException.class, () -> fixture.client.pollTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(3L).build(), null));
        assertThrows(A2AClientException.class, () -> fixture.client.getTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(3L).build()));
        assertEquals(ioBefore, fixture.transport.io(), "tainted reliance is rejected before any I/O");

        // plain reads and no-cursor observation carry no generation reliance; other tasks are unaffected
        TaskObservation plain = fixture.client.pollTask(TaskQueryParams.builder().id(TASK).build(), null);
        fixture.transport.completeNextPoll(snapshot(1));
        assertEquals(ObservationEnd.Kind.COMPLETED, end(plain).kind());
        fixture.client.observeTask(new ObserveTaskParams(TASK, null, null), null).cancel();
        fixture.client.observeTask(new ObserveTaskParams("other", 3L, null), null).cancel();
    }

    @Test
    void generationZeroBlockingReadTaintsTheTaskExactlyLikeAPoll() throws Exception {
        Fixture fixture = new Fixture("1.1", true);
        fixture.transport.decodedGeneration = 0L;

        Task answered = fixture.client.getTask(TaskQueryParams.builder().id(TASK).currentGeneration(3L).build());

        assertEquals(0L, answered.generation());
        int ioBefore = fixture.transport.io();
        assertThrows(A2AClientException.class,
                () -> fixture.client.observeTask(new ObserveTaskParams(TASK, 3L, null), null));
        assertThrows(A2AClientException.class, () -> fixture.client.pollTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(3L).build(), null));
        assertEquals(ioBefore, fixture.transport.io());
    }

    @Test
    void blockingReadForADifferentTaskIsAProtocolErrorAndRecordsNoReliabilityForEitherTask() throws Exception {
        Fixture fixture = new Fixture("1.1", true);
        fixture.transport.decodedGeneration = 0L; // the fake always answers task TASK; generation 0 would taint it

        A2AClientException mismatch = assertThrows(A2AClientException.class, () -> fixture.client.getTask(
                TaskQueryParams.builder().id("other").currentGeneration(3L).build()));

        assertTrue(mismatch.getMessage().contains("instead of other"));
        // The answer was rejected before any reliability bookkeeping. The answered task is the one that would be
        // tainted if the guard ran after the reduction; the asked task guards against keying on the request id.
        fixture.client.observeTask(new ObserveTaskParams(TASK, 3L, null), null).cancel();
        fixture.client.observeTask(new ObserveTaskParams("other", 3L, null), null).cancel();
    }

    @Test
    void equalGenerationBlockingReadsAreNotATaint() throws Exception {
        Fixture fixture = new Fixture("1.1", true);
        fixture.transport.decodedGeneration = 5L;
        TaskQueryParams poll = TaskQueryParams.builder().id(TASK).currentGeneration(5L).build();

        for (int round = 0; round < 3; round++) {
            assertEquals(5L, fixture.client.getTask(poll).generation());
        }

        fixture.client.observeTask(new ObserveTaskParams(TASK, 5L, null), null).cancel();
    }

    @Test
    void longPollFailureFailsReadinessAndCompletion() throws Exception {
        Fixture fixture = new Fixture("1.1", false);
        TaskObservation poll = fixture.client.pollTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(5L).build(), null);
        Collector collector = Collector.attach(poll);
        IllegalStateException failure = new IllegalStateException("peer failed");

        fixture.transport.failNextPoll(failure);

        ObservationEnd end = end(poll);
        assertEquals(ObservationEnd.Kind.FAILED, end.kind());
        assertSame(failure, end.cause());
        assertSame(failure, collector.error.get());
        assertTrue(poll.ready().toCompletableFuture().isCompletedExceptionally());
    }

    @Test
    void longPollForADifferentTaskIsRejectedAsAProtocolError() throws Exception {
        Fixture fixture = new Fixture("1.1", false);
        TaskObservation poll = fixture.client.pollTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(5L).build(), null);

        Task other = Task.builder().id("other").contextId(CTX).status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .generation(6).history(List.of()).artifacts(List.of()).timeline(List.of()).build();
        fixture.transport.completeNextPoll(other);

        ObservationEnd end = end(poll);
        assertEquals(ObservationEnd.Kind.FAILED, end.kind());
        assertInstanceOf(A2AClientException.class, end.cause());
    }

    // ---- explicit 1.0, selected 1.1 gates, callbacks stay callable -----------------------------------------------

    @Test
    void selectedOneZeroStillRejectsCursorLongPollAndDeliveryVersionBeforeAnyIo() {
        Fixture fixture = new Fixture("1.0", true);

        assertThrows(A2AClientException.class,
                () -> fixture.client.observeTask(new ObserveTaskParams(TASK, 4L, null), null));
        assertThrows(A2AClientException.class,
                () -> fixture.client.observeTask(new ObserveTaskParams(TASK, null, null), null));
        assertThrows(A2AClientException.class, () -> fixture.client.pollTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(1L).build(), null));
        assertThrows(A2AClientException.class, () -> fixture.client.getTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(1L).build()));
        assertThrows(A2AClientException.class, () -> fixture.client.createTaskPushNotificationConfiguration(
                config("1.1")));

        assertEquals(0, fixture.transport.io());
    }

    @Test
    void selectedOneOnePassesDeliveryVersionAndCurrentGenerationThrough() throws Exception {
        Fixture fixture = new Fixture("1.1", false);
        TaskPushNotificationConfig request = config("1.1");
        ClientCallContext context = new ClientCallContext(Map.of("k", "v"), Map.of());

        TaskPushNotificationConfig stored = fixture.client.createTaskPushNotificationConfiguration(request);
        Task blocking = fixture.client.getTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(3L).build(), context);

        assertSame(request, fixture.transport.createdConfigs.get(0));
        assertEquals("1.1", stored.protocolVersion());
        assertEquals(3L, fixture.transport.decodedParams.get(0).currentGeneration());
        assertSame(context, fixture.transport.decodedContext.get(0), "the caller context reaches the decoded read");
        assertEquals(TASK, blocking.id());
    }

    @Test
    void cursorObservationNeedsStreamingJustLikeSubscribe() {
        Fixture fixture = new Fixture("1.1", false);

        assertThrows(A2AClientException.class,
                () -> fixture.client.observeTask(new ObserveTaskParams(TASK, 4L, null), null));
        assertEquals(0, fixture.transport.io());
    }

    @Test
    void subscribeCallbacksRemainCallableAndKeepTheirNoCursorBehaviour() throws Exception {
        Fixture fixture = new Fixture("1.1", true);
        List<ClientEvent> events = new CopyOnWriteArrayList<>();
        AtomicInteger terminals = new AtomicInteger();
        BiConsumer<ClientEvent, AgentCard> consumer = (event, card) -> events.add(event);

        fixture.client.subscribeToTask(new TaskIdParams(TASK, "tenant-a"), List.of(consumer),
                failure -> terminals.incrementAndGet(), null);
        fixture.source(0).publish(frame(snapshot(1)));
        fixture.source(0).publish(frame(status(2)));
        fixture.source(0).complete();

        assertEquals(1, fixture.transport.count("observe"));
        ObserveTaskParams sent = fixture.transport.observeParams.get(0);
        assertNull(sent.lastSeenGeneration(), "the old callback route never carries a cursor");
        assertEquals("tenant-a", sent.tenant());
        assertEquals(2, events.size());
        assertInstanceOf(TaskEvent.class, events.get(0));
        assertInstanceOf(TaskUpdateEvent.class, events.get(1));
        assertEquals(0, terminals.get(), "streaming subscribe reports failures only; completion is silent");
    }

    // ---- fixture ---------------------------------------------------------------------------------------------------

    private static final class Collector implements Flow.Subscriber<ObservationUpdate> {
        final List<ObservationUpdate> updates = new CopyOnWriteArrayList<>();
        final AtomicInteger completions = new AtomicInteger();
        final AtomicInteger errors = new AtomicInteger();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        private final CountDownLatch terminal = new CountDownLatch(1);

        static Collector attach(TaskObservation observation) {
            Collector collector = new Collector();
            observation.updates().subscribe(collector);
            return collector;
        }

        ObservationUpdate last() {
            return updates.get(updates.size() - 1);
        }

        /** Waits for the one downstream terminal signal, which may follow the completion future slightly. */
        void awaitTerminal() throws InterruptedException {
            assertTrue(terminal.await(5, TimeUnit.SECONDS), "no downstream terminal signal");
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(ObservationUpdate item) {
            updates.add(item);
        }

        @Override
        public void onError(Throwable throwable) {
            error.set(throwable);
            errors.incrementAndGet();
            terminal.countDown();
        }

        @Override
        public void onComplete() {
            completions.incrementAndGet();
            terminal.countDown();
        }
    }

    /** Records every companion call; observations and polls are driven by the test. */
    private static final class FakeTransport extends StubVersionedTransport {
        final List<ObserveTaskParams> observeParams = new CopyOnWriteArrayList<>();
        final List<ClientCallContext> observeContext = new CopyOnWriteArrayList<>();
        final List<TaskQueryParams> pollParams = new CopyOnWriteArrayList<>();
        final List<SpiCallOptions> pollOptions = new CopyOnWriteArrayList<>();
        final List<ClientCallContext> pollContext = new CopyOnWriteArrayList<>();
        final List<TaskQueryParams> decodedParams = new CopyOnWriteArrayList<>();
        final List<ClientCallContext> decodedContext = new CopyOnWriteArrayList<>();
        final List<TaskPushNotificationConfig> createdConfigs = new CopyOnWriteArrayList<>();
        final List<TransportObservation> observations = new CopyOnWriteArrayList<>();
        final Deque<TransportCall<TransportResult<Task>>> polls = new ArrayDeque<>();
        final AtomicInteger pollCancels = new AtomicInteger();
        final Runnable detach;
        volatile Instant openingDeadline = Instant.now().plusSeconds(60);
        /** The generation every decoded read answers with; by default one past the requested generation. */
        volatile @Nullable Long decodedGeneration;

        FakeTransport(String version, Runnable detach) {
            super(version);
            this.detach = detach;
        }

        int io() {
            return calls.size();
        }

        @Override
        public TransportObservation observe(ObserveTaskParams params, SpiCallOptions options,
                ClientCallContext context) {
            calls.add("observe");
            observeParams.add(params);
            if (context != null) {
                observeContext.add(context);
            }
            TransportObservation observation = TransportObservation.create(
                    new SpiCallOptions(openingDeadline, options.maxBufferedFrames(), options.maxBufferedBytes()),
                    detach);
            observations.add(observation);
            return observation;
        }

        @Override
        public TransportCall<TransportResult<Task>> getTaskAsync(TaskQueryParams params, SpiCallOptions options,
                ClientCallContext context) {
            calls.add("getTaskAsync");
            pollParams.add(params);
            pollOptions.add(options);
            if (context != null) {
                pollContext.add(context);
            }
            TransportCall<TransportResult<Task>> call = TransportCall.create(pollCancels::incrementAndGet);
            synchronized (polls) {
                polls.add(call);
            }
            return call;
        }

        @Override
        public TransportResult<Task> getTaskDecoded(TaskQueryParams params, ClientCallContext context) {
            calls.add("getTaskDecoded");
            decodedParams.add(params);
            if (context != null) {
                decodedContext.add(context);
            }
            Long fixed = decodedGeneration;
            return new TransportResult<>(snapshot(fixed != null ? fixed : params.currentGeneration() + 1),
                    List.of(new TaskDecodeEvidence(TASK, List.of(), false)));
        }

        @Override
        public TaskPushNotificationConfig createTaskPushNotificationConfiguration(
                TaskPushNotificationConfig request, ClientCallContext context) {
            calls.add("createTaskPushNotificationConfiguration");
            createdConfigs.add(request);
            return request;
        }

        void completeNextPoll(Task task, TaskDecodeEvidence... evidence) {
            TransportCall<TransportResult<Task>> call;
            synchronized (polls) {
                call = polls.remove();
            }
            call.complete(new TransportResult<>(task,
                    evidence.length == 0 ? List.of(new TaskDecodeEvidence(task.id(), List.of(), false))
                            : List.of(evidence)));
        }

        void failNextPoll(Throwable failure) {
            TransportCall<TransportResult<Task>> call;
            synchronized (polls) {
                call = polls.remove();
            }
            call.fail(failure);
        }
    }

    private static final class Fixture {
        final AtomicInteger detached = new AtomicInteger();
        final CountDownLatch detachedLatch = new CountDownLatch(1);
        final FakeTransport transport;
        final Client client;

        Fixture(String version, boolean streaming) {
            transport = new FakeTransport(version, () -> {
                detached.incrementAndGet();
                detachedLatch.countDown();
            });
            SelectedClientTransport selected = new SelectedClientTransport(transport, version,
                    transport.capabilities());
            AgentCard card = AgentCard.builder().name("test").description("test").version("test")
                    .capabilities(AgentCapabilities.builder().streaming(streaming).build())
                    .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                    .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://localhost", null, version)))
                    .build();
            client = new Client(card,
                    new ClientConfig.Builder().setProtocolVersion(version).setStreaming(streaming).build(),
                    selected, List.of(), null);
        }

        /** The index-th transport observation opened by the client, marked ready on first use. */
        TransportObservation source(int index) {
            TransportObservation source = transport.observations.get(index);
            source.markReady();
            return source;
        }
    }

    private static TaskPushNotificationConfig config(String deliveryVersion) {
        return TaskPushNotificationConfig.builder().id("c").taskId(TASK).url("https://example.test/hook")
                .protocolVersion(deliveryVersion).build();
    }

    private static ObservationEnd end(TaskObservation observation) throws Exception {
        return observation.completion().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static List<String> texts(List<Message> messages) {
        List<String> texts = new ArrayList<>();
        for (Message message : messages) {
            texts.add(((TextPart) message.parts().get(0)).text());
        }
        return texts;
    }

    private static TransportFrame frame(StreamingEventKind event) {
        return new TransportFrame(event, false, List.of(), null, 1);
    }

    private static Task snapshot(long generation) {
        return Task.builder().id(TASK).contextId(CTX).status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .generation(generation).history(List.of()).artifacts(List.of()).timeline(List.of()).build();
    }

    private static Task snapshotWith(long generation, List<Message> history, long timelineGeneration) {
        return Task.builder().id(TASK).contextId(CTX).status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .generation(generation).history(history).artifacts(List.of())
                .timeline(List.of(new TimelineEntry(timelineGeneration,
                        new TimelineEntry.StatusValue(new TaskStatus(TaskState.TASK_STATE_WORKING)))))
                .build();
    }

    private static TaskStatusUpdateEvent status(long generation) {
        return new TaskStatusUpdateEvent(TASK, new TaskStatus(TaskState.TASK_STATE_WORKING), CTX, null, generation);
    }

    private static Message message(String text) {
        return Message.builder().role(Message.Role.ROLE_AGENT).parts(List.of(new TextPart(text))).build();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
