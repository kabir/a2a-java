package org.a2aproject.sdk.extras.taskstore.database.jpa;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.TypedQuery;
import jakarta.transaction.Transactional;

import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.ExecutionClaimConflictException;
import org.a2aproject.sdk.server.tasks.TaskMutationNotCommittedException;

/**
 * PostgreSQL claim transactions. Every operation serializes on a durable per-task anchor and uses database time
 * only after that lock has been obtained. This authority is not the subject authorization owner table.
 */
@ApplicationScoped
public class JpaTaskExecutionOwnerTransactions {

    private static final long MICROS_PER_SECOND = 1_000_000L;
    private static final String INSERT_ANCHOR = "INSERT INTO a2a_task_execution_owners "
            + "(task_id, owner_epoch, owner_id, mode, expires_at, started) "
            + "VALUES (:taskId, 0, NULL, NULL, NULL, FALSE) ON CONFLICT (task_id) DO NOTHING";

    @PersistenceContext(unitName = "a2a-java")
    EntityManager em;

    /** Returns true only when the PostgreSQL execution-owner schema is installed and queryable. */
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public boolean postgresSchemaInstalled() {
        try {
            Object table = em.createNativeQuery("SELECT to_regclass('a2a_task_execution_owners')")
                    .getSingleResult();
            return table != null;
        } catch (PersistenceException unsupportedDatabaseOrMissingSchema) {
            return false;
        }
    }

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public Optional<ExecutionClaim> acquire(String taskId, String owner, ExecutionClaim.Mode mode,
            Duration leaseDuration) {
        return acquireInCurrentTransaction(taskId, owner, mode, leaseDuration);
    }

    /** Mandatory seam for a caller that needs the same transaction to include a claim write. */
    @Transactional(Transactional.TxType.MANDATORY)
    public Optional<ExecutionClaim> acquireInCurrentTransaction(String taskId, String owner,
            ExecutionClaim.Mode mode, Duration leaseDuration) {
        validateRequest(taskId, owner, mode, leaseDuration);
        if (mode == ExecutionClaim.Mode.RECOVERY) {
            throw new IllegalArgumentException("recovery claims must be created by fencing an expired claim");
        }
        setWaitBounds();
        JpaTaskExecutionOwner anchor = lockAnchor(taskId);
        Instant dbNow = databaseNow();
        requireWellFormed(anchor);
        if (isOccupied(anchor)) {
            return Optional.empty();
        }
        long nextEpoch = incrementEpoch(anchor.getOwnerEpoch());
        anchor.setOwnerEpoch(nextEpoch);
        anchor.setOwnerId(owner);
        anchor.setMode(mode.name());
        anchor.setExpiresAt(dbNow.plus(leaseDuration));
        anchor.setStarted(false);
        em.flush();
        em.refresh(anchor, LockModeType.PESSIMISTIC_WRITE);
        return Optional.of(toClaim(anchor));
    }

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public Optional<ExecutionClaim> renew(ExecutionClaim claim, Duration leaseDuration) {
        return renewInCurrentTransaction(claim, leaseDuration);
    }

    /** Mandatory seam for renewing inside a caller's transaction while retaining the same anchor ordering. */
    @Transactional(Transactional.TxType.MANDATORY)
    public Optional<ExecutionClaim> renewInCurrentTransaction(ExecutionClaim claim, Duration leaseDuration) {
        validateRequest(claim.taskId(), claim.owner(), claim.mode(), leaseDuration);
        setWaitBounds();
        JpaTaskExecutionOwner anchor = lockAnchor(claim.taskId());
        Instant dbNow = databaseNow();
        requireWellFormed(anchor);
        Instant currentExpiry = anchor.getExpiresAt();
        if (!matches(anchor, claim) || currentExpiry == null || !currentExpiry.isAfter(dbNow)) {
            return Optional.empty();
        }
        anchor.setExpiresAt(dbNow.plus(leaseDuration));
        em.flush();
        em.refresh(anchor, LockModeType.PESSIMISTIC_WRITE);
        return Optional.of(toClaim(anchor));
    }

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public boolean release(ExecutionClaim claim) {
        setWaitBounds();
        JpaTaskExecutionOwner anchor = lockAnchor(claim.taskId());
        Instant dbNow = databaseNow();
        requireWellFormed(anchor);
        if (!matches(anchor, claim)) {
            return false;
        }
        Instant expiresAt = anchor.getExpiresAt();
        if (expiresAt == null) {
            throw new IllegalStateException("malformed execution owner expiry for task " + claim.taskId());
        }
        // Expired claims remain occupied until an exact recovery fence advances the owner epoch.
        if (!expiresAt.isAfter(dbNow)) {
            return false;
        }
        clearClaim(anchor);
        em.flush();
        return true;
    }

