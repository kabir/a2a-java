package org.a2aproject.sdk.server.tasks;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.config.A2AConfigProvider;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.util.CdiUtils;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.util.PageToken;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

import java.util.Comparator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * In-memory implementation of {@link TaskStore} and {@link TaskStateProvider}.
 * <p>
 * This implementation uses a {@link ConcurrentHashMap} to store tasks in memory.
 * Tasks are lost on application restart. For persistent storage, use a database-backed
 * implementation such as the JPA TaskStore in the extras module.
 * </p>
 * <p>
 * This is the default TaskStore used when no other implementation is provided.
 * </p>
 *
 * <h2>Exception Behavior</h2>
 * InMemoryTaskStore has minimal exception scenarios compared to database-backed implementations:
 * <ul>
 *   <li><b>No TaskSerializationException:</b> Task objects are stored directly in memory without
 *       serialization. No JSON parsing or schema compatibility issues can occur.</li>
 *   <li><b>No TaskPersistenceException:</b> ConcurrentHashMap operations do not involve I/O,
 *       network, or transactional concerns. Standard put/get/remove operations are guaranteed
 *       to succeed under normal JVM operation.</li>
 *   <li><b>OutOfMemoryError (potential):</b> The only failure scenario is JVM heap exhaustion if
 *       too many tasks are stored. This is an {@link Error} (not Exception) and indicates a fatal
 *       system condition requiring JVM restart and capacity planning.</li>
 * </ul>
 *
 * <h3>Design Rationale</h3>
 * This implementation intentionally does NOT throw {@link TaskStoreException} or its subclasses
 * because:
 * <ul>
 *   <li>No serialization step exists - tasks stored as Java objects</li>
 *   <li>No I/O or network operations that can fail</li>
 *   <li>ConcurrentHashMap guarantees thread-safe operations without checked exceptions</li>
 *   <li>Memory exhaustion (OutOfMemoryError) is an unrecoverable system failure</li>
 * </ul>
 *
 * <h3>Comparison to Database Implementations</h3>
 * Database-backed implementations (e.g., JpaDatabaseTaskStore) throw exceptions for:
 * <ul>
 *   <li>Serialization errors (JSON parsing, schema mismatches)</li>
 *   <li>Connection failures (network, timeouts)</li>
 *   <li>Transaction failures (deadlocks, constraint violations)</li>
 *   <li>Capacity issues (disk full, quota exceeded)</li>
 * </ul>
 * InMemoryTaskStore avoids all of these by operating entirely in-process.
 *
 * <h3>Memory Management Considerations</h3>
 * Callers should monitor memory usage and implement task cleanup policies:
 * <pre>{@code
 * // Example: Delete finalized tasks older than 48 hours
 * ListTasksParams params = new ListTasksParams.Builder()
 *     .statusTimestampBefore(Instant.now().minus(Duration.ofHours(48)))
 *     .build();
 *
 * List<Task> oldTasks = taskStore.list(params, context).tasks();
 * oldTasks.stream()
 *     .filter(task -> task.status().state().isFinal())
 *     .forEach(task -> taskStore.delete(task.id()));
 * }</pre>
 *
 * <h3>Thread Safety</h3>
 * All operations are thread-safe via {@link ConcurrentHashMap}. Multiple threads can
 * concurrently save, get, list, and delete tasks without synchronization. Last-write-wins
 * semantics apply for concurrent {@code save()} calls to the same task ID.
 *
 * @see TaskStore for interface contract and exception documentation
 * @see TaskStoreException for exception hierarchy (not thrown by this implementation)
 * @see TaskStateProvider for queue lifecycle integration
 */
@ApplicationScoped
public class InMemoryTaskStore implements AtomicTaskStore, TaskStateProvider, ExecutionClaimAuthority {
    private static final String LIVE_COHORT_ENABLED = "a2a.execution.live-cohort.enabled";

    enum CommitFaultPoint {
        BEFORE_REPLACEMENT,
        AFTER_REPLACEMENT
    }

    @FunctionalInterface
    interface CommitFaultInjector {
        void at(CommitFaultPoint point, String taskId, TaskSnapshot proposed);
    }

    private static final CommitFaultInjector NO_COMMIT_FAULT = (point, taskId, proposed) -> {
    };

    /**
     * {@code baselined} is false only for a task written by the legacy {@link #save} path: the first atomic
     * read or mutation of it in this process establishes legacy generation 0 as generation 1 exactly once.
     * This stabilizes the task for the process lifetime only; in-memory tasks are still lost on restart.
     */
    private record StoredTask(Task task, TaskRevision revision, boolean baselined) {
        StoredTask(Task task, TaskRevision revision) {
            this(task, revision, true);
        }

        TaskSnapshot snapshot() {
            return new TaskSnapshot(task, revision);
        }
    }

    private record MutationResult(CommittedMutation mutation,
            TaskCommitSlot.@Nullable Reservation reservation) {
    }

