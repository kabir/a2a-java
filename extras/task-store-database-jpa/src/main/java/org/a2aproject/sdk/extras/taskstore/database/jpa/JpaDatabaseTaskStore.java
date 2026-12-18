package org.a2aproject.sdk.extras.taskstore.database.jpa;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.TypedQuery;
import jakarta.transaction.Transactional;

import org.a2aproject.sdk.extras.common.events.TaskFinalizedEvent;
import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.config.A2AConfigProvider;
import org.a2aproject.sdk.server.tasks.AtomicTaskStore;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.ExecutionClaimAuthority;
import org.a2aproject.sdk.server.tasks.TaskAuthorityCapabilities;
import org.a2aproject.sdk.server.tasks.TaskCommitSlot;
import org.a2aproject.sdk.server.tasks.TaskCommitSlotCallback;
import org.a2aproject.sdk.server.tasks.TaskMutation;
import org.a2aproject.sdk.server.tasks.TaskMutationNotCommittedException;
import org.a2aproject.sdk.server.tasks.TaskMutationOutcomeUnknownException;
import org.a2aproject.sdk.server.tasks.TaskPersistenceException;
import org.a2aproject.sdk.server.tasks.TaskReadProjection;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.a2aproject.sdk.server.tasks.TaskSerializationException;
import org.a2aproject.sdk.server.tasks.TaskStateProvider;
import org.a2aproject.sdk.server.tasks.TaskStoreException;
import org.a2aproject.sdk.server.util.CdiUtils;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.util.PageToken;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Task persistence in the {@code a2a-java} JTA persistence unit. Register
 * {@link JpaTask}, {@link JpaTaskOwner} and {@link JpaTaskExecutionOwner} and apply the application-managed schema
 * migration described in this module's README, including the exact binary ownership index.
 *
 * <p>Authorized listings request {@link JpaTaskAuthorizationCapability} from the configured
 * provider. Supported scopes restrict both database count and page queries; only the page
 * query uses the cursor. Unsupported providers use bounded per-task scanning and fail when
 * an exact count exceeds the configured scan ceiling. Missing call context fails closed.
 * Adding this store does not select an authorization provider.
 */
@ApplicationScoped
@Alternative
@Priority(50)
public class JpaDatabaseTaskStore implements AtomicTaskStore, TaskStateProvider, ExecutionClaimAuthority {

    private static final Logger LOGGER = LoggerFactory.getLogger(JpaDatabaseTaskStore.class);
    private static final String A2A_REPLICATION_GRACE_PERIOD_SECONDS = "a2a.replication.grace-period-seconds";
    private static final String A2A_REPLICATION_MAX_SCANNED_TASKS = "a2a.max-scanned-tasks";
    private static final String A2A_AUTHORIZATION_SCAN_BATCH_SIZE = "a2a.authorization-scan-batch-size";
    private static final String LIVE_COHORT_ENABLED = "a2a.execution.live-cohort.enabled";
    private static final int DEFAULT_AUTHORIZATION_SCAN_BATCH_SIZE = 100;

    @PersistenceContext(unitName = "a2a-java")
    private EntityManager em;

    @Inject
    private Event<TaskFinalizedEvent> taskFinalizedEvent;

    @Inject
    private A2AConfigProvider configProvider;

    @Inject
    JpaTaskMutationTransactions mutationTransactions;

    @Inject
    JpaTaskRevisionAllocator revisions;

    @Inject
    JpaTaskExecutionOwnerTransactions executionOwners;

    @Inject
    JpaTaskMigration migration;

    private final @Nullable TaskAuthorizationProvider authorizationProvider;

    public JpaDatabaseTaskStore() {
        this.authorizationProvider = null;
    }

    @Inject
    public JpaDatabaseTaskStore(@Any Instance<TaskAuthorizationProvider> authorizationProviderInstance) {
        this.authorizationProvider = CdiUtils.getIfResolvable(authorizationProviderInstance);
    }

    /**
     * Grace period for task finalization in replicated scenarios (seconds).
     * After a task reaches a final state, this is the minimum time to wait before cleanup
     * to allow replicated events to arrive and be processed.
     * <p>
     * Property: {@code a2a.replication.grace-period-seconds}<br>
     * Default: 15<br>
     * Note: Property override requires a configurable {@link A2AConfigProvider} on the classpath.
     */
    private long gracePeriodSeconds;
    /**
     * Maximum number of candidate rows inspected by the iterative authorization fallback.
     * Capability-based database queries do not use this limit.
     * An exact authorized count cannot be returned once this limit is exceeded, so the listing
     * fails instead of returning a partial count.
     */
    private long maxScanned;
    /**
     * Number of candidate rows per iterative authorization fallback query only.
     */
    private int authorizationScanBatchSize = DEFAULT_AUTHORIZATION_SCAN_BATCH_SIZE;

    private boolean executionOwnerGuardsEnabled;

    /**
     * Process-local claim-handle state, mirroring {@code InMemoryTaskStore.ClaimRecord}: publication target,
     * revocation callbacks, worker-started and recovery-attempt markers. The durable anchor row carries the
     * authoritative token, epoch and deadline; this registry only holds process-local coordination state and
     * is empty for claims this process did not fence or start.
     */
    private static final class ClaimHandle {
        private volatile @Nullable ExecutionClaim claim;
        private volatile @Nullable MainEventBusProcessor publicationTarget;
        private volatile @Nullable Object liveRevocationIdentity;
        private volatile @Nullable Supplier<Runnable> liveRevoker;
        private volatile boolean workerStarted;
        private volatile boolean recoveryInFlight;
    }

    private final ConcurrentMap<String, ClaimHandle> claimHandles = new ConcurrentHashMap<>();

