package org.a2aproject.sdk.extras.taskstore.database.jpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import org.a2aproject.sdk.extras.common.events.TaskFinalizedEvent;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.events.QueueManager;
import org.a2aproject.sdk.server.tasks.CombinedInputEnrollment;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.MutationOrigin;
import org.a2aproject.sdk.server.tasks.MutationPlan;
import org.a2aproject.sdk.server.tasks.PendingTaskInput;
import org.a2aproject.sdk.server.tasks.ProcessLocalExecutionRecovery;
import org.a2aproject.sdk.server.tasks.PushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.SharedTransactionConfigStore;
import org.a2aproject.sdk.server.tasks.TaskMutationNotCommittedException;
import org.a2aproject.sdk.server.tasks.TaskMutationOutcomeUnknownException;
import org.a2aproject.sdk.server.tasks.TaskMutationPlanner;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;

/**
 * Shared-transaction live enrollment on PostgreSQL: {@code JpaDatabaseTaskStore} paired with
 * {@code JpaDatabasePushNotificationConfigStore} in one caller-owned transaction, with the owner fence,
 * the staged configuration write, the publication reservation before commit, exact mailbox handoff and
 * ordered publication through the live seam. Durable live admission stays disabled; these tests drive
 * the seam from one process with claims acquired directly from the owner transactions.
 */
@QuarkusTest
@TestProfile(Phase5JpaLiveEnrollmentPostgresTest.EnrollmentProfile.class)
@DisabledIfSystemProperty(named = "skipDockerTests", matches = "true")
public class Phase5JpaLiveEnrollmentPostgresTest {

    // Both suites initialize their own writer epoch and execution owner schema.
    public static final class EnrollmentProfile extends JpaTaskExecutionOwnerPostgresProfile {
    }


    private static final Duration LEASE = Duration.ofSeconds(30);

    @Inject
    JpaTaskExecutionOwnerTransactions owners;

    @Inject
    JpaDatabaseTaskStore store;

    @Inject
    JpaTaskMigration migration;

    @Inject
    PushNotificationConfigStore configs;

    @Inject
    JpaCombinedInputEnrollment enrollment;

    @Inject
    QueueManager queues;

    @Inject
    MainEventBusProcessor processor;

    @Inject
    JpaLiveEnrollmentTestTransactions transactions;

    @Inject
    @DataSource("a2a-java")
    AgroalDataSource dataSource;

    @BeforeAll
    static void installProductionOwnerSchemaAndWriterEpoch() throws IOException, SQLException {
        String ddl;
        try (var input = Phase5JpaLiveEnrollmentPostgresTest.class.getResourceAsStream(
                "/META-INF/a2a-task-execution-owner-schema.sql")) {
            assertNotNull(input);
            ddl = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection connection = DriverManager.getConnection(JpaTaskExecutionOwnerDatabaseResource.jdbcUrl(),
                JpaTaskExecutionOwnerDatabaseResource.username(), JpaTaskExecutionOwnerDatabaseResource.password());
                Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE a2a_task_execution_owners");
            for (String sql : ddl.split(";")) {
                if (!sql.isBlank()) {
                    statement.execute(sql.trim());
                }
            }
            statement.executeUpdate("INSERT INTO a2a_writer_epoch (epoch_id, epoch) VALUES (1, 2)");
        }
    }

    /** Records handoff evidence and the webhook version observed before the first delivery. */
    private static final class HandoffEvidence {
        final List<String> order = new CopyOnWriteArrayList<>();
        final AtomicReference<String> versionAtHandoff = new AtomicReference<>();
        final AtomicReference<CommittedMutation> handedOff = new AtomicReference<>();

        Function<CommittedMutation, Runnable> handoff(PushNotificationConfigStore configStore, String taskId,
                String configId) {
            return mutation -> {
                handedOff.set(mutation);
                versionAtHandoff.set(configStore.getProtocolVersion(taskId, configId));
                order.add("handoff");
                return (Runnable) () -> order.add("dispatched");
            };
        }
    }