    private final ConcurrentMap<String, StoredTask> tasks = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Object> taskExclusions = new ConcurrentHashMap<>();
    private record ClaimRecord(ExecutionClaim claim, @Nullable MainEventBusProcessor publicationTarget,
            @Nullable Object liveRevocationIdentity, @Nullable Supplier<Runnable> liveRevoker,
            boolean workerStarted, boolean recoveryInFlight, boolean settlementPending,
            @Nullable ExecutionClaim settlementSource) {
        ClaimRecord(ExecutionClaim claim, @Nullable MainEventBusProcessor publicationTarget,
                @Nullable Object liveRevocationIdentity, @Nullable Supplier<Runnable> liveRevoker,
                boolean workerStarted, boolean recoveryInFlight) {
            this(claim, publicationTarget, liveRevocationIdentity, liveRevoker, workerStarted,
                    recoveryInFlight, false, null);
        }
    }

    private final ConcurrentMap<String, ClaimRecord> executionClaims = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Runnable> deferredClaimRevocations = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> claimEpochs = new ConcurrentHashMap<>();
    private final AtomicLong revisionSequence = new AtomicLong();
    private final @Nullable TaskAuthorizationProvider authorizationProvider;
    private final InMemoryWebhookDispatchGate webhookDispatchGate;
    private final CommitFaultInjector commitFaultInjector;
    private final Clock clock;
    private final boolean liveCohortEnabled;

    public InMemoryTaskStore() {
        this.authorizationProvider = null;
        this.webhookDispatchGate = new InMemoryWebhookDispatchGate();
        this.commitFaultInjector = NO_COMMIT_FAULT;
        this.clock = Clock.systemUTC();
        this.liveCohortEnabled = false;
    }

    @Inject
    public InMemoryTaskStore(@Any Instance<TaskAuthorizationProvider> authorizationProviderInstance,
            InMemoryWebhookDispatchGate webhookDispatchGate, A2AConfigProvider configProvider) {
        this.authorizationProvider = CdiUtils.getIfResolvable(authorizationProviderInstance);
        this.webhookDispatchGate = webhookDispatchGate;
        this.commitFaultInjector = NO_COMMIT_FAULT;
        this.clock = Clock.systemUTC();
        this.liveCohortEnabled = configProvider.getOptionalValue(LIVE_COHORT_ENABLED)
                .map(InMemoryTaskStore::parseLiveCohortEnabled).orElse(false);
    }

    /** Preserves programmatic use of the former CDI constructor with the cohort disabled. */
    public InMemoryTaskStore(@Any Instance<TaskAuthorizationProvider> authorizationProviderInstance,
            InMemoryWebhookDispatchGate webhookDispatchGate) {
        this.authorizationProvider = CdiUtils.getIfResolvable(authorizationProviderInstance);
        this.webhookDispatchGate = webhookDispatchGate;
        this.commitFaultInjector = NO_COMMIT_FAULT;
        this.clock = Clock.systemUTC();
        this.liveCohortEnabled = false;
    }

    /**
     * Creates an in-memory task store with optional
     * task-level authorization.
     *
     * <p>This constructor supports programmatic wiring
     * in non-CDI runtimes such as Spring Framework.</p>
     *
     * @param authorizationProvider provider used to filter
     *                              tasks during list operations;
     *                              {@code null} permits all tasks
     */
    public InMemoryTaskStore(@Nullable TaskAuthorizationProvider authorizationProvider) {
        this.authorizationProvider = authorizationProvider;
        this.webhookDispatchGate = new InMemoryWebhookDispatchGate();
        this.commitFaultInjector = NO_COMMIT_FAULT;
        this.clock = Clock.systemUTC();
        this.liveCohortEnabled = false;
    }

    /** Creates an in-memory task store with an explicit live-cohort opt-in. */
    public InMemoryTaskStore(boolean liveCohortEnabled) {
        this.authorizationProvider = null;
        this.webhookDispatchGate = new InMemoryWebhookDispatchGate();
        this.commitFaultInjector = NO_COMMIT_FAULT;
        this.clock = Clock.systemUTC();
        this.liveCohortEnabled = liveCohortEnabled;
    }

    /** Creates an in-memory task store with authorization and an explicit live-cohort opt-in. */
    public InMemoryTaskStore(@Nullable TaskAuthorizationProvider authorizationProvider, boolean liveCohortEnabled) {
        this.authorizationProvider = authorizationProvider;
        this.webhookDispatchGate = new InMemoryWebhookDispatchGate();
        this.commitFaultInjector = NO_COMMIT_FAULT;
        this.clock = Clock.systemUTC();
        this.liveCohortEnabled = liveCohortEnabled;
    }

    InMemoryTaskStore(Clock clock) {
        this(clock, false);
    }

    InMemoryTaskStore(Clock clock, boolean liveCohortEnabled) {
        this.authorizationProvider = null;
        this.webhookDispatchGate = new InMemoryWebhookDispatchGate();
        this.commitFaultInjector = NO_COMMIT_FAULT;
        this.clock = Assert.checkNotNullParam("clock", clock);
        this.liveCohortEnabled = liveCohortEnabled;
    }