    /**
     * Non-locking bounded scan. The returned rows are candidates only; callers must fence them with
     * {@link #fenceExpired(ExecutionClaim, String, Duration)} to recheck under the anchor lock.
     */
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public List<ExecutionClaim> expiredCandidates(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        setWaitBounds();
        Instant dbNow = databaseNow();
        TypedQuery<JpaTaskExecutionOwner> query = em.createQuery(
                "SELECT owner FROM JpaTaskExecutionOwner owner WHERE owner.ownerId IS NOT NULL "
                        + "AND owner.expiresAt <= :now ORDER BY owner.expiresAt, owner.taskId",
                JpaTaskExecutionOwner.class);
        return query.setParameter("now", dbNow).setMaxResults(limit).getResultList().stream()
                .map(owner -> {
                    requireWellFormed(owner);
                    return toClaim(owner);
                }).toList();
    }

    /**
     * Fences only the exact expired candidate. A stale scan cannot replace a claim that was renewed while it waited
     * for the task anchor.
     */
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public Optional<ExecutionClaim> fenceExpired(ExecutionClaim candidate, String recoveryOwner,
            Duration recoveryDuration) {
        validateRequest(candidate.taskId(), recoveryOwner, ExecutionClaim.Mode.RECOVERY, recoveryDuration);
        setWaitBounds();
        JpaTaskExecutionOwner anchor = lockAnchor(candidate.taskId());
        Instant dbNow = databaseNow();
        requireWellFormed(anchor);
        Instant expiresAt = anchor.getExpiresAt();
        if (!matches(anchor, candidate) || expiresAt == null || expiresAt.isAfter(dbNow)) {
            return Optional.empty();
        }
        return Optional.of(installRecovery(anchor, recoveryOwner, recoveryDuration, dbNow));
    }

    /**
     * Explicit exact revocation of a locally known failed owner: the exact token is replaced with a higher
     * RECOVERY epoch regardless of expiry. This is deliberately separate from {@link #fenceExpired} so a stale
     * scan token can never revoke a renewed owner, while a confirmed failure can be fenced before expiry.
     */
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public Optional<ExecutionClaim> fenceExact(ExecutionClaim claim, String recoveryOwner,
            Duration recoveryDuration) {
        validateRequest(claim.taskId(), recoveryOwner, ExecutionClaim.Mode.RECOVERY, recoveryDuration);
        setWaitBounds();
        JpaTaskExecutionOwner anchor = lockAnchor(claim.taskId());
        Instant dbNow = databaseNow();
        requireWellFormed(anchor);
        if (!matches(anchor, claim)) {
            return Optional.empty();
        }
        return Optional.of(installRecovery(anchor, recoveryOwner, recoveryDuration, dbNow));
    }

    /**
     * Persists the execution-start transition under the anchor: {@code started = true} only for the exact,
     * unexpired token, exactly once. The anchor row itself carries the recovery token and deadline, so a dead
     * process can never strand a permanent attempt marker.
     */
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public boolean start(ExecutionClaim claim) {
        setWaitBounds();
        JpaTaskExecutionOwner anchor = lockAnchor(claim.taskId());
        Instant dbNow = databaseNow();
        requireWellFormed(anchor);
        Instant expiresAt = anchor.getExpiresAt();
        if (!matches(anchor, claim) || expiresAt == null || !expiresAt.isAfter(dbNow) || anchor.isStarted()) {
            return false;
        }
        anchor.setStarted(true);
        em.flush();
        return true;
    }

