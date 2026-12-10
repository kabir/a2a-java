package org.a2aproject.sdk.server.requesthandlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.events.EventEnqueueHook;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.EventQueueItem;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.ExecutionClaimAuthority;
import org.a2aproject.sdk.server.tasks.ExecutionClaim.Mode;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStoreTestSupport;
import org.a2aproject.sdk.server.tasks.ProcessLocalExecutionRecovery;
import org.a2aproject.sdk.server.tasks.TaskCommitSlotCallback;
import org.a2aproject.sdk.server.tasks.TaskEnrollmentCoordinator;
import org.a2aproject.sdk.server.tasks.TaskMutation;
import org.a2aproject.sdk.server.tasks.TaskMutationNotCommittedException;
import org.a2aproject.sdk.server.tasks.TaskMutationOutcomeUnknownException;
import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskGenerationMismatchError;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;

/** Existing-task ordinary input: guarded atomic commit, enrollment-before-input, partial-effect reporting. */
class OrdinaryInputMutationTest {

    private static final AgentExecutor IDLE = new AgentExecutor() {
        @Override
        public void execute(RequestContext context, AgentEmitter emitter) {
            emitter.complete();
        }

        @Override
        public void cancel(RequestContext context, AgentEmitter emitter) {
        }
    };

    private OrdinaryInputTestSupport fixture;

    private static final class DefaultOffCustomAtomicAuthority extends InMemoryTaskStore {
        private int ordinaryMutationCalls;
        private int claimGuardCalls;

        @Override
        public CommittedMutation mutate(String taskId, TaskMutation mutation, TaskCommitSlotCallback callback) {
            ordinaryMutationCalls++;
            return super.mutate(taskId, mutation, callback);
        }

        @Override
        public CommittedMutation mutateWithoutExecutionClaim(String taskId, TaskMutation mutation,
                TaskCommitSlotCallback callback) {
            claimGuardCalls++;
            throw new UnsupportedOperationException("claim-specific artifact arbitration is disabled");
        }
    }

    @AfterEach
    void stop() {
        if (fixture != null) {
            fixture.stop();
        }
    }