    InMemoryTaskStore(CommitFaultInjector commitFaultInjector, Clock clock, boolean liveCohortEnabled) {
        this.authorizationProvider = null;
        this.webhookDispatchGate = new InMemoryWebhookDispatchGate();
        this.commitFaultInjector = Assert.checkNotNullParam("commitFaultInjector", commitFaultInjector);
        this.clock = Assert.checkNotNullParam("clock", clock);
        this.liveCohortEnabled = liveCohortEnabled;
    }

    InMemoryTaskStore(@Nullable TaskAuthorizationProvider authorizationProvider,
            CommitFaultInjector commitFaultInjector) {
        this(authorizationProvider, commitFaultInjector, false);
    }

    InMemoryTaskStore(@Nullable TaskAuthorizationProvider authorizationProvider,
            CommitFaultInjector commitFaultInjector, boolean liveCohortEnabled) {
        this.authorizationProvider = authorizationProvider;
        this.webhookDispatchGate = new InMemoryWebhookDispatchGate();
        this.commitFaultInjector = Assert.checkNotNullParam("commitFaultInjector", commitFaultInjector);
        this.clock = Clock.systemUTC();
        this.liveCohortEnabled = liveCohortEnabled;
    }

    InMemoryWebhookDispatchGate webhookDispatchGate() {
        return webhookDispatchGate;
    }

    @Override
    public TaskAuthorityCapabilities authorityCapabilities() {
        return TaskAuthorityCapabilities.processLocal();
    }

    @Override
    public boolean liveCohortEnabled() {
        return liveCohortEnabled;
    }

    @Override
    public void save(Task task, boolean isReplicated) {
        tasks.compute(task.id(), (taskId, current) -> {
            boolean baselined = task.generation() >= 1;
            if (baselined && task.generation() < Long.MAX_VALUE) {
                webhookDispatchGate.initializeTaskLane(taskId, 0, task.generation() + 1);
            }
            return new StoredTask(task, nextRevision(), baselined);
        });
        // InMemoryTaskStore doesn't fire TaskFinalizedEvent, so isReplicated is unused here
    }

    @Override
    public @Nullable Task get(String taskId) {
        StoredTask stored = tasks.get(taskId);
        return stored == null ? null : stored.task();
    }

    @Override
    public void delete(String taskId) {
        tasks.computeIfPresent(taskId, (id, current) -> null);
    }

    @Override
    public @Nullable TaskSnapshot readSnapshot(String taskId) {
        StoredTask stored = tasks.get(taskId);
        if (stored == null) {
            return null;
        }
        if (stored.baselined()) {
            return stored.snapshot();
        }

        // Only legacy generation-zero saves need baseline migration. Keep the accepted snapshot and lane
        // initialization under the same per-task map compute before publishing the baselined task.
        StoredTask baselined = tasks.computeIfPresent(taskId, (id, current) -> {
            if (current.baselined()) {
                return current;
            }
            StoredTask accepted = baseline(current);
            if (accepted.task().generation() >= 1 && accepted.task().generation() < Long.MAX_VALUE) {
                webhookDispatchGate.initializeTaskLane(id, 0, accepted.task().generation() + 1);
            }
            return accepted;
        });
        return baselined == null ? null : baselined.snapshot();
    }

    private StoredTask baseline(StoredTask stored) {
        if (stored.baselined()) {
            return stored;
        }
        Task task = stored.task();
        return task.generation() == 0
                ? new StoredTask(Task.builder(task).generation(1).build(), nextRevision(), true)
                : new StoredTask(task, stored.revision(), true);
    }

    @Override
    public CommittedMutation mutate(String taskId, TaskMutation mutation) {
        return mutate(taskId, mutation, TaskCommitSlotCallback.NONE);
    }

    @Override
    public CommittedMutation mutate(String taskId, TaskMutation mutation, TaskCommitSlotCallback slotCallback) {
        Assert.checkNotNullParam("taskId", taskId);
        Assert.checkNotNullParam("mutation", mutation);
        Assert.checkNotNullParam("slotCallback", slotCallback);

        synchronized (taskExclusion(taskId)) {
            return mutateUnderExclusion(taskId, mutation, slotCallback);
        }
    }

