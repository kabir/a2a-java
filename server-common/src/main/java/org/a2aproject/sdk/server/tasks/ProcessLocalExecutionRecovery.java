package org.a2aproject.sdk.server.tasks;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Bounded process-local fail-closed recovery for expired or uncertain execution claims. */
public final class ProcessLocalExecutionRecovery implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProcessLocalExecutionRecovery.class);
    private static final int CLAIM_SCAN_LIMIT = 32;
    private static final Duration RECOVERY_LEASE = Duration.ofSeconds(30);
    private final ExecutionClaimAuthority authority;
    private final MainEventBusProcessor processor;
    private final ScheduledExecutorService scanner;

    public ProcessLocalExecutionRecovery(ExecutionClaimAuthority authority, MainEventBusProcessor processor) {
        this.authority = Objects.requireNonNull(authority, "authority");
        this.processor = Objects.requireNonNull(processor, "processor");
        this.scanner = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "a2a-execution-claim-recovery");
            thread.setDaemon(true);
            return thread;
        });
        scanner.scheduleWithFixedDelay(this::scanExpiredClaims, 1, 1, TimeUnit.SECONDS);
    }

    /** Stable recovery dispatch for the existing unknown-outcome trigger. */
    public static void recover(ExecutionClaimAuthority authority, ExecutionClaim obsoleteClaim) {
        recoverExactClaim(authority, null, obsoleteClaim);
    }

    /** Hands an uncertain claimed write to the exact recovery claim installed by the store fence. */
    public static void recoverAfterUnknownOutcome(ExecutionClaimAuthority authority, ExecutionClaim claim) {
        ExecutionClaim settled = authority.settleUnknownExecutionClaim(claim);
        if (settled != null) {
            recoverExactClaim(authority, null, settled);
        }
    }

    public void recover(ExecutionClaim obsoleteClaim) {
        recoverExactClaim(authority, processor, obsoleteClaim);
    }

    private static void recoverClaim(ExecutionClaimAuthority authority,
            @Nullable MainEventBusProcessor fallbackProcessor, ExecutionClaim obsoleteClaim, boolean expiredOnly) {
        try {
            ExecutionClaim recovery = obsoleteClaim.mode() == ExecutionClaim.Mode.RECOVERY
                    && authority.validateExecutionClaim(obsoleteClaim)
                            ? obsoleteClaim
                            : expiredOnly
                                    ? authority.fenceExpiredExecutionClaim(obsoleteClaim,
                                            "recovery-" + UUID.randomUUID(), RECOVERY_LEASE).orElse(null)
                                    : authority.fenceExecutionClaim(obsoleteClaim, "recovery-" + UUID.randomUUID(),
                                            RECOVERY_LEASE).orElse(null);
            if (recovery != null && authority.beginExecutionRecovery(recovery)) {
                recoverUnderClaim(authority, fallbackProcessor, recovery);
            }
        } catch (RuntimeException unavailable) {
            // Retain the current claim for a later bounded scan; never let one storage failure
            // cancel the scheduled recovery task or escape an unknown-outcome callback.
        }
    }

    /** Exact revocation of a locally known failed owner; used by the unknown-outcome and failure triggers. */
    private static void recoverExactClaim(ExecutionClaimAuthority authority,
            @Nullable MainEventBusProcessor fallbackProcessor, ExecutionClaim obsoleteClaim) {
        recoverClaim(authority, fallbackProcessor, obsoleteClaim, false);
    }

    /** Expired-only fencing of a scan candidate: a renewed or replaced owner is never revoked by a stale scan. */
    private static void recoverExpiredClaim(ExecutionClaimAuthority authority,
            @Nullable MainEventBusProcessor fallbackProcessor, ExecutionClaim candidate) {
        recoverClaim(authority, fallbackProcessor, candidate, true);
    }

    public void scanExpiredClaims() {
        try {
            for (ExecutionClaim expired : authority.expiredExecutionClaims(CLAIM_SCAN_LIMIT)) {
                recoverExpiredClaim(authority, processor, expired);
            }
        } catch (RuntimeException unavailable) {
            // A transient authority read failure must not suppress subsequent scan executions.
        }
    }

    private static void recoverUnderClaim(ExecutionClaimAuthority authority,
            @Nullable MainEventBusProcessor fallbackProcessor, ExecutionClaim recovery) {
        try {
            TaskSnapshot snapshot = authority.readWithExecutionClaim(recovery.taskId(), recovery);
            if (snapshot == null || isTerminal(snapshot.task())) {
                finishAndRelease(authority, recovery);
                return;
            }
            TaskStatusUpdateEvent failed = TaskStatusUpdateEvent.builder()
                    .taskId(snapshot.task().id())
                    .contextId(snapshot.task().contextId())
                    .status(new TaskStatus(TaskState.TASK_STATE_FAILED))
                    .build();
            MainEventBusProcessor publicationTarget = authority.recoveryPublicationTarget(recovery);
            if (publicationTarget == null) {
                publicationTarget = fallbackProcessor;
            }
            if (publicationTarget == null) {
                throw new IllegalStateException("recovery claim has no bound publication processor");
            }
            publicationTarget.commitRecoveryAndPublish(recovery.taskId(), current -> {
                if (current == null || isTerminal(current.task())) {
                    return new MutationPlan(current == null ? snapshot.task() : current.task(),
                            java.util.List.of(), false);
                }
                return TaskMutationPlanner.planStatus(current, failed);
            }, recovery);
            // The store keeps this attempt active through commit and ordered publication.
            authority.finishExecutionRecovery(recovery, false);
            authority.compareAndReleaseExecutionClaim(recovery);
        } catch (RuntimeException | Error uncertain) {
            // Clear only the attempt marker. The RECOVERY record itself remains, even after expiry,
            // so ordinary and LIVE acquisition remain fail-closed until a later recovery fence.
            authority.finishExecutionRecovery(recovery, true);
            LOGGER.error("Execution recovery could not terminalize or publish task {}; retaining its recovery "
                    + "claim fail-closed for a bounded retry", recovery.taskId(), uncertain);
        }
    }

    private static void finishAndRelease(ExecutionClaimAuthority authority, ExecutionClaim recovery) {
        authority.finishExecutionRecovery(recovery, false);
        authority.compareAndReleaseExecutionClaim(recovery);
    }

    private static boolean isTerminal(org.a2aproject.sdk.spec.Task task) {
        return task.status() != null && (task.status().state().isFinal()
                || task.status().state() == TaskState.TASK_STATE_UNSPECIFIED);
    }

    /** Whether the scanner has been stopped by {@link #close()}; test-visible scanner lifecycle state. */
    public boolean isStopped() {
        return scanner.isShutdown();
    }

    @Override
    public void close() {
        scanner.shutdownNow();
    }
}