    @Test
    void joinedEnrollmentCommitsNewTaskAndConfigWithOrderedPublication() throws Exception {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        String contextId = "ctx-" + taskId;
        ExecutionClaim claim = owners.acquire(taskId, "live-owner", ExecutionClaim.Mode.LIVE, LEASE).orElseThrow();
        EventQueue observer = queues.createOrTap(taskId);
        TaskPushNotificationConfig config = config(taskId, "c1", "https://example.test/hook");
        HandoffEvidence evidence = new HandoffEvidence();
        try {
            CommittedMutation committed = processor.commitJoinedAndPublishForLive(taskId, enrollment, configs,
                    config, "1.1", claim,
                    current -> TaskMutationPlanner.planInput(current, pending(taskId, contextId, null),
                            MutationOrigin.USER),
                    evidence.handoff(configs, taskId, "c1"));

            assertEquals(1, committed.snapshot().task().generation());
            assertEquals(committed.snapshot().revision(), store.readSnapshot(taskId).revision(),
                    "the confirmed snapshot is the committed authoritative state");
            assertEquals(committed.snapshot().task().generation(), store.readSnapshot(taskId).task().generation());
            assertEquals(committed.snapshot().task().history().get(0).messageId(),
                    store.readSnapshot(taskId).task().history().get(0).messageId(),
                    "the committed input is preserved in the authoritative history");
            TaskPushNotificationConfig stored = configsOf(taskId).get(0);
            assertEquals("c1", stored.id());
            assertEquals("1.1", configs.getProtocolVersion(taskId, "c1"));
            assertEquals(committed, evidence.handedOff.get(), "the exact confirmed mutation is handed off");
            assertEquals("1.1", evidence.versionAtHandoff.get(),
                    "the versioned webhook is visible before the first eligible delivery");
            assertEquals(List.of("handoff", "dispatched"), evidence.order);
            assertEquals(committed.events(), observerEvents(observer, committed.events().size()),
                    "publication delivers the committed batch after the handoff");
            assertTrue(store.validateExecutionClaim(claim));
        } finally {
            assertTrue(store.compareAndReleaseExecutionClaim(claim));
        }
    }

    @Test
    void joinedEnrollmentCommitsExistingTaskInputAndConfig() throws Exception {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        store.mutate(taskId, current -> JpaAtomicTaskMutationTest.plan(taskId, 1));
        ExecutionClaim claim = owners.acquire(taskId, "live-owner", ExecutionClaim.Mode.LIVE, LEASE).orElseThrow();
        EventQueue observer = queues.createOrTap(taskId);
        HandoffEvidence evidence = new HandoffEvidence();
        try {
            CommittedMutation committed = processor.commitJoinedAndPublishForLive(taskId, enrollment, configs,
                    config(taskId, "c1", "https://example.test/hook"), "1.0", claim,
                    current -> TaskMutationPlanner.planInput(current,
                            pending(taskId, "ctx-" + taskId, null), MutationOrigin.USER),
                    evidence.handoff(configs, taskId, "c1"));

            assertEquals(2, committed.snapshot().task().generation());
            assertEquals(committed.snapshot().revision(), store.readSnapshot(taskId).revision(),
                    "the confirmed snapshot is the committed authoritative state");
            assertEquals(committed.snapshot().task().history().get(0).messageId(),
                    store.readSnapshot(taskId).task().history().get(0).messageId());
            assertEquals(1, configsOf(taskId).size());
            assertEquals(committed.events(), observerEvents(observer, committed.events().size()));
        } finally {
            assertTrue(store.compareAndReleaseExecutionClaim(claim));
        }
    }