    private CommittedMutation mutateUnderExclusion(String taskId, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback) {

        AtomicReference<MutationResult> result = new AtomicReference<>();
        AtomicReference<TaskCommitSlot.Reservation> reservedSlot = new AtomicReference<>();
        try {
            tasks.compute(taskId, (id, unbaselined) -> {
                StoredTask current = unbaselined == null ? null : baseline(unbaselined);
                TaskSnapshot currentSnapshot = current == null ? null : current.snapshot();
                MutationPlan plan;
                try {
                    plan = Assert.checkNotNullParam("plan", mutation.plan(currentSnapshot));
                } catch (RuntimeException failure) {
                    throw new TaskMutationNotCommittedException(taskId, "Task mutation planning failed", failure);
                }

                if (!plan.changed()) {
                    if (current == null) {
                        throw new TaskMutationNotCommittedException(taskId,
                                "An absent task cannot accept an unchanged mutation");
                    }
                    if (current.task().generation() >= 1) {
                        webhookDispatchGate.initializeTaskLane(id, 0, current.task().generation() + 1);
                    }
                    result.set(new MutationResult(
                            new CommittedMutation(current.snapshot(), List.of(), false, 0L), null));
                    return current;
                }

                if (!taskId.equals(plan.task().id())) {
                    throw new TaskMutationNotCommittedException(taskId,
                            "Mutation plan task ID does not match the requested task ID");
                }

                TaskRevision revision = nextRevision();
                TaskSnapshot committedSnapshot = new TaskSnapshot(plan.task(), revision);
                CommittedMutation committed = new CommittedMutation(committedSnapshot, plan.events(), true, 0L);
                if (plan.events().isEmpty()) {
                    webhookDispatchGate.initializeTaskLane(id, 0,
                            Math.max(1, plan.task().generation() + 1));
                    result.set(new MutationResult(committed, null));
                    return new StoredTask(plan.task(), revision);
                }
                TaskCommitSlot.Reservation reservation = TaskCommitSlot.reserve(taskId, revision);
                TaskCommitSlot slot = reservation.slot();
                reservedSlot.set(reservation);
                try {
                    slotCallback.reserve(slot, committed);
                } catch (RuntimeException failure) {
                    reservation.cancel();
                    throw new TaskMutationNotCommittedException(taskId,
                            "Task publication slot reservation failed", failure);
                } catch (Error failure) {
                    reservation.cancel();
                    throw failure;
                }

                result.set(new MutationResult(committed, reservation));
                commitFaultInjector.at(CommitFaultPoint.BEFORE_REPLACEMENT, taskId, committedSnapshot);
                if (current == null) {
                    webhookDispatchGate.initializeTaskLane(id, 0, 1);
                } else if (current.task().generation() >= 1) {
                    webhookDispatchGate.initializeTaskLane(id, 0, current.task().generation() + 1);
                }
                return new StoredTask(plan.task(), revision);
            });
            MutationResult committed = result.get();
            if (committed == null) {
                throw new TaskMutationOutcomeUnknownException(taskId,
                        "Task mutation completed without a committed result");
            }
            if (committed.reservation() != null) {
                try {
                    commitFaultInjector.at(CommitFaultPoint.AFTER_REPLACEMENT, taskId,
                            committed.mutation().snapshot());
                    committed.reservation().markCommitted();
                } catch (RuntimeException failure) {
                    committed.reservation().cancel();
                    throw new TaskMutationOutcomeUnknownException(taskId,
                            "Task replacement completed but its storage outcome is unknown", failure);
                }
            }
            return committed.mutation();
        } catch (TaskMutationNotCommittedException failure) {
            cancel(reservedSlot.get());
            throw failure;
        } catch (TaskMutationOutcomeUnknownException failure) {
            cancel(reservedSlot.get());
            throw failure;
        } catch (RuntimeException failure) {
            cancel(reservedSlot.get());
            throw new TaskMutationOutcomeUnknownException(taskId,
                    "Task mutation storage outcome is unknown", failure);
        } catch (Error failure) {
            cancel(reservedSlot.get());
            throw failure;
        }
    }

    @Override
    public Optional<ExecutionClaim> acquireExecutionClaim(String taskId, String owner, ExecutionClaim.Mode mode,
            Duration leaseDuration) {
        return acquireExecutionClaim(taskId, owner, mode, leaseDuration, null, null, null);
    }

    @Override
    public Optional<ExecutionClaim> acquireExecutionClaim(String taskId, String owner, ExecutionClaim.Mode mode,
            Duration leaseDuration, @Nullable MainEventBusProcessor publicationTarget,
            @Nullable Object liveRevocationIdentity,
            @Nullable Supplier<Runnable> liveRevoker) {
        validateClaimRequest(taskId, owner, mode, leaseDuration);
        if (!liveCohortEnabled) {
            return Optional.empty();
        }
        if (mode == ExecutionClaim.Mode.RECOVERY) {
            throw new IllegalArgumentException("recovery claims must be created by fencing an expired claim");
        }
        synchronized (taskExclusion(taskId)) {
            ClaimRecord current = executionClaims.get(taskId);
            Instant now = clock.instant();
            if (current != null) {
                return Optional.empty();
            }
            long epoch = claimEpochs.compute(taskId, (ignored, previous) -> {
                long next = previous == null ? 1 : Math.addExact(previous, 1);
                return next;
            });
            ExecutionClaim acquired = new ExecutionClaim(taskId, owner, mode, epoch, now.plus(leaseDuration));
            executionClaims.put(taskId, new ClaimRecord(acquired, publicationTarget, liveRevocationIdentity,
                    liveRevoker, false, false));
            return Optional.of(acquired);
        }
    }

