package org.a2aproject.sdk.server.events;

import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_INPUT_REQUIRED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.auth.User;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskMutationAuthority;
import org.a2aproject.sdk.server.tasks.TaskMutationPlanner;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Get Task long-poll through {@link DefaultRequestHandler#onGetTask} (traces L1-L5 at the handler): a real event bus
 * feeds the committed-batch tap, time and the scheduler are injected, and the poll never mutates anything.
 */
class LongPollGetTaskTest {

    private static final String TASK_ID = "poll-handler-task";
    private static final String CONTEXT_ID = "poll-handler-context";
    private static final long START_NANOS = 1_000_000_000_000L;
    private static final int WAIT_SECONDS = 10;
    private static final LongPollWaiters.Limits LIMITS = new LongPollWaiters.Limits(Duration.ofSeconds(30),
            Duration.ofSeconds(5), Duration.ofSeconds(5), 2);

    @Test
    void withoutACurrentGenerationTheStateIsReturnedAtOnce() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(5, TASK_STATE_WORKING);
            Task task = rig.handler.onGetTask(new TaskQueryParams(TASK_ID), rig.context());
            assertEquals(5, task.generation());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void aNewerTaskIsReturnedAtOnceWithoutWaiting() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(5, TASK_STATE_WORKING);
            Task task = rig.handler.onGetTask(params(4L), rig.context());
            assertEquals(5, task.generation());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void anEqualGenerationWaitsForTheCommitThatTheRealTapReportsAndAppliesTheReadProjection() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(5, TASK_STATE_WORKING);
            Future<Task> poll = rig.poll(new TaskQueryParams(TASK_ID, 0, null, 5L, null), rig.context());
            rig.awaitRegistered(1);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED);                       // 6, through the event bus tap
            Task task = poll.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(6, task.generation());
            assertEquals(TASK_STATE_INPUT_REQUIRED, task.status().state());
            assertTrue(task.history().isEmpty(), "historyLength 0 is honoured on the long-poll result");
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void aCommitMadeByAnotherNodeIsFoundByTheAuthorityRecheckWithoutAnyTap() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(5, TASK_STATE_WORKING);
            Future<Task> poll = rig.poll(params(5L), rig.context());
            rig.awaitRegistered(1);
            rig.commit(TASK_STATE_INPUT_REQUIRED);                                 // committed, never tapped
            rig.clock.addAndGet(LIMITS.recheckInterval().toNanos());
            rig.registry.tick();
            assertEquals(6, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void theDeadlineReturnsTheCurrentStateAndAPollNeverMutatesAnything() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(5, TASK_STATE_WORKING);
            TaskSnapshot before = rig.store.readSnapshot(TASK_ID);
            Future<Task> poll = rig.poll(params(5L), rig.context());
            rig.awaitRegistered(1);
            rig.clock.addAndGet(LIMITS.maxWait().toNanos());
            rig.registry.tick();
            assertEquals(5, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(before, rig.store.readSnapshot(TASK_ID), "no new generation or revision");
            assertTrue(rig.pushes.isEmpty(), "no webhook");
            assertTrue(rig.replications.isEmpty(), "no replication");
        }
    }

    @Test
    void aTerminalTaskIsReturnedAtOnce() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(5, TASK_STATE_COMPLETED);
            Task task = rig.handler.onGetTask(params(9L), rig.context());
            assertEquals(TASK_STATE_COMPLETED, task.status().state());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void aMissingTaskIsNotFoundAndRegistersNothing() {
        try (Rig rig = new Rig()) {
            assertThrows(TaskNotFoundError.class, () -> rig.handler.onGetTask(params(5L), rig.context()));
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void aDisconnectEndsTheWaitAndReleasesTheWaiter() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(5, TASK_STATE_WORKING);
            ServerCallContext context = rig.context();
            Future<Task> poll = rig.poll(params(5L), context);
            rig.awaitRegistered(1);
            context.invokeEventConsumerCancelCallback();
            assertEquals(5, poll.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void theWaiterCapacityIsBoundedAndTheRefusedCallLeavesNothingBehind() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(5, TASK_STATE_WORKING);
            Future<Task> first = rig.poll(params(5L), rig.context());
            Future<Task> second = rig.poll(params(5L), rig.context());
            rig.awaitRegistered(2);
            A2AError refused = assertThrows(A2AError.class, () -> rig.handler.onGetTask(params(5L), rig.context()));
            assertInstanceOf(org.a2aproject.sdk.spec.InternalError.class, refused);
            assertEquals(2, rig.registry.waiterCount());
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED);
            assertEquals(6, first.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(6, second.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    // ---- L4: authorization on register and on wake ----

    @Test
    void aDeniedReaderNeverRegistersAWaiter() {
        try (Rig rig = new Rig(0)) {
            rig.save(5, TASK_STATE_WORKING);
            assertThrows(TaskNotFoundError.class, () -> rig.handler.onGetTask(params(5L), rig.context()));
            assertEquals(1, rig.provider.checks.get(), "denied on the first leg");
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void anAuthorizationRevokedWhileWaitingIsEnforcedOnWakeAndLeaksNoState() throws Exception {
        try (Rig rig = new Rig(2)) {                                              // check and recheck pass, the wake does not
            rig.save(5, TASK_STATE_WORKING);
            Future<Task> poll = rig.poll(params(5L), rig.context());
            rig.awaitRegistered(1);
            rig.store.awaitSnapshotReads(2);                                      // the recheck has read the old state
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED);
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> poll.get(WAIT_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(TaskNotFoundError.class, failure.getCause());
            assertEquals(3, rig.provider.checks.get());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    // ---- configuration of the handler ----

    @Test
    void aStoreWithoutAnAuthoritativeGenerationAnswersAtOnceBecauseItHasNothingToWaitOn() throws Exception {
        try (Rig rig = new Rig(Mode.PLAIN_STORE)) {
            rig.save(5, TASK_STATE_WORKING);
            Task task = rig.handler.onGetTask(params(5L), rig.context());
            assertEquals(5, task.generation());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void disablingTheRegistryAnswersAtOnce() throws Exception {
        try (Rig rig = new Rig(Mode.NO_REGISTRY)) {
            rig.save(5, TASK_STATE_WORKING);
            Task task = rig.handler.onGetTask(params(5L), rig.context());
            assertEquals(5, task.generation());
            assertEquals(0, rig.registry.waiterCount());
        }
    }

    @Test
    void aHandlerThatWasGivenNoRegistryUsesTheDefaultBoundedOneAndStillAnswersImmediatelyWhenNewer() throws Exception {
        try (Rig rig = new Rig(Mode.DEFAULT_REGISTRY)) {
            rig.save(5, TASK_STATE_WORKING);
            Task task = rig.handler.onGetTask(params(4L), rig.context());
            assertEquals(5, task.generation());
            Awaitility.await().atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                    .until(() -> Thread.getAllStackTraces().keySet().stream()
                            .noneMatch(thread -> thread.isAlive() && "a2a-long-poll".equals(thread.getName())));
        }
    }

    // ---- helpers ----

    private static TaskQueryParams params(long currentGeneration) {
        return new TaskQueryParams(TASK_ID, null, null, currentGeneration, null);
    }

    private static Task saved(long generation, TaskState state) {
        Message message = new Message(Message.Role.ROLE_USER, List.of(new TextPart("hello")), "m-1", CONTEXT_ID,
                TASK_ID, null, null, null);
        return Task.builder().id(TASK_ID).contextId(CONTEXT_ID).status(new TaskStatus(state)).generation(generation)
                .history(List.of(message)).artifacts(List.of()).build();
    }

    private enum Mode {
        STANDARD, PLAIN_STORE, NO_REGISTRY, DEFAULT_REGISTRY
    }

    private static final class Rig implements AutoCloseable {

        private final AtomicLong clock = new AtomicLong(START_NANOS);
        private final ReadCountingStore store = new ReadCountingStore();
        private final MainEventBus bus = new MainEventBus();
        private final InMemoryQueueManager queueManager = new InMemoryQueueManager(store, bus);
        private final List<Event> pushes = new CopyOnWriteArrayList<>();
        private final List<Event> replications = new CopyOnWriteArrayList<>();
        private final MainEventBusProcessor processor = new MainEventBusProcessor(bus, store,
                (event, snapshot) -> {
                    pushes.add(event);
                    return true;
                }, queueManager);
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final TaskMutationAuthority authority = new TaskMutationAuthority(store);
        private final LongPollWaiters registry;
        private final CountingProvider provider;
        private final EventQueue.MainQueue mainQueue;
        private final DefaultRequestHandler handler;
        private Rig() {
            this(Mode.STANDARD, -1);
        }

        private Rig(Mode mode) {
            this(mode, -1);
        }

        /** A rig whose authorization provider allows the first {@code allowedReads} reads. */
        private Rig(int allowedReads) {
            this(Mode.STANDARD, allowedReads);
        }

        private Rig(Mode mode, int allowedReads) {
            ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
            ScheduledFuture<?> scheduled = mock(ScheduledFuture.class);
            doReturn(scheduled).when(scheduler)
                    .scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
            registry = LongPollWaiters.forTaskStore(store, LIMITS, clock::get, scheduler);
            provider = new CountingProvider(allowedReads >= 0 ? allowedReads : Integer.MAX_VALUE);
            processor.setPushNotificationExecutor(Runnable::run);
            mainQueue = (EventQueue.MainQueue) EventQueue.builder(bus)
                    .taskId(TASK_ID)
                    .taskStateProvider(store)
                    .hook(item -> replications.add(item.getEvent()))
                    .build();
            queueManager.add(TASK_ID, mainQueue);
            TaskStore handlerStore = mode == Mode.PLAIN_STORE ? new PlainStore(store) : store;
            DefaultRequestHandler.Builder builder = DefaultRequestHandler.builder()
                    .agentExecutor(new AgentExecutor() {
                        @Override
                        public void execute(RequestContext context, AgentEmitter emitter) throws A2AError {
                        }

                        @Override
                        public void cancel(RequestContext context, AgentEmitter emitter) throws A2AError {
                        }
                    })
                    .taskStore(handlerStore)
                    .queueManager(queueManager)
                    .pushConfigStore(new InMemoryPushNotificationConfigStore())
                    .mainEventBusProcessor(processor)
                    .executor(executor)
                    .eventConsumerExecutor(executor)
                    .authorizationRequired(true)
                    .authorizationProvider(provider);
            if (mode == Mode.NO_REGISTRY) {
                builder.longPoll(null);
            } else if (mode != Mode.DEFAULT_REGISTRY) {
                builder.longPoll(registry);
            }
            handler = builder.build();
        }

        private void save(long generation, TaskState state) {
            store.save(saved(generation, state), false);
        }

        private ServerCallContext context() {
            return new ServerCallContext(new TestUser(), Map.of(), Set.of(), "1.1");
        }

        private Future<Task> poll(TaskQueryParams params, ServerCallContext context) {
            return executor.submit(() -> handler.onGetTask(params, context));
        }

        /** Blocks until {@code count} waiters are registered, i.e. the recheck leg has been passed. */
        private void awaitRegistered(int count) {
            Awaitility.await().atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                    .until(() -> registry.waiterCount() >= count);
        }

        private CommittedTaskBatch commit(TaskState state) {
            CommittedMutation mutation = authority.mutate(TASK_ID, current -> TaskMutationPlanner.planStatus(
                    Objects.requireNonNull(current), TaskStatusUpdateEvent.builder().taskId(TASK_ID)
                            .contextId(CONTEXT_ID).status(new TaskStatus(state)).build()));
            return new CommittedTaskBatch(mutation.snapshot(), mutation.events());
        }

        /** Commits and reports through the event bus processor, which taps the batch before its observers. */
        private void commitAndPublish(TaskState state) {
            processor.deliverCommittedBatch(mainQueue, commit(state), false);
        }

        @Override
        public void close() {
            executor.shutdownNow();
            try {
                queueManager.close(TASK_ID);
            } catch (NoTaskQueueException alreadyClosed) {
                // Nothing observed the queue.
            }
            registry.close();
        }
    }

    /** Reports every snapshot read, so a test can wait until a read has captured the state it expects. */
    private static final class ReadCountingStore extends InMemoryTaskStore {

        private final BlockingQueue<Integer> reads = new LinkedBlockingQueue<>();
        private final AtomicInteger count = new AtomicInteger();

        @Override
        public @Nullable TaskSnapshot readSnapshot(String taskId) {
            TaskSnapshot snapshot = super.readSnapshot(taskId);
            reads.add(count.incrementAndGet());
            return snapshot;
        }

        private void awaitSnapshotReads(int upTo) throws InterruptedException {
            Integer seen = 0;
            while (seen != null && seen < upTo) {
                seen = reads.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            }
            assertTrue(seen != null, "timed out waiting for snapshot read " + upTo);
        }
    }

    /** Allows the first N reads and denies the rest, counting every check. */
    private static final class CountingProvider implements TaskAuthorizationProvider {

        private final int allowed;
        private final AtomicInteger checks = new AtomicInteger();

        private CountingProvider(int allowed) {
            this.allowed = allowed;
        }

        @Override
        public boolean checkRead(ServerCallContext context, String taskId, TaskOperation operation) {
            return checks.incrementAndGet() <= allowed;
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

    /** A task store that is not an authoritative one, so it has no generation to wait on. */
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

    private record TestUser() implements User {

        @Override
        public boolean isAuthenticated() {
            return true;
        }

        @Override
        public String getUsername() {
            return "poll-user";
        }
    }
}