    /**
     * Bounded process-local reentrant per-task gate for the generic {@code underExecutionClaim} lifecycle.
     * A JDBC lock there would self-block the nested REQUIRES_NEW calls (renewal, claimed mutation) issued from
     * inside the supplier; reentrancy lets a joined outer transaction renew without self-blocking.
     */
    private final ConcurrentMap<String, ReentrantLock> taskGates = new ConcurrentHashMap<>();

    private static final Duration GATE_WAIT_LIMIT = Duration.ofSeconds(30);
    private static final Duration UNKNOWN_SETTLEMENT_RECOVERY_LEASE = Duration.ofSeconds(30);

    private ReentrantLock taskGate(String taskId) {
        return taskGates.computeIfAbsent(taskId, ignored -> new ReentrantLock());
    }

    private boolean enterTaskGate(String taskId) {
        ReentrantLock gate = taskGate(taskId);
        try {
            return gate.tryLock(GATE_WAIT_LIMIT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private ClaimHandle handleFor(String taskId) {
        return claimHandles.computeIfAbsent(taskId, ignored -> new ClaimHandle());
    }

    @PostConstruct
    void initConfig() {
        gracePeriodSeconds = Long.parseLong(configProvider.getValue(A2A_REPLICATION_GRACE_PERIOD_SECONDS));
        maxScanned = Long.parseLong(configProvider.getValue(A2A_REPLICATION_MAX_SCANNED_TASKS));
        authorizationScanBatchSize = Integer.parseInt(configProvider.getValue(A2A_AUTHORIZATION_SCAN_BATCH_SIZE));
        if (maxScanned <= 0) {
            throw new TaskStoreException("a2a.max-scanned-tasks must be greater than zero");
        }
        if (authorizationScanBatchSize <= 0) {
            throw new TaskStoreException("a2a.authorization-scan-batch-size must be greater than zero");
        }
        executionOwnerGuardsEnabled = configProvider.getOptionalValue(LIVE_COHORT_ENABLED)
                .map(JpaDatabaseTaskStore::parseBooleanProperty).orElse(false);
        if (executionOwnerGuardsEnabled) {
            if (!executionOwners.postgresSchemaInstalled()) {
                throw new IllegalStateException("The JPA execution-owner cohort requires the PostgreSQL owner schema");
            }
            var capabilities = migration.authorityCapabilities();
            if (capabilities.storageEpoch() == null || capabilities.nodeEpoch() == null
                    || !capabilities.storageEpoch().equals(capabilities.nodeEpoch())
                    || !capabilities.migrationComplete()) {
                throw new IllegalStateException("The JPA execution-owner cohort requires a matching, fully migrated "
                        + "writer epoch");
            }
        }
    }

    private static boolean parseBooleanProperty(String value) {
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException(LIVE_COHORT_ENABLED + " must be true or false");
    }


    @Transactional
    @Override
    public void save(Task task, boolean isReplicated) {
        LOGGER.debug("Saving task with ID: {} (replicated: {})", task.id(), isReplicated);
        try {
            // Update the managed row in place (never merge a detached copy): that would null the revision,
            // writer epoch and migration marker. The revision still advances so snapshot guards see the write.
            Long epoch = migration.checkWritable();
            if (executionOwnerGuardsEnabled) {
                // Replicated and raw full-Task saves have no execution token. Serialize them on the same anchor
                // and refuse an occupied claim before touching the Task or authorization-owner rows.
                executionOwners.lockAndRequireUnclaimedInCurrentTransaction(task.id());
            }
            JpaTask existing = em.find(JpaTask.class, task.id());
            long createRevision = 0;
            if (existing != null) {
                // The caller's transaction may have persisted this row without flushing it yet.
                em.flush();
                em.refresh(existing, LockModeType.PESSIMISTIC_WRITE);
            } else {
                createRevision = revisions.newRevision();
                existing = em.find(JpaTask.class, task.id(), LockModeType.PESSIMISTIC_WRITE);
            }
            if (existing != null && epoch != null) {
                migration.baseline(existing, epoch, revisions);
                if (task.generation() < existing.getTask().generation()) {
                    throw new TaskPersistenceException(task.id(),
                            "Refusing to overwrite a migrated task with a lower generation");
                }
            }
            if (existing == null) {
                JpaTask created = JpaTask.createFromTask(task);
                created.setRevision(createRevision);
                JpaTaskMigration.stamp(created, task, epoch);
                em.persist(created);
            } else {
                existing.setTask(task);
                JpaTaskMigration.stamp(existing, task, epoch);
                Long current = existing.getRevision();
                existing.setRevision(current == null ? revisions.newRevision() : revisions.successor(current));
            }
            LOGGER.debug("Persisted/updated task with ID: {}", task.id());

            // Only fire TaskFinalizedEvent for locally-generated final states, NOT for replicated events
            // This prevents feedback loops where receiving a replicated final task triggers another replication
            if (!isReplicated && task.status() != null && task.status().state() != null && task.status().state().isFinal()) {
                // Fire CDI event if task reached final state
                // IMPORTANT: The event will be delivered AFTER transaction commits (AFTER_SUCCESS observers)
                // This ensures the task's final state is durably stored before the final task and poison pill are sent
                LOGGER.debug("Task {} is in final state, firing TaskFinalizedEvent with full Task", task.id());
                taskFinalizedEvent.fire(new TaskFinalizedEvent(task.id(), task));
            } else if (isReplicated && task.status() != null && task.status().state() != null && task.status().state().isFinal()) {
                LOGGER.debug("Task {} is in final state but from replication - NOT firing TaskFinalizedEvent (prevents feedback loop)", task.id());
            }
        } catch (JsonProcessingException e) {
            LOGGER.error("Failed to serialize task with ID: {}", task.id(), e);
            throw new TaskSerializationException(task.id(),
                "Failed to serialize task for persistence", e);
        } catch (PersistenceException e) {
            LOGGER.error("Database save failed for task with ID: {}", task.id(), e);
            throw new TaskPersistenceException(task.id(),
                "Database save failed for task", e);
        }
    }

    @Override
    public TaskAuthorityCapabilities authorityCapabilities() {
        return migration.authorityCapabilities();
    }

    @Override
    public boolean liveCohortEnabled() {
        // Durable admission requires the managed execution lifecycle. The property enables write guards only.
        return false;
    }

    @Override
    public boolean expiredOwnerRecoveryEnabled() {
        // Already-recorded eligible expired owners are recovered whenever the guarded cohort is active; the
        // startup validation (owner schema installed, matching fully migrated writer epoch) is enforced by
        // initConfig. Expiry is evaluated against PostgreSQL clock_timestamp() under the anchor lock, so this
        // cohort needs no synchronized-clock health signal and durable live admission stays disabled.
        return executionOwnerGuardsEnabled;
    }

    @Override
    public boolean artifactOnlyClaimArbitrationEnabled() {
        return executionOwnerGuardsEnabled;
    }

    /** Whether the optional execution-owner cohort guards this store's writes. */
    public boolean executionOwnerGuardsEnabled() {
        return executionOwnerGuardsEnabled;
    }

    @Override
    public @Nullable TaskSnapshot readSnapshot(String taskId) {
        try {
            return mutationTransactions.read(taskId);
        } catch (PersistenceException e) {
            throw new TaskPersistenceException(taskId, "Database retrieval failed for task", e);
        }
    }

    @Override
    public CommittedMutation mutate(String taskId, TaskMutation mutation) {
        return mutate(taskId, mutation, TaskCommitSlotCallback.NONE);
    }

    /**
     * Plans and commits in its own database transaction. A slot is made publishable only after that
     * transaction has completed its commit; every failure after the commit started and not known to be
     * a rollback is reported as an unknown outcome and never as a rollback.
     */
    @Override
    public CommittedMutation mutate(String taskId, TaskMutation mutation, TaskCommitSlotCallback slotCallback) {
        return commitMutation(taskId, null, mutation, slotCallback,
                executionOwnerGuardsEnabled ? MutationPath.UNCLAIMED_GUARDED : MutationPath.LEGACY);
    }

    @Override
    public CommittedMutation mutateWithExecutionClaim(String taskId, ExecutionClaim claim, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback) {
        return commitMutation(taskId, claim, mutation, slotCallback, MutationPath.CLAIMED);
    }

    @Override
    public CommittedMutation mutateWithoutExecutionClaim(String taskId, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback) {
        return commitMutation(taskId, null, mutation, slotCallback,
                executionOwnerGuardsEnabled ? MutationPath.EXCLUDE_LIVE : MutationPath.LEGACY);
    }

    private enum MutationPath {
        LEGACY,
        CLAIMED,
        UNCLAIMED_GUARDED,
        EXCLUDE_LIVE
    }

    private CommittedMutation commitMutation(String taskId, @Nullable ExecutionClaim claim, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback, MutationPath path) {
        Assert.checkNotNullParam("taskId", taskId);
        Assert.checkNotNullParam("mutation", mutation);
        Assert.checkNotNullParam("slotCallback", slotCallback);
        if (path == MutationPath.CLAIMED && claim.mode() == ExecutionClaim.Mode.RECOVERY
                && !recoveryAttemptInFlight(taskId, claim)) {
            // A recovery token permits only an in-flight recovery attempt's terminalization.
            throw new TaskMutationNotCommittedException(taskId,
                    "recovery claim has no in-flight recovery attempt");
        }
        AtomicReference<TaskCommitSlot.@Nullable Reservation> reservation = new AtomicReference<>();
        try {
            CommittedMutation committed = switch (path) {
                case LEGACY -> mutationTransactions.commit(taskId, mutation, slotCallback, reservation);
                case CLAIMED -> claim.mode() == ExecutionClaim.Mode.RECOVERY
                        ? mutationTransactions.commitRecovery(taskId, claim, mutation, slotCallback, reservation)
                        : mutationTransactions.commitOwned(taskId,
                                Assert.checkNotNullParam("claim", claim), mutation, slotCallback, reservation);
                case EXCLUDE_LIVE -> mutationTransactions.commitExcludingLive(taskId, mutation, slotCallback,
                        reservation);
                case UNCLAIMED_GUARDED -> mutationTransactions.commitUnclaimed(taskId, mutation, slotCallback,
                        reservation);
            };
            TaskCommitSlot.Reservation reserved = reservation.get();
            if (reserved != null) {
                reserved.markCommitted();
            }
            return committed;
        } catch (TaskMutationNotCommittedException failure) {
            cancel(reservation);
            throw failure;
        } catch (TaskMutationOutcomeUnknownException failure) {
            cancel(reservation);
            throw failure;
        } catch (RuntimeException failure) {
            cancel(reservation);
            throw new TaskMutationOutcomeUnknownException(taskId,
                    "Task mutation storage outcome is unknown", failure);
        } catch (Error failure) {
            cancel(reservation);
            throw failure;
        }
    }

    /**
     * Plans and applies a mutation inside the <em>caller's</em> transaction, for callers that share the
     * persistence unit with other stores (for example the JPA push notification configuration store) and
     * need both writes to commit or roll back together. The caller owns the commit; no publication slot is
     * reserved and nothing is visible to other transactions until the caller commits. The returned events
     * and snapshot are <em>proposed</em>: the caller must not publish or notify them before its own commit
     * succeeds. A task row already loaded in the caller's persistence context is refreshed under lock.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public CommittedMutation mutateInTransaction(String taskId, TaskMutation mutation) {
        String checkedTaskId = Assert.checkNotNullParam("taskId", taskId);
        TaskMutation checkedMutation = Assert.checkNotNullParam("mutation", mutation);
        return executionOwnerGuardsEnabled ? mutationTransactions.joinedUnclaimed(checkedTaskId, checkedMutation)
                : mutationTransactions.joined(checkedTaskId, checkedMutation);
    }

    /**
     * Locks and validates a token in the caller's transaction. Same-unit coordinators call this before taking
     * Task or configuration locks, then use the owner-aware {@link #mutateInTransaction(String, ExecutionClaim,
     * TaskMutation)} entry point.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public void lockExecutionClaimInTransaction(ExecutionClaim claim) {
        mutationTransactions.lockExecutionClaim(Assert.checkNotNullParam("claim", claim).taskId(), claim);
    }

    /** Returns proposed state inside the caller's transaction; the outer transaction owns commit/publication. */
    @Transactional(Transactional.TxType.MANDATORY)
    public CommittedMutation mutateInTransaction(String taskId, ExecutionClaim claim, TaskMutation mutation) {
        return mutationTransactions.joinedOwned(Assert.checkNotNullParam("taskId", taskId),
                Assert.checkNotNullParam("claim", claim), Assert.checkNotNullParam("mutation", mutation));
    }

    /**
     * Returns proposed state inside the caller's transaction and reserves the ordered publication slot before
     * the caller commits. The reservation is unconfirmed: the caller marks it committed only after its own
     * transaction commits, and cancels it on any failure so local publication never treats proposed state as
     * confirmed acceptance.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public CommittedMutation mutateInTransaction(String taskId, ExecutionClaim claim, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback,
            AtomicReference<TaskCommitSlot.@Nullable Reservation> reservation) {
        return mutationTransactions.joinedOwned(Assert.checkNotNullParam("taskId", taskId),
                Assert.checkNotNullParam("claim", claim), Assert.checkNotNullParam("mutation", mutation),
                Assert.checkNotNullParam("slotCallback", slotCallback),
                Assert.checkNotNullParam("reservation", reservation));
    }

    @Override
    public Optional<ExecutionClaim> acquireExecutionClaim(String taskId, String owner, ExecutionClaim.Mode mode,
            Duration leaseDuration) {
        if (!liveCohortEnabled()) {
            return Optional.empty();
        }
        Optional<ExecutionClaim> acquired = executionOwners.acquire(taskId, owner, mode, leaseDuration);
        acquired.ifPresent(claim -> {
            ClaimHandle handle = handleFor(taskId);
            handle.claim = claim;
            handle.publicationTarget = null;
            handle.liveRevocationIdentity = null;
            handle.liveRevoker = null;
            handle.workerStarted = false;
            handle.recoveryInFlight = false;
        });
        return acquired;
    }

    @Override
    public Optional<ExecutionClaim> acquireExecutionClaim(String taskId, String owner, ExecutionClaim.Mode mode,
            Duration leaseDuration, @Nullable MainEventBusProcessor publicationTarget,
            @Nullable Object liveRevocationIdentity, @Nullable Supplier<Runnable> liveRevoker) {
        if (!liveCohortEnabled()) {
            return Optional.empty();
        }
        Optional<ExecutionClaim> acquired = executionOwners.acquire(taskId, owner, mode, leaseDuration);
        acquired.ifPresent(claim -> {
            ClaimHandle handle = handleFor(taskId);
            handle.claim = claim;
            handle.publicationTarget = publicationTarget;
            handle.liveRevocationIdentity = liveRevocationIdentity;
            handle.liveRevoker = liveRevoker;
            handle.workerStarted = false;
            handle.recoveryInFlight = false;
        });
        return acquired;
    }

    @Override
    public Optional<ExecutionClaim> renewExecutionClaim(ExecutionClaim claim, Duration leaseDuration) {
        if (!enterTaskGate(claim.taskId())) {
            return Optional.empty();
        }
        try {
            ClaimHandle handle = claimHandles.get(claim.taskId());
            if (handle != null && handle.recoveryInFlight) {
                return Optional.empty();
            }
            Optional<ExecutionClaim> renewed = executionOwners.renew(claim, leaseDuration);
            // The renewed deadline is resolved only from this exact token's own renewal; a replacement owner is
            // never adopted from an authority lookup.
            renewed.ifPresent(current -> {
                if (handle != null) {
                    handle.claim = current;
                }
            });
            return renewed;
        } finally {
            taskGate(claim.taskId()).unlock();
        }
    }

    @Override
    public boolean compareAndReleaseExecutionClaim(ExecutionClaim claim) {
        boolean released = executionOwners.release(claim);
        if (released) {
            claimHandles.remove(claim.taskId());
        }
        return released;
    }

    @Override
    public Optional<ExecutionClaim> fenceExecutionClaim(ExecutionClaim claim, String recoveryOwner,
            Duration recoveryDuration) {
        if (!executionOwnerGuardsEnabled) {
            return Optional.empty();
        }
        // Explicit exact revocation of a locally known failed owner, regardless of expiry; expired-only scan
        // fencing is kept in fenceExpiredExecutionClaim below so a stale scan cannot revoke a renewed owner.
        Optional<ExecutionClaim> recovery = executionOwners.fenceExact(claim, recoveryOwner, recoveryDuration);
        recovery.ifPresent(current -> {
            ClaimHandle handle = handleFor(claim.taskId());
            handle.claim = current;
            handle.workerStarted = false;
            handle.recoveryInFlight = false;
        });
        runRegisteredRevoker(claim);
        return recovery;
    }

    @Override
    public Optional<ExecutionClaim> fenceExpiredExecutionClaim(ExecutionClaim candidate, String recoveryOwner,
            Duration recoveryDuration) {
        if (!executionOwnerGuardsEnabled) {
            return Optional.empty();
        }
        // Expired-only scan fencing: the deadline is rechecked against database clock_timestamp() under the
        // anchor lock, so a candidate that was renewed or replaced while the scan waited is never revoked.
        Optional<ExecutionClaim> recovery = executionOwners.fenceExpired(candidate, recoveryOwner,
                recoveryDuration);
        recovery.ifPresent(current -> {
            ClaimHandle handle = handleFor(candidate.taskId());
            handle.claim = current;
            handle.workerStarted = false;
            handle.recoveryInFlight = false;
        });
        runRegisteredRevoker(candidate);
        return recovery;
    }

    /** Runs a registered LIVE revocation only after the fence has committed, outside the task gate. */
    private void runRegisteredRevoker(ExecutionClaim fenced) {
        ClaimHandle handle = claimHandles.get(fenced.taskId());
        Supplier<Runnable> revoker = handle == null ? null : handle.liveRevoker;
        if (revoker == null) {
            return;
        }
        try {
            Runnable revocation = revoker.get();
            if (revocation != null) {
                revocation.run();
            }
        } catch (RuntimeException ignored) {
            // The replacement authority token is already durable; a failed local revoker cannot restore it.
        }
    }

    @Override
    public boolean validateExecutionClaim(ExecutionClaim claim) {
        return executionOwners.validate(claim);
    }

    @Override
    public boolean hasActiveExecutionClaim(String taskId) {
        return executionOwners.hasActiveClaim(taskId);
    }

    @Override
    public List<ExecutionClaim> expiredExecutionClaims(int limit) {
        // Recovery scanning is available whenever the execution-owner cohort property is on; durable live
        // admission stays disabled independently. Candidates are evaluated against database time.
        return executionOwnerGuardsEnabled ? executionOwners.expiredCandidates(limit) : List.of();
    }

    @Override
    public @Nullable ExecutionClaim currentExecutionClaim(String taskId) {
        return executionOwners.current(taskId).orElse(null);
    }

    @Override
    public @Nullable TaskSnapshot readWithExecutionClaim(String taskId, ExecutionClaim claim) {
        return mutationTransactions.readWithExecutionClaim(taskId, claim);
    }

    @Override
    public <T> Optional<T> underExecutionClaim(ExecutionClaim claim, Supplier<T> action) {
        if (!enterTaskGate(claim.taskId())) {
            return Optional.empty();
        }
        try {
            if (!executionOwners.validate(claim)) {
                return Optional.empty();
            }
            return Optional.ofNullable(action.get());
        } finally {
            taskGate(claim.taskId()).unlock();
        }
    }

    @Override
    public boolean startExecutionClaim(ExecutionClaim claim) {
        return startExecutionClaim(claim, () -> true);
    }

    @Override
    public boolean startExecutionClaim(ExecutionClaim claim, Supplier<Boolean> transition) {
        if (!enterTaskGate(claim.taskId())) {
            return false;
        }
        try {
            if (!executionOwners.validate(claim)) {
                return false;
            }
            ClaimHandle handle = claimHandles.get(claim.taskId());
            if (handle != null && handle.claim != null && handle.claim.equals(claim) && handle.workerStarted) {
                return false;
            }
            if (!transition.get()) {
                return false;
            }
            // Persist started=true under the anchor in its own short transaction: no nested database write,
            // executor invocation or user completion happens inside the transition.
            if (!executionOwners.start(claim)) {
                return false;
            }
            ClaimHandle bound = handleFor(claim.taskId());
            bound.claim = claim;
            bound.workerStarted = true;
            return true;
        } finally {
            taskGate(claim.taskId()).unlock();
        }
    }

    @Override
    public boolean beginExecutionRecovery(ExecutionClaim claim) {
        if (claim.mode() != ExecutionClaim.Mode.RECOVERY) {
            return false;
        }
        if (!enterTaskGate(claim.taskId())) {
            return false;
        }
        try {
            if (!executionOwners.validate(claim)) {
                return false;
            }
            ClaimHandle handle = handleFor(claim.taskId());
            if (handle.recoveryInFlight) {
                return false;
            }
            handle.claim = claim;
            handle.recoveryInFlight = true;
            return true;
        } finally {
            taskGate(claim.taskId()).unlock();
        }
    }

    @Override
    public void finishExecutionRecovery(ExecutionClaim claim, boolean failedClosed) {
        if (!enterTaskGate(claim.taskId())) {
            return;
        }
        try {
            ClaimHandle handle = claimHandles.get(claim.taskId());
            if (handle == null || handle.claim == null || !handle.claim.equals(claim)
                    || claim.mode() != ExecutionClaim.Mode.RECOVERY || !handle.recoveryInFlight) {
                return;
            }
            handle.recoveryInFlight = false;
            // The persisted RECOVERY token and deadline stay in the anchor: a failed attempt retains its claim
            // for a bounded retry and the durable lease bounds the next attempt.
        } finally {
            taskGate(claim.taskId()).unlock();
        }
    }

    @Override
    public @Nullable ExecutionClaim settleUnknownExecutionClaim(ExecutionClaim failedClaim) {
        if (!executionOwnerGuardsEnabled) {
            return null;
        }
        // Runs after the failed call's local completion boundary: replace the exact failed token with a higher
        // RECOVERY epoch. Never treat a failed fence as proof of rollback: a mismatch leaves the claim untouched.
        Optional<ExecutionClaim> recovery = executionOwners.fenceExact(failedClaim,
                "recovery-unknown-" + failedClaim.owner(), UNKNOWN_SETTLEMENT_RECOVERY_LEASE);
        recovery.ifPresent(current -> {
            ClaimHandle handle = handleFor(failedClaim.taskId());
            handle.claim = current;
            handle.workerStarted = false;
            handle.recoveryInFlight = false;
        });
        runRegisteredRevoker(failedClaim);
        return recovery.orElse(null);
    }

    @Override
    public @Nullable MainEventBusProcessor recoveryPublicationTarget(ExecutionClaim claim) {
        ClaimHandle handle = claimHandles.get(claim.taskId());
        return handle != null && handle.claim != null && handle.claim.equals(claim)
                ? handle.publicationTarget : null;
    }

    /** Whether an in-process recovery attempt is currently running for the exact claim token. */
    private boolean recoveryAttemptInFlight(String taskId, ExecutionClaim claim) {
        ClaimHandle handle = claimHandles.get(taskId);
        return handle != null && handle.recoveryInFlight && handle.claim != null && handle.claim.equals(claim);
    }

    private static void cancel(AtomicReference<TaskCommitSlot.@Nullable Reservation> reservation) {
        TaskCommitSlot.Reservation reserved = reservation.get();
        if (reserved != null) {
            reserved.cancel();
        }
    }

    @Transactional
    @Override
    public Task get(String taskId) {
        LOGGER.debug("Retrieving task with ID: {}", taskId);
        try {
            JpaTask jpaTask = em.find(JpaTask.class, taskId);
            if (jpaTask == null) {
                LOGGER.debug("Task not found with ID: {}", taskId);
                return null;
            }

            try {
                Task task = jpaTask.getTask();
                LOGGER.debug("Successfully retrieved task with ID: {}", taskId);
                return task;
            } catch (JsonProcessingException e) {
                LOGGER.error("Failed to deserialize task with ID: {}", taskId, e);
                throw new TaskSerializationException(taskId,
                    "Failed to deserialize task from database", e);
            }

        } catch (PersistenceException e) {
            LOGGER.error("Database retrieval failed for task with ID: {}", taskId, e);
            throw new TaskPersistenceException(taskId,
                "Database retrieval failed for task", e);
        }
    }

    @Transactional
    @Override
    public void delete(String taskId) {
        LOGGER.debug("Deleting task with ID: {}", taskId);
        try {
            migration.checkWritable();
            if (executionOwnerGuardsEnabled) {
                executionOwners.lockAndRequireUnclaimedInCurrentTransaction(taskId);
            }
            em.createQuery("DELETE FROM JpaTaskOwner o WHERE o.taskId = :taskId")
                    .setParameter("taskId", taskId).executeUpdate();
            JpaTask jpaTask = em.find(JpaTask.class, taskId);
            if (jpaTask != null) {
                em.remove(jpaTask);
                LOGGER.debug("Successfully deleted task with ID: {}", taskId);
            } else {
                LOGGER.debug("Task not found for deletion with ID: {}", taskId);
            }
        } catch (PersistenceException e) {
            LOGGER.error("Database deletion failed for task with ID: {}", taskId, e);
            throw new TaskPersistenceException(taskId,
                "Database deletion failed for task", e);
        }
    }

    /**
     * Determines if a task is considered active for queue management purposes.
     * <p>A task is active if:</p>
     * <ul>
     *   <li>Its state is not final, OR</li>
     *   <li>Its state is final but it was finalized within the grace period</li>
     * </ul>
     * <p>
     * The grace period handles the race condition where events are published to Kafka
     * while a task is active, but consumed on a replica node after the task is finalized.
     * </p>
     *
     * @param taskId the task ID to check
     * @return true if the task is active (or recently finalized within grace period), false otherwise
     */
    @Transactional
    @Override
    public boolean isTaskActive(String taskId) {
        LOGGER.debug("Checking if task is active: {}", taskId);

        JpaTask jpaTask = em.find(JpaTask.class, taskId);
        if (jpaTask == null) {
            LOGGER.debug("Task not found, considering inactive: {}", taskId);
            return false;
        }

        try {
            Task task = jpaTask.getTask();

            // Task is active if not in final state
            if (task.status() == null || task.status().state() == null || !task.status().state().isFinal()) {
                LOGGER.debug("Task is not in final state, considering active: {}", taskId);
                return true;
            }

            // Task is in final state - check grace period
            Instant finalizedAt = jpaTask.getFinalizedAt();
            if (finalizedAt == null) {
                // Should not happen, but defensive: if final state but no timestamp, consider inactive
                LOGGER.warn("Task {} is in final state but has no finalizedAt timestamp, considering inactive", taskId);
                return false;
            }

            Instant gracePeriodEnd = finalizedAt.plus(Duration.ofSeconds(gracePeriodSeconds));
            Instant now = Instant.now();

            boolean withinGracePeriod = now.isBefore(gracePeriodEnd);
            LOGGER.debug("Task {} is final. FinalizedAt: {}, GracePeriodEnd: {}, Now: {}, Active: {}",
                    taskId, finalizedAt, gracePeriodEnd, now, withinGracePeriod);

            return withinGracePeriod;

        } catch (JsonProcessingException e) {
            LOGGER.error("Failed to deserialize task with ID: {}, considering inactive", taskId, e);
            return false;
        }
    }

    /**
     * Determines if a task is in a final state, ignoring the grace period.
     * <p>
     * This method performs an immediate check: returns true only if the task
     * is in a final state (COMPLETED, CANCELED, FAILED, etc.), regardless of when
     * it was finalized.
     * </p>
     * <p>
     * This method is used by the MainQueue.onClose callback to decide whether
     * to publish the QueueClosedEvent "poison pill". By ignoring the grace period,
     * it ensures that subscribers are terminated immediately when the task is done,
     * providing responsive UX.
     * </p>
     *
     * @param taskId the task ID to check
     * @return true if the task is in a final state (ignoring grace period), false otherwise
     */
    @Transactional
    @Override
    public boolean isTaskFinalized(String taskId) {
        LOGGER.debug("Checking if task is finalized: {}", taskId);

        JpaTask jpaTask = em.find(JpaTask.class, taskId);
        if (jpaTask == null) {
            LOGGER.debug("Task not found, considering not finalized: {}", taskId);
            return false;
        }

        try {
            Task task = jpaTask.getTask();

            // Task is finalized if in final state (ignore grace period)
            boolean isFinalized = task.status() != null
                && task.status().state() != null
                && task.status().state().isFinal();

            LOGGER.debug("Task {} finalization check: {}", taskId, isFinalized);
            return isFinalized;

        } catch (JsonProcessingException e) {
            LOGGER.error("Failed to deserialize task with ID: {}, considering not finalized", taskId, e);
            return false;
        }
    }

    @Transactional
    @Override
    public ListTasksResult list(ListTasksParams params, @Nullable ServerCallContext context) {
        return listWithAuthorization(params, context, authorizationProvider);
    }

    @Transactional
    @Override
    public ListTasksResult listAuthorized(ListTasksParams params, ServerCallContext context,
            TaskAuthorizationProvider provider) {
        return listWithAuthorization(params, context, provider);
    }

    private ListTasksResult listWithAuthorization(ListTasksParams params, @Nullable ServerCallContext context,
            @Nullable TaskAuthorizationProvider provider) {
        LOGGER.debug("Listing tasks with params: contextId={}, status={}, pageSize={}, pageToken={}",
                params.contextId(), params.status(), params.pageSize(), params.pageToken());

        try {
            if (provider != null && context == null) {
                LOGGER.warn("Authorization provider is configured but no ServerCallContext available — "
                        + "returning empty result (fail-closed)");
                return new ListTasksResult(List.of(), 0, 0, null);
            }
            Optional<JpaTaskAuthorizationCapability> capability = provider == null ? Optional.empty()
                    : provider.getCapability(JpaTaskAuthorizationCapability.class);
            JpaTaskReadScope scope = capability.isPresent()
                    ? java.util.Objects.requireNonNull(capability.get().readScope(context, TaskOperation.LIST_TASKS)) : null;
            if (scope instanceof JpaTaskReadScope.None) {
                return new ListTasksResult(List.of(), 0, 0, null);
            }
            byte[] subjectKey = scope instanceof JpaTaskReadScope.OwnedBy owned
                    ? JpaSubjectKey.encode(owned.subjectKey()) : null;
            int pageSize = params.getEffectivePageSize();

            // Build base WHERE clause (without cursor — shared across iterations)
            String baseWhereClause = buildBaseWhereClause(params);
            if (subjectKey != null) {
                baseWhereClause += " AND EXISTS (SELECT 1 FROM JpaTaskOwner o"
                        + " WHERE o.taskId = t.id AND o.subjectKey = :subjectKey)";
            }

            List<Task> tasks;
            boolean hasMore;
            int totalSize;
            PageToken cursor = PageToken.fromString(params.pageToken());
            PageToken scanCursor = cursor;

            if (provider != null && capability.isEmpty()) {
                AuthorizedTaskCount authorizedTaskCount = countAuthorizedTasks(
                        baseWhereClause, params, cursor, context, provider);
                tasks = new ArrayList<>(pageSize);
                boolean dbExhausted = false;
                long totalScanned = 0;

                while (tasks.size() < pageSize && !dbExhausted && totalScanned < maxScanned) {
                    long remaining = maxScanned - totalScanned;
                    int limit = (int) Math.min(remaining, authorizationScanBatchSize);
                    TypedQuery<JpaTask> query = createPageQuery(
                            baseWhereClause, params, scanCursor, limit);
                    List<JpaTask> batch = query.getResultList();

                    dbExhausted = batch.size() < limit;
                    int batchEnd = (int) Math.min(batch.size(), remaining);
                    int processedCount = 0;
                    for (int i = 0; i < batchEnd; i++) {
                        JpaTask jpaTask = batch.get(i);
                        processedCount++;
                        totalScanned++;
                        Task task = deserializeTask(jpaTask);
                        if (isReadAuthorized(provider, context, task.id())) {
                            tasks.add(task);
                            if (tasks.size() == pageSize) {
                                break;
                            }
                        }
                    }
                    if (processedCount > 0) {
                        JpaTask last = batch.get(processedCount - 1);
                        scanCursor = new PageToken(last.getStatusTimestamp(), last.getId());
                    }
                }

                hasMore = authorizedTaskCount.totalSize() > authorizedTaskCount.beforePage() + tasks.size();
                totalSize = authorizedTaskCount.totalSize();
            } else {
                // Supported authorization scopes are enforced by the database.
                totalSize = executeCountQuery(baseWhereClause, params, subjectKey);
                TypedQuery<JpaTask> query = createPageQuery(
                        baseWhereClause, params, cursor, pageSize + 1, subjectKey);
                List<JpaTask> jpaTasksPage = query.getResultList();

                hasMore = jpaTasksPage.size() > pageSize;
                int batchEnd = Math.min(jpaTasksPage.size(), pageSize);

                tasks = new ArrayList<>(batchEnd);
                for (int i = 0; i < batchEnd; i++) {
                    tasks.add(deserializeTask(jpaTasksPage.get(i)));
                }
            }

            // Determine next page token from the last returned task
            String nextPageToken = null;
            if (hasMore && !tasks.isEmpty()) {
                Task lastTask = tasks.get(tasks.size() - 1);
                Instant timestamp = lastTask.status().timestamp().toInstant();
                nextPageToken = new PageToken(timestamp, lastTask.id()).toString();
            } else if (hasMore) {
                nextPageToken = scanCursor == null ? null : scanCursor.toString();
            }

            // Apply post-processing transformations (history limiting, artifact removal)
            int historyLength = params.getEffectiveHistoryLength();
            @Nullable Integer timelineLength = params.timelineLength();
            boolean includeArtifacts = params.shouldIncludeArtifacts();

            List<Task> transformedTasks = tasks.stream()
                    .map(task -> transformTask(task, historyLength, timelineLength, includeArtifacts))
                    .toList();

            LOGGER.debug("Returning {} tasks out of {} total", transformedTasks.size(), totalSize);
            return new ListTasksResult(transformedTasks, totalSize, transformedTasks.size(), nextPageToken);

        } catch (PersistenceException e) {
            LOGGER.error("Database query failed during list operation", e);
            throw new TaskPersistenceException(null,
                "Database query failed during list operation", e);
        }
    }

    private String buildBaseWhereClause(ListTasksParams params) {
        StringBuilder sb = new StringBuilder(" WHERE 1=1");
        if (params.contextId() != null) {
            sb.append(" AND t.contextId = :contextId");
        }
        if (params.status() != null) {
            sb.append(" AND t.state = :state");
        }
        if (params.statusTimestampAfter() != null) {
            sb.append(" AND (t.statusTimestampSeconds > :statusTimestampSeconds"
                    + " OR (t.statusTimestampSeconds = :statusTimestampSeconds"
                    + " AND t.statusTimestampNanos >= :statusTimestampNanos))");
        }
        return sb.toString();
    }

    private TypedQuery<JpaTask> createPageQuery(String baseWhereClause,
            ListTasksParams params, @org.jspecify.annotations.Nullable PageToken cursor, int maxResults) {
        return createPageQuery(baseWhereClause, params, cursor, maxResults, null);
    }

    private TypedQuery<JpaTask> createPageQuery(String baseWhereClause,
            ListTasksParams params, @Nullable PageToken cursor, int maxResults, byte @Nullable [] subjectKey) {
        StringBuilder jpql = new StringBuilder("SELECT t FROM JpaTask t").append(baseWhereClause);
        if (cursor != null) {
            jpql.append(" AND (t.statusTimestamp < :tokenTimestamp"
                    + " OR (t.statusTimestamp = :tokenTimestamp AND t.id > :tokenId))");
        }
        jpql.append(" ORDER BY t.statusTimestamp DESC, t.id ASC");

        TypedQuery<JpaTask> query = em.createQuery(jpql.toString(), JpaTask.class);
        setFilterParameters(query, params);
        if (subjectKey != null) { query.setParameter("subjectKey", subjectKey); }
        if (cursor != null) {
            query.setParameter("tokenTimestamp", cursor.timestamp());
            query.setParameter("tokenId", cursor.id());
        }
        query.setMaxResults(maxResults);
        return query;
    }

    private int executeCountQuery(String baseWhereClause, ListTasksParams params, byte @Nullable [] subjectKey) {
        String jpql = "SELECT COUNT(t) FROM JpaTask t" + baseWhereClause;
        TypedQuery<Long> countQuery = em.createQuery(jpql, Long.class);
        setFilterParameters(countQuery, params);
        if (subjectKey != null) { countQuery.setParameter("subjectKey", subjectKey); }
        return countQuery.getSingleResult().intValue();
    }

    /**
     * Counts every authorized candidate and the authorized candidates at or before the requested
     * cursor. The latter lets the page scan determine whether another authorized task exists
     * without advertising a token that can only lead to an empty page.
     */
    private AuthorizedTaskCount countAuthorizedTasks(String baseWhereClause, ListTasksParams params,
            @Nullable PageToken pageCursor, ServerCallContext context, TaskAuthorizationProvider provider) {
        PageToken countCursor = null;
        long scanned = 0;
        int totalSize = 0;
        int beforePage = 0;

        while (true) {
            long remaining = maxScanned - scanned;
            if (remaining <= 0) {
                throw new TaskStoreException("Authorized task listing exceeded its scan limit");
            }
            int batchSize = (int) Math.min(remaining, authorizationScanBatchSize);
            // Fetch a look-ahead row. It distinguishes an exhausted database from a full final
            // batch without inspecting an additional candidate for authorization.
            List<JpaTask> batch = createPageQuery(baseWhereClause, params, countCursor, batchSize + 1)
                    .getResultList();
            int processedCount = Math.min(batch.size(), batchSize);
            for (int i = 0; i < processedCount; i++) {
                JpaTask jpaTask = batch.get(i);
                scanned++;
                if (isReadAuthorized(provider, context, jpaTask.getId())) {
                    totalSize++;
                    if (isAtOrBeforeCursor(jpaTask, pageCursor)) {
                        beforePage++;
                    }
                }
            }
            if (batch.size() <= batchSize) {
                return new AuthorizedTaskCount(totalSize, beforePage);
            }
            JpaTask last = batch.get(processedCount - 1);
            countCursor = new PageToken(last.getStatusTimestamp(), last.getId());
        }
    }

    private static boolean isAtOrBeforeCursor(JpaTask task, @Nullable PageToken cursor) {
        if (cursor == null) {
            return false;
        }
        int timestampComparison = task.getStatusTimestamp().compareTo(cursor.timestamp());
        return timestampComparison > 0
                || (timestampComparison == 0 && task.getId().compareTo(cursor.id()) <= 0);
    }

    private record AuthorizedTaskCount(int totalSize, int beforePage) {
    }

    private void setFilterParameters(TypedQuery<?> query, ListTasksParams params) {
        if (params.contextId() != null) {
            query.setParameter("contextId", params.contextId());
        }
        if (params.status() != null) {
            query.setParameter("state", params.status().name());
        }
        if (params.statusTimestampAfter() != null) {
            query.setParameter("statusTimestampSeconds", params.statusTimestampAfter().getEpochSecond());
            query.setParameter("statusTimestampNanos", params.statusTimestampAfter().getNano());
        }
    }

    private Task deserializeTask(JpaTask jpaTask) {
        try {
            return jpaTask.getTask();
        } catch (JsonProcessingException e) {
            LOGGER.error("Failed to deserialize task with ID: {}", jpaTask.getId(), e);
            throw new TaskSerializationException(jpaTask.getId(),
                    "Failed to deserialize task during list operation", e);
        }
    }

    private Task transformTask(Task task, int historyLength, @Nullable Integer timelineLength,
            boolean includeArtifacts) {
        // Independent history and timeline windows over the returned view only.
        Task windowed = TaskReadProjection.project(task, historyLength, timelineLength);
        return includeArtifacts ? windowed : Task.builder(windowed).artifacts(List.of()).build();
    }
}