    @Override
    public Optional<ExecutionClaim> renewExecutionClaim(ExecutionClaim claim, Duration leaseDuration) {
        validateClaimRequest(claim.taskId(), claim.owner(), claim.mode(), leaseDuration);
        synchronized (taskExclusion(claim.taskId())) {
            ClaimRecord current = currentClaimRecord(claim);
            if (current == null || !claim.expiresAt().isAfter(clock.instant())) {
                return Optional.empty();
            }
            if (claim.mode() == ExecutionClaim.Mode.RECOVERY && current.recoveryInFlight()) {
                return Optional.empty();
            }
            ExecutionClaim renewed = new ExecutionClaim(claim.taskId(), claim.owner(), claim.mode(), claim.epoch(),
                    clock.instant().plus(leaseDuration));
            executionClaims.put(claim.taskId(), new ClaimRecord(renewed, current.publicationTarget(),
                    current.liveRevocationIdentity(), current.liveRevoker(), current.workerStarted(),
                    current.recoveryInFlight(), current.settlementPending(), current.settlementSource()));
            return Optional.of(renewed);
        }
    }

    @Override
    public boolean compareAndReleaseExecutionClaim(ExecutionClaim claim) {
        synchronized (taskExclusion(claim.taskId())) {
            ClaimRecord current = currentClaimRecord(claim);
            if (current == null || current.recoveryInFlight()) {
                return false;
            }
            return executionClaims.remove(claim.taskId(), current);
        }
    }

    @Override
    public Optional<ExecutionClaim> fenceExecutionClaim(ExecutionClaim claim, String recoveryOwner,
            Duration recoveryDuration) {
        validateClaimRequest(claim.taskId(), recoveryOwner, ExecutionClaim.Mode.RECOVERY, recoveryDuration);
        if (!liveCohortEnabled) {
            return Optional.empty();
        }
        Runnable deferredRevocation = null;
        ExecutionClaim recovery;
        synchronized (taskExclusion(claim.taskId())) {
            ClaimRecord previous = currentClaimRecord(claim);
            if (previous == null) {
                return Optional.empty();
            }
            if (previous.settlementPending()) {
                return Optional.empty();
            }
            if (previous.claim().mode() == ExecutionClaim.Mode.RECOVERY) {
                if (previous.claim().expiresAt().isAfter(clock.instant()) || previous.recoveryInFlight()) {
                    return Optional.empty();
                }
            }
            long epoch = claimEpochs.compute(claim.taskId(), (ignored, priorEpoch) ->
                    Math.addExact(Math.max(priorEpoch == null ? 0 : priorEpoch, claim.epoch()), 1));
            recovery = new ExecutionClaim(claim.taskId(), recoveryOwner, ExecutionClaim.Mode.RECOVERY,
                    epoch, clock.instant().plus(recoveryDuration));
            executionClaims.put(claim.taskId(), new ClaimRecord(recovery, previous.publicationTarget(),
                    previous.liveRevocationIdentity(), previous.liveRevoker(), previous.workerStarted(), false));
            if (previous.claim().mode() == ExecutionClaim.Mode.LIVE && previous.liveRevoker() != null) {
                try {
                    deferredRevocation = previous.liveRevoker().get();
                } catch (RuntimeException ignored) {
                    // The store fence is authoritative; later lease operations will observe the replacement token.
                }
            }
        }
        if (deferredRevocation != null) {
            deferredRevocation.run();
        }
        return Optional.of(recovery);
    }

    @Override
    public boolean validateExecutionClaim(ExecutionClaim claim) {
        synchronized (taskExclusion(claim.taskId())) {
            return isExactCurrentClaim(claim) && claim.expiresAt().isAfter(clock.instant());
        }
    }

    @Override
    public boolean hasActiveExecutionClaim(String taskId) {
        synchronized (taskExclusion(taskId)) {
            ClaimRecord record = executionClaims.get(taskId);
            return record != null && record.claim().expiresAt().isAfter(clock.instant());
        }
    }

    @Override
    public List<ExecutionClaim> expiredExecutionClaims(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        if (!liveCohortEnabled) {
            return List.of();
        }
        Instant now = clock.instant();
        return executionClaims.values().stream().map(ClaimRecord::claim)
                .filter(claim -> !claim.expiresAt().isAfter(now))
                .filter(claim -> {
                    ClaimRecord current = executionClaims.get(claim.taskId());
                    return current != null && !current.settlementPending();
                })
                .sorted(Comparator.comparing(ExecutionClaim::expiresAt))
                .limit(limit)
                .toList();
    }

    @Override
    public CommittedMutation mutateWithExecutionClaim(String taskId, ExecutionClaim claim, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback) {
        TaskMutationOutcomeUnknownException unknownOutcome = null;
        Runnable deferredRevocation = null;
        synchronized (taskExclusion(taskId)) {
            ClaimRecord current = currentClaimRecord(claim);
            if (!taskId.equals(claim.taskId()) || current == null || !isClaimUsable(current, claim)) {
                throw new TaskMutationNotCommittedException(taskId, "execution claim is stale or expired");
            }
            try {
                return mutate(taskId, mutation, slotCallback);
            } catch (TaskMutationOutcomeUnknownException uncertain) {
                deferredRevocation = quarantineUnknownClaim(claim, current);
                unknownOutcome = uncertain;
            }
        }
        Object exclusion = taskExclusion(taskId);
        if (deferredRevocation != null && Thread.holdsLock(exclusion)) {
            deferredClaimRevocations.put(taskId, deferredRevocation);
        } else if (deferredRevocation != null) {
            runDeferredClaimRevocation(taskId, deferredRevocation);
        }
        throw java.util.Objects.requireNonNull(unknownOutcome);
    }

