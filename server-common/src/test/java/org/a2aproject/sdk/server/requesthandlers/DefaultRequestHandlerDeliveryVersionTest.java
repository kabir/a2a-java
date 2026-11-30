package org.a2aproject.sdk.server.requesthandlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.EventQueueUtil;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * W1/W2 through {@link DefaultRequestHandler}: an explicit configuration delivery version is honoured on every
 * enrollment path (atomic and legacy task stores, unary and streaming, new and existing task, direct create), the
 * creating request version is only the default, and rejected input leaves delivery and the task untouched.
 */
class DefaultRequestHandlerDeliveryVersionTest {

    private static final Message MESSAGE = Message.builder()
            .messageId("111").role(Message.Role.ROLE_USER).parts(new TextPart("hello")).build();

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final AtomicBoolean agentRan = new AtomicBoolean();

    private InMemoryTaskStore backing;
    private TaskStore taskStore;
    private InMemoryPushNotificationConfigStore pushStore;
    private MainEventBusProcessor processor;
    private DefaultRequestHandler handler;

    private void start(boolean legacyTaskStore) {
        backing = new InMemoryTaskStore();
        taskStore = legacyTaskStore ? new LegacyOnlyStore(backing) : backing;
        pushStore = new InMemoryPushNotificationConfigStore();
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queueManager = new InMemoryQueueManager(backing, bus);
        processor = new MainEventBusProcessor(bus, taskStore, PushNotificationSender.NOOP, queueManager);
        EventQueueUtil.start(processor);
        AgentExecutor agent = new AgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) throws A2AError {
                agentRan.set(true);
                emitter.complete();
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter emitter) throws A2AError {
            }
        };
        handler = DefaultRequestHandler.builder()
                .agentExecutor(agent).taskStore(taskStore).queueManager(queueManager)
                .pushConfigStore(pushStore).pushNotificationsEnabled(true)
                .mainEventBusProcessor(processor).executor(executor).eventConsumerExecutor(executor)
                .authorizationRequired(false).build();
    }

    @AfterEach
    void stop() {
        if (processor != null) {
            EventQueueUtil.stop(processor);
        }
        executor.shutdownNow();
    }

    private static ServerCallContext context(@Nullable String version) {
        return new ServerCallContext(null, Map.of(), Set.of(), version);
    }

    private static TaskPushNotificationConfig embedded(@Nullable String id, @Nullable String explicitVersion) {
        return TaskPushNotificationConfig.builder().id(id).url("http://example.com/webhook")
                .protocolVersion(explicitVersion).build();
    }

    private static MessageSendParams send(Message message, TaskPushNotificationConfig config) {
        return MessageSendParams.builder().message(message)
                .configuration(MessageSendConfiguration.builder().returnImmediately(true)
                        .acceptedOutputModes(List.of()).taskPushNotificationConfig(config).build())
                .build();
    }

    private static Message followUp(String taskId, String messageId) {
        return Message.builder().messageId(messageId).role(Message.Role.ROLE_USER).taskId(taskId)
                .parts(new TextPart("follow up")).build();
    }

    private Task seedWorkingTask(String taskId) {
        Task task = Task.builder().id(taskId).contextId("ctx-" + taskId)
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build();
        taskStore.save(task, false);
        return task;
    }

    private ListTasksResult tasks() {
        return taskStore.list(new ListTasksParams(), null);
    }

    // ── new task, unary ─────────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newTaskUnaryHonoursAnExplicitVersionOverTheRequestVersion(boolean legacyTaskStore) throws Exception {
        start(legacyTaskStore);

        EventKind result = handler.onMessageSend(send(MESSAGE, embedded("", "1.1")), context("1.0"));

        String taskId = assertInstanceOf(Task.class, result).id();
        assertEquals("1.1", pushStore.getProtocolVersion(taskId, taskId));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newTaskUnaryWithoutAnExplicitVersionUsesTheRequestVersion(boolean legacyTaskStore) throws Exception {
        start(legacyTaskStore);

        EventKind result = handler.onMessageSend(send(MESSAGE, embedded("", null)), context("1.1"));

        String taskId = assertInstanceOf(Task.class, result).id();
        assertEquals("1.1", pushStore.getProtocolVersion(taskId, taskId));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newTaskUnaryWithoutAnyVersionUsesLiteralOnePointZero(boolean legacyTaskStore) throws Exception {
        start(legacyTaskStore);

        EventKind result = handler.onMessageSend(send(MESSAGE, embedded("", null)), null);

        String taskId = assertInstanceOf(Task.class, result).id();
        assertEquals("1.0", pushStore.getProtocolVersion(taskId, taskId));
        assertEquals("1.0", pushStore.getProtocolVersions(taskId).get(taskId));
    }

    // ── a missing A2A-Version header means 0.3 (a missing context means no metadata, hence 1.0) ──────────

    @ParameterizedTest
    @CsvSource(value = {"false,", "true,", "false,''", "true,''", "false,'  '", "true,'  '"})
    void newTaskUnaryWithAHeaderlessRequestEnrollsTheWebhookAsZeroPointThree(boolean legacyTaskStore,
            @Nullable String headerValue) throws Exception {
        start(legacyTaskStore);

        EventKind result = handler.onMessageSend(send(MESSAGE, embedded("", null)), context(headerValue));

        String taskId = assertInstanceOf(Task.class, result).id();
        assertEquals("0.3", pushStore.getProtocolVersion(taskId, taskId));
        assertEquals("0.3", pushStore.getProtocolVersions(taskId).get(taskId));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newTaskStreamingWithAHeaderlessRequestEnrollsTheWebhookAsZeroPointThree(boolean legacyTaskStore)
            throws Exception {
        start(legacyTaskStore);

        String taskId = streamAndGetTaskId(send(MESSAGE, embedded("", null)), context(null));

        assertEquals("0.3", pushStore.getProtocolVersion(taskId, taskId));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void existingTaskSendWithAHeaderlessRequestEnrollsZeroPointThreeAndKeepsAStoredVersion(boolean legacyTaskStore)
            throws Exception {
        start(legacyTaskStore);
        Task fresh = seedWorkingTask("existing-headerless-fresh");
        Task kept = seedWorkingTask("existing-headerless-kept");
        pushStore.setInfo(TaskPushNotificationConfig.builder().id("cfg").taskId(kept.id())
                .url("http://example.com/old").build(), "1.0");

        handler.onMessageSend(send(followUp(fresh.id(), "m1"), embedded("cfg", null)), context(null));
        handler.onMessageSend(send(followUp(kept.id(), "m2"), embedded("cfg", null)), context(""));

        assertEquals("0.3", pushStore.getProtocolVersion(fresh.id(), "cfg"));
        assertEquals("1.0", pushStore.getProtocolVersion(kept.id(), "cfg"));
    }

    @Test
    void headerlessRequestStillHonoursAnExplicitVersionAndRejectsAnInvalidOne() throws Exception {
        start(false);

        EventKind result = handler.onMessageSend(send(MESSAGE, embedded("", "1.1")), context(null));
        String taskId = assertInstanceOf(Task.class, result).id();
        assertEquals("1.1", pushStore.getProtocolVersion(taskId, taskId));
        assertThrows(InvalidParamsError.class, () -> handler.onMessageSend(
                send(MESSAGE, embedded("", "bogus")), context(null)));
    }

    @Test
    void createConfigWithAHeaderlessRequestEnrollsTheWebhookAsZeroPointThree() throws Exception {
        start(false);
        Task task = seedWorkingTask("direct-headerless");

        TaskPushNotificationConfig created = handler.onCreateTaskPushNotificationConfig(
                TaskPushNotificationConfig.builder().id("a").taskId(task.id()).url("http://example.com/a").build(),
                context(null));

        assertEquals("0.3", created.protocolVersion());
        assertEquals("0.3", pushStore.getProtocolVersion(task.id(), "a"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newTaskUnaryRejectsAnInvalidExplicitVersionBeforeAnyTaskOrAgentWork(boolean legacyTaskStore) {
        start(legacyTaskStore);

        assertThrows(InvalidParamsError.class,
                () -> handler.onMessageSend(send(MESSAGE, embedded("", "banana")), context("1.1")));

        assertFalse(agentRan.get());
        assertTrue(tasks().tasks().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newTaskUnaryRejectsAnUnsupportedExplicitVersion(boolean legacyTaskStore) {
        start(legacyTaskStore);

        assertThrows(InvalidParamsError.class,
                () -> handler.onMessageSend(send(MESSAGE, embedded("", "2.0")), context("1.1")));

        assertFalse(agentRan.get());
        assertTrue(tasks().tasks().isEmpty());
    }

    // ── new task, streaming ─────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newTaskStreamingHonoursAnExplicitVersionOverTheRequestVersion(boolean legacyTaskStore) throws Exception {
        start(legacyTaskStore);

        String taskId = streamAndGetTaskId(send(MESSAGE, embedded("", "1.1")), context("1.0"));

        assertEquals("1.1", pushStore.getProtocolVersion(taskId, taskId));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newTaskStreamingRejectsAnInvalidExplicitVersionBeforeAgentWork(boolean legacyTaskStore) {
        start(legacyTaskStore);

        assertThrows(InvalidParamsError.class,
                () -> handler.onMessageSendStream(send(MESSAGE, embedded("", "x.y")), context("1.1")));

        assertFalse(agentRan.get());
        assertTrue(tasks().tasks().isEmpty());
    }

    private String streamAndGetTaskId(MessageSendParams params, ServerCallContext context) throws Exception {
        Flow.Publisher<StreamingEventKind> publisher = handler.onMessageSendStream(params, context);
        AtomicReference<String> taskId = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(StreamingEventKind item) {
                if (item instanceof Task task) {
                    taskId.set(task.id());
                } else if (item instanceof TaskStatusUpdateEvent update) {
                    taskId.set(update.taskId());
                }
            }

            @Override
            public void onError(Throwable throwable) {
                done.countDown();
            }

            @Override
            public void onComplete() {
                done.countDown();
            }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS), "stream should complete");
        assertNotNull(taskId.get());
        return taskId.get();
    }

    // ── existing task ───────────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void existingTaskSendHonoursAnExplicitVersion(boolean legacyTaskStore) throws Exception {
        start(legacyTaskStore);
        Task task = seedWorkingTask("existing-explicit");

        handler.onMessageSend(send(followUp(task.id(), "m1"), embedded("cfg", "1.1")), context("1.0"));

        assertEquals("1.1", pushStore.getProtocolVersion(task.id(), "cfg"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void existingTaskSendKeepsTheStoredVersionOfAnExistingConfig(boolean legacyTaskStore) throws Exception {
        start(legacyTaskStore);
        Task task = seedWorkingTask("existing-preserved");
        pushStore.setInfo(TaskPushNotificationConfig.builder().id("cfg").taskId(task.id())
                .url("http://example.com/old").build(), "0.3");

        handler.onMessageSend(send(followUp(task.id(), "m1"), embedded("cfg", null)), context("1.1"));

        assertEquals("0.3", pushStore.getProtocolVersion(task.id(), "cfg"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void existingTaskSendRejectsAConflictingExplicitVersionAndLeavesTheConfigUnchanged(boolean legacyTaskStore) {
        start(legacyTaskStore);
        Task task = seedWorkingTask("existing-conflict");
        pushStore.setInfo(TaskPushNotificationConfig.builder().id("cfg").taskId(task.id())
                .url("http://example.com/old").build(), "1.0");

        assertThrows(InvalidParamsError.class,
                () -> handler.onMessageSend(send(followUp(task.id(), "m1"), embedded("cfg", "1.1")),
                        context("1.1")));

        assertFalse(agentRan.get());
        assertEquals("1.0", pushStore.getProtocolVersion(task.id(), "cfg"));
        List<TaskPushNotificationConfig> configs = pushStore.getInfo(
                new ListTaskPushNotificationConfigsParams(task.id())).configs();
        assertEquals(1, configs.size());
        assertEquals("http://example.com/old", configs.get(0).url());
        List<Message> history = taskStore.get(task.id()).history();
        assertTrue(history == null || history.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newTaskRejectsAnInvalidRequestVersionBeforeAnyTaskOrAgentWork(boolean legacyTaskStore) {
        start(legacyTaskStore);

        assertThrows(InvalidParamsError.class,
                () -> handler.onMessageSend(send(MESSAGE, embedded("", null)), context("1.0.5.1")));

        assertFalse(agentRan.get());
        assertTrue(tasks().tasks().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void streamingExistingTaskRejectsAConflictingExplicitVersionAndLeavesTheTaskUntouched(boolean legacyTaskStore) {
        start(legacyTaskStore);
        Task task = seedWorkingTask("stream-existing-conflict");
        pushStore.setInfo(TaskPushNotificationConfig.builder().id("cfg").taskId(task.id())
                .url("http://example.com/old").build(), "1.0");

        assertThrows(InvalidParamsError.class,
                () -> handler.onMessageSendStream(send(followUp(task.id(), "m1"), embedded("cfg", "1.1")),
                        context("1.1")));

        assertFalse(agentRan.get());
        assertEquals("1.0", pushStore.getProtocolVersion(task.id(), "cfg"));
        List<Message> history = taskStore.get(task.id()).history();
        assertTrue(history == null || history.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void existingTaskSendRejectsAnInvalidExplicitVersionBeforeTheInputIsApplied(boolean legacyTaskStore) {
        start(legacyTaskStore);
        Task task = seedWorkingTask("existing-invalid");

        assertThrows(InvalidParamsError.class,
                () -> handler.onMessageSend(send(followUp(task.id(), "m1"), embedded("cfg", "nope")),
                        context("1.1")));

        assertFalse(agentRan.get());
        assertEquals(List.of(), pushStore.getInfo(new ListTaskPushNotificationConfigsParams(task.id())).configs());
        List<Message> history = taskStore.get(task.id()).history();
        assertTrue(history == null || history.isEmpty());
    }

    // ── direct create / get / list ──────────────────────────────────────────────

    @Test
    void createConfigHonoursAnExplicitVersionAndRoundTripsItThroughGetAndList() throws Exception {
        start(false);
        Task task = seedWorkingTask("direct-explicit");

        TaskPushNotificationConfig created = handler.onCreateTaskPushNotificationConfig(
                TaskPushNotificationConfig.builder().id("a").taskId(task.id()).url("http://example.com/a")
                        .protocolVersion("1.1").build(), context("1.0"));
        handler.onCreateTaskPushNotificationConfig(
                TaskPushNotificationConfig.builder().id("b").taskId(task.id()).url("http://example.com/b").build(),
                context("0.3"));

        assertEquals("1.1", created.protocolVersion());
        assertEquals("1.1", pushStore.getProtocolVersion(task.id(), "a"));
        assertEquals("0.3", pushStore.getProtocolVersion(task.id(), "b"));
        assertEquals("1.1", handler.onGetTaskPushNotificationConfig(
                new GetTaskPushNotificationConfigParams(task.id(), "a"), null).protocolVersion());
        Map<String, String> listed = new HashMap<>();
        handler.onListTaskPushNotificationConfigs(new ListTaskPushNotificationConfigsParams(task.id()), null)
                .configs().forEach(config -> listed.put(config.id(), config.protocolVersion()));
        assertEquals(Map.of("a", "1.1", "b", "0.3"), listed);
    }

    @Test
    void createConfigWithoutAContextOrExplicitVersionUsesLiteralOnePointZero() throws Exception {
        start(false);
        Task task = seedWorkingTask("direct-fallback");

        TaskPushNotificationConfig created = handler.onCreateTaskPushNotificationConfig(
                TaskPushNotificationConfig.builder().id("a").taskId(task.id()).url("http://example.com/a").build(),
                null);

        assertEquals("1.0", created.protocolVersion());
        assertEquals("1.0", pushStore.getProtocolVersion(task.id(), "a"));
    }

    @Test
    void createConfigRejectsInvalidAndConflictingExplicitVersionsWithoutChangingDelivery() throws Exception {
        start(false);
        Task task = seedWorkingTask("direct-rejected");
        handler.onCreateTaskPushNotificationConfig(TaskPushNotificationConfig.builder().id("a")
                .taskId(task.id()).url("http://example.com/a").build(), context("1.0"));

        assertThrows(InvalidParamsError.class, () -> handler.onCreateTaskPushNotificationConfig(
                TaskPushNotificationConfig.builder().id("new").taskId(task.id()).url("http://example.com/n")
                        .protocolVersion("9.9").build(), context("1.0")));
        assertThrows(InvalidParamsError.class, () -> handler.onCreateTaskPushNotificationConfig(
                TaskPushNotificationConfig.builder().id("a").taskId(task.id()).url("http://example.com/changed")
                        .protocolVersion("1.1").build(), context("1.1")));

        assertEquals(Map.of("a", "1.0"), pushStore.getProtocolVersions(task.id()));
        List<TaskPushNotificationConfig> configs = pushStore.getInfo(
                new ListTaskPushNotificationConfigsParams(task.id())).configs();
        assertEquals(1, configs.size());
        assertEquals("http://example.com/a", configs.get(0).url());
    }

    /** Forwards the legacy {@link TaskStore} contract only, so enrollment takes the post-creation path. */
    private static final class LegacyOnlyStore implements TaskStore {

        private final TaskStore delegate;

        LegacyOnlyStore(TaskStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public void save(Task task, boolean isReplicated) {
            delegate.save(task, isReplicated);
        }

        @Override
        public Task get(String taskId) {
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
}
