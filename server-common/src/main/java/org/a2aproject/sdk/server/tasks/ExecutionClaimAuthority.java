package org.a2aproject.sdk.server.tasks;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.jspecify.annotations.Nullable;

/** Additive authority for mutually exclusive ordinary and live execution claims. */
public interface ExecutionClaimAuthority {
    /** Implementations remain legacy-only unless they explicitly opt into this cohort. */
    default boolean liveCohortEnabled() {
        return false;
    }

    /**
     * Whether ordinary artifact-only input uses {@link #mutateWithoutExecutionClaim} to exclude LIVE owners.
     * Stores can enable this write guard independently of live admission.
     */
    default boolean artifactOnlyClaimArbitrationEnabled() {
        return liveCohortEnabled();
    }

    /**
     * Whether the process-local expired-owner scanner manages this authority's already-recorded eligible
     * expired owners. This is deliberately independent of {@link #liveCohortEnabled()}: a store can enable
     * recovery of already-recorded expired owners while durable live admission stays disabled. Expiry is
     * evaluated by the authority itself against its own time source under its own anchor, so this cohort
     * requires no separate synchronized-clock health signal and must not fabricate one from system time.
     */
    default boolean expiredOwnerRecoveryEnabled() {
        return liveCohortEnabled();
    }

    Optional<ExecutionClaim> acquireExecutionClaim(String taskId, String owner, ExecutionClaim.Mode mode,
            Duration leaseDuration);

    default Optional<ExecutionClaim> acquireExecutionClaim(String taskId, String owner, ExecutionClaim.Mode mode,
            Duration leaseDuration, @Nullable MainEventBusProcessor publicationTarget,
            @Nullable Object liveRevocationIdentity,
            @Nullable Supplier<Runnable> liveRevoker) {
        return acquireExecutionClaim(taskId, owner, mode, leaseDuration);
    }

    Optional<ExecutionClaim> renewExecutionClaim(ExecutionClaim claim, Duration leaseDuration);

    boolean compareAndReleaseExecutionClaim(ExecutionClaim claim);

    Optional<ExecutionClaim> fenceExecutionClaim(ExecutionClaim claim, String recoveryOwner,
            Duration recoveryDuration);

    /**
     * Fences only the exact expired candidate: the deadline is rechecked under the authority's anchor, so a
     * candidate that was renewed or replaced while the scan waited is never revoked. This is the only fence
     * the expired-owner scanner uses; {@link #fenceExecutionClaim} remains explicit exact revocation of a
     * locally known failed owner. The default delegates to {@link #fenceExecutionClaim} for authorities whose
     * exact fence already rechecks the current incarnation.
     */
    default Optional<ExecutionClaim> fenceExpiredExecutionClaim(ExecutionClaim candidate, String recoveryOwner,
            Duration recoveryDuration) {
        return fenceExecutionClaim(candidate, recoveryOwner, recoveryDuration);
    }

    boolean validateExecutionClaim(ExecutionClaim claim);

    boolean hasActiveExecutionClaim(String taskId);

    List<ExecutionClaim> expiredExecutionClaims(int limit);

    CommittedMutation mutateWithExecutionClaim(String taskId, ExecutionClaim claim, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback);

    CommittedMutation mutateWithoutExecutionClaim(String taskId, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback);

    @Nullable ExecutionClaim currentExecutionClaim(String taskId);

    @Nullable TaskSnapshot readWithExecutionClaim(String taskId, ExecutionClaim claim);

    default <T> Optional<T> underExecutionClaim(ExecutionClaim claim, Supplier<T> action) {
        return validateExecutionClaim(claim) ? Optional.ofNullable(action.get()) : Optional.empty();
    }

    /**
     * Dedicated locked authority operation for the short mailbox state transfer after a confirmed input commit.
     * It reacquires the authority and rechecks the exact owner before the transfer; the transition must perform no
     * nested database write, executor invocation or user completion. Any resulting recovery fence happens outside
     * this operation.
     */
    default <T> Optional<T> transferLiveMailbox(ExecutionClaim claim, Supplier<T> transition) {
        return underExecutionClaim(claim, transition);
    }

    default boolean startExecutionClaim(ExecutionClaim claim) {
        return false;
    }

    default boolean startExecutionClaim(ExecutionClaim claim, Supplier<Boolean> transition) {
        return validateExecutionClaim(claim) && transition.get();
    }

    default void finishExecutionRecovery(ExecutionClaim claim, boolean failedClosed) {
    }

    default boolean beginExecutionRecovery(ExecutionClaim claim) {
        return false;
    }

    /** Completes the settlement boundary for the exact write that installed an unknown-outcome claim. */
    default @Nullable ExecutionClaim settleUnknownExecutionClaim(ExecutionClaim failedClaim) {
        ExecutionClaim current = currentExecutionClaim(failedClaim.taskId());
        return current != null && current.mode() == ExecutionClaim.Mode.RECOVERY
                && (current.epoch() > failedClaim.epoch() || failedClaim.mode() == ExecutionClaim.Mode.RECOVERY)
                        ? current : null;
    }

    @Nullable default MainEventBusProcessor recoveryPublicationTarget(ExecutionClaim claim) {
        return null;
    }
}