    /** Replaces an uncertain owner under the failed write's exclusion and returns out-of-lock revocation work. */
    private @Nullable Runnable quarantineUnknownClaim(ExecutionClaim claim, ClaimRecord current) {
        if (claim.mode() == ExecutionClaim.Mode.RECOVERY && current.recoveryInFlight()) {
            return null;
        }
        long recoveryEpoch;
        try {
            recoveryEpoch = claimEpochs.compute(claim.taskId(), (ignored, previous) ->
                    Math.addExact(Math.max(previous == null ? 0 : previous, claim.epoch()), 1));
        } catch (ArithmeticException exhausted) {
            // Keep the task fail-closed even when no further generation can be allocated.
            recoveryEpoch = claim.epoch();
        }
        ExecutionClaim recovery = new ExecutionClaim(claim.taskId(), "recovery-unknown-" + claim.owner(),
                ExecutionClaim.Mode.RECOVERY, recoveryEpoch, clock.instant().plus(java.time.Duration.ofMinutes(1)));
        executionClaims.put(claim.taskId(), new ClaimRecord(recovery, current.publicationTarget(),
                current.liveRevocationIdentity(), current.liveRevoker(), current.workerStarted(), false, true, claim));
        if (claim.mode() == ExecutionClaim.Mode.LIVE && current.liveRevoker() != null) {
            try {
                return current.liveRevoker().get();
            } catch (RuntimeException ignored) {
                // The exact LIVE token is fenced; a failed local revoker cannot restore its authority.
            }
        }
        return null;
    }

    @Override
    public @Nullable ExecutionClaim settleUnknownExecutionClaim(ExecutionClaim failedClaim) {
        synchronized (taskExclusion(failedClaim.taskId())) {
            ClaimRecord current = executionClaims.get(failedClaim.taskId());
            if (current == null || !current.settlementPending() || !failedClaim.equals(current.settlementSource())) {
                return null;
            }
            executionClaims.put(failedClaim.taskId(), new ClaimRecord(current.claim(), current.publicationTarget(),
                    current.liveRevocationIdentity(), current.liveRevoker(), current.workerStarted(),
                    current.recoveryInFlight()));
            return current.claim();
        }
    }

    @Override
    public CommittedMutation mutateWithoutExecutionClaim(String taskId, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback) {
        synchronized (taskExclusion(taskId)) {
            ClaimRecord record = executionClaims.get(taskId);
            ExecutionClaim current = record == null ? null : record.claim();
            if (liveCohortEnabled && current != null && current.mode() == ExecutionClaim.Mode.LIVE) {
                throw new ExecutionClaimConflictException(taskId);
            }
            return mutate(taskId, mutation, slotCallback);
        }
    }

    @Override
    public @Nullable ExecutionClaim currentExecutionClaim(String taskId) {
        synchronized (taskExclusion(taskId)) {
            ClaimRecord record = executionClaims.get(taskId);
            return record == null ? null : record.claim();
        }
    }

    @Override
    public @Nullable TaskSnapshot readWithExecutionClaim(String taskId, ExecutionClaim claim) {
        synchronized (taskExclusion(taskId)) {
            ClaimRecord current = currentClaimRecord(claim);
            if (!taskId.equals(claim.taskId()) || current == null || !isClaimUsable(current, claim)) {
                return null;
            }
            StoredTask stored = tasks.get(taskId);
            return stored == null ? null : baseline(stored).snapshot();
        }
    }

    @Override
    public <T> Optional<T> underExecutionClaim(ExecutionClaim claim, Supplier<T> action) {
        Object exclusion = taskExclusion(claim.taskId());
        Optional<T> result = Optional.empty();
        RuntimeException runtimeFailure = null;
        Error errorFailure = null;
        synchronized (exclusion) {
            ClaimRecord current = currentClaimRecord(claim);
            if (current != null && isClaimUsable(current, claim)) {
                try {
                    result = Optional.ofNullable(action.get());
                } catch (RuntimeException failure) {
                    runtimeFailure = failure;
                } catch (Error failure) {
                    errorFailure = failure;
                }
            }
        }
        if (!Thread.holdsLock(exclusion)) {
            Runnable revocation = deferredClaimRevocations.remove(claim.taskId());
            if (revocation != null) {
                runDeferredClaimRevocation(claim.taskId(), revocation);
            }
        }
        if (runtimeFailure != null) {
            throw runtimeFailure;
        }
        if (errorFailure != null) {
            throw errorFailure;
        }
        return result;
    }

