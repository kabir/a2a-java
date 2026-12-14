package org.a2aproject.sdk.extras.taskstore.database.jpa;

import java.util.concurrent.atomic.AtomicReference;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import org.a2aproject.sdk.server.tasks.CombinedInputEnrollment;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.PushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.SharedTransactionConfigStore;
import org.a2aproject.sdk.server.tasks.TaskCommitSlot;
import org.a2aproject.sdk.server.tasks.TaskCommitSlotCallback;
import org.a2aproject.sdk.server.tasks.TaskMutation;
import org.a2aproject.sdk.server.tasks.TaskMutationNotCommittedException;
import org.a2aproject.sdk.server.tasks.TaskMutationOutcomeUnknownException;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

/**
 * The supported combined-input profile: {@link JpaDatabaseTaskStore} paired with a
 * {@code JpaDatabasePushNotificationConfigStore} in the same {@code a2a-java} persistence unit, so the
 * live owner fence, the staged configuration write and the joined task mutation commit or roll back
 * together in one caller-owned transaction.
 *
 * <p>Combined input stays within the optional profile. It requires the execution-owner cohort (the
 * live-cohort property) and is refused for configuration stores that do not share this persistence
 * unit and transaction, which keeps the independent-store refusal in force.</p>
 */
@ApplicationScoped
public class JpaCombinedInputEnrollment implements CombinedInputEnrollment {

    private static final String PERSISTENCE_UNIT = "a2a-java";

    @Inject
    JpaDatabaseTaskStore tasks;

    @Inject
    JpaCombinedInputTransactions transactions;

    @Override
    public boolean supportsCombinedInput(PushNotificationConfigStore configStore) {
        return configStore instanceof SharedTransactionConfigStore shared
                && PERSISTENCE_UNIT.equals(shared.persistenceUnitName())
                && tasks.executionOwnerGuardsEnabled();
    }

    @Override
    public CommittedMutation enrollAndCommit(PushNotificationConfigStore configStore, String taskId,
            ExecutionClaim liveClaim, TaskPushNotificationConfig config, @Nullable String protocolVersion,
            TaskMutation mutation, TaskCommitSlotCallback slotCallback) {
        Assert.checkNotNullParam("configStore", configStore);
        String checkedTaskId = Assert.checkNotNullParam("taskId", taskId);
        Assert.checkNotNullParam("liveClaim", liveClaim);
        Assert.checkNotNullParam("mutation", mutation);
        Assert.checkNotNullParam("slotCallback", slotCallback);
        if (!supportsCombinedInput(configStore)) {
            // The two stores do not share a transaction: combined input cannot promise all-or-nothing.
            throw new UnsupportedOperationError();
        }
        if (liveClaim.mode() != ExecutionClaim.Mode.LIVE || !checkedTaskId.equals(liveClaim.taskId())) {
            throw new IllegalArgumentException("combined live input requires the exact LIVE execution claim");
        }
        TaskPushNotificationConfig request = config.taskId() == null
                ? TaskPushNotificationConfig.builder(config).taskId(checkedTaskId).build()
                : config;
        AtomicReference<TaskCommitSlot.@Nullable Reservation> reservation = new AtomicReference<>();
        try {
            CommittedMutation committed = transactions.enrollAndCommit(
                    (SharedTransactionConfigStore) configStore, checkedTaskId, liveClaim, request,
                    protocolVersion, mutation, slotCallback, reservation);
            // The caller-owned transaction has committed: the proposed state becomes confirmed
            // acceptance and the reserved publication slot becomes publishable.
            TaskCommitSlot.Reservation reserved = reservation.get();
            if (reserved != null) {
                reserved.markCommitted();
            }
            return committed;
        } catch (TaskMutationNotCommittedException | A2AError | TaskMutationOutcomeUnknownException failure) {
            cancel(reservation);
            throw failure;
        } catch (RuntimeException failure) {
            // The proxy exit does not establish whether the caller-owned transaction committed: an
            // uncertain outcome keeps the durable state and never claims rollback.
            cancel(reservation);
            throw new TaskMutationOutcomeUnknownException(checkedTaskId,
                    "Combined task input storage outcome is unknown", failure);
        } catch (Error failure) {
            cancel(reservation);
            throw failure;
        }
    }

    private static void cancel(AtomicReference<TaskCommitSlot.@Nullable Reservation> reservation) {
        TaskCommitSlot.Reservation reserved = reservation.get();
        if (reserved != null) {
            reserved.cancel();
        }
    }
}
