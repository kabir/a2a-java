package org.a2aproject.sdk.server.tasks;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.Test;

/**
 * Focused scanner-discipline tests: the expired-owner scan fences only the exact expired candidate, so a
 * renewed or replaced owner is never revoked by a stale scan, and a consumed candidate is never re-consumed.
 * Each test closes the scheduled scanner before driving {@link ProcessLocalExecutionRecovery#scanExpiredClaims()}
 * manually so the verified interactions are deterministic.
 */
class ProcessLocalExecutionRecoveryTest {

    private static final Duration LEASE = Duration.ofSeconds(30);

    private static ExecutionClaim claim(String taskId, ExecutionClaim.Mode mode, long epoch, Instant expiry) {
        return new ExecutionClaim(taskId, "owner-" + epoch, mode, epoch, expiry);
    }

    private static TaskSnapshot snapshot(String taskId, TaskState state, long generation) {
        Task task = Task.builder().id(taskId).contextId("ctx-" + taskId)
                .status(new TaskStatus(state)).generation(generation).build();
        return new TaskSnapshot(task, new TaskRevision(generation));
    }

    private static ProcessLocalExecutionRecovery quiescentScanner(ExecutionClaimAuthority authority,
            MainEventBusProcessor processor) {
        ProcessLocalExecutionRecovery recovery = new ProcessLocalExecutionRecovery(authority, processor);
        recovery.close();
        return recovery;
    }

    @Test
    void scanUsesExpiredOnlyFencingAndNeverRevokesARenewedOwner() {
        ExecutionClaimAuthority authority = mock(ExecutionClaimAuthority.class);
        ExecutionClaim candidate = claim("scan-task", ExecutionClaim.Mode.ORDINARY, 1,
                Instant.now().minus(Duration.ofSeconds(1)));
        when(authority.expiredExecutionClaims(anyInt())).thenReturn(List.of(candidate));
        // The candidate was renewed while the scan waited for the anchor: expired-only fencing refuses it.
        when(authority.fenceExpiredExecutionClaim(eq(candidate), anyString(), any(Duration.class)))
                .thenReturn(Optional.empty());

        quiescentScanner(authority, mock(MainEventBusProcessor.class)).scanExpiredClaims();
        verify(authority).fenceExpiredExecutionClaim(eq(candidate), anyString(), any(Duration.class));
        verify(authority, never()).fenceExecutionClaim(any(ExecutionClaim.class), anyString(),
                any(Duration.class));
        verify(authority, never()).beginExecutionRecovery(any(ExecutionClaim.class));
        verify(authority, never()).readWithExecutionClaim(anyString(), any(ExecutionClaim.class));
    }

    @Test
    void scanTerminalTaskIsReleasedWithoutAnySyntheticUpdateAndIsNotReConsumed() {
        ExecutionClaimAuthority authority = mock(ExecutionClaimAuthority.class);
        MainEventBusProcessor processor = mock(MainEventBusProcessor.class);
        ExecutionClaim candidate = claim("terminal-task", ExecutionClaim.Mode.ORDINARY, 2,
                Instant.now().minus(Duration.ofSeconds(1)));
        ExecutionClaim recoveryClaim = claim("terminal-task", ExecutionClaim.Mode.RECOVERY, 3,
                Instant.now().plus(LEASE));
        when(authority.expiredExecutionClaims(anyInt())).thenReturn(List.of(candidate)).thenReturn(List.of());
        when(authority.fenceExpiredExecutionClaim(eq(candidate), anyString(), any(Duration.class)))
                .thenReturn(Optional.of(recoveryClaim));
        when(authority.beginExecutionRecovery(recoveryClaim)).thenReturn(true);
        when(authority.readWithExecutionClaim("terminal-task", recoveryClaim))
                .thenReturn(snapshot("terminal-task", TaskState.TASK_STATE_COMPLETED, 5));

        ProcessLocalExecutionRecovery recovery = quiescentScanner(authority, processor);
        recovery.scanExpiredClaims();
        verify(authority).finishExecutionRecovery(recoveryClaim, false);
        verify(authority).compareAndReleaseExecutionClaim(recoveryClaim);
        verify(processor, never()).commitRecoveryAndPublish(anyString(), any(TaskMutation.class),
                any(ExecutionClaim.class));

        // No repeated consumption: a second scan sees no candidate and touches nothing.
        recovery.scanExpiredClaims();
        verify(authority, times(1)).readWithExecutionClaim(anyString(), any(ExecutionClaim.class));
        verify(authority, times(1)).finishExecutionRecovery(any(ExecutionClaim.class), anyBoolean());
        verify(authority, times(1)).compareAndReleaseExecutionClaim(any(ExecutionClaim.class));
    }

    @Test
    void scanWorkingTaskTerminalizesOnceThroughTheFallbackProcessor() {
        ExecutionClaimAuthority authority = mock(ExecutionClaimAuthority.class);
        MainEventBusProcessor processor = mock(MainEventBusProcessor.class);
        ExecutionClaim candidate = claim("working-task", ExecutionClaim.Mode.ORDINARY, 4,
                Instant.now().minus(Duration.ofSeconds(1)));
        ExecutionClaim recoveryClaim = claim("working-task", ExecutionClaim.Mode.RECOVERY, 5,
                Instant.now().plus(LEASE));
        when(authority.expiredExecutionClaims(anyInt())).thenReturn(List.of(candidate));
        when(authority.fenceExpiredExecutionClaim(eq(candidate), anyString(), any(Duration.class)))
                .thenReturn(Optional.of(recoveryClaim));
        when(authority.beginExecutionRecovery(recoveryClaim)).thenReturn(true);
        when(authority.readWithExecutionClaim("working-task", recoveryClaim))
                .thenReturn(snapshot("working-task", TaskState.TASK_STATE_WORKING, 2));
        when(authority.recoveryPublicationTarget(recoveryClaim)).thenReturn(null);
        when(processor.commitRecoveryAndPublish(eq("working-task"), any(TaskMutation.class), eq(recoveryClaim)))
                .thenReturn(mock(CommittedMutation.class));

        quiescentScanner(authority, processor).scanExpiredClaims();
        verify(processor).commitRecoveryAndPublish(eq("working-task"), any(TaskMutation.class),
                eq(recoveryClaim));
        verify(authority).finishExecutionRecovery(recoveryClaim, false);
        verify(authority).compareAndReleaseExecutionClaim(recoveryClaim);
    }
}
