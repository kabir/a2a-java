package org.a2aproject.sdk.server.requesthandlers;

import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.User;
import org.a2aproject.sdk.server.config.A2AConfigProvider;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.LongPollWaiters;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskMutationPlanner;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The Get Task long-poll registry's lifecycle on {@link DefaultRequestHandler}: configured through the optional
 * {@code a2a.long-poll.*} properties, and closed, with its waiters released, when the handler is destroyed.
 */
class LongPollProvisioningTest {

    private static final String TASK_ID = "long-poll-provisioning-task";
    private static final String CONTEXT_ID = "long-poll-provisioning-context";
    private static final int WAIT_SECONDS = 10;

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final CountingStore store = new CountingStore();
    private final MainEventBus bus = new MainEventBus();
    private final InMemoryQueueManager queueManager = new InMemoryQueueManager(store, bus);
    private final MainEventBusProcessor processor =
            new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queueManager);
    private DefaultRequestHandler handler;

    @AfterEach
    void stop() {
        if (handler != null) {
            handler.closePublicationReconciler();
        }
        executor.shutdownNow();
    }

    @Test
    void destroyingTheHandlerReleasesAWaiterAndTurnsLongPollOff() throws Exception {
        handler = handler();
        save(5);
        int reads = store.reads.get();
        Future<Task> poll = executor.submit(() -> handler.onGetTask(params(5L), context()));
        awaitReads(reads + 2);                                               // check and recheck: the waiter is registered

        handler.closePublicationReconciler();

        Task released = poll.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertEquals(5, released.generation(), "the waiter gets the state it was waiting on, not an error");
        Future<Task> after = executor.submit(() -> handler.onGetTask(params(5L), context()));
        assertEquals(5, after.get(WAIT_SECONDS, TimeUnit.SECONDS).generation(),
                "a destroyed handler answers at once instead of waiting or failing");
        handler.closePublicationReconciler();                                // idempotent
    }

    @Test
    void destroyingTheHandlerDetachesTheRegistryFromTheTap() {
        LongPollWaiters waiters = spy(LongPollWaiters.forTaskStore(store, LongPollWaiters.Limits.DEFAULTS));
        handler = handler(waiters);
        save(4);
        commit(TASK_STATE_WORKING);
        verify(waiters, times(1)).onCommittedBatch(any());

        handler.closePublicationReconciler();

        commit(TASK_STATE_WORKING);
        verify(waiters, times(1)).onCommittedBatch(any());
    }

    @Test
    void installingAgainDetachesThePreviousRegistryFromTheTap() throws Exception {
        LongPollWaiters builderWaiters = spy(LongPollWaiters.forTaskStore(store, LongPollWaiters.Limits.DEFAULTS));
        handler = handler(builderWaiters);
        save(4);
        commit(TASK_STATE_WORKING);
        verify(builderWaiters, times(1)).onCommittedBatch(any());

        // Set recheck interval very large so only the processor tap can wake the waiter
        handler.configProvider = new MapProvider(config(Map.of("a2a.long-poll.recheck-interval.millis", "3600000")));
        handler.initConfig();                                                // installs its own registry
        commit(TASK_STATE_WORKING);

        verify(builderWaiters, times(1)).onCommittedBatch(any());

        int reads = store.reads.get();
        Future<Task> poll = executor.submit(() -> handler.onGetTask(params(6L), context()));
        awaitReads(reads + 2);

        commit(TASK_STATE_WORKING);
        Task result = poll.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertEquals(7, result.generation(), "the new registry receives batches from the processor tap");
    }

    @Test
    void theConfiguredWaiterCapIsApplied() throws Exception {
        handler = handler();
        handler.configProvider = new MapProvider(config(Map.of("a2a.long-poll.max-waiters", "1")));
        handler.initConfig();
        save(5);
        int reads = store.reads.get();
        Future<Task> first = executor.submit(() -> handler.onGetTask(params(5L), context()));
        awaitReads(reads + 2);

        assertThrows(A2AError.class, () -> handler.onGetTask(params(5L), context()),
                "the second concurrent waiter is over the configured cap");

        handler.closePublicationReconciler();
        assertEquals(5, first.get(WAIT_SECONDS, TimeUnit.SECONDS).generation());
    }

    @Test
    void anInvalidLongPollBoundFailsInitialization() {
        for (Map.Entry<String, String> bad : List.of(Map.entry("a2a.long-poll.max-wait.millis", "0"),
                Map.entry("a2a.long-poll.recheck-interval.millis", "-1"),
                Map.entry("a2a.long-poll.read-deadline.millis", "soon"),
                Map.entry("a2a.long-poll.max-waiters", "0"),
                Map.entry("a2a.long-poll.max-wait.millis", "9223372036854775807"))) {
            handler = handler();
            handler.configProvider = new MapProvider(config(Map.of(bad.getKey(), bad.getValue())));
            assertThrows(IllegalArgumentException.class, handler::initConfig, bad.toString());
            handler.closePublicationReconciler();
        }
    }

    private DefaultRequestHandler handler() {
        return handler(null);
    }

    private DefaultRequestHandler handler(@Nullable LongPollWaiters waiters) {
        DefaultRequestHandler.Builder builder = DefaultRequestHandler.builder()
                .agentExecutor(new NoopExecutor())
                .taskStore(store)
                .queueManager(queueManager)
                .pushConfigStore(new InMemoryPushNotificationConfigStore())
                .mainEventBusProcessor(processor)
                .executor(executor)
                .eventConsumerExecutor(executor)
                .authorizationRequired(false);
        if (waiters != null) {
            builder.longPoll(waiters);
        }
        return builder.build();
    }

    private void awaitReads(int count) {
        Awaitility.await().atMost(WAIT_SECONDS, TimeUnit.SECONDS).until(() -> store.reads.get() >= count);
    }

    private void save(long generation) {
        store.save(Task.builder().id(TASK_ID).contextId(CONTEXT_ID).status(new TaskStatus(TASK_STATE_WORKING))
                .generation(generation).history(List.of()).artifacts(List.of()).build(), false);
    }

    /** Commits with no task queue, so the batch is reported by the tap and nothing else observes it. */
    private void commit(TaskState state) {
        processor.commitAndPublish(TASK_ID, current -> TaskMutationPlanner.planStatus(current,
                TaskStatusUpdateEvent.builder().taskId(TASK_ID).contextId(CONTEXT_ID)
                        .status(new TaskStatus(state)).build()));
    }

    private static TaskQueryParams params(long currentGeneration) {
        return new TaskQueryParams(TASK_ID, null, null, currentGeneration, null);
    }

    private static ServerCallContext context() {
        return new ServerCallContext(new TestUser(), Map.of(), Set.of(), "1.1");
    }

    /** The shipped defaults, open to everyone (no authorization provider is configured here), plus {@code overrides}. */
    private static Map<String, String> config(Map<String, String> overrides) {
        Properties properties = new Properties();
        try (InputStream in = LongPollProvisioningTest.class.getClassLoader()
                .getResourceAsStream("META-INF/a2a-defaults.properties")) {
            assertNotNull(in, "the shipped defaults resource must be on the classpath");
            properties.load(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        Map<String, String> values = new HashMap<>();
        properties.stringPropertyNames().forEach(name -> values.put(name, properties.getProperty(name)));
        values.put("a2a.authorization.required", "false");
        values.putAll(overrides);
        return values;
    }

    /** Counts snapshot reads, which is how a test sees that a waiter has passed its check and recheck. */
    private static final class CountingStore extends InMemoryTaskStore {

        private final AtomicInteger reads = new AtomicInteger();

        @Override
        public @Nullable TaskSnapshot readSnapshot(String taskId) {
            TaskSnapshot snapshot = super.readSnapshot(taskId);
            reads.incrementAndGet();
            return snapshot;
        }
    }

    private static final class MapProvider implements A2AConfigProvider {

        private final Map<String, String> values;

        private MapProvider(Map<String, String> values) {
            this.values = new HashMap<>(values);
        }

        @Override
        public String getValue(String name) {
            String value = values.get(name);
            if (value == null) {
                throw new IllegalArgumentException("No configuration value for " + name);
            }
            return value;
        }

        @Override
        public Optional<String> getOptionalValue(String name) {
            return Optional.ofNullable(values.get(name));
        }
    }

    private static final class NoopExecutor implements AgentExecutor {

        @Override
        public void execute(RequestContext context, AgentEmitter emitter) throws A2AError {
        }

        @Override
        public void cancel(RequestContext context, AgentEmitter emitter) throws A2AError {
        }
    }

    private record TestUser() implements User {

        @Override
        public boolean isAuthenticated() {
            return true;
        }

        @Override
        public String getUsername() {
            return "provisioning-user";
        }
    }
}