    private static void runDeferredClaimRevocation(String taskId, Runnable revocation) {
        try {
            revocation.run();
        } catch (RuntimeException ignored) {
            // The replacement authority token is already installed; keep the storage outcome primary.
        }
    }

    @Override
    public boolean startExecutionClaim(ExecutionClaim claim) {
        return startExecutionClaim(claim, () -> true);
    }

    @Override
    public boolean startExecutionClaim(ExecutionClaim claim, Supplier<Boolean> transition) {
        synchronized (taskExclusion(claim.taskId())) {
            ClaimRecord current = currentClaimRecord(claim);
            if (current == null || current.workerStarted() || !claim.expiresAt().isAfter(clock.instant())) {
                return false;
            }
            if (!transition.get()) {
                return false;
            }
            executionClaims.put(claim.taskId(), new ClaimRecord(claim, current.publicationTarget(),
                    current.liveRevocationIdentity(), current.liveRevoker(), true, current.recoveryInFlight(),
                    current.settlementPending(), current.settlementSource()));
            return true;
        }
    }

    @Override
    public void finishExecutionRecovery(ExecutionClaim claim, boolean failedClosed) {
        synchronized (taskExclusion(claim.taskId())) {
            ClaimRecord current = currentClaimRecord(claim);
            if (current != null && claim.mode() == ExecutionClaim.Mode.RECOVERY && current.recoveryInFlight()) {
                ExecutionClaim settled = failedClosed
                        ? new ExecutionClaim(claim.taskId(), claim.owner(), claim.mode(), claim.epoch(), clock.instant())
                        : claim;
                executionClaims.put(claim.taskId(), new ClaimRecord(settled, current.publicationTarget(),
                        current.liveRevocationIdentity(), current.liveRevoker(), current.workerStarted(), false,
                        current.settlementPending(), current.settlementSource()));
            }
        }
    }

    @Override
    public boolean beginExecutionRecovery(ExecutionClaim claim) {
        synchronized (taskExclusion(claim.taskId())) {
            ClaimRecord current = currentClaimRecord(claim);
            if (current == null || claim.mode() != ExecutionClaim.Mode.RECOVERY || current.recoveryInFlight()
                    || current.settlementPending() || !claim.expiresAt().isAfter(clock.instant())) {
                return false;
            }
            executionClaims.put(claim.taskId(), new ClaimRecord(claim, current.publicationTarget(),
                    current.liveRevocationIdentity(), current.liveRevoker(), current.workerStarted(), true,
                    current.settlementPending(), current.settlementSource()));
            return true;
        }
    }

    @Override
    public @Nullable MainEventBusProcessor recoveryPublicationTarget(ExecutionClaim claim) {
        synchronized (taskExclusion(claim.taskId())) {
            ClaimRecord current = currentClaimRecord(claim);
            return current == null ? null : current.publicationTarget();
        }
    }

    private boolean isExactCurrentClaim(ExecutionClaim claim) {
        return currentClaimRecord(claim) != null;
    }

    private @Nullable ClaimRecord currentClaimRecord(ExecutionClaim claim) {
        ClaimRecord record = executionClaims.get(claim.taskId());
        return record != null && claim.equals(record.claim()) ? record : null;
    }

    private boolean isClaimUsable(ClaimRecord record, ExecutionClaim claim) {
        return claim.equals(record.claim()) && (claim.expiresAt().isAfter(clock.instant())
                || claim.mode() == ExecutionClaim.Mode.RECOVERY && record.recoveryInFlight());
    }

    private Object taskExclusion(String taskId) {
        return taskExclusions.computeIfAbsent(taskId, ignored -> new Object());
    }

    private static void validateClaimRequest(String taskId, String owner, ExecutionClaim.Mode mode,
            Duration leaseDuration) {
        Assert.checkNotNullParam("taskId", taskId);
        Assert.checkNotNullParam("owner", owner);
        Assert.checkNotNullParam("mode", mode);
        Assert.checkNotNullParam("leaseDuration", leaseDuration);
        if (leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("leaseDuration must be positive");
        }
    }

    private static boolean parseLiveCohortEnabled(String value) {
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException(LIVE_COHORT_ENABLED + " must be true or false");
    }

    @Override
    public ListTasksResult list(ListTasksParams params, @Nullable ServerCallContext context) {
        return listWithAuthorization(params, context, authorizationProvider);
    }

    @Override
    public ListTasksResult listAuthorized(ListTasksParams params, ServerCallContext context,
            TaskAuthorizationProvider provider) {
        return listWithAuthorization(params, context, provider);
    }