    private ExecutionClaim installRecovery(JpaTaskExecutionOwner anchor, String recoveryOwner,
            Duration recoveryDuration, Instant dbNow) {
        anchor.setOwnerEpoch(incrementEpoch(anchor.getOwnerEpoch()));
        anchor.setOwnerId(recoveryOwner);
        anchor.setMode(ExecutionClaim.Mode.RECOVERY.name());
        anchor.setExpiresAt(dbNow.plus(recoveryDuration));
        anchor.setStarted(false);
        em.flush();
        em.refresh(anchor, LockModeType.PESSIMISTIC_WRITE);
        return toClaim(anchor);
    }

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public Optional<ExecutionClaim> current(String taskId) {
        JpaTaskExecutionOwner anchor = em.find(JpaTaskExecutionOwner.class, taskId);
        if (anchor == null) {
            return Optional.empty();
        }
        requireWellFormed(anchor);
        return isOccupied(anchor) ? Optional.of(toClaim(anchor)) : Optional.empty();
    }

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public boolean validate(ExecutionClaim claim) {
        return lockAndValidateInCurrentTransaction(claim);
    }

    /**
     * Locks the durable anchor and validates the exact, unexpired token in the caller's transaction.
     * Callers must do this before loading or locking the Task (or any related configuration row).
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public boolean lockAndValidateInCurrentTransaction(ExecutionClaim claim) {
        setWaitBounds();
        JpaTaskExecutionOwner anchor = lockAnchor(claim.taskId());
        Instant dbNow = databaseNow();
        requireWellFormed(anchor);
        Instant expiresAt = anchor.getExpiresAt();
        return matches(anchor, claim) && expiresAt != null && expiresAt.isAfter(dbNow);
    }

    /** Locks (and creates if needed) the anchor before an unclaimed Task write. */
    @Transactional(Transactional.TxType.MANDATORY)
    public void lockAndRequireUnclaimedInCurrentTransaction(String taskId) {
        if (isOccupied(lockForUnclaimedWrite(taskId))) {
            throw new ExecutionClaimConflictException(taskId);
        }
    }

    /** Artifact-only input can share an ORDINARY anchor. Expired LIVE owners still exclude this write. */
    @Transactional(Transactional.TxType.MANDATORY)
    public void lockAndExcludeLiveInCurrentTransaction(String taskId) {
        if (ExecutionClaim.Mode.LIVE.name().equals(lockForUnclaimedWrite(taskId).getMode())) {
            throw new ExecutionClaimConflictException(taskId);
        }
    }

    private JpaTaskExecutionOwner lockForUnclaimedWrite(String taskId) {
        setWaitBounds();
        JpaTaskExecutionOwner anchor = lockAnchor(taskId);
        try {
            requireWellFormed(anchor);
        } catch (MalformedExecutionOwnerException failure) {
            throw new TaskMutationNotCommittedException(taskId, "Stored execution owner could not be read", failure);
        }
        return anchor;
    }

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public boolean hasActiveClaim(String taskId) {
        setWaitBounds();
        JpaTaskExecutionOwner anchor = em.find(JpaTaskExecutionOwner.class, taskId);
        if (anchor == null) {
            return false;
        }
        requireWellFormed(anchor);
        if (!isOccupied(anchor)) {
            return false;
        }
        Instant expiresAt = anchor.getExpiresAt();
        return expiresAt != null && expiresAt.isAfter(databaseNow());
    }

    private JpaTaskExecutionOwner lockAnchor(String taskId) {
        em.createNativeQuery(INSERT_ANCHOR).setParameter("taskId", taskId).executeUpdate();
        TypedQuery<JpaTaskExecutionOwner> query = em.createQuery(
                "SELECT owner FROM JpaTaskExecutionOwner owner WHERE owner.taskId = :taskId",
                JpaTaskExecutionOwner.class);
        JpaTaskExecutionOwner anchor = query.setParameter("taskId", taskId)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getSingleResult();
        // Refresh forces a fresh locked read if a caller already had this entity in its persistence context.
        em.refresh(anchor, LockModeType.PESSIMISTIC_WRITE);
        return anchor;
    }

