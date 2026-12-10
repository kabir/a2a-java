package org.a2aproject.sdk.server.tasks;

/** A definitive refusal because another execution claim owns this task. */
public final class ExecutionClaimConflictException extends TaskMutationNotCommittedException {
    private static final long serialVersionUID = 1L;

    public ExecutionClaimConflictException(String taskId) {
        super(taskId, "task has an execution claim that excludes this operation");
    }
}
