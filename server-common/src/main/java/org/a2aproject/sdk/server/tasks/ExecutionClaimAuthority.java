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
