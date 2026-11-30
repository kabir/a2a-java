package org.a2aproject.sdk.server.requesthandlers;

import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_INPUT_REQUIRED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.User;
import org.a2aproject.sdk.server.config.A2AConfigProvider;
import org.a2aproject.sdk.server.events.CommittedEventLog;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.events.PublicationReconciler;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskMutationPlanner;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The replay log's lifecycle on {@link DefaultRequestHandler}: on unless {@code a2a.committed-event-log.enabled=false},
 * replaced (never doubled) when installed again, and detached and cleared when the handler is destroyed.
 */
class CommittedEventLogProvisioningTest {

    private static final String TASK_ID = "provisioning-task";
    private static final String CONTEXT_ID = "provisioning-context";
    private static final String ENABLED = "a2a.committed-event-log.enabled";

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final InMemoryTaskStore store = new InMemoryTaskStore();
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
    void replayIsOnByDefaultWhenConfigured() throws Exception {
        handler = handler(null);
        handler.configProvider = new MapProvider(config(Map.of()));
        handler.initConfig();
        save(4);
        commit(TASK_STATE_INPUT_REQUIRED);                                   // 5

        StreamingEventKind first = firstEvent(handler.onObserveTask(new ObserveTaskParams(TASK_ID, 4L, null), context()));

        assertInstanceOf(TaskStatusUpdateEvent.class, first, "the cursor resumes with the retained event, not a Task");
    }

    @Test
    void replayIsOffWhenTheConfigurationDisablesIt() throws Exception {
        handler = handler(null);
        handler.configProvider = new MapProvider(config(Map.of(ENABLED, "false")));
        handler.initConfig();
        save(4);
        commit(TASK_STATE_INPUT_REQUIRED);                                   // 5

        StreamingEventKind first = firstEvent(handler.onObserveTask(new ObserveTaskParams(TASK_ID, 4L, null), context()));

        assertInstanceOf(Task.class, first, "without a log the cursor starts from the snapshot");
    }

    @Test
    void anInvalidConfigurationValueIsRejected() {
        handler = handler(null);
        handler.configProvider = new MapProvider(config(Map.of(ENABLED, "off")));

        assertThrows(IllegalArgumentException.class, handler::initConfig);
    }

    @Test
    void installingAgainDetachesThePreviousLogFromTheTap() {
        CommittedEventLog builderLog = new CommittedEventLog();
        handler = handler(builderLog);
        save(4);
        commit(TASK_STATE_INPUT_REQUIRED);                                   // 5
        assertEquals(1, builderLog.retainedEvents(TASK_ID));

        handler.configProvider = new MapProvider(config(Map.of()));
        handler.initConfig();                                                // installs its own log
        commit(TASK_STATE_WORKING);                                          // 6

        assertEquals(1, builderLog.retainedEvents(TASK_ID), "the replaced log no longer receives batches");
    }

    @Test
    void aReconcilerSuppliedWithItsOwnLogKeepsItAfterBuild() {
        CommittedEventLog own = new CommittedEventLog();
        PublicationReconciler reconciler = PublicationReconciler.forTaskStore(store, own);
        try {
            handler = DefaultRequestHandler.builder()
                    .agentExecutor(new NoopExecutor())
                    .taskStore(store)
                    .queueManager(queueManager)
                    .pushConfigStore(new InMemoryPushNotificationConfigStore())
                    .mainEventBusProcessor(processor)
                    .executor(executor)
                    .eventConsumerExecutor(executor)
                    .authorizationRequired(false)
                    .publicationReconciler(reconciler)
                    .build();

            assertSame(own, reconciler.committedEventLog(), "the handler must not overwrite a caller-supplied log");
        } finally {
            reconciler.close();
        }
    }

    @Test
    void destroyingTheHandlerDetachesAndClearsTheLogAndTurnsReplayOff() throws Exception {
        CommittedEventLog log = new CommittedEventLog();
        handler = handler(log);
        save(4);
        commit(TASK_STATE_INPUT_REQUIRED);                                   // 5
        assertEquals(1, log.retainedEvents(TASK_ID));

        handler.closePublicationReconciler();

        assertEquals(0, log.retainedEvents(TASK_ID), "cleared");
        commit(TASK_STATE_WORKING);                                          // 6
        assertEquals(0, log.retainedEvents(TASK_ID), "detached from the tap");
        StreamingEventKind first = firstEvent(handler.onObserveTask(new ObserveTaskParams(TASK_ID, 4L, null), context()));
        assertInstanceOf(Task.class, first, "a destroyed handler no longer replays");
    }

    private DefaultRequestHandler handler(CommittedEventLog log) {
        DefaultRequestHandler.Builder builder = DefaultRequestHandler.builder()
                .agentExecutor(new NoopExecutor())
                .taskStore(store)
                .queueManager(queueManager)
                .pushConfigStore(new InMemoryPushNotificationConfigStore())
                .mainEventBusProcessor(processor)
                .executor(executor)
                .eventConsumerExecutor(executor)
                .authorizationRequired(false);
        if (log != null) {
            builder.committedEventLog(log);
        }
        return builder.build();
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

    private static ServerCallContext context() {
        return new ServerCallContext(new TestUser(), Map.of(), Set.of(), "1.1");
    }

    private static StreamingEventKind firstEvent(Flow.Publisher<StreamingEventKind> publisher) throws Exception {
        CompletableFuture<StreamingEventKind> first = new CompletableFuture<>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(1);
            }

            @Override
            public void onNext(StreamingEventKind event) {
                first.complete(event);
            }

            @Override
            public void onError(Throwable throwable) {
                first.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
            }
        });
        return first.get(10, TimeUnit.SECONDS);
    }

    /** The shipped defaults, open to everyone (no authorization provider is configured here), plus {@code overrides}. */
    private static Map<String, String> config(Map<String, String> overrides) {
        Map<String, String> values = shippedDefaults();
        values.put("a2a.authorization.required", "false");
        values.putAll(overrides);
        return values;
    }

    private static Map<String, String> shippedDefaults() {
        Properties properties = new Properties();
        try (InputStream in = CommittedEventLogProvisioningTest.class.getClassLoader()
                .getResourceAsStream("META-INF/a2a-defaults.properties")) {
            assertNotNull(in, "the shipped defaults resource must be on the classpath");
            properties.load(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        Map<String, String> values = new HashMap<>();
        properties.stringPropertyNames().forEach(name -> values.put(name, properties.getProperty(name)));
        return values;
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
