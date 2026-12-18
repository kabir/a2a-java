package org.a2aproject.sdk.server.requesthandlers;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveInputSession;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.config.A2AConfigProvider;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.EventQueueItem;
import org.a2aproject.sdk.server.events.EventQueueUtil;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.events.MainEventBusProcessorCallback;
import org.a2aproject.sdk.server.multitenancy.AgentExecutorRouter;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.ExecutionClaimAuthority;
import org.a2aproject.sdk.server.tasks.PendingTaskInput;
import org.a2aproject.sdk.server.tasks.PushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskStateProvider;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.server.version.ServerVersionPolicy;
import org.a2aproject.sdk.server.version.VersionedOutputProjector;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.PushNotificationNotSupportedError;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskNotCancelableError;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Integration tests for DefaultRequestHandler focusing on AUTH_REQUIRED workflow.
 * Tests verify the special interrupt behavior where AUTH_REQUIRED tasks:
 * 1. Return immediately to the client
 * 2. Continue agent execution in background
 * 3. Keep queues open for late events
 * 4. Perform async cleanup
 */
public class DefaultRequestHandlerTest {

    @Test
    void twoOrdinarySendersHaveOneWinnerBeforeQueueAndMutationSideEffects() throws Exception {
        useStore(new InMemoryTaskStore(true));
        InMemoryTaskStore store = (InMemoryTaskStore) taskStore;
        Task active = Task.builder().id("ordinary-claim-race").contextId("ordinary-claim-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
        store.save(active, false);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        AtomicInteger launches = new AtomicInteger();
        agentExecutorExecute = (context, emitter) -> {
            launches.incrementAndGet();
            emitter.startWork();
            workerStarted.countDown();
            try {
                releaseWorker.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                workerExited.countDown();
            }
        };
        try {
            ServerCallContext context = liveEnabledContext("1.0");
            requestHandler.onMessageSend(ordinaryParams(active, "ordinary-winner"), context);
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS));
            EventQueue queueBefore = queueManager.get(active.id());
            var snapshotBeforeLoser = store.readSnapshot(active.id());

            assertThrows(UnsupportedOperationError.class,
                    () -> requestHandler.onMessageSend(ordinaryParams(active, "ordinary-loser"), context));

            assertEquals(1, launches.get(), "the losing ordinary call must not launch an executor");
            assertSame(queueBefore, queueManager.get(active.id()), "the losing call must not install or replace a queue");
            assertEquals(snapshotBeforeLoser, store.readSnapshot(active.id()),
                    "the losing call must not commit input");
        } finally {
            releaseWorker.countDown();
        }
        assertTrue(workerExited.await(5, TimeUnit.SECONDS));
        awaitNoExecutionClaim(active.id());
    }

    @Test
    void legacyOnlyHandlerWithStockStoreKeepsOrdinaryContentionBehavior() throws Exception {
        InMemoryTaskStore store = (InMemoryTaskStore) taskStore;
        Task active = Task.builder().id("legacy-ordinary-contention").contextId("legacy-ordinary-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
        store.save(active, false);
        CountDownLatch firstWorkerStarted = new CountDownLatch(1);
        CountDownLatch workersStarted = new CountDownLatch(2);
        CountDownLatch releaseWorkers = new CountDownLatch(1);
        AtomicInteger launches = new AtomicInteger();
        agentExecutorExecute = (context, emitter) -> {
            launches.incrementAndGet();
            emitter.startWork();
            firstWorkerStarted.countDown();
            workersStarted.countDown();
            try {
                releaseWorkers.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        ServerCallContext legacyContext = contextWithVersion("1.0");
        try {
            requestHandler.onMessageSend(ordinaryParams(active, "legacy-ordinary-first"), legacyContext);
            assertTrue(firstWorkerStarted.await(5, TimeUnit.SECONDS));
            assertNull(((ExecutionClaimAuthority) store).currentExecutionClaim(active.id()));

            assertDoesNotThrow(() -> requestHandler.onMessageSend(
                    ordinaryParams(active, "legacy-ordinary-second"), legacyContext));
            assertTrue(workersStarted.await(5, TimeUnit.SECONDS), "both ordinary sends retain legacy dispatch");
            assertEquals(2, launches.get());
            assertNull(((ExecutionClaimAuthority) store).currentExecutionClaim(active.id()));
        } finally {
            releaseWorkers.countDown();
        }
    }

    @Test
    void defaultOffStoreKeepsNonStreaming11OrdinaryDispatch() {
        InMemoryTaskStore store = (InMemoryTaskStore) taskStore;
        Task active = Task.builder().id("default-off-11-send").contextId("default-off-11-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
        store.save(active, false);
        agentExecutorExecute = (context, emitter) -> emitter.complete();

        EventKind result = requestHandler.onMessageSend(ordinaryParams(active, "default-off-11-input"),
                registeredContext("1.1", Set.of("1.1")));

        assertNotNull(result);
        assertFalse(((ExecutionClaimAuthority) store).liveCohortEnabled());
        assertNull(((ExecutionClaimAuthority) store).currentExecutionClaim(active.id()));
    }

    @Test
    void distinctLegacyAndLiveHandlersShareCohortArbitrationInBothWinnerOrders() throws Exception {
        useStore(new InMemoryTaskStore(true));
        InMemoryTaskStore store = (InMemoryTaskStore) taskStore;
        AtomicInteger executorLaunches = new AtomicInteger();
        AtomicInteger liveLaunches = new AtomicInteger();
        CountDownLatch ordinaryStarted = new CountDownLatch(1);
        CountDownLatch releaseOrdinary = new CountDownLatch(1);
        CountDownLatch ordinaryExited = new CountDownLatch(1);
        agentExecutorExecute = (context, emitter) -> {
            executorLaunches.incrementAndGet();
            emitter.startWork();
            ordinaryStarted.countDown();
            try {
                releaseOrdinary.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                ordinaryExited.countDown();
            }
            emitter.complete();
        };
        DefaultRequestHandler liveHandler = DefaultRequestHandler.builder()
                .agentExecutor(executor).taskStore(taskStore).queueManager(queueManager)
                .pushConfigStore(pushConfigStore).pushNotificationsEnabled(true)
                .mainEventBusProcessor(mainEventBusProcessor).executor(internalExecutor)
                .eventConsumerExecutor(internalExecutor).authorizationRequired(false).build();
        LiveAgentExecutor liveExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                liveLaunches.incrementAndGet();
            }

            @Override
            public void executeLive(RequestContext context, AgentEmitter emitter, LiveInputSession session) {
                liveLaunches.incrementAndGet();
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter emitter) {
            }
        };
        ServerCallContext liveCallContext = registeredContext("1.1", Set.of("1.1"));
        ServerCallContext legacyUnaryContext = contextWithEffectiveCard(true);
        legacyUnaryContext.attachInterfaceRegistration(new InterfaceRegistration(TransportProtocol.JSONRPC,
                "http://legacy.example", null, Set.of("0.3", "1.0"), false));
        ServerCallContext legacyStreamingContext = contextWithEffectiveCard(true);
        legacyStreamingContext.attachInterfaceRegistration(new InterfaceRegistration(TransportProtocol.JSONRPC,
                "http://legacy.example", null, Set.of("0.3", "1.0"), false));
        try {
            Task liveUnaryTask = Task.builder().id("live-first-unary").contextId("live-first-unary-context")
                    .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
            store.save(liveUnaryTask, false);
            LiveExecutorRegistry.Lease liveUnary = liveHandler.reserveLiveExecutor(liveUnaryTask.id(), liveExecutor,
                    new RequestContext.Builder().setTaskId(liveUnaryTask.id())
                            .setContextId(liveUnaryTask.contextId()).setServerCallContext(liveCallContext).build());
            var unaryBefore = store.readSnapshot(liveUnaryTask.id());
            assertThrows(UnsupportedOperationError.class, () -> requestHandler.onMessageSend(
                    ordinaryParamsWithHook(liveUnaryTask, "legacy-loses-unary"), legacyUnaryContext));
            assertEquals(unaryBefore, store.readSnapshot(liveUnaryTask.id()));
            assertNull(queueManager.get(liveUnaryTask.id()));
            assertEquals(List.of(), pushConfigStore.getInfo(
                    new org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams(liveUnaryTask.id())).configs());
            assertEquals(0, executorLaunches.get());
            liveHandler.removeTerminalLiveExecutor(liveUnary);

            Task liveStreamingTask = Task.builder().id("live-first-streaming").contextId("live-first-streaming-context")
                    .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
            store.save(liveStreamingTask, false);
            LiveExecutorRegistry.Lease liveStreaming = liveHandler.reserveLiveExecutor(liveStreamingTask.id(), liveExecutor,
                    new RequestContext.Builder().setTaskId(liveStreamingTask.id())
                            .setContextId(liveStreamingTask.contextId()).setServerCallContext(liveCallContext).build());
            var streamingBefore = store.readSnapshot(liveStreamingTask.id());
            assertThrows(UnsupportedOperationError.class, () -> requestHandler.onMessageSendStream(
                    ordinaryParamsWithHook(liveStreamingTask, "legacy-loses-stream"), legacyStreamingContext));
            assertEquals(streamingBefore, store.readSnapshot(liveStreamingTask.id()));
            assertNull(queueManager.get(liveStreamingTask.id()));
            assertEquals(List.of(), pushConfigStore.getInfo(
                    new org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams(liveStreamingTask.id())).configs());
            assertEquals(0, executorLaunches.get());
            liveHandler.removeTerminalLiveExecutor(liveStreaming);

            Task ordinaryTask = Task.builder().id("ordinary-first-live-loses").contextId("ordinary-first-context")
                    .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
            store.save(ordinaryTask, false);
            requestHandler.onMessageSend(ordinaryParams(ordinaryTask, "legacy-wins"), legacyUnaryContext);
            assertTrue(ordinaryStarted.await(5, TimeUnit.SECONDS));
            EventQueue ordinaryQueue = queueManager.get(ordinaryTask.id());
            var ordinarySnapshot = store.readSnapshot(ordinaryTask.id());
            ExecutionClaim ordinaryClaim = ((ExecutionClaimAuthority) store).currentExecutionClaim(ordinaryTask.id());
            assertNotNull(ordinaryClaim);
            assertEquals(ExecutionClaim.Mode.ORDINARY, ordinaryClaim.mode());

            assertThrows(IllegalStateException.class, () -> liveHandler.reserveLiveExecutor(ordinaryTask.id(),
                    liveExecutor, new RequestContext.Builder().setTaskId(ordinaryTask.id())
                            .setContextId(ordinaryTask.contextId()).setServerCallContext(liveCallContext).build()));
            assertEquals(ordinarySnapshot, store.readSnapshot(ordinaryTask.id()));
            assertSame(ordinaryQueue, queueManager.get(ordinaryTask.id()));
            assertEquals(0, liveLaunches.get());
            assertEquals(1, executorLaunches.get());
        } finally {
            releaseOrdinary.countDown();
            liveHandler.closePublicationReconciler();
        }
        assertTrue(ordinaryExited.await(5, TimeUnit.SECONDS));
    }

    @Test
    void enabledStoreStartsRecoveryBeforeAnyClaimedRequest() throws Exception {
        useStore(new InMemoryTaskStore(true));
        InMemoryTaskStore store = (InMemoryTaskStore) taskStore;
        Task expiredTask = Task.builder().id("cohort-recovery-target").contextId("cohort-recovery-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
        store.save(expiredTask, false);
        ExecutionClaimAuthority authority = store;
        ExecutionClaim expired = authority.acquireExecutionClaim(expiredTask.id(), "expired-ordinary",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMillis(5)).orElseThrow();
        await().atMost(2, TimeUnit.SECONDS).until(() -> !expired.expiresAt().isAfter(Instant.now()));

        await().atMost(5, TimeUnit.SECONDS).until(() -> {
            Task recovered = store.get(expiredTask.id());
            return recovered != null && recovered.status().state() == TaskState.TASK_STATE_FAILED;
        });
        assertNull(authority.currentExecutionClaim(expiredTask.id()));
    }

    @Test
    void authorizationRejectsBeforeExecutionClaimContention() {
        useStore(new InMemoryTaskStore(true));
        InMemoryTaskStore store = (InMemoryTaskStore) taskStore;
        Task active = Task.builder().id("ordinary-auth-order").contextId("ordinary-auth-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
        store.save(active, false);
        ExecutionClaimAuthority authority = (ExecutionClaimAuthority) store;
        ExecutionClaim live = authority.acquireExecutionClaim(active.id(), "held-live-owner", ExecutionClaim.Mode.LIVE,
                Duration.ofMinutes(1)).orElseThrow();
        TaskAuthorizationProvider authorization = mock(TaskAuthorizationProvider.class);
        when(authorization.checkWrite(any(), eq(active.id()), eq(TaskOperation.MESSAGE_SEND))).thenReturn(false);
        ((DefaultRequestHandler) requestHandler).closePublicationReconciler();
        requestHandler = DefaultRequestHandler.builder().agentExecutor(executor).taskStore(taskStore)
                .queueManager(queueManager).pushConfigStore(pushConfigStore).mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor).eventConsumerExecutor(internalExecutor)
                .authorizationProvider(authorization).build();
        AtomicInteger launches = new AtomicInteger();
        agentExecutorExecute = (context, emitter) -> launches.incrementAndGet();

        assertThrows(TaskNotFoundError.class,
                () -> requestHandler.onMessageSend(ordinaryParams(active, "unauthorized-contender"),
                        liveEnabledContext("1.1")));

        verify(authorization).checkWrite(any(), eq(active.id()), eq(TaskOperation.MESSAGE_SEND));
        assertEquals(0, launches.get());
        assertNull(queueManager.get(active.id()));
        assertEquals(live, authority.currentExecutionClaim(active.id()));
        assertSame(active, store.get(active.id()));
    }

    @Test
    void canceledWorkerRetainsClaimUntilWorkerAndAdmittedOutputSettle() throws Exception {
        useStore(new InMemoryTaskStore(true));
        InMemoryTaskStore store = (InMemoryTaskStore) taskStore;
        Task active = Task.builder().id("ordinary-cancel-claim").contextId("ordinary-cancel-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
        store.save(active, false);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch allowWorkerExit = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        CountDownLatch outputAdmitted = new CountDownLatch(1);
        CountDownLatch allowOutputSettlement = new CountDownLatch(1);
        AtomicInteger launches = new AtomicInteger();
        mainEventBusProcessor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String taskId, Event event) {
                if (taskId.equals(active.id()) && event instanceof TaskStatusUpdateEvent update
                        && update.status().state() == TaskState.TASK_STATE_WORKING) {
                    outputAdmitted.countDown();
                    awaitGateIgnoringInterrupt(allowOutputSettlement);
                }
            }

            @Override
            public void onTaskFinalized(String taskId) {
            }
        });
        agentExecutorExecute = (context, emitter) -> {
            launches.incrementAndGet();
            emitter.startWork();
            workerStarted.countDown();
            try {
                allowWorkerExit.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                workerExited.countDown();
            }
        };

        try {
            ServerCallContext context = liveEnabledContext("1.0");
            requestHandler.onMessageSend(ordinaryParams(active, "ordinary-cancel-input"), context);
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS));
            assertTrue(outputAdmitted.await(5, TimeUnit.SECONDS));
            ExecutionClaimAuthority authority = (ExecutionClaimAuthority) store;
            ExecutionClaim claim = authority.currentExecutionClaim(active.id());
            assertNotNull(claim);
            assertEquals(ExecutionClaim.Mode.ORDINARY, claim.mode());

            ((DefaultRequestHandler) requestHandler).cancelRunningAgent(active.id());
            EventQueue disconnectedObserver = queueManager.createOrTap(active.id());
            disconnectedObserver.close(true);
            assertEquals(claim, authority.currentExecutionClaim(active.id()),
                    "cancellation and observer disconnect do not prove worker/output quiescence");
            assertThrows(UnsupportedOperationError.class,
                    () -> requestHandler.onMessageSend(ordinaryParams(active, "ordinary-after-cancel"), context));
            assertEquals(1, launches.get());

            allowWorkerExit.countDown();
            assertTrue(workerExited.await(5, TimeUnit.SECONDS));
            assertEquals(claim, authority.currentExecutionClaim(active.id()),
                    "the admitted status output remains in flight while the main processor callback is held");
        } finally {
            allowWorkerExit.countDown();
            allowOutputSettlement.countDown();
        }
        awaitNoExecutionClaim(active.id());
    }

    @Test
    void synchronousLaunchWrapperFailureReleasesOrdinaryClaim() {
        useStore(new InMemoryTaskStore(true));
        InMemoryTaskStore store = (InMemoryTaskStore) taskStore;
        Task active = Task.builder().id("ordinary-wrapper-failure").contextId("ordinary-wrapper-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
        store.save(active, false);
        ServerCallContext context = contextWithEffectiveCard(true);
        attachLiveRegistration(context);
        context.getState().put(ServerCallContext.EXECUTION_WRAPPER_KEY,
                (java.util.function.UnaryOperator<Runnable>) ignored -> {
                    throw new RejectedExecutionException("ordinary wrapper probe");
                });

        assertThrows(RejectedExecutionException.class,
                () -> requestHandler.onMessageSend(ordinaryParams(active, "ordinary-wrapper-input"), context));

        assertNull(((ExecutionClaimAuthority) store).currentExecutionClaim(active.id()));
        assertFalse(((DefaultRequestHandler) requestHandler).isAgentExecutionTracked(active.id()));
    }

    @Test
    void recoveryFenceBeforeQueuedOrdinaryWorkerEntrySkipsExecutor() throws Exception {
        useStore(new InMemoryTaskStore(true));
        InMemoryTaskStore store = (InMemoryTaskStore) taskStore;
        Task active = Task.builder().id("ordinary-fence-before-start").contextId("ordinary-fence-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
        store.save(active, false);
        CountDownLatch wrapperEntered = new CountDownLatch(1);
        CountDownLatch allowWorkerStart = new CountDownLatch(1);
        AtomicInteger launches = new AtomicInteger();
        agentExecutorExecute = (context, emitter) -> launches.incrementAndGet();
        ServerCallContext callContext = liveEnabledContext("1.0");
        callContext.getState().put(ServerCallContext.EXECUTION_WRAPPER_KEY,
                (java.util.function.UnaryOperator<Runnable>) runnable -> () -> {
                    wrapperEntered.countDown();
                    awaitGate(allowWorkerStart);
                    runnable.run();
                });

        ExecutorService requestThread = Executors.newSingleThreadExecutor();
        try {
            Future<?> send = requestThread.submit(() ->
                    requestHandler.onMessageSend(ordinaryParams(active, "ordinary-fenced-queued"), callContext));
            assertTrue(wrapperEntered.await(2, TimeUnit.SECONDS));
            ExecutionClaimAuthority authority = store;
            ExecutionClaim ordinary = authority.currentExecutionClaim(active.id());
            assertNotNull(ordinary);
            ExecutionClaim recovery = authority.fenceExecutionClaim(ordinary, "recovery-before-start",
                    Duration.ofSeconds(30)).orElseThrow();
            allowWorkerStart.countDown();
            send.get(3, TimeUnit.SECONDS);

            await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                    assertFalse(((DefaultRequestHandler) requestHandler).isAgentExecutionTracked(active.id())));
            assertEquals(0, launches.get(), "the exact start permit is denied after recovery fencing");
            assertEquals(recovery, authority.currentExecutionClaim(active.id()),
                    "the stale unary finalizer cannot release the recovery claim");
        } finally {
            allowWorkerStart.countDown();
            requestThread.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void staleUnaryAndStreamingFinalizersCannotReleaseNewerRecoveryClaim(boolean streaming) throws Exception {
        useStore(new InMemoryTaskStore(true));
        InMemoryTaskStore store = (InMemoryTaskStore) taskStore;
        String taskId = streaming ? "stale-stream-finalizer" : "stale-unary-finalizer";
        Task active = Task.builder().id(taskId).contextId(taskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
        store.save(active, false);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch allowWorkerExit = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        agentExecutorExecute = (context, emitter) -> {
            workerStarted.countDown();
            awaitGate(allowWorkerExit);
            workerExited.countDown();
        };
        ServerCallContext callContext = liveEnabledContext("1.0");
        MessageSendParams params = ordinaryParams(active, taskId + "-input");
        ExecutorService requestThread = Executors.newSingleThreadExecutor();
        try {
            Future<?> send = requestThread.submit(() -> {
                if (streaming) {
                    requestHandler.onMessageSendStream(params, callContext);
                } else {
                    requestHandler.onMessageSend(params, callContext);
                }
            });
            assertTrue(workerStarted.await(3, TimeUnit.SECONDS));
            ExecutionClaimAuthority authority = store;
            ExecutionClaim original = authority.currentExecutionClaim(taskId);
            assertNotNull(original);
            assertEquals(ExecutionClaim.Mode.ORDINARY, original.mode());
            ExecutionClaim recovery = authority.fenceExecutionClaim(original, "recovery-after-start",
                    Duration.ofSeconds(30)).orElseThrow();

            allowWorkerExit.countDown();
            assertTrue(workerExited.await(3, TimeUnit.SECONDS));
            send.get(3, TimeUnit.SECONDS);
            await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                    assertFalse(((DefaultRequestHandler) requestHandler).isAgentExecutionTracked(taskId)));
            assertEquals(recovery, authority.currentExecutionClaim(taskId),
                    "the stale " + (streaming ? "streaming" : "unary")
                            + " finalizer cannot release its replacement recovery claim");
        } finally {
            allowWorkerExit.countDown();
            requestThread.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void pausedUnaryAndStreamingFinalizersPreserveNewTrackedWorkerAndItsRegistration(boolean streaming)
            throws Exception {
        useStore(new InMemoryTaskStore(true));
        InMemoryTaskStore store = (InMemoryTaskStore) taskStore;
        String taskId = streaming ? "finalizer-identity-stream" : "finalizer-identity-unary";
        Task active = Task.builder().id(taskId).contextId(taskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
        store.save(active, false);

        ((DefaultRequestHandler) requestHandler).closePublicationReconciler();
        EventQueueUtil.stop(mainEventBusProcessor);
        ConcurrentMap<String, Message> observedRegistrations = new ConcurrentHashMap<>();
        mainEventBusProcessor = new MainEventBusProcessor(mainEventBus, store, PushNotificationSender.NOOP, queueManager) {
            @Override
            public void registerInitialMessage(String registeredTaskId, Message message) {
                super.registerInitialMessage(registeredTaskId, message);
                observedRegistrations.put(registeredTaskId, message);
            }

            @Override
            public void clearInitialMessageAfterEvents(String registeredTaskId) {
                observedRegistrations.remove(registeredTaskId);
                super.clearInitialMessageAfterEvents(registeredTaskId);
            }
        };
        EventQueueUtil.start(mainEventBusProcessor);
        requestHandler = DefaultRequestHandler.builder().agentExecutor(executor).taskStore(taskStore)
                .queueManager(queueManager).pushConfigStore(pushConfigStore).mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor).eventConsumerExecutor(internalExecutor).authorizationRequired(false).build();

        CountDownLatch aWorkerStarted = new CountDownLatch(1);
        CountDownLatch releaseAWorker = new CountDownLatch(1);
        CountDownLatch bWorkerStarted = new CountDownLatch(1);
        CountDownLatch releaseBWorker = new CountDownLatch(1);
        CountDownLatch aFinalizerEntered = new CountDownLatch(1);
        CountDownLatch releaseAFinalizer = new CountDownLatch(1);
        CountDownLatch bFinalizerEntered = new CountDownLatch(1);
        CountDownLatch releaseBFinalizer = new CountDownLatch(1);
        CountDownLatch cancelReachedExecutor = new CountDownLatch(1);
        AtomicInteger finalizerNumber = new AtomicInteger();
        AtomicInteger launchNumber = new AtomicInteger();
        agentExecutorExecute = (context, emitter) -> {
            int launch = launchNumber.incrementAndGet();
            if (launch == 1) {
                emitter.startWork();
                aWorkerStarted.countDown();
                awaitGateIgnoringInterrupt(releaseAWorker);
            } else {
                emitter.startWork();
                bWorkerStarted.countDown();
                awaitGateIgnoringInterrupt(releaseBWorker);
            }
        };
        agentExecutorCancel = (context, emitter) -> {
            cancelReachedExecutor.countDown();
            emitter.cancel();
        };
        ((DefaultRequestHandler) requestHandler).setRequestFinalizerBarrier(ignored -> {
            if (finalizerNumber.incrementAndGet() == 1) {
                aFinalizerEntered.countDown();
                awaitGateIgnoringInterrupt(releaseAFinalizer);
            } else {
                bFinalizerEntered.countDown();
                awaitGateIgnoringInterrupt(releaseBFinalizer);
            }
        });

        ExecutorService requests = Executors.newFixedThreadPool(2);
        try {
            ServerCallContext context = liveEnabledContext("1.0");
            Future<?> aRequest = requests.submit(() -> {
                if (streaming) {
                    requestHandler.onMessageSendStream(ordinaryParams(active, "finalizer-a"), context);
                } else {
                    requestHandler.onMessageSend(ordinaryParams(active, "finalizer-a"), context);
                }
            });
            assertTrue(aWorkerStarted.await(3, TimeUnit.SECONDS));
            assertTrue(aFinalizerEntered.await(3, TimeUnit.SECONDS), "A is paused in its own finalizer");
            ExecutionClaimAuthority authority = store;
            ExecutionClaim aClaim = authority.currentExecutionClaim(taskId);
            assertNotNull(aClaim);
            assertEquals(ExecutionClaim.Mode.ORDINARY, aClaim.mode());

            releaseAWorker.countDown();
            awaitNoExecutionClaim(taskId);
            Future<?> bRequest = requests.submit(() -> {
                if (streaming) {
                    requestHandler.onMessageSendStream(ordinaryParams(active, "finalizer-b"), context);
                } else {
                    requestHandler.onMessageSend(ordinaryParams(active, "finalizer-b"), context);
                }
            });
            assertTrue(bWorkerStarted.await(3, TimeUnit.SECONDS));
            assertTrue(bFinalizerEntered.await(3, TimeUnit.SECONDS), "B installs tracking before its finalizer pauses");
            ExecutionClaim bClaim = authority.currentExecutionClaim(taskId);
            assertNotNull(bClaim);
            assertFalse(aClaim.equals(bClaim));
            Message bRegistration = Message.builder().messageId("finalizer-b-registration")
                    .role(Message.Role.ROLE_USER).taskId(taskId).contextId(active.contextId())
                    .parts(new TextPart("B opening input" )).build();
            mainEventBusProcessor.registerInitialMessage(taskId, bRegistration);

            releaseAFinalizer.countDown();
            aRequest.get(3, TimeUnit.SECONDS);
            DefaultRequestHandler handler = (DefaultRequestHandler) requestHandler;
            assertTrue(handler.isAgentExecutionTracked(taskId), "A must not remove B's tracking entry");
            assertEquals(bClaim, authority.currentExecutionClaim(taskId), "A must not release B's exact claim");
            assertSame(bRegistration, observedRegistrations.get(taskId), "A must not delete B's registration");

            requestHandler.onCancelTask(new CancelTaskParams(taskId), NULL_CONTEXT);
            assertTrue(cancelReachedExecutor.await(3, TimeUnit.SECONDS), "cancellation reaches the active B worker");
            assertTrue(handler.isAgentExecutionTracked(taskId), "cancellation notification does not settle B's worker");
            assertEquals(bClaim, authority.currentExecutionClaim(taskId), "B retains its claim until its worker exits");

            releaseBWorker.countDown();
            awaitNoExecutionClaim(taskId);
            releaseBFinalizer.countDown();
            bRequest.get(3, TimeUnit.SECONDS);
        } finally {
            releaseAWorker.countDown();
            releaseBWorker.countDown();
            releaseAFinalizer.countDown();
            releaseBFinalizer.countDown();
            requests.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedClaimedUnaryOrStreamingSetupDetachesChildBeforeReacquisition(boolean streaming) throws Exception {
        ChildCountAtClaimReleaseStore store = new ChildCountAtClaimReleaseStore();
        useStore(store);
        Task active = Task.builder().id("failed-claimed-setup-" + streaming)
                .contextId("failed-claimed-setup-context-" + streaming)
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
        store.save(active, false);
        EventQueue survivingObserver = queueManager.createOrTap(active.id());
        assertEquals(1, queueManager.getActiveChildQueueCount(active.id()));
        store.observeChildCountAtRelease(() -> queueManager.getActiveChildQueueCount(active.id()));

        RejectedExecutionException expectedFailure = new RejectedExecutionException("submission rejected");
        ((DefaultRequestHandler) requestHandler).closePublicationReconciler();
        requestHandler = DefaultRequestHandler.builder().agentExecutor(executor).taskStore(store)
                .queueManager(queueManager).pushConfigStore(pushConfigStore).mainEventBusProcessor(mainEventBusProcessor)
                .executor(command -> { throw expectedFailure; }).eventConsumerExecutor(internalExecutor)
                .authorizationRequired(false).build();

        ServerCallContext context = liveEnabledContext("1.0");
        RuntimeException failure = assertThrows(RejectedExecutionException.class, () -> {
            if (streaming) {
                requestHandler.onMessageSendStream(ordinaryParams(active, "failed-stream-setup"), context);
            } else {
                requestHandler.onMessageSend(ordinaryParams(active, "failed-unary-setup"), context);
            }
        });
        assertSame(expectedFailure, failure, "setup failure must preserve the executor's original error");
        assertEquals(1, store.childCountAtFirstRelease(),
                "the failed request's exact child is detached when the claim is released");
        assertNull(store.currentExecutionClaim(active.id()), "a worker that never started releases its exact claim");
        assertFalse(survivingObserver.isClosed());
        assertEquals(1, queueManager.getActiveChildQueueCount(active.id()),
                "the failed request's child must be detached before another request can reacquire the claim");

        ((DefaultRequestHandler) requestHandler).closePublicationReconciler();
        requestHandler = DefaultRequestHandler.builder().agentExecutor(executor).taskStore(store)
                .queueManager(queueManager).pushConfigStore(pushConfigStore).mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor).eventConsumerExecutor(internalExecutor)
                .authorizationRequired(false).build();
        agentExecutorExecute = (requestContext, emitter) -> {
            emitter.addArtifact(List.of(new TextPart("only-surviving-observer")));
            emitter.complete();
        };

        requestHandler.onMessageSend(ordinaryParams(active, "after-failed-setup"), context);
        awaitNoExecutionClaim(active.id());

        boolean receivedRetryArtifact = false;
        boolean receivedRetryCompletion = false;
        for (int i = 0; i < 8 && !receivedRetryCompletion; i++) {
            EventQueueItem item = survivingObserver.dequeueEventItem(5_000);
            assertNotNull(item, "the surviving observer receives the retry publication");
            Event event = item.getEvent();
            if (event instanceof TaskArtifactUpdateEvent) {
                receivedRetryArtifact = true;
            } else if (event instanceof TaskStatusUpdateEvent statusUpdate
                    && statusUpdate.status().state() == TaskState.TASK_STATE_COMPLETED) {
                receivedRetryCompletion = true;
            }
        }
        assertTrue(receivedRetryArtifact, "the surviving observer receives the retry's artifact publication");
        assertTrue(receivedRetryCompletion, "the surviving observer receives the retry's completion publication");
        assertFalse(survivingObserver.isClosed());
        assertEquals(1, queueManager.getActiveChildQueueCount(active.id()),
                "only the explicitly retained observer remains attached after retry completion");
        survivingObserver.close(true);
    }

    private static final class ChildCountAtClaimReleaseStore extends InMemoryTaskStore {
        private final AtomicInteger childCountAtFirstRelease = new AtomicInteger(-1);
        private volatile java.util.function.IntSupplier childCount = () -> -1;

        private ChildCountAtClaimReleaseStore() {
            super(true);
        }

        private void observeChildCountAtRelease(java.util.function.IntSupplier childCount) {
            this.childCount = childCount;
        }

        private int childCountAtFirstRelease() {
            return childCountAtFirstRelease.get();
        }

        @Override
        public boolean compareAndReleaseExecutionClaim(ExecutionClaim claim) {
            childCountAtFirstRelease.compareAndSet(-1, childCount.getAsInt());
            return super.compareAndReleaseExecutionClaim(claim);
        }
    }

    private static MessageSendParams ordinaryParams(Task task, String messageId) {
        Message message = Message.builder().messageId(messageId).role(Message.Role.ROLE_USER)
                .taskId(task.id()).contextId(task.contextId()).parts(new TextPart("ordinary input")).build();
        return MessageSendParams.builder().message(message).configuration(DEFAULT_CONFIG).build();
    }

    private static MessageSendParams ordinaryParamsWithHook(Task task, String messageId) {
        Message message = Message.builder().messageId(messageId).role(Message.Role.ROLE_USER)
                .taskId(task.id()).contextId(task.contextId()).parts(new TextPart("ordinary input")).build();
        return MessageSendParams.builder().message(message)
                .configuration(MessageSendConfiguration.builder()
                        .taskPushNotificationConfig(TaskPushNotificationConfig.builder()
                                .url("https://example.com/push").build())
                        .build())
                .build();
    }

    @ParameterizedTest(name = "streaming={0}, role={1}, existing={2}")
    @CsvSource({
            "false, ROLE_AGENT, false", "true, ROLE_AGENT, false",
            "false, ROLE_UNSPECIFIED, false", "true, ROLE_UNSPECIFIED, false",
            "false, ROLE_AGENT, true", "true, ROLE_AGENT, true",
            "false, ROLE_UNSPECIFIED, true", "true, ROLE_UNSPECIFIED, true"
    })
    void rejectsInvalidClientRoleBeforeExecutingOrUpdatingHistory(
            boolean streaming, Message.Role role, boolean existing) {
        AtomicBoolean executed = new AtomicBoolean();
        agentExecutorExecute = (context, emitter) -> {
            executed.set(true);
            emitter.complete();
        };
        Task stored = Task.builder()
                .id("role-task")
                .contextId("role-context")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED))
                .history(List.of())
                .build();
        if (existing) {
            taskStore.save(stored, false);
        }
        Message.Builder message = Message.builder()
                .messageId("role-probe")
                .role(role)
                .parts(new TextPart("caller text"));
        if (existing) {
            message.taskId(stored.id()).contextId(stored.contextId());
        }
        MessageSendParams params = MessageSendParams.builder().message(message.build()).build();
        ServerCallContext context = contextWithEffectiveCard(true);

        assertThrows(InvalidParamsError.class, () -> {
            if (streaming) {
                requestHandler.onMessageSendStream(params, context);
            } else {
                requestHandler.onMessageSend(params, context);
            }
        });
        assertFalse(executed.get(), "invalid requests must not invoke the agent");
        if (existing) {
            assertEquals(stored, taskStore.get(stored.id()));
        }
    }

    private static final MessageSendConfiguration DEFAULT_CONFIG = MessageSendConfiguration.builder()
        .returnImmediately(true)
        .acceptedOutputModes(List.of())
        .build();

    private static final ServerCallContext NULL_CONTEXT = null;

    private static final Message MESSAGE = Message.builder()
        .messageId("111")
        .role(Message.Role.ROLE_USER)
        .parts(new TextPart("test message"))
        .build();

    // Test infrastructure components
    protected AgentExecutor executor;
    protected TaskStore taskStore;
    protected PushNotificationConfigStore pushConfigStore;
    protected RequestHandler requestHandler;
    protected InMemoryQueueManager queueManager;
    protected MainEventBus mainEventBus;
    protected MainEventBusProcessor mainEventBusProcessor;
    protected AgentExecutorMethod agentExecutorExecute;
    protected AgentExecutorMethod agentExecutorCancel;

    protected final Executor internalExecutor = Executors.newCachedThreadPool();

    @Test
    public void executorSubmissionPreservesLegacyDispatchAndRequiresLiveOptIn() throws Exception {
        AtomicInteger legacyCalls = new AtomicInteger();
        AtomicInteger liveCalls = new AtomicInteger();
        AgentExecutor legacy = (context, emitter) -> legacyCalls.incrementAndGet();
        LiveAgentExecutor optedIn = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                legacyCalls.incrementAndGet();
            }

            @Override
            public void executeLive(RequestContext context, AgentEmitter emitter, LiveInputSession session) {
                liveCalls.incrementAndGet();
            }
        };
        RequestContext context = new RequestContext.Builder().setTaskId("dispatch-task")
                .setContextId("dispatch-context").build();
        AgentEmitter emitter = mock(AgentEmitter.class);
        LiveInputSession session = mock(LiveInputSession.class);

        DefaultRequestHandler.invokeExecutor(legacy, context, emitter, null);
        DefaultRequestHandler.invokeExecutor(optedIn, context, emitter, null);
        DefaultRequestHandler.invokeExecutor(optedIn, context, emitter, session);

        assertEquals(2, legacyCalls.get());
        assertEquals(1, liveCalls.get());
        assertThrows(IllegalStateException.class,
                () -> DefaultRequestHandler.invokeExecutor(legacy, context, emitter, session));
    }

    @Test
    public void internalLeasedSubmissionUsesTheExactExecutorContextAndMailbox() throws Exception {
        useStore(new InMemoryTaskStore(true));
        AtomicInteger ordinaryDispatches = new AtomicInteger();
        agentExecutorExecute = (context, emitter) -> ordinaryDispatches.incrementAndGet();
        CountDownLatch liveExecution = new CountDownLatch(1);
        CountDownLatch submissionDone = new CountDownLatch(1);
        String taskId = "leased-submission-task";
        String contextId = "leased-submission-context";
        AtomicReference<RequestContext> executedContext = new AtomicReference<>();
        AtomicReference<LiveInputSession> executedSession = new AtomicReference<>();
        LiveAgentExecutor leasedExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext requestContext, AgentEmitter emitter) {
                ordinaryDispatches.incrementAndGet();
            }

            @Override
            public void executeLive(RequestContext requestContext, AgentEmitter emitter, LiveInputSession session) {
                executedContext.set(requestContext);
                executedSession.set(session);
                session.readiness().toCompletableFuture().cancel(false);
                session.markReady();
                session.stopAccepting();
                assertTrue(session.read().toCompletableFuture().join().isEmpty());
                liveExecution.countDown();
            }
        };
        RequestContext baseContext = new RequestContext.Builder().setTaskId(taskId).setContextId(contextId).build();
        DefaultRequestHandler handler = (DefaultRequestHandler) requestHandler;
        LiveExecutorRegistry.Lease lease = handler.reserveLiveExecutor(taskId, leasedExecutor, baseContext);
        Message openingMessage = Message.builder().messageId("opening").role(Message.Role.ROLE_USER)
                .parts(new TextPart("opening"))
                .build();
        PendingTaskInput pending = new PendingTaskInput(openingMessage, List.of(), null, Map.of(),
                new PendingTaskInput.Admission(taskId, contextId, null, true, false));
        LiveExecutorRegistry.InputReservation opening = handler.tryReserveOpeningLiveInput(lease, pending,
                "leased-opening");
        assertNotNull(opening);
        assertTrue(opening.commit(new LiveInput.BatchRange(1, 1)));
        RequestContext exactContext = lease.openingContext();
        LiveInputSession exactSession = lease.session();

        handler.registerAndExecuteLeasedAgentAsync(lease, queueManager.createOrTap(taskId), ignored ->
                submissionDone.countDown());

        assertTrue(liveExecution.await(2, TimeUnit.SECONDS));
        assertTrue(submissionDone.await(2, TimeUnit.SECONDS));
        assertSame(exactContext, executedContext.get());
        assertSame(exactSession, executedSession.get());
        assertSame(leasedExecutor, lease.executor());
        assertEquals("leased-opening", executedContext.get().getOpeningLiveInput().commandId());
        assertEquals(0, ordinaryDispatches.get(), "leased submission must not re-resolve the default executor");
        assertThrows(IllegalStateException.class,
                () -> handler.registerAndExecuteLeasedAgentAsync(lease, queueManager.createOrTap(taskId), ignored -> { }));
        LiveAgentExecutor replacement = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext requestContext, AgentEmitter emitter) {
                ordinaryDispatches.incrementAndGet();
            }

            @Override
            public void executeLive(RequestContext requestContext, AgentEmitter emitter, LiveInputSession session) {
                liveExecution.countDown();
            }
        };
        assertSame(replacement, handler.reserveLiveExecutor(taskId, replacement, baseContext).executor());
        handler.closePublicationReconciler();
    }

    @Test
    public void cancelingLiveTrackingSignalsCancellationButWaitsForWorkerExit() throws Exception {
        useStore(new InMemoryTaskStore(true));
        String taskId = "leased-cancel-waits-for-worker";
        String contextId = taskId + "-context";
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch allowWorkerExit = new CountDownLatch(1);
        CountDownLatch submissionDone = new CountDownLatch(1);
        DefaultRequestHandler handler = (DefaultRequestHandler) requestHandler;
        LiveAgentExecutor liveExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                fail("the legacy executor must not run for a live lease");
            }

            @Override
            public void executeLive(RequestContext context, AgentEmitter emitter, LiveInputSession session) {
                session.markReady();
                workerStarted.countDown();
                awaitGateIgnoringInterrupt(allowWorkerExit);
            }
        };
        RequestContext context = new RequestContext.Builder().setTaskId(taskId).setContextId(contextId).build();
        LiveExecutorRegistry.Lease lease = reserveLiveLease(handler, taskId, contextId, liveExecutor, context);

        try {
            handler.registerAndExecuteLeasedAgentAsync(lease, queueManager.createOrTap(taskId), ignored ->
                    submissionDone.countDown());
            assertTrue(workerStarted.await(2, TimeUnit.SECONDS));

            handler.cancelRunningAgent(taskId);

            assertFalse(submissionDone.await(100, TimeUnit.MILLISECONDS),
                    "cancellation signaling must not complete worker tracking or callbacks");
            assertTrue(handler.isAgentExecutionTracked(taskId));
            assertThrows(IllegalStateException.class,
                    () -> handler.reserveLiveExecutor(taskId, noOpLiveExecutor(), context));

            allowWorkerExit.countDown();
            assertTrue(submissionDone.await(2, TimeUnit.SECONDS));
            assertFalse(handler.isAgentExecutionTracked(taskId));
            LiveAgentExecutor replacement = noOpLiveExecutor();
            assertSame(replacement, handler.reserveLiveExecutor(taskId, replacement, context).executor());
        } finally {
            allowWorkerExit.countDown();
            handler.closePublicationReconciler();
        }
    }

    @Test
    public void terminalRemovalClosesMailboxAndRetainsStartedWorkersLeaseUntilExit() throws Exception {
        useStore(new InMemoryTaskStore(true));
        String taskId = "terminal-retains-started-lease";
        String contextId = taskId + "-context";
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch allowWorkerExit = new CountDownLatch(1);
        CountDownLatch submissionDone = new CountDownLatch(1);
        DefaultRequestHandler handler = (DefaultRequestHandler) requestHandler;
        LiveAgentExecutor liveExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                fail("the legacy executor must not run for a live lease");
            }

            @Override
            public void executeLive(RequestContext context, AgentEmitter emitter, LiveInputSession session) {
                session.markReady();
                workerStarted.countDown();
                awaitGateIgnoringInterrupt(allowWorkerExit);
            }
        };
        RequestContext context = new RequestContext.Builder().setTaskId(taskId).setContextId(contextId).build();
        LiveExecutorRegistry.Lease lease = reserveLiveLease(handler, taskId, contextId, liveExecutor, context);

        try {
            handler.registerAndExecuteLeasedAgentAsync(lease, queueManager.createOrTap(taskId), ignored ->
                    submissionDone.countDown());
            assertTrue(workerStarted.await(2, TimeUnit.SECONDS));
            CompletableFuture<Optional<LiveInput>> closedRead = lease.session().read().toCompletableFuture();

            handler.removeTerminalLiveExecutor(lease);

            assertFalse(lease.session().isAccepting());
            assertTrue(closedRead.get(2, TimeUnit.SECONDS).isEmpty());
            assertThrows(IllegalStateException.class,
                    () -> handler.reserveLiveExecutor(taskId, noOpLiveExecutor(), context));
            assertFalse(submissionDone.await(100, TimeUnit.MILLISECONDS));

            allowWorkerExit.countDown();
            assertTrue(submissionDone.await(2, TimeUnit.SECONDS));
            LiveAgentExecutor replacement = noOpLiveExecutor();
            assertSame(replacement, handler.reserveLiveExecutor(taskId, replacement, context).executor());
        } finally {
            allowWorkerExit.countDown();
            handler.closePublicationReconciler();
        }
    }

    @Test
    public void staleSubmissionCannotReplaceTrackingForReplacementLease() throws Exception {
        useStore(new InMemoryTaskStore(true));
        String taskId = "stale-live-tracking";
        String contextId = taskId + "-context";
        CountDownLatch staleWrapperEntered = new CountDownLatch(1);
        CountDownLatch allowStalePublication = new CountDownLatch(1);
        CountDownLatch replacementStarted = new CountDownLatch(1);
        CountDownLatch allowReplacementExit = new CountDownLatch(1);
        CountDownLatch staleDone = new CountDownLatch(1);
        CountDownLatch replacementDone = new CountDownLatch(1);
        AtomicInteger staleExecutions = new AtomicInteger();
        DefaultRequestHandler handler = (DefaultRequestHandler) requestHandler;
        ServerCallContext staleCallContext = contextWithEffectiveCard(true);
        staleCallContext.getState().put(ServerCallContext.EXECUTION_WRAPPER_KEY,
                (java.util.function.UnaryOperator<Runnable>) runnable -> {
                    staleWrapperEntered.countDown();
                    awaitGate(allowStalePublication);
                    return runnable;
                });
        RequestContext staleContext = new RequestContext.Builder().setTaskId(taskId).setContextId(contextId)
                .setServerCallContext(staleCallContext).build();
        RequestContext replacementContext = new RequestContext.Builder().setTaskId(taskId).setContextId(contextId).build();
        LiveAgentExecutor staleExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                fail("the legacy executor must not run for a live lease");
            }

            @Override
            public void executeLive(RequestContext context, AgentEmitter emitter, LiveInputSession session) {
                staleExecutions.incrementAndGet();
            }
        };
        LiveAgentExecutor replacementExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                fail("the legacy executor must not run for a live lease");
            }

            @Override
            public void executeLive(RequestContext context, AgentEmitter emitter, LiveInputSession session) {
                replacementStarted.countDown();
                awaitGateIgnoringInterrupt(allowReplacementExit);
            }
        };
        LiveExecutorRegistry.Lease staleLease = reserveLiveLease(handler, taskId, contextId, staleExecutor, staleContext);
        ExecutorService submitter = Executors.newSingleThreadExecutor();

        try {
            Future<?> staleSubmission = submitter.submit(() -> handler.registerAndExecuteLeasedAgentAsync(staleLease,
                    queueManager.createOrTap(taskId), ignored -> staleDone.countDown()));
            assertTrue(staleWrapperEntered.await(2, TimeUnit.SECONDS));

            handler.removeTerminalLiveExecutor(staleLease);
            LiveExecutorRegistry.Lease replacementLease = reserveLiveLease(handler, taskId, contextId,
                    replacementExecutor, replacementContext);
            handler.registerAndExecuteLeasedAgentAsync(replacementLease, queueManager.createOrTap(taskId), ignored ->
                    replacementDone.countDown());
            assertTrue(replacementStarted.await(2, TimeUnit.SECONDS));
            assertTrue(handler.isAgentExecutionTracked(taskId));

            allowStalePublication.countDown();
            staleSubmission.get(2, TimeUnit.SECONDS);
            assertTrue(staleDone.await(2, TimeUnit.SECONDS));
            assertEquals(0, staleExecutions.get());
            assertTrue(handler.isAgentExecutionTracked(taskId),
                    "stale completion must not remove the replacement tracking entry");

            allowReplacementExit.countDown();
            assertTrue(replacementDone.await(2, TimeUnit.SECONDS));
            assertFalse(handler.isAgentExecutionTracked(taskId));
        } finally {
            allowStalePublication.countDown();
            allowReplacementExit.countDown();
            submitter.shutdownNow();
            handler.closePublicationReconciler();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void shutdownOrTerminalRemovalBeforeWorkerStartSkipsTheLeasedExecutor(boolean terminalRemoval)
            throws Exception {
        useStore(new InMemoryTaskStore(true));
        String taskId = terminalRemoval ? "terminal-before-start" : "shutdown-before-start";
        String contextId = taskId + "-context";
        CountDownLatch wrapperEntered = new CountDownLatch(1);
        CountDownLatch allowWorkerStart = new CountDownLatch(1);
        CountDownLatch submissionDone = new CountDownLatch(1);
        AtomicInteger liveInvocations = new AtomicInteger();
        DefaultRequestHandler handler = (DefaultRequestHandler) requestHandler;
        ServerCallContext callContext = contextWithEffectiveCard(true);
        callContext.getState().put(ServerCallContext.EXECUTION_WRAPPER_KEY,
                (java.util.function.UnaryOperator<Runnable>) runnable -> () -> {
                    wrapperEntered.countDown();
                    awaitGate(allowWorkerStart);
                    runnable.run();
                });
        RequestContext baseContext = new RequestContext.Builder().setTaskId(taskId).setContextId(contextId)
                .setServerCallContext(callContext).build();
        LiveAgentExecutor liveExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                fail("the legacy executor must not run for a leased submission");
            }

            @Override
            public void executeLive(RequestContext context, AgentEmitter emitter, LiveInputSession session) {
                liveInvocations.incrementAndGet();
            }
        };
        LiveExecutorRegistry.Lease lease = reserveLiveLease(handler, taskId, contextId, liveExecutor, baseContext);

        try {
            handler.registerAndExecuteLeasedAgentAsync(lease, queueManager.createOrTap(taskId), ignored ->
                    submissionDone.countDown());
            assertTrue(wrapperEntered.await(2, TimeUnit.SECONDS));
            if (terminalRemoval) {
                handler.removeTerminalLiveExecutor(lease);
            } else {
                handler.closePublicationReconciler();
            }
            allowWorkerStart.countDown();

            assertTrue(submissionDone.await(2, TimeUnit.SECONDS));
            assertEquals(0, liveInvocations.get());
            assertFalse(handler.isAgentExecutionTracked(taskId));
        } finally {
            allowWorkerStart.countDown();
            handler.closePublicationReconciler();
        }
    }

    @Test
    public void asynchronousWrapperFailureRemovesExactLiveTrackingEntry() throws Exception {
        useStore(new InMemoryTaskStore(true));
        String taskId = "leased-async-wrapper-failure";
        String contextId = taskId + "-context";
        CountDownLatch submissionDone = new CountDownLatch(1);
        AtomicBoolean trackingVisibleInsideWrapper = new AtomicBoolean();
        DefaultRequestHandler handler = (DefaultRequestHandler) requestHandler;
        ServerCallContext callContext = contextWithEffectiveCard(true);
        callContext.getState().put(ServerCallContext.EXECUTION_WRAPPER_KEY,
                (java.util.function.UnaryOperator<Runnable>) ignored -> () -> {
                    trackingVisibleInsideWrapper.set(handler.isAgentExecutionTracked(taskId));
                    throw new RejectedExecutionException("async wrapper probe");
                });
        RequestContext baseContext = new RequestContext.Builder().setTaskId(taskId).setContextId(contextId)
                .setServerCallContext(callContext).build();
        LiveExecutorRegistry.Lease lease = reserveLiveLease(handler, taskId, contextId, noOpLiveExecutor(), baseContext);

        handler.registerAndExecuteLeasedAgentAsync(lease, queueManager.createOrTap(taskId), ignored ->
                submissionDone.countDown());

        assertTrue(submissionDone.await(2, TimeUnit.SECONDS));
        assertTrue(trackingVisibleInsideWrapper.get(), "the tracking entry exists before asynchronous work starts");
        assertFalse(handler.isAgentExecutionTracked(taskId), "completion removes its exact tracking entry");
        LiveExecutorRegistry.Lease replacement = handler.reserveLiveExecutor(taskId, noOpLiveExecutor(), baseContext);
        assertEquals(taskId, replacement.taskId());
        handler.closePublicationReconciler();
    }

    @Test
    public void synchronousWrapperFailureReleasesTheExactLiveLease() {
        useStore(new InMemoryTaskStore(true));
        String taskId = "leased-sync-wrapper-failure";
        String contextId = taskId + "-context";
        DefaultRequestHandler handler = (DefaultRequestHandler) requestHandler;
        ServerCallContext callContext = contextWithEffectiveCard(true);
        callContext.getState().put(ServerCallContext.EXECUTION_WRAPPER_KEY,
                (java.util.function.UnaryOperator<Runnable>) ignored -> {
                    throw new RejectedExecutionException("sync wrapper probe");
                });
        RequestContext baseContext = new RequestContext.Builder().setTaskId(taskId).setContextId(contextId)
                .setServerCallContext(callContext).build();
        LiveExecutorRegistry.Lease lease = reserveLiveLease(handler, taskId, contextId, noOpLiveExecutor(), baseContext);

        assertThrows(RejectedExecutionException.class, () -> handler.registerAndExecuteLeasedAgentAsync(lease,
                queueManager.createOrTap(taskId), ignored -> { }));

        assertFalse(handler.isAgentExecutionTracked(taskId));
        LiveExecutorRegistry.Lease replacement = handler.reserveLiveExecutor(taskId, noOpLiveExecutor(), baseContext);
        assertEquals(taskId, replacement.taskId());
        handler.closePublicationReconciler();
    }

    private static LiveExecutorRegistry.Lease reserveLiveLease(DefaultRequestHandler handler, String taskId,
            String contextId, LiveAgentExecutor executor, RequestContext context) {
        LiveExecutorRegistry.Lease lease = handler.reserveLiveExecutor(taskId, executor, context);
        Message opening = Message.builder().messageId(taskId + "-opening").role(Message.Role.ROLE_USER)
                .parts(new TextPart("opening"))
                .build();
        PendingTaskInput pending = new PendingTaskInput(opening, List.of(), null, Map.of(),
                new PendingTaskInput.Admission(taskId, contextId, context.getTenant(), true, false));
        LiveExecutorRegistry.InputReservation reservation = handler.tryReserveOpeningLiveInput(lease, pending,
                taskId + "-opening-command");
        assertNotNull(reservation);
        assertTrue(reservation.commit(new LiveInput.BatchRange(1, 1)));
        return lease;
    }

    private static LiveAgentExecutor noOpLiveExecutor() {
        return new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                fail("the legacy executor must not be used by a live lease");
            }

            @Override
            public void executeLive(RequestContext context, AgentEmitter emitter, LiveInputSession session) {
                session.markReady();
            }
        };
    }

    private static void awaitGate(CountDownLatch gate) {
        try {
            if (!gate.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("worker-start barrier timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("worker-start barrier interrupted", e);
        }
    }

    private static void awaitGateIgnoringInterrupt(CountDownLatch gate) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    if (!gate.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("worker-exit barrier timed out");
                    }
                    return;
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    public void authorizeTaskAccessRejectsWhitespaceOnlyTaskId() {
        assertThrows(InvalidParamsError.class,
                () -> requestHandler.authorizeTaskAccess(" ", NULL_CONTEXT, TaskOperation.SUBSCRIBE_TO_TASK));
    }

    @BeforeEach
    public void init() {
        // Create test AgentExecutor with mocked execute/cancel methods
        executor = new AgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter agentEmitter) throws A2AError {
                if (agentExecutorExecute != null) {
                    agentExecutorExecute.invoke(context, agentEmitter);
                }
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter agentEmitter) throws A2AError {
                if (agentExecutorCancel != null) {
                    agentExecutorCancel.invoke(context, agentEmitter);
                }
            }
        };

        // Set up infrastructure
        InMemoryTaskStore inMemoryTaskStore = new InMemoryTaskStore();
        taskStore = inMemoryTaskStore;

        pushConfigStore = new InMemoryPushNotificationConfigStore();

        // Create MainEventBus and MainEventBusProcessor
        mainEventBus = new MainEventBus();
        queueManager = new InMemoryQueueManager(inMemoryTaskStore, mainEventBus);
        mainEventBusProcessor = new MainEventBusProcessor(mainEventBus, taskStore, PushNotificationSender.NOOP, queueManager);
        EventQueueUtil.start(mainEventBusProcessor);

        // Create DefaultRequestHandler
        requestHandler = DefaultRequestHandler.builder()
                .agentExecutor(executor)
                .taskStore(taskStore)
                .queueManager(queueManager)
                .pushConfigStore(pushConfigStore)
                .pushNotificationsEnabled(true)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor)
                .eventConsumerExecutor(internalExecutor)
                .authorizationRequired(false)
                .build();
    }

    private void useStore(InMemoryTaskStore store) {
        if (requestHandler != null) {
            ((DefaultRequestHandler) requestHandler).closePublicationReconciler();
        }
        if (mainEventBusProcessor != null) {
            EventQueueUtil.stop(mainEventBusProcessor);
        }
        taskStore = store;
        mainEventBus = new MainEventBus();
        queueManager = new InMemoryQueueManager(store, mainEventBus);
        mainEventBusProcessor = new MainEventBusProcessor(mainEventBus, store, PushNotificationSender.NOOP,
                queueManager);
        EventQueueUtil.start(mainEventBusProcessor);
        requestHandler = DefaultRequestHandler.builder()
                .agentExecutor(executor)
                .taskStore(taskStore)
                .queueManager(queueManager)
                .pushConfigStore(pushConfigStore)
                .pushNotificationsEnabled(true)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor)
                .eventConsumerExecutor(internalExecutor)
                .authorizationRequired(false)
                .build();
    }

    @AfterEach
    public void cleanup() {
        agentExecutorExecute = null;
        agentExecutorCancel = null;

        if (requestHandler != null) {
            ((DefaultRequestHandler) requestHandler).closePublicationReconciler();
        }

        // Stop MainEventBusProcessor background thread
        if (mainEventBusProcessor != null) {
            EventQueueUtil.stop(mainEventBusProcessor);
        }
    }

    /**
     * The handler can return the AUTH_REQUIRED task before the event bus has distributed the
     * AUTH_REQUIRED status to the child queues, so a queue tapped in that window would receive it.
     * Returns a latch that counts down once that status has been distributed.
     */
    private CountDownLatch watchAuthRequiredDistribution() {
        CountDownLatch authDistributed = new CountDownLatch(1);
        mainEventBusProcessor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String taskId, Event event) {
                if (event instanceof TaskStatusUpdateEvent statusUpdate
                        && statusUpdate.status().state() == TaskState.TASK_STATE_AUTH_REQUIRED) {
                    authDistributed.countDown();
                }
            }

            @Override
            public void onTaskFinalized(String taskId) {
            }
        });
        return authDistributed;
    }

    /**
     * Functional interface for test agent executor methods.
     */
    protected interface AgentExecutorMethod {
        void invoke(RequestContext context, AgentEmitter agentEmitter) throws A2AError;
    }

    @Test
    void testInitConfigReadsBlockingTimeouts() {
        A2AConfigProvider configProvider = mock(A2AConfigProvider.class);
        when(configProvider.getValue("a2a.blocking.agent.timeout.seconds")).thenReturn("30");
        when(configProvider.getValue("a2a.blocking.consumption.timeout.seconds")).thenReturn("5");
        when(configProvider.getValue("a2a.blocking.reconciliation.timeout.seconds")).thenReturn("7");
        when(configProvider.getValue("a2a.task-proposal.admission-timeout.millis")).thenReturn("5000");
        when(configProvider.getValue("a2a.task-proposal.result-observation-timeout.millis")).thenReturn("30000");

        DefaultRequestHandler handler = new DefaultRequestHandler();
        handler.configProvider = configProvider;
        handler.initConfig();

        assertEquals(30, handler.agentCompletionTimeoutSeconds);
        assertEquals(5, handler.consumptionCompletionTimeoutSeconds);
        assertEquals(7, handler.reconciliationTimeoutSeconds);
        assertEquals(5000, handler.proposalAdmissionTimeoutMillis);
        assertEquals(30000, handler.proposalResultObservationTimeoutMillis);
    }

    @Test
    void testInitConfigRejectsNonPositiveProposalDeadlines() {
        A2AConfigProvider configProvider = mock(A2AConfigProvider.class);
        when(configProvider.getValue("a2a.blocking.agent.timeout.seconds")).thenReturn("30");
        when(configProvider.getValue("a2a.blocking.consumption.timeout.seconds")).thenReturn("5");
        when(configProvider.getValue("a2a.blocking.reconciliation.timeout.seconds")).thenReturn("1");
        when(configProvider.getValue("a2a.task-proposal.admission-timeout.millis")).thenReturn("0");
        when(configProvider.getValue("a2a.task-proposal.result-observation-timeout.millis")).thenReturn("30000");
        DefaultRequestHandler handler = new DefaultRequestHandler();
        handler.configProvider = configProvider;

        assertThrows(IllegalArgumentException.class, handler::initConfig);
    }

    @Test
    void testBuilderUsesDocumentedBlockingTimeoutDefaults() {
        DefaultRequestHandler handler = (DefaultRequestHandler) requestHandler;

        assertEquals(30, handler.agentCompletionTimeoutSeconds);
        assertEquals(5, handler.consumptionCompletionTimeoutSeconds);
        assertEquals(1, handler.reconciliationTimeoutSeconds);
    }

    @ParameterizedTest
    @CsvSource({"41,8,3", "0,0,0"})
    void testBuilderOverridesBlockingTimeouts(int agentTimeout, int consumptionTimeout, int reconciliationTimeout) {
        DefaultRequestHandler handler = DefaultRequestHandler.builder()
                .agentExecutor(executor)
                .taskStore(taskStore)
                .queueManager(queueManager)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor)
                .eventConsumerExecutor(internalExecutor)
                .agentCompletionTimeoutSeconds(agentTimeout)
                .consumptionCompletionTimeoutSeconds(consumptionTimeout)
                .reconciliationTimeoutSeconds(reconciliationTimeout)
                .build();

        assertEquals(agentTimeout, handler.agentCompletionTimeoutSeconds);
        assertEquals(consumptionTimeout, handler.consumptionCompletionTimeoutSeconds);
        assertEquals(reconciliationTimeout, handler.reconciliationTimeoutSeconds);
    }

    @Test
    void testBuilderRejectsNegativeBlockingTimeouts() {
        DefaultRequestHandler.Builder builder = DefaultRequestHandler.builder();

        assertThrows(IllegalArgumentException.class, () -> builder.agentCompletionTimeoutSeconds(-1));
        assertThrows(IllegalArgumentException.class, () -> builder.consumptionCompletionTimeoutSeconds(-1));
        assertThrows(IllegalArgumentException.class, () -> builder.reconciliationTimeoutSeconds(-1));
    }

    @Test
    void testBuilderStartsManuallyConstructedMainEventBusProcessor() throws Exception {
        InMemoryTaskStore manualTaskStore = new InMemoryTaskStore();
        PushNotificationConfigStore manualPushConfigStore = new InMemoryPushNotificationConfigStore();
        MainEventBus manualMainEventBus = new MainEventBus();
        InMemoryQueueManager manualQueueManager = new InMemoryQueueManager(manualTaskStore, manualMainEventBus);
        MainEventBusProcessor manualProcessor = new MainEventBusProcessor(
            manualMainEventBus, manualTaskStore, PushNotificationSender.NOOP, manualQueueManager);

        try {
            AgentExecutor manualAgentExecutor = new AgentExecutor() {
                @Override
                public void execute(RequestContext context, AgentEmitter agentEmitter) {
                    agentEmitter.sendMessage("manual lifecycle response");
                }

                @Override
                public void cancel(RequestContext context, AgentEmitter agentEmitter) {
                    throw new AssertionError("Cancel should not be invoked");
                }
            };
            DefaultRequestHandler manualRequestHandler = DefaultRequestHandler.builder()
                    .agentExecutor(manualAgentExecutor)
                    .taskStore(manualTaskStore)
                    .queueManager(manualQueueManager)
                    .pushConfigStore(manualPushConfigStore)
                    .mainEventBusProcessor(manualProcessor)
                    .executor(internalExecutor)
                    .eventConsumerExecutor(internalExecutor)
                    .authorizationRequired(false)
                    .build();
            manualRequestHandler.agentCompletionTimeoutSeconds = 5;
            manualRequestHandler.consumptionCompletionTimeoutSeconds = 2;
            manualRequestHandler.reconciliationTimeoutSeconds = 1;

            EventKind eventKind = manualRequestHandler.onMessageSend(
                MessageSendParams.builder().message(MESSAGE).build(), NULL_CONTEXT);

            assertInstanceOf(Message.class, eventKind);
            assertEquals(Message.Role.ROLE_AGENT, ((Message) eventKind).role());
        } finally {
            EventQueueUtil.stop(manualProcessor);
        }
    }

    /**
     * Test 1: Non-streaming AUTH_REQUIRED returns immediately while agent continues.
     * Verifies:
     * - Task returned immediately with AUTH_REQUIRED state
     * - Agent still running in background (not blocked)
     * - TaskStore persisted AUTH_REQUIRED state
     * - Agent completes after release
     * - Final state persisted to TaskStore
     */
    @Test
    void testAuthRequired_NonStreaming_ReturnsImmediately() throws Exception {
        // Arrange: Set up agent that emits AUTH_REQUIRED then waits
        CountDownLatch authRequiredEmitted = new CountDownLatch(1);
        CountDownLatch continueAgent = new CountDownLatch(1);

        agentExecutorExecute = (context, emitter) -> {
            // Emit AUTH_REQUIRED - client should receive immediately
            emitter.requiresAuth(Message.builder()
                .role(Message.Role.ROLE_AGENT)
                .parts(new TextPart("Please authenticate with OAuth provider"))
                .build());
            authRequiredEmitted.countDown();

            // Agent continues processing (simulating waiting for out-of-band auth)
            try {
                continueAgent.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }

            // Complete after "auth received"
            emitter.complete();
        };

        // Create MessageSendParams
        MessageSendParams params = MessageSendParams.builder()
            .message(MESSAGE)
            .configuration(DEFAULT_CONFIG)
            .build();

        // Act: Send message (non-streaming)
        EventKind eventKind = requestHandler.onMessageSend(params, NULL_CONTEXT);

        // Assert: Task returned immediately with AUTH_REQUIRED state
        assertNotNull(eventKind, "Result should not be null");
        assertInstanceOf(Task.class, eventKind, "Result should be a Task");
        Task result = (Task) eventKind;

        assertEquals(TaskState.TASK_STATE_AUTH_REQUIRED, result.status().state(),
            "Task should be in AUTH_REQUIRED state");
        assertTrue(authRequiredEmitted.await(2, TimeUnit.SECONDS),
            "AUTH_REQUIRED should be emitted quickly");

        // Verify agent still running (continueAgent latch not counted down yet)
        assertFalse(continueAgent.await(100, TimeUnit.MILLISECONDS),
            "Agent should still be waiting (not completed yet)");

        // Verify TaskStore has AUTH_REQUIRED state
        Task storedTask = taskStore.get(result.id());
        assertNotNull(storedTask, "Task should be persisted in TaskStore");
        assertEquals(TaskState.TASK_STATE_AUTH_REQUIRED, storedTask.status().state(),
            "TaskStore should have AUTH_REQUIRED state");

        // Release agent to complete
        continueAgent.countDown();

        // Wait for completion and verify final state
        Thread.sleep(1000); // Allow time for completion to process through MainEventBus
        Task finalTask = taskStore.get(result.id());
        assertEquals(TaskState.TASK_STATE_COMPLETED, finalTask.status().state(),
            "TaskStore should have COMPLETED state after agent finishes");
    }

    /**
     * Test 2: Queue remains open after AUTH_REQUIRED for late events.
     * Verifies:
     * - Queue stays open after AUTH_REQUIRED response
     * - Can tap into queue after AUTH_REQUIRED
     * - Late artifacts arrive on tapped queue
     * - Completion event arrives on tapped queue
     */
    @Test
    void testAuthRequired_QueueRemainsOpen() throws Exception {
        // Arrange: Agent emits AUTH_REQUIRED then continues with late events
        CountDownLatch authEmitted = new CountDownLatch(1);
        CountDownLatch authDistributed = watchAuthRequiredDistribution();
        CountDownLatch continueAgent = new CountDownLatch(1);

        agentExecutorExecute = (context, emitter) -> {
            // Emit AUTH_REQUIRED
            emitter.requiresAuth(Message.builder()
                .role(Message.Role.ROLE_AGENT)
                .parts(new TextPart("Authenticate required"))
                .build());
            authEmitted.countDown();

            // Wait for test to tap queue
            try {
                continueAgent.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }

            // Emit late artifact after AUTH_REQUIRED
            emitter.addArtifact(List.of(new TextPart("Late artifact after auth")));
            emitter.complete();
        };

        // Create MessageSendParams
        MessageSendParams params = MessageSendParams.builder()
            .message(MESSAGE)
            .configuration(DEFAULT_CONFIG)
            .build();

        // Act: Send message, get AUTH_REQUIRED response
        EventKind eventKind = requestHandler.onMessageSend(params, NULL_CONTEXT);
        assertInstanceOf(Task.class, eventKind);
        Task task = (Task) eventKind;

        assertTrue(authEmitted.await(2, TimeUnit.SECONDS),
            "AUTH_REQUIRED should be emitted");
        assertTrue(authDistributed.await(5, TimeUnit.SECONDS),
            "AUTH_REQUIRED should be distributed before tapping");

        // Tap into the queue (simulates client resubscription after AUTH_REQUIRED)
        EventQueue tappedQueue = queueManager.tap(task.id());
        assertNotNull(tappedQueue, "Queue should remain open after AUTH_REQUIRED");

        // Release agent to continue and emit late events
        continueAgent.countDown();

        // Assert: Late events arrive on tapped queue

        // First event should be the late artifact
        EventQueueItem item = tappedQueue.dequeueEventItem(5000);
        assertNotNull(item, "Should receive late artifact event");
        Event event = item.getEvent();
        assertInstanceOf(TaskArtifactUpdateEvent.class, event,
            "First event should be TaskArtifactUpdateEvent");

        // Second event should be completion
        item = tappedQueue.dequeueEventItem(5000);
        assertNotNull(item, "Should receive completion event");
        event = item.getEvent();
        assertInstanceOf(TaskStatusUpdateEvent.class, event,
            "Second event should be TaskStatusUpdateEvent");
        assertEquals(TaskState.TASK_STATE_COMPLETED,
            ((TaskStatusUpdateEvent) event).status().state(),
            "Task should be completed");
    }

    /**
     * Test 3: TaskStore persistence through AUTH_REQUIRED lifecycle.
     * Verifies:
     * - AUTH_REQUIRED state persisted correctly
     * - State transitions persisted (AUTH_REQUIRED → WORKING → COMPLETED)
     * - TaskStore always reflects current state
     */
    @Test
    void testAuthRequired_TaskStorePersistence() throws Exception {
        // Arrange: Agent emits AUTH_REQUIRED, then WORKING, then COMPLETED
        CountDownLatch authEmitted = new CountDownLatch(1);
        CountDownLatch continueAgent = new CountDownLatch(1);

        agentExecutorExecute = (context, emitter) -> {
            // Emit AUTH_REQUIRED
            emitter.requiresAuth();
            authEmitted.countDown();

            // Wait for test to verify AUTH_REQUIRED persisted
            try {
                continueAgent.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }

            // Continue working (simulating auth received out-of-band)
            emitter.startWork();

            // Complete the task
            emitter.complete();
        };

        // Create MessageSendParams
        MessageSendParams params = MessageSendParams.builder()
            .message(MESSAGE)
            .configuration(DEFAULT_CONFIG)
            .build();

        // Act: Send message
        EventKind eventKind = requestHandler.onMessageSend(params, NULL_CONTEXT);
        assertInstanceOf(Task.class, eventKind);
        Task task = (Task) eventKind;

        assertTrue(authEmitted.await(2, TimeUnit.SECONDS),
            "AUTH_REQUIRED should be emitted");

        // Assert: Verify AUTH_REQUIRED state persisted
        Task storedTask1 = taskStore.get(task.id());
        assertNotNull(storedTask1, "Task should be in TaskStore");
        assertEquals(TaskState.TASK_STATE_AUTH_REQUIRED, storedTask1.status().state(),
            "TaskStore should have AUTH_REQUIRED state");

        // Release agent to continue
        continueAgent.countDown();

        // Wait for state transitions to process
        Thread.sleep(1000);

        // Verify WORKING state persisted
        Task storedTask2 = taskStore.get(task.id());
        // Note: WORKING might be skipped if processing is fast, so we accept either WORKING or COMPLETED
        TaskState state2 = storedTask2.status().state();
        assertTrue(state2 == TaskState.TASK_STATE_WORKING || state2 == TaskState.TASK_STATE_COMPLETED,
            "TaskStore should have WORKING or COMPLETED state");

        // Wait a bit more and verify final COMPLETED state
        Thread.sleep(500);
        Task storedTask3 = taskStore.get(task.id());
        assertEquals(TaskState.TASK_STATE_COMPLETED, storedTask3.status().state(),
            "TaskStore should have COMPLETED state after agent finishes");
    }

    /**
     * Test 4: Streaming with AUTH_REQUIRED continues in background.
     * Verifies:
     * - Client receives AUTH_REQUIRED in stream
     * - Agent continues emitting artifacts after AUTH_REQUIRED
     * - Artifacts stream to client
     * - Completion event arrives in stream
     */
    @Test
    void testAuthRequired_Streaming_ContinuesInBackground() throws Exception {
        // Arrange: Agent emits AUTH_REQUIRED, then streams artifacts
        CountDownLatch authEmitted = new CountDownLatch(1);
        CountDownLatch authDistributed = watchAuthRequiredDistribution();
        CountDownLatch continueAgent = new CountDownLatch(1);

        agentExecutorExecute = (context, emitter) -> {
            // Emit AUTH_REQUIRED
            emitter.requiresAuth();
            authEmitted.countDown();

            // Wait briefly (simulating auth happening out-of-band)
            try {
                continueAgent.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }

            // Continue streaming artifacts
            emitter.addArtifact(List.of(new TextPart("Artifact 1")));
            emitter.addArtifact(List.of(new TextPart("Artifact 2")));
            emitter.complete();
        };

        // Create MessageSendParams
        MessageSendParams params = MessageSendParams.builder()
            .message(MESSAGE)
            .configuration(DEFAULT_CONFIG)
            .build();

        // Act: Send message with streaming enabled
        EventKind eventKind = requestHandler.onMessageSend(params, NULL_CONTEXT);
        assertInstanceOf(Task.class, eventKind);
        Task result = (Task) eventKind;

        assertTrue(authEmitted.await(2, TimeUnit.SECONDS),
            "AUTH_REQUIRED should be emitted");

        // Verify AUTH_REQUIRED received
        assertEquals(TaskState.TASK_STATE_AUTH_REQUIRED, result.status().state(),
            "Should receive AUTH_REQUIRED state");

        assertTrue(authDistributed.await(5, TimeUnit.SECONDS),
            "AUTH_REQUIRED should be distributed before tapping");

        // Tap queue to receive subsequent events
        EventQueue tappedQueue = queueManager.tap(result.id());

        // Release agent to continue streaming
        continueAgent.countDown();

        // Assert: Verify artifacts stream through
        EventQueueItem item1 = tappedQueue.dequeueEventItem(5000);
        assertNotNull(item1, "Should receive first artifact");
        assertInstanceOf(TaskArtifactUpdateEvent.class, item1.getEvent());

        EventQueueItem item2 = tappedQueue.dequeueEventItem(5000);
        assertNotNull(item2, "Should receive second artifact");
        assertInstanceOf(TaskArtifactUpdateEvent.class, item2.getEvent());

        // Verify completion arrives
        EventQueueItem completionItem = tappedQueue.dequeueEventItem(5000);
        assertNotNull(completionItem, "Should receive completion");
        Event completionEvent = completionItem.getEvent();
        assertInstanceOf(TaskStatusUpdateEvent.class, completionEvent);
        assertEquals(TaskState.TASK_STATE_COMPLETED,
            ((TaskStatusUpdateEvent) completionEvent).status().state());
    }

    /**
     * Test 5: Resubscription after AUTH_REQUIRED works correctly.
     * Verifies:
     * - Queue stays open after AUTH_REQUIRED and client disconnect
     * - Can resubscribe (tap) after AUTH_REQUIRED
     * - Late events received on resubscribed queue
     * - Completion event arrives on resubscribed queue
     */
    @Test
    void testAuthRequired_Resubscription() throws Exception {
        // Arrange: Agent emits AUTH_REQUIRED, simulates client disconnect, then continues
        CountDownLatch authEmitted = new CountDownLatch(1);
        CountDownLatch authDistributed = watchAuthRequiredDistribution();
        CountDownLatch continueAgent = new CountDownLatch(1);

        agentExecutorExecute = (context, emitter) -> {
            // Emit AUTH_REQUIRED
            emitter.requiresAuth();
            authEmitted.countDown();

            // Wait for test to simulate disconnect and resubscribe
            try {
                continueAgent.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }

            // Emit late events after "client reconnect"
            emitter.addArtifact(List.of(new TextPart("Event after reconnect")));
            emitter.complete();
        };

        // Create MessageSendParams
        MessageSendParams params = MessageSendParams.builder()
            .message(MESSAGE)
            .configuration(DEFAULT_CONFIG)
            .build();

        // Act: Send message, get AUTH_REQUIRED
        EventKind eventKind = requestHandler.onMessageSend(params, NULL_CONTEXT);
        assertInstanceOf(Task.class, eventKind);
        Task task = (Task) eventKind;

        assertTrue(authEmitted.await(2, TimeUnit.SECONDS),
            "AUTH_REQUIRED should be emitted");

        assertEquals(TaskState.TASK_STATE_AUTH_REQUIRED, task.status().state(),
            "Should receive AUTH_REQUIRED state");

        // Simulate client disconnect by just waiting
        Thread.sleep(100);
        assertTrue(authDistributed.await(5, TimeUnit.SECONDS),
            "AUTH_REQUIRED should be distributed before resubscribing");

        // Client reconnects: tap into queue (resubscription)
        EventQueue resubscribedQueue = queueManager.tap(task.id());
        assertNotNull(resubscribedQueue,
            "Should be able to resubscribe after AUTH_REQUIRED");

        // Release agent to continue
        continueAgent.countDown();

        // Assert: Late events arrive on resubscribed queue
        EventQueueItem item = resubscribedQueue.dequeueEventItem(5000);
        assertNotNull(item, "Should receive late artifact on resubscribed queue");
        assertInstanceOf(TaskArtifactUpdateEvent.class, item.getEvent(),
            "Should receive artifact update event");

        // Verify completion arrives
        EventQueueItem completionItem = resubscribedQueue.dequeueEventItem(5000);
        assertNotNull(completionItem, "Should receive completion event");
        Event completionEvent = completionItem.getEvent();
        assertInstanceOf(TaskStatusUpdateEvent.class, completionEvent,
            "Should receive status update event");
        assertEquals(TaskState.TASK_STATE_COMPLETED,
            ((TaskStatusUpdateEvent) completionEvent).status().state(),
            "Task should be completed");
    }

    /**
     * Test: Reject SendMessage with mismatching contextId and taskId.
     * When a message references an existing task but provides a different contextId,
     * the request must be rejected with an InvalidParamsError.
     * The task must not be in a terminal state, or the terminal-state guard fires first.
     */
    @Test
    void testRejectMismatchingContextId() throws Exception {
        // Arrange: Create an initial task – agent stays active (working) so the task is NOT terminal
        CountDownLatch agentStarted = new CountDownLatch(1);
        CountDownLatch agentRelease = new CountDownLatch(1);

        agentExecutorExecute = (context, emitter) -> {
            emitter.startWork();
            agentStarted.countDown();
            try {
                agentRelease.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            emitter.complete();
        };

        Message initialMessage = Message.builder()
            .messageId("msg-1")
            .role(Message.Role.ROLE_USER)
            .contextId("original-context")
            .parts(new TextPart("initial message"))
            .build();

        // returnImmediately=true so onMessageSend returns quickly (on first event)
        MessageSendParams initialParams = MessageSendParams.builder()
            .message(initialMessage)
            .configuration(DEFAULT_CONFIG)
            .build();

        EventKind result = requestHandler.onMessageSend(initialParams, NULL_CONTEXT);
        assertInstanceOf(Task.class, result);
        Task task = (Task) result;

        // Wait until agent has started (task is in WORKING state, not terminal)
        assertTrue(agentStarted.await(5, TimeUnit.SECONDS));

        try {
            // Act & Assert: Send a follow-up message with matching taskId but wrong contextId
            // The task is still WORKING, so the terminal guard does NOT fire.
            // The contextId mismatch guard should fire instead.
            Message mismatchedMessage = Message.builder()
                .messageId("msg-2")
                .role(Message.Role.ROLE_USER)
                .taskId(task.id())
                .contextId("wrong-context-does-not-exist")
                .parts(new TextPart("follow-up message"))
                .build();

            MessageSendParams mismatchedParams = MessageSendParams.builder()
                .message(mismatchedMessage)
                .configuration(DEFAULT_CONFIG)
                .build();

            InvalidParamsError error = assertThrows(InvalidParamsError.class,
                () -> requestHandler.onMessageSend(mismatchedParams, NULL_CONTEXT));
            assertTrue(error.getMessage().contains(task.id()));
        } finally {
            // Release agent so it completes and doesn't leak
            agentRelease.countDown();
        }
    }

    /**
     * Helper: creates a task, drives it to the given terminal state, then asserts that a
     * follow-up SendMessage to that task throws UnsupportedOperationError (CORE-SEND-002).
     */
    private void assertSendMessageToTerminalStateThrows(TaskState terminalState) throws Exception {
        CountDownLatch agentCompleted = new CountDownLatch(1);

        agentExecutorExecute = (context, emitter) -> {
            switch (terminalState) {
                case TASK_STATE_COMPLETED -> emitter.complete();
                case TASK_STATE_CANCELED  -> emitter.cancel();
                case TASK_STATE_REJECTED  -> emitter.reject();
                // Use fail() (no-arg) which emits TaskStatusUpdateEvent(FAILED) via the normal path,
                // ensuring the task state is persisted to the store before we query it.
                case TASK_STATE_FAILED    -> emitter.fail();
                default -> throw new IllegalArgumentException("Unexpected state: " + terminalState);
            }
            agentCompleted.countDown();
        };

        Message initialMessage = Message.builder()
            .messageId("msg-initial-" + terminalState)
            .role(Message.Role.ROLE_USER)
            .parts(new TextPart("create task"))
            .build();

        EventKind result = requestHandler.onMessageSend(
            MessageSendParams.builder().message(initialMessage).configuration(DEFAULT_CONFIG).build(),
            NULL_CONTEXT);
        assertInstanceOf(Task.class, result);
        Task task = (Task) result;
        final String finalTaskId = task.id();

        assertTrue(agentCompleted.await(5, TimeUnit.SECONDS), "Agent should complete");
        Thread.sleep(200); // allow MainEventBusProcessor to persist the final state

        Task storedTask = taskStore.get(finalTaskId);
        assertNotNull(storedTask);
        assertEquals(terminalState, storedTask.status().state(),
            "Task should be in " + terminalState + " state");

        // Reset: agent executor must NOT be called on the follow-up
        agentExecutorExecute = (context, emitter) -> {
            throw new AssertionError("AgentExecutor must NOT be invoked for a terminal task");
        };

        Message followUpMessage = Message.builder()
            .messageId("msg-followup-" + terminalState)
            .role(Message.Role.ROLE_USER)
            .taskId(finalTaskId)
            .parts(new TextPart("follow-up to terminal task"))
            .build();

        MessageSendParams followUpParams = MessageSendParams.builder()
            .message(followUpMessage)
            .configuration(DEFAULT_CONFIG)
            .build();

        UnsupportedOperationError error = assertThrows(UnsupportedOperationError.class,
            () -> requestHandler.onMessageSend(followUpParams, NULL_CONTEXT),
            "Expected UnsupportedOperationError when sending message to a " + terminalState + " task");

        assertNotNull(error.getMessage(), "Error message should not be null");
        assertTrue(error.getMessage().contains(finalTaskId),
            "Error message should reference the task id");
    }

    /**
     * CORE-SEND-002: SendMessage to a completed task must return UnsupportedOperationError.
     */
    @Test
    void testSendMessage_ToCompletedTask_ThrowsUnsupportedOperationError() throws Exception {
        assertSendMessageToTerminalStateThrows(TaskState.TASK_STATE_COMPLETED);
    }

    /**
     * CORE-SEND-002: SendMessage to a canceled task must return UnsupportedOperationError.
     */
    @Test
    void testSendMessage_ToCanceledTask_ThrowsUnsupportedOperationError() throws Exception {
        assertSendMessageToTerminalStateThrows(TaskState.TASK_STATE_CANCELED);
    }

    /**
     * CORE-SEND-002: SendMessage to a rejected task must return UnsupportedOperationError.
     */
    @Test
    void testSendMessage_ToRejectedTask_ThrowsUnsupportedOperationError() throws Exception {
        assertSendMessageToTerminalStateThrows(TaskState.TASK_STATE_REJECTED);
    }

    /**
     * CORE-SEND-002: SendMessage to a failed task must return UnsupportedOperationError.
     */
    @Test
    void testSendMessage_ToFailedTask_ThrowsUnsupportedOperationError() throws Exception {
        assertSendMessageToTerminalStateThrows(TaskState.TASK_STATE_FAILED);
    }

    /**
     * CORE-MULTI-004: SendMessage with a client-provided taskId that does not
     * reference an existing task must return TaskNotFoundError. A2A spec section
     * 3.4.2 explicitly forbids client-provided taskId values for creating new tasks.
     */
    @Test
    void testSendMessage_WithNonExistentTaskId_ThrowsTaskNotFoundError() {
        agentExecutorExecute = (context, emitter) -> {
            throw new AssertionError("AgentExecutor must NOT be invoked when taskId is unknown");
        };

        Message message = Message.builder()
            .messageId("msg-unknown-task")
            .role(Message.Role.ROLE_USER)
            .taskId("does-not-exist-99999")
            .parts(new TextPart("hello"))
            .build();

        MessageSendParams params = MessageSendParams.builder()
            .message(message)
            .configuration(DEFAULT_CONFIG)
            .build();

        assertThrows(TaskNotFoundError.class,
            () -> requestHandler.onMessageSend(params, NULL_CONTEXT),
            "Expected TaskNotFoundError when SendMessage references a non-existent taskId");
    }

    /**
     * Test: SendStreamingMessage to a task in a terminal state must also return UnsupportedOperationError
     * (CORE-SEND-002, streaming path).
     */
    @Test
    void testSendMessageStream_ToCompletedTask_ThrowsUnsupportedOperationError() throws Exception {
        // Arrange: Create and complete an initial task
        CountDownLatch agentCompleted = new CountDownLatch(1);

        agentExecutorExecute = (context, emitter) -> {
            emitter.complete();
            agentCompleted.countDown();
        };

        Message initialMessage = Message.builder()
            .messageId("msg-initial-stream")
            .role(Message.Role.ROLE_USER)
            .parts(new TextPart("create task for stream test"))
            .build();

        MessageSendParams initialParams = MessageSendParams.builder()
            .message(initialMessage)
            .configuration(DEFAULT_CONFIG)
            .build();

        EventKind result = requestHandler.onMessageSend(initialParams, NULL_CONTEXT);
        assertInstanceOf(Task.class, result);
        Task task = (Task) result;

        assertTrue(agentCompleted.await(5, TimeUnit.SECONDS), "Agent should complete");
        Thread.sleep(200); // allow MainEventBusProcessor to persist

        // Verify task is in terminal state
        Task storedTask = taskStore.get(task.id());
        assertNotNull(storedTask);
        assertEquals(TaskState.TASK_STATE_COMPLETED, storedTask.status().state());

        // Reset: agent executor must NOT be called
        agentExecutorExecute = (context, emitter) -> {
            throw new AssertionError("AgentExecutor must NOT be invoked for a terminal task");
        };

        // Act & Assert: streaming follow-up to a terminal task must also be rejected
        Message followUpMessage = Message.builder()
            .messageId("msg-followup-stream")
            .role(Message.Role.ROLE_USER)
            .taskId(task.id())
            .parts(new TextPart("streaming follow-up to completed task"))
            .build();

        MessageSendParams followUpParams = MessageSendParams.builder()
            .message(followUpMessage)
            .configuration(DEFAULT_CONFIG)
            .build();

        assertThrows(UnsupportedOperationError.class,
            () -> requestHandler.onMessageSendStream(followUpParams, NULL_CONTEXT),
            "Expected UnsupportedOperationError when streaming message to a completed task");
    }

    /**
     * CORE-MULTI-004 (streaming path): onMessageSendStream with a client-provided
     * taskId that does not reference an existing task must also return
     * TaskNotFoundError.
     */
    @Test
    void testSendMessageStream_WithNonExistentTaskId_ThrowsTaskNotFoundError() {
        agentExecutorExecute = (context, emitter) -> {
            throw new AssertionError("AgentExecutor must NOT be invoked when taskId is unknown");
        };

        Message message = Message.builder()
            .messageId("msg-stream-unknown-task")
            .role(Message.Role.ROLE_USER)
            .taskId("does-not-exist-stream-99999")
            .parts(new TextPart("hello"))
            .build();

        MessageSendParams params = MessageSendParams.builder()
            .message(message)
            .configuration(DEFAULT_CONFIG)
            .build();

        assertThrows(TaskNotFoundError.class,
            () -> requestHandler.onMessageSendStream(params, NULL_CONTEXT),
            "Expected TaskNotFoundError when onMessageSendStream references a non-existent taskId");
    }

    /**
     * A blank (empty-string) taskId/contextId must be treated the same as absent (null).
     * <p>
     * Proto3 scalar fields have no wire-level presence, so a client that never set
     * taskId/contextId and one that serialized them as "" are indistinguishable once the
     * message crosses a JsonFormat-based transport (see {@code JSONRPCUtils}'s use of
     * {@code alwaysPrintFieldsWithNoPresence()}). Before this fix, a blank taskId was
     * mistaken for a reference to an existing task with id "", causing a spurious
     * TaskNotFoundError instead of starting a new task.
     */
    @ParameterizedTest
    @NullAndEmptySource
    void testSendMessage_WithBlankTaskId_TreatedAsNewTask(String taskId) throws Exception {
        CountDownLatch agentCompleted = new CountDownLatch(1);
        agentExecutorExecute = (context, emitter) -> {
            emitter.complete();
            agentCompleted.countDown();
        };

        Message message = Message.builder()
            .messageId("msg-blank-task-id")
            .role(Message.Role.ROLE_USER)
            .taskId(taskId)
            .contextId("")
            .parts(new TextPart("hello"))
            .build();

        MessageSendParams params = MessageSendParams.builder()
            .message(message)
            .configuration(DEFAULT_CONFIG)
            .build();

        EventKind result = requestHandler.onMessageSend(params, contextWithEffectiveCard(true));

        assertInstanceOf(Task.class, result, "A blank taskId should start a new task, not fail lookup");
        Task task = (Task) result;
        assertNotNull(task.id());
        assertFalse(task.id().isEmpty(), "A newly generated taskId must not be blank");
        assertNotNull(task.contextId());
        assertFalse(task.contextId().isEmpty(), "A newly generated contextId must not be blank");

        assertTrue(agentCompleted.await(5, TimeUnit.SECONDS), "Agent should have been invoked for a new task");
        assertNull(taskStore.get(""), "No task should ever be stored under the empty-string id");
    }

    @Test
    void streamingMessageBeforeTaskPreservesOpeningHistory() throws Exception {
        useLegacyTaskStore();
        CountDownLatch taskPersisted = new CountDownLatch(1);
        AtomicReference<String> taskId = new AtomicReference<>();
        mainEventBusProcessor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String id, Event event) {
                if (event instanceof TaskStatusUpdateEvent) {
                    taskPersisted.countDown();
                }
            }
            @Override
            public void onTaskFinalized(String id) {
            }
        });
        agentExecutorExecute = (context, emitter) -> {
            taskId.set(context.getTaskId());
            emitter.sendMessage(List.of(new TextPart("first")), null);
            emitter.complete();
        };
        Message opening = Message.builder().messageId("opening")
                .role(Message.Role.ROLE_USER).parts(new TextPart("hello")).build();
        MessageSendParams params = MessageSendParams.builder().message(opening).build();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        List<StreamingEventKind> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        requestHandler.onMessageSendStream(params, contextWithEffectiveCard(true)).subscribe(new Flow.Subscriber<>() {
            public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            public void onNext(StreamingEventKind event) { events.add(event); }
            public void onError(Throwable throwable) { error.set(throwable); done.countDown(); }
            public void onComplete() { done.countDown(); }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertNull(error.get());
        assertInstanceOf(Message.class, events.get(0));
        assertTrue(taskPersisted.await(5, TimeUnit.SECONDS));
        assertNotNull(taskId.get());
        assertEquals("opening", taskStore.get(taskId.get()).history().get(0).messageId());
    }

    @Test
    void streamingFullTaskMatchesPersistedHistory() throws Exception {
        Message reply = Message.builder().messageId("reply").role(Message.Role.ROLE_AGENT)
                .parts(new TextPart("response")).build();
        agentExecutorExecute = (context, emitter) -> emitter.addTask(emitter.taskBuilder()
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).history(List.of(reply)).build());
        Message opening = Message.builder().messageId("opening").role(Message.Role.ROLE_USER)
                .parts(new TextPart("hello")).build();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Task> streamed = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        requestHandler.onMessageSendStream(MessageSendParams.builder().message(opening).build(),
                contextWithEffectiveCard(true)).subscribe(new Flow.Subscriber<>() {
            public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            public void onNext(StreamingEventKind event) {
                if (event instanceof Task task) {
                    streamed.set(task);
                }
            }
            public void onError(Throwable throwable) { error.set(throwable); done.countDown(); }
            public void onComplete() { done.countDown(); }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertNull(error.get());
        Task task = streamed.get();
        assertNotNull(task);
        // The atomic bootstrap retains supplied history and adds the missing canonical opening once.
        assertEquals(List.of("reply", "opening"), task.history().stream().map(Message::messageId).toList());
        assertEquals(VersionedOutputProjector.projectTask(
                taskStore.get(task.id()), ServerVersionPolicy.V1_0), task);
    }

    /**
     * A2A spec 3.1.2: "If the agent returns a Task, the stream MUST begin with the Task object."
     * An agent that opens a new task with a status update (the AgentExecutor javadoc pattern) gets the
     * Task inserted before that update, as the TaskStore created it.
     */
    @Test
    void streamingNewTaskStatusFirstBeginsWithTask() throws Exception {
        agentExecutorExecute = (context, emitter) -> {
            emitter.startWork();
            emitter.complete();
        };

        List<StreamingEventKind> events = drainStream(streamParams(openingMessage("status-first"), null));

        assertEquals(3, events.size(), "Expected Task, WORKING, COMPLETED but got " + events);
        Task first = assertInstanceOf(Task.class, events.get(0), "The stream must begin with the Task");
        TaskStatusUpdateEvent working = assertInstanceOf(TaskStatusUpdateEvent.class, events.get(1));
        TaskStatusUpdateEvent completed = assertInstanceOf(TaskStatusUpdateEvent.class, events.get(2));
        assertEquals(working.taskId(), first.id());
        assertEquals(working.contextId(), first.contextId());
        assertEquals(TaskState.TASK_STATE_SUBMITTED, first.status().state());
        assertFalse(first.status().timestamp().isAfter(working.status().timestamp()),
                "The opening Task's status must not be later than the update that follows it");
        assertEquals(List.of("status-first"), first.history().stream().map(Message::messageId).toList());
        assertTrue(first.artifacts().isEmpty());
        assertEquals(TaskState.TASK_STATE_WORKING, working.status().state());
        assertEquals(TaskState.TASK_STATE_COMPLETED, completed.status().state());

        Task stored = taskStore.get(first.id());
        assertNotNull(stored, "The task must be in the TaskStore");
        assertEquals(TaskState.TASK_STATE_COMPLETED, stored.status().state());
    }

    /**
     * An agent that opens a new task with an artifact and an append delta, while the client has not yet
     * subscribed: the TaskStore holds both updates before the stream relays the first one. The opening
     * Task is the Task the TaskStore created (same status, same timestamp) and contains neither update;
     * each update arrives once.
     */
    @Test
    void streamingNewTaskArtifactFirstBeginsWithTaskAsCreated() throws Exception {
        CountDownLatch releaseAgent = new CountDownLatch(1);
        AtomicReference<String> taskId = new AtomicReference<>();
        agentExecutorExecute = (context, emitter) -> {
            taskId.set(context.getTaskId());
            emitter.addArtifact(List.of(new TextPart("part-1")), "artifact-1", null, null, null, null);
            emitter.addArtifact(List.of(new TextPart("part-2")), "artifact-1", null, null, true, null);
            try {
                releaseAgent.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            emitter.complete();
        };

        Flow.Publisher<StreamingEventKind> publisher = requestHandler.onMessageSendStream(
                streamParams(openingMessage("artifact-first"), null), contextWithEffectiveCard(true));

        AtomicReference<Task> storedBeforeSubscribe = new AtomicReference<>();
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
            assertNotNull(taskId.get());
            Task stored = taskStore.get(taskId.get());
            assertNotNull(stored);
            assertEquals(1, stored.artifacts().size());
            assertEquals(2, stored.artifacts().get(0).parts().size());
            storedBeforeSubscribe.set(stored);
        });

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        List<StreamingEventKind> events = new CopyOnWriteArrayList<>();
        publisher.subscribe(collectingSubscriber(events, error, done));
        releaseAgent.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS), "Stream should complete");
        assertNull(error.get());

        assertEquals(4, events.size(), "Expected Task, artifact, append delta, COMPLETED but got " + events);
        Task first = assertInstanceOf(Task.class, events.get(0), "The stream must begin with the Task");
        TaskArtifactUpdateEvent artifact = assertInstanceOf(TaskArtifactUpdateEvent.class, events.get(1));
        TaskArtifactUpdateEvent delta = assertInstanceOf(TaskArtifactUpdateEvent.class, events.get(2));
        assertInstanceOf(TaskStatusUpdateEvent.class, events.get(3));
        assertEquals(storedBeforeSubscribe.get().id(), first.id());
        assertEquals(storedBeforeSubscribe.get().status(), first.status(),
                "The opening Task must carry the status the TaskStore created, timestamp included");
        assertTrue(first.artifacts().isEmpty(), "The opening Task must contain neither artifact update");
        assertEquals("part-1", ((TextPart) artifact.artifact().parts().get(0)).text());
        assertEquals("part-2", ((TextPart) delta.artifact().parts().get(0)).text());
        assertEquals(Boolean.TRUE, delta.append());

        Task stored = taskStore.get(first.id());
        assertNotNull(stored);
        assertEquals(2, stored.artifacts().get(0).parts().size());
    }

    /** The opening Task honours historyLength like any other streamed Task. */
    @Test
    void streamingNewTaskOpeningTaskHonoursHistoryLength() throws Exception {
        agentExecutorExecute = (context, emitter) -> {
            emitter.startWork();
            emitter.complete();
        };

        List<StreamingEventKind> events = drainStream(streamParams(openingMessage("history-zero"),
                MessageSendConfiguration.builder().historyLength(0).build()));

        Task first = assertInstanceOf(Task.class, events.get(0), "The stream must begin with the Task");
        assertTrue(first.history().isEmpty(), "historyLength=0 must strip the opening Task's history");
        assertEquals(List.of("history-zero"),
                taskStore.get(first.id()).history().stream().map(Message::messageId).toList());
    }

    /** An agent whose first event is the Task: the stream is relayed unchanged, with one Task. */
    @Test
    void streamingNewTaskTaskFirstIsUnchanged() throws Exception {
        agentExecutorExecute = (context, emitter) -> {
            emitter.addTask(emitter.taskBuilder().status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build());
            emitter.complete();
        };

        List<StreamingEventKind> events = drainStream(streamParams(openingMessage("task-first"), null));

        assertEquals(2, events.size(), "Expected Task, COMPLETED but got " + events);
        Task first = assertInstanceOf(Task.class, events.get(0));
        assertEquals(TaskState.TASK_STATE_WORKING, first.status().state());
        TaskStatusUpdateEvent completed = assertInstanceOf(TaskStatusUpdateEvent.class, events.get(1));
        assertEquals(TaskState.TASK_STATE_COMPLETED, completed.status().state());
    }

    /** An agent that answers with a Message: the stream is relayed unchanged, with no Task. */
    @Test
    void streamingNewTaskMessageIsUnchanged() throws Exception {
        agentExecutorExecute = (context, emitter) -> emitter.sendMessage("reply");

        List<StreamingEventKind> events = drainStream(streamParams(openingMessage("message-answer"), null));

        assertEquals(1, events.size(), "Expected only the Message but got " + events);
        assertInstanceOf(Message.class, events.get(0));
    }

    /**
     * A message to an existing task: the stream also begins with the Task, as this request updated it
     * before the agent ran (stored status and timestamp, the new message in its history).
     */
    @Test
    void streamingExistingTaskBeginsWithTask() throws Exception {
        Task existing = Task.builder()
                .id("existing-task")
                .contextId("existing-context")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED))
                .build();
        taskStore.save(existing, false);
        agentExecutorExecute = (context, emitter) -> {
            emitter.startWork();
            emitter.complete();
        };
        Message followUp = Message.builder(openingMessage("second-turn"))
                .taskId(existing.id())
                .contextId(existing.contextId())
                .build();

        List<StreamingEventKind> events = drainStream(streamParams(followUp, null));

        assertEquals(3, events.size(), "Expected Task, WORKING, COMPLETED but got " + events);
        Task first = assertInstanceOf(Task.class, events.get(0), "The stream must begin with the Task");
        assertEquals(existing.id(), first.id());
        assertEquals(existing.status(), first.status(),
                "The opening Task must carry the stored status, timestamp included");
        assertEquals(List.of("second-turn"), first.history().stream().map(Message::messageId).toList());
        TaskStatusUpdateEvent working = assertInstanceOf(TaskStatusUpdateEvent.class, events.get(1));
        assertEquals(TaskState.TASK_STATE_WORKING, working.status().state());
        TaskStatusUpdateEvent completed = assertInstanceOf(TaskStatusUpdateEvent.class, events.get(2));
        assertEquals(TaskState.TASK_STATE_COMPLETED, completed.status().state());
    }

    private static Message openingMessage(String messageId) {
        return Message.builder()
                .messageId(messageId)
                .role(Message.Role.ROLE_USER)
                .parts(new TextPart("hello"))
                .build();
    }

    private static MessageSendParams streamParams(Message message, MessageSendConfiguration configuration) {
        return MessageSendParams.builder()
                .message(message)
                .configuration(configuration)
                .build();
    }

    private List<StreamingEventKind> drainStream(MessageSendParams params) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        List<StreamingEventKind> events = new CopyOnWriteArrayList<>();
        requestHandler.onMessageSendStream(params, contextWithEffectiveCard(true))
                .subscribe(collectingSubscriber(events, error, done));
        assertTrue(done.await(5, TimeUnit.SECONDS), "Stream should complete");
        assertNull(error.get());
        return events;
    }

    private static Flow.Subscriber<StreamingEventKind> collectingSubscriber(List<StreamingEventKind> events,
            AtomicReference<Throwable> error, CountDownLatch done) {
        return new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(StreamingEventKind event) {
                events.add(event);
            }

            @Override
            public void onError(Throwable throwable) {
                error.set(throwable);
                done.countDown();
            }

            @Override
            public void onComplete() {
                done.countDown();
            }
        };
    }

    @Test
    void initialMessageIsClearedWhenAgentEmitsNothing() throws Exception {
        useLegacyTaskStore();
        CountDownLatch finished = new CountDownLatch(1);
        agentExecutorExecute = (context, emitter) -> finished.countDown();
        MessageSendParams params = MessageSendParams.builder().message(Message.builder()
                .messageId("no-event").role(Message.Role.ROLE_USER).parts(new TextPart("hello")).build()).build();
        requestHandler.onMessageSendStream(params, contextWithEffectiveCard(true));
        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertInitialMessagesEventuallyEmpty();
    }

    @Test
    void initialMessageIsClearedWhenExecutorSetupFails() throws Exception {
        useLegacyTaskStore();
        requestHandler = buildHandlerWithRouter(tenant -> { throw new IllegalStateException("setup failed"); });
        MessageSendParams params = MessageSendParams.builder().message(Message.builder()
                .messageId("setup-failure").role(Message.Role.ROLE_USER).parts(new TextPart("hello")).build()).build();
        assertThrows(IllegalStateException.class,
                () -> requestHandler.onMessageSendStream(params, contextWithEffectiveCard(true)));
        assertInitialMessagesEventuallyEmpty();
    }

    @Test
    void initialRegistrationsAreClearedWhenAgentAnswersWithMessage() throws Exception {
        useLegacyTaskStore();
        CountDownLatch finished = new CountDownLatch(1);
        agentExecutorExecute = (context, emitter) -> {
            emitter.sendMessage("reply");
            finished.countDown();
        };
        requestHandler.onMessageSendStream(streamParams(openingMessage("message-cleanup"), null),
                contextWithEffectiveCard(true));
        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertInitialMessagesEventuallyEmpty();
    }

    @Test
    void initialRegistrationsAreClearedWhenAgentFailsWithError() throws Exception {
        useLegacyTaskStore();
        CountDownLatch finished = new CountDownLatch(1);
        agentExecutorExecute = (context, emitter) -> {
            emitter.fail(new InternalError("agent failed"));
            finished.countDown();
        };
        requestHandler.onMessageSendStream(streamParams(openingMessage("error-cleanup"), null),
                contextWithEffectiveCard(true));
        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertInitialMessagesEventuallyEmpty();
    }

    private void useLegacyTaskStore() {
        EventQueueUtil.stop(mainEventBusProcessor);
        taskStore = mock(TaskStore.class, org.mockito.AdditionalAnswers.delegatesTo(taskStore));
        mainEventBusProcessor = new MainEventBusProcessor(mainEventBus, taskStore, PushNotificationSender.NOOP, queueManager);
        EventQueueUtil.start(mainEventBusProcessor);
        requestHandler = buildHandlerWithRouter(tenant -> executor);
    }

    private void assertInitialMessagesEventuallyEmpty() throws Exception {
        Map<?, ?> pendingMessages = mainEventBusProcessorMap("initialMessages");
        Map<?, ?> pendingTasks = mainEventBusProcessorMap("initialTasks");
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
            assertTrue(pendingMessages.isEmpty(), "opening messages should be cleared");
            assertTrue(pendingTasks.isEmpty(), "initial tasks should be cleared");
        });
    }

    private Map<?, ?> mainEventBusProcessorMap(String fieldName) throws Exception {
        var field = MainEventBusProcessor.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return (Map<?, ?>) field.get(mainEventBusProcessor);
    }

    /**
     * Streaming counterpart of {@link #testSendMessage_WithBlankTaskId_TreatedAsNewTask(String)}.
     */
    @ParameterizedTest
    @NullAndEmptySource
    void testSendMessageStream_WithBlankTaskId_TreatedAsNewTask(String taskId) throws Exception {
        CountDownLatch agentCompleted = new CountDownLatch(1);
        agentExecutorExecute = (context, emitter) -> {
            emitter.complete();
            agentCompleted.countDown();
        };

        Message message = Message.builder()
            .messageId("msg-stream-blank-task-id")
            .role(Message.Role.ROLE_USER)
            .taskId(taskId)
            .contextId("")
            .parts(new TextPart("hello"))
            .build();

        MessageSendParams params = MessageSendParams.builder()
            .message(message)
            .configuration(DEFAULT_CONFIG)
            .build();

        CountDownLatch streamDone = new CountDownLatch(1);
        AtomicReference<Throwable> errorRef = new AtomicReference<>();
        AtomicReference<String> taskIdRef = new AtomicReference<>();

        Flow.Publisher<StreamingEventKind> publisher =
                requestHandler.onMessageSendStream(params, contextWithEffectiveCard(true));
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(StreamingEventKind item) {
                if (item instanceof Task t) {
                    taskIdRef.set(t.id());
                } else if (item instanceof TaskStatusUpdateEvent e) {
                    taskIdRef.set(e.taskId());
                }
            }

            @Override
            public void onError(Throwable t) {
                errorRef.set(t);
                streamDone.countDown();
            }

            @Override
            public void onComplete() {
                streamDone.countDown();
            }
        });

        assertTrue(streamDone.await(5, TimeUnit.SECONDS), "Stream should complete");
        assertNull(errorRef.get(), "A blank taskId should start a new task, not fail lookup: " + errorRef.get());
        assertTrue(agentCompleted.await(5, TimeUnit.SECONDS), "Agent should have been invoked for a new task");
        assertNotNull(taskIdRef.get());
        assertFalse(taskIdRef.get().isEmpty(), "A newly generated taskId must not be blank");
        assertNull(taskStore.get(""), "No task should ever be stored under the empty-string id");
    }

    /**
     * Verification for Codex adversarial review finding:
     * When a follow-up message includes taskId but omits contextId,
     * the emitted TaskStatusUpdateEvent should use the task's original
     * contextId, NOT a freshly generated UUID.
     */
    @Test
    void testSendMessage_FollowUpWithTaskIdOnly_PreservesOriginalContextId() throws Exception {
        final String originalContextId = "original-ctx-for-verification";

        // Arrange: create a task with a known contextId via the handler so the task is
        // in a non-terminal (SUBMITTED) state and stored in taskStore.
        CountDownLatch firstAgentStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstAgent = new CountDownLatch(1);
        CountDownLatch firstAgentExited = new CountDownLatch(1);

        agentExecutorExecute = (context, emitter) -> {
            emitter.startWork();
            firstAgentStarted.countDown();
            try {
                releaseFirstAgent.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                firstAgentExited.countDown();
            }
        };

        Message initialMessage = Message.builder()
            .messageId("msg-initial-ctx-verify")
            .role(Message.Role.ROLE_USER)
            .contextId(originalContextId)
            .parts(new TextPart("initial message"))
            .build();

        MessageSendParams initialParams = MessageSendParams.builder()
            .message(initialMessage)
            .configuration(DEFAULT_CONFIG)
            .build();

        EventKind initialResult = requestHandler.onMessageSend(initialParams, NULL_CONTEXT);
        assertInstanceOf(Task.class, initialResult);
        Task existingTask = (Task) initialResult;

        // Verify the task was stored with the expected contextId
        assertEquals(originalContextId, existingTask.contextId(),
            "Initial task must have the original contextId");

        // Wait until the first agent is actively running (task is non-terminal/WORKING)
        assertTrue(firstAgentStarted.await(5, TimeUnit.SECONDS), "First agent should start");
        releaseFirstAgent.countDown();
        assertTrue(firstAgentExited.await(5, TimeUnit.SECONDS), "First ordinary executor should exit");
        awaitNoExecutionClaim(existingTask.id());

        // Capture the contextId that the agent sees in its RequestContext on the follow-up call
        AtomicReference<String> observedContextId = new AtomicReference<>();
        CountDownLatch followUpAgentDone = new CountDownLatch(1);

        agentExecutorExecute = (context, emitter) -> {
            observedContextId.set(context.getContextId());
            emitter.complete();
            followUpAgentDone.countDown();
        };

        // Act: follow-up message with taskId only, NO contextId
        Message followUp = Message.builder()
            .messageId("follow-up-msg-ctx-verify")
            .role(Message.Role.ROLE_USER)
            .taskId(existingTask.id())
            // NOTE: intentionally NO .contextId(...)
            .parts(new TextPart("follow up"))
            .build();

        MessageSendParams followUpParams = MessageSendParams.builder()
            .message(followUp)
            .configuration(DEFAULT_CONFIG)
            .build();

        // Preserve an active task after the first ordinary worker exits, then verify the next
        // ordinary launch uses the stored context identity.
        Task workingTask = new Task(
            existingTask.id(),
            originalContextId,
            new TaskStatus(TaskState.TASK_STATE_WORKING),
            null,
            null,
            null
        );
        taskStore.save(workingTask, false);

        EventKind result = requestHandler.onMessageSend(followUpParams, NULL_CONTEXT);

        // Assert: the task returned must still have the ORIGINAL contextId
        assertInstanceOf(Task.class, result);
        Task returned = (Task) result;
        assertEquals(originalContextId, returned.contextId(),
            "Task's contextId must be preserved after follow-up without contextId");

        // Wait for follow-up agent to run and capture its observed contextId
        assertTrue(followUpAgentDone.await(5, TimeUnit.SECONDS), "Follow-up agent should complete");

        // And the agent's view of the contextId must match the original
        assertEquals(originalContextId, observedContextId.get(),
            "Agent should see the original contextId, not a freshly generated one");

        // The first executor is already quiescent before this follow-up is admitted.
    }

    // ── Protocol version propagation tests ──────────────────────────────────────

    private static ServerCallContext contextWithVersion(String version) {
        return new ServerCallContext(null, Map.of(), Set.of(), version);
    }

    private static ServerCallContext liveEnabledContext(String version) {
        ServerCallContext context = contextWithVersion(version);
        attachLiveRegistration(context);
        return context;
    }

    private static void attachLiveRegistration(ServerCallContext context) {
        context.attachInterfaceRegistration(new InterfaceRegistration(TransportProtocol.JSONRPC, "http://example.com",
                null, Set.of("0.3", "1.0", "1.1"), true));
    }

    private static ServerCallContext registeredContext(String version, Set<String> versions) {
        ServerCallContext context = contextWithVersion(version);
        context.attachInterfaceRegistration(new InterfaceRegistration(TransportProtocol.JSONRPC, "http://example.com",
                null, versions, versions.contains("1.1")));
        return context;
    }

    static ServerCallContext contextWithEffectiveCard(boolean pushNotifications) {
        ServerCallContext context = contextWithVersion("1.0");
        context.attachEffectiveAgentCard(null, AgentCard.builder()
                .name("test").description("Test agent").version("1.0")
                .supportedInterfaces(List.of()).skills(List.of())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text"))
                .capabilities(AgentCapabilities.builder().pushNotifications(pushNotifications).build())
                .build());
        return context;
    }

    @ParameterizedTest(name = "streaming={0}, advertised={1}, enabled={2}, store={3}")
    @CsvSource({
            "false, false, true, true", "true, false, true, true",
            "false, true, false, true", "true, true, false, true",
            "false, true, true, false", "true, true, true, false"
    })
    void embeddedPushRequiresEffectiveCardAndConfiguredSupport(
            boolean streaming, boolean advertised, boolean enabled, boolean hasStore) {
        DefaultRequestHandler handler = DefaultRequestHandler.builder()
                .agentExecutor(executor).taskStore(taskStore).queueManager(queueManager)
                .pushConfigStore(hasStore ? pushConfigStore : null).pushNotificationsEnabled(enabled)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor).eventConsumerExecutor(internalExecutor)
                .build();
        MessageSendParams params = MessageSendParams.builder().message(MESSAGE)
                .configuration(MessageSendConfiguration.builder()
                        .taskPushNotificationConfig(TaskPushNotificationConfig.builder()
                                .url("https://example.com/push").build()).build())
                .build();
        ServerCallContext context = contextWithEffectiveCard(advertised);

        assertThrows(PushNotificationNotSupportedError.class, () -> {
            if (streaming) {
                handler.onMessageSendStream(params, context);
            } else {
                handler.onMessageSend(params, context);
            }
        });
    }

    /**
     * Verify that onCreateTaskPushNotificationConfig stores the protocol version
     * from the ServerCallContext in the PushNotificationConfigStore.
     */
    @Test
    void testVersionStored_OnCreateTaskPushNotificationConfig() throws Exception {
        // Arrange: create a task directly in the store so the handler can find it
        String taskId = "version-test-task-1";
        Task task = new Task(
            taskId,
            "ctx-1",
            new TaskStatus(TaskState.TASK_STATE_WORKING),
            null,
            null,
            null
        );
        taskStore.save(task, false);

        TaskPushNotificationConfig pushConfig = TaskPushNotificationConfig.builder()
            .id("")
            .taskId(taskId)
            .url("http://example.com/webhook")
            .build();

        // Act
        requestHandler.onCreateTaskPushNotificationConfig(pushConfig, contextWithVersion("1.0"));

        // Assert: version is stored; configId defaults to taskId when id is empty
        assertEquals("1.0", pushConfigStore.getProtocolVersion(taskId, taskId),
            "Protocol version should be stored for the push notification config");
    }

    @Test
    void testGetTaskPushNotificationConfigDefaultsMissingIdToTaskId() throws Exception {
        String taskId = "get-default-config-id";
        taskStore.save(Task.builder()
                .id(taskId)
                .contextId("ctx-get-default-config-id")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .build(), false);
        requestHandler.onCreateTaskPushNotificationConfig(TaskPushNotificationConfig.builder()
                .taskId(taskId)
                .url("http://example.com/get-default-config-id")
                .build(), NULL_CONTEXT);

        TaskPushNotificationConfig result = requestHandler.onGetTaskPushNotificationConfig(
                new GetTaskPushNotificationConfigParams(taskId), NULL_CONTEXT);

        assertEquals(taskId, result.id());
        assertEquals("http://example.com/get-default-config-id", result.url());
    }

    @Test
    void testGetTaskPushNotificationConfigReturnsTaskNotFoundWhenNoConfigExists() throws Exception {
        String taskId = "get-missing-config";
        taskStore.save(Task.builder()
                .id(taskId)
                .contextId("ctx-get-missing-config")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .build(), false);

        assertThrows(TaskNotFoundError.class,
                () -> requestHandler.onGetTaskPushNotificationConfig(
                        new GetTaskPushNotificationConfigParams(taskId, "missing-config"), NULL_CONTEXT));
    }

    @ParameterizedTest
    @NullAndEmptySource
    void testGetTaskPushNotificationConfigDefaultsMissingIdToTaskIdWithEffectiveCard(String configId)
            throws Exception {
        String taskId = "get-default-config-id-with-card";
        taskStore.save(Task.builder()
                .id(taskId)
                .contextId("ctx-get-default-config-id-with-card")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .build(), false);
        requestHandler.onCreateTaskPushNotificationConfig(TaskPushNotificationConfig.builder()
                .taskId(taskId)
                .url("http://example.com/get-default-config-id-with-card")
                .build(), NULL_CONTEXT);

        TaskPushNotificationConfig result = requestHandler.onGetTaskPushNotificationConfig(
            new GetTaskPushNotificationConfigParams(taskId, configId),
            contextWithEffectiveCard(true));

        assertEquals(taskId, result.id());
        assertEquals("http://example.com/get-default-config-id-with-card", result.url());
    }

    /**
     * Verify that onMessageSend stores the protocol version when the request
     * includes a push notification config (new task path).
     */
    @Test
    void testVersionStored_OnMessageSend_NewTask() throws Exception {
        // Arrange: agent completes immediately
        agentExecutorExecute = (context, emitter) -> emitter.complete();

        TaskPushNotificationConfig pushConfig = TaskPushNotificationConfig.builder()
            .id("")
            .url("http://example.com/webhook")
            .build();
        MessageSendConfiguration config = MessageSendConfiguration.builder()
            .returnImmediately(true)
            .acceptedOutputModes(List.of())
            .taskPushNotificationConfig(pushConfig)
            .build();
        MessageSendParams params = MessageSendParams.builder()
            .message(MESSAGE)
            .configuration(config)
            .build();

        // Act
        EventKind eventKind = requestHandler.onMessageSend(params, contextWithVersion("1.0"));

        // Assert
        assertInstanceOf(Task.class, eventKind);
        Task result = (Task) eventKind;
        String taskId = result.id();

        assertEquals("1.0", pushConfigStore.getProtocolVersion(taskId, taskId),
            "Protocol version should be stored when push config is provided via onMessageSend");
    }

    /**
     * Verify that onMessageSend stores the push notification config of a new task
     * before the agent starts, as onMessageSendStream does, so the events of an agent
     * that completes at once are still pushed.
     */
    @Test
    void testPushConfigStoredBeforeAgentStarts_OnMessageSend_NewTask() throws Exception {
        // Record each push that finds a config for its task when it is sent
        List<StreamingEventKind> pushedWithConfig = new CopyOnWriteArrayList<>();
        PushNotificationSender recorder = (event, snapshot) -> {
            String id = event instanceof Task t ? t.id()
                    : event instanceof TaskStatusUpdateEvent s ? s.taskId() : null;
            if (id != null && !pushConfigStore.getInfo(new ListTaskPushNotificationConfigsParams(id)).configs().isEmpty()) {
                pushedWithConfig.add(event);
            }
            return true;
        };
        InMemoryTaskStore pushTaskStore = new InMemoryTaskStore();
        MainEventBus pushBus = new MainEventBus();
        InMemoryQueueManager pushQueueManager = new InMemoryQueueManager(pushTaskStore, pushBus);
        MainEventBusProcessor pushProcessor = new MainEventBusProcessor(pushBus, pushTaskStore, recorder, pushQueueManager);
        // Send each push before its event reaches the request's consumer
        pushProcessor.setPushNotificationExecutor(Runnable::run);
        EventQueueUtil.start(pushProcessor);
        try {
            DefaultRequestHandler handler = DefaultRequestHandler.builder()
                    .agentExecutor(executor)
                    .taskStore(pushTaskStore)
                    .queueManager(pushQueueManager)
                    .pushConfigStore(pushConfigStore)
                    .pushNotificationsEnabled(true)
                    .mainEventBusProcessor(pushProcessor)
                    .executor(internalExecutor)
                    .eventConsumerExecutor(internalExecutor)
                    .authorizationRequired(false)
                    .build();
            agentExecutorExecute = (context, emitter) -> emitter.complete();

            MessageSendParams params = MessageSendParams.builder()
                    .message(MESSAGE)
                    .configuration(MessageSendConfiguration.builder()
                            .acceptedOutputModes(List.of())
                            .taskPushNotificationConfig(TaskPushNotificationConfig.builder()
                                    .id("early-push-config")
                                    .url("http://example.com/webhook")
                                    .build())
                            .build())
                    .build();

            EventKind result = handler.onMessageSend(params, contextWithVersion("1.0"));

            assertInstanceOf(Task.class, result);
            assertTrue(pushedWithConfig.stream().anyMatch(e -> e instanceof TaskStatusUpdateEvent s
                            && s.status().state() == TaskState.TASK_STATE_COMPLETED),
                    "The COMPLETED status should be pushed with the config from the request, got " + pushedWithConfig);
        } finally {
            EventQueueUtil.stop(pushProcessor);
        }
    }

    /**
     * Verify that onMessageSend stores the protocol version when the request
     * includes a push notification config on a follow-up to an existing task.
     */
    @Test
    void testVersionStored_OnMessageSend_ExistingTask() throws Exception {
        // Arrange: create an initial task (no push config) — agent stays active
        CountDownLatch agentStarted = new CountDownLatch(1);
        CountDownLatch agentRelease = new CountDownLatch(1);
        CountDownLatch agentExited = new CountDownLatch(1);

        agentExecutorExecute = (context, emitter) -> {
            emitter.startWork();
            agentStarted.countDown();
            try {
                agentRelease.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                agentExited.countDown();
            }
        };

        MessageSendParams initialParams = MessageSendParams.builder()
            .message(MESSAGE)
            .configuration(DEFAULT_CONFIG)
            .build();

        EventKind initialResult = requestHandler.onMessageSend(initialParams, NULL_CONTEXT);
        assertInstanceOf(Task.class, initialResult);
        Task existingTask = (Task) initialResult;
        assertTrue(agentStarted.await(5, TimeUnit.SECONDS), "Agent should start");
        agentRelease.countDown();
        assertTrue(agentExited.await(5, TimeUnit.SECONDS), "First ordinary executor should exit");
        awaitNoExecutionClaim(existingTask.id());

        try {
            // Now set up agent for the follow-up
            agentExecutorExecute = (context, emitter) -> emitter.complete();

            // Follow-up message WITH push config and version context
            TaskPushNotificationConfig pushConfig = TaskPushNotificationConfig.builder()
                .id("")
                .url("http://example.com/webhook")
                .build();
            MessageSendConfiguration followUpConfig = MessageSendConfiguration.builder()
                .returnImmediately(true)
                .acceptedOutputModes(List.of())
                .taskPushNotificationConfig(pushConfig)
                .build();
            Message followUpMsg = Message.builder()
                .messageId("follow-up-version-test")
                .role(Message.Role.ROLE_USER)
                .taskId(existingTask.id())
                .parts(new TextPart("follow up"))
                .build();
            MessageSendParams followUpParams = MessageSendParams.builder()
                .message(followUpMsg)
                .configuration(followUpConfig)
                .build();

            // Act
            EventKind result = requestHandler.onMessageSend(followUpParams, contextWithVersion("1.0"));

            // Assert
            assertInstanceOf(Task.class, result);
            String taskId = existingTask.id();
            assertEquals("1.0", pushConfigStore.getProtocolVersion(taskId, taskId),
                "Protocol version should be stored for push config on existing task");
        } finally {
            agentRelease.countDown();
        }
    }

    private void awaitNoExecutionClaim(String taskId) throws InterruptedException {
        if (!(taskStore instanceof org.a2aproject.sdk.server.tasks.ExecutionClaimAuthority authority)) {
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (authority.currentExecutionClaim(taskId) != null && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertNull(authority.currentExecutionClaim(taskId), "ordinary claim must release after worker and output drain");
    }

    /**
     * Verify that onMessageSendStream stores the protocol version when the request
     * includes a push notification config (new task, streaming path).
     */
    @Test
    void testVersionStored_OnMessageSendStream_NewTask() throws Exception {
        // Arrange: agent completes immediately
        agentExecutorExecute = (context, emitter) -> emitter.complete();

        TaskPushNotificationConfig pushConfig = TaskPushNotificationConfig.builder()
            .id("")
            .url("http://example.com/webhook")
            .build();
        MessageSendConfiguration config = MessageSendConfiguration.builder()
            .returnImmediately(true)
            .acceptedOutputModes(List.of())
            .taskPushNotificationConfig(pushConfig)
            .build();
        MessageSendParams params = MessageSendParams.builder()
            .message(MESSAGE)
            .configuration(config)
            .build();

        // Act
        Flow.Publisher<StreamingEventKind> publisher = requestHandler.onMessageSendStream(
            params, contextWithVersion("1.0"));

        AtomicReference<String> taskIdRef = new AtomicReference<>();
        CountDownLatch streamDone = new CountDownLatch(1);
        publisher.subscribe(new Flow.Subscriber<>() {
            Flow.Subscription subscription;

            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription = s;
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(StreamingEventKind item) {
                if (item instanceof Task t) {
                    taskIdRef.set(t.id());
                } else if (item instanceof TaskStatusUpdateEvent e) {
                    taskIdRef.set(e.taskId());
                }
            }

            @Override
            public void onError(Throwable t) {
                streamDone.countDown();
            }

            @Override
            public void onComplete() {
                streamDone.countDown();
            }
        });

        assertTrue(streamDone.await(5, TimeUnit.SECONDS), "Stream should complete");
        String taskId = taskIdRef.get();
        assertNotNull(taskId, "Should have received a task ID from the stream");

        // Assert
        assertEquals("1.0", pushConfigStore.getProtocolVersion(taskId, taskId),
            "Protocol version should be stored when push config is provided via onMessageSendStream");
    }

    @Test
    void testOnGetTaskHistoryLengthLimitsHistory() throws Exception {
        Task task = taskWithHistory("task-hl-limit");
        taskStore.save(task, false);

        Task result = requestHandler.onGetTask(new TaskQueryParams("task-hl-limit", 2), NULL_CONTEXT);

        assertEquals(2, result.history().size());
        assertEquals("msg-2", result.history().get(0).messageId());
        assertEquals("msg-3", result.history().get(1).messageId());
    }

    @Test
    void testOnGetTaskHistoryLengthZeroReturnsEmptyHistory() throws Exception {
        Task task = taskWithHistory("task-hl-zero");
        taskStore.save(task, false);

        Task result = requestHandler.onGetTask(new TaskQueryParams("task-hl-zero", 0), NULL_CONTEXT);

        assertNotNull(result.history());
        assertTrue(result.history().isEmpty());
    }

    private Task taskWithHistory(String id) {
        return Task.builder()
                .id(id)
                .contextId("ctx-history")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED))
                .history(List.of(
                        Message.builder().messageId("msg-1").role(Message.Role.ROLE_USER)
                                .parts(new TextPart("one")).build(),
                        Message.builder().messageId("msg-2").role(Message.Role.ROLE_AGENT)
                                .parts(new TextPart("two")).build(),
                        Message.builder().messageId("msg-3").role(Message.Role.ROLE_AGENT)
                                .parts(new TextPart("three")).build()))
                .artifacts(List.of())
                .build();
    }

    @Test
    void testConcurrentCancelsAreSerialized() throws Exception {
        // Regression: two concurrent cancels of the same task must serialize on a
        // per-task lock so the second one observes the CANCELED terminal state and fails
        // with TaskNotCancelableError instead of both acting on the pre-transition state.
        Task workingTask = Task.builder()
                .id("task-cancel-lock")
                .contextId("ctx-cancel")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .history(List.of())
                .artifacts(List.of())
                .build();
        taskStore.save(workingTask, false);

        CountDownLatch cancelEntered = new CountDownLatch(1);
        CountDownLatch releaseCancel = new CountDownLatch(1);

        agentExecutorCancel = (context, emitter) -> {
            cancelEntered.countDown();
            try {
                releaseCancel.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            emitter.cancel();
        };

        ExecutorService cancelExec = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch firstDone = new CountDownLatch(1);
            Future<Task> first = cancelExec.submit(() -> {
                try {
                    Task result = requestHandler.onCancelTask(
                            new CancelTaskParams("task-cancel-lock"), NULL_CONTEXT);
                    firstDone.countDown();
                    return result;
                } catch (A2AError e) {
                    firstDone.countDown();
                    throw e;
                }
            });

            // Wait until the first cancel is inside agentExecutor.cancel() (holding the per-task lock)
            assertTrue(cancelEntered.await(5, TimeUnit.SECONDS),
                    "First cancel should enter agentExecutor.cancel()");

            // The second cancel must block on the per-task lock while the first is in progress
            Future<Task> second = cancelExec.submit(() -> requestHandler.onCancelTask(
                    new CancelTaskParams("task-cancel-lock"), NULL_CONTEXT));
            assertThrows(TimeoutException.class, () -> second.get(300, TimeUnit.MILLISECONDS),
                    "Second cancel should not complete while the first holds the per-task lock");

            // Release the first cancel so it can enqueue CANCELED and finish
            releaseCancel.countDown();
            assertTrue(firstDone.await(10, TimeUnit.SECONDS), "First cancel should complete");
            assertEquals(TaskState.TASK_STATE_CANCELED, first.get().status().state());

            // The second cancel now observes the terminal state and is rejected
            ExecutionException ex = assertThrows(ExecutionException.class, second::get);
            assertInstanceOf(TaskNotCancelableError.class, ex.getCause(),
                    "Second cancel should fail with TaskNotCancelableError");
        } finally {
            releaseCancel.countDown();
            cancelExec.shutdownNow();
        }
    }

    @Test
    void cancellationWaitsPastProgressReturnsAuthRequiredAndClosesOnlyItsChild() throws Exception {
        Task workingTask = Task.builder()
                .id("task-cancel-auth-after-progress")
                .contextId("ctx-cancel-auth")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED))
                .history(List.of())
                .artifacts(List.of())
                .build();
        taskStore.save(workingTask, false);
        EventQueue unrelatedWatcher = queueManager.createOrTap(workingTask.id());
        List<TaskStatusUpdateEvent> publishedStatuses = new CopyOnWriteArrayList<>();
        mainEventBusProcessor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String taskId, Event event) {
                if (event instanceof TaskStatusUpdateEvent update) {
                    publishedStatuses.add(update);
                }
            }

            @Override
            public void onTaskFinalized(String taskId) {
            }
        });
        agentExecutorCancel = (context, emitter) -> {
            assertNotNull(context.getTaskSnapshot(), "cancel invocation carries its atomic Task/revision base");
            assertEquals(workingTask.id(), context.getTaskSnapshot().task().id());
            emitter.startWork();
            emitter.requiresAuth();
        };

        try {
            TaskNotCancelableError error = assertThrows(TaskNotCancelableError.class,
                    () -> requestHandler.onCancelTask(new CancelTaskParams(workingTask.id()), NULL_CONTEXT));
            assertTrue(error.getMessage().contains("AUTH_REQUIRED"));
            assertEquals(TaskState.TASK_STATE_AUTH_REQUIRED,
                    taskStore.get(workingTask.id()).status().state());
            assertEquals(List.of(TaskState.TASK_STATE_WORKING, TaskState.TASK_STATE_AUTH_REQUIRED),
                    publishedStatuses.stream().map(update -> update.status().state()).toList(),
                    "cancellation must consume progress before stopping at AUTH_REQUIRED");
            assertFalse(unrelatedWatcher.isClosed(), "the unrelated task watcher must remain open");
            assertEquals(1, queueManager.getActiveChildQueueCount(workingTask.id()),
                    "the cancellation request's child must be cleaned up");
        } finally {
            unrelatedWatcher.close(true);
        }
    }

    @Test
    void cancellingASubscribeToTaskStreamReleasesItsChildQueue() throws Exception {
        Task workingTask = Task.builder()
                .id("task-subscribe-cancel")
                .contextId("ctx-subscribe-cancel")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .history(List.of())
                .artifacts(List.of())
                .build();
        taskStore.save(workingTask, false);
        ServerCallContext context = contextWithEffectiveCard(true);
        CountDownLatch snapshot = new CountDownLatch(1);

        requestHandler.onSubscribeToTask(new TaskIdParams(workingTask.id()), context)
                .subscribe(new Flow.Subscriber<>() {
                    public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                    public void onNext(StreamingEventKind event) { snapshot.countDown(); }
                    public void onError(Throwable throwable) { }
                    public void onComplete() { }
                });
        assertTrue(snapshot.await(5, TimeUnit.SECONDS), "the initial task snapshot");
        assertEquals(1, queueManager.getActiveChildQueueCount(workingTask.id()), "the subscription's child queue");

        context.invokeEventConsumerCancelCallback();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queueManager.getActiveChildQueueCount(workingTask.id()) > 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(0, queueManager.getActiveChildQueueCount(workingTask.id()),
                "a client disconnect must release the subscription's child queue");
    }

    @Test
    void progressOnlyCancellationTimesOutAndCleansUpItsChild() throws Exception {
        Task workingTask = Task.builder()
                .id("task-cancel-progress-only")
                .contextId("ctx-cancel-progress-only")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .history(List.of())
                .artifacts(List.of())
                .build();
        taskStore.save(workingTask, false);
        EventQueue unrelatedWatcher = queueManager.createOrTap(workingTask.id());
        ((DefaultRequestHandler) requestHandler).consumptionCompletionTimeoutSeconds = 1;
        agentExecutorCancel = (context, emitter) -> emitter.startWork();
        ExecutorService cancelExecutor = Executors.newSingleThreadExecutor();
        try {
            Future<Task> cancellation = cancelExecutor.submit(() -> requestHandler.onCancelTask(
                    new CancelTaskParams(workingTask.id()), NULL_CONTEXT));
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> cancellation.get(3, TimeUnit.SECONDS),
                    "progress without a terminal or AUTH_REQUIRED event must not hold cancellation indefinitely");
            assertInstanceOf(InternalError.class, failure.getCause());
            assertFalse(unrelatedWatcher.isClosed());
            assertEquals(1, queueManager.getActiveChildQueueCount(workingTask.id()),
                    "the cancellation child must close after timeout");
        } finally {
            cancelExecutor.shutdownNow();
            unrelatedWatcher.close(true);
        }
    }

    @Test
    void completionWinningCancellationRaceReturnsTheCommittedCompletionOutcome() throws Exception {
        Task workingTask = Task.builder()
                .id("task-cancel-completion-race")
                .contextId("ctx-cancel-race")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .history(List.of())
                .artifacts(List.of())
                .build();
        taskStore.save(workingTask, false);
        CountDownLatch cancelEntered = new CountDownLatch(1);
        CountDownLatch releaseCancel = new CountDownLatch(1);
        CountDownLatch completionPublished = new CountDownLatch(1);
        EventQueue completionProducer = queueManager.createOrTap(workingTask.id());
        mainEventBusProcessor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String taskId, Event event) {
                if (event instanceof TaskStatusUpdateEvent update
                        && update.status().state() == TaskState.TASK_STATE_COMPLETED) {
                    completionPublished.countDown();
                }
            }

            @Override
            public void onTaskFinalized(String taskId) {
            }
        });
        agentExecutorCancel = (context, emitter) -> {
            cancelEntered.countDown();
            try {
                if (!releaseCancel.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting to release cancellation race");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            emitter.cancel();
        };
        ExecutorService cancelExecutor = Executors.newSingleThreadExecutor();
        try {
            Future<Task> cancellation = cancelExecutor.submit(() -> requestHandler.onCancelTask(
                    new CancelTaskParams(workingTask.id()), NULL_CONTEXT));
            assertTrue(cancelEntered.await(5, TimeUnit.SECONDS));

            completionProducer.enqueueEvent(TaskStatusUpdateEvent.builder()
                    .taskId(workingTask.id())
                    .contextId(workingTask.contextId())
                    .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED))
                    .build());
            assertTrue(completionPublished.await(5, TimeUnit.SECONDS));
            Task laterState = Task.builder(taskStore.get(workingTask.id()))
                    .status(new TaskStatus(TaskState.TASK_STATE_FAILED))
                    .build();
            taskStore.save(laterState, false);
            releaseCancel.countDown();

            ExecutionException failure = assertThrows(ExecutionException.class, cancellation::get);
            TaskNotCancelableError outcome = assertInstanceOf(TaskNotCancelableError.class, failure.getCause());
            assertTrue(outcome.getMessage().contains("TASK_STATE_COMPLETED"),
                    "the cancellation result must use the delivered completion snapshot");
            assertEquals(TaskState.TASK_STATE_FAILED,
                    taskStore.get(workingTask.id()).status().state());
            assertEquals(1, queueManager.getActiveChildQueueCount(workingTask.id()),
                    "only the separate completion producer remains subscribed");
        } finally {
            releaseCancel.countDown();
            completionProducer.close(true);
            cancelExecutor.shutdownNow();
        }
    }

    @Test
    void agentExecutorRouterRoutesToTenantSpecificExecutor() throws Exception {
        AgentExecutor tenantExecutor = new AgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                assertEquals("acme", context.getTenant());
                emitter.complete();
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter emitter) {
            }
        };

        requestHandler = buildHandlerWithRouter(tenant -> {
            if ("acme".equals(tenant)) {
                return tenantExecutor;
            }
            return executor;
        });

        MessageSendParams params = MessageSendParams.builder()
                .message(Message.builder()
                        .messageId("msg-tenant")
                        .role(Message.Role.ROLE_USER)
                        .parts(new TextPart("hello"))
                        .build())
                .configuration(DEFAULT_CONFIG)
                .tenant("acme")
                .build();

        EventKind result = requestHandler.onMessageSend(params, NULL_CONTEXT);
        assertInstanceOf(Task.class, result);
        Task task = (Task) result;
        assertEquals(TaskState.TASK_STATE_COMPLETED, task.status().state());
    }

    @Test
    void cancelFlowSetsTenantOnRequestContext() throws Exception {
        AtomicReference<String> capturedTenant = new AtomicReference<>();

        agentExecutorExecute = (context, emitter) -> {
            emitter.startWork();
        };

        MessageSendParams params = MessageSendParams.builder()
                .message(Message.builder()
                        .messageId("msg-cancel-tenant")
                        .role(Message.Role.ROLE_USER)
                        .parts(new TextPart("hello"))
                        .build())
                .configuration(DEFAULT_CONFIG)
                .tenant("acme")
                .build();

        requestHandler.onMessageSend(params, NULL_CONTEXT);
        Task task = taskStore.list(ListTasksParams.builder().build(), NULL_CONTEXT).tasks().get(0);

        agentExecutorCancel = (context, emitter) -> {
            capturedTenant.set(context.getTenant());
            emitter.cancel();
        };

        requestHandler.onCancelTask(new CancelTaskParams(task.id(), "acme", Map.of()), NULL_CONTEXT);
        assertEquals("acme", capturedTenant.get());
    }

    @Test
    void agentExecutorRouterNullTenantFallsBackToDefault() throws Exception {
        AtomicReference<String> capturedTenant = new AtomicReference<>("not-set");

        agentExecutorExecute = (context, emitter) -> {
            capturedTenant.set(context.getTenant());
            emitter.complete();
        };

        requestHandler = buildHandlerWithRouter(tenant -> executor);

        MessageSendParams params = MessageSendParams.builder()
                .message(Message.builder()
                        .messageId("msg-null-tenant")
                        .role(Message.Role.ROLE_USER)
                        .parts(new TextPart("hello"))
                        .build())
                .configuration(DEFAULT_CONFIG)
                .build();

        EventKind result = requestHandler.onMessageSend(params, NULL_CONTEXT);
        assertInstanceOf(Task.class, result);
        assertEquals(TaskState.TASK_STATE_COMPLETED, ((Task) result).status().state());
        assertNull(capturedTenant.get());
    }

    @Test
    void agentExecutorRouterPropagatesUnknownTenantToContext() throws Exception {
        AtomicReference<String> capturedTenant = new AtomicReference<>();

        agentExecutorExecute = (context, emitter) -> {
            capturedTenant.set(context.getTenant());
            emitter.complete();
        };

        requestHandler = buildHandlerWithRouter(tenant -> executor);

        MessageSendParams params = MessageSendParams.builder()
                .message(Message.builder()
                        .messageId("msg-unknown-tenant")
                        .role(Message.Role.ROLE_USER)
                        .parts(new TextPart("hello"))
                        .build())
                .configuration(DEFAULT_CONFIG)
                .tenant("unknown")
                .build();

        EventKind result = requestHandler.onMessageSend(params, NULL_CONTEXT);
        assertInstanceOf(Task.class, result);
        assertEquals(TaskState.TASK_STATE_COMPLETED, ((Task) result).status().state());
        assertEquals("unknown", capturedTenant.get());
    }

    @Test
    void agentExecutorRouterWorksWithStreaming() throws Exception {
        AtomicReference<String> capturedTenant = new AtomicReference<>();

        AgentExecutor tenantExecutor = new AgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                capturedTenant.set(context.getTenant());
                emitter.complete();
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter emitter) {
            }
        };

        requestHandler = buildHandlerWithRouter(tenant -> {
            if ("acme".equals(tenant)) {
                return tenantExecutor;
            }
            return executor;
        });

        MessageSendParams params = MessageSendParams.builder()
                .message(Message.builder()
                        .messageId("msg-stream-tenant")
                        .role(Message.Role.ROLE_USER)
                        .parts(new TextPart("hello"))
                        .build())
                .configuration(MessageSendConfiguration.builder()
                        .returnImmediately(true)
                        .acceptedOutputModes(List.of())
                        .build())
                .tenant("acme")
                .build();

        CountDownLatch streamDone = new CountDownLatch(1);
        ServerCallContext streamContext = contextWithVersion("1.0");
        Flow.Publisher<StreamingEventKind> publisher = requestHandler.onMessageSendStream(params, streamContext);
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(StreamingEventKind item) {
            }

            @Override
            public void onError(Throwable t) {
                streamDone.countDown();
            }

            @Override
            public void onComplete() {
                streamDone.countDown();
            }
        });

        assertTrue(streamDone.await(5, TimeUnit.SECONDS), "Stream should complete");
        assertEquals("acme", capturedTenant.get());
    }

    @Test
    void noRouterUsesDefaultExecutor() throws Exception {
        agentExecutorExecute = (context, emitter) -> {
            emitter.complete();
        };

        MessageSendParams params = MessageSendParams.builder()
                .message(Message.builder()
                        .messageId("msg-no-router")
                        .role(Message.Role.ROLE_USER)
                        .parts(new TextPart("hello"))
                        .build())
                .configuration(DEFAULT_CONFIG)
                .tenant("acme")
                .build();

        EventKind result = requestHandler.onMessageSend(params, NULL_CONTEXT);
        assertInstanceOf(Task.class, result);
        assertEquals(TaskState.TASK_STATE_COMPLETED, ((Task) result).status().state());
    }

    @Test
    void routerResolvedExecutorErrorSetsTaskFailed() throws Exception {
        CountDownLatch executorRan = new CountDownLatch(1);

        AgentExecutor failingExecutor = new AgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                executorRan.countDown();
                emitter.fail();
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter emitter) {
            }
        };

        requestHandler = buildHandlerWithRouter(tenant -> failingExecutor);

        MessageSendParams params = MessageSendParams.builder()
                .message(Message.builder()
                        .messageId("msg-failing")
                        .role(Message.Role.ROLE_USER)
                        .parts(new TextPart("hello"))
                        .build())
                .configuration(DEFAULT_CONFIG)
                .tenant("acme")
                .build();

        EventKind result = requestHandler.onMessageSend(params, NULL_CONTEXT);
        assertInstanceOf(Task.class, result);
        Task task = (Task) result;

        assertTrue(executorRan.await(5, TimeUnit.SECONDS), "Executor should have run");
        // Poll for the async state update instead of a fixed sleep
        Task storedTask = null;
        for (int i = 0; i < 50; i++) {
            storedTask = taskStore.get(task.id());
            if (storedTask != null && storedTask.status().state() == TaskState.TASK_STATE_FAILED) {
                break;
            }
            Thread.sleep(20);
        }
        assertNotNull(storedTask);
        assertEquals(TaskState.TASK_STATE_FAILED, storedTask.status().state());
    }

    /**
     * A blocking call returns to the handler on the agent's first event, and the handler closes the
     * caller's queue as soon as the agent returns. A final event the event bus distributes after that
     * must still reach the queue, which was told to expect it; otherwise the consumer waits out its
     * grace period for it and the call fails or returns late.
     */
    @ParameterizedTest
    @CsvSource({"true", "false"})
    void blockingSendStillReturnsCompletedTaskWhenFinalEventArrivesLate(boolean omitConfiguration) throws Exception {
        AtomicReference<EventQueue> callerQueue = new AtomicReference<>();
        useQueueManager(new InMemoryQueueManager((TaskStateProvider) taskStore, mainEventBus) {
            @Override
            public EventQueue createOrTap(String taskId) {
                EventQueue queue = super.createOrTap(taskId);
                callerQueue.compareAndSet(null, queue);
                return queue;
            }
        });
        AtomicBoolean callerQueueClosedInTime = new AtomicBoolean();
        holdEventsAfterWorkingUntilClosed(callerQueue, callerQueueClosedInTime);
        agentExecutorExecute = (context, emitter) -> {
            emitter.submit();
            emitter.startWork();
            emitter.addArtifact(List.of(new TextPart("answer")), "answer-id", "answer", null);
            emitter.complete();
        };

        MessageSendParams params = blockingParams("msg-blocking-final-event");
        if (omitConfiguration) {
            params = MessageSendParams.builder().message(params.message()).build();
        }
        EventKind result = requestHandler.onMessageSend(params, NULL_CONTEXT);

        assertTrue(callerQueueClosedInTime.get(), "the caller's queue was not closed while the final event was held");
        Task task = assertInstanceOf(Task.class, result);
        assertEquals(TaskState.TASK_STATE_COMPLETED, task.status().state());
        assertEquals(1, task.artifacts().size());
        assertEquals("answer-id", task.artifacts().get(0).artifactId());
        assertEquals("answer", assertInstanceOf(TextPart.class, task.artifacts().get(0).parts().get(0)).text());
    }

    @Test
    void blockingSendWithoutFinalEventReturnsWorkingTaskAndAllowsResubscription() throws Exception {
        agentExecutorExecute = (context, emitter) -> emitter.startWork();

        EventKind result = requestHandler.onMessageSend(blockingParams("msg-fire-and-forget"), NULL_CONTEXT);

        Task task = assertInstanceOf(Task.class, result);
        assertEquals(TaskState.TASK_STATE_WORKING, task.status().state());
        EventQueue resubscribedQueue = queueManager.tap(task.id());
        assertNotNull(resubscribedQueue);
        resubscribedQueue.close();
    }

    private void useQueueManager(InMemoryQueueManager manager) {
        EventQueueUtil.stop(mainEventBusProcessor);
        queueManager = manager;
        mainEventBusProcessor = new MainEventBusProcessor(mainEventBus, taskStore,
                PushNotificationSender.NOOP, queueManager);
        EventQueueUtil.start(mainEventBusProcessor);
        requestHandler = DefaultRequestHandler.builder()
                .agentExecutor(executor)
                .taskStore(taskStore)
                .queueManager(queueManager)
                .pushConfigStore(pushConfigStore)
                .pushNotificationsEnabled(true)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor)
                .eventConsumerExecutor(internalExecutor)
                .authorizationRequired(false)
                .build();
    }

    private void holdEventsAfterWorkingUntilClosed(AtomicReference<EventQueue> callerQueue, AtomicBoolean closedInTime) {
        mainEventBusProcessor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String taskId, Event event) {
                if (event instanceof TaskStatusUpdateEvent statusUpdate
                        && statusUpdate.status().state() == TaskState.TASK_STATE_WORKING) {
                    // Hold the agent's next event in the bus until the handler has closed the caller's queue
                    closedInTime.set(awaitClosed(callerQueue, Duration.ofSeconds(5)));
                }
            }

            @Override
            public void onTaskFinalized(String taskId) {
            }
        });
    }

    private static boolean awaitClosed(AtomicReference<EventQueue> queue, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            EventQueue current = queue.get();
            if (current != null && current.isClosed()) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private static MessageSendParams blockingParams(String messageId) {
        return MessageSendParams.builder()
            .message(Message.builder()
                .messageId(messageId)
                .role(Message.Role.ROLE_USER)
                .parts(new TextPart("hello"))
                .build())
            .configuration(MessageSendConfiguration.builder()
                .returnImmediately(false)
                .acceptedOutputModes(List.of())
                .build())
            .build();
    }

    @Test
    void interruptedTerminalEnqueueStillReportsAgentFailure() throws Exception {
        assertInterruptedTerminalEnqueueReportsError(
                (context, emitter) -> emitter.complete(), InternalError.class, null, true, false);
    }

    @Test
    void interruptedProtocolErrorEnqueueStillReportsAgentFailure() throws Exception {
        CountDownLatch agentReadyToBeInterrupted = new CountDownLatch(1);
        CountDownLatch agentWait = new CountDownLatch(1);
        try {
            assertInterruptedTerminalEnqueueReportsError((context, emitter) -> {
                agentReadyToBeInterrupted.countDown();
                try {
                    agentWait.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new UnsupportedOperationError();
                }
            }, UnsupportedOperationError.class, agentReadyToBeInterrupted, false, true);
        } finally {
            agentWait.countDown();
        }
    }

    private void assertInterruptedTerminalEnqueueReportsError(
            AgentExecutorMethod agentAction,
            Class<? extends A2AError> expectedErrorClass,
            CountDownLatch agentReadyToBeInterrupted,
            boolean interruptBlockedTerminalEnqueue,
            boolean returnImmediately) throws Exception {
        EventQueueUtil.stop(mainEventBusProcessor);
        // The child queue has the same capacity as the main queue, and one processed event can fan out
        // into two child items (the initial user message and the WORKING status). A capacity of 1 lets
        // the child be closed as "full" before the consumer polls, losing the error. Use 2, and have the
        // agent emit a filler artifact so the main queue is still full when the terminal event is enqueued.
        queueManager = new InMemoryQueueManager((TaskStateProvider) taskStore, mainEventBus) {
            @Override
            public EventQueue.EventQueueBuilder createBaseEventQueueBuilder(String taskId) {
                return super.createBaseEventQueueBuilder(taskId).queueSize(2);
            }
        };
        mainEventBusProcessor = new MainEventBusProcessor(mainEventBus, taskStore,
                PushNotificationSender.NOOP, queueManager);
        EventQueueUtil.start(mainEventBusProcessor);

        CountDownLatch workingEventProcessing = new CountDownLatch(1);
        CountDownLatch releaseWorkingEvent = new CountDownLatch(1);
        CountDownLatch releaseErrorEvent = new CountDownLatch(1);
        CountDownLatch failedMutationProcessed = new CountDownLatch(1);
        AtomicReference<TaskStatusUpdateEvent> failedMutation = new AtomicReference<>();
        mainEventBusProcessor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String taskId, Event event) {
                if (event instanceof TaskStatusUpdateEvent statusUpdate
                        && statusUpdate.status().state() == TaskState.TASK_STATE_WORKING) {
                    workingEventProcessing.countDown();
                    try {
                        releaseWorkingEvent.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                } else if (event instanceof TaskStatusUpdateEvent statusUpdate
                        && statusUpdate.status().state() == TaskState.TASK_STATE_FAILED) {
                    failedMutation.set(statusUpdate);
                    failedMutationProcessed.countDown();
                } else if (expectedErrorClass.isInstance(event)) {
                    try {
                        releaseErrorEvent.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            @Override
            public void onTaskFinalized(String taskId) {
            }
        });

        CountDownLatch agentFinished = new CountDownLatch(1);
        AtomicReference<Thread> agentThread = new AtomicReference<>();
        AtomicReference<Boolean> interruptStatusAtPoolReturn = new AtomicReference<>(false);
        Executor recordingExecutor = command -> internalExecutor.execute(() -> {
            try {
                command.run();
            } finally {
                interruptStatusAtPoolReturn.set(Thread.currentThread().isInterrupted());
                Thread.interrupted();
                agentFinished.countDown();
            }
        });
        requestHandler = DefaultRequestHandler.builder()
                .agentExecutor(executor)
                .taskStore(taskStore)
                .queueManager(queueManager)
                .pushConfigStore(pushConfigStore)
                .pushNotificationsEnabled(true)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(recordingExecutor)
                .eventConsumerExecutor(internalExecutor)
                .authorizationRequired(false)
                .build();

        CountDownLatch executorRan = new CountDownLatch(1);
        agentExecutorExecute = (context, emitter) -> {
            agentThread.set(Thread.currentThread());
            executorRan.countDown();
            emitter.startWork();
            emitter.addArtifact(List.of(new TextPart("filler")));
            agentAction.invoke(context, emitter);
        };

        MessageSendParams params = MessageSendParams.builder()
                .message(Message.builder()
                        .messageId("msg-interrupted-terminal-enqueue")
                        .role(Message.Role.ROLE_USER)
                        .parts(new TextPart("hello"))
                        .build())
                .configuration(MessageSendConfiguration.builder()
                        .returnImmediately(returnImmediately)
                        .acceptedOutputModes(List.of())
                        .build())
                .build();

        ExecutorService controller = Executors.newSingleThreadExecutor();
        try {
        Future<Boolean> poolInterruptStatus = controller.submit(() -> {
                assertTrue(workingEventProcessing.await(5, TimeUnit.SECONDS),
                        "Processor should hold the queue capacity after the WORKING event");
                assertTrue(executorRan.await(5, TimeUnit.SECONDS), "Executor should have run");
                Thread worker = agentThread.get();
                assertNotNull(worker);
                if (interruptBlockedTerminalEnqueue) {
                    assertTrue(awaitThreadWaiting(worker, false),
                            "Terminal enqueue should wait while the queue is full");
                } else {
                    assertNotNull(agentReadyToBeInterrupted);
                    assertTrue(agentReadyToBeInterrupted.await(5, TimeUnit.SECONDS),
                            "Agent should be ready to throw the protocol error");
                }

                worker.interrupt();

                assertTrue(awaitThreadWaiting(worker, false),
                        "Error enqueue should wait with the interrupt temporarily cleared");
                releaseWorkingEvent.countDown();
                assertTrue(agentFinished.await(5, TimeUnit.SECONDS), "Agent error reporting should finish");
                return interruptStatusAtPoolReturn.get();
            });

            String taskId = "";
            if (returnImmediately) {
                Task task = assertInstanceOf(Task.class, requestHandler.onMessageSend(params, NULL_CONTEXT));
                taskId = task.id();
            } else {
                assertThrows(expectedErrorClass,
                        () -> requestHandler.onMessageSend(params, NULL_CONTEXT));
            }

            assertTrue(failedMutationProcessed.await(5, TimeUnit.SECONDS),
                    "the canonical FAILED mutation should be processed by the event bus");
            assertNotNull(failedMutation.get());
            if (returnImmediately) {
                Task storedTask = taskStore.get(taskId);
                assertNotNull(storedTask);
                assertEquals(TaskState.TASK_STATE_FAILED, storedTask.status().state());
            }
            assertFalse(poolInterruptStatus.get(5, TimeUnit.SECONDS),
                    "The agent worker should return to the executor pool without an interrupt flag");
        } finally {
            releaseWorkingEvent.countDown();
            releaseErrorEvent.countDown();
            controller.shutdownNow();
        }
    }

    private static boolean awaitThreadWaiting(Thread thread, boolean interrupted) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        do {
            boolean waitingOrAcquiring = thread.getState() == Thread.State.WAITING
                    || Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
                            frame.getClassName().equals("java.util.concurrent.Semaphore")
                                    && (frame.getMethodName().equals("acquire")
                                            || frame.getMethodName().equals("tryAcquire")));
            if (waitingOrAcquiring && thread.isInterrupted() == interrupted) {
                return true;
            }
            TimeUnit.MILLISECONDS.sleep(10);
        } while (System.nanoTime() < deadline);
        return false;
    }

    private DefaultRequestHandler buildHandlerWithRouter(AgentExecutorRouter router) {
        return DefaultRequestHandler.builder()
                .agentExecutor(executor)
                .taskStore(taskStore)
                .queueManager(queueManager)
                .pushConfigStore(pushConfigStore)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor)
                .eventConsumerExecutor(internalExecutor)
                .agentExecutorRouter(router)
                .authorizationRequired(false)
                .build();
    }

    @Test
    void testPushConfigNotStoredWhenPushNotificationsDisabled() throws Exception {
        DefaultRequestHandler handlerNoPush = DefaultRequestHandler.builder()
                .agentExecutor(executor)
                .taskStore(taskStore)
                .queueManager(queueManager)
                .pushConfigStore(pushConfigStore)
                .pushNotificationsEnabled(false)
                .authorizationRequired(false)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor)
                .eventConsumerExecutor(internalExecutor)
                .build();

        agentExecutorExecute = (context, emitter) -> emitter.complete();

        TaskPushNotificationConfig pushConfig = TaskPushNotificationConfig.builder()
                .id("push-disabled-test")
                .url("http://example.com/webhook")
                .build();
        MessageSendConfiguration config = MessageSendConfiguration.builder()
                .returnImmediately(true)
                .acceptedOutputModes(List.of())
                .taskPushNotificationConfig(pushConfig)
                .build();
        MessageSendParams params = MessageSendParams.builder()
                .message(MESSAGE)
                .configuration(config)
                .build();

        EventKind result = handlerNoPush.onMessageSend(params, NULL_CONTEXT);
        assertInstanceOf(Task.class, result);
        Task task = (Task) result;

        assertTrue(pushConfigStore.getInfo(new ListTaskPushNotificationConfigsParams(task.id())).configs().isEmpty(),
                "Push config should not be stored when pushNotificationsEnabled is false");
    }

    @Test
    void testCreatePushNotificationConfigRejectedWhenPushNotificationsDisabled() throws Exception {
        DefaultRequestHandler handlerNoPush = DefaultRequestHandler.builder()
                .agentExecutor(executor)
                .taskStore(taskStore)
                .queueManager(queueManager)
                .pushConfigStore(pushConfigStore)
                .pushNotificationsEnabled(false)
                .authorizationRequired(false)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor)
                .eventConsumerExecutor(internalExecutor)
                .build();

        agentExecutorExecute = (context, emitter) -> emitter.complete();

        EventKind result = handlerNoPush.onMessageSend(
                MessageSendParams.builder().message(MESSAGE).configuration(DEFAULT_CONFIG).build(),
                NULL_CONTEXT);
        assertInstanceOf(Task.class, result);
        Task task = (Task) result;

        TaskPushNotificationConfig pushConfig = TaskPushNotificationConfig.builder()
                .id("cfg-disabled")
                .taskId(task.id())
                .url("http://example.com/webhook")
                .build();

        assertThrows(UnsupportedOperationError.class,
                () -> handlerNoPush.onCreateTaskPushNotificationConfig(pushConfig, NULL_CONTEXT),
                "CreateTaskPushNotificationConfig should throw UnsupportedOperationError when push is disabled");
    }
    @Test
    public void testListTasksFutureTimestampValidation() {
        Instant future = Instant.now().plusSeconds(60);
        ListTasksParams params = ListTasksParams.builder().statusTimestampAfter(future).build();
        InvalidParamsError error = assertThrows(InvalidParamsError.class,
                () -> requestHandler.onListTasks(params, NULL_CONTEXT));
        assertEquals("Invalid params", error.getMessage());
        assertEquals(Map.of("parameter", "statusTimestampAfter", "reason", "Timestamp cannot be in the future"),
                error.getDetails());
    }

}