    private Instant databaseNow() {
        Object result = em.createNativeQuery("SELECT floor(extract(epoch FROM clock_timestamp()) * 1000000)::bigint")
                .getSingleResult();
        long epochMicros = ((Number) result).longValue();
        return Instant.ofEpochSecond(Math.floorDiv(epochMicros, MICROS_PER_SECOND),
                Math.floorMod(epochMicros, MICROS_PER_SECOND) * 1_000L);
    }

    private void setWaitBounds() {
        em.createNativeQuery("SELECT set_config('lock_timeout', '5s', true)").getSingleResult();
        em.createNativeQuery("SELECT set_config('statement_timeout', '10s', true)").getSingleResult();
    }

    private static void validateRequest(String taskId, String owner, ExecutionClaim.Mode mode,
            Duration leaseDuration) {
        if (taskId == null || taskId.isBlank() || taskId.length() > 255) {
            throw new IllegalArgumentException("taskId must contain 1 to 255 characters");
        }
        if (owner == null || owner.isBlank() || owner.length() > 255) {
            throw new IllegalArgumentException("owner must contain 1 to 255 characters");
        }
        if (mode == null) {
            throw new IllegalArgumentException("mode must not be null");
        }
        if (leaseDuration == null || leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("leaseDuration must be positive");
        }
    }

    private static long incrementEpoch(long current) {
        try {
            return Math.addExact(current, 1);
        } catch (ArithmeticException exhausted) {
            throw new IllegalStateException("execution owner epoch is exhausted", exhausted);
        }
    }

    private static boolean isOccupied(JpaTaskExecutionOwner anchor) {
        return anchor.getOwnerId() != null;
    }

    private static void requireWellFormed(JpaTaskExecutionOwner anchor) {
        boolean idle = anchor.getOwnerId() == null && anchor.getMode() == null && anchor.getExpiresAt() == null
                && !anchor.isStarted() && anchor.getOwnerEpoch() >= 0;
        boolean claimed = anchor.getOwnerId() != null && !anchor.getOwnerId().isBlank()
                && anchor.getMode() != null && anchor.getExpiresAt() != null && anchor.getOwnerEpoch() > 0;
        if (!idle && !claimed) {
            throw new MalformedExecutionOwnerException("malformed execution owner row for task " + anchor.getTaskId());
        }
        if (claimed) {
            try {
                ExecutionClaim.Mode.valueOf(anchor.getMode());
            } catch (IllegalArgumentException invalidMode) {
                throw new MalformedExecutionOwnerException("invalid execution owner mode for task " + anchor.getTaskId(),
                        invalidMode);
            }
        }
    }

    static final class MalformedExecutionOwnerException extends IllegalStateException {
        MalformedExecutionOwnerException(String message) {
            super(message);
        }

        MalformedExecutionOwnerException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static boolean matches(JpaTaskExecutionOwner anchor, ExecutionClaim claim) {
        String ownerId = anchor.getOwnerId();
        String mode = anchor.getMode();
        Instant expiresAt = anchor.getExpiresAt();
        return ownerId != null
                && mode != null
                && expiresAt != null
                && anchor.getOwnerEpoch() == claim.epoch()
                && ownerId.equals(claim.owner())
                && mode.equals(claim.mode().name())
                && expiresAt.equals(claim.expiresAt());
    }

    private static ExecutionClaim toClaim(JpaTaskExecutionOwner anchor) {
        requireWellFormed(anchor);
        String owner = Objects.requireNonNull(anchor.getOwnerId());
        String mode = Objects.requireNonNull(anchor.getMode());
        Instant expiresAt = Objects.requireNonNull(anchor.getExpiresAt());
        return new ExecutionClaim(anchor.getTaskId(), owner, ExecutionClaim.Mode.valueOf(mode),
                anchor.getOwnerEpoch(), expiresAt);
    }

    private static void clearClaim(JpaTaskExecutionOwner anchor) {
        anchor.setOwnerId(null);
        anchor.setMode(null);
        anchor.setExpiresAt(null);
        anchor.setStarted(false);
    }
}
