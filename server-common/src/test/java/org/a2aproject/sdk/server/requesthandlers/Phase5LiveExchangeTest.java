package org.a2aproject.sdk.server.requesthandlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveInputSession;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.auth.User;
import org.a2aproject.sdk.server.events.EventQueueUtil;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskMutationPlanner;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.PushNotificationNotSupportedError;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class Phase5LiveExchangeTest {

    @Test
    void cursorlessLiveSubscriptionAttachesBeforeItsAuthoritativeSnapshotWithoutOrdinaryRecovery() throws Exception {
        RacingTaskStore store = new RacingTaskStore();
        String taskId = "cursorless-attach-race";
        String contextId = "cursorless-attach-context";
        store.save(Task.builder().id(taskId).contextId(contextId)
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).generation(1).build(), false);
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        ExecutorService eventConsumerPool = Executors.newCachedThreadPool();
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                throw new AssertionError("subscribe-only open must not start an executor");
            }

            @Override
            public void executeLive(RequestContext context,
                    org.a2aproject.sdk.server.tasks.AgentEmitter emitter, LiveInputSession session) {
                throw new AssertionError("subscribe-only open must not start an executor");
            }
        }).taskStore(store).queueManager(queues).mainEventBusProcessor(processor)
                .executor(eventConsumerPool).eventConsumerExecutor(eventConsumerPool)
                .authorizationRequired(false).build();
        EventQueueUtil.start(processor);
        List<Long> observed = new CopyOnWriteArrayList<>();
        CountDownLatch twoGenerationsObserved = new CountDownLatch(2);

        try (LiveRequestExchange exchange = handler.onOpenLiveExchange(
                new ServerCallContext(null, Map.of(), Set.of(), "1.1"))) {
            store.afterNextGet.set(() -> publishStatus(processor, taskId, contextId,
                    TaskState.TASK_STATE_INPUT_REQUIRED));

            LiveOpenResult opened = exchange.open(LiveOpenParams.subscribe(new ObserveTaskParams(taskId, null, null)));
            assertEquals(2, opened.generation(), "the committed race is absorbed into the exact opening baseline");
            assertEquals(2, opened.baseline().generation());

            exchange.observation().subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(StreamingEventKind item) {
                    observed.add(item instanceof Task task ? task.generation()
                            : ((TaskStatusUpdateEvent) item).generation());
                    twoGenerationsObserved.countDown();
                }

                @Override
                public void onError(Throwable throwable) {
                    throw new AssertionError("coordinated live subscription failed", throwable);
                }

                @Override
                public void onComplete() {
                }
            });

            publishStatus(processor, taskId, contextId, TaskState.TASK_STATE_WORKING);
            assertTrue(twoGenerationsObserved.await(5, TimeUnit.SECONDS));
            assertEquals(List.of(2L, 3L), observed,
                    "the exact baseline covers the race and every later generation follows once in order");
        } finally {
            handler.closePublicationReconciler();
            EventQueueUtil.stop(processor);
            eventConsumerPool.shutdownNow();
        }
    }

    @Test
    void existingTaskInputRequiresReadAuthorizationBeforeObservationOrMutation() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        String taskId = "write-without-read";
        String contextId = "write-without-read-context";
        Task task = Task.builder().id(taskId).contextId(contextId)
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).generation(1).build();
        store.save(task, false);
        InMemoryPushNotificationConfigStore configs = new InMemoryPushNotificationConfigStore();
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        AtomicInteger writeChecks = new AtomicInteger();
        AtomicInteger subscribeReadChecks = new AtomicInteger();
        AtomicInteger executorStarts = new AtomicInteger();
        TaskAuthorizationProvider authorization = new TaskAuthorizationProvider() {
            @Override
            public boolean checkRead(ServerCallContext context, String id, TaskOperation operation) {
                if (operation == TaskOperation.SUBSCRIBE_TO_TASK) {
                    subscribeReadChecks.incrementAndGet();
                    return false;
                }
                return true;
            }

            @Override
            public boolean checkWrite(ServerCallContext context, String id, TaskOperation operation) {
                writeChecks.incrementAndGet();
                return true;
            }

            @Override
            public boolean checkCreate(ServerCallContext context, TaskOperation operation) {
                return true;
            }

            @Override
            public boolean isTaskRecorded(String id) {
                return true;
            }

            @Override
            public void recordOwnership(ServerCallContext context, String id, TaskOperation operation) {
                throw new AssertionError("existing-task input must not record ownership");
            }
        };
        LiveAgentExecutor executor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                executorStarts.incrementAndGet();
            }

            @Override
            public void executeLive(RequestContext context,
                    org.a2aproject.sdk.server.tasks.AgentEmitter emitter, LiveInputSession session) {
                executorStarts.incrementAndGet();
            }
        };
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(executor).taskStore(store)
                .queueManager(queues).pushConfigStore(configs).mainEventBusProcessor(processor)
                .authorizationProvider(authorization).executor(Runnable::run).eventConsumerExecutor(Runnable::run)
                .build();
        ServerCallContext context = new ServerCallContext(null, Map.of(), Set.of(), "1.1");
        TaskPushNotificationConfig inline = TaskPushNotificationConfig.builder().id("must-not-enroll")
                .taskId(taskId).url("https://example.test/hook").build();
        SendInputParams input = SendInputParams.builder().message(Message.builder().taskId(taskId)
                .contextId(contextId).messageId("write-only-input").role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart("denied"))).build())
                .configuration(MessageSendConfiguration.builder().taskPushNotificationConfig(inline).build()).build();

        try (LiveRequestExchange exchange = handler.onOpenLiveExchange(context)) {
            assertThrows(TaskNotFoundError.class, () -> exchange.open(LiveOpenParams.input(input)));
            assertFalse(exchange.isBound());
            assertEquals(1, writeChecks.get(), "write is allowed by the test policy");
            assertEquals(1, subscribeReadChecks.get(), "opening the baseline requires subscribe read access");
            assertEquals(task, store.get(taskId));
            assertEquals(1, store.list(new ListTasksParams(), null).tasks().size(),
                    "the denied opener does not materialize another task");
            assertEquals(-1, queues.getActiveChildQueueCount(taskId), "authorization fails before queue attachment");
            assertEquals(0, bus.size(), "authorization fails before publication");
            assertTrue(configs.getInfo(new ListTaskPushNotificationConfigsParams(taskId)).configs().isEmpty());
            assertEquals(0, executorStarts.get());
        } finally {
            handler.closePublicationReconciler();
        }
    }

    @Test
    void liveExchangeIsRejectedForLegacyProtocolVersionsBeforeSideEffects() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        AtomicInteger executorStarts = new AtomicInteger();
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                executorStarts.incrementAndGet();
            }

            @Override
            public void executeLive(RequestContext context,
                    org.a2aproject.sdk.server.tasks.AgentEmitter emitter, LiveInputSession session) {
                executorStarts.incrementAndGet();
            }
        }).taskStore(store).queueManager(queues).pushConfigStore(new InMemoryPushNotificationConfigStore())
                .mainEventBusProcessor(processor).executor(Runnable::run).eventConsumerExecutor(Runnable::run)
                .authorizationRequired(false).build();

        try {
            for (String version : List.of("0.3", "1.0")) {
                ServerCallContext context = new ServerCallContext(null, Map.of(), Set.of(), version);
                assertThrows(UnsupportedOperationError.class, () -> handler.onOpenLiveExchange(context), version);
            }
            assertEquals(0, store.list(new ListTasksParams(), null).tasks().size());
            assertEquals(0, bus.size());
            assertEquals(0, executorStarts.get());
        } finally {
            handler.closePublicationReconciler();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void confirmedOpeningCommitSurvivesOwnershipFailureAndRecoversWithoutExecutorOrDuplicateInput(
            boolean uncheckedOwnershipFailure) throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        AtomicInteger ownershipAttempts = new AtomicInteger();
        AtomicInteger executorStarts = new AtomicInteger();
        TaskAuthorizationProvider authorization = new TaskAuthorizationProvider() {
            @Override
            public boolean checkRead(ServerCallContext context, String taskId, TaskOperation operation) {
                return true;
            }

            @Override
            public boolean checkWrite(ServerCallContext context, String taskId, TaskOperation operation) {
                return true;
            }

            @Override
            public boolean checkCreate(ServerCallContext context, TaskOperation operation) {
                return true;
            }

            @Override
            public boolean isTaskRecorded(String taskId) {
                return false;
            }

            @Override
            public void recordOwnership(ServerCallContext context, String taskId, TaskOperation operation) {
                ownershipAttempts.incrementAndGet();
                if (uncheckedOwnershipFailure) {
                    throw new IllegalStateException("ownership repository unavailable");
                }
                throw new TaskNotFoundError();
            }
        };
        LiveAgentExecutor executor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                executorStarts.incrementAndGet();
            }

            @Override
            public void executeLive(RequestContext context,
                    org.a2aproject.sdk.server.tasks.AgentEmitter emitter, LiveInputSession session) {
                executorStarts.incrementAndGet();
            }
        };
        ExecutorService eventConsumerPool = Executors.newCachedThreadPool();
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(executor).taskStore(store)
                .queueManager(queues).pushConfigStore(new InMemoryPushNotificationConfigStore())
                .mainEventBusProcessor(processor).authorizationProvider(authorization).executor(Runnable::run)
                .eventConsumerExecutor(eventConsumerPool).build();
        EventQueueUtil.start(processor);
        ServerCallContext context = new ServerCallContext(null, Map.of(), Set.of(), "1.1");
        SendInputParams input = SendInputParams.builder().message(userMessage("ownership recording failure")).build();

        try (LiveRequestExchange exchange = handler.onOpenLiveExchange(context)) {
            LiveOpenResult opened = exchange.open(LiveOpenParams.input(input));
            assertTrue(exchange.isBound(), "a confirmed opening remains bound despite the ownership-store failure");
            assertEquals(1, opened.generation(), "the caller receives the confirmed opening commit generation");
            assertEquals(1, ownershipAttempts.get());
            assertEquals(0, executorStarts.get(), "unowned work is never dispatched");
            assertThrows(UnsupportedOperationError.class, () -> exchange.open(LiveOpenParams.input(input)),
                    "a retry on the bound exchange cannot replay the opening input");

            List<StreamingEventKind> observed = new CopyOnWriteArrayList<>();
            CountDownLatch observationCompleted = new CountDownLatch(1);
            exchange.observation().subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(StreamingEventKind event) {
                    observed.add(event);
                }

                @Override
                public void onError(Throwable throwable) {
                    throw new AssertionError("the committed opening observation should remain usable", throwable);
                }

                @Override
                public void onComplete() {
                    observationCompleted.countDown();
                }
            });
            assertTrue(observationCompleted.await(5, TimeUnit.SECONDS),
                    "fail-closed recovery publishes the terminal event and completes the observation");
            assertEquals(2, observed.size());
            assertEquals(1, ((Task) observed.get(0)).generation(), "the opening baseline is observed first");
            TaskStatusUpdateEvent terminal = assertInstanceOf(TaskStatusUpdateEvent.class, observed.get(1));
            assertEquals(2, terminal.generation());
            assertEquals(TaskState.TASK_STATE_FAILED, terminal.status().state());

            Task recovered = store.get(opened.taskId());
            assertEquals(2, recovered.generation(), "fail-closed recovery follows the confirmed input batch");
            assertEquals(TaskState.TASK_STATE_FAILED, recovered.status().state());
            assertEquals(1, recovered.history().size(), "the opening input was persisted exactly once");
            assertEquals(1, store.list(new ListTasksParams(), null).tasks().size());
        } finally {
            handler.closePublicationReconciler();
            EventQueueUtil.stop(processor);
            eventConsumerPool.shutdownNow();
        }
    }

    @Test
    void openingSnapshotAtConfirmedGenerationPrecedesLaterExecutorEventsExactlyOnce() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        ExecutorService agentExecutorPool = Executors.newSingleThreadExecutor();
        ExecutorService eventConsumerPool = Executors.newCachedThreadPool();
        ExecutorService observationDeliveryPool = Executors.newSingleThreadExecutor();
        CountDownLatch openingSnapshotDelivered = new CountDownLatch(1);
        CountDownLatch releaseOpeningSnapshot = new CountDownLatch(1);
        CountDownLatch laterEventsCommitted = new CountDownLatch(1);
        CountDownLatch observationCompleted = new CountDownLatch(1);
        LiveAgentExecutor liveExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                throw new AssertionError("live opener must not invoke the legacy executor entry point");
            }

            @Override
            public void executeLive(RequestContext context,
                    org.a2aproject.sdk.server.tasks.AgentEmitter emitter, LiveInputSession session) {
                session.markReady();
                await(openingSnapshotDelivered);
                emitter.updateStatus(TaskState.TASK_STATE_WORKING, null);
                emitter.complete();
                awaitTaskGeneration(store, context.getTaskId(), 3);
                laterEventsCommitted.countDown();
            }
        };
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(liveExecutor).taskStore(store)
                .queueManager(queues).pushConfigStore(new InMemoryPushNotificationConfigStore())
                .mainEventBusProcessor(processor).executor(agentExecutorPool).eventConsumerExecutor(eventConsumerPool)
                .authorizationRequired(false).build();
        EventQueueUtil.start(processor);
        ServerCallContext context = new ServerCallContext(null, Map.of(), Set.of(), "1.1");
        List<StreamingEventKind> observed = new CopyOnWriteArrayList<>();

        try (LiveRequestExchange exchange = handler.onOpenLiveExchange(context)) {
            LiveOpenResult opened = exchange.open(LiveOpenParams.input(SendInputParams.builder()
                    .message(Message.builder().messageId("opening").role(Message.Role.ROLE_USER)
                            .parts(List.of(new TextPart("opening input"))).build())
                    .configuration(MessageSendConfiguration.builder().historyLength(0).timelineLength(0).build())
                    .build()));
            assertTrue(exchange.isBound());
            assertEquals(opened.taskId(), opened.baseline().id());
            assertEquals(1, opened.baseline().generation());
            assertTrue(opened.baseline().history().isEmpty(), "the baseline uses the caller's history window");
            assertEquals(1, store.get(opened.taskId()).history().size(), "the authoritative opening Task is intact");

            CompletableFuture<Void> observationDelivery = CompletableFuture.runAsync(() ->
                    exchange.observation().subscribe(new Flow.Subscriber<>() {
                        @Override
                        public void onSubscribe(Flow.Subscription subscription) {
                            subscription.request(Long.MAX_VALUE);
                        }

                        @Override
                        public void onNext(StreamingEventKind item) {
                            observed.add(item);
                            if (item instanceof Task task) {
                                openingSnapshotDelivered.countDown();
                                await(releaseOpeningSnapshot);
                            }
                        }

                        @Override
                        public void onError(Throwable throwable) {
                            throw new AssertionError("opening observation unexpectedly failed", throwable);
                        }

                        @Override
                        public void onComplete() {
                            observationCompleted.countDown();
                        }
                    }), observationDeliveryPool);

            assertTrue(openingSnapshotDelivered.await(3, TimeUnit.SECONDS));
            assertTrue(laterEventsCommitted.await(5, TimeUnit.SECONDS),
                    "the executor commits G+1 and terminal output while delivery of the opening snapshot is held");
            assertEquals(3, store.get(opened.taskId()).generation());
            releaseOpeningSnapshot.countDown();
            assertTrue(observationCompleted.await(5, TimeUnit.SECONDS));
            observationDelivery.get(5, TimeUnit.SECONDS);

            assertEquals(List.of(1L, 2L, 3L), observed.stream().map(event -> {
                if (event instanceof Task task) {
                    return task.generation();
                }
                return ((TaskStatusUpdateEvent) event).generation();
            }).toList());
            assertEquals(TaskState.TASK_STATE_WORKING,
                    ((TaskStatusUpdateEvent) observed.get(1)).status().state());
            assertEquals(TaskState.TASK_STATE_COMPLETED,
                    ((TaskStatusUpdateEvent) observed.get(2)).status().state());
            assertInstanceOf(Task.class, observed.get(0));
            assertEquals(opened.baseline(), observed.get(0),
                    "the first observation is the caller-projected snapshot from the confirmed opening batch");
            assertEquals(3, observed.size(),
                    "the opening baseline and each post-baseline event must appear exactly once");
        } finally {
            releaseOpeningSnapshot.countDown();
            handler.closePublicationReconciler();
            EventQueueUtil.stop(processor);
            agentExecutorPool.shutdownNow();
            eventConsumerPool.shutdownNow();
            observationDeliveryPool.shutdownNow();
        }
    }

    @Test
    void rejectedInlineConfigOpenerReleasesBarrierAndExchangeCanAcceptAValidOpener() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        InMemoryPushNotificationConfigStore configs = new InMemoryPushNotificationConfigStore();
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        ExecutorService agentPool = Executors.newSingleThreadExecutor();
        ExecutorService eventConsumerPool = Executors.newCachedThreadPool();
        CountDownLatch executorStarted = new CountDownLatch(1);
        CountDownLatch allowExecutorExit = new CountDownLatch(1);
        LiveAgentExecutor liveExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                throw new AssertionError("live opening must use the live executor entry point");
            }

            @Override
            public void executeLive(RequestContext context,
                    org.a2aproject.sdk.server.tasks.AgentEmitter emitter, LiveInputSession session) {
                session.markReady();
                executorStarted.countDown();
                await(allowExecutorExit);
            }
        };
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(liveExecutor).taskStore(store)
                .queueManager(queues).pushConfigStore(configs).mainEventBusProcessor(processor)
                .executor(agentPool).eventConsumerExecutor(eventConsumerPool).authorizationRequired(false).build();
        EventQueueUtil.start(processor);
        ServerCallContext context = new ServerCallContext(null, Map.of(), Set.of(), "1.1");
        TaskPushNotificationConfig inline = TaskPushNotificationConfig.builder().id("inline")
                .taskId("provisional-id").url("https://example.test/hook").build();
        SendInputParams rejectedInput = SendInputParams.builder()
                .message(userMessage("rejected inline opener"))
                .configuration(MessageSendConfiguration.builder().taskPushNotificationConfig(inline).build()).build();

        try (LiveRequestExchange exchange = handler.onOpenLiveExchange(context)) {
            assertThrows(UnsupportedOperationError.class,
                    () -> exchange.open(LiveOpenParams.input(rejectedInput)));
            assertFalse(exchange.isBound());
            assertEquals(0, store.list(new ListTasksParams(), null).tasks().size());
            assertEquals(-1, queues.getActiveChildQueueCount("provisional-id"),
                    "rejected opener did not leave a provisional task queue behind");
            assertTrue(configs.getInfo(new ListTaskPushNotificationConfigsParams("provisional-id"))
                    .configs().isEmpty());

            LiveOpenResult opened = exchange.open(LiveOpenParams.input(SendInputParams.builder()
                    .message(userMessage("valid opener")).build()));
            assertTrue(exchange.isBound());
            assertTrue(executorStarted.await(5, TimeUnit.SECONDS));
            assertEquals(1, store.list(new ListTasksParams(), null).tasks().size());
            assertTrue(configs.getInfo(new ListTaskPushNotificationConfigsParams(opened.taskId()))
                    .configs().isEmpty());
        } finally {
            allowExecutorExit.countDown();
            handler.closePublicationReconciler();
            EventQueueUtil.stop(processor);
            agentPool.shutdownNow();
            eventConsumerPool.shutdownNow();
        }
    }

    @Test
    void malformedAndUnauthorizedOpenersHaveNoTaskOrWebhookEffects() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        InMemoryPushNotificationConfigStore configs = new InMemoryPushNotificationConfigStore();
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        AtomicBoolean allowCreate = new AtomicBoolean(false);
        TaskAuthorizationProvider authorization = new TaskAuthorizationProvider() {
            @Override
            public boolean checkRead(ServerCallContext context, String taskId, TaskOperation operation) {
                return true;
            }

            @Override
            public boolean checkWrite(ServerCallContext context, String taskId, TaskOperation operation) {
                return true;
            }

            @Override
            public boolean checkCreate(ServerCallContext context, TaskOperation operation) {
                return allowCreate.get();
            }

            @Override
            public boolean isTaskRecorded(String taskId) {
                return true;
            }

            @Override
            public void recordOwnership(ServerCallContext context, String taskId, TaskOperation operation) {
                throw new AssertionError("a rejected opener must not record ownership");
            }
        };
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                throw new AssertionError("invalid openers must not start an executor");
            }

            @Override
            public void executeLive(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter,
                    LiveInputSession session) {
                throw new AssertionError("invalid openers must not start an executor");
            }
        }).taskStore(store).queueManager(queues).pushConfigStore(configs).mainEventBusProcessor(processor)
                .authorizationProvider(authorization).executor(Runnable::run).eventConsumerExecutor(Runnable::run).build();
        ServerCallContext context = new ServerCallContext(null, Map.of(), Set.of(), "1.1");

        try (LiveRequestExchange exchange = handler.onOpenLiveExchange(context)) {
            SendInputParams malformed = SendInputParams.builder().message(Message.builder()
                    .messageId("wrong-role").role(Message.Role.ROLE_AGENT)
                    .parts(List.of(new TextPart("bad"))).build()).build();
            assertThrows(InvalidParamsError.class, () -> exchange.open(LiveOpenParams.input(malformed)));
            assertThrows(TaskNotFoundError.class,
                    () -> exchange.open(LiveOpenParams.input(SendInputParams.builder()
                            .message(userMessage("unauthorized")).build())));
            assertFalse(exchange.isBound());
            assertEquals(0, store.list(new ListTasksParams(), null).tasks().size());
            assertTrue(configs.getInfo(new ListTaskPushNotificationConfigsParams("no-task")).configs().isEmpty());
        } finally {
            handler.closePublicationReconciler();
        }
    }

    @Test
    void existingTaskInputRequiresMatchingIdentityAndReadyLiveOwner() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = Task.builder().id("existing-input").contextId("existing-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .history(List.of()).generation(1).build();
        store.save(task, false);
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        LiveAgentExecutor liveExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                throw new AssertionError("existing-task input must not start a second executor");
            }

            @Override
            public void executeLive(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter,
                    LiveInputSession session) {
                throw new AssertionError("existing-task input must not start a second executor");
            }
        };
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(liveExecutor)
                .taskStore(store).queueManager(queues).mainEventBusProcessor(processor).authorizationRequired(false)
                .executor(Runnable::run).eventConsumerExecutor(Runnable::run).build();
        ServerCallContext context = new ServerCallContext(null, Map.of(), Set.of(), "1.1");

        try (LiveRequestExchange subscriber = handler.onOpenLiveExchange(context)) {
            LiveOpenResult result = subscriber.open(LiveOpenParams.subscribe(new ObserveTaskParams(task.id(), null,
                    null)));
            assertEquals(1, result.baseline().generation());
            assertFalse(handler.isReadyLiveExecutorOwner(task.id()), "subscription-only attachment starts no executor");
        }
        try (LiveRequestExchange wrongIdentity = handler.onOpenLiveExchange(context)) {
            SendInputParams wrong = SendInputParams.builder().message(Message.builder()
                    .taskId(task.id()).contextId("different-context").messageId("wrong-context")
                    .role(Message.Role.ROLE_USER).parts(List.of(new TextPart("wrong context"))).build()).build();
            assertThrows(InvalidParamsError.class, () -> wrongIdentity.open(LiveOpenParams.input(wrong)));
            assertEquals(1, store.get(task.id()).generation());
            assertEquals(0, queues.getActiveChildQueueCount(task.id()));
        }
        try (LiveRequestExchange noOwner = handler.onOpenLiveExchange(context)) {
            SendInputParams valid = SendInputParams.builder().message(Message.builder()
                    .taskId(task.id()).contextId(task.contextId()).messageId("no-owner")
                    .role(Message.Role.ROLE_USER).parts(List.of(new TextPart("no owner"))).build()).build();
            assertThrows(UnsupportedOperationError.class,
                    () -> noOwner.open(LiveOpenParams.input(valid)));
            assertFalse(noOwner.isBound());
            assertEquals(1, store.get(task.id()).generation());
            assertEquals(0, queues.getActiveChildQueueCount(task.id()));
        }
        LiveExecutorRegistry.Lease owner = handler.reserveLiveExecutor(task.id(), liveExecutor,
                new RequestContext.Builder().setTaskId(task.id()).setContextId(task.contextId()).build());
        owner.session().markReady();
        EventQueueUtil.start(processor);
        try (LiveRequestExchange accepted = handler.onOpenLiveExchange(context)) {
            SendInputParams firstInput = SendInputParams.builder().message(Message.builder()
                    .taskId(task.id()).contextId(task.contextId()).messageId("accepted-first")
                    .role(Message.Role.ROLE_USER).parts(List.of(new TextPart("first"))).build()).build();
            LiveOpenResult opened = accepted.open(LiveOpenParams.input(firstInput));
            assertEquals(2, opened.generation());
            assertEquals(new LiveInput.BatchRange(2, 2),
                    new LiveInput.BatchRange(opened.firstGeneration(), opened.lastGeneration()));
            assertEquals(2, store.get(task.id()).generation());

            SendInputParams secondInput = SendInputParams.builder().message(Message.builder()
                    .taskId(task.id()).contextId(task.contextId()).messageId("accepted-second")
                    .role(Message.Role.ROLE_USER).parts(List.of(new TextPart("second"))).build()).build();
            LiveAcceptanceResult acceptedAgain = accepted.submitInput(secondInput);
            assertEquals(3, acceptedAgain.snapshot().generation());
            assertEquals(new LiveInput.BatchRange(3, 3), acceptedAgain.batchRange());
            assertEquals(3, store.get(task.id()).generation());
            assertTrue(handler.isReadyLiveExecutorOwner(task.id()));
        } finally {
            EventQueueUtil.stop(processor);
        }
        handler.closePublicationReconciler();
    }

    @Test
    void shortInputUsesItsOwnWriteContextAndLeavesDeniedExchangeUsable() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = Task.builder().id("short-auth-task").contextId("short-auth-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .history(List.of()).generation(1).build();
        store.save(task, false);
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        AtomicBoolean openerWriteAllowed = new AtomicBoolean(true);
        List<String> checkedWritePrincipals = new CopyOnWriteArrayList<>();
        TaskAuthorizationProvider authorization = new TaskAuthorizationProvider() {
            @Override
            public boolean checkRead(ServerCallContext context, String taskId, TaskOperation operation) {
                return true;
            }

            @Override
            public boolean checkWrite(ServerCallContext context, String taskId, TaskOperation operation) {
                String principal = Objects.requireNonNull(context.getUser()).getUsername();
                checkedWritePrincipals.add(principal);
                return switch (principal) {
                    case "opener" -> openerWriteAllowed.get();
                    case "short-reader" -> false;
                    case "short-writer" -> true;
                    default -> false;
                };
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
                throw new AssertionError("existing-task short input must not record ownership");
            }
        };
        LiveAgentExecutor liveExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                throw new AssertionError("existing-task input must not start another executor");
            }

            @Override
            public void executeLive(RequestContext context,
                    org.a2aproject.sdk.server.tasks.AgentEmitter emitter, LiveInputSession session) {
                throw new AssertionError("existing-task input must not start another executor");
            }
        };
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(liveExecutor)
                .taskStore(store).queueManager(queues).mainEventBusProcessor(processor)
                .authorizationProvider(authorization).executor(Runnable::run).eventConsumerExecutor(Runnable::run)
                .build();
        ServerCallContext openerContext = liveContext("opener");
        ServerCallContext readOnlyContext = liveContext("short-reader");
        ServerCallContext writerContext = liveContext("short-writer");
        LiveExecutorRegistry.Lease owner = handler.reserveLiveExecutor(task.id(), liveExecutor,
                new RequestContext.Builder().setTaskId(task.id()).setContextId(task.contextId()).build());
        owner.session().markReady();
        EventQueueUtil.start(processor);

        try (LiveRequestExchange exchange = handler.onOpenLiveExchange(openerContext)) {
            LiveOpenResult opened = exchange.open(
                    LiveOpenParams.subscribe(new ObserveTaskParams(task.id(), null, null)));
            assertEquals(1, opened.generation());
            assertTrue(exchange.isBound());
            CompletableFuture<java.util.Optional<LiveInput>> pendingRead =
                    owner.session().read().toCompletableFuture();

            SendInputParams deniedInput = liveInput(task, "denied-short-input");
            assertThrows(TaskNotFoundError.class, () -> exchange.submitInput(deniedInput, readOnlyContext));

            Task unchanged = store.get(task.id());
            assertEquals(1, unchanged.generation());
            assertTrue(unchanged.history().isEmpty());
            assertFalse(pendingRead.isDone(), "a write-denied input must not be admitted to the live mailbox");
            assertTrue(exchange.isBound(), "a rejected short input must not close its exchange");
            assertTrue(exchange.observation() != null);

            // The old one-argument behavior remains tied to the opener context.
            openerWriteAllowed.set(false);
            SendInputParams acceptedInput = liveInput(task, "accepted-short-input");
            LiveAcceptanceResult accepted = exchange.submitInput(acceptedInput, writerContext);
            assertEquals(new LiveInput.BatchRange(2, 2), accepted.batchRange());
            Task committed = store.get(task.id());
            assertEquals(2, committed.generation());
            assertEquals(1, committed.history().size());
            assertEquals("accepted-short-input", committed.history().get(0).messageId());
            LiveInput delivered = pendingRead.get(5, TimeUnit.SECONDS).orElseThrow();
            assertEquals("accepted-short-input", delivered.input().message().messageId());
            assertTrue(exchange.isBound());

            assertThrows(TaskNotFoundError.class,
                    () -> exchange.submitInput(liveInput(task, "legacy-opener-context")));
            assertEquals(2, store.get(task.id()).generation());
            assertEquals(1, store.get(task.id()).history().size());
            assertEquals(List.of("short-reader", "short-writer", "opener"), checkedWritePrincipals);
        } finally {
            handler.closePublicationReconciler();
            EventQueueUtil.stop(processor);
        }
    }

    @Test
    void oldOnlyLiveExchangeFailsClosedForContextAwareSubmission() {
        LiveRequestExchange oldOnly = new LiveRequestExchange() {
            @Override
            public LiveOpenResult open(LiveOpenParams opener) {
                throw new UnsupportedOperationError();
            }

            @Override
            public LiveAcceptanceResult submitInput(SendInputParams input) {
                throw new AssertionError("context-aware submission must not fall back to the legacy method");
            }

            @Override
            public Flow.Publisher<StreamingEventKind> observation() {
                return subscriber -> {};
            }

            @Override
            public boolean isBound() {
                return true;
            }

            @Override
            public void close() {}
        };

        assertThrows(UnsupportedOperationError.class,
                () -> oldOnly.submitInput(liveInput(
                        Task.builder().id("task").contextId("context")
                                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build(), "input"),
                        liveContext("short-writer")));
    }

    @Test
    void closingExchangeDetachesObservationWhileItsExecutorContinues() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        ExecutorService agentPool = Executors.newSingleThreadExecutor();
        ExecutorService eventConsumerPool = Executors.newCachedThreadPool();
        CountDownLatch executorStarted = new CountDownLatch(1);
        CountDownLatch allowExecutorExit = new CountDownLatch(1);
        CountDownLatch executorExited = new CountDownLatch(1);
        LiveAgentExecutor liveExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                throw new AssertionError("live opening must use the live executor entry point");
            }

            @Override
            public void executeLive(RequestContext context,
                    org.a2aproject.sdk.server.tasks.AgentEmitter emitter, LiveInputSession session) {
                session.markReady();
                executorStarted.countDown();
                await(allowExecutorExit);
                executorExited.countDown();
            }
        };
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(liveExecutor).taskStore(store)
                .queueManager(queues).pushConfigStore(new InMemoryPushNotificationConfigStore())
                .mainEventBusProcessor(processor).executor(agentPool).eventConsumerExecutor(eventConsumerPool)
                .authorizationRequired(false).build();
        EventQueueUtil.start(processor);
        ServerCallContext context = new ServerCallContext(null, Map.of(), Set.of(), "1.1");

        try (LiveRequestExchange exchange = handler.onOpenLiveExchange(context)) {
            LiveOpenResult opened = exchange.open(LiveOpenParams.input(SendInputParams.builder()
                    .message(userMessage("separate lifetimes")).build()));
            assertTrue(executorStarted.await(5, TimeUnit.SECONDS));
            int queuesWhileOpen = queues.getActiveChildQueueCount(opened.taskId());
            exchange.close();
            int queuesAfterExchangeClose = queues.getActiveChildQueueCount(opened.taskId());
            assertEquals(queuesWhileOpen - 1, queuesAfterExchangeClose,
                    "closing the exchange detaches its observation queue only");
            assertEquals(1, allowExecutorExit.getCount(), "the executor remains live after exchange close");
            assertTrue(handler.isAgentExecutionTracked(opened.taskId()));
            allowExecutorExit.countDown();
            assertTrue(executorExited.await(5, TimeUnit.SECONDS));
        } finally {
            allowExecutorExit.countDown();
            handler.closePublicationReconciler();
            EventQueueUtil.stop(processor);
            agentPool.shutdownNow();
            eventConsumerPool.shutdownNow();
        }
    }

    /**
     * The existing embedded push-config contract also governs live openers: a disabled runtime flag or a
     * card without the push-notifications capability rejects an inline config before any side effect.
     * The two disabling conditions alternate with the parameter: the capability advertised but the
     * runtime flag disabled, or the flag enabled without the advertised capability.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inlinePushConfigOpenerIsRejectedByTheExistingContractBeforeAnyLiveSideEffect(
            boolean capabilityAdvertised) throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        InMemoryPushNotificationConfigStore configs = new InMemoryPushNotificationConfigStore();
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        ExecutorService agentPool = Executors.newSingleThreadExecutor();
        ExecutorService eventConsumerPool = Executors.newCachedThreadPool();
        CountDownLatch executorStarted = new CountDownLatch(1);
        CountDownLatch allowExecutorExit = new CountDownLatch(1);
        LiveAgentExecutor liveExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                throw new AssertionError("a rejected opener must not start an executor");
            }

            @Override
            public void executeLive(RequestContext context,
                    org.a2aproject.sdk.server.tasks.AgentEmitter emitter, LiveInputSession session) {
                session.markReady();
                executorStarted.countDown();
                await(allowExecutorExit);
            }
        };
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(liveExecutor)
                .taskStore(store).queueManager(queues).pushConfigStore(configs).mainEventBusProcessor(processor)
                .executor(agentPool).eventConsumerExecutor(eventConsumerPool).authorizationRequired(false)
                .pushNotificationsEnabled(!capabilityAdvertised).build();
        EventQueueUtil.start(processor);
        ServerCallContext context = new ServerCallContext(null, Map.of(), Set.of(), "1.1");
        context.attachEffectiveAgentCard(null, agentCard(capabilityAdvertised));
        TaskPushNotificationConfig inline = TaskPushNotificationConfig.builder().id("inline-opener")
                .taskId("provisional-id").url("https://example.test/hook").build();
        SendInputParams rejected = SendInputParams.builder().message(userMessage("rejected by contract"))
                .configuration(MessageSendConfiguration.builder().taskPushNotificationConfig(inline).build())
                .build();

        try (LiveRequestExchange exchange = handler.onOpenLiveExchange(context)) {
            assertThrows(PushNotificationNotSupportedError.class,
                    () -> exchange.open(LiveOpenParams.input(rejected)));
            assertFalse(exchange.isBound());
            assertEquals(0, store.list(new ListTasksParams(), null).tasks().size());
            assertEquals(-1, queues.getActiveChildQueueCount("provisional-id"),
                    "the rejected opener reserved no provisional queue");
            assertTrue(configs.getInfo(new ListTaskPushNotificationConfigsParams("provisional-id"))
                    .configs().isEmpty());

            LiveOpenResult opened = exchange.open(LiveOpenParams.input(SendInputParams.builder()
                    .message(userMessage("valid opener without inline config")).build()));
            assertTrue(exchange.isBound());
            assertTrue(executorStarted.await(5, TimeUnit.SECONDS));
            assertEquals(1, store.list(new ListTasksParams(), null).tasks().size());
            assertTrue(configs.getInfo(new ListTaskPushNotificationConfigsParams(opened.taskId()))
                    .configs().isEmpty());
        } finally {
            allowExecutorExit.countDown();
            handler.closePublicationReconciler();
            EventQueueUtil.stop(processor);
            agentPool.shutdownNow();
            eventConsumerPool.shutdownNow();
        }
    }

    @Test
    void subsequentInlinePushConfigIsRejectedByTheExistingContractBeforeAnyLiveSideEffect() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = Task.builder().id("contract-subsequent").contextId("contract-subsequent-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).generation(1).build();
        store.save(task, false);
        InMemoryPushNotificationConfigStore configs = new InMemoryPushNotificationConfigStore();
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        LiveAgentExecutor liveExecutor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                throw new AssertionError("existing-task input must not start another executor");
            }

            @Override
            public void executeLive(RequestContext context,
                    org.a2aproject.sdk.server.tasks.AgentEmitter emitter, LiveInputSession session) {
                session.markReady();
            }
        };
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(liveExecutor)
                .taskStore(store).queueManager(queues).pushConfigStore(configs).mainEventBusProcessor(processor)
                .authorizationRequired(false).executor(Runnable::run).eventConsumerExecutor(Runnable::run)
                .pushNotificationsEnabled(false).build();
        LiveExecutorRegistry.Lease owner = handler.reserveLiveExecutor(task.id(), liveExecutor,
                new RequestContext.Builder().setTaskId(task.id()).setContextId(task.contextId()).build());
        owner.session().markReady();
        EventQueueUtil.start(processor);
        ServerCallContext context = new ServerCallContext(null, Map.of(), Set.of(), "1.1");
        context.attachEffectiveAgentCard(null, agentCard(true));

        try (LiveRequestExchange exchange = handler.onOpenLiveExchange(context)) {
            LiveOpenResult opened = exchange.open(LiveOpenParams.input(liveInput(task, "binding opener")));
            assertEquals(2, opened.generation());

            TaskPushNotificationConfig inline = TaskPushNotificationConfig.builder().id("inline-subsequent")
                    .taskId(task.id()).url("https://example.test/hook").build();
            SendInputParams rejected = SendInputParams.builder()
                    .message(Message.builder().taskId(task.id()).contextId(task.contextId())
                            .messageId("rejected-subsequent").role(Message.Role.ROLE_USER)
                            .parts(List.of(new TextPart("rejected subsequent"))).build())
                    .configuration(MessageSendConfiguration.builder().taskPushNotificationConfig(inline).build())
                    .build();
            assertThrows(PushNotificationNotSupportedError.class, () -> exchange.submitInput(rejected));
            assertEquals(2, store.get(task.id()).generation(),
                    "the rejected subsequent input commits nothing");
            assertEquals(1, store.get(task.id()).history().size());
            assertTrue(configs.getInfo(new ListTaskPushNotificationConfigsParams(task.id())).configs().isEmpty());
            assertTrue(exchange.isBound(), "the rejected subsequent input leaves its exchange usable");

            LiveAcceptanceResult accepted = exchange.submitInput(liveInput(task, "valid subsequent"));
            assertEquals(3, accepted.snapshot().generation());
            assertTrue(configs.getInfo(new ListTaskPushNotificationConfigsParams(task.id())).configs().isEmpty());
        } finally {
            handler.closePublicationReconciler();
            EventQueueUtil.stop(processor);
        }
    }

    private static Message userMessage(String text) {
        return Message.builder().messageId("message-" + text.hashCode()).role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart(text))).build();
    }

    private static AgentCard agentCard(boolean pushNotifications) {
        return AgentCard.builder().name("live-contract-agent").description("Test Agent")
                .supportedInterfaces(List.of(new AgentInterface(TransportProtocol.JSONRPC.asString(),
                        "http://localhost:9999", null, "1.0")))
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder().pushNotifications(pushNotifications).build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text"))
                .skills(List.of()).build();
    }

    private static ServerCallContext liveContext(String principal) {
        return new ServerCallContext(new NamedUser(principal), Map.of(), Set.of(), "1.1");
    }

    private static SendInputParams liveInput(Task task, String messageId) {
        return SendInputParams.builder().message(Message.builder().taskId(task.id())
                .contextId(task.contextId()).messageId(messageId).role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart(messageId))).build()).build();
    }

    private record NamedUser(String username) implements User {
        @Override
        public boolean isAuthenticated() {
            return true;
        }

        @Override
        public String getUsername() {
            return username;
        }
    }

    private static CommittedMutation publishStatus(MainEventBusProcessor processor, String taskId, String contextId,
            TaskState state) {
        return processor.commitAndPublish(taskId, current -> TaskMutationPlanner.planStatus(current,
                TaskStatusUpdateEvent.builder().taskId(taskId).contextId(contextId)
                        .status(new TaskStatus(state)).build()));
    }

    private static final class RacingTaskStore extends InMemoryTaskStore {
        private final AtomicReference<Runnable> afterNextGet = new AtomicReference<>();

        @Override
        public @Nullable Task get(String taskId) {
            Task snapshot = super.get(taskId);
            Runnable callback = afterNextGet.getAndSet(null);
            if (callback != null) {
                callback.run();
            }
            return snapshot;
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for deterministic live-exchange barrier");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted at deterministic live-exchange barrier", interrupted);
        }
    }

    private static void awaitTaskGeneration(InMemoryTaskStore store, String taskId, long generation) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Task task = store.get(taskId);
            if (task != null && task.generation() >= generation) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("task did not reach generation " + generation);
    }
}
