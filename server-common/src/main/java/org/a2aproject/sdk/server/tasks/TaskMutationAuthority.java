package org.a2aproject.sdk.server.tasks;

import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.TaskGenerationMismatchError;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

/**
 * The intended runtime entry point for authoritative task mutations.
 *
 * <p>This foundation is additive. Existing handlers are not wired through this authority until
 * the later Phase 3 orchestration task.</p>
 */
public final class TaskMutationAuthority {

    private final AtomicTaskStore store;

    public TaskMutationAuthority(AtomicTaskStore store) {
        this.store = Assert.checkNotNullParam("store", store);
    }

    @Nullable
    public TaskSnapshot readSnapshot(String taskId) {
        return store.readSnapshot(taskId);
    }

    public CommittedMutation mutate(String taskId, TaskMutation mutation) {
        try {
            return store.mutate(taskId, plannerErrors(mutation));
        } catch (PlannerRejection rejection) {
            throw rejection.protocolError;
        } catch (TaskMutationNotCommittedException failure) {
            rethrowPlannerError(failure);
            throw failure;
        }
    }

    public CommittedMutation mutate(String taskId, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback) {
        try {
            return store.mutate(taskId, plannerErrors(mutation), slotCallback);
        } catch (PlannerRejection rejection) {
            throw rejection.protocolError;
        } catch (TaskMutationNotCommittedException failure) {
            rethrowPlannerError(failure);
            throw failure;
        }
    }

    public CommittedMutation mutateWithExecutionClaim(String taskId, ExecutionClaim claim, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback) {
        if (!(store instanceof ExecutionClaimAuthority claimAuthority)) {
            throw new TaskMutationNotCommittedException(taskId,
                    "task store does not support fenced execution claims");
        }
        try {
            return claimAuthority.mutateWithExecutionClaim(taskId, claim, plannerErrors(mutation), slotCallback);
        } catch (PlannerRejection rejection) {
            throw rejection.protocolError;
        } catch (TaskMutationNotCommittedException failure) {
            rethrowPlannerError(failure);
            throw failure;
        }
    }

    public CommittedMutation mutateWithoutExecutionClaim(String taskId, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback) {
        if (!(store instanceof ExecutionClaimAuthority claimAuthority)) {
            return mutate(taskId, mutation, slotCallback);
        }
        try {
            return claimAuthority.mutateWithoutExecutionClaim(taskId, plannerErrors(mutation), slotCallback);
        } catch (PlannerRejection rejection) {
            throw rejection.protocolError;
        } catch (TaskMutationNotCommittedException failure) {
            rethrowPlannerError(failure);
            throw failure;
        }
    }

    /** Mutates with trusted local executor-proposal provenance retained by stores and terminal observers. */
    public CommittedMutation mutateTaskProposal(String taskId, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback) {
        return mutateTaskProposal(taskId, mutation, slotCallback, null);
    }

    public CommittedMutation mutateTaskProposal(String taskId, TaskMutation mutation,
            TaskCommitSlotCallback slotCallback, @Nullable ExecutionClaim claim) {
        TaskMutation proposal = new TaskMutation() {
            @Override
            public MutationPlan plan(@Nullable TaskSnapshot current) {
                return mutation.plan(current);
            }

            @Override
            public boolean isTaskProposal() {
                return true;
            }
        };
        if (claim == null) {
            return mutate(taskId, proposal, slotCallback);
        }
        if (!(store instanceof ExecutionClaimAuthority claimAuthority)) {
            throw new TaskMutationNotCommittedException(taskId,
                    "task store does not support fenced execution claims");
        }
        return mutateWithExecutionClaim(taskId, claim, proposal, slotCallback);
    }

    private static TaskMutation plannerErrors(TaskMutation mutation) {
        return new TaskMutation() {
            @Override
            public org.a2aproject.sdk.server.tasks.MutationPlan plan(@Nullable TaskSnapshot current) {
                try {
                    return mutation.plan(current);
                } catch (TaskGenerationMismatchError | InvalidParamsError | TaskNotFoundError failure) {
                    throw new PlannerRejection(failure);
                }
            }

            @Override
            public boolean isTaskProposal() {
                return mutation.isTaskProposal();
            }
        };
    }

    private static void rethrowPlannerError(TaskMutationNotCommittedException failure) {
        Throwable cause = failure.getCause();
        while (cause != null && cause != failure) {
            if (cause instanceof PlannerRejection rejection) {
                throw rejection.protocolError;
            }
            cause = cause.getCause();
        }
    }

    private static final class PlannerRejection extends RuntimeException {

        private final A2AError protocolError;

        private PlannerRejection(A2AError protocolError) {
            super(protocolError);
            this.protocolError = protocolError;
        }
    }
}
