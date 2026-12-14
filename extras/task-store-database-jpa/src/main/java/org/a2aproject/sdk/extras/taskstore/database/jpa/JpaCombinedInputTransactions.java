package org.a2aproject.sdk.extras.taskstore.database.jpa;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.util.concurrent.atomic.AtomicReference;

import org.a2aproject.sdk.server.events.CommittedTaskBatch;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.SharedTransactionConfigStore;
import org.a2aproject.sdk.server.tasks.TaskCommitSlot;
import org.a2aproject.sdk.server.tasks.TaskCommitSlotCallback;
import org.a2aproject.sdk.server.tasks.TaskMutation;
import org.a2aproject.sdk.server.tasks.TaskMutationNotCommittedException;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.jspecify.annotations.Nullable;

/**
 * The caller-owned combined transaction for live enrollment, invoked only through the CDI proxy.
 *
 * <p>One REQUIRES_NEW transaction owns the whole combined write in the fixed order required by the
 * execution-owner cohort: the owner fence (anchor lock) first, then the staged configuration write,
 * then the joined Task mutation, which reserves the ordered publication slot before the commit. The
 * transaction commits when this method returns, so the returned mutation is confirmed by that commit
 * and the reservation handle is still unconfirmed for the caller to settle.</p>
 */
@ApplicationScoped
public class JpaCombinedInputTransactions {

    private static final int VISIBILITY_PAGE_SIZE = 64;

    @Inject
    JpaDatabaseTaskStore tasks;

    @Inject
    JpaTaskExecutionOwnerTransactions executionOwners;

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public CommittedMutation enrollAndCommit(SharedTransactionConfigStore configs, String taskId,
            ExecutionClaim claim, TaskPushNotificationConfig config, @Nullable String protocolVersion,
            TaskMutation mutation, TaskCommitSlotCallback slotCallback,
            AtomicReference<TaskCommitSlot.@Nullable Reservation> reservation) {
        // 1. Owner fence first: the anchor lock is held through commit and orders every later Task or
        //    configuration lock this transaction takes.
        tasks.lockExecutionClaimInTransaction(claim);
        // 2. Stage the configuration write in the same transaction and persistence unit. A store that
        //    cannot participate in this transaction is a definite rejection before the Task write.
        TaskPushNotificationConfig written;
        try {
            written = configs.setInfoInTransaction(config, protocolVersion);
        } catch (TaskMutationNotCommittedException | A2AError typed) {
            throw typed;
        } catch (RuntimeException | Error failure) {
            throw new TaskMutationNotCommittedException(taskId,
                    "Combined enrollment was rejected by the push notification configuration store", failure);
        }
        // Verified same-transaction participation: the staged write must be readable through the shared
        // persistence context before the Task mutation runs. An independent store cannot see it here.
        String configId = written.id() == null ? taskId : written.id();
        var page = configs.getInfo(
                new ListTaskPushNotificationConfigsParams(taskId, VISIBILITY_PAGE_SIZE, "", ""));
        boolean visible = false;
        for (TaskPushNotificationConfig candidate : page.configs()) {
            visible = visible || configId.equals(candidate.id());
        }
        if (!visible) {
            throw new TaskMutationNotCommittedException(taskId,
                    "Push notification config was not readable in the shared transaction after enrollment");
        }
        // 3. Joined Task mutation: proposed state plus the publication slot reservation, both inside
        //    this transaction. The reservation stays unconfirmed until the caller commits.
        return tasks.mutateInTransaction(taskId, claim, mutation, slotCallback, reservation);
    }
}
