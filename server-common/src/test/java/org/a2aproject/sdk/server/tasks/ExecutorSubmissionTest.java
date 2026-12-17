package org.a2aproject.sdk.server.tasks;

import static org.a2aproject.sdk.jsonrpc.common.json.JsonUtil.fromJson;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.ClaimedEventQueueItem;
import org.a2aproject.sdk.server.events.CommittedBatchListener;
import org.a2aproject.sdk.server.events.CommittedTaskBatch;
import org.a2aproject.sdk.server.events.EventEnqueueHook;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.EventQueueItem;
import org.a2aproject.sdk.server.events.EventQueueUtil;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.events.MainEventBusProcessorCallback;
import org.a2aproject.sdk.server.events.MainEventBusProcessorTestSupport;
import org.a2aproject.sdk.server.events.OrderedTaskPublisher;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TimelineEntry;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ExecutorSubmissionTest {
    private static final String TASK_JSON = """
            {"id":"proposal-task","contextId":"proposal-context",
             "status":{"state":"TASK_STATE_WORKING"}}
            """;

    private MainEventBusProcessor processor;
    private MainEventBus bus;
    private InMemoryTaskStore store;
    private InMemoryQueueManager queueManager;

    private static final class TaskSpecificUnknownStore extends InMemoryTaskStore {
        TaskSpecificUnknownStore(Clock clock, Set<String> unknownTaskIds) {
            super((point, taskId, proposed) -> {
                if (point == CommitFaultPoint.AFTER_REPLACEMENT && unknownTaskIds.remove(taskId)) {
                    throw new IllegalStateException("injected lost storage acknowledgement");
                }
            }, clock, true);
        }
    }

    @BeforeEach
    void startProcessor() {
        store = new InMemoryTaskStore();
        bus = new MainEventBus();
        queueManager = new InMemoryQueueManager(store, bus);
        processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queueManager);
        EventQueueUtil.start(processor);
    }

    private void installLiveStore(InMemoryTaskStore liveStore) {
        installLiveStore(liveStore, new MainEventBus());
    }

    private void installLiveStore(InMemoryTaskStore liveStore, MainEventBus eventBus) {
        EventQueueUtil.stop(processor);
        store = liveStore;
        bus = eventBus;
        queueManager = new InMemoryQueueManager(store, bus);
        processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queueManager);
    }

    private void installLiveStore(InMemoryTaskStore liveStore, OrderedTaskPublisher publisher,
            boolean rejectShutdownSubmission, AtomicInteger rejectedSubmissions) {
        EventQueueUtil.stop(processor);
        store = liveStore;
        bus = new MainEventBus();
        queueManager = new InMemoryQueueManager(store, bus);
        processor = rejectShutdownSubmission
                ? MainEventBusProcessorTestSupport.withShutdownFinalizerExecutor(
                        bus, store, PushNotificationSender.NOOP, queueManager, publisher, finalizer -> {
                            rejectedSubmissions.incrementAndGet();
                            throw new RejectedExecutionException("injected shutdown finalizer submission rejection");
                        })
                : MainEventBusProcessorTestSupport.withPublisher(
                        bus, store, PushNotificationSender.NOOP, queueManager, publisher);
    }

    private static final class HeldUnknownOutcomeStore extends InMemoryTaskStore {
        private final boolean afterReplacement;
        private final AtomicBoolean inject = new AtomicBoolean();
        private final CountDownLatch recoveryStarted = new CountDownLatch(1);
        private final CountDownLatch allowRecovery = new CountDownLatch(1);

        HeldUnknownOutcomeStore(boolean afterReplacement) {
            super(true);
            this.afterReplacement = afterReplacement;
        }

        void injectNextMutation() {
            inject.set(true);
        }

        @Override
        public CommittedMutation mutate(String taskId, TaskMutation mutation, TaskCommitSlotCallback callback) {
            if (!afterReplacement && inject.compareAndSet(true, false)) {
                throw new TaskMutationOutcomeUnknownException(taskId, "injected unknown before replacement");
            }
            CommittedMutation committed = super.mutate(taskId, mutation, callback);
            if (afterReplacement && inject.compareAndSet(true, false)) {
                throw new TaskMutationOutcomeUnknownException(taskId, "injected unknown after replacement");
            }
            return committed;
        }

        @Override
        public boolean beginExecutionRecovery(ExecutionClaim claim) {
            recoveryStarted.countDown();
            try {
                if (!allowRecovery.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("recovery release timed out");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return super.beginExecutionRecovery(claim);
        }
    }

    private record HeldUnknownProposal(
            InMemoryTaskStoreTestSupport.FaultInjectingStore store,
            MainEventBus bus,
            InMemoryQueueManager queues,
            MainEventBusProcessor processor,
            String taskId,
            String correlationId,
            EventQueue origin,
            EventQueue main,
            EventQueue observer,
            CompletionStage<ProposalResult> observed,
            CountDownLatch callbackEntered,
            CountDownLatch releaseCallback,
            CountDownLatch callbackExited,
            AtomicReference<@Nullable ProposalResult> callbackResult,
            AtomicReference<@Nullable Throwable> callbackFailure) {}

    @AfterEach
    void stopProcessor() {
        EventQueueUtil.stop(processor);
    }

    @Test
    void admittedProposalCompletesOnlyAfterDelayedAuthorityAndDoesNotFanOut() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        CountDownLatch enteredAuthority = new CountDownLatch(1);
        CountDownLatch releaseAuthority = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        calls.incrementAndGet();
                        enteredAuthority.countDown();
                        await(releaseAuthority);
                        return new ProposalResult.Committed(proposal.correlationId(),
                                new TaskSnapshot(proposal.proposedTask(), new TaskRevision(2)), List.of(), false);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofSeconds(2), Duration.ofSeconds(2));
        EventQueue main = EventQueueUtil.getEventQueueBuilder(bus)
                .taskId(task.id())
                .mainEventBus(bus)
                .build();
        EventQueue producer = main.tap();
        EventQueue unrelatedObserver = main.tap();
        TaskProposal proposal = new TaskProposal("proposal-1", base, task);

        var result = service.submitTask(proposal, producer);

        assertTrue(enteredAuthority.await(2, TimeUnit.SECONDS));
        assertFalse(result.toCompletableFuture().isDone(), "admission must not imply commitment");
        releaseAuthority.countDown();
        ProposalResult observed = result.toCompletableFuture().get(2, TimeUnit.SECONDS);

        assertEquals("proposal-1", observed.correlationId());
        assertTrue(observed instanceof ProposalResult.Committed);
        assertEquals(1, calls.get(), "one admitted proposal is processed once");
        assertNull(unrelatedObserver.dequeueEventItem(0), "executor-local result must not fan out");
    }

    @Test
    void expiryRecoveryFencesQueuedOutputFromPausedOrdinaryWorker() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        InMemoryTaskStore recoveryStore = new InMemoryTaskStore(clock, true);
        MainEventBus recoveryBus = new MainEventBus();
        InMemoryQueueManager recoveryQueueManager = new InMemoryQueueManager(recoveryStore, recoveryBus);
        MainEventBusProcessor recoveryProcessor = new MainEventBusProcessor(recoveryBus, recoveryStore,
                PushNotificationSender.NOOP, recoveryQueueManager);
        ProcessLocalExecutionRecovery recovery = new ProcessLocalExecutionRecovery(recoveryStore, recoveryProcessor);
        String taskId = "paused-ordinary-expiry";
        Task active = Task.builder().id(taskId).contextId("paused-ordinary-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build();
        recoveryStore.save(active, false);
        ExecutionClaim obsolete = recoveryStore.acquireExecutionClaim(taskId, "paused-worker",
                ExecutionClaim.Mode.ORDINARY, Duration.ofSeconds(1)).orElseThrow();
        TaskStatusUpdateEvent obsoleteFinal = TaskStatusUpdateEvent.builder().taskId(taskId)
                .contextId(active.contextId()).status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build();
        recoveryQueueManager.createOrTap(taskId);
        EventQueue mainQueue = recoveryQueueManager.get(taskId);
        assertNotNull(mainQueue);
        mainQueue.enqueueItem(new ClaimedEventQueueItem(obsoleteFinal, obsolete));

        String liveExitTaskId = "live-exit-unread-input";
        String liveExitContextId = "live-exit-context";
        Message acceptedBeforeExit = Message.builder().messageId("accepted-before-live-exit")
                .role(Message.Role.ROLE_USER).taskId(liveExitTaskId).contextId(liveExitContextId)
                .parts(new org.a2aproject.sdk.spec.TextPart("accepted before executor exit")).build();
        Task liveExitTask = Task.builder().id(liveExitTaskId).contextId(liveExitContextId)
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of(acceptedBeforeExit)).build();
        recoveryStore.save(liveExitTask, false);
        ExecutionClaim liveExitClaim = recoveryStore.acquireExecutionClaim(liveExitTaskId, "live-owner-with-unread-input",
                ExecutionClaim.Mode.LIVE, Duration.ofMinutes(1)).orElseThrow();
        recoveryQueueManager.createOrTap(liveExitTaskId);
        EventQueue liveExitQueue = recoveryQueueManager.get(liveExitTaskId);
        assertNotNull(liveExitQueue);

        CountDownLatch failedPublication = new CountDownLatch(2);
        recoveryProcessor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String processedTaskId, Event event) {
                if ((taskId.equals(processedTaskId) || liveExitTaskId.equals(processedTaskId))
                        && event instanceof TaskStatusUpdateEvent update
                        && update.status().state() == TaskState.TASK_STATE_FAILED) {
                    failedPublication.countDown();
                }
            }

            @Override
            public void onTaskFinalized(String processedTaskId) {
            }
        });
        try {
            clock.advance(Duration.ofSeconds(2));
            recovery.scanExpiredClaims();
            // This exact recovery seam is also called by live-worker completion when committed
            // mailbox input remains unread at executor exit.
            recovery.recover(liveExitClaim);
            assertEquals(TaskState.TASK_STATE_FAILED, recoveryStore.get(taskId).status().state());
            assertNull(recoveryStore.currentExecutionClaim(taskId));
            Task failedLiveExit = recoveryStore.get(liveExitTaskId);
            assertNotNull(failedLiveExit);
            assertEquals(TaskState.TASK_STATE_FAILED, failedLiveExit.status().state());
            assertEquals(liveExitTask.history(), failedLiveExit.history(),
                    "live-exit recovery preserves previously accepted input");
            assertNull(recoveryStore.currentExecutionClaim(liveExitTaskId));

            EventQueueUtil.start(recoveryProcessor);
            assertTrue(failedPublication.await(2, TimeUnit.SECONDS));
            assertTrue(mainQueue.awaitDrained(2, TimeUnit.SECONDS));
            assertTrue(liveExitQueue.awaitDrained(2, TimeUnit.SECONDS));
            assertEquals(TaskState.TASK_STATE_FAILED, recoveryStore.get(taskId).status().state(),
                    "the already queued terminal output from the obsolete epoch must be discarded");
        } finally {
            recovery.close();
            EventQueueUtil.stop(recoveryProcessor);
        }
    }

    @Test
    void foreignRecoveryPublishesOnceThroughTheOriginalProcessorsQueueManager() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        InMemoryTaskStore authority = new InMemoryTaskStore(clock, true);
        String taskId = "cross-handler-recovery-publication";
        Task active = Task.builder().id(taskId).contextId(taskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
        authority.save(active, false);

        MainEventBus busA = new MainEventBus();
        InMemoryQueueManager queuesA = new InMemoryQueueManager(authority, busA);
        AtomicInteger reservationHookCalls = new AtomicInteger();
        EventEnqueueHook recoveryHook = new EventEnqueueHook() {
            @Override
            public void onEnqueue(EventQueueItem item) {
            }

            @Override
            public boolean handlesCommittedBatches() {
                return true;
            }

            @Override
            public void onCommittedBatchReserved(String reservedTaskId) {
                reservationHookCalls.incrementAndGet();
            }
        };
        EventQueue mainA = new EventQueue.EventQueueBuilder().taskId(taskId).mainEventBus(busA)
                .hook(recoveryHook).build();
        queuesA.add(taskId, mainA);
        EventQueue observerA1 = mainA.tap();
        EventQueue observerA2 = mainA.tap();
        AtomicInteger aTapCount = new AtomicInteger();
        CountDownLatch aPublicationHeld = new CountDownLatch(1);
        CountDownLatch releaseAPublication = new CountDownLatch(1);
        MainEventBusProcessor processorA = new MainEventBusProcessor(busA, authority, PushNotificationSender.NOOP,
                queuesA);
        processorA.addCommittedBatchListener(batch -> {
            if (taskId.equals(batch.taskId()) && batch.isFinal()) {
                aTapCount.incrementAndGet();
                aPublicationHeld.countDown();
                await(releaseAPublication);
            }
        });

        MainEventBus busB = new MainEventBus();
        InMemoryQueueManager queuesB = new InMemoryQueueManager(authority, busB);
        EventQueue mainB = queuesB.getEventQueueBuilder(taskId).build();
        queuesB.add(taskId, mainB);
        EventQueue observerB = mainB.tap();
        MainEventBusProcessor processorB = new MainEventBusProcessor(busB, authority, PushNotificationSender.NOOP,
                queuesB);
        ExecutionClaim original = authority.acquireExecutionClaim(taskId, "handler-a", ExecutionClaim.Mode.ORDINARY,
                Duration.ofMinutes(1), processorA, null, null).orElseThrow();
        ProcessLocalExecutionRecovery recoveryB = new ProcessLocalExecutionRecovery(authority, processorB);
        java.util.concurrent.ExecutorService recoveryThread = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var firstRecovery = recoveryThread.submit(() -> recoveryB.recover(original));
            assertTrue(aPublicationHeld.await(3, TimeUnit.SECONDS), "A's ordered publication should be held");
            Task committed = authority.get(taskId);
            assertEquals(TaskState.TASK_STATE_FAILED, committed.status().state());
            assertEquals(2, committed.generation(), "recovery commits one terminal generation");
            ExecutionClaim recoveryClaim = authority.currentExecutionClaim(taskId);
            assertNotNull(recoveryClaim);
            assertEquals(ExecutionClaim.Mode.RECOVERY, recoveryClaim.mode());
            assertTrue(authority.renewExecutionClaim(recoveryClaim, Duration.ofMinutes(1)).isEmpty(),
                    "an in-flight attempt cannot replace the exact token that must settle publication");
            assertEquals(recoveryClaim, authority.currentExecutionClaim(taskId));
            assertEquals(0, reservationHookCalls.get(),
                    "recovery reserves the local ordering slot without entering the request reservation hook");

            clock.advance(Duration.ofSeconds(31));
            recoveryB.scanExpiredClaims();
            assertEquals(recoveryClaim, authority.currentExecutionClaim(taskId),
                    "a second scan cannot replace or release an unsettled recovery attempt");
            assertEquals(1, aTapCount.get(), "the terminal batch is committed and tapped once");
            assertEquals(0, observerA1.size());
            assertEquals(0, observerA2.size());
            assertEquals(0, observerB.size(), "B's queue manager receives no foreign publication");
            recoveryB.close();
            assertEquals(recoveryClaim, authority.currentExecutionClaim(taskId),
                    "scanner shutdown does not replace or retire an attempt whose ordered publication is pending");

            releaseAPublication.countDown();
            firstRecovery.get(3, TimeUnit.SECONDS);
            assertNull(authority.currentExecutionClaim(taskId), "ownership releases after A's publication settles");
            for (EventQueue originalObserver : List.of(observerA1, observerA2)) {
                assertInstanceOf(TaskStatusUpdateEvent.class, originalObserver.dequeueEventItem(0).getEvent());
                assertNull(originalObserver.dequeueEventItem(0), "each original A observer receives one batch event");
            }
            assertEquals(0, observerB.size());
            assertEquals(1, aTapCount.get());
        } finally {
            releaseAPublication.countDown();
            recoveryThread.shutdownNow();
            recoveryB.close();
            observerA1.close(true);
            observerA2.close(true);
            observerB.close(true);
            mainA.close(true);
            mainB.close(true);
        }
    }

    @Test
    void publicationAcknowledgementFailureRereadsTerminalTaskWithoutDuplicateDelivery() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        InMemoryTaskStore authority = new InMemoryTaskStore(clock, true);
        String taskId = "recovery-publication-ack-failure";
        Task active = Task.builder().id(taskId).contextId(taskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
        authority.save(active, false);
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(authority, bus);
        EventQueue main = new EventQueue.EventQueueBuilder().taskId(taskId).mainEventBus(bus).build();
        queues.add(taskId, main);
        EventQueue observer = main.tap();
        AtomicBoolean failAcknowledgement = new AtomicBoolean(true);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, authority, PushNotificationSender.NOOP, queues) {
            @Override
            public CommittedMutation commitRecoveryAndPublish(String committedTaskId,
                    org.a2aproject.sdk.server.tasks.TaskMutation mutation, ExecutionClaim recoveryClaim) {
                CommittedMutation committed = super.commitRecoveryAndPublish(committedTaskId, mutation, recoveryClaim);
                if (failAcknowledgement.compareAndSet(true, false)) {
                    throw new IllegalStateException("simulated lost ordered-publication acknowledgement");
                }
                return committed;
            }
        };
        AtomicInteger terminalTaps = new AtomicInteger();
        processor.addCommittedBatchListener(batch -> {
            if (taskId.equals(batch.taskId()) && batch.isFinal()) {
                terminalTaps.incrementAndGet();
            }
        });
        ProcessLocalExecutionRecovery recovery = new ProcessLocalExecutionRecovery(authority, processor);
        ExecutionClaim expired = authority.acquireExecutionClaim(taskId, "publication-owner",
                ExecutionClaim.Mode.ORDINARY, Duration.ofSeconds(1)).orElseThrow();
        clock.advance(Duration.ofSeconds(2));
        try {
            recovery.scanExpiredClaims();
            assertEquals(TaskState.TASK_STATE_FAILED, authority.get(taskId).status().state());
            ExecutionClaim retry = authority.currentExecutionClaim(taskId);
            assertNotNull(retry);
            assertEquals(ExecutionClaim.Mode.RECOVERY, retry.mode());
            assertEquals(1, terminalTaps.get());
            assertInstanceOf(TaskStatusUpdateEvent.class, observer.dequeueEventItem(0).getEvent());
            assertNull(observer.dequeueEventItem(0), "the terminal batch was delivered once before acknowledgement loss");

            recovery.scanExpiredClaims();
            assertNull(authority.currentExecutionClaim(taskId),
                    "retry rereads the already-terminal task and retires the exact recovery claim");
            assertEquals(1, terminalTaps.get(), "settlement cannot publish the terminal generation twice");
            assertNull(observer.dequeueEventItem(0));
        } finally {
            recovery.close();
            observer.close(true);
            main.close(true);
        }
    }

    @Test
    void unknownMutationOutcomeFencesOutputAndFailsTheRereadActiveTask() throws Exception {
        AtomicBoolean injectUnknownOutcome = new AtomicBoolean(true);
        InMemoryTaskStore recoveryStore = new InMemoryTaskStore(null, (point, taskId, proposed) -> {
            if (point == InMemoryTaskStore.CommitFaultPoint.AFTER_REPLACEMENT
                    && injectUnknownOutcome.compareAndSet(true, false)) {
                throw new IllegalStateException("simulated lost storage acknowledgement");
            }
        }, true);
        MainEventBus recoveryBus = new MainEventBus();
        InMemoryQueueManager recoveryQueueManager = new InMemoryQueueManager(recoveryStore, recoveryBus);
        MainEventBusProcessor recoveryProcessor = new MainEventBusProcessor(recoveryBus, recoveryStore,
                PushNotificationSender.NOOP, recoveryQueueManager);
        ProcessLocalExecutionRecovery recovery = new ProcessLocalExecutionRecovery(recoveryStore, recoveryProcessor);
        // A later handler sharing the processor must not replace the processor's authority dispatch.
        ProcessLocalExecutionRecovery sharedProcessorPeer = new ProcessLocalExecutionRecovery(
                new InMemoryTaskStore(true), recoveryProcessor);
        String taskId = "unknown-outcome-recovery";
        Task active = Task.builder().id(taskId).contextId("unknown-outcome-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
        recoveryStore.save(active, false);
        ExecutionClaim claim = recoveryStore.acquireExecutionClaim(taskId, "uncertain-worker",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1), recoveryProcessor, null, null).orElseThrow();
        TaskStatusUpdateEvent uncertainOutput = TaskStatusUpdateEvent.builder().taskId(taskId)
                .contextId(active.contextId()).status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build();
        EventQueue child = recoveryQueueManager.createOrTap(taskId);
        EventQueue mainQueue = recoveryQueueManager.get(taskId);
        assertNotNull(mainQueue);
        CountDownLatch failedPublication = new CountDownLatch(1);
        recoveryProcessor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String processedTaskId, Event event) {
                if (taskId.equals(processedTaskId) && event instanceof TaskStatusUpdateEvent update
                        && update.status().state() == TaskState.TASK_STATE_FAILED) {
                    failedPublication.countDown();
                }
            }

            @Override
            public void onTaskFinalized(String processedTaskId) {
            }
        });
        mainQueue.enqueueItem(new ClaimedEventQueueItem(uncertainOutput, claim));
        try {
            EventQueueUtil.start(recoveryProcessor);
            assertTrue(failedPublication.await(3, TimeUnit.SECONDS));
            assertTrue(mainQueue.awaitDrained(3, TimeUnit.SECONDS));
            Task recovered = recoveryStore.get(taskId);
            assertNotNull(recovered);
            assertEquals(TaskState.TASK_STATE_FAILED, recovered.status().state());
            assertEquals(active.history(), recovered.history(), "recovery preserves accepted task data");
            Awaitility.await().atMost(3, TimeUnit.SECONDS)
                    .until(() -> recoveryStore.currentExecutionClaim(taskId) == null);
            assertNull(recoveryStore.currentExecutionClaim(taskId));
            assertFalse(injectUnknownOutcome.get(), "the injected unknown storage outcome was exercised");
        } finally {
            recovery.close();
            sharedProcessorPeer.close();
            EventQueueUtil.stop(recoveryProcessor);
            child.close(true);
        }
    }

    private static OpeningTaskInput openingInput(String taskId, String contextId, AtomicInteger configOperations) {
        Message message = Message.builder().messageId("opening-" + taskId).role(Message.Role.ROLE_USER)
                .taskId(taskId).contextId(contextId).parts(List.of(new org.a2aproject.sdk.spec.TextPart("open")))
                .build();
        PendingTaskInput pending = new PendingTaskInput(message, List.of(), null, null,
                new PendingTaskInput.Admission(taskId, contextId, null, true, false));
        return new OpeningTaskInput(pending, () -> {
            configOperations.incrementAndGet();
            return null;
        });
    }

    private void assertOldClaimCannotPlan(String taskId, ExecutionClaim original,
            ExecutionClaimAuthority authority, ExecutionClaim quarantined) {
        AtomicInteger planningCalls = new AtomicInteger();
        assertThrows(TaskMutationNotCommittedException.class, () -> authority.mutateWithExecutionClaim(taskId,
                original, current -> {
                    planningCalls.incrementAndGet();
                    throw new AssertionError("stale claim reached the mutation planner");
                }, TaskCommitSlotCallback.NONE));
        assertEquals(0, planningCalls.get());
        assertEquals(quarantined, authority.currentExecutionClaim(taskId));
    }

    @Test
    void unknownOpeningMaterializationQuarantinesBeforeRecoveryAndSuppressesSpeculativeOutput() throws Exception {
        for (boolean afterReplacement : List.of(false, true)) {
            HeldUnknownOutcomeStore faultStore = new HeldUnknownOutcomeStore(afterReplacement);
            installLiveStore(faultStore);
            String taskId = "unknown-opening-" + afterReplacement;
            String contextId = taskId + "-context";
            ExecutionClaim original = faultStore.acquireExecutionClaim(taskId, "opening-owner",
                    ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1), processor, null, null).orElseThrow();
            EventQueue producer = queueManager.createOrTap(taskId);
            EventQueue main = queueManager.get(taskId);
            assertNotNull(main);
            EventQueue observer = main.tap();
            AtomicInteger configOperations = new AtomicInteger();
            OpeningTaskInput opening = openingInput(taskId, contextId, configOperations);
            producer.retainOpeningInput(opening);
            Task initial = Task.builder().id(taskId).contextId(contextId)
                    .status(new TaskStatus(TaskState.TASK_STATE_SUBMITTED))
                    .history(List.of(java.util.Objects.requireNonNull(opening.input().message())))
                    .generation(1).build();
            processor.registerInitialTask(taskId, initial);
            faultStore.injectNextMutation();
            producer.enqueueItem(new ClaimedEventQueueItem(TaskStatusUpdateEvent.builder().taskId(taskId)
                    .contextId(contextId).status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build(),
                    original));
            EventQueueUtil.start(processor);

            assertTrue(faultStore.recoveryStarted.await(2, TimeUnit.SECONDS));
            ExecutionClaim quarantined = faultStore.currentExecutionClaim(taskId);
            assertNotNull(quarantined);
            assertEquals(ExecutionClaim.Mode.RECOVERY, quarantined.mode());
            assertTrue(quarantined.epoch() > original.epoch());
            assertOldClaimCannotPlan(taskId, original, faultStore, quarantined);
            assertEquals(1, configOperations.get(), "opening enrollment completed before recovery handoff");
            assertNull(observer.dequeueEventItem(0), "the uncertain opening status is never speculatively fanned out");
            assertTrue(main.awaitDrained(2, TimeUnit.SECONDS), "the event permit settles before recovery runs");
            if (afterReplacement) {
                assertEquals(TaskState.TASK_STATE_INPUT_REQUIRED, faultStore.get(taskId).status().state());
                assertEquals(2L, faultStore.get(taskId).generation());
            } else {
                assertNull(faultStore.get(taskId), "a pre-replacement uncertainty leaves no visible Task");
            }

            faultStore.allowRecovery.countDown();
            if (afterReplacement) {
                EventQueueItem recoveryEvent = observer.dequeueEventItem(2_000);
                assertNotNull(recoveryEvent);
                assertEquals(TaskState.TASK_STATE_FAILED,
                        assertInstanceOf(TaskStatusUpdateEvent.class, recoveryEvent.getEvent()).status().state());
                assertEquals(TaskState.TASK_STATE_FAILED, faultStore.get(taskId).status().state());
            } else {
                assertNull(faultStore.get(taskId), "recovery leaves an absent task absent");
                assertNull(observer.dequeueEventItem(0));
            }
            assertTrue(main.awaitDrained(2, TimeUnit.SECONDS));
            observer.close(true);
            producer.close(true);
        }
    }

    @Test
    void unknownFullTaskProposalKeepsCorrelatedIndeterminateResultAndQuarantinesBothStoreOutcomes()
            throws Exception {
        for (boolean afterReplacement : List.of(false, true)) {
            HeldUnknownOutcomeStore faultStore = new HeldUnknownOutcomeStore(afterReplacement);
            installLiveStore(faultStore);
            String taskId = "unknown-proposal-" + afterReplacement;
            Task initial = Task.builder().id(taskId).contextId(taskId + "-context")
                    .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
            faultStore.save(initial, false);
            TaskSnapshot base = faultStore.readSnapshot(taskId);
            ExecutionClaim original = faultStore.acquireExecutionClaim(taskId, "proposal-owner",
                    ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1), processor, null, null).orElseThrow();
            EventQueue producer = queueManager.createOrTap(taskId);
            EventQueue main = queueManager.get(taskId);
            assertNotNull(main);
            EventQueue observer = main.tap();
            String correlationId = "correlated-unknown-" + afterReplacement;
            Task proposed = Task.builder(initial).status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED))
                    .metadata(java.util.Map.of("proposal", true)).build();
            ExecutorSubmissionService service = new ExecutorSubmissionService(
                    ExecutorSubmissionService.forTaskStore(faultStore, original), requestContext(initial, base),
                    Duration.ofSeconds(2), Duration.ofSeconds(2));
            faultStore.injectNextMutation();
            java.util.concurrent.CompletionStage<ProposalResult> completion = service.submitTask(
                    new TaskProposal(correlationId, base, proposed), producer);
            EventQueueUtil.start(processor);

            assertTrue(faultStore.recoveryStarted.await(2, TimeUnit.SECONDS));
            ProposalResult.Failed result = assertInstanceOf(ProposalResult.Failed.class,
                    completion.toCompletableFuture().get(2, TimeUnit.SECONDS));
            assertEquals(correlationId, result.correlationId());
            assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE, result.certainty());
            assertInstanceOf(TaskMutationOutcomeUnknownException.class, result.cause());
            ExecutionClaim quarantined = faultStore.currentExecutionClaim(taskId);
            assertNotNull(quarantined);
            assertEquals(ExecutionClaim.Mode.RECOVERY, quarantined.mode());
            assertTrue(quarantined.epoch() > original.epoch());
            assertOldClaimCannotPlan(taskId, original, faultStore, quarantined);
            assertTrue(main.awaitDrained(2, TimeUnit.SECONDS), "proposal delivery and permit settle before handoff");
            assertNull(observer.dequeueEventItem(0), "no uncertain proposal is delivered as a shared event");
            if (afterReplacement) {
                assertEquals(TaskState.TASK_STATE_INPUT_REQUIRED, faultStore.get(taskId).status().state());
                assertEquals(java.util.Map.of("proposal", true), faultStore.get(taskId).metadata());
            } else {
                assertEquals(base, faultStore.readSnapshot(taskId));
            }

            faultStore.allowRecovery.countDown();
            EventQueueItem recoveryEvent = observer.dequeueEventItem(2_000);
            assertNotNull(recoveryEvent);
            assertEquals(TaskState.TASK_STATE_FAILED,
                    assertInstanceOf(TaskStatusUpdateEvent.class, recoveryEvent.getEvent()).status().state());
            assertEquals(TaskState.TASK_STATE_FAILED, faultStore.get(taskId).status().state());
            assertTrue(main.awaitDrained(2, TimeUnit.SECONDS));
            observer.close(true);
            producer.close(true);
        }
    }

    @Test
    void unknownProposalCompletionKeepsQuarantineUnavailableToExpiryScanner() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T00:00:00Z"));
        InMemoryTaskStoreTestSupport.FaultInjectingStore faultStore =
                InMemoryTaskStoreTestSupport.withUnknownAfterReplacement(clock);
        installLiveStore(faultStore);
        String taskId = "unknown-proposal-completion-boundary";
        Task initial = Task.builder().id(taskId).contextId(taskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
        faultStore.save(initial, false);
        TaskSnapshot base = faultStore.readSnapshot(taskId);
        ExecutionClaim original = faultStore.acquireExecutionClaim(taskId, "proposal-owner",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1), processor, null, null).orElseThrow();
        EventQueue producer = queueManager.createOrTap(taskId);
        EventQueue main = queueManager.get(taskId);
        assertNotNull(main);
        EventQueue observer = main.tap();
        String correlationId = "correlated-expiring-unknown-proposal";
        Task proposed = Task.builder(initial).status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build();
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(faultStore, original), requestContext(initial, base),
                Duration.ofSeconds(10), Duration.ofSeconds(10));
        CountDownLatch resultCompletionEntered = new CountDownLatch(1);
        CountDownLatch releaseResultCompletion = new CountDownLatch(1);
        faultStore.failAfterNextReplacement();
        CompletionStage<ProposalResult> observed = service.submitTask(
                new TaskProposal(correlationId, base, proposed), producer);
        service.completion(correlationId).orElseThrow().thenAccept(ignored -> {
            resultCompletionEntered.countDown();
            await(releaseResultCompletion);
        });
        ProcessLocalExecutionRecovery recovery = new ProcessLocalExecutionRecovery(faultStore, processor);
        try {
            EventQueueUtil.start(processor);
            assertTrue(resultCompletionEntered.await(3, TimeUnit.SECONDS),
                    "the correlated completion reaches its controlled callback");
            ExecutionClaim quarantined = faultStore.currentExecutionClaim(taskId);
            assertNotNull(quarantined);
            assertEquals(ExecutionClaim.Mode.RECOVERY, quarantined.mode());

            clock.advance(Duration.ofMinutes(2));
            assertTrue(faultStore.expiredExecutionClaims(32).isEmpty(),
                    "an expired quarantine stays excluded until proposal completion settles");
            recovery.scanExpiredClaims();
            assertEquals(quarantined, faultStore.currentExecutionClaim(taskId));
            assertEquals(TaskState.TASK_STATE_INPUT_REQUIRED, faultStore.get(taskId).status().state());
            assertNull(observer.dequeueEventItem(0), "recovery cannot publish a terminal event early");

            releaseResultCompletion.countDown();
            ProposalResult.Failed result = assertInstanceOf(ProposalResult.Failed.class,
                    observed.toCompletableFuture().get(3, TimeUnit.SECONDS));
            assertEquals(correlationId, result.correlationId());
            assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE, result.certainty());
            assertTrue(main.awaitDrained(3, TimeUnit.SECONDS), "proposal delivery and permit settle before recovery");
            EventQueueItem recovered = observer.dequeueEventItem(2_000);
            assertNotNull(recovered, "recovery publishes after result settlement");
            assertEquals(TaskState.TASK_STATE_FAILED,
                    assertInstanceOf(TaskStatusUpdateEvent.class, recovered.getEvent()).status().state());
            assertEquals(TaskState.TASK_STATE_FAILED, faultStore.get(taskId).status().state());
        } finally {
            releaseResultCompletion.countDown();
            recovery.close();
            observer.close(true);
            producer.close(true);
        }
    }

    @Test
    void unknownProposalCallbackCanAwaitAnotherTaskWithoutBlockingEventBus() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T00:00:00Z"));
        InMemoryTaskStoreTestSupport.FaultInjectingStore faultStore =
                InMemoryTaskStoreTestSupport.withUnknownAfterReplacement(clock);
        installLiveStore(faultStore);

        String firstTaskId = "unknown-proposal-callback-first";
        String secondTaskId = "unknown-proposal-callback-second";
        Task firstInitial = Task.builder().id(firstTaskId).contextId(firstTaskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
        Task secondInitial = Task.builder().id(secondTaskId).contextId(secondTaskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
        faultStore.save(firstInitial, false);
        faultStore.save(secondInitial, false);
        TaskSnapshot firstBase = faultStore.readSnapshot(firstTaskId);
        TaskSnapshot secondBase = faultStore.readSnapshot(secondTaskId);
        ExecutionClaim firstClaim = faultStore.acquireExecutionClaim(firstTaskId, "first-proposal-owner",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1), processor, null, null).orElseThrow();
        ExecutionClaim secondClaim = faultStore.acquireExecutionClaim(secondTaskId, "second-proposal-owner",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1), processor, null, null).orElseThrow();

        EventQueue firstProducer = queueManager.createOrTap(firstTaskId);
        EventQueue firstMain = queueManager.get(firstTaskId);
        assertNotNull(firstMain);
        EventQueue firstObserver = firstMain.tap();
        EventQueue secondProducer = queueManager.createOrTap(secondTaskId);
        EventQueue secondMain = queueManager.get(secondTaskId);
        assertNotNull(secondMain);
        ExecutorSubmissionService firstService = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(faultStore, firstClaim), Duration.ofSeconds(5),
                Duration.ofSeconds(5));
        ExecutorSubmissionService secondService = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(faultStore, secondClaim), Duration.ofSeconds(5),
                Duration.ofSeconds(5));
        String firstCorrelation = "first-correlated-indeterminate-result";
        String secondCorrelation = "second-proposal-from-completion-callback";
        Task firstProposal = Task.builder(firstInitial)
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build();
        Task secondProposal = Task.builder(secondInitial)
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build();
        CountDownLatch firstCallbackEntered = new CountDownLatch(1);
        CountDownLatch secondProposalCompleted = new CountDownLatch(1);
        CountDownLatch releaseFirstCallback = new CountDownLatch(1);
        CountDownLatch firstCallbackExited = new CountDownLatch(1);
        AtomicBoolean firstCallbackActive = new AtomicBoolean();
        AtomicReference<@Nullable ProposalResult> firstCallbackResult = new AtomicReference<>();
        AtomicReference<@Nullable ProposalResult> secondCallbackResult = new AtomicReference<>();
        AtomicReference<@Nullable Throwable> callbackFailure = new AtomicReference<>();
        faultStore.failAfterNextReplacement();
        CompletionStage<ProposalResult> firstObserved = firstService.submitTask(
                new TaskProposal(firstCorrelation, firstBase, firstProposal), firstProducer);
        firstService.completion(firstCorrelation).orElseThrow().thenAccept(result -> {
            firstCallbackActive.set(true);
            firstCallbackEntered.countDown();
            firstCallbackResult.set(result);
            try {
                ProposalResult secondResult = secondService.submitTask(
                        new TaskProposal(secondCorrelation, secondBase, secondProposal), secondProducer)
                        .toCompletableFuture().get(5, TimeUnit.SECONDS);
                secondCallbackResult.set(secondResult);
                secondProposalCompleted.countDown();
                if (!releaseFirstCallback.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("first completion callback release timed out");
                }
            } catch (Throwable failure) {
                callbackFailure.set(failure);
            } finally {
                firstCallbackActive.set(false);
                firstCallbackExited.countDown();
            }
        });

        try {
            EventQueueUtil.start(processor);
            assertTrue(firstCallbackEntered.await(3, TimeUnit.SECONDS),
                    "the unknown proposal's completion callback starts");
            ExecutionClaim quarantined = faultStore.currentExecutionClaim(firstTaskId);
            assertNotNull(quarantined);
            assertEquals(ExecutionClaim.Mode.RECOVERY, quarantined.mode());
            assertFalse(firstMain.awaitDrained(100, TimeUnit.MILLISECONDS),
                    "the first proposal retains its queue permit until completion settlement");
            assertNull(firstObserver.dequeueEventItem(0), "the uncertain proposal has no early shared publication");
            assertEquals(TaskState.TASK_STATE_INPUT_REQUIRED,
                    faultStore.get(firstTaskId).status().state());

            assertTrue(secondProposalCompleted.await(3, TimeUnit.SECONDS),
                    "the event bus processes the second task while the first callback is waiting");
            assertTrue(firstCallbackActive.get(), "the first callback is still active after the second completes");
            assertNull(callbackFailure.get());
            ProposalResult.Failed completionResult = assertInstanceOf(ProposalResult.Failed.class,
                    firstCallbackResult.get());
            assertEquals(firstCorrelation, completionResult.correlationId());
            assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE, completionResult.certainty());
            assertEquals(secondCorrelation,
                    assertInstanceOf(ProposalResult.Committed.class, secondCallbackResult.get()).correlationId());
            assertTrue(secondMain.awaitDrained(2, TimeUnit.SECONDS), "the second proposal releases its permit");
            assertEquals(quarantined, faultStore.currentExecutionClaim(firstTaskId),
                    "first-task recovery remains fenced while its callback is active");
            assertFalse(firstMain.awaitDrained(100, TimeUnit.MILLISECONDS));
            assertNull(firstObserver.dequeueEventItem(0), "first-task recovery waits for callback settlement");

            releaseFirstCallback.countDown();
            assertTrue(firstCallbackExited.await(3, TimeUnit.SECONDS));
            assertNull(callbackFailure.get());
            ProposalResult.Failed firstResult = assertInstanceOf(ProposalResult.Failed.class,
                    firstObserved.toCompletableFuture().get(3, TimeUnit.SECONDS));
            assertEquals(firstCorrelation, firstResult.correlationId());
            assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE, firstResult.certainty());
            assertTrue(firstMain.awaitDrained(3, TimeUnit.SECONDS),
                    "the first proposal permit releases after completion settlement");
            EventQueueItem recoveryEvent = firstObserver.dequeueEventItem(3_000);
            assertNotNull(recoveryEvent, "recovery publishes after the callback and delivery settle");
            assertEquals(TaskState.TASK_STATE_FAILED,
                    assertInstanceOf(TaskStatusUpdateEvent.class, recoveryEvent.getEvent()).status().state());
            assertEquals(TaskState.TASK_STATE_FAILED, faultStore.get(firstTaskId).status().state());
            long claimReleaseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (faultStore.currentExecutionClaim(firstTaskId) != null
                    && System.nanoTime() < claimReleaseDeadline) {
                Thread.sleep(10);
            }
            assertNull(faultStore.currentExecutionClaim(firstTaskId), "the recovery claim settles after publication");
        } finally {
            releaseFirstCallback.countDown();
            firstObserver.close(true);
            firstProducer.close(true);
            secondProducer.close(true);
        }
    }

    @Test
    void unknownProposalSettlementFinalizesAfterProcessorStopsWithoutRestart() throws Exception {
        HeldUnknownProposal held = holdUnknownProposal("stopped-before-settlement");
        try {
            EventQueueUtil.start(held.processor());
            assertTrue(held.callbackEntered().await(3, TimeUnit.SECONDS));
            ExecutionClaim quarantined = held.store().currentExecutionClaim(held.taskId());
            assertNotNull(quarantined);
            assertEquals(ExecutionClaim.Mode.RECOVERY, quarantined.mode());
            assertTrue(held.origin().isAwaitingFinalEvent(),
                    "the origin retains its proposal-delivery obligation while the callback is held");
            assertFalse(held.main().awaitDrained(100, TimeUnit.MILLISECONDS),
                    "the proposal queue permit remains held until settlement");
            assertNull(held.observer().dequeueEventItem(0));

            EventQueueUtil.stop(held.processor());
            assertEquals(0, held.bus().size());
            assertTrue(held.callbackEntered().getCount() == 0);
            held.releaseCallback().countDown();
            assertTrue(held.callbackExited().await(3, TimeUnit.SECONDS));
            assertNull(held.callbackFailure().get());
            assertEquals(0, held.bus().size(), "stopped processing finalizes inline without queuing work");

            assertUnknownProposalRecoveredExactlyOnce(held);
        } finally {
            held.releaseCallback().countDown();
            held.observer().close(true);
            held.origin().close(true);
        }
    }

    @Test
    void unknownProposalSettlementQueuedDuringShutdownFinalizesExactlyOnce() throws Exception {
        String blockerTaskId = "shutdown-overlap-event-bus-blocker";
        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch blockerInterrupted = new CountDownLatch(1);
        HeldUnknownProposal held = holdUnknownProposal("settlement-overlaps-shutdown");
        held.processor().setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String taskId, Event event) {
                if (blockerTaskId.equals(taskId)) {
                    blockerEntered.countDown();
                    try {
                        new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException stopped) {
                        blockerInterrupted.countDown();
                    }
                }
            }

            @Override
            public void onTaskFinalized(String taskId) {
            }
        });
        Task blockerTask = Task.builder().id(blockerTaskId).contextId(blockerTaskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
        held.store().save(blockerTask, false);
        EventQueue blockerProducer = held.queues().createOrTap(blockerTaskId);
        EventQueue blockerMain = held.queues().get(blockerTaskId);
        assertNotNull(blockerMain);
        blockerProducer.enqueueEvent(TaskStatusUpdateEvent.builder().taskId(blockerTaskId)
                .contextId(blockerTask.contextId()).status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build());
        try {
            EventQueueUtil.start(held.processor());
            assertTrue(held.callbackEntered().await(3, TimeUnit.SECONDS));
            assertTrue(blockerEntered.await(3, TimeUnit.SECONDS), "a later bus action holds the processor thread");
            ExecutionClaim quarantined = held.store().currentExecutionClaim(held.taskId());
            assertNotNull(quarantined);
            assertEquals(ExecutionClaim.Mode.RECOVERY, quarantined.mode());
            assertTrue(held.origin().isAwaitingFinalEvent());
            assertFalse(held.main().awaitDrained(100, TimeUnit.MILLISECONDS));

            held.releaseCallback().countDown();
            assertTrue(held.callbackExited().await(3, TimeUnit.SECONDS));
            long continuationDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (held.bus().size() == 0 && System.nanoTime() < continuationDeadline) {
                Thread.sleep(10);
            }
            assertEquals(1, held.bus().size(), "settlement enqueued exactly one finalization before shutdown");
            assertEquals(quarantined, held.store().currentExecutionClaim(held.taskId()));

            EventQueueUtil.stop(held.processor());
            assertTrue(blockerInterrupted.await(1, TimeUnit.SECONDS));
            assertEquals(0, held.bus().size(), "shutdown removes the queued one-shot after draining it");
            assertTrue(blockerMain.awaitDrained(2, TimeUnit.SECONDS));
            assertUnknownProposalRecoveredExactlyOnce(held);
        } finally {
            held.releaseCallback().countDown();
            blockerProducer.close(true);
            held.observer().close(true);
            held.origin().close(true);
            EventQueueUtil.stop(held.processor());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shutdownDoesNotWaitForOrderedRecoveryBehindEarlierCommittedBatch(boolean rejectShutdownSubmission)
            throws Exception {
        String taskId = "shutdown-ordered-recovery";
        String blockerTaskId = "shutdown-ordered-recovery-blocker";
        InMemoryTaskStoreTestSupport.FaultInjectingStore faultStore =
                InMemoryTaskStoreTestSupport.withUnknownAfterReplacement(
                        new MutableClock(Instant.parse("2026-12-10T00:00:00Z")));
        OrderedTaskPublisher publisher = new OrderedTaskPublisher();
        AtomicInteger rejectedSubmissions = new AtomicInteger();
        installLiveStore(faultStore, publisher, rejectShutdownSubmission, rejectedSubmissions);

        Task initial = Task.builder().id(taskId).contextId(taskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
        faultStore.save(initial, false);
        EventQueue origin = queueManager.createOrTap(taskId);
        EventQueue main = queueManager.get(taskId);
        assertNotNull(main);
        EventQueue observer = main.tap();

        AtomicReference<TaskCommitSlot> earlierSlot = new AtomicReference<>();
        CommittedMutation earlierMutation = faultStore.mutate(taskId, current -> {
            if (current == null) {
                throw new AssertionError("the seeded task must have a snapshot");
            }
            TaskSnapshot snapshot = current;
            long generation = snapshot.task().generation() + 1;
            TaskStatus status = new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED);
            TaskStatusUpdateEvent event = TaskStatusUpdateEvent.builder().taskId(taskId)
                    .contextId(initial.contextId()).status(status).generation(generation).build();
            Task updated = Task.builder(snapshot.task()).status(status).generation(generation).build();
            return new MutationPlan(updated, List.of(event), true);
        }, (slot, mutation) -> {
            publisher.reserve(slot);
            earlierSlot.set(slot);
        });
        assertNotNull(earlierSlot.get());
        CommittedTaskBatch earlierBatch = new CommittedTaskBatch(earlierMutation.snapshot(), earlierMutation.events());

        CountDownLatch earlierDeliveryEntered = new CountDownLatch(1);
        CountDownLatch releaseEarlierDelivery = new CountDownLatch(1);
        CountDownLatch recoveryDelivered = new CountDownLatch(1);
        CopyOnWriteArrayList<TaskState> deliveredStates = new CopyOnWriteArrayList<>();
        AtomicInteger failedBatchCount = new AtomicInteger();
        AtomicReference<@Nullable Throwable> listenerFailure = new AtomicReference<>();
        CommittedBatchListener listener = batch -> {
            if (!taskId.equals(batch.taskId())) {
                return;
            }
            TaskStatusUpdateEvent update = assertInstanceOf(TaskStatusUpdateEvent.class, batch.events().get(0));
            TaskState state = update.status().state();
            deliveredStates.add(state);
            if (batch == earlierBatch) {
                earlierDeliveryEntered.countDown();
                try {
                    if (!releaseEarlierDelivery.await(5, TimeUnit.SECONDS)) {
                        listenerFailure.set(new AssertionError("earlier committed batch release timed out"));
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    listenerFailure.set(interrupted);
                }
            } else if (state == TaskState.TASK_STATE_FAILED) {
                failedBatchCount.incrementAndGet();
                recoveryDelivered.countDown();
            }
        };
        processor.addCommittedBatchListener(listener);

        TaskSnapshot proposalBase = faultStore.readSnapshot(taskId);
        ExecutionClaim claim = faultStore.acquireExecutionClaim(taskId, "shutdown-ordered-owner",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1), processor, null, null).orElseThrow();
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(faultStore, claim), Duration.ofSeconds(5),
                Duration.ofSeconds(5));
        String correlationId = "shutdown-ordered-proposal-result";
        Task proposed = Task.builder(proposalBase.task())
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build();
        faultStore.failAfterNextReplacement();
        CompletionStage<ProposalResult> observed = service.submitTask(
                new TaskProposal(correlationId, proposalBase, proposed), origin);
        CountDownLatch completionCallbackEntered = new CountDownLatch(1);
        AtomicReference<@Nullable ProposalResult> correlatedResult = new AtomicReference<>();
        service.completion(correlationId).orElseThrow().thenAccept(result -> {
            correlatedResult.set(result);
            completionCallbackEntered.countDown();
        });

        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch blockerInterrupted = new CountDownLatch(1);
        processor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String processedTaskId, Event event) {
                if (blockerTaskId.equals(processedTaskId)) {
                    blockerEntered.countDown();
                    try {
                        new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException stopped) {
                        blockerInterrupted.countDown();
                    }
                }
            }

            @Override
            public void onTaskFinalized(String finalizedTaskId) {
            }
        });
        Task blocker = Task.builder().id(blockerTaskId).contextId(blockerTaskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
        faultStore.save(blocker, false);
        EventQueue blockerProducer = queueManager.createOrTap(blockerTaskId);
        EventQueue blockerMain = queueManager.get(blockerTaskId);
        assertNotNull(blockerMain);
        blockerProducer.enqueueEvent(TaskStatusUpdateEvent.builder().taskId(blockerTaskId)
                .contextId(blocker.contextId()).status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build());

        FutureTask<Void> earlierPublication = new FutureTask<>(() -> {
            publisher.publish(earlierSlot.get(), earlierBatch,
                    batch -> MainEventBusProcessorTestSupport.deliver(processor, main, batch));
            return null;
        });
        Thread earlierThread = new Thread(earlierPublication, "held-earlier-committed-publication");
        FutureTask<Void> stopping = new FutureTask<>(() -> {
            EventQueueUtil.stop(processor);
            return null;
        });
        Thread stopThread = new Thread(stopping, "bounded-event-bus-stop");
        try {
            earlierThread.start();
            assertTrue(earlierDeliveryEntered.await(3, TimeUnit.SECONDS));
            EventQueueUtil.start(processor);
            assertTrue(blockerEntered.await(3, TimeUnit.SECONDS), "the later task keeps the bus thread occupied");
            ProposalResult.Failed result = assertInstanceOf(ProposalResult.Failed.class,
                    observed.toCompletableFuture().get(3, TimeUnit.SECONDS));
            assertEquals(correlationId, result.correlationId());
            assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE, result.certainty());
            ExecutionClaim quarantined = faultStore.currentExecutionClaim(taskId);
            assertNotNull(quarantined);
            assertEquals(ExecutionClaim.Mode.RECOVERY, quarantined.mode());
            assertTrue(completionCallbackEntered.await(3, TimeUnit.SECONDS));
            long queuedFinalizerDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (bus.size() == 0 && System.nanoTime() < queuedFinalizerDeadline) {
                Thread.sleep(10);
            }
            assertEquals(1, bus.size(), "the settled proposal finalizer waits behind the blocker event");
            assertEquals(1, main.size(), "the queued finalizer still owns the proposal permit");
            assertTrue(origin.isAwaitingFinalEvent(), "the queued finalizer still owns delivery");

            stopThread.start();
            stopping.get(2, TimeUnit.SECONDS);
            assertTrue(blockerInterrupted.await(1, TimeUnit.SECONDS));
            assertEquals(1, releaseEarlierDelivery.getCount(),
                    "shutdown returns while the earlier publication listener remains held");
            assertEquals(0, bus.size(), "shutdown removes the queued finalizer without restarting the bus");
            assertEquals(rejectShutdownSubmission ? 1 : 0, rejectedSubmissions.get());
            assertTrue(main.awaitDrained(3, TimeUnit.SECONDS), "proposal permit releases before ordered recovery can publish");
            assertEquals(0, main.size(), "the proposal permit was released exactly once");
            assertFalse(origin.isAwaitingFinalEvent(),
                    "proposal delivery resolves before recovery waits behind the earlier batch");
            assertEquals(quarantined, faultStore.currentExecutionClaim(taskId),
                    "the quarantined claim remains active until ordered recovery publication completes");
            assertEquals(List.of(TaskState.TASK_STATE_INPUT_REQUIRED), deliveredStates);

            releaseEarlierDelivery.countDown();
            earlierPublication.get(3, TimeUnit.SECONDS);
            assertTrue(recoveryDelivered.await(3, TimeUnit.SECONDS));
            assertTrue(main.awaitDrained(3, TimeUnit.SECONDS));
            assertEquals(0, main.size());
            assertEquals(List.of(TaskState.TASK_STATE_INPUT_REQUIRED, TaskState.TASK_STATE_FAILED), deliveredStates);
            assertEquals(1, failedBatchCount.get(), "one terminal FAILED batch is delivered");
            assertEquals(TaskState.TASK_STATE_FAILED, faultStore.get(taskId).status().state());

            EventQueueItem earlierItem = observer.dequeueEventItem(3_000);
            assertNotNull(earlierItem);
            assertEquals(TaskState.TASK_STATE_INPUT_REQUIRED,
                    assertInstanceOf(TaskStatusUpdateEvent.class, earlierItem.getEvent()).status().state());
            EventQueueItem recoveryItem = observer.dequeueEventItem(3_000);
            assertNotNull(recoveryItem);
            assertEquals(TaskState.TASK_STATE_FAILED,
                    assertInstanceOf(TaskStatusUpdateEvent.class, recoveryItem.getEvent()).status().state());
            assertNull(observer.dequeueEventItem(0), "no duplicate terminal batch is published");
            EventQueueItem originEarlierItem = origin.dequeueEventItem(3_000);
            assertNotNull(originEarlierItem);
            assertEquals(TaskState.TASK_STATE_INPUT_REQUIRED,
                    assertInstanceOf(TaskStatusUpdateEvent.class, originEarlierItem.getEvent()).status().state());
            EventQueueItem originRecoveryItem = origin.dequeueEventItem(3_000);
            assertNotNull(originRecoveryItem);
            assertEquals(TaskState.TASK_STATE_FAILED,
                    assertInstanceOf(TaskStatusUpdateEvent.class, originRecoveryItem.getEvent()).status().state());
            assertNull(origin.dequeueEventItem(0), "the origin receives no duplicate terminal batch");
            long claimReleaseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (faultStore.currentExecutionClaim(taskId) != null
                    && System.nanoTime() < claimReleaseDeadline) {
                Thread.sleep(10);
            }
            assertNull(faultStore.currentExecutionClaim(taskId), "the exact quarantined claim retires after delivery");
            assertNull(listenerFailure.get());
            assertEquals(0, bus.size(), "recovery completes without a bus restart");
        } finally {
            releaseEarlierDelivery.countDown();
            processor.removeCommittedBatchListener(listener);
            blockerProducer.close(true);
            observer.close(true);
            origin.close(true);
            EventQueueUtil.stop(processor);
            earlierThread.join(1_000);
            stopThread.join(1_000);
        }
    }

    @Test
    void rejectedShutdownFinalizersSettleAcrossTasksWhileEarlierPublicationIsHeld() throws Exception {
        String taskA = "shutdown-rejected-recovery-a";
        String taskB = "shutdown-rejected-recovery-b";
        String blockerTask = "shutdown-rejected-recovery-blocker";
        Set<String> unknownTaskIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
        TaskSpecificUnknownStore faultStore = new TaskSpecificUnknownStore(
                new MutableClock(Instant.parse("2026-12-10T00:00:00Z")), unknownTaskIds);
        OrderedTaskPublisher publisher = new OrderedTaskPublisher();
        AtomicInteger rejectedSubmissions = new AtomicInteger();
        installLiveStore(faultStore, publisher, true, rejectedSubmissions);

        Task initialA = Task.builder().id(taskA).contextId(taskA + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
        Task initialB = Task.builder().id(taskB).contextId(taskB + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
        faultStore.save(initialA, false);
        faultStore.save(initialB, false);
        EventQueue originA = queueManager.createOrTap(taskA);
        EventQueue originB = queueManager.createOrTap(taskB);
        EventQueue mainA = queueManager.get(taskA);
        EventQueue mainB = queueManager.get(taskB);
        assertNotNull(mainA);
        assertNotNull(mainB);
        EventQueue observerA = mainA.tap();
        EventQueue observerB = mainB.tap();

        AtomicReference<TaskCommitSlot> earlierSlot = new AtomicReference<>();
        CommittedMutation earlierMutation = faultStore.mutate(taskA, current -> {
            if (current == null) {
                throw new AssertionError("A's seeded task must have a snapshot");
            }
            TaskSnapshot snapshot = current;
            long generation = snapshot.task().generation() + 1;
            TaskStatus status = new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED);
            TaskStatusUpdateEvent event = TaskStatusUpdateEvent.builder().taskId(taskA)
                    .contextId(initialA.contextId()).status(status).generation(generation).build();
            Task updated = Task.builder(snapshot.task()).status(status).generation(generation).build();
            return new MutationPlan(updated, List.of(event), true);
        }, (slot, mutation) -> {
            publisher.reserve(slot);
            earlierSlot.set(slot);
        });
        TaskCommitSlot committedEarlierSlot = earlierSlot.get();
        assertNotNull(committedEarlierSlot);
        CommittedTaskBatch earlierBatch = new CommittedTaskBatch(earlierMutation.snapshot(), earlierMutation.events());

        CountDownLatch earlierDeliveryEntered = new CountDownLatch(1);
        CountDownLatch releaseEarlierDelivery = new CountDownLatch(1);
        CountDownLatch failedA = new CountDownLatch(1);
        CountDownLatch failedB = new CountDownLatch(1);
        CopyOnWriteArrayList<TaskState> deliveredA = new CopyOnWriteArrayList<>();
        AtomicInteger failedBatchCountA = new AtomicInteger();
        AtomicInteger failedBatchCountB = new AtomicInteger();
        AtomicReference<@Nullable Throwable> listenerFailure = new AtomicReference<>();
        CommittedBatchListener listener = batch -> {
            if (taskA.equals(batch.taskId())) {
                if (batch.events().isEmpty() || !(batch.events().get(0) instanceof TaskStatusUpdateEvent update)) {
                    listenerFailure.compareAndSet(null, new AssertionError("A publication was not a status update"));
                    return;
                }
                TaskState state = update.status().state();
                deliveredA.add(state);
                if (batch == earlierBatch) {
                    earlierDeliveryEntered.countDown();
                    try {
                        if (!releaseEarlierDelivery.await(5, TimeUnit.SECONDS)) {
                            listenerFailure.set(new AssertionError("earlier A publication release timed out"));
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        listenerFailure.set(interrupted);
                    }
                } else if (state == TaskState.TASK_STATE_FAILED) {
                    failedBatchCountA.incrementAndGet();
                    failedA.countDown();
                }
            } else if (taskB.equals(batch.taskId())) {
                if (batch.events().isEmpty() || !(batch.events().get(0) instanceof TaskStatusUpdateEvent update)) {
                    listenerFailure.compareAndSet(null, new AssertionError("B publication was not a status update"));
                } else if (update.status().state() == TaskState.TASK_STATE_FAILED) {
                    failedBatchCountB.incrementAndGet();
                    failedB.countDown();
                }
            }
        };
        processor.addCommittedBatchListener(listener);

        ExecutionClaim claimA = faultStore.acquireExecutionClaim(taskA, "shutdown-owner-a",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1), processor, null, null).orElseThrow();
        ExecutionClaim claimB = faultStore.acquireExecutionClaim(taskB, "shutdown-owner-b",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1), processor, null, null).orElseThrow();
        TaskSnapshot baseA = faultStore.readSnapshot(taskA);
        TaskSnapshot baseB = faultStore.readSnapshot(taskB);
        ExecutorSubmissionService serviceA = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(faultStore, claimA), Duration.ofSeconds(5),
                Duration.ofSeconds(5));
        ExecutorSubmissionService serviceB = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(faultStore, claimB), Duration.ofSeconds(5),
                Duration.ofSeconds(5));
        String correlationA = "shutdown-rejected-correlation-a";
        String correlationB = "shutdown-rejected-correlation-b";
        Task proposedA = Task.builder(baseA.task()).status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build();
        Task proposedB = Task.builder(baseB.task()).status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build();
        unknownTaskIds.addAll(Set.of(taskA, taskB));
        CompletionStage<ProposalResult> observedA = serviceA.submitTask(
                new TaskProposal(correlationA, baseA, proposedA), originA);
        CompletionStage<ProposalResult> observedB = serviceB.submitTask(
                new TaskProposal(correlationB, baseB, proposedB), originB);

        CountDownLatch callbackAEntered = new CountDownLatch(1);
        CountDownLatch callbackBEntered = new CountDownLatch(1);
        CountDownLatch releaseCallbackA = new CountDownLatch(1);
        CountDownLatch releaseCallbackB = new CountDownLatch(1);
        AtomicReference<@Nullable ProposalResult> resultA = new AtomicReference<>();
        AtomicReference<@Nullable ProposalResult> resultB = new AtomicReference<>();
        serviceA.completion(correlationA).orElseThrow().thenAccept(result -> {
            resultA.set(result);
            callbackAEntered.countDown();
            try {
                releaseCallbackA.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        serviceB.completion(correlationB).orElseThrow().thenAccept(result -> {
            resultB.set(result);
            callbackBEntered.countDown();
            try {
                releaseCallbackB.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });

        Task blocker = Task.builder().id(blockerTask).contextId(blockerTask + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
        faultStore.save(blocker, false);
        EventQueue blockerProducer = queueManager.createOrTap(blockerTask);
        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        processor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String processedTaskId, Event event) {
                if (blockerTask.equals(processedTaskId)) {
                    blockerEntered.countDown();
                    try {
                        releaseBlocker.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            @Override
            public void onTaskFinalized(String finalizedTaskId) {
            }
        });

        FutureTask<Void> earlierPublication = new FutureTask<>(() -> {
            publisher.publish(committedEarlierSlot, earlierBatch,
                    batch -> MainEventBusProcessorTestSupport.deliver(processor, mainA, batch));
            return null;
        });
        Thread earlierThread = new Thread(earlierPublication, "held-earlier-publication-task-a");
        try {
            earlierThread.start();
            assertTrue(earlierDeliveryEntered.await(3, TimeUnit.SECONDS));
            EventQueueUtil.start(processor);
            blockerProducer.enqueueEvent(TaskStatusUpdateEvent.builder().taskId(blockerTask)
                    .contextId(blocker.contextId()).status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build());
            assertTrue(callbackAEntered.await(3, TimeUnit.SECONDS));
            assertTrue(callbackBEntered.await(3, TimeUnit.SECONDS));
            assertTrue(blockerEntered.await(3, TimeUnit.SECONDS), "both proposals precede the blocked task");

            assertIndeterminateProposal(correlationA, observedA.toCompletableFuture().get(3, TimeUnit.SECONDS));
            assertIndeterminateProposal(correlationB, observedB.toCompletableFuture().get(3, TimeUnit.SECONDS));
            assertIndeterminateProposal(correlationA, resultA.get());
            assertIndeterminateProposal(correlationB, resultB.get());
            ExecutionClaim quarantinedA = faultStore.currentExecutionClaim(taskA);
            ExecutionClaim quarantinedB = faultStore.currentExecutionClaim(taskB);
            assertNotNull(quarantinedA);
            assertNotNull(quarantinedB);
            assertEquals(ExecutionClaim.Mode.RECOVERY, quarantinedA.mode());
            assertEquals(ExecutionClaim.Mode.RECOVERY, quarantinedB.mode());
            releaseCallbackA.countDown();
            long firstFinalizerDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (bus.size() < 1 && System.nanoTime() < firstFinalizerDeadline) {
                Thread.sleep(10);
            }
            assertEquals(1, bus.size(), "A's finalizer is queued first");
            releaseCallbackB.countDown();
            long bothFinalizersDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (bus.size() < 2 && System.nanoTime() < bothFinalizersDeadline) {
                Thread.sleep(10);
            }
            assertEquals(2, bus.size(), "B's finalizer follows A's finalizer");

            EventQueueUtil.stop(processor);
            assertEquals(2, rejectedSubmissions.get());
            assertEquals(0, bus.size());
            assertTrue(mainB.awaitDrained(3, TimeUnit.SECONDS),
                    "B delivery and permit settle while A's ordered publication remains held");
            assertEquals(0, mainB.size(), "B's permit releases once");
            assertFalse(originB.isAwaitingFinalEvent(), "B's proposal delivery obligation clears");
            assertEquals(quarantinedA, faultStore.currentExecutionClaim(taskA));
            assertEquals(quarantinedB, faultStore.currentExecutionClaim(taskB));
            long recoveryCommitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (faultStore.get(taskA).status().state() != TaskState.TASK_STATE_FAILED
                    && System.nanoTime() < recoveryCommitDeadline) {
                Thread.sleep(10);
            }
            assertEquals(TaskState.TASK_STATE_FAILED, faultStore.get(taskA).status().state(),
                    "A recovery commits while its ordered publication is held");
            assertEquals(List.of(TaskState.TASK_STATE_INPUT_REQUIRED), deliveredA,
                    "A's FAILED listener has not run while the earlier listener is held");
            assertEquals(1, releaseEarlierDelivery.getCount());

            releaseEarlierDelivery.countDown();
            earlierPublication.get(3, TimeUnit.SECONDS);
            assertTrue(failedA.await(3, TimeUnit.SECONDS));
            assertTrue(failedB.await(3, TimeUnit.SECONDS));
            assertEquals(List.of(TaskState.TASK_STATE_INPUT_REQUIRED, TaskState.TASK_STATE_FAILED), deliveredA);
            assertEquals(1, failedBatchCountA.get());
            assertEquals(1, failedBatchCountB.get());
            assertEquals(TaskState.TASK_STATE_FAILED, faultStore.get(taskA).status().state());
            assertEquals(TaskState.TASK_STATE_FAILED, faultStore.get(taskB).status().state());

            assertTaskEvents(observerA, TaskState.TASK_STATE_INPUT_REQUIRED, TaskState.TASK_STATE_FAILED);
            assertTaskEvents(originA, TaskState.TASK_STATE_INPUT_REQUIRED, TaskState.TASK_STATE_FAILED);
            assertTaskEvents(observerB, TaskState.TASK_STATE_FAILED);
            assertTaskEvents(originB, TaskState.TASK_STATE_FAILED);
            assertNull(originA.dequeueEventItem(0));
            assertNull(observerA.dequeueEventItem(0));
            assertNull(originB.dequeueEventItem(0));
            assertNull(observerB.dequeueEventItem(0));
            assertClaimRetired(faultStore, taskA, quarantinedA);
            assertClaimRetired(faultStore, taskB, quarantinedB);
            assertNull(listenerFailure.get());
            assertEquals(0, bus.size(), "both tasks recover without a bus restart");
        } finally {
            releaseEarlierDelivery.countDown();
            releaseCallbackA.countDown();
            releaseCallbackB.countDown();
            releaseBlocker.countDown();
            processor.removeCommittedBatchListener(listener);
            blockerProducer.close(true);
            observerA.close(true);
            observerB.close(true);
            originA.close(true);
            originB.close(true);
            EventQueueUtil.stop(processor);
            earlierThread.join(1_000);
        }
    }

    @Test
    void startDuringStopResumesAfterRetiringConsumerAndSettlesTakenAndLateFinalizers() throws Exception {
        CountDownLatch finalizerTaken = new CountDownLatch(1);
        CountDownLatch retiringConsumerInterrupted = new CountDownLatch(1);
        CountDownLatch releaseRetiringConsumer = new CountDownLatch(1);
        AtomicReference<@Nullable Thread> retiringConsumer = new AtomicReference<>();
        AtomicReference<@Nullable Throwable> barrierFailure = new AtomicReference<>();
        MainEventBus pausedBus = MainEventBusProcessorTestSupport.holdingTakenSettlement(() -> {
            retiringConsumer.set(Thread.currentThread());
            finalizerTaken.countDown();
            try {
                if (!releaseRetiringConsumer.await(5, TimeUnit.SECONDS)) {
                    barrierFailure.set(new AssertionError("stop did not interrupt the retiring consumer"));
                }
            } catch (InterruptedException stopped) {
                retiringConsumerInterrupted.countDown();
                try {
                    if (!releaseRetiringConsumer.await(5, TimeUnit.SECONDS)) {
                        barrierFailure.set(new AssertionError("retiring consumer was not released"));
                    }
                } catch (InterruptedException interruptedAgain) {
                    barrierFailure.set(interruptedAgain);
                }
            }
        });
        HeldUnknownProposal held = holdUnknownProposal("taken-finalizer-during-restart", pausedBus);
        @Nullable HeldUnknownProposal late = null;
        FutureTask<Void> stop = new FutureTask<>(() -> {
            EventQueueUtil.stop(held.processor());
            return null;
        });
        FutureTask<Void> start = new FutureTask<>(() -> {
            EventQueueUtil.start(held.processor());
            return null;
        });
        Thread stopThread = new Thread(stop, "stop-retiring-event-consumer");
        Thread startThread = new Thread(start, "request-event-consumer-restart");
        CompletableFuture<Thread> subsequentWork = new CompletableFuture<>();
        try {
            EventQueueUtil.start(held.processor());
            assertTrue(held.callbackEntered().await(3, TimeUnit.SECONDS));
            late = submitUnknownProposal("late-finalizer-during-restart", held.store());
            assertTrue(late.callbackEntered().await(3, TimeUnit.SECONDS));
            held.releaseCallback().countDown();
            assertTrue(finalizerTaken.await(3, TimeUnit.SECONDS), "the old consumer took the finalizer");

            stopThread.start();
            assertTrue(retiringConsumerInterrupted.await(2, TimeUnit.SECONDS));
            assertFalse(stop.isDone(), "stop is joining the still-alive consumer");
            startThread.start();
            start.get(2, TimeUnit.SECONDS);
            late.releaseCallback().countDown();
            assertTrue(late.main().awaitDrained(1, TimeUnit.SECONDS),
                    "late settlement progresses while restart is pending");
            MainEventBusProcessorTestSupport.submit(held.bus(),
                    () -> subsequentWork.complete(Thread.currentThread()));
            assertThrows(TimeoutException.class, () -> subsequentWork.get(100, TimeUnit.MILLISECONDS),
                    "no replacement consumes while the retiring consumer still owns the bus");
            boolean settledBeforeRetirement = held.main().awaitDrained(1, TimeUnit.SECONDS);

            releaseRetiringConsumer.countDown();
            stop.get(2, TimeUnit.SECONDS);
            Thread replacement = subsequentWork.get(2, TimeUnit.SECONDS);
            assertFalse(replacement == retiringConsumer.get(), "the retiring consumer did not resume its loop");
            assertTrue(settledBeforeRetirement, "shutdown owns the taken finalizer before the old consumer retires");
            assertNull(barrierFailure.get());
            assertUnknownProposalRecoveredExactlyOnce(held);
            assertUnknownProposalRecoveredExactlyOnce(late);
        } finally {
            held.releaseCallback().countDown();
            releaseRetiringConsumer.countDown();
            if (late != null) {
                late.releaseCallback().countDown();
                late.observer().close(true);
                late.origin().close(true);
            }
            stopThread.join(1_000);
            startThread.join(1_000);
            held.observer().close(true);
            held.origin().close(true);
        }
    }

    private HeldUnknownProposal holdUnknownProposal(String suffix) {
        return holdUnknownProposal(suffix, new MainEventBus());
    }

    private HeldUnknownProposal holdUnknownProposal(String suffix, MainEventBus eventBus) {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T00:00:00Z"));
        InMemoryTaskStoreTestSupport.FaultInjectingStore faultStore =
                InMemoryTaskStoreTestSupport.withUnknownAfterReplacement(clock);
        installLiveStore(faultStore, eventBus);
        return submitUnknownProposal(suffix, faultStore);
    }

    private HeldUnknownProposal submitUnknownProposal(String suffix,
            InMemoryTaskStoreTestSupport.FaultInjectingStore faultStore) {
        String taskId = "unknown-proposal-shutdown-" + suffix;
        Task initial = Task.builder().id(taskId).contextId(taskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(1).history(List.of()).build();
        faultStore.save(initial, false);
        TaskSnapshot base = faultStore.readSnapshot(taskId);
        ExecutionClaim claim = faultStore.acquireExecutionClaim(taskId, "shutdown-proposal-owner",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1), processor, null, null).orElseThrow();
        EventQueue origin = queueManager.createOrTap(taskId);
        EventQueue main = queueManager.get(taskId);
        assertNotNull(main);
        EventQueue observer = main.tap();
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(faultStore, claim), Duration.ofSeconds(5),
                Duration.ofSeconds(5));
        String correlationId = "shutdown-proposal-result-" + suffix;
        Task proposed = Task.builder(initial).status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build();
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        CountDownLatch callbackExited = new CountDownLatch(1);
        AtomicReference<@Nullable ProposalResult> callbackResult = new AtomicReference<>();
        AtomicReference<@Nullable Throwable> callbackFailure = new AtomicReference<>();
        faultStore.failAfterNextReplacement();
        CompletionStage<ProposalResult> observed = service.submitTask(
                new TaskProposal(correlationId, base, proposed), origin);
        service.completion(correlationId).orElseThrow().thenAccept(result -> {
            callbackResult.set(result);
            callbackEntered.countDown();
            try {
                if (!releaseCallback.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("held proposal callback release timed out");
                }
            } catch (Throwable failure) {
                callbackFailure.set(failure);
            } finally {
                callbackExited.countDown();
            }
        });
        return new HeldUnknownProposal(faultStore, bus, queueManager, processor, taskId, correlationId,
                origin, main, observer, observed, callbackEntered, releaseCallback, callbackExited,
                callbackResult, callbackFailure);
    }

    private static void assertUnknownProposalRecoveredExactlyOnce(HeldUnknownProposal held) throws Exception {
        assertTrue(held.callbackExited().getCount() == 0);
        assertNull(held.callbackFailure().get());
        ProposalResult.Failed correlated = assertInstanceOf(ProposalResult.Failed.class,
                held.callbackResult().get());
        assertEquals(held.correlationId(), correlated.correlationId());
        assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE, correlated.certainty());
        ProposalResult.Failed observed = assertInstanceOf(ProposalResult.Failed.class,
                held.observed().toCompletableFuture().get(3, TimeUnit.SECONDS));
        assertEquals(held.correlationId(), observed.correlationId());
        assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE, observed.certainty());
        assertTrue(held.main().awaitDrained(3, TimeUnit.SECONDS), "proposal queue permit releases after settlement");
        assertEquals(0, held.main().size(), "the proposal permit was released exactly once");
        EventQueueItem observerRecovery = held.observer().dequeueEventItem(3_000);
        assertNotNull(observerRecovery);
        assertEquals(TaskState.TASK_STATE_FAILED,
                assertInstanceOf(TaskStatusUpdateEvent.class, observerRecovery.getEvent()).status().state());
        EventQueueItem originRecovery = held.origin().dequeueEventItem(3_000);
        assertNotNull(originRecovery);
        assertEquals(TaskState.TASK_STATE_FAILED,
                assertInstanceOf(TaskStatusUpdateEvent.class, originRecovery.getEvent()).status().state());
        assertFalse(held.origin().isAwaitingFinalEvent(),
                "proposal delivery and terminal delivery obligations are both resolved");
        assertNull(held.observer().dequeueEventItem(0), "the terminal batch is delivered exactly once");
        assertNull(held.origin().dequeueEventItem(0), "the origin receives no duplicate terminal batch");
        assertEquals(TaskState.TASK_STATE_FAILED, held.store().get(held.taskId()).status().state());
        long claimReleaseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (held.store().currentExecutionClaim(held.taskId()) != null
                && System.nanoTime() < claimReleaseDeadline) {
            Thread.sleep(10);
        }
        assertNull(held.store().currentExecutionClaim(held.taskId()),
                "the exact quarantined recovery claim is released after recovery publication");
    }

    private static void assertIndeterminateProposal(String correlationId, ProposalResult result) {
        ProposalResult.Failed failed = assertInstanceOf(ProposalResult.Failed.class, result);
        assertEquals(correlationId, failed.correlationId());
        assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE, failed.certainty());
    }

    private static void assertTaskEvents(EventQueue queue, TaskState... expectedStates) throws Exception {
        for (TaskState expectedState : expectedStates) {
            EventQueueItem item = queue.dequeueEventItem(3_000);
            assertNotNull(item);
            assertEquals(expectedState, assertInstanceOf(TaskStatusUpdateEvent.class, item.getEvent()).status().state());
        }
    }

    private static void assertClaimRetired(InMemoryTaskStore taskStore, String taskId,
            ExecutionClaim expectedClaim) throws InterruptedException {
        long releaseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        @Nullable ExecutionClaim currentClaim = taskStore.currentExecutionClaim(taskId);
        while (expectedClaim.equals(currentClaim) && System.nanoTime() < releaseDeadline) {
            Thread.sleep(10);
            currentClaim = taskStore.currentExecutionClaim(taskId);
        }
        assertNull(currentClaim, "the exact recovery claim " + expectedClaim + " retires");
    }

    @Test
    void staleOpeningStatusAndProposalDoNotEnrollOrReachSharedChildren() throws Exception {
        InMemoryTaskStore liveStore = new InMemoryTaskStore(true);
        installLiveStore(liveStore);

        String statusTaskId = "stale-opening-status";
        String statusContextId = statusTaskId + "-context";
        ExecutionClaim statusClaim = liveStore.acquireExecutionClaim(statusTaskId, "status-owner",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1), processor, null, null).orElseThrow();
        EventQueue statusProducer = queueManager.createOrTap(statusTaskId);
        EventQueue statusMain = queueManager.get(statusTaskId);
        assertNotNull(statusMain);
        EventQueue statusObserver = statusMain.tap();
        AtomicInteger statusConfigOperations = new AtomicInteger();
        statusProducer.retainOpeningInput(openingInput(statusTaskId, statusContextId, statusConfigOperations));
        processor.registerInitialTask(statusTaskId, Task.builder().id(statusTaskId).contextId(statusContextId)
                .status(new TaskStatus(TaskState.TASK_STATE_SUBMITTED)).generation(1).build());
        statusProducer.enqueueItem(new ClaimedEventQueueItem(TaskStatusUpdateEvent.builder().taskId(statusTaskId)
                .contextId(statusContextId).status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build(),
                statusClaim));
        ExecutionClaim statusFence = liveStore.fenceExecutionClaim(statusClaim, "status-recovery",
                Duration.ofMinutes(1)).orElseThrow();
        EventQueueUtil.start(processor);
        assertTrue(statusMain.awaitDrained(2, TimeUnit.SECONDS));
        assertEquals(0, statusConfigOperations.get());
        assertNull(liveStore.get(statusTaskId));
        assertNull(statusObserver.dequeueEventItem(0));
        assertEquals(statusFence, liveStore.currentExecutionClaim(statusTaskId));

        EventQueueUtil.stop(processor);
        String proposalTaskId = "stale-opening-proposal";
        String proposalContextId = proposalTaskId + "-context";
        ExecutionClaim proposalClaim = liveStore.acquireExecutionClaim(proposalTaskId, "proposal-owner",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1), processor, null, null).orElseThrow();
        EventQueue proposalProducer = queueManager.createOrTap(proposalTaskId);
        EventQueue proposalMain = queueManager.get(proposalTaskId);
        assertNotNull(proposalMain);
        EventQueue proposalObserver = proposalMain.tap();
        AtomicInteger proposalConfigOperations = new AtomicInteger();
        OpeningTaskInput opening = openingInput(proposalTaskId, proposalContextId, proposalConfigOperations);
        Message openingMessage = java.util.Objects.requireNonNull(opening.input().message());
        org.a2aproject.sdk.spec.MessageSendParams params = org.a2aproject.sdk.spec.MessageSendParams.builder()
                .message(openingMessage).build();
        RequestContext context = new RequestContext.Builder().setParams(params).setTaskId(proposalTaskId)
                .setContextId(proposalContextId).build().withOpeningTaskInput(opening);
        Task proposed = Task.builder().id(proposalTaskId).contextId(proposalContextId)
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build();
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(liveStore, proposalClaim), context,
                Duration.ofSeconds(2), Duration.ofSeconds(2));
        java.util.concurrent.CompletionStage<ProposalResult> completion = service.submitTask(
                new TaskProposal("stale-opening-proposal-correlation", null, proposed), proposalProducer);
        ExecutionClaim proposalFence = liveStore.fenceExecutionClaim(proposalClaim, "proposal-recovery",
                Duration.ofMinutes(1)).orElseThrow();
        EventQueueUtil.start(processor);

        ProposalResult.Failed rejection = assertInstanceOf(ProposalResult.Failed.class,
                completion.toCompletableFuture().get(2, TimeUnit.SECONDS));
        assertEquals("stale-opening-proposal-correlation", rejection.correlationId());
        assertEquals(ProposalResult.Failed.CommitCertainty.KNOWN_NOT_COMMITTED, rejection.certainty());
        assertTrue(proposalMain.awaitDrained(2, TimeUnit.SECONDS));
        assertEquals(0, proposalConfigOperations.get());
        assertNull(liveStore.get(proposalTaskId));
        assertNull(proposalObserver.dequeueEventItem(0));
        assertEquals(proposalFence, liveStore.currentExecutionClaim(proposalTaskId));
        statusObserver.close(true);
        statusProducer.close(true);
        proposalObserver.close(true);
        proposalProducer.close(true);
    }

    @Test
    void rawLocalTaskAdmissionWithoutProposalProvenanceRejectsBeforeEnqueue() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        store.save(task, true);
        EventQueue main = EventQueueUtil.getEventQueueBuilder(bus)
                .taskId(task.id())
                .queueSize(1)
                .taskStateProvider(store)
                .mainEventBus(bus)
                .build();
        EventQueue producer = main.tap();
        EventQueue observer = main.tap();

        assertThrows(IllegalArgumentException.class, () -> main.enqueueEvent(task));
        TaskSnapshot fakeBase = new TaskSnapshot(task, new TaskRevision(1));
        assertThrows(IllegalArgumentException.class,
                () -> main.enqueueItem(new ForgedTaskItem(task,
                        new TaskProposal("forged-provenance", fakeBase, task), null)));
        assertThrows(IllegalArgumentException.class,
                () -> main.enqueueItem(new ForgedTaskItem(task, null, fakeBase)));
        assertEquals(0, main.size(), "a raw Task must be rejected before queue admission");

        TaskStatusUpdateEvent progress = TaskStatusUpdateEvent.builder()
                .taskId(task.id()).contextId(task.contextId())
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build();
        producer.enqueueEvent(progress, 1, TimeUnit.SECONDS);
        TaskStatusUpdateEvent delivered = assertInstanceOf(TaskStatusUpdateEvent.class,
                observer.dequeueEventItem(2_000).getEvent());
        assertEquals(progress.taskId(), delivered.taskId());
        assertEquals(progress.status(), delivered.status());
    }

    @Test
    void submissionRejectsQueueBoundToAnotherTaskBeforeQueueAdmission() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        AtomicInteger authorityCalls = new AtomicInteger();
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        authorityCalls.incrementAndGet();
                        return new ProposalResult.Committed(proposal.correlationId(), base, List.of(), false);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofSeconds(1), Duration.ofSeconds(1));
        EventQueue wrongQueue = createMainQueue("another-task");

        ProposalResult result = service.submitTask(new TaskProposal("wrong-queue", base, task), wrongQueue)
                .toCompletableFuture().get(1, TimeUnit.SECONDS);

        assertEquals(ProposalResult.Rejected.Kind.VALIDATION,
                assertInstanceOf(ProposalResult.Rejected.class, result).kind());
        assertEquals(0, wrongQueue.size());
        assertEquals(0, authorityCalls.get());
    }

    @Test
    void invocationIdentityAndOpeningTenantMustMatchProposalScope() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        ExecutorSubmissionService.ProposalAuthority authority = new ExecutorSubmissionService.ProposalAuthority() {
            @Override
            public ProposalResult process(TaskProposal proposal) {
                throw new AssertionError("invalid proposal scope must not reach authority");
            }

            @Override
            public TaskSnapshot refreshTask(String taskId) {
                return base;
            }
        };
        RequestContext invocation = requestContext(task, base);
        ExecutionProposalContext context = new ExecutionProposalContext(invocation,
                new ExecutorSubmissionService(authority, invocation, Duration.ofSeconds(1), Duration.ofSeconds(1)));
        AgentEmitter emitter = new AgentEmitter(invocation, createMainQueue(task.id()).tap(), context);
        Task wrongContext = Task.builder(task).contextId("another-context").build();
        assertThrows(IllegalArgumentException.class,
                () -> emitter.submitTask(new TaskProposal("wrong-context", base, wrongContext)));

        org.a2aproject.sdk.spec.Message openingMessage = org.a2aproject.sdk.spec.Message.builder()
                .messageId("opening-message").role(org.a2aproject.sdk.spec.Message.Role.ROLE_USER)
                .parts(new org.a2aproject.sdk.spec.TextPart("open")).build();
        RequestContext mismatchedTenant = new RequestContext.Builder()
                .setParams(org.a2aproject.sdk.spec.MessageSendParams.builder().message(openingMessage)
                        .tenant("request-tenant").build())
                .setTaskId(task.id()).setContextId(task.contextId()).setTenant("invocation-tenant").build();
        ExecutorSubmissionService openingService = new ExecutorSubmissionService(authority, mismatchedTenant,
                Duration.ofSeconds(1), Duration.ofSeconds(1));

        ProposalResult result = openingService.submitTask(new TaskProposal("wrong-tenant-opening", null, task),
                createMainQueue(task.id()).tap()).toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(ProposalResult.Failed.CommitCertainty.KNOWN_NOT_COMMITTED,
                assertInstanceOf(ProposalResult.Failed.class, result).certainty());
    }

    @Test
    void genericQueueFailureAfterForwardingIsIndeterminateAndRetainsTheRealResult() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        EventQueue forwardingQueue = createMainQueue(task.id()).tap();
        EventQueue queueThatForwardsThenThrows = mock(EventQueue.class);
        CountDownLatch releaseAuthority = new CountDownLatch(1);
        when(queueThatForwardsThenThrows.isForTask(anyString())).thenReturn(true);
        doAnswer(invocation -> {
            forwardingQueue.enqueueItem(invocation.getArgument(0), invocation.getArgument(1),
                    invocation.getArgument(2));
            throw new IllegalStateException("queue failed after forwarding");
        }).when(queueThatForwardsThenThrows).enqueueItem(any(), anyLong(), any());
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        await(releaseAuthority);
                        return new ProposalResult.Committed(proposal.correlationId(),
                                new TaskSnapshot(proposal.proposedTask(), new TaskRevision(2)), List.of(), true);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofSeconds(1), Duration.ofSeconds(1));

        var submitted = service.submitTask(
                new TaskProposal("forward-then-throw", base, task), queueThatForwardsThenThrows);
        ProposalResult dispatchResult = submitted.toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE,
                assertInstanceOf(ProposalResult.Failed.class, dispatchResult).certainty());
        releaseAuthority.countDown();
        ProposalResult eventual = service.completion("forward-then-throw").orElseThrow()
                .toCompletableFuture().get(2, TimeUnit.SECONDS);
        assertInstanceOf(ProposalResult.Committed.class, eventual);
    }

    @Test
    void sameCorrelationCannotReplaceTheRegisteredProposalAndCapabilityProcessesOnce() throws Exception {
        Task firstTask = fromJson(TASK_JSON, Task.class);
        Task otherTask = Task.builder(firstTask).metadata(Map.of("different", true)).build();
        TaskSnapshot base = new TaskSnapshot(firstTask, new TaskRevision(1));
        EventQueue queue = mock(EventQueue.class);
        when(queue.isForTask(anyString())).thenReturn(true);
        AtomicReference<EventQueueItem> admitted = new AtomicReference<>();
        doAnswer(invocation -> {
            admitted.set(invocation.getArgument(0));
            return null;
        }).when(queue).enqueueItem(any(), anyLong(), any());
        AtomicInteger authorityCalls = new AtomicInteger();
        AtomicReference<TaskProposal> processed = new AtomicReference<>();
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        authorityCalls.incrementAndGet();
                        processed.set(proposal);
                        return new ProposalResult.Committed(proposal.correlationId(),
                                new TaskSnapshot(proposal.proposedTask(), new TaskRevision(2)), List.of(), true);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofSeconds(1), Duration.ofSeconds(1));
        var first = service.submitTask(new TaskProposal("same-id", base, firstTask), queue);

        assertThrows(IllegalArgumentException.class,
                () -> service.submitTask(new TaskProposal("same-id", base, otherTask), queue));
        ExecutorSubmissionService.ProposalAdmission capability =
                assertInstanceOf(ExecutorSubmissionService.ProposalAdmission.class, admitted.get());
        capability.process();
        capability.process();

        assertInstanceOf(ProposalResult.Committed.class,
                first.toCompletableFuture().get(1, TimeUnit.SECONDS));
        assertEquals(firstTask, processed.get().proposedTask());
        assertEquals(1, authorityCalls.get());
    }

    @Test
    void productionProposalCannotCommitUntilProcessedByItsOrderedBus() throws Exception {
        Task baseTask = fromJson(TASK_JSON, Task.class);
        store.save(baseTask, false);
        TaskSnapshot base = store.readSnapshot(baseTask.id());
        Task completed = Task.builder(baseTask).status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build();
        EventQueue bypassQueue = mock(EventQueue.class);
        when(bypassQueue.isForTask(anyString())).thenReturn(true);
        AtomicReference<EventQueueItem> captured = new AtomicReference<>();
        doAnswer(invocation -> {
            EventQueueItem item = invocation.getArgument(0);
            captured.set(item);
            assertInstanceOf(ExecutorSubmissionService.ProposalAdmission.class, item).process();
            return null;
        }).when(bypassQueue).enqueueItem(any(), anyLong(), any());

        ExecutorSubmissionService service = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(store), Duration.ofSeconds(5), Duration.ofSeconds(5));
        CompletionStage<ProposalResult> completion = service.submitTask(
                new TaskProposal("ordered-only", base, completed), bypassQueue);
        assertEquals(base, store.readSnapshot(baseTask.id()),
                "calling the public admission method outside MainEventBus must not commit");
        assertFalse(completion.toCompletableFuture().isDone(),
                "a local process call is not an admitted proposal result");

        EventQueue main = EventQueueUtil.getEventQueueBuilder(bus)
                .taskId(baseTask.id()).taskStateProvider(store).mainEventBus(bus).build();
        EventQueue observer = main.tap();
        main.enqueueItem(captured.get());

        ProposalResult result = completion.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertTrue(assertInstanceOf(ProposalResult.Committed.class, result).changed());
        TaskStatusUpdateEvent published = assertInstanceOf(TaskStatusUpdateEvent.class,
                observer.dequeueEventItem(5_000).getEvent());
        assertEquals(TaskState.TASK_STATE_COMPLETED, published.status().state());
        // The legacy-saved generation-0 base is baselined to 1 once, so the committed mutation is generation 2.
        assertEquals(2, store.readSnapshot(baseTask.id()).task().generation());
        observer.close(true);
        main.close(true);
    }

    @Test
    void productionAuthorityReturnedByFactoryCannotCommitDirectly() throws Exception {
        Task baseTask = fromJson(TASK_JSON, Task.class);
        store.save(baseTask, false);
        TaskSnapshot base = store.readSnapshot(baseTask.id());
        Task completed = Task.builder(baseTask).status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build();

        assertThrows(IllegalStateException.class, () -> ExecutorSubmissionService.forTaskStore(store)
                .process(new TaskProposal("direct-authority", base, completed)));

        assertEquals(base, store.readSnapshot(baseTask.id()),
                "the public factory authority must not mutate outside ordered admission");
    }

    @Test
    void failedDuplicateEnqueueCannotCancelTheAlreadyAcceptedProposal() throws Exception {
        Task baseTask = fromJson(TASK_JSON, Task.class);
        store.save(baseTask, false);
        TaskSnapshot base = store.readSnapshot(baseTask.id());
        Task completed = Task.builder(baseTask).status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build();
        MainEventBus parkedBus = new MainEventBus();
        EventQueue main = EventQueueUtil.getEventQueueBuilder(parkedBus)
                .taskId(baseTask.id()).queueSize(1).taskStateProvider(store).mainEventBus(parkedBus).build();
        EventQueue origin = main.tap();
        EventQueue observer = main.tap();
        EventQueue duplicateForwarder = mock(EventQueue.class);
        when(duplicateForwarder.isForTask(anyString())).thenReturn(true);
        AtomicBoolean duplicateRejected = new AtomicBoolean();
        doAnswer(invocation -> {
            EventQueueItem item = invocation.getArgument(0);
            origin.enqueueItem(item, 1, TimeUnit.SECONDS);
            try {
                origin.enqueueItem(item, 0, TimeUnit.SECONDS);
            } catch (IllegalStateException expected) {
                duplicateRejected.set(true);
                throw expected;
            }
            return null;
        }).when(duplicateForwarder).enqueueItem(any(), anyLong(), any());

        ExecutorSubmissionService service = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(store), Duration.ofSeconds(5), Duration.ofSeconds(5));
        MainEventBusProcessor parkedProcessor = new MainEventBusProcessor(parkedBus, store,
                PushNotificationSender.NOOP, new InMemoryQueueManager(store, parkedBus));
        try {
            CompletionStage<ProposalResult> observed = service.submitTask(
                    new TaskProposal("duplicate-enqueue", base, completed), duplicateForwarder);
            assertTrue(duplicateRejected.get());
            assertEquals(1, parkedBus.size(), "only the first admission reaches the bus");
            ProposalResult dispatch = observed.toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE,
                    assertInstanceOf(ProposalResult.Failed.class, dispatch).certainty());
            assertEquals(base, store.readSnapshot(baseTask.id()),
                    "the accepted proposal is still queued while its processor is parked");

            EventQueueUtil.start(parkedProcessor);
            ProposalResult result = service.completion("duplicate-enqueue").orElseThrow()
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(assertInstanceOf(ProposalResult.Committed.class, result).changed());
            TaskStatusUpdateEvent published = assertInstanceOf(TaskStatusUpdateEvent.class,
                    observer.dequeueEventItem(5_000).getEvent());
            assertEquals(TaskState.TASK_STATE_COMPLETED, published.status().state());
            // The legacy-saved generation-0 base is baselined to 1 once, so the committed mutation is generation 2.
            assertEquals(2, store.readSnapshot(baseTask.id()).task().generation());
            assertNull(observer.dequeueEventItem(0), "the original accepted proposal publishes exactly once");
        } finally {
            EventQueueUtil.stop(parkedProcessor);
            main.close(true);
        }
    }

    @Test
    void exposedFutureViewsCannotRewriteTheRetainedAuthorityResult() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        entered.countDown();
                        await(release);
                        return new ProposalResult.Committed(proposal.correlationId(),
                                new TaskSnapshot(proposal.proposedTask(), new TaskRevision(2)), List.of(), true);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofSeconds(1), Duration.ofSeconds(2));

        var returnedStage = service.submitTask(new TaskProposal("protected-future", base, task),
                createMainQueue(task.id()).tap());
        CompletableFuture<ProposalResult> returnedView = returnedStage.toCompletableFuture();
        CompletableFuture<ProposalResult> lookupView = service.completion("protected-future").orElseThrow()
                .toCompletableFuture();
        assertTrue(entered.await(1, TimeUnit.SECONDS));
        returnedView.cancel(true);
        lookupView.complete(new ProposalResult.Rejected("protected-future",
                ProposalResult.Rejected.Kind.VALIDATION, "forged local completion", null));
        release.countDown();

        ProposalResult retained = service.completion("protected-future").orElseThrow()
                .toCompletableFuture().get(2, TimeUnit.SECONDS);
        assertInstanceOf(ProposalResult.Committed.class, retained);
    }

    @Test
    void completionAndObservedCallbacksCanAwaitEachOtherWithoutBlockingDispatch() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        EventQueue queue = mock(EventQueue.class);
        when(queue.isForTask(anyString())).thenReturn(true);
        AtomicReference<EventQueueItem> admitted = new AtomicReference<>();
        doAnswer(invocation -> {
            admitted.set(invocation.getArgument(0));
            return null;
        }).when(queue).enqueueItem(any(), anyLong(), any());
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        return new ProposalResult.Committed(proposal.correlationId(),
                                new TaskSnapshot(proposal.proposedTask(), new TaskRevision(2)), List.of(), false);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofSeconds(1), Duration.ofSeconds(1));
        var observed = service.submitTask(new TaskProposal("cross-channel", base, task), queue)
                .toCompletableFuture();
        var completion = service.completion("cross-channel").orElseThrow().toCompletableFuture();
        CountDownLatch completionCallbackEntered = new CountDownLatch(1);
        CountDownLatch observedCallbackEntered = new CountDownLatch(1);
        CompletableFuture<Void> completionCallback = completion.thenAccept(result -> {
            completionCallbackEntered.countDown();
            await(observedCallbackEntered);
        });
        CompletableFuture<Void> observedCallback = observed.thenAccept(result -> {
            observedCallbackEntered.countDown();
            await(completionCallbackEntered);
        });

        assertInstanceOf(ExecutorSubmissionService.ProposalAdmission.class, admitted.get()).process();

        completionCallback.get(3, TimeUnit.SECONDS);
        observedCallback.get(3, TimeUnit.SECONDS);
        assertInstanceOf(ProposalResult.Committed.class, completion.get(1, TimeUnit.SECONDS));
        assertInstanceOf(ProposalResult.Committed.class, observed.get(1, TimeUnit.SECONDS));
    }

    @Test
    void boundedLookupKeepsPendingAndCallbackDelayedEvidenceUntilControlledExpiry() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        EventQueue queue = mock(EventQueue.class);
        when(queue.isForTask(anyString())).thenReturn(true);
        AtomicReference<EventQueueItem> admitted = new AtomicReference<>();
        doAnswer(invocation -> {
            admitted.set(invocation.getArgument(0));
            return null;
        }).when(queue).enqueueItem(any(), anyLong(), any());
        AtomicLong clock = new AtomicLong(10_000);
        CountDownLatch sinkEntered = new CountDownLatch(1);
        CountDownLatch releaseSink = new CountDownLatch(1);
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        return new ProposalResult.Committed(proposal.correlationId(),
                                new TaskSnapshot(proposal.proposedTask(), new TaskRevision(2)), List.of(), true);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, null, Duration.ofSeconds(1), Duration.ofSeconds(1), 1, Duration.ofNanos(10), clock::get);

        var first = service.submitTask(new TaskProposal("bounded", base, task), queue,
                (result, finalResult, finalResultSupplier) -> {
            sinkEntered.countDown();
            await(releaseSink);
        });
        ProposalResult capacityWhilePending = service.submitTask(
                new TaskProposal("while-pending", base, task), queue).toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertEquals(ProposalResult.Failed.CommitCertainty.KNOWN_NOT_COMMITTED,
                assertInstanceOf(ProposalResult.Failed.class, capacityWhilePending).certainty());
        assertFalse(service.completion("bounded").orElseThrow().toCompletableFuture().isDone());

        assertInstanceOf(ExecutorSubmissionService.ProposalAdmission.class, admitted.get()).process();
        assertTrue(sinkEntered.await(1, TimeUnit.SECONDS));
        assertInstanceOf(ProposalResult.Committed.class,
                service.completion("bounded").orElseThrow().toCompletableFuture().get(1, TimeUnit.SECONDS),
                "authority evidence is available before user sink dispatch completes");
        ProposalResult capacityWhileCallbackPending = service.submitTask(
                new TaskProposal("while-callback-pending", base, task), queue)
                .toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertInstanceOf(ProposalResult.Failed.class, capacityWhileCallbackPending);

        releaseSink.countDown();
        clock.addAndGet(11);
        var reusedAfterExpiry = service.submitTask(new TaskProposal("bounded", base, task), queue);
        assertInstanceOf(ExecutorSubmissionService.ProposalAdmission.class, admitted.get()).process();
        assertInstanceOf(ProposalResult.Committed.class,
                reusedAfterExpiry.toCompletableFuture().get(1, TimeUnit.SECONDS));
    }

    @Test
    void completedLookupExpiresForNegativeAndZeroMonotonicClockOrigins() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        for (long origin : List.of(-1_000L, 0L)) {
            AtomicLong clock = new AtomicLong(origin);
            EventQueue queue = mock(EventQueue.class);
            when(queue.isForTask(anyString())).thenReturn(true);
            AtomicReference<EventQueueItem> admitted = new AtomicReference<>();
            doAnswer(invocation -> {
                admitted.set(invocation.getArgument(0));
                return null;
            }).when(queue).enqueueItem(any(), anyLong(), any());
            ExecutorSubmissionService service = new ExecutorSubmissionService(
                    new ExecutorSubmissionService.ProposalAuthority() {
                        @Override
                        public ProposalResult process(TaskProposal proposal) {
                            return new ProposalResult.Committed(proposal.correlationId(),
                                    new TaskSnapshot(proposal.proposedTask(), new TaskRevision(2)), List.of(), true);
                        }

                        @Override
                        public TaskSnapshot refreshTask(String taskId) {
                            return base;
                        }
                    }, null, Duration.ofSeconds(1), Duration.ofSeconds(1), 1,
                    Duration.ofNanos(10), clock::get);

            var first = service.submitTask(new TaskProposal("clock-origin", base, task), queue);
            assertInstanceOf(ExecutorSubmissionService.ProposalAdmission.class, admitted.get()).process();
            assertInstanceOf(ProposalResult.Committed.class, first.toCompletableFuture().get(1, TimeUnit.SECONDS));
            clock.addAndGet(11);

            assertTrue(service.completion("clock-origin").isEmpty(),
                    "a completed result expires based on elapsed monotonic time, including at origin " + origin);
            var reused = service.submitTask(new TaskProposal("clock-origin", base, task), queue);
            assertInstanceOf(ExecutorSubmissionService.ProposalAdmission.class, admitted.get()).process();
            assertInstanceOf(ProposalResult.Committed.class, reused.toCompletableFuture().get(1, TimeUnit.SECONDS));
        }
    }

    @Test
    void lookupDuringCompletionDoesNotEvictTheNewlyPublishedResult() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        EventQueue queue = mock(EventQueue.class);
        when(queue.isForTask(anyString())).thenReturn(true);
        AtomicReference<EventQueueItem> admitted = new AtomicReference<>();
        doAnswer(invocation -> {
            admitted.set(invocation.getArgument(0));
            return null;
        }).when(queue).enqueueItem(any(), anyLong(), any());
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        CountDownLatch pruneStarted = new CountDownLatch(1);
        CountDownLatch releasePrune = new CountDownLatch(1);
        AtomicBoolean pausePrune = new AtomicBoolean();
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        return new ProposalResult.Committed(proposal.correlationId(),
                                new TaskSnapshot(proposal.proposedTask(), new TaskRevision(2)), List.of(), true);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, null, Duration.ofSeconds(1), Duration.ofSeconds(1), 1,
                Duration.ofNanos(10), clock::get, () -> {
                    if (pausePrune.compareAndSet(true, false)) {
                        pruneStarted.countDown();
                        await(releasePrune);
                    }
                });

        service.submitTask(new TaskProposal("prune-race", base, task), queue);
        var admission = assertInstanceOf(ExecutorSubmissionService.ProposalAdmission.class, admitted.get());
        pausePrune.set(true);
        FutureTask<java.util.Optional<CompletionStage<ProposalResult>>> lookup = new FutureTask<>(
                () -> service.completion("prune-race"));
        Thread lookupThread = new Thread(lookup, "proposal-completion-prune-test");
        lookupThread.setDaemon(true);
        lookupThread.start();
        try {
            assertTrue(pruneStarted.await(1, TimeUnit.SECONDS));
            admission.process();
        } finally {
            releasePrune.countDown();
        }

        java.util.Optional<CompletionStage<ProposalResult>> retained = lookup.get(1, TimeUnit.SECONDS);
        assertTrue(retained.isPresent(), "completion evidence published during pruning must retain its full window");
        assertInstanceOf(ProposalResult.Committed.class,
                retained.orElseThrow().toCompletableFuture().get(1, TimeUnit.SECONDS));
        assertEquals(1_000_000_000L, clock.get(), "the completion race must not rely on clock advancement");
    }

    @Test
    void proposalAndSnapshotCopyNestedMetadataByValue() throws Exception {
        Map<String, Object> nested = new HashMap<>();
        List<Object> values = new ArrayList<>(List.of("before"));
        nested.put("values", values);
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("nested", nested);
        Task original = Task.builder(fromJson(TASK_JSON, Task.class)).metadata(metadata).build();

        TaskSnapshot snapshot = new TaskSnapshot(original, new TaskRevision(1));
        TaskProposal proposal = new TaskProposal("immutable-values", snapshot, original);
        values.set(0, "after");
        nested.put("other", true);
        metadata.put("later", true);

        Map<?, ?> copiedMetadata = (Map<?, ?>) proposal.proposedTask().metadata().get("nested");
        assertEquals(List.of("before"), copiedMetadata.get("values"));
        assertFalse(copiedMetadata.containsKey("other"));
        assertFalse(proposal.proposedTask().metadata().containsKey("later"));
        assertEquals(List.of("before"), ((Map<?, ?>) snapshot.task().metadata().get("nested")).get("values"));
        assertThrows(UnsupportedOperationException.class,
                () -> ((List<Object>) copiedMetadata.get("values")).add("mutate"));
    }

    @Test
    void snapshotAndProposalCopyTopLevelAndTimelineStatusMessagesByValue() throws Exception {
        Task baseTask = fromJson(TASK_JSON, Task.class);
        List<Object> topLevelValues = new ArrayList<>(List.of("status-original"));
        Message topLevelMessage = Message.builder()
                .role(Message.Role.ROLE_AGENT)
                .parts(List.of(new org.a2aproject.sdk.spec.TextPart("top-level status")))
                .metadata(Map.of("nested", Map.of("values", topLevelValues)))
                .build();
        Task withTopLevelStatus = Task.builder(baseTask)
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING, topLevelMessage, null))
                .build();
        TaskSnapshot snapshot = new TaskSnapshot(withTopLevelStatus, new TaskRevision(1));

        List<Object> timelineValues = new ArrayList<>(List.of("timeline-original"));
        Message timelineMessage = Message.builder()
                .role(Message.Role.ROLE_AGENT)
                .parts(List.of(new org.a2aproject.sdk.spec.TextPart("timeline status")))
                .metadata(Map.of("nested", Map.of("values", timelineValues)))
                .build();
        Task proposed = Task.builder(baseTask)
                .timeline(List.of(new TimelineEntry(2,
                        new TimelineEntry.StatusValue(new TaskStatus(TaskState.TASK_STATE_WORKING,
                                timelineMessage, null)))))
                .build();
        TaskProposal proposal = new TaskProposal("status-message-copy", snapshot, proposed);

        topLevelValues.set(0, "mutated-after-snapshot");
        timelineValues.set(0, "mutated-after-proposal");

        TaskStatus copiedTopLevelStatus = snapshot.task().status();
        assertEquals(List.of("status-original"),
                statusMessageValues(java.util.Objects.requireNonNull(copiedTopLevelStatus.message())));
        TimelineEntry.StatusValue timelineEntry = assertInstanceOf(TimelineEntry.StatusValue.class,
                proposal.proposedTask().timeline().get(0).entry());
        assertEquals(List.of("timeline-original"),
                statusMessageValues(java.util.Objects.requireNonNull(timelineEntry.status().message())));
    }

    @Test
    void rejectedProposalIsOriginLocalAndLeavesTaskAndObserversUsable() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        store.save(task, true);
        TaskSnapshot base = store.readSnapshot(task.id());
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        return new ProposalResult.Rejected(proposal.correlationId(),
                                ProposalResult.Rejected.Kind.CONFLICT, "stale proposal", base.revision());
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofSeconds(2), Duration.ofSeconds(2));
        AtomicInteger replicationCalls = new AtomicInteger();
        EventQueue main = EventQueueUtil.getEventQueueBuilder(bus)
                .taskId(task.id())
                .mainEventBus(bus)
                .hook(item -> replicationCalls.incrementAndGet())
                .build();
        EventQueue producer = main.tap();
        EventQueue observer = main.tap();

        ProposalResult result = service.submitTask(new TaskProposal("reject-1", base, task), producer)
                .toCompletableFuture().get(2, TimeUnit.SECONDS);

        assertInstanceOf(ProposalResult.Rejected.class, result);
        assertEquals(TaskState.TASK_STATE_WORKING, store.get(task.id()).status().state());
        assertNull(producer.dequeueEventItem(0), "rejection belongs to the result channel");
        assertNull(observer.dequeueEventItem(0), "rejection must not be broadcast");
        assertEquals(0, replicationCalls.get(), "a rejected proposal must not replicate");

        TaskStatusUpdateEvent progress = TaskStatusUpdateEvent.builder()
                .taskId(task.id())
                .contextId(task.contextId())
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .build();
        producer.enqueueEvent(progress);
        assertInstanceOf(TaskStatusUpdateEvent.class,
                observer.dequeueEventItem(2_000).getEvent(), "the observer remains usable after rejection");
        assertEquals(2, store.get(task.id()).generation(), "legacy-saved base baselined to 1, then one committed event");
        assertEquals(1, replicationCalls.get(), "a later committed event still reaches replication");
    }

    @Test
    void failuresDistinguishKnownNonCommitFromIndeterminateOutcome() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        EventQueue producer = createMainQueue(task.id()).tap();

        ExecutorSubmissionService knownService = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        throw new TaskMutationNotCommittedException(task.id(), "write rejected");
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofSeconds(2), Duration.ofSeconds(2));
        ProposalResult known = knownService.submitTask(new TaskProposal("known", base, task), producer)
                .toCompletableFuture().get(2, TimeUnit.SECONDS);
        assertEquals(ProposalResult.Failed.CommitCertainty.KNOWN_NOT_COMMITTED,
                assertInstanceOf(ProposalResult.Failed.class, known).certainty());

        ExecutorSubmissionService unknownService = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        throw new TaskMutationOutcomeUnknownException(task.id(), "storage outcome unknown");
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofSeconds(2), Duration.ofSeconds(2));
        ProposalResult unknown = unknownService.submitTask(new TaskProposal("unknown", base, task), producer)
                .toCompletableFuture().get(2, TimeUnit.SECONDS);
        assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE,
                assertInstanceOf(ProposalResult.Failed.class, unknown).certainty());
    }

    @Test
    void observationTimeoutRetainsCorrelationAndLateCompletion() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        CountDownLatch enteredAuthority = new CountDownLatch(1);
        CountDownLatch releaseAuthority = new CountDownLatch(1);
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        enteredAuthority.countDown();
                        await(releaseAuthority);
                        return new ProposalResult.Committed(proposal.correlationId(),
                                new TaskSnapshot(task, new TaskRevision(2)), List.of(), false);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofSeconds(2), Duration.ofMillis(25));

        RequestContext requestContext = requestContext(task, base);
        AgentEmitter emitter = new AgentEmitter(requestContext, createMainQueue(task.id()).tap(),
                new ExecutionProposalContext(requestContext, service));
        CompletableFuture<ProposalResult> observed = emitter.submitTask(
                new TaskProposal("late-result", base, task)).toCompletableFuture();
        assertTrue(enteredAuthority.await(2, TimeUnit.SECONDS));
        ProposalResult timeout = observed.get(2, TimeUnit.SECONDS);
        assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE,
                assertInstanceOf(ProposalResult.Failed.class, timeout).certainty());
        CompletableFuture<ProposalResult> eventual = emitter.proposalCompletion("late-result")
                .orElseThrow().toCompletableFuture();
        assertFalse(eventual.isDone(), "observation timeout must not discard or complete the underlying result");

        releaseAuthority.countDown();
        ProposalResult committed = eventual.get(2, TimeUnit.SECONDS);
        assertInstanceOf(ProposalResult.Committed.class, committed);
        assertEquals("late-result", committed.correlationId());
    }

    @Test
    void blockedClientContinuationsCannotStarveOtherObservationDeadlines() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        EventQueue queue = mock(EventQueue.class);
        when(queue.isForTask(anyString())).thenReturn(true);
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        throw new AssertionError("the test queue retains admitted items");
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofSeconds(1), Duration.ofMillis(250));
        CountDownLatch fourCallbacksEntered = new CountDownLatch(4);
        CountDownLatch releaseCallbacks = new CountDownLatch(1);
        try {
            for (int i = 0; i < 4; i++) {
                service.submitTask(new TaskProposal("blocked-continuation-" + i, base, task), queue)
                        .thenRun(() -> {
                            fourCallbacksEntered.countDown();
                            await(releaseCallbacks);
                        });
            }
            assertTrue(fourCallbacksEntered.await(2, TimeUnit.SECONDS));

            ProposalResult fifth = service.submitTask(
                    new TaskProposal("deadline-behind-blocked-continuations", base, task), queue)
                    .toCompletableFuture().get(750, TimeUnit.MILLISECONDS);
            assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE,
                    assertInstanceOf(ProposalResult.Failed.class, fifth).certainty());
        } finally {
            releaseCallbacks.countDown();
        }
    }

    @Test
    void authoritativeTimeoutFailureReachesLegacyVoidSink() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        java.util.concurrent.TimeoutException authorityTimeout =
                new java.util.concurrent.TimeoutException("authority storage outcome is uncertain");
        RequestContext context = requestContext(task, base);
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        return new ProposalResult.Failed(proposal.correlationId(), "authority timeout",
                                authorityTimeout, ProposalResult.Failed.CommitCertainty.INDETERMINATE);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, context, Duration.ofSeconds(1), Duration.ofSeconds(1));
        ExecutionProposalContext execution = new ExecutionProposalContext(context, service);
        CountDownLatch delivered = new CountDownLatch(1);
        AtomicReference<ProposalResult> outcome = new AtomicReference<>();
        AgentEmitter emitter = new AgentEmitter(context, createMainQueue(task.id()).tap(), execution);
        emitter.addProposalResultListener(result -> {
            outcome.set(result);
            delivered.countDown();
        });

        emitter.addTask(task);

        assertTrue(delivered.await(1, TimeUnit.SECONDS));
        ProposalResult.Failed failed = assertInstanceOf(ProposalResult.Failed.class, outcome.get());
        assertEquals(authorityTimeout, failed.cause());
        assertEquals(failed, execution.lastResult());
    }

    @Test
    void delayedTimeoutListenerCannotOverwriteLateAuthorityOutcome() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        CountDownLatch enteredAuthority = new CountDownLatch(1);
        CountDownLatch releaseAuthority = new CountDownLatch(1);
        CountDownLatch timeoutListenerEntered = new CountDownLatch(1);
        CountDownLatch releaseTimeoutListener = new CountDownLatch(1);
        CountDownLatch committedListenerDelivered = new CountDownLatch(1);
        CountDownLatch staleTimeoutDelivered = new CountDownLatch(1);
        List<ProposalResult> listenerResults = new CopyOnWriteArrayList<>();
        RequestContext requestContext = requestContext(task, base);
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        enteredAuthority.countDown();
                        await(releaseAuthority);
                        return new ProposalResult.Committed(proposal.correlationId(),
                                new TaskSnapshot(task, new TaskRevision(2)), List.of(), true);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, requestContext, Duration.ofSeconds(1), Duration.ofMillis(30));
        ExecutionProposalContext context = new ExecutionProposalContext(requestContext, service);
        context.addResultListener(result -> {
            listenerResults.add(result);
            if (result instanceof ProposalResult.Failed failed
                    && failed.cause() instanceof java.util.concurrent.TimeoutException) {
                timeoutListenerEntered.countDown();
                await(releaseTimeoutListener);
            } else if (result instanceof ProposalResult.Committed) {
                committedListenerDelivered.countDown();
            }
        });
        context.addResultListener(result -> {
            if (result instanceof ProposalResult.Failed failed
                    && failed.cause() instanceof java.util.concurrent.TimeoutException) {
                staleTimeoutDelivered.countDown();
            }
        });
        AgentEmitter emitter = new AgentEmitter(requestContext, createMainQueue(task.id()).tap(), context);
        var observed = emitter.submitTask(new TaskProposal("timeout-order", base, task));
        assertTrue(enteredAuthority.await(1, TimeUnit.SECONDS));
        assertTrue(timeoutListenerEntered.await(1, TimeUnit.SECONDS));

        releaseAuthority.countDown();
        assertInstanceOf(ProposalResult.Committed.class, emitter.proposalCompletion("timeout-order")
                .orElseThrow().toCompletableFuture().get(1, TimeUnit.SECONDS));
        assertFalse(committedListenerDelivered.await(100, TimeUnit.MILLISECONDS),
                "the same submission must not invoke a final listener concurrently with its timeout listener");
        releaseTimeoutListener.countDown();
        assertTrue(committedListenerDelivered.await(1, TimeUnit.SECONDS));
        assertFalse(staleTimeoutDelivered.await(100, TimeUnit.MILLISECONDS),
                "a later listener must not receive an observation timeout after authority committed");
        assertTrue(listenerResults.size() >= 2);
        assertInstanceOf(ProposalResult.Failed.class, listenerResults.get(0));
        assertInstanceOf(ProposalResult.Committed.class, listenerResults.get(listenerResults.size() - 1));
        assertInstanceOf(ProposalResult.Committed.class, context.lastResult());
        assertInstanceOf(ProposalResult.Failed.class, observed.toCompletableFuture().get(1, TimeUnit.SECONDS));
    }

    @Test
    void retainedVoidEmitterKeepsInvocationBaseAndExplicitRefreshCanRebuild() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot invocationBase = new TaskSnapshot(task, new TaskRevision(1));
        AtomicReference<TaskSnapshot> current = new AtomicReference<>(invocationBase);
        AtomicInteger calls = new AtomicInteger();
        List<TaskRevision> observedBases = new CopyOnWriteArrayList<>();
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        observedBases.add(proposal.baseSnapshot().revision());
                        if (calls.getAndIncrement() == 0) {
                            TaskSnapshot committed = new TaskSnapshot(proposal.proposedTask(), new TaskRevision(2));
                            current.set(committed);
                            return new ProposalResult.Committed(proposal.correlationId(), committed, List.of(), true);
                        }
                        if (!proposal.baseSnapshot().revision().equals(current.get().revision())) {
                            return new ProposalResult.Rejected(proposal.correlationId(),
                                    ProposalResult.Rejected.Kind.CONFLICT, "invocation base is stale",
                                    current.get().revision());
                        }
                        return new ProposalResult.Committed(proposal.correlationId(), current.get(), List.of(), false);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return current.get();
                    }
                }, requestContext(task, invocationBase), Duration.ofSeconds(2), Duration.ofSeconds(2));
        RequestContext requestContext = requestContext(task, invocationBase);
        ExecutionProposalContext execution = new ExecutionProposalContext(requestContext, service);
        EventQueue producer = createMainQueue(task.id()).tap();
        AgentEmitter emitter = new AgentEmitter(requestContext, producer, execution);
        CountDownLatch voidResults = new CountDownLatch(2);
        List<ProposalResult> voidOutcomes = new CopyOnWriteArrayList<>();
        List<String> callbackThreads = new CopyOnWriteArrayList<>();
        emitter.addProposalResultListener(result -> {
            voidOutcomes.add(result);
            callbackThreads.add(Thread.currentThread().getName());
            voidResults.countDown();
        });

        emitter.addTask(task);
        emitter.emitEvent(task);
        assertTrue(voidResults.await(2, TimeUnit.SECONDS));
        assertEquals(2, voidOutcomes.size());
        assertTrue(voidOutcomes.stream().anyMatch(ProposalResult.Committed.class::isInstance));
        assertTrue(voidOutcomes.stream().anyMatch(ProposalResult.Rejected.class::isInstance));
        assertEquals(List.of(new TaskRevision(1), new TaskRevision(1)), observedBases,
                "acknowledged legacy emissions must not advance retained proposal provenance");
        assertTrue(callbackThreads.stream().noneMatch("MainEventBusProcessor"::equals));

        TaskSnapshot refreshed = emitter.refreshTask();
        ProposalResult explicit = emitter.submitTask(new TaskProposal("rebuilt", refreshed, task))
                .toCompletableFuture().get(2, TimeUnit.SECONDS);
        assertInstanceOf(ProposalResult.Committed.class, explicit);
        assertEquals(new TaskRevision(2), refreshed.revision());
    }

    @Test
    void rejectionCallbackCanRefreshRebuildAndSubmitWithoutBlockingProcessor() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot oldBase = new TaskSnapshot(task, new TaskRevision(1));
        TaskSnapshot current = new TaskSnapshot(task, new TaskRevision(2));
        CountDownLatch enteredFirst = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        if (calls.getAndIncrement() == 0) {
                            enteredFirst.countDown();
                            await(releaseFirst);
                            return new ProposalResult.Rejected(proposal.correlationId(),
                                    ProposalResult.Rejected.Kind.CONFLICT, "stale", current.revision());
                        }
                        return new ProposalResult.Committed(proposal.correlationId(), current, List.of(), false);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return current;
                    }
                }, Duration.ofSeconds(2), Duration.ofSeconds(2));
        EventQueue producer = createMainQueue(task.id()).tap();
        CompletableFuture<ProposalResult> first = service.submitTask(
                new TaskProposal("callback-first", oldBase, task), producer).toCompletableFuture();
        assertTrue(enteredFirst.await(2, TimeUnit.SECONDS));
        CompletableFuture<ProposalResult> retry = first.thenCompose(result -> {
            assertInstanceOf(ProposalResult.Rejected.class, result);
            TaskSnapshot refreshed = service.refreshTask(task.id());
            return service.submitTask(new TaskProposal("callback-rebuilt", refreshed, task), producer)
                    .toCompletableFuture();
        });

        releaseFirst.countDown();
        assertInstanceOf(ProposalResult.Committed.class, retry.get(2, TimeUnit.SECONDS));
        assertEquals(2, calls.get());
    }

    @Test
    void missingOpeningContextMakesNullBaseAKnownNonCommit() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        AtomicInteger calls = new AtomicInteger();
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        calls.incrementAndGet();
                        return new ProposalResult.Committed(proposal.correlationId(),
                                new TaskSnapshot(task, new TaskRevision(1)), List.of(), false);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return new TaskSnapshot(task, new TaskRevision(1));
                    }
                }, Duration.ofSeconds(1), Duration.ofSeconds(1));

        ProposalResult result = service.submitTask(new TaskProposal("no-opening", null, task),
                createMainQueue(task.id()).tap()).toCompletableFuture().get(1, TimeUnit.SECONDS);

        assertEquals(ProposalResult.Failed.CommitCertainty.KNOWN_NOT_COMMITTED,
                assertInstanceOf(ProposalResult.Failed.class, result).certainty());
        assertEquals(0, calls.get(), "a null base without retained opening input must never be admitted");
    }

    @Test
    void productionAuthorityRejectsBaseStaledByExternalMutation() throws Exception {
        Task initial = fromJson(TASK_JSON, Task.class);
        store.save(initial, true);
        TaskSnapshot invocationBase = java.util.Objects.requireNonNull(store.readSnapshot(initial.id()));
        Task externalMutation = Task.builder(initial).metadata(java.util.Map.of("external", true)).build();
        store.save(externalMutation, true);
        TaskSnapshot externallyCommitted = java.util.Objects.requireNonNull(store.readSnapshot(initial.id()));
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(store), requestContext(initial, invocationBase),
                Duration.ofSeconds(2), Duration.ofSeconds(2));
        EventQueue producer = createMainQueue(initial.id()).tap();
        Task proposed = Task.builder(initial).metadata(java.util.Map.of("agent", true)).build();

        ProposalResult result = service.submitTask(
                new TaskProposal("external-stale", invocationBase, proposed), producer)
                .toCompletableFuture().get(2, TimeUnit.SECONDS);

        ProposalResult.Rejected rejected = assertInstanceOf(ProposalResult.Rejected.class, result);
        assertEquals(ProposalResult.Rejected.Kind.CONFLICT, rejected.kind());
        assertEquals(externallyCommitted.revision(), rejected.currentRevision());
        // Reading the snapshot baselined the legacy-saved external mutation (generation 0 -> 1) before the rejection.
        assertEquals(externallyCommitted.task(), store.get(initial.id()), "rejection preserves the external mutation");
    }

    @Test
    void productionAuthorityRejectsDifferentTaskValueWithReusedRevision() throws Exception {
        Task initial = fromJson(TASK_JSON, Task.class);
        store.save(initial, true);
        TaskSnapshot current = java.util.Objects.requireNonNull(store.readSnapshot(initial.id()));
        TaskSnapshot forgedBase = new TaskSnapshot(
                Task.builder(initial).metadata(Map.of("forged", true)).build(), current.revision());
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(store), Duration.ofSeconds(1), Duration.ofSeconds(1));

        ProposalResult result = service.submitTask(new TaskProposal("wrong-value-same-revision", forgedBase, initial),
                createMainQueue(initial.id()).tap()).toCompletableFuture().get(1, TimeUnit.SECONDS);

        assertEquals(ProposalResult.Rejected.Kind.CONFLICT,
                assertInstanceOf(ProposalResult.Rejected.class, result).kind());
        assertEquals(current, store.readSnapshot(initial.id()));
    }

    @Test
    void unprovenTypedAdmissionFailureIsIndeterminate() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        TaskSnapshot base = new TaskSnapshot(task, new TaskRevision(1));
        EventQueue queue = mock(EventQueue.class);
        when(queue.isForTask(anyString())).thenReturn(true);
        AtomicLong suppliedTimeout = new AtomicLong();
        AtomicInteger authorityCalls = new AtomicInteger();
        doAnswer(invocation -> {
            suppliedTimeout.set(invocation.getArgument(1));
            throw new EventQueue.EnqueueTimeoutException();
        }).when(queue).enqueueItem(any(), anyLong(), any());
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        authorityCalls.incrementAndGet();
                        return new ProposalResult.Committed(proposal.correlationId(), base, List.of(), false);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofMillis(37), Duration.ofMillis(200));

        ProposalResult result = service.submitTask(new TaskProposal("admission-timeout", base, task), queue)
                .toCompletableFuture().get(1, TimeUnit.SECONDS);

        ProposalResult.Failed failed = assertInstanceOf(ProposalResult.Failed.class, result);
        assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE, failed.certainty());
        assertEquals(37, suppliedTimeout.get(), "the configured finite admission deadline reaches the queue");
        assertEquals(0, authorityCalls.get(), "a rejected admission never reaches the authority");
    }

    @Test
    void typedTimeoutAndInterruptionAfterForwardingRetainTheEventualAuthorityResult() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        store.save(task, true);
        TaskSnapshot base = java.util.Objects.requireNonNull(store.readSnapshot(task.id()));
        CountDownLatch processorBlocked = new CountDownLatch(1);
        CountDownLatch releaseProcessor = new CountDownLatch(1);
        processor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String taskId, Event event) {
                if (event instanceof TaskStatusUpdateEvent) {
                    processorBlocked.countDown();
                    await(releaseProcessor);
                }
            }

            @Override
            public void onTaskFinalized(String taskId) {
            }
        });
        EventQueue producer = createMainQueue(task.id()).tap();
        producer.enqueueEvent(TaskStatusUpdateEvent.builder()
                .taskId(task.id()).contextId(task.contextId())
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build());
        assertTrue(processorBlocked.await(1, TimeUnit.SECONDS));

        AtomicInteger authorityWrites = new AtomicInteger();
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        authorityWrites.incrementAndGet();
                        return new ProposalResult.Committed(proposal.correlationId(),
                                new TaskSnapshot(proposal.proposedTask(), new TaskRevision(2)), List.of(), true);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofSeconds(1), Duration.ofSeconds(2));
        RequestContext requestContext = requestContext(task, base);
        ExecutionProposalContext execution = new ExecutionProposalContext(requestContext, service);
        CopyOnWriteArrayList<ProposalResult> outcomes = new CopyOnWriteArrayList<>();
        CountDownLatch twoCommits = new CountDownLatch(2);
        CountDownLatch twoNotices = new CountDownLatch(2);
        execution.addResultListener(result -> {
            outcomes.add(result);
            if (result instanceof ProposalResult.Committed) {
                twoCommits.countDown();
            } else {
                twoNotices.countDown();
            }
        });

        RuntimeException[] forwardingFailures = {
                new EventQueue.EnqueueTimeoutException(),
                new EventQueue.EnqueueInterruptedException(new InterruptedException("forwarded then interrupted"))
        };
        try {
            for (int i = 0; i < forwardingFailures.length; i++) {
                RuntimeException failure = forwardingFailures[i];
                EventQueue adapter = mock(EventQueue.class);
                when(adapter.isForTask(anyString())).thenReturn(true);
                doAnswer(invocation -> {
                    producer.enqueueItem(invocation.getArgument(0), invocation.getArgument(1),
                            invocation.getArgument(2));
                    throw failure;
                }).when(adapter).enqueueItem(any(), anyLong(), any());

                String correlationId = "forwarded-typed-" + i;
                CompletionStage<ProposalResult> observed = execution.submitTask(
                        new TaskProposal(correlationId, base, task), adapter);
                ProposalResult.Failed dispatchNotice = assertInstanceOf(ProposalResult.Failed.class,
                        observed.toCompletableFuture().get(1, TimeUnit.SECONDS));
                assertEquals(ProposalResult.Failed.CommitCertainty.INDETERMINATE, dispatchNotice.certainty());
                assertFalse(execution.completion(correlationId).orElseThrow().toCompletableFuture().isDone(),
                        "ambiguous forwarding must retain an unresolved authority result");
            }

            assertTrue(twoNotices.await(1, TimeUnit.SECONDS));
        } finally {
            releaseProcessor.countDown();
        }

        assertTrue(twoCommits.await(2, TimeUnit.SECONDS));
        for (int i = 0; i < forwardingFailures.length; i++) {
            ProposalResult eventual = execution.completion("forwarded-typed-" + i).orElseThrow()
                    .toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertInstanceOf(ProposalResult.Committed.class, eventual);
        }
        assertEquals(2, authorityWrites.get());
    }

    @Test
    void aFullRealQueueReportsKnownNonAdmissionAndReleasesThePermit() throws Exception {
        Task task = fromJson(TASK_JSON, Task.class);
        store.save(task, true);
        CountDownLatch firstEventEnteredProcessor = new CountDownLatch(1);
        CountDownLatch releaseProcessor = new CountDownLatch(1);
        processor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String taskId, Event event) {
                if (event instanceof TaskStatusUpdateEvent) {
                    firstEventEnteredProcessor.countDown();
                    await(releaseProcessor);
                }
            }

            @Override
            public void onTaskFinalized(String taskId) {
            }
        });
        EventQueue main = EventQueueUtil.getEventQueueBuilder(bus)
                .taskId(task.id()).queueSize(1).taskStateProvider(store).mainEventBus(bus).build();
        EventQueue producer = main.tap();
        EventQueue observer = main.tap();
        TaskStatusUpdateEvent progress = TaskStatusUpdateEvent.builder()
                .taskId(task.id()).contextId(task.contextId())
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build();
        producer.enqueueEvent(progress);
        assertTrue(firstEventEnteredProcessor.await(1, TimeUnit.SECONDS));

        AtomicInteger authorityCalls = new AtomicInteger();
        TaskSnapshot base = java.util.Objects.requireNonNull(store.readSnapshot(task.id()));
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                new ExecutorSubmissionService.ProposalAuthority() {
                    @Override
                    public ProposalResult process(TaskProposal proposal) {
                        authorityCalls.incrementAndGet();
                        return new ProposalResult.Committed(proposal.correlationId(), base, List.of(), false);
                    }

                    @Override
                    public TaskSnapshot refreshTask(String taskId) {
                        return base;
                    }
                }, Duration.ofMillis(30), Duration.ofSeconds(1));
        ProposalResult admission = service.submitTask(new TaskProposal("real-full-queue", base, task), producer)
                .toCompletableFuture().get(1, TimeUnit.SECONDS);

        assertEquals(ProposalResult.Failed.CommitCertainty.KNOWN_NOT_COMMITTED,
                assertInstanceOf(ProposalResult.Failed.class, admission).certainty());
        assertEquals(0, authorityCalls.get());
        releaseProcessor.countDown();
        assertInstanceOf(TaskStatusUpdateEvent.class, observer.dequeueEventItem(1_000).getEvent());
        producer.enqueueEvent(progress, 1, TimeUnit.SECONDS);
        assertInstanceOf(TaskStatusUpdateEvent.class, observer.dequeueEventItem(1_000).getEvent(),
                "a real admission timeout must not leak the queue permit");
    }

    private EventQueue createMainQueue(String taskId) {
        return EventQueueUtil.getEventQueueBuilder(bus).taskId(taskId).mainEventBus(bus).build();
    }

    private record ForgedTaskItem(Task task, @Nullable TaskProposal proposal,
            @Nullable TaskSnapshot snapshot) implements EventQueueItem {
        @Override
        public Task getEvent() {
            return task;
        }

        @Override
        public boolean isReplicated() {
            return false;
        }

        @Override
        public @Nullable TaskProposal taskProposal() {
            return proposal;
        }

        @Override
        public @Nullable TaskSnapshot committedSnapshot() {
            return snapshot;
        }
    }

    private static RequestContext requestContext(Task task, TaskSnapshot snapshot) throws Exception {
        return new RequestContext.Builder()
                .setTaskId(task.id())
                .setContextId(task.contextId())
                .setTaskSnapshot(snapshot)
                .build();
    }

    private static List<?> statusMessageValues(Message message) {
        Map<?, ?> metadata = java.util.Objects.requireNonNull(message.metadata());
        Map<?, ?> nested = (Map<?, ?>) metadata.get("nested");
        return (List<?>) nested.get("values");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(2, TimeUnit.SECONDS)) {
                throw new AssertionError("authority release timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        synchronized void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public synchronized Instant instant() {
            return instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