    @Test
    void neitherWriteIsVisibleToAnIndependentReaderBeforeCommit() throws Exception {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        store.mutate(taskId, current -> JpaAtomicTaskMutationTest.plan(taskId, 1));
        ExecutionClaim claim = owners.acquire(taskId, "joined-owner", ExecutionClaim.Mode.LIVE, LEASE).orElseThrow();
        String before = readTaskData(taskId);
        assertNotNull(before);
        CountDownLatch flushed = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            java.util.concurrent.Future<CommittedMutation> future = worker.submit(() -> transactions
                    .enrollAndHoldAfterFlush(taskId, claim, config(taskId, "c1", "https://example.test/hook"),
                            "1.1", current -> new MutationPlan(
                                    JpaAtomicTaskMutationTest.task(taskId, 2, TaskState.TASK_STATE_COMPLETED),
                                    List.<StreamingEventKind>of(JpaAtomicTaskMutationTest.event(taskId, 2,
                                            TaskState.TASK_STATE_COMPLETED)), true),
                            flushed, finish));
            assertTrue(flushed.await(10, TimeUnit.SECONDS), "the joined transaction reached its flush");

            assertEquals(before, readTaskData(taskId),
                    "an independent PostgreSQL connection cannot see the staged Task write before commit");
            assertFalse(configRowVisible(taskId, "c1"),
                    "an independent PostgreSQL connection cannot see the staged config write before commit");
            assertNull(configsOf(taskId).stream().filter(c -> "c1".equals(c.id())).findFirst().orElse(null),
                    "a fresh store transaction cannot see the staged config either");

            finish.countDown();
            CommittedMutation mutation = future.get(10, TimeUnit.SECONDS);
            assertEquals(2, mutation.snapshot().task().generation());
            assertNotEquals(before, readTaskData(taskId));
            assertTrue(configRowVisible(taskId, "c1"));
            assertEquals(2, store.readSnapshot(taskId).task().generation());
            assertEquals(1, configsOf(taskId).size());
        } finally {
            finish.countDown();
            worker.shutdownNow();
            store.compareAndReleaseExecutionClaim(claim);
        }
    }

    @Test
    void staleGenerationGuardRollsBackTheStagedEnrollmentAndTheTaskWrite() throws Exception {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        store.mutate(taskId, current -> JpaAtomicTaskMutationTest.plan(taskId, 1));
        // The competing commit advances the generation before the joined transaction takes its locks,
        // so the supplied ifGenerationMatch guard is stale inside the joined transaction.
        store.mutate(taskId, current -> JpaAtomicTaskMutationTest.plan(taskId, 2));
        ExecutionClaim claim = owners.acquire(taskId, "live-owner", ExecutionClaim.Mode.LIVE, LEASE).orElseThrow();
        EventQueue observer = queues.createOrTap(taskId);
        HandoffEvidence evidence = new HandoffEvidence();
        try {
            TaskMutationNotCommittedException refusal = assertThrows(TaskMutationNotCommittedException.class,
                    () -> processor.commitJoinedAndPublishForLive(taskId, enrollment, configs,
                            config(taskId, "c1", "https://example.test/hook"), "1.1", claim,
                            current -> TaskMutationPlanner.planInput(current,
                                    pending(taskId, "ctx-" + taskId,
                                            MessageSendConfiguration.builder()
                                                    .taskPushNotificationConfig(config(taskId, "c1",
                                                            "https://example.test/hook"))
                                                    .ifGenerationMatch(1L).build()),
                                    MutationOrigin.USER),
                            evidence.handoff(configs, taskId, "c1")));
            assertTrue(refusal.getCause() instanceof org.a2aproject.sdk.spec.TaskGenerationMismatchError,
                    "the generation guard is preserved as the typed cause");
            assertEquals(2, store.readSnapshot(taskId).task().generation(),
                    "the guard failure leaves the authoritative Task at the competing generation");
            assertTrue(configsOf(taskId).isEmpty(), "the staged enrollment rolled back with the guard failure");
            assertNull(evidence.handedOff.get(), "no mailbox handoff runs for a non-commit");
            assertEquals(0, observer.size(), "nothing is published for a non-commit");
            assertTrue(store.validateExecutionClaim(claim));
        } finally {
            store.compareAndReleaseExecutionClaim(claim);
        }
    }

    @Test
    void existingConfigurationIsPreservedWhenEnrollmentIsRejected() throws Exception {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        store.mutate(taskId, current -> JpaAtomicTaskMutationTest.plan(taskId, 1));
        configs.setInfo(TaskPushNotificationConfig.builder().id(taskId).taskId(taskId)
                .url("https://example.test/first").build(), "1.0");
        ExecutionClaim claim = owners.acquire(taskId, "live-owner", ExecutionClaim.Mode.LIVE, LEASE).orElseThrow();
        try {
            // The default config ID already exists; an explicit conflicting delivery version is a
            // definitive rejection from the configuration store inside the joined transaction.
            org.a2aproject.sdk.spec.InvalidParamsError refusal = assertThrows(
                    org.a2aproject.sdk.spec.InvalidParamsError.class,
                    () -> processor.commitJoinedAndPublishForLive(taskId, enrollment, configs,
                            TaskPushNotificationConfig.builder().id(taskId).taskId(taskId)
                                    .url("https://example.test/replacement").protocolVersion("1.1").build(),
                            "1.1", claim,
                            current -> TaskMutationPlanner.planInput(current,
                                    pending(taskId, "ctx-" + taskId, null), MutationOrigin.USER),
                            mutation -> () -> { }));
            assertTrue(refusal.getMessage().contains("delivery version"),
                    "the configuration-store rejection is definitive: " + refusal.getMessage());

            List<TaskPushNotificationConfig> remaining = configsOf(taskId);
            assertEquals(1, remaining.size());
            assertEquals(taskId, remaining.get(0).id());
            assertEquals("https://example.test/first", remaining.get(0).url(),
                    "the existing configuration value is preserved");
            assertEquals("1.0", configs.getProtocolVersion(taskId, taskId),
                    "the existing delivery version is preserved");
            assertEquals(1, store.readSnapshot(taskId).task().generation(), "the Task write rolled back too");
        } finally {
            store.compareAndReleaseExecutionClaim(claim);
        }
    }

    @Test
    void enrollmentStoreFailureRollsBackBothWrites() throws Exception {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        store.mutate(taskId, current -> JpaAtomicTaskMutationTest.plan(taskId, 1));
        ExecutionClaim claim = owners.acquire(taskId, "live-owner", ExecutionClaim.Mode.LIVE, LEASE).orElseThrow();
        PushNotificationConfigStore failing = failingConfigStore();
        try {
            TaskMutationNotCommittedException refusal = assertThrows(TaskMutationNotCommittedException.class,
                    () -> processor.commitJoinedAndPublishForLive(taskId, enrollment, failing,
                            config(taskId, "c1", "https://example.test/hook"), "1.1", claim,
                            current -> TaskMutationPlanner.planInput(current,
                                    pending(taskId, "ctx-" + taskId, null), MutationOrigin.USER),
                            mutation -> () -> { }));
            assertEquals("simulated enrollment-store failure", refusal.getCause().getMessage());
            assertTrue(configsOf(taskId).isEmpty(), "the failed enrollment stored no configuration");
            assertEquals(1, store.readSnapshot(taskId).task().generation(),
                    "the Task mutation did not commit after the enrollment-store failure");
        } finally {
            store.compareAndReleaseExecutionClaim(claim);
        }
    }

    @Test
    void independentStoresAreRefusedBeforeAnyWrite() {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        InMemoryPushNotificationConfigStore independent = new InMemoryPushNotificationConfigStore();
        assertFalse(enrollment.supportsCombinedInput(independent),
                "an independent configuration store does not share the transaction");
        assertThrows(UnsupportedOperationError.class, () -> processor.commitJoinedAndPublishForLive(taskId,
                enrollment, independent, config(taskId, "c1", "https://example.test/hook"), "1.1",
                new ExecutionClaim(taskId, "owner", ExecutionClaim.Mode.LIVE, 1,
                        java.time.Instant.now().plus(LEASE)),
                current -> JpaAtomicTaskMutationTest.plan(taskId, 1), mutation -> () -> { }));
        assertNull(store.readSnapshot(taskId), "no Task row was written for the refused enrollment");
        assertTrue(configsOf(taskId).isEmpty());
        assertFalse(store.liveCohortEnabled(), "JPA durable live admission stays disabled");
    }

    @Test
    void unknownOutcomeKeepsTheCommittedInputAndFollowsFencedRecovery() throws Exception {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        store.mutate(taskId, current -> JpaAtomicTaskMutationTest.plan(taskId, 1));
        ExecutionClaim claim = owners.acquire(taskId, "live-owner", ExecutionClaim.Mode.LIVE, LEASE).orElseThrow();
        EventQueue observer = queues.createOrTap(taskId);
        try {
            assertThrows(TaskMutationOutcomeUnknownException.class, () -> processor.commitJoinedAndPublishForLive(
                    taskId, outcomeLosingEnrollment(taskId), configs,
                    config(taskId, "c1", "https://example.test/hook"), "1.1", claim,
                    current -> TaskMutationPlanner.planInput(current, pending(taskId, "ctx-" + taskId, null),
                            MutationOrigin.USER),
                    mutation -> () -> { }));

            // The caller-owned transaction really committed; only its outcome was lost.
            assertEquals(2, store.readSnapshot(taskId).task().generation());
            assertEquals(1, configsOf(taskId).size());
            assertEquals(0, observer.size(), "speculative publication stays suppressed for an unknown outcome");

            // Unknown storage outcomes follow fenced recovery: the exact failed token is replaced by a
            // higher RECOVERY epoch which only terminalizes the task and preserves the committed input.
            ExecutionClaim settled = store.settleUnknownExecutionClaim(claim);
            assertNotNull(settled, "the unknown outcome settles the exact failed token into recovery");
            assertEquals(ExecutionClaim.Mode.RECOVERY, settled.mode());
            assertEquals(claim.epoch() + 1, settled.epoch(), "the failed token was fenced to a higher epoch");
            assertFalse(store.validateExecutionClaim(claim), "the failed token lost admission");
            try (ProcessLocalExecutionRecovery recovery = new ProcessLocalExecutionRecovery(store, processor)) {
                recovery.recover(settled);
            }
            Task terminal = store.get(taskId);
            assertEquals(TaskState.TASK_STATE_FAILED, terminal.status().state(),
                    "fenced recovery terminalizes the task whose input outcome was unknown");
            assertEquals(3, terminal.generation());
            assertFalse(terminal.history().isEmpty(), "recovery preserves the committed history");
            assertEquals(1, configsOf(taskId).size(), "the committed enrollment survives recovery");

            assertNull(store.currentExecutionClaim(taskId),
                    "the exact recovery claim is released after terminalization");
            assertFalse(store.validateExecutionClaim(claim));
        } finally {
            store.compareAndReleaseExecutionClaim(claim);
        }
    }

    private CombinedInputEnrollment outcomeLosingEnrollment(String taskId) {
        return new CombinedInputEnrollment() {
            @Override
            public boolean supportsCombinedInput(PushNotificationConfigStore configStore) {
                return enrollment.supportsCombinedInput(configStore);
            }

            @Override
            public CommittedMutation enrollAndCommit(PushNotificationConfigStore configStore, String joinedTaskId,
                    ExecutionClaim liveClaim, TaskPushNotificationConfig config, String protocolVersion,
                    org.a2aproject.sdk.server.tasks.TaskMutation mutation,
                    org.a2aproject.sdk.server.tasks.TaskCommitSlotCallback slotCallback) {
                enrollment.enrollAndCommit(configStore, joinedTaskId, liveClaim, config, protocolVersion, mutation,
                        slotCallback);
                throw new TaskMutationOutcomeUnknownException(joinedTaskId,
                        "simulated outcome loss after a real commit");
            }
        };
    }

    /** A same-unit configuration store whose in-transaction enrollment always fails. */
    private PushNotificationConfigStore failingConfigStore() {
        PushNotificationConfigStore real = configs;
        return (PushNotificationConfigStore) Proxy.newProxyInstance(
                PushNotificationConfigStore.class.getClassLoader(),
                new Class<?>[] {PushNotificationConfigStore.class, SharedTransactionConfigStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("setInfoInTransaction")) {
                        throw new IllegalStateException("simulated enrollment-store failure");
                    }
                    if (method.getName().equals("persistenceUnitName")) {
                        return "a2a-java";
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static TaskPushNotificationConfig config(String taskId, String configId, String url) {
        return TaskPushNotificationConfig.builder().id(configId).taskId(taskId).url(url).build();
    }

    private static PendingTaskInput pending(String taskId, String contextId,
            @org.jspecify.annotations.Nullable MessageSendConfiguration configuration) {
        Message message = Message.builder().messageId("m-" + UUID.randomUUID()).role(Message.Role.ROLE_USER)
                .taskId(taskId).contextId(contextId).parts(List.of(new TextPart("joined input"))).build();
        return new PendingTaskInput(message, List.of(), configuration, Map.of(),
                new PendingTaskInput.Admission(taskId, contextId, null, true, false));
    }

    private List<TaskPushNotificationConfig> configsOf(String taskId) {
        return configs.getInfo(new org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams(taskId, 10, "", ""))
                .configs();
    }

    private static List<StreamingEventKind> observerEvents(EventQueue observer, int expected) throws Exception {
        java.util.List<StreamingEventKind> events = new java.util.ArrayList<>();
        while (events.size() < expected) {
            events.add((StreamingEventKind) observer.dequeueEventItem(5000).getEvent());
        }
        return events;
    }

    private String readTaskData(String taskId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT task_data FROM a2a_tasks WHERE task_id = ?")) {
            statement.setString(1, taskId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private boolean configRowVisible(String taskId, String configId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT task_id FROM a2a_push_notification_configs WHERE task_id = ? AND config_id = ?")) {
            statement.setString(1, taskId);
            statement.setString(2, configId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }
}

/** Test transaction support: holds the caller-owned combined transaction open after its flush. */
@ApplicationScoped
class JpaLiveEnrollmentTestTransactions {

    @Inject
    JpaCombinedInputEnrollment enrollment;

    @Inject
    org.a2aproject.sdk.server.tasks.PushNotificationConfigStore configStore;

    private final ThreadLocal<Runnable> afterTaskFlush = new ThreadLocal<>();

    public CommittedMutation enrollAndHoldAfterFlush(String taskId, ExecutionClaim claim,
            TaskPushNotificationConfig config, String protocolVersion,
            org.a2aproject.sdk.server.tasks.TaskMutation mutation, CountDownLatch flushed,
            CountDownLatch finish) {
        afterTaskFlush.set(() -> {
            flushed.countDown();
            awaitTransaction(finish);
        });
        try {
            return enrollment.enrollAndCommit(configStore, taskId, claim, config, protocolVersion, mutation,
                    org.a2aproject.sdk.server.tasks.TaskCommitSlotCallback.NONE);
        } finally {
            afterTaskFlush.remove();
        }
    }

    // The synchronous observer runs on the writer thread after persist() flushes the terminal Task.
    void afterTerminalTaskFlush(@Observes TaskFinalizedEvent event) {
        Runnable barrier = afterTaskFlush.get();
        if (barrier != null) {
            barrier.run();
        }
    }

    private static void awaitTransaction(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test transaction barrier timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("test transaction barrier interrupted", interrupted);
        }
    }
}
