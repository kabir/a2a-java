package org.a2aproject.sdk.server.requesthandlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveInputSession;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.CommittedTaskBatch;
import org.a2aproject.sdk.server.events.EventEnqueueHook;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.EventQueueItem;
import org.a2aproject.sdk.server.events.EventQueueUtil;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.events.MainEventBusProcessorTestSupport;
import org.a2aproject.sdk.server.tasks.CombinedInputEnrollment;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.ExecutorSubmissionService;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStoreTestSupport;
import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.server.tasks.PendingTaskInput;
import org.a2aproject.sdk.server.tasks.PushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskCommitSlotCallback;
import org.a2aproject.sdk.server.tasks.TaskMutation;
import org.a2aproject.sdk.server.tasks.TaskMutationPlanner;
import org.a2aproject.sdk.server.tasks.TaskMutationOutcomeUnknownException;
import org.a2aproject.sdk.server.tasks.TaskProposal;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.a2aproject.sdk.server.tasks.ProposalResult;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class Phase5LiveAcceptanceTest {

    @Test
    void confirmedExistingInputHandsOffTheExactCommittedRangeOnce() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("accepted-input");
        store.save(task, false);
        try (Rig rig = new Rig(store, null)) {
            LiveExecutorRegistry.Lease lease = rig.readyLease(task.id(), task.contextId());
            CompletableFuture<Optional<LiveInput>> read = lease.session().read().toCompletableFuture();

            CommittedMutation committed = rig.handler.acceptLiveInput(lease,
                    input(task.id(), task.contextId(), "accepted-input-message", "input"),
                    "accepted-input-command", false);

            assertEquals(store.readSnapshot(task.id()), committed.snapshot());
            assertEquals(2, committed.snapshot().task().generation());
            LiveInput delivered = read.get(2, TimeUnit.SECONDS).orElseThrow();
            assertEquals("accepted-input-command", delivered.commandId());
            assertEquals(new LiveInput.BatchRange(2, 2), delivered.batchRange());
            assertEquals(assertInstanceOf(TaskMessageUpdateEvent.class, committed.events().get(0)).message(),
                    delivered.input().message());
            assertEquals(List.of("input"), textParts(delivered.input().message()));
            assertEquals(0, lease.queuedInputCount(), "the accepted value leaves the mailbox when read once");

            CompletableFuture<Optional<LiveInput>> nextRead = lease.session().read().toCompletableFuture();
            assertFalse(nextRead.isDone(), "the committed input is not delivered a second time");
            lease.session().stopAccepting();
            assertTrue(nextRead.get(2, TimeUnit.SECONDS).isEmpty());
        }
    }

    @Test
    void definitiveFailureAfterPublicationReservationReleasesMailboxSlotAndHookOnce() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("definitive-live-noncommit");
        store.save(task, false);
        AtomicInteger failFirstReservation = new AtomicInteger(1);
        RecordingHook hook = new RecordingHook() {
            @Override
            public void onCommittedBatchReserved(String taskId) {
                super.onCommittedBatchReserved(taskId);
                if (failFirstReservation.getAndSet(0) == 1) {
                    throw new IllegalStateException("injected definitive reservation boundary failure");
                }
            }
        };
        try (Rig rig = new Rig(store, hook, task.id())) {
            LiveExecutorRegistry.Lease lease = rig.readyLease(task.id(), task.contextId());

            assertThrows(UnsupportedOperationError.class,
                    () -> rig.handler.acceptLiveInput(lease,
                            input(task.id(), task.contextId(), "definitive-failure", "not-committed"),
                            "definitive-failure-command", false));

            assertEquals(task, store.get(task.id()), "definitive non-commit leaves the authoritative Task intact");
            assertEquals(1, hook.reserved.get());
            assertEquals(1, hook.released.get(), "the throwing reservation hook still has one settlement owner");
            assertEquals(0, lease.reservedCount(), "the reserved mailbox capacity is released");
            assertTrue(hook.batches.isEmpty(), "a rejected write never reaches committed-batch publication");

            CompletableFuture<Optional<LiveInput>> read = lease.session().read().toCompletableFuture();
            CommittedMutation next = rig.handler.acceptLiveInput(lease,
                    input(task.id(), task.contextId(), "after-definitive-failure", "accepted"),
                    "after-definitive-failure-command", false);
            assertEquals(2, next.snapshot().task().generation());
            assertEquals("after-definitive-failure-command", read.get(2, TimeUnit.SECONDS)
                    .orElseThrow().commandId());
            assertEquals(List.of(List.of(2L)), hook.batches.stream()
                    .map(CommittedTaskBatch::generationPositions).toList(),
                    "the next slot publishes without a stale predecessor");
            assertEquals(2, hook.reserved.get());
            assertEquals(2, hook.released.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unknownStorageOutcomeWithOrWithoutPersistedWriteNeverDeliversInput(boolean persisted) throws Exception {
        InMemoryTaskStoreTestSupport.FaultInjectingStore store = persisted
                ? InMemoryTaskStoreTestSupport.withUnknownAfterReplacement(java.time.Clock.systemUTC())
                : InMemoryTaskStoreTestSupport.withUnknownBeforeReplacement(java.time.Clock.systemUTC());
        Task task = active("unknown-input-" + persisted);
        store.save(task, false);
        RecordingHook hook = new RecordingHook();
        try (Rig rig = new Rig(store, hook, task.id())) {
            LiveExecutorRegistry.Lease lease = rig.readyLease(task.id(), task.contextId());
            if (persisted) {
                store.failAfterNextReplacement();
            } else {
                store.failBeforeNextReplacement();
            }

            assertThrows(TaskMutationOutcomeUnknownException.class,
                    () -> rig.handler.acceptLiveInput(lease,
                            input(task.id(), task.contextId(), "unknown-message", "uncertain"),
                            "unknown-command", false));

            assertEquals(TaskState.TASK_STATE_FAILED, store.get(task.id()).status().state(),
                    "the exact quarantined recovery claim terminalizes the task");
            assertEquals(persisted ? List.of("uncertain") : List.of(),
                    textPartsFromHistory(store.get(task.id())),
                    "recovery preserves the actual storage outcome without speculative delivery");
            assertTrue(lease.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS).isEmpty());
            assertEquals(0, lease.queuedInputCount());
            assertEquals(1, hook.reserved.get());
            assertEquals(1, hook.released.get());
            assertTrue(hook.batches.stream().flatMap(batch -> batch.events().stream())
                    .noneMatch(TaskMessageUpdateEvent.class::isInstance),
                    "unknown input never reaches the observation batch path");
        }
    }

    @Test
    void generationGuardConflictReleasesMailboxReservationWithoutPublishingStaleInput() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("guarded-live-input");
        store.save(task, false);
        CountDownLatch publicationEntered = new CountDownLatch(1);
        CountDownLatch releasePublication = new CountDownLatch(1);
        RecordingHook hook = new RecordingHook() {
            @Override
            public void onCommittedBatch(CommittedTaskBatch batch) {
                super.onCommittedBatch(batch);
                publicationEntered.countDown();
                await(releasePublication);
            }
        };
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (Rig rig = new Rig(store, hook, task.id())) {
            LiveExecutorRegistry.Lease lease = rig.readyLease(task.id(), task.contextId());
            PendingTaskInput guarded = input(task.id(), task.contextId(), "guarded-first", "first", 1L);
            CompletableFuture<CommittedMutation> first = CompletableFuture.supplyAsync(() -> {
                try {
                    return rig.handler.acceptLiveInput(lease, guarded, "guarded-command", false);
                } catch (Exception failure) {
                    throw new java.util.concurrent.CompletionException(failure);
                }
            }, executor);

            assertTrue(publicationEntered.await(3, TimeUnit.SECONDS), "the successful batch is held in publication");
            assertEquals(2, store.readSnapshot(task.id()).task().generation());
            assertEquals("guarded-command", lease.session().read().toCompletableFuture()
                    .get(2, TimeUnit.SECONDS).orElseThrow().commandId());
            assertThrows(org.a2aproject.sdk.spec.TaskGenerationMismatchError.class,
                    () -> rig.handler.acceptLiveInput(lease,
                            input(task.id(), task.contextId(), "guarded-stale", "stale", 1L),
                            "stale-command", false));
            assertEquals(0, lease.reservedCount(), "the typed guard loser releases its mailbox reservation");
            assertEquals(1, hook.reserved.get(), "the losing guard reserves no publication predecessor");

            releasePublication.countDown();
            assertEquals(2, first.get(3, TimeUnit.SECONDS).snapshot().task().generation());
            assertEquals(List.of(List.of(2L)), hook.batches.stream().map(CommittedTaskBatch::generationPositions).toList());
            assertEquals(0, lease.reservedCount(), "the accepted input has been consumed exactly once");
        } finally {
            releasePublication.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void competingEqualGenerationGuardsCommitOnlyOneMailboxInput() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("equal-generation-live-guards");
        store.save(task, false);
        CountDownLatch publicationEntered = new CountDownLatch(1);
        CountDownLatch releasePublication = new CountDownLatch(1);
        RecordingHook hook = new RecordingHook() {
            @Override
            public void onCommittedBatch(CommittedTaskBatch batch) {
                super.onCommittedBatch(batch);
                publicationEntered.countDown();
                await(releasePublication);
            }
        };
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (Rig rig = new Rig(store, hook, task.id())) {
            LiveExecutorRegistry.Lease lease = rig.readyLease(task.id(), task.contextId());
            CompletableFuture<Object> first = guardedAttempt(rig, lease, task.contextId(), "equal-guard-a", ready,
                    start, executor);
            CompletableFuture<Object> second = guardedAttempt(rig, lease, task.contextId(), "equal-guard-b", ready,
                    start, executor);
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            start.countDown();
            assertTrue(publicationEntered.await(3, TimeUnit.SECONDS));

            Object rejected = CompletableFuture.anyOf(first, second).get(2, TimeUnit.SECONDS);
            assertInstanceOf(org.a2aproject.sdk.spec.TaskGenerationMismatchError.class, rejected,
                    "the second guarded input loses at the serialized authoritative generation check");
            boolean firstRejected = first.isDone();
            Optional<LiveInput> delivered = lease.session().read().toCompletableFuture()
                    .get(2, TimeUnit.SECONDS);
            assertTrue(delivered.isPresent());
            assertEquals(List.of(List.of(2L)), hook.batches.stream()
                    .map(CommittedTaskBatch::generationPositions).toList());
            assertEquals(1, hook.reserved.get(), "the guard loser reserves no publication slot");

            releasePublication.countDown();
            Object successful = firstRejected ? second.get(3, TimeUnit.SECONDS) : first.get(3, TimeUnit.SECONDS);
            CommittedMutation committed = assertInstanceOf(CommittedMutation.class, successful);
            assertEquals(2, committed.snapshot().task().generation());
            assertEquals(1, hook.released.get());
            lease.session().stopAccepting();
            assertTrue(lease.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS).isEmpty());
        } finally {
            releasePublication.countDown();
            executor.shutdownNow();
        }
    }

    private static CompletableFuture<Object> guardedAttempt(Rig rig, LiveExecutorRegistry.Lease lease,
            String contextId, String messageId, CountDownLatch ready, CountDownLatch start, ExecutorService executor) {
        return CompletableFuture.supplyAsync(() -> {
            ready.countDown();
            await(start);
            try {
                return rig.handler.acceptLiveInput(lease,
                        input(lease.taskId(), contextId, messageId, messageId, 1L), messageId + "-command",
                        false);
            } catch (Throwable failure) {
                return failure;
            }
        }, executor);
    }

    @Test
    void heldInputPublicationOrdersExecutorOutputAndDeliversMailboxOnce() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("ordered-live-input");
        store.save(task, false);
        CountDownLatch inputPublicationEntered = new CountDownLatch(1);
        CountDownLatch releaseInputPublication = new CountDownLatch(1);
        RecordingHook hook = new RecordingHook() {
            @Override
            public void onCommittedBatch(CommittedTaskBatch batch) {
                super.onCommittedBatch(batch);
                if (batch.generationPositions().equals(List.of(2L))) {
                    inputPublicationEntered.countDown();
                    await(releaseInputPublication);
                }
            }
        };
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (Rig rig = new Rig(store, hook, task.id())) {
            LiveExecutorRegistry.Lease lease = rig.readyLease(task.id(), task.contextId());
            CompletableFuture<Optional<LiveInput>> read = lease.session().read().toCompletableFuture();
            CompletableFuture<CommittedMutation> inputCommit = CompletableFuture.supplyAsync(() -> {
                try {
                    return rig.handler.acceptLiveInput(lease,
                            input(task.id(), task.contextId(), "ordered-input", "input"), "ordered-command", false);
                } catch (Exception failure) {
                    throw new java.util.concurrent.CompletionException(failure);
                }
            }, executor);

            assertTrue(inputPublicationEntered.await(3, TimeUnit.SECONDS));
            assertEquals("ordered-command", read.get(2, TimeUnit.SECONDS).orElseThrow().commandId());
            ExecutionClaim liveClaim = store.currentExecutionClaim(task.id());
            assertNotNull(liveClaim);
            CompletableFuture<CommittedMutation> outputCommit = CompletableFuture.supplyAsync(() ->
                    rig.processor.commitAndPublish(task.id(), current -> TaskMutationPlanner.planStatus(current,
                            new TaskStatusUpdateEvent(task.id(), new TaskStatus(TaskState.TASK_STATE_WORKING),
                                    task.contextId(), null)), liveClaim), executor);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (store.readSnapshot(task.id()).task().generation() < 3 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(3, store.readSnapshot(task.id()).task().generation(),
                    "executor output commits while generation N publication remains held");
            assertFalse(outputCommit.isDone(), "N+1 is committed but waits behind N in the publication lane");
            assertEquals(List.of(List.of(2L)), hook.batches.stream()
                    .map(CommittedTaskBatch::generationPositions).toList());

            releaseInputPublication.countDown();
            assertEquals(2, inputCommit.get(3, TimeUnit.SECONDS).snapshot().task().generation());
            assertEquals(3, outputCommit.get(3, TimeUnit.SECONDS).snapshot().task().generation());
            assertEquals(List.of(List.of(2L), List.of(3L)), hook.batches.stream()
                    .map(CommittedTaskBatch::generationPositions).toList());
            lease.session().stopAccepting();
            assertTrue(lease.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS).isEmpty(),
                    "the accepted mailbox input is delivered once");
        } finally {
            releaseInputPublication.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void fullTaskProposalHeldAcrossSuccessfulUplinkConflictsThenRefreshesToDelta() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        String taskId = "proposal-across-live-input";
        String contextId = taskId + "-context";
        Task task = active(taskId);
        store.save(task, false);
        CountDownLatch releaseProcessor = new CountDownLatch(1);
        try (Rig rig = new Rig(store, null)) {
            LiveExecutorRegistry.Lease lease = rig.readyLease(taskId, contextId);
            ExecutionClaim liveClaim = store.currentExecutionClaim(taskId);
            assertNotNull(liveClaim);
            TaskSnapshot base = java.util.Objects.requireNonNull(store.readSnapshot(taskId));
            EventQueue producer = rig.queues.createOrTap(taskId);
            EventQueue main = rig.queues.get(taskId);
            assertNotNull(main);
            EventQueue observer = main.tap();
            ExecutorSubmissionService service = new ExecutorSubmissionService(
                    ExecutorSubmissionService.forTaskStore(store, liveClaim), java.time.Duration.ofSeconds(3),
                    java.time.Duration.ofSeconds(3));

            CountDownLatch processorBlocked = new CountDownLatch(1);
            MainEventBusProcessorTestSupport.submit(rig.bus, () -> {
                processorBlocked.countDown();
                await(releaseProcessor);
            });
            assertTrue(processorBlocked.await(3, TimeUnit.SECONDS));

            String staleCorrelation = "proposal-before-uplink";
            Task staleProposal = Task.builder(base.task())
                    .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build();
            CompletableFuture<ProposalResult> staleResult = service.submitTask(
                    new TaskProposal(staleCorrelation, base, staleProposal), producer).toCompletableFuture();

            CommittedMutation uplink = rig.handler.acceptLiveInput(lease,
                    input(taskId, contextId, "proposal-uplink-message", "uplink"), "proposal-uplink-command", false);
            assertEquals(2, uplink.snapshot().task().generation());
            EventQueueItem uplinkEvent = observer.dequeueEventItem(2_000);
            assertNotNull(uplinkEvent);
            assertEquals(2, assertInstanceOf(TaskMessageUpdateEvent.class, uplinkEvent.getEvent()).generation());

            releaseProcessor.countDown();
            ProposalResult.Rejected rejected = assertInstanceOf(ProposalResult.Rejected.class,
                    staleResult.get(3, TimeUnit.SECONDS));
            assertEquals(staleCorrelation, rejected.correlationId());
            assertEquals(ProposalResult.Rejected.Kind.CONFLICT, rejected.kind());
            assertEquals(2, java.util.Objects.requireNonNull(store.readSnapshot(taskId)).task().generation());
            assertNull(observer.dequeueEventItem(0), "the stale full-Task candidate has no publication");

            TaskSnapshot refreshed = service.refreshTask(taskId);
            Task refreshedProposal = Task.builder(refreshed.task())
                    .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build();
            String refreshedCorrelation = "proposal-after-refresh";
            ProposalResult.Committed committed = assertInstanceOf(ProposalResult.Committed.class,
                    service.submitTask(new TaskProposal(refreshedCorrelation, refreshed, refreshedProposal), producer)
                            .toCompletableFuture().get(3, TimeUnit.SECONDS));
            assertEquals(refreshedCorrelation, committed.correlationId());
            assertEquals(3, committed.snapshot().task().generation());
            EventQueueItem refreshedEvent = observer.dequeueEventItem(2_000);
            assertNotNull(refreshedEvent);
            TaskStatusUpdateEvent status = assertInstanceOf(TaskStatusUpdateEvent.class, refreshedEvent.getEvent());
            assertEquals(3, status.generation());
            assertEquals(TaskState.TASK_STATE_INPUT_REQUIRED, status.status().state());
            assertEquals(List.of("uplink"), textPartsFromHistory(store.get(taskId)));
            observer.close(true);
            producer.close(true);
            main.close(true);
        } finally {
            releaseProcessor.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void liveInlineEnrollmentIsRejectedBeforeAnyStoreOrMailboxWrite(boolean newTask) {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        String taskId = "inline-live-" + newTask;
        String contextId = taskId + "-context";
        Task task = active(taskId);
        if (!newTask) {
            store.save(task, false);
        }
        InMemoryPushNotificationConfigStore configs = new InMemoryPushNotificationConfigStore();
        try (Rig rig = new Rig(store, null, configs)) {
            LiveExecutorRegistry.Lease lease = rig.handler.reserveLiveExecutor(taskId, liveExecutor(),
                    requestContext(taskId, contextId));
            if (!newTask) {
                lease.session().markReady();
            }
            TaskPushNotificationConfig inline = TaskPushNotificationConfig.builder()
                    .id("inline-config").taskId(taskId).url("https://example.test/notify").build();
            PendingTaskInput pending = new PendingTaskInput(message("inline-message", "inline"), List.of(),
                    MessageSendConfiguration.builder().taskPushNotificationConfig(inline).build(), Map.of(),
                    new PendingTaskInput.Admission(taskId, contextId, null, true, false));

            assertThrows(UnsupportedOperationError.class,
                    () -> rig.handler.acceptLiveInput(lease, pending, "inline-command", newTask));

            assertEquals(0, lease.reservedCount());
            assertEquals(0, configs.getInfo(new org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams(taskId))
                    .size());
            assertEquals(newTask ? null : task, store.get(taskId));
        }
    }

    @Test
    void openingInputIsCarriedIntoExecutionContextExactlyOnce() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        String taskId = "opening-live-input";
        String contextId = taskId + "-context";
        try (Rig rig = new Rig(store, null)) {
            LiveExecutorRegistry.Lease lease = rig.handler.reserveLiveExecutor(taskId, liveExecutor(),
                    requestContext(taskId, contextId));
            CommittedMutation committed = rig.handler.acceptLiveInput(lease,
                    input(taskId, contextId, "opening-message", "opening"), "opening-command", true);

            LiveInput opening = lease.openingContext().getOpeningLiveInput();
            assertNotNull(opening);
            assertEquals("opening-command", opening.commandId());
            assertEquals(new LiveInput.BatchRange(1, 1), opening.batchRange());
            assertEquals(assertInstanceOf(TaskMessageUpdateEvent.class, committed.events().get(0)).message(),
                    opening.input().message());
            assertEquals(committed.snapshot().task(), store.get(taskId));
            assertThrows(UnsupportedOperationError.class,
                    () -> rig.handler.acceptLiveInput(lease,
                            input(taskId, contextId, "opening-message-2", "duplicate-opening"),
                            "opening-command-2", true));
            assertSame(opening, lease.openingContext().getOpeningLiveInput());
            assertEquals(1, store.readSnapshot(taskId).task().generation());
        }
    }

    @Test
    void openingInputCarriesCommittedArtifactUpdatesInOrder() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        String taskId = "opening-live-artifacts";
        String contextId = taskId + "-context";
        Artifact firstChunk = Artifact.builder().artifactId("user-artifact").parts(List.of(new TextPart("first")))
                .build();
        Artifact secondChunk = Artifact.builder(firstChunk).parts(List.of(new TextPart("second"))).build();
        PendingTaskInput pending = new PendingTaskInput(message("artifact-opener", "opening"),
                List.of(new TaskArtifactUpdateEvent("", firstChunk, "", false, false, null),
                        new TaskArtifactUpdateEvent("", secondChunk, "", true, true, null)),
                MessageSendConfiguration.builder().build(), Map.of("source", "opening"),
                new PendingTaskInput.Admission(taskId, contextId, null, true, true));
        try (Rig rig = new Rig(store, null)) {
            LiveExecutorRegistry.Lease lease = rig.handler.reserveLiveExecutor(taskId, liveExecutor(),
                    requestContext(taskId, contextId));
            CommittedMutation committed = rig.handler.acceptLiveInput(lease, pending, "artifact-command", true);

            LiveInput opening = lease.openingContext().getOpeningLiveInput();
            assertNotNull(opening);
            assertEquals("artifact-command", opening.commandId());
            assertEquals(new LiveInput.BatchRange(1, 3), opening.batchRange());
            assertEquals(List.of(assertInstanceOf(TaskArtifactUpdateEvent.class, committed.events().get(1)),
                    assertInstanceOf(TaskArtifactUpdateEvent.class, committed.events().get(2))),
                    opening.input().artifactUpdates());
            assertEquals(pending.admission(), opening.input().admission());
            assertEquals(pending.configuration(), opening.input().configuration());
            assertEquals(pending.metadata(), opening.input().metadata());
            assertEquals(pending.receivedAt(), opening.input().receivedAt());
        }
    }

    /**
     * Review N2 positive seam: when a verified enrollment supports the handler's configuration store,
     * the combined branch of {@code acceptLiveInput} stages the inline config, commits the joined fenced
     * mutation, hands the exact batch to the mailbox and publishes it in reserved order — the supported
     * counterpart of {@link #liveInlineEnrollmentIsRejectedBeforeAnyStoreOrMailboxWrite(boolean)}.
     */
    @Test
    void supportedCombinedLiveInputEnrollsConfigAndDeliversTheExactMailboxBatchOnce() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("combined-live-input");
        store.save(task, false);
        InMemoryPushNotificationConfigStore configs = new InMemoryPushNotificationConfigStore();
        InMemoryCombinedEnrollment enrollment = new InMemoryCombinedEnrollment(store, configs);
        try (Rig rig = new Rig(store, null, configs, null, enrollment)) {
            LiveExecutorRegistry.Lease lease = rig.readyLease(task.id(), task.contextId());
            CompletableFuture<Optional<LiveInput>> read = lease.session().read().toCompletableFuture();

            TaskPushNotificationConfig inline = TaskPushNotificationConfig.builder()
                    .id("combined-config").url("https://example.test/combined").build();
            PendingTaskInput pending = new PendingTaskInput(message("combined-message", "combined"), List.of(),
                    MessageSendConfiguration.builder().taskPushNotificationConfig(inline).build(), Map.of(),
                    new PendingTaskInput.Admission(task.id(), task.contextId(), null, true, false));

            CommittedMutation committed = rig.handler.acceptLiveInput(lease, pending, "combined-command", false);

            assertEquals(2, committed.snapshot().task().generation());
            List<TaskPushNotificationConfig> stored = configs.getInfo(
                    new ListTaskPushNotificationConfigsParams(task.id())).configs();
            assertEquals(1, stored.size(), "the inline config is enrolled with the committed input");
            assertEquals(task.id(), stored.get(0).taskId(), "the inline config is defaulted to the live task");
            assertEquals("combined-config", stored.get(0).id());
            assertEquals("https://example.test/combined", stored.get(0).url());

            LiveInput delivered = read.get(2, TimeUnit.SECONDS).orElseThrow();
            assertEquals("combined-command", delivered.commandId());
            assertEquals(new LiveInput.BatchRange(2, 2), delivered.batchRange());
            assertEquals(List.of("combined"), textParts(delivered.input().message()));
            lease.session().stopAccepting();
            assertFalse(lease.session().read().toCompletableFuture().get(2, TimeUnit.SECONDS).isPresent(),
                    "the combined input is delivered exactly once");
        }
    }

    private static List<String> textParts(@org.jspecify.annotations.Nullable Message message) {
        if (message == null) {
            return List.of();
        }
        return message.parts().stream().filter(TextPart.class::isInstance).map(TextPart.class::cast)
                .map(TextPart::text).toList();
    }

    private static List<String> textPartsFromHistory(Task task) {
        return task.history().stream().flatMap(message -> textParts(message).stream()).toList();
    }

    private static Task active(String taskId) {
        return Task.builder().id(taskId).contextId(taskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).generation(1).build();
    }

    private static PendingTaskInput input(String taskId, String contextId, String messageId, String text) {
        return input(taskId, contextId, messageId, text, null);
    }

    private static PendingTaskInput input(String taskId, String contextId, String messageId, String text,
            Long generation) {
        MessageSendConfiguration configuration = generation == null ? null
                : MessageSendConfiguration.builder().ifGenerationMatch(generation).build();
        return new PendingTaskInput(message(messageId, text), List.<TaskArtifactUpdateEvent>of(), configuration,
                Map.of(), new PendingTaskInput.Admission(taskId, contextId, null, true, false));
    }

    private static Message message(String messageId, String text) {
        return Message.builder().messageId(messageId).role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart(text))).build();
    }

    private static RequestContext requestContext(String taskId, String contextId) {
        return new RequestContext.Builder().setTaskId(taskId).setContextId(contextId).build();
    }

    private static LiveAgentExecutor liveExecutor() {
        return new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
            }

            @Override
            public void executeLive(RequestContext context,
                    org.a2aproject.sdk.server.tasks.AgentEmitter emitter, LiveInputSession session) {
                session.markReady();
            }
        };
    }

    private static class RecordingHook implements EventEnqueueHook {
        final AtomicInteger reserved = new AtomicInteger();
        final AtomicInteger released = new AtomicInteger();
        final java.util.concurrent.CopyOnWriteArrayList<CommittedTaskBatch> batches =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        RecordingHook() {
        }

        @Override
        public void onEnqueue(EventQueueItem item) {
        }

        @Override
        public boolean handlesCommittedBatches() {
            return true;
        }

        @Override
        public void onCommittedBatchReserved(String taskId) {
            reserved.incrementAndGet();
        }

        @Override
        public void onCommittedBatch(CommittedTaskBatch batch) {
            batches.add(batch);
        }

        @Override
        public void onCommittedBatchReleased(String taskId) {
            released.incrementAndGet();
        }
    }

    private static void await(CountDownLatch latch) {
        boolean interrupted = false;
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (latch.getCount() != 0 && System.nanoTime() < deadline) {
                try {
                    if (latch.await(25, TimeUnit.MILLISECONDS)) {
                        return;
                    }
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            if (latch.getCount() != 0) {
                throw new AssertionError("timed out waiting for publication release");
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Test-only joined enrollment mirroring the JPA profile's order at in-memory fidelity: stage the
     * configuration write, then run the fenced joined mutation reserving the publication slot before the
     * commit. It exists to exercise {@code acceptLiveInput}'s supported combined branch without exposing
     * any new public seam and without enabling durable JPA live admission.
     */
    private static final class InMemoryCombinedEnrollment implements CombinedInputEnrollment {
        private final InMemoryTaskStore store;
        private final InMemoryPushNotificationConfigStore configs;

        InMemoryCombinedEnrollment(InMemoryTaskStore store, InMemoryPushNotificationConfigStore configs) {
            this.store = store;
            this.configs = configs;
        }

        @Override
        public boolean supportsCombinedInput(PushNotificationConfigStore configStore) {
            return configStore == configs;
        }

        @Override
        public CommittedMutation enrollAndCommit(PushNotificationConfigStore configStore, String taskId,
                ExecutionClaim liveClaim, TaskPushNotificationConfig config,
                @org.jspecify.annotations.Nullable String protocolVersion, TaskMutation mutation,
                TaskCommitSlotCallback slotCallback) {
            if (!supportsCombinedInput(configStore)) {
                throw new UnsupportedOperationError();
            }
            if (liveClaim.mode() != ExecutionClaim.Mode.LIVE || !taskId.equals(liveClaim.taskId())) {
                throw new IllegalArgumentException("combined live input requires the exact LIVE execution claim");
            }
            TaskPushNotificationConfig request = config.taskId() == null
                    ? TaskPushNotificationConfig.builder(config).taskId(taskId).build()
                    : config;
            // Staged configuration write first, then the joined fenced mutation in the same enrollment.
            configs.setInfo(request, protocolVersion);
            return store.mutateWithExecutionClaim(taskId, liveClaim, mutation, slotCallback);
        }
    }

    private static final class Rig implements AutoCloseable {
        final InMemoryTaskStore store;
        final InMemoryPushNotificationConfigStore configs;
        final MainEventBus bus = new MainEventBus();
        final InMemoryQueueManager queues;
        final MainEventBusProcessor processor;
        final DefaultRequestHandler handler;
        final @Nullable EventQueue mainQueue;
        final @Nullable EventEnqueueHook hook;

        Rig(InMemoryTaskStore store, @Nullable EventEnqueueHook hook) {
            this(store, hook, new InMemoryPushNotificationConfigStore(), null);
        }

        Rig(InMemoryTaskStore store, @Nullable EventEnqueueHook hook,
                String taskId) {
            this(store, hook, new InMemoryPushNotificationConfigStore(), taskId);
        }

        Rig(InMemoryTaskStore store, @Nullable EventEnqueueHook hook,
                InMemoryPushNotificationConfigStore configs) {
            this(store, hook, configs, null);
        }

        Rig(InMemoryTaskStore store, @org.jspecify.annotations.Nullable EventEnqueueHook hook,
                InMemoryPushNotificationConfigStore configs, @Nullable String taskId) {
            this(store, hook, configs, taskId, null);
        }

        Rig(InMemoryTaskStore store, @org.jspecify.annotations.Nullable EventEnqueueHook hook,
                InMemoryPushNotificationConfigStore configs, @Nullable String taskId,
                @Nullable CombinedInputEnrollment enrollment) {
            this.store = store;
            this.configs = configs;
            this.hook = hook;
            this.queues = new InMemoryQueueManager(store, bus);
            if (hook == null) {
                this.mainQueue = null;
            } else {
                if (taskId == null) {
                    throw new IllegalArgumentException("a hook fixture requires a task ID");
                }
                this.mainQueue = EventQueueUtil.getEventQueueBuilder(bus).taskId(taskId)
                        .taskStateProvider(store).hook(hook).build();
                queues.add(taskId, mainQueue);
            }
            this.processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
            this.processor.setPushNotificationExecutor(Runnable::run);
            this.handler = DefaultRequestHandler.builder().agentExecutor(liveExecutor()).taskStore(store)
                    .queueManager(queues).pushConfigStore(configs).combinedInputEnrollment(enrollment)
                    .mainEventBusProcessor(processor)
                    .executor(Runnable::run).eventConsumerExecutor(Runnable::run).authorizationRequired(false)
                    .build();
        }

        LiveExecutorRegistry.Lease readyLease(String taskId, String contextId) {
            LiveExecutorRegistry.Lease lease = handler.reserveLiveExecutor(taskId, liveExecutor(),
                    requestContext(taskId, contextId));
            lease.session().markReady();
            return lease;
        }

        @Override
        public void close() {
            handler.closePublicationReconciler();
            EventQueueUtil.stop(processor);
            if (mainQueue != null) {
                mainQueue.close(true);
            }
        }
    }
}