    private void seedWorkingTask(String id) {
        fixture.taskStore.save(Task.builder().id(id).contextId("ctx")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).history(List.of())
                .artifacts(List.of()).timeline(List.of()).generation(1).build(), false);
    }

    private static TaskPushNotificationConfig hook() {
        return TaskPushNotificationConfig.builder().url("http://hook.example/").build();
    }

    private static SendInputParams input(String taskId, MessageSendConfiguration config) {
        return SendInputParams.builder()
                .message(OrdinaryInputTestSupport.userMessage("m-" + System.nanoTime(), "more", taskId, "ctx"))
                .configuration(config).build();
    }

    @Test
    void guardedInputCommitsOnceWithAdvancedGenerationAndReturnsCommittedView() throws Exception {
        fixture = new OrdinaryInputTestSupport(IDLE);
        seedWorkingTask("t1");
        EventKind result = fixture.handler.onSendInput(input("t1",
                MessageSendConfiguration.builder().returnImmediately(true).ifGenerationMatch(1L).build()),
                OrdinaryInputTestSupport.context(false));
        // The returned view is the committed input snapshot; the IDLE executor may advance the stored task later.
        Task returned = assertInstanceOf(Task.class, result);
        assertEquals(1, returned.history().stream().filter(m -> m.messageId().startsWith("m-")).count());
        List<org.a2aproject.sdk.spec.TimelineEntry> inputEntries = returned.timeline().stream()
                .filter(t -> t.entry() instanceof org.a2aproject.sdk.spec.TimelineEntry.MessageValue).toList();
        assertEquals(1, inputEntries.size(), "the input is recorded once");
        assertEquals(2, inputEntries.get(0).generation(),
                "the guarded input advanced the seeded generation 1 by exactly one");
    }

    @Test
    void staleGuardRejectsBeforeAnyInputButEnrollmentStaysVisibleAndIsReported() {
        fixture = new OrdinaryInputTestSupport(IDLE);
        seedWorkingTask("t1");
        A2AError error = assertThrows(TaskGenerationMismatchError.class, () -> fixture.handler.onSendInput(input("t1",
                MessageSendConfiguration.builder().ifGenerationMatch(99L).taskPushNotificationConfig(hook()).build()),
                OrdinaryInputTestSupport.context(false)));
        Task stored = fixture.taskStore.get("t1");
        assertEquals(1, stored.generation(), "rejected input must not advance the generation");
        assertTrue(stored.history().isEmpty(), "rejected input must not be recorded");
        assertEquals(1, fixture.configWrites.size(), "enrollment preceded the input commit");
        assertTrue(fixture.configDeletes.isEmpty(), "the visible enrollment is never deleted or restored");
        assertEquals("t1", error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_TASK_ID));
        assertEquals(Boolean.TRUE, error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_CONFIG_ENROLLED));
        assertEquals("not-committed", error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_INPUT_OUTCOME));
    }

    private static final String CONCURRENT_URL = "http://concurrent.example/";

    /** A concurrent config update that lands after enrollment but before the input mutation. */
    private static final class ConcurrentUpdatingStore extends InMemoryTaskStore {
        private final InMemoryPushNotificationConfigStore configs;
        private final AtomicBoolean armed = new AtomicBoolean(true);
        private final RuntimeException failure;

        ConcurrentUpdatingStore(InMemoryPushNotificationConfigStore configs, RuntimeException failure) {
            this(configs, failure, false);
        }

        ConcurrentUpdatingStore(InMemoryPushNotificationConfigStore configs, RuntimeException failure,
                boolean liveCohortEnabled) {
            super(liveCohortEnabled);
            this.configs = configs;
            this.failure = failure;
        }

        @Override
        public CommittedMutation mutate(String taskId, TaskMutation mutation, TaskCommitSlotCallback callback) {
            if (armed.compareAndSet(true, false)) {
                String enrolledId = configs.getInfo(
                        new org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams(taskId))
                        .configs().get(0).id();
                configs.setInfo(TaskPushNotificationConfig.builder().taskId(taskId).id(enrolledId)
                        .url(CONCURRENT_URL).build());
                if (failure != null) {
                    throw failure;
                }
            }
            return super.mutate(taskId, mutation, callback);
        }
    }

    private static String survivingUrl(InMemoryPushNotificationConfigStore configs) {
        return configs.getInfo(new org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams("t1"))
                .configs().get(0).url();
    }

    @Test
    void concurrentConfigUpdateBetweenEnrollmentAndGuardRejectionSurvives() {
        InMemoryPushNotificationConfigStore configs = new InMemoryPushNotificationConfigStore();
        // armed with no failure: the update lands mid-request, then the stale guard rejects.
        fixture = new OrdinaryInputTestSupport(IDLE, configs, new ConcurrentUpdatingStore(configs, null));
        seedWorkingTask("t1");
        A2AError error = assertThrows(TaskGenerationMismatchError.class, () -> fixture.handler.onSendInput(input("t1",
                MessageSendConfiguration.builder().ifGenerationMatch(99L).taskPushNotificationConfig(hook()).build()),
                OrdinaryInputTestSupport.context(false)));
        assertEquals(CONCURRENT_URL, survivingUrl(configs),
                "failure handling must not revert or delete a concurrent update");
        assertTrue(fixture.configDeletes.isEmpty(), "no delete or restore after a partial effect");
        assertEquals("t1", error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_TASK_ID));
        assertEquals(1, fixture.taskStore.get("t1").generation(), "rejected input stays uncommitted");
    }

    @Test
    void commitFailureAfterEnrollmentReportsPartialEffectAndConcurrentUpdateSurvives() {
        InMemoryPushNotificationConfigStore configs = new InMemoryPushNotificationConfigStore();
        fixture = new OrdinaryInputTestSupport(IDLE, configs, new ConcurrentUpdatingStore(configs,
                new TaskMutationNotCommittedException("t1", "injected commit failure"), true));
        seedWorkingTask("t1");
        A2AError error = assertThrows(A2AError.class, () -> fixture.handler.onSendInput(input("t1",
                MessageSendConfiguration.builder().taskPushNotificationConfig(hook()).build()),
                OrdinaryInputTestSupport.context(false)));
        assertEquals(1, fixture.taskStore.get("t1").generation());
        assertEquals(1, fixture.configWrites.size());
        assertTrue(fixture.configDeletes.isEmpty(), "existing-task enrollment is never routed to orphan cleanup");
        assertEquals(CONCURRENT_URL, survivingUrl(configs), "a concurrent update must survive commit failure");
        assertEquals("t1", error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_TASK_ID));
        assertEquals(Boolean.TRUE, error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_CONFIG_ENROLLED));
        assertEquals("not-committed", error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_INPUT_OUTCOME));
        assertTrue(error.getDetails().containsKey(TaskEnrollmentCoordinator.DETAIL_CONFIG_ID));
        assertEquals(1, fixture.taskStore.get("t1").generation(), "definitive noncommit leaves storage unchanged");
        assertNull(fixture.taskStore.currentExecutionClaim("t1"),
                "a definitive noncommit releases the ordinary claim without recovery quarantine");
    }

    @Test
    void streamingCommitFailureAfterEnrollmentReportsTheSamePartialEffectAsUnary() {
        InMemoryPushNotificationConfigStore configs = new InMemoryPushNotificationConfigStore();
        fixture = new OrdinaryInputTestSupport(IDLE, configs, new ConcurrentUpdatingStore(configs,
                new TaskMutationNotCommittedException("t1", "injected commit failure")));
        seedWorkingTask("t1");
        A2AError error = assertThrows(A2AError.class, () -> fixture.handler.onSendInputStream(input("t1",
                MessageSendConfiguration.builder().taskPushNotificationConfig(hook()).build()),
                OrdinaryInputTestSupport.context(false)));
        assertEquals("not-committed", error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_INPUT_OUTCOME));
        assertEquals(CONCURRENT_URL, survivingUrl(configs));
        assertTrue(fixture.configDeletes.isEmpty());
    }

    @Test
    void indeterminateCommitOutcomeIsReportedAsUnknownNotNotCommitted() {
        InMemoryPushNotificationConfigStore configs = new InMemoryPushNotificationConfigStore();
        fixture = new OrdinaryInputTestSupport(IDLE, configs, new ConcurrentUpdatingStore(configs,
                new org.a2aproject.sdk.server.tasks.TaskMutationOutcomeUnknownException("t1", "lost connection")));
        seedWorkingTask("t1");
        A2AError error = assertThrows(A2AError.class, () -> fixture.handler.onSendInput(input("t1",
                MessageSendConfiguration.builder().taskPushNotificationConfig(hook()).build()),
                OrdinaryInputTestSupport.context(false)));
        assertEquals("unknown", error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_INPUT_OUTCOME));
        assertTrue(fixture.configDeletes.isEmpty());
    }

    @Test
    void streamingInputReportsTheSamePartialEffectAsUnary() {
        fixture = new OrdinaryInputTestSupport(IDLE);
        seedWorkingTask("t1");
        A2AError error = assertThrows(A2AError.class, () -> fixture.handler.onSendInputStream(input("t1",
                MessageSendConfiguration.builder().ifGenerationMatch(99L).taskPushNotificationConfig(hook()).build()),
                OrdinaryInputTestSupport.context(false)));
        assertEquals(Boolean.TRUE, error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_CONFIG_ENROLLED));
        assertEquals(1, fixture.taskStore.get("t1").generation());
        assertTrue(fixture.configDeletes.isEmpty());
    }

    @Test
    void artifactOnlyInputOnExistingTaskCommitsWithoutInvokingTheExecutor() throws Exception {
        AtomicBoolean invoked = new AtomicBoolean();
        fixture = new OrdinaryInputTestSupport(new AgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                invoked.set(true);
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter emitter) {
            }
        });
        seedWorkingTask("t1");
        TaskArtifactUpdateEvent artifact = TaskArtifactUpdateEvent.builder().taskId("t1").contextId("ctx")
                .artifact(Artifact.builder().artifactId("a1").parts(new TextPart("d")).build()).build();
        EventKind result = fixture.handler.onSendInput(SendInputParams.builder()
                .artifactUpdates(List.of(artifact)).build(), OrdinaryInputTestSupport.context(true));
        Task stored = fixture.taskStore.get("t1");
        assertEquals(1, stored.artifacts().size());
        assertEquals(org.a2aproject.sdk.spec.Message.Role.ROLE_USER, stored.artifacts().get(0).role());
        assertFalse(invoked.get(), "artifact-only input is a mutation, not an executor invocation");
        assertInstanceOf(Task.class, result);
    }

    @Test
    void artifactOnlyInputCommitsUnderAnOrdinaryClaimWhenGuardsPass() {
        fixture = new OrdinaryInputTestSupport(IDLE, new InMemoryPushNotificationConfigStore(),
                new InMemoryTaskStore(true));
        seedWorkingTask("ordinary-artifact-claim");
        ExecutionClaimAuthority authority = fixture.taskStore;
        ExecutionClaim ordinary = authority.acquireExecutionClaim("ordinary-artifact-claim", "ordinary-owner",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1)).orElseThrow();

        EventKind result = fixture.handler.onSendInput(artifactOnlyInput("ordinary-artifact-claim", 1L),
                liveEnabledContext());

        Task committed = assertInstanceOf(Task.class, result);
        assertEquals(2, committed.generation());
        assertEquals("artifact-ordinary-artifact-claim", committed.artifacts().get(0).artifactId());
        assertEquals(ordinary, authority.currentExecutionClaim("ordinary-artifact-claim"));
    }

    @Test
    void defaultOffCustomAuthorityUsesOrdinaryArtifactMutationWithoutClaimOperation() {
        DefaultOffCustomAtomicAuthority authority = new DefaultOffCustomAtomicAuthority();
        assertFalse(authority.liveCohortEnabled());
        fixture = new OrdinaryInputTestSupport(IDLE, new InMemoryPushNotificationConfigStore(), authority);
        seedWorkingTask("default-off-custom-artifact");

        Task committed = assertInstanceOf(Task.class, fixture.handler.onSendInput(
                artifactOnlyInput("default-off-custom-artifact", 1L), liveEnabledContext()));

        assertEquals(2, committed.generation(), "the ordinary artifact mutation preserves its generation guard");
        assertEquals("artifact-default-off-custom-artifact", committed.artifacts().get(0).artifactId());
        assertEquals(1, authority.ordinaryMutationCalls);
        assertEquals(0, authority.claimGuardCalls,
                "a default-off custom authority must not receive the cohort-specific mutation call");
    }

    @Test
    void artifactOnlyInputUnderLiveClaimReturnsUnsupportedWithoutMutation() {
        fixture = new OrdinaryInputTestSupport(IDLE, new InMemoryPushNotificationConfigStore(),
                new InMemoryTaskStore(true));
        seedWorkingTask("live-artifact-claim");
        ExecutionClaimAuthority authority = fixture.taskStore;
        authority.acquireExecutionClaim("live-artifact-claim", "live-owner", ExecutionClaim.Mode.LIVE,
                Duration.ofMinutes(1)).orElseThrow();
        var before = fixture.taskStore.readSnapshot("live-artifact-claim");

        assertThrows(UnsupportedOperationError.class, () -> fixture.handler.onSendInput(
                artifactOnlyInput("live-artifact-claim", 1L), liveEnabledContext()));

        assertEquals(before, fixture.taskStore.readSnapshot("live-artifact-claim"));
        assertThrows(UnsupportedOperationError.class, () -> fixture.handler.onSendInputStream(
                artifactOnlyInput("live-artifact-claim", 1L), liveEnabledContext()));
        assertEquals(before, fixture.taskStore.readSnapshot("live-artifact-claim"));
    }

    @Test
    void artifactInputAfterEitherOwnerIsFencedIsPreservedByRecovery() {
        fixture = new OrdinaryInputTestSupport(IDLE, new InMemoryPushNotificationConfigStore(),
                new InMemoryTaskStore(true));
        ExecutionClaimAuthority authority = fixture.taskStore;

        for (ExecutionClaim.Mode priorMode : List.of(ExecutionClaim.Mode.ORDINARY, ExecutionClaim.Mode.LIVE)) {
            String taskId = "artifact-first-" + priorMode.name().toLowerCase();
            seedWorkingTask(taskId);
            ExecutionClaim owner = authority.acquireExecutionClaim(taskId, "owner-" + priorMode,
                    priorMode, Duration.ofMinutes(1)).orElseThrow();
            ExecutionClaim recoveryClaim = authority.fenceExecutionClaim(owner, "recovery-" + priorMode,
                    Duration.ofMinutes(1)).orElseThrow();

            Task committed = assertInstanceOf(Task.class,
                    fixture.handler.onSendInput(artifactOnlyInput(taskId, 1L), liveEnabledContext()));
            assertEquals(2, committed.generation());
            assertEquals(1, committed.artifacts().size());

            try (ProcessLocalExecutionRecovery recovery = new ProcessLocalExecutionRecovery(authority,
                    fixture.processor)) {
                recovery.recover(recoveryClaim);
            }
            Task recovered = fixture.taskStore.get(taskId);
            assertEquals(TaskState.TASK_STATE_FAILED, recovered.status().state());
            assertEquals(3, recovered.generation());
            assertEquals("artifact-" + taskId, recovered.artifacts().get(0).artifactId());
        }
    }

    @Test
    void terminalizationFirstRejectsLaterArtifactInputForEitherPriorOwnerMode() {
        fixture = new OrdinaryInputTestSupport(IDLE, new InMemoryPushNotificationConfigStore(),
                new InMemoryTaskStore(true));
        ExecutionClaimAuthority authority = fixture.taskStore;

        for (ExecutionClaim.Mode priorMode : List.of(ExecutionClaim.Mode.ORDINARY, ExecutionClaim.Mode.LIVE)) {
            String taskId = "terminal-first-" + priorMode.name().toLowerCase();
            seedWorkingTask(taskId);
            ExecutionClaim owner = authority.acquireExecutionClaim(taskId, "owner-" + priorMode,
                    priorMode, Duration.ofMinutes(1)).orElseThrow();
            try (ProcessLocalExecutionRecovery recovery = new ProcessLocalExecutionRecovery(authority,
                    fixture.processor)) {
                recovery.recover(owner);
            }

            Task failed = fixture.taskStore.get(taskId);
            assertEquals(TaskState.TASK_STATE_FAILED, failed.status().state());
            assertThrows(A2AError.class, () -> fixture.handler.onSendInputStream(
                    artifactOnlyInput(taskId, failed.generation()), liveEnabledContext()));
            Task unchanged = fixture.taskStore.get(taskId);
            assertEquals(failed.generation(), unchanged.generation());
            assertTrue(unchanged.artifacts().isEmpty());
        }
    }

    @Test
    void staleGenerationStillRejectsArtifactInputUnderRecoveryClaim() {
        fixture = new OrdinaryInputTestSupport(IDLE, new InMemoryPushNotificationConfigStore(),
                new InMemoryTaskStore(true));
        String taskId = "stale-artifact-in-recovery";
        seedWorkingTask(taskId);
        ExecutionClaimAuthority authority = fixture.taskStore;
        ExecutionClaim owner = authority.acquireExecutionClaim(taskId, "ordinary-owner", ExecutionClaim.Mode.ORDINARY,
                Duration.ofMinutes(1)).orElseThrow();
        authority.fenceExecutionClaim(owner, "recovery-owner", Duration.ofMinutes(1)).orElseThrow();
        var before = fixture.taskStore.readSnapshot(taskId);

        assertThrows(TaskGenerationMismatchError.class, () -> fixture.handler.onSendInput(
                artifactOnlyInput(taskId, 99L), liveEnabledContext()));
        assertEquals(before, fixture.taskStore.readSnapshot(taskId));
    }

    @Test
    void generationExhaustionRetainsRecoveryClaimAndActiveTask() {
        fixture = new OrdinaryInputTestSupport(IDLE, new InMemoryPushNotificationConfigStore(),
                new InMemoryTaskStore(true));
        String taskId = "generation-exhaustion-recovery";
        fixture.taskStore.save(Task.builder().id(taskId).contextId("ctx")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of())
                .generation(Long.MAX_VALUE).build(), false);
        ExecutionClaimAuthority authority = fixture.taskStore;
        ExecutionClaim owner = authority.acquireExecutionClaim(taskId, "ordinary-owner", ExecutionClaim.Mode.ORDINARY,
                Duration.ofMinutes(1)).orElseThrow();

        try (ProcessLocalExecutionRecovery recovery = new ProcessLocalExecutionRecovery(authority, fixture.processor)) {
            recovery.recover(owner);
        }

        assertEquals(TaskState.TASK_STATE_WORKING, fixture.taskStore.get(taskId).status().state());
        ExecutionClaim recoveryClaim = authority.currentExecutionClaim(taskId);
        assertNotNull(recoveryClaim);
        assertEquals(ExecutionClaim.Mode.RECOVERY, recoveryClaim.mode());
        assertFalse(recoveryClaim.expiresAt().isAfter(Instant.now()),
                "generation exhaustion leaves the failed recovery record expired for retry");
        assertTrue(authority.acquireExecutionClaim(taskId, "ordinary-after-expiry", ExecutionClaim.Mode.ORDINARY,
                Duration.ofMinutes(1)).isEmpty());
        assertTrue(authority.acquireExecutionClaim(taskId, "live-after-expiry", ExecutionClaim.Mode.LIVE,
                Duration.ofMinutes(1)).isEmpty());
    }

    private static SendInputParams artifactOnlyInput(String taskId, long expectedGeneration) {
        TaskArtifactUpdateEvent artifact = TaskArtifactUpdateEvent.builder().taskId(taskId).contextId("ctx")
                .artifact(Artifact.builder().artifactId("artifact-" + taskId).parts(new TextPart("data")).build())
                .build();
        return SendInputParams.builder().artifactUpdates(List.of(artifact))
                .configuration(MessageSendConfiguration.builder().ifGenerationMatch(expectedGeneration).build())
                .build();
    }

    private static ServerCallContext liveEnabledContext() {
        ServerCallContext context = OrdinaryInputTestSupport.context(true);
        context.attachInterfaceRegistration(new InterfaceRegistration(TransportProtocol.JSONRPC, "http://example.com",
                null, Set.of("0.3", "1.0", "1.1"), true));
        return context;
    }

    @Test
    void userArtifactsAreRejectedWhenTheEffectiveCardDoesNotEnableThem() {
        fixture = new OrdinaryInputTestSupport(IDLE);
        seedWorkingTask("t1");
        TaskArtifactUpdateEvent artifact = TaskArtifactUpdateEvent.builder().taskId("t1").contextId("ctx")
                .artifact(Artifact.builder().artifactId("a1").parts(new TextPart("d")).build()).build();
        assertThrows(InvalidParamsError.class, () -> fixture.handler.onSendInput(SendInputParams.builder()
                .artifactUpdates(List.of(artifact)).build(), OrdinaryInputTestSupport.context(false)));
        assertEquals(1, fixture.taskStore.get("t1").generation());
        assertTrue(fixture.taskStore.get("t1").artifacts().isEmpty());
    }

    @Test
    void newTaskEnrollmentFailureLeavesNoTaskRecordAndNoExecutorEffect() {
        InMemoryPushNotificationConfigStore failingConfigs = new InMemoryPushNotificationConfigStore() {
            @Override
            public TaskPushNotificationConfig setInfo(TaskPushNotificationConfig config) {
                throw new IllegalStateException("config store unavailable");
            }
        };
        fixture = new OrdinaryInputTestSupport(new AgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                emitter.startWork();
                emitter.complete();
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter emitter) {
            }
        }, failingConfigs);
        List<StreamingEventKind> events = null;
        Exception surfaced = null;
        try {
            events = OrdinaryInputTestSupport.drain(fixture.handler.onSendInputStream(SendInputParams.builder()
                    .message(OrdinaryInputTestSupport.userMessage("m1", "hi"))
                    .configuration(MessageSendConfiguration.builder().taskPushNotificationConfig(hook()).build())
                    .build(), OrdinaryInputTestSupport.context(false)));
        } catch (Exception expected) {
            surfaced = expected;
        }
        assertTrue(surfaced != null || events.stream().noneMatch(Task.class::isInstance),
                "enrollment failure must surface as an error, never as a created Task: " + events);
        assertTrue(fixture.taskStore.list(org.a2aproject.sdk.spec.ListTasksParams.builder().build(), null)
                .tasks().isEmpty(), "enrollment failure precedes any task mutation");
        assertTrue(fixture.configDeletes.isEmpty(), "nothing was enrolled, so nothing is compensated");
    }

    @Test
    void firstTaskProposalWhoseEnrollmentFailsIsKnownNotCommittedAndLeavesNoTask() throws Exception {
        InMemoryPushNotificationConfigStore failingConfigs = new InMemoryPushNotificationConfigStore() {
            @Override
            public TaskPushNotificationConfig setInfo(TaskPushNotificationConfig config) {
                throw new IllegalStateException("config store unavailable");
            }
        };
        java.util.concurrent.atomic.AtomicReference<org.a2aproject.sdk.server.tasks.ProposalResult> outcome =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.CountDownLatch delivered = new java.util.concurrent.CountDownLatch(1);
        fixture = new OrdinaryInputTestSupport(new AgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                emitter.addProposalResultListener(result -> {
                    outcome.set(result);
                    delivered.countDown();
                });
                emitter.addTask(Task.builder().id(context.getTaskId()).contextId(context.getContextId())
                        .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of())
                        .artifacts(List.of()).timeline(List.of()).generation(0).build());
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter emitter) {
            }
        }, failingConfigs);
        try {
            OrdinaryInputTestSupport.drain(fixture.handler.onSendInputStream(SendInputParams.builder()
                    .message(OrdinaryInputTestSupport.userMessage("m1", "hi"))
                    .configuration(MessageSendConfiguration.builder().taskPushNotificationConfig(hook()).build())
                    .build(), OrdinaryInputTestSupport.context(false)));
        } catch (Exception expected) {
            // the stream may surface the rejected proposal as an error
        }
        assertTrue(delivered.await(10, java.util.concurrent.TimeUnit.SECONDS), "the proposal result is delivered");
        org.a2aproject.sdk.server.tasks.ProposalResult.Failed failed = assertInstanceOf(
                org.a2aproject.sdk.server.tasks.ProposalResult.Failed.class, outcome.get());
        assertEquals(org.a2aproject.sdk.server.tasks.ProposalResult.Failed.CommitCertainty.KNOWN_NOT_COMMITTED,
                failed.certainty(), "enrollment precedes the mutation, so nothing could have committed");
        assertTrue(fixture.taskStore.list(org.a2aproject.sdk.spec.ListTasksParams.builder().build(), null)
                .tasks().isEmpty());
    }

    @Test
    void newTaskWebhookStillEnrollsOnAStoreThatIsNotAtomic() throws Exception {
        fixture = new OrdinaryInputTestSupport(IDLE_WORKING);
        // Rebuild the handler over a legacy-only wrapper that hides AtomicTaskStore.
        org.a2aproject.sdk.server.tasks.TaskStore legacy = new LegacyOnlyStore(fixture.taskStore);
        DefaultRequestHandler legacyHandler = DefaultRequestHandler.builder()
                .agentExecutor(IDLE_WORKING)
                .taskStore(legacy)
                .queueManager(fixture.queues)
                .pushConfigStore(fixture.configStore)
                .pushNotificationsEnabled(true)
                .mainEventBusProcessor(fixture.processor)
                .executor(fixture.workers)
                .eventConsumerExecutor(fixture.workers)
                .authorizationRequired(false)
                .build();
        OrdinaryInputTestSupport.drain(legacyHandler.onSendInputStream(SendInputParams.builder()
                .message(OrdinaryInputTestSupport.userMessage("m1", "hi"))
                .configuration(MessageSendConfiguration.builder().taskPushNotificationConfig(hook()).build())
                .build(), OrdinaryInputTestSupport.context(false)));
        assertEquals(1, fixture.configWrites.size(), "legacy stores keep their original enrollment path");
    }

    private static final AgentExecutor IDLE_WORKING = new AgentExecutor() {
        @Override
        public void execute(RequestContext context, AgentEmitter emitter) {
            emitter.startWork();
            emitter.complete();
        }

        @Override
        public void cancel(RequestContext context, AgentEmitter emitter) {
        }
    };

    /** Exposes only the legacy {@link org.a2aproject.sdk.server.tasks.TaskStore} contract. */
    private static final class LegacyOnlyStore implements org.a2aproject.sdk.server.tasks.TaskStore,
            org.a2aproject.sdk.server.tasks.TaskStateProvider {
        private final InMemoryTaskStore delegate;

        LegacyOnlyStore(InMemoryTaskStore delegate) {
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
        public org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult list(org.a2aproject.sdk.spec.ListTasksParams params,
                org.a2aproject.sdk.server.ServerCallContext context) {
            return delegate.list(params, context);
        }

        @Override
        public boolean isTaskActive(String taskId) {
            return delegate.isTaskActive(taskId);
        }

        @Override
        public boolean isTaskFinalized(String taskId) {
            return delegate.isTaskFinalized(taskId);
        }
    }

    @Test
    void publicationFailureAfterAnExistingTaskCommitIsReportedAsAnUnknownPartialEffect() throws Exception {
        InMemoryTaskStore claimedStore = new InMemoryTaskStore(true);
        fixture = new OrdinaryInputTestSupport(IDLE, new InMemoryPushNotificationConfigStore(), claimedStore);
        seedWorkingTask("t1");
        // A live queue makes the commit publish to observers; fail that ordered publication after the commit.
        fixture.queues.createOrTap("t1");
        org.a2aproject.sdk.server.events.OrderedTaskPublisher failing = org.mockito.Mockito.spy(
                new org.a2aproject.sdk.server.events.OrderedTaskPublisher());
        org.mockito.Mockito.doReturn(java.util.concurrent.CompletableFuture.failedFuture(
                new IllegalStateException("publication failed"))).when(failing).publish(
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
        java.lang.reflect.Field publisher = org.a2aproject.sdk.server.events.MainEventBusProcessor.class
                .getDeclaredField("orderedTaskPublisher");
        publisher.setAccessible(true);
        publisher.set(fixture.processor, failing);

        A2AError error = assertThrows(A2AError.class, () -> fixture.handler.onSendInput(input("t1",
                MessageSendConfiguration.builder().taskPushNotificationConfig(hook()).build()),
                OrdinaryInputTestSupport.context(false)));

        assertEquals(2L, fixture.taskStore.get("t1").generation(), "the input did commit before publication failed");
        assertEquals("unknown", error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_INPUT_OUTCOME));
        assertEquals(Boolean.TRUE, error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_CONFIG_ENROLLED));
        assertTrue(fixture.configDeletes.isEmpty(), "committed input and enrollment are never compensated");
        assertNull(claimedStore.currentExecutionClaim("t1"),
                "confirmed commit with publication failure releases the claim without unknown-outcome quarantine");
    }

    private static final class HeldRecoveryUnknownStore extends InMemoryTaskStore {
        private final boolean failAfterReplacement;
        private final AtomicBoolean inject = new AtomicBoolean();
        private final AtomicReference<ExecutionClaim> acquired = new AtomicReference<>();
        private final AtomicInteger mutationCalls = new AtomicInteger();
        private final CountDownLatch recoveryStarted = new CountDownLatch(1);
        private final CountDownLatch allowRecovery = new CountDownLatch(1);

        HeldRecoveryUnknownStore(boolean failAfterReplacement) {
            super(true);
            this.failAfterReplacement = failAfterReplacement;
        }

        void injectOnNextMutation() {
            inject.set(true);
        }

        boolean injectionPending() {
            return inject.get();
        }

        @Override
        public Optional<ExecutionClaim> acquireExecutionClaim(String taskId, String owner, Mode mode,
                java.time.Duration leaseDuration, @Nullable MainEventBusProcessor publicationTarget,
                @Nullable Object liveRevocationIdentity, @Nullable Supplier<Runnable> liveRevoker) {
            Optional<ExecutionClaim> claim = super.acquireExecutionClaim(taskId, owner, mode, leaseDuration,
                    publicationTarget, liveRevocationIdentity, liveRevoker);
            if (mode == Mode.ORDINARY) {
                claim.ifPresent(acquired::set);
            }
            return claim;
        }

        @Override
        public CommittedMutation mutate(String taskId, TaskMutation mutation, TaskCommitSlotCallback callback) {
            mutationCalls.incrementAndGet();
            if (!failAfterReplacement && inject.compareAndSet(true, false)) {
                throw new TaskMutationOutcomeUnknownException(taskId, "injected unknown before replacement");
            }
            CommittedMutation committed = super.mutate(taskId, mutation, callback);
            if (failAfterReplacement && inject.compareAndSet(true, false)) {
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

    @Test
    void unknownClaimedInputQuarantinesBeforeAnotherWriteAndPreservesPartialEffect() throws Exception {
        for (boolean failAfterReplacement : List.of(false, true)) {
            HeldRecoveryUnknownStore store = new HeldRecoveryUnknownStore(failAfterReplacement);
            AtomicInteger launches = new AtomicInteger();
            fixture = new OrdinaryInputTestSupport(new AgentExecutor() {
                @Override
                public void execute(org.a2aproject.sdk.server.agentexecution.RequestContext context,
                        AgentEmitter emitter) {
                    launches.incrementAndGet();
                    emitter.complete();
                }

                @Override
                public void cancel(org.a2aproject.sdk.server.agentexecution.RequestContext context,
                        AgentEmitter emitter) {
                }
            }, new InMemoryPushNotificationConfigStore(), store);
            seedWorkingTask("t1");
            store.injectOnNextMutation();
            FutureTask<Throwable> request = new FutureTask<>(() -> {
                try {
                    fixture.handler.onSendInput(input("t1",
                            MessageSendConfiguration.builder().taskPushNotificationConfig(hook()).build()),
                            OrdinaryInputTestSupport.context(false));
                    return null;
                } catch (Throwable failure) {
                    return failure;
                }
            });
            Thread requestThread = new Thread(request, "claimed-input-unknown-outcome");
            requestThread.start();

            boolean recoveryStarted = store.recoveryStarted.await(2, TimeUnit.SECONDS);
            assertTrue(recoveryStarted, "unknown outcome reached recovery handoff; requestDone=" + request.isDone()
                    + ", acquired=" + store.acquired.get() + ", current=" + store.currentExecutionClaim("t1")
                    + ", configWrites=" + fixture.configWrites + ", mutateCalls=" + store.mutationCalls.get()
                    + ", injectionPending=" + store.injectionPending() + ", response="
                    + (request.isDone() ? request.get(1, TimeUnit.SECONDS) : "pending"));
            ExecutionClaim original = store.acquired.get();
            assertNotNull(original);
            ExecutionClaim quarantined = store.currentExecutionClaim("t1");
            assertNotNull(quarantined);
            assertEquals(Mode.RECOVERY, quarantined.mode());
            assertTrue(quarantined.epoch() > original.epoch());
            assertEquals(quarantined, store.currentExecutionClaim("t1"),
                    "the exact quarantine remains installed while recovery is held");

            AtomicInteger planningCalls = new AtomicInteger();
            assertThrows(TaskMutationNotCommittedException.class, () -> store.mutateWithExecutionClaim("t1",
                    original, current -> {
                        planningCalls.incrementAndGet();
                        return new org.a2aproject.sdk.server.tasks.MutationPlan(current.task(), List.of(), false);
                    }, org.a2aproject.sdk.server.tasks.TaskCommitSlotCallback.NONE));
            assertEquals(0, planningCalls.get(), "the following old-claim write cannot enter its planner");
            assertEquals(quarantined, store.currentExecutionClaim("t1"));

            long expectedGeneration = failAfterReplacement ? 2L : 1L;
            assertEquals(expectedGeneration, store.get("t1").generation(),
                    "the authoritative replacement state is retained while recovery is held");
            assertEquals(1, fixture.configWrites.size(), "enrollment is the ordinary partial effect");
            assertTrue(fixture.configDeletes.isEmpty());
            int launchesBeforeRetry = launches.get();
            assertThrows(UnsupportedOperationError.class, () -> fixture.handler.onSendInput(input("t1", null),
                    OrdinaryInputTestSupport.context(false)),
                    "quarantine prevents another ordinary claim and executor launch");
            assertEquals(launchesBeforeRetry, launches.get());

            store.allowRecovery.countDown();
            A2AError response = assertInstanceOf(A2AError.class, request.get(5, TimeUnit.SECONDS));
            assertEquals("unknown", response.getDetails().get(TaskEnrollmentCoordinator.DETAIL_INPUT_OUTCOME));
            assertEquals(Boolean.TRUE,
                    response.getDetails().get(TaskEnrollmentCoordinator.DETAIL_CONFIG_ENROLLED));
            assertEquals(TaskState.TASK_STATE_FAILED, store.get("t1").status().state());
            fixture.stop();
            fixture = null;
        }
    }

    @Test
    void existingInputHoldReleaseKeepsExpiredUnknownQuarantineOutOfRecovery() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T00:00:00Z"));
        InMemoryTaskStoreTestSupport.FaultInjectingStore store =
                InMemoryTaskStoreTestSupport.withUnknownAfterReplacement(clock);
        CountDownLatch holdReleaseEntered = new CountDownLatch(1);
        CountDownLatch allowHoldRelease = new CountDownLatch(1);
        EventEnqueueHook hold = new EventEnqueueHook() {
            @Override
            public void onEnqueue(EventQueueItem item) {
            }

            @Override
            public boolean handlesCommittedBatches() {
                return true;
            }

            @Override
            public void onCommittedBatchReleased(String taskId) {
                holdReleaseEntered.countDown();
                await(allowHoldRelease);
            }
        };
        fixture = new OrdinaryInputTestSupport(IDLE, new InMemoryPushNotificationConfigStore(), store, hold);
        seedWorkingTask("t1");
        EventQueue producer = fixture.queues.createOrTap("t1");
        EventQueue main = fixture.queues.get("t1");
        assertNotNull(main);
        EventQueue observer = main.tap();
        store.failAfterNextReplacement();
        FutureTask<Throwable> request = new FutureTask<>(() -> {
            try {
                fixture.handler.onSendInput(input("t1",
                        MessageSendConfiguration.builder().taskPushNotificationConfig(hook()).build()),
                        OrdinaryInputTestSupport.context(false));
                return null;
            } catch (Throwable failure) {
                return failure;
            }
        });
        Thread requestThread = new Thread(request, "existing-input-hold-release");
        requestThread.start();
        ProcessLocalExecutionRecovery recovery = new ProcessLocalExecutionRecovery(store, fixture.processor);
        try {
            assertTrue(holdReleaseEntered.await(3, TimeUnit.SECONDS),
                    "the existing-input publication hold reaches its release boundary");
            try {
                ExecutionClaim quarantined = store.currentExecutionClaim("t1");
                assertNotNull(quarantined);
                assertEquals(Mode.RECOVERY, quarantined.mode());
                clock.advance(Duration.ofMinutes(2));
                recovery.scanExpiredClaims();
                assertEquals(quarantined, store.currentExecutionClaim("t1"));
                assertEquals(TaskState.TASK_STATE_INPUT_REQUIRED, store.get("t1").status().state());
                assertNull(observer.dequeueEventItem(0), "expiry cannot publish terminal state before hold release");

                allowHoldRelease.countDown();
                A2AError error = assertInstanceOf(A2AError.class, request.get(5, TimeUnit.SECONDS));
                assertEquals("unknown", error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_INPUT_OUTCOME));
                assertEquals(Boolean.TRUE, error.getDetails().get(TaskEnrollmentCoordinator.DETAIL_CONFIG_ENROLLED));
                assertEquals(TaskState.TASK_STATE_FAILED, store.get("t1").status().state());
                EventQueueItem recovered = observer.dequeueEventItem(2_000);
                assertNotNull(recovered, "recovery proceeds after the hold release settles");
                assertEquals(TaskState.TASK_STATE_FAILED,
                        assertInstanceOf(org.a2aproject.sdk.spec.TaskStatusUpdateEvent.class,
                                recovered.getEvent()).status().state());
            } finally {
                observer.close(true);
            }
        } finally {
            allowHoldRelease.countDown();
            recovery.close();
            observer.close(true);
            producer.close(true);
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

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("settlement barrier timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
