package org.a2aproject.sdk.server.tasks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

public class InMemoryTaskStoreTest {

    @Test
    public void testSaveAndGet() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        Task task = sampleTask("task-abc");

        store.save(task, false);

        Task retrieved = store.get(task.id());
        assertSame(task, retrieved);
    }

    @Test
    public void testGetNonExistent() {
        InMemoryTaskStore store = new InMemoryTaskStore();

        Task retrieved = store.get("nonexistent");
        assertNull(retrieved);
    }

    @Test
    public void testDelete() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        Task task = sampleTask("task-abc");

        store.save(task, false);
        store.delete(task.id());

        Task retrieved = store.get(task.id());
        assertNull(retrieved);
    }

    @Test
    public void testDeleteNonExistent() {
        InMemoryTaskStore store = new InMemoryTaskStore();

        store.delete("non-existent");
    }

    @Test
    public void testTaskStateProviderBehavior() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        Task task = sampleTask("task-state");

        assertFalse(store.isTaskActive(task.id()));
        store.save(task, false);
        assertTrue(store.isTaskActive(task.id()));
        assertFalse(store.isTaskFinalized(task.id()));

        Task finalized = Task.builder(task)
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED))
                .build();
        store.save(finalized, false);
        assertFalse(store.isTaskActive(task.id()));
        assertTrue(store.isTaskFinalized(task.id()));

        store.delete(task.id());
        assertFalse(store.isTaskActive(task.id()));
        assertFalse(store.isTaskFinalized(task.id()));
    }

    @Test
    public void testStatusTimestampAfterIsInclusive() {
        InMemoryTaskStore taskStore = new InMemoryTaskStore();
        OffsetDateTime cutoff = OffsetDateTime.parse("2026-01-01T12:00:00Z");
        for (int offset = -1; offset <= 1; offset++) {
            Task task = Task.builder()
                    .id("cutoff-" + offset)
                    .contextId("context-cutoff")
                    .status(new TaskStatus(TaskState.TASK_STATE_WORKING, null, cutoff.plusSeconds(offset)))
                    .build();
            taskStore.save(task, false);
        }

        ListTasksParams params = ListTasksParams.builder()
                .contextId("context-cutoff")
                .statusTimestampAfter(cutoff.toInstant())
                .build();
        List<String> ids = taskStore.list(params, null).tasks().stream().map(Task::id).toList();
        assertEquals(List.of("cutoff-1", "cutoff-0"), ids);
    }

    @Test
    public void testListTransformsHistoryAndArtifacts() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        Task task = Task.builder()
                .id("task-abc")
                .contextId("session-xyz")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .history(List.of(sampleMessage("msg-1"), sampleMessage("msg-2")))
                .artifacts(List.of(sampleArtifact("artifact-1")))
                .metadata(Map.of("origin", "test"))
                .build();

        store.save(task, false);

        ListTasksParams params = ListTasksParams.builder().build();
        List<Task> tasks = store.list(params, null).tasks();

        assertEquals(1, tasks.size());
        Task listed = tasks.get(0);
        assertEquals(task.id(), listed.id());
        assertEquals(task.contextId(), listed.contextId());
        assertTrue(listed.history().isEmpty(), "Default list() should omit history");
        assertTrue(listed.artifacts().isEmpty(), "Default list() should omit artifacts");
        assertEquals(task.metadata(), listed.metadata());
    }

    @Test
    public void executionClaimWinnerOrdersAreExclusiveForOrdinaryAndLive() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Duration duration = Duration.ofMinutes(1);
        ExecutionClaim live = store.acquireExecutionClaim("live-first", "live-owner", ExecutionClaim.Mode.LIVE,
                duration).orElseThrow();
        assertTrue(store.acquireExecutionClaim("live-first", "ordinary-owner", ExecutionClaim.Mode.ORDINARY,
                duration).isEmpty());
        assertTrue(store.compareAndReleaseExecutionClaim(live));

        ExecutionClaim ordinary = store.acquireExecutionClaim("ordinary-first", "ordinary-owner",
                ExecutionClaim.Mode.ORDINARY, duration).orElseThrow();
        assertTrue(store.acquireExecutionClaim("ordinary-first", "live-owner", ExecutionClaim.Mode.LIVE,
                duration).isEmpty());
        assertTrue(store.compareAndReleaseExecutionClaim(ordinary));
    }

    @Test
    public void twoOrdinaryContendersHaveOneExactWinnerAndStaleCleanupCannotReleaseReplacement() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-09T00:00:00Z"));
        InMemoryTaskStore store = new InMemoryTaskStore(clock, true);
        Duration lease = Duration.ofSeconds(5);
        ExecutionClaim first = store.acquireExecutionClaim("contended", "ordinary-1", ExecutionClaim.Mode.ORDINARY,
                lease).orElseThrow();
        assertTrue(store.acquireExecutionClaim("contended", "ordinary-2", ExecutionClaim.Mode.ORDINARY,
                lease).isEmpty());

        clock.advance(lease);
        ExecutionClaim replacement = store.fenceExecutionClaim(first, "recovery-2", lease).orElseThrow();
        assertEquals(first.epoch() + 1, replacement.epoch());
        assertFalse(store.compareAndReleaseExecutionClaim(first));
        assertTrue(store.validateExecutionClaim(replacement));
    }

    @Test
    public void claimAndMutationShareExclusionEvenBeforeTaskMaterialization() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        CountDownLatch mutationEntered = new CountDownLatch(1);
        CountDownLatch continueMutation = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> mutation = workers.submit(() -> store.mutate("absent-task", current -> {
                mutationEntered.countDown();
                try {
                    assertTrue(continueMutation.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return new MutationPlan(sampleTask("absent-task"), List.of(), true);
            }));
            assertTrue(mutationEntered.await(2, TimeUnit.SECONDS));
            Future<Optional<ExecutionClaim>> claim = workers.submit(() -> store.acquireExecutionClaim("absent-task",
                    "owner", ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1)));
            assertFalse(claim.isDone(), "claim waits for the same task exclusion as mutation");
            continueMutation.countDown();
            mutation.get(2, TimeUnit.SECONDS);
            assertNotNull(claim.get(2, TimeUnit.SECONDS).orElseThrow());
        } finally {
            continueMutation.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    public void artifactMutationAllowsOrdinaryClaimAndRejectsLiveClaimAtomically() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task active = sampleTask("artifact-task");
        store.save(active, false);
        AtomicBoolean planned = new AtomicBoolean();

        ExecutionClaim ordinary = store.acquireExecutionClaim("artifact-task", "ordinary",
                ExecutionClaim.Mode.ORDINARY, Duration.ofMinutes(1)).orElseThrow();
        assertNotNull(store.mutateWithoutExecutionClaim("artifact-task",
                current -> {
                    planned.set(true);
                    return new MutationPlan(sampleTask("artifact-task"), List.of(), true);
                }, TaskCommitSlotCallback.NONE));
        assertTrue(planned.get(), "an ordinary claim does not exclude artifact-only mutation");
        assertEquals(ordinary, store.currentExecutionClaim(active.id()));
        assertTrue(store.compareAndReleaseExecutionClaim(ordinary));

        TaskSnapshot beforeLive = store.readSnapshot(active.id());
        store.acquireExecutionClaim("artifact-task", "live", ExecutionClaim.Mode.LIVE, Duration.ofMinutes(1))
                .orElseThrow();
        planned.set(false);
        assertThrows(ExecutionClaimConflictException.class, () -> store.mutateWithoutExecutionClaim("artifact-task",
                current -> {
                    planned.set(true);
                    return new MutationPlan(sampleTask("artifact-task"), List.of(), true);
                }, TaskCommitSlotCallback.NONE));
        assertFalse(planned.get());
        assertEquals(beforeLive, store.readSnapshot("artifact-task"),
                "a live owner excludes artifact-only mutation without changing the task");
    }

    @Test
    public void defaultStoreKeepsTheExecutionCohortOff() {
        InMemoryTaskStore store = new InMemoryTaskStore();

        assertFalse(store.liveCohortEnabled());
        assertTrue(store.acquireExecutionClaim("legacy", "ordinary", ExecutionClaim.Mode.ORDINARY,
                Duration.ofMinutes(1)).isEmpty());
        assertTrue(store.acquireExecutionClaim("legacy", "live", ExecutionClaim.Mode.LIVE,
                Duration.ofMinutes(1)).isEmpty());
        assertTrue(store.expiredExecutionClaims(10).isEmpty());
    }

    @Test
    public void expiredLiveClaimStillRefusesArtifactMutationBeforePlanning() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-09T00:00:00Z"));
        InMemoryTaskStore store = new InMemoryTaskStore(clock, true);
        Task active = sampleTask("expired-live-artifact");
        store.save(active, false);
        ExecutionClaim live = store.acquireExecutionClaim(active.id(), "live", ExecutionClaim.Mode.LIVE,
                Duration.ofSeconds(1)).orElseThrow();
        clock.advance(Duration.ofSeconds(1));
        AtomicBoolean planned = new AtomicBoolean();
        TaskSnapshot before = store.readSnapshot(active.id());

        assertThrows(ExecutionClaimConflictException.class, () -> store.mutateWithoutExecutionClaim(active.id(),
                current -> {
                    planned.set(true);
                    return new MutationPlan(sampleTask(active.id()), List.of(), true);
                }, TaskCommitSlotCallback.NONE));

        assertFalse(planned.get(), "an expired LIVE record remains excluded until recovery fences it");
        assertEquals(live, store.currentExecutionClaim(active.id()));
        assertEquals(before, store.readSnapshot(active.id()));
    }

    @Test
    public void allRecordedExpiredClaimsBlockOrdinaryAndLiveUntilRecoveryFencesThem() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-09T00:00:00Z"));
        InMemoryTaskStore store = new InMemoryTaskStore(clock, true);
        for (ExecutionClaim.Mode ownerMode : List.of(ExecutionClaim.Mode.ORDINARY, ExecutionClaim.Mode.LIVE)) {
            String taskId = "expired-" + ownerMode.name().toLowerCase();
            ExecutionClaim expired = store.acquireExecutionClaim(taskId, "owner", ownerMode,
                    Duration.ofSeconds(1)).orElseThrow();
            clock.advance(Duration.ofSeconds(2));
            assertTrue(store.acquireExecutionClaim(taskId, "new-ordinary", ExecutionClaim.Mode.ORDINARY,
                    Duration.ofMinutes(1)).isEmpty());
            assertTrue(store.acquireExecutionClaim(taskId, "new-live", ExecutionClaim.Mode.LIVE,
                    Duration.ofMinutes(1)).isEmpty());
            ExecutionClaim recovery = store.fenceExecutionClaim(expired, "recovery", Duration.ofSeconds(1))
                    .orElseThrow();
            assertTrue(store.acquireExecutionClaim(taskId, "after-fence", ExecutionClaim.Mode.LIVE,
                    Duration.ofMinutes(1)).isEmpty());
            assertTrue(store.beginExecutionRecovery(recovery));
            store.finishExecutionRecovery(recovery, true);
            ExecutionClaim retry = store.currentExecutionClaim(taskId);
            assertNotNull(retry);
            assertTrue(store.fenceExecutionClaim(retry, "recovery-retry", Duration.ofSeconds(1)).isPresent(),
                    "only a recovery fence may advance an expired recovery epoch");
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

    private static Task sampleTask(String id) {
        return Task.builder()
                .id(id)
                .contextId("session-xyz")
                .status(new TaskStatus(TaskState.TASK_STATE_SUBMITTED))
                .build();
    }

    private static Message sampleMessage(String messageId) {
        return Message.builder()
                .role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart("content")))
                .messageId(messageId)
                .build();
    }

    private static Artifact sampleArtifact(String artifactId) {
        return Artifact.builder()
                .artifactId(artifactId)
                .parts(List.of(new TextPart("artifact content")))
                .build();
    }
}