    private ListTasksResult listWithAuthorization(ListTasksParams params, @Nullable ServerCallContext context,
            @Nullable TaskAuthorizationProvider provider) {
        // Filter and sort tasks in a single stream pipeline
        List<Task> allFilteredTasks = tasks.values().stream()
                .map(StoredTask::task)
                .filter(task -> params.contextId() == null || params.contextId().equals(task.contextId()))
                .filter(task -> params.status() == null ||
                        (task.status() != null && params.status().equals(task.status().state())))
                .filter(task -> params.statusTimestampAfter() == null ||
                        (task.status() != null &&
                         task.status().timestamp() != null &&
                         !task.status().timestamp().toInstant().isBefore(params.statusTimestampAfter())))
                .filter(task -> isReadAuthorized(provider, context, task.id()))
                .sorted(Comparator.comparing(
                        (Task t) -> (t.status() != null && t.status().timestamp() != null)
                                // Truncate to milliseconds for consistency with pageToken precision
                                ? t.status().timestamp().toInstant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
                                : null,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Task::id))
                .toList();

        int totalSize = allFilteredTasks.size();

        // Apply pagination
        int pageSize = params.getEffectivePageSize();
        int startIndex = 0;

        // Handle page token using keyset pagination (format: "timestamp_millis:taskId")
        // Use binary search to efficiently find the first task after the pageToken position (O(log N))
        PageToken pageToken = PageToken.fromString(params.pageToken());
        if (pageToken != null) {
            java.time.Instant tokenTimestamp = pageToken.timestamp();
            String tokenId = pageToken.id();

            // Binary search for first task where: timestamp < tokenTimestamp OR (timestamp == tokenTimestamp AND id > tokenId)
            // Since list is sorted (timestamp DESC, id ASC), we search for the insertion point
            int left = 0;
            int right = allFilteredTasks.size();

            while (left < right) {
                int mid = left + (right - left) / 2;
                Task task = allFilteredTasks.get(mid);

                java.time.Instant taskTimestamp = (task.status() != null && task.status().timestamp() != null)
                        ? task.status().timestamp().toInstant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
                        : null;

                if (taskTimestamp == null) {
                    // Task with null timestamp is always "before" a token with a timestamp, as they are sorted last.
                    // So, we search in the right half.
                    left = mid + 1;
                } else {
                    int timestampCompare = taskTimestamp.compareTo(tokenTimestamp);

                    if (timestampCompare < 0 || (timestampCompare == 0 && task.id().compareTo(tokenId) > 0)) {
                        // This task is after the token, search left half
                        right = mid;
                    } else {
                        // This task is before or equal to token, search right half
                        left = mid + 1;
                    }
                }
            }
            startIndex = left;
        }

        // Get the page of tasks
        int endIndex = Math.min(startIndex + pageSize, allFilteredTasks.size());
        List<Task> pageTasks = allFilteredTasks.subList(startIndex, endIndex);

        // Determine next page token (format: "timestamp_millis:taskId")
        String nextPageToken = null;
        if (endIndex < allFilteredTasks.size()) {
            Task lastTask = allFilteredTasks.get(endIndex - 1);
            // All tasks have timestamps (TaskStatus canonical constructor ensures this)
            java.time.Instant timestamp = lastTask.status().timestamp().toInstant();
            nextPageToken = new PageToken(timestamp, lastTask.id()).toString();
        }

        // Transform tasks: limit history and optionally remove artifacts
        int historyLength = params.getEffectiveHistoryLength();
        @Nullable Integer timelineLength = params.timelineLength();
        boolean includeArtifacts = params.shouldIncludeArtifacts();

        List<Task> transformedTasks = pageTasks.stream()
                .map(task -> transformTask(task, historyLength, timelineLength, includeArtifacts))
                .toList();

        return new ListTasksResult(transformedTasks, totalSize, transformedTasks.size(), nextPageToken);
    }

    private TaskRevision nextRevision() {
        long revision = revisionSequence.incrementAndGet();
        if (revision <= 0) {
            throw new IllegalStateException("Task storage revision sequence is exhausted");
        }
        return new TaskRevision(revision);
    }

    private static void cancel(TaskCommitSlot.@Nullable Reservation reservation) {
        if (reservation != null) {
            reservation.cancel();
        }
    }

    private Task transformTask(Task task, int historyLength, @Nullable Integer timelineLength,
            boolean includeArtifacts) {
        // History keeps the most recent N messages (list defaults to zero); the timeline window is
        // independent and left as stored when its limit is omitted.
        Task windowed = TaskReadProjection.project(task, historyLength, timelineLength);

        // Remove artifacts if not requested
        if (includeArtifacts) {
            return windowed;
        }
        return Task.builder(windowed).artifacts(List.of()).build();
    }

    @Override
    public boolean isTaskActive(String taskId) {
        Task task = get(taskId);
        if (task == null) {
            return false;
        }
        // Task is active if not in final state
        return task.status() == null || task.status().state() == null
                || !(task.status().state().isFinal()
                        || task.status().state() == TaskState.TASK_STATE_UNSPECIFIED);
    }

    @Override
    public boolean isTaskFinalized(String taskId) {
        Task task = get(taskId);
        if (task == null) {
            return false;
        }
        // Task is finalized if in final state (ignores grace period)
        return task.status() != null && task.status().state() != null
                && (task.status().state().isFinal()
                        || task.status().state() == TaskState.TASK_STATE_UNSPECIFIED);
    }
}
