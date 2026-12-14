package org.a2aproject.sdk.server.tasks;

import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.jspecify.annotations.Nullable;

/**
 * Verified same-transaction enrollment for combined live input: a task store and a push notification
 * configuration store that share one persistence unit and one caller-owned transaction.
 *
 * <p>Live input that carries an inline push notification configuration can only be accepted through
 * this profile. Stores whose commits are independent refuse combined input before any configuration
 * write, task write, executor start or publication, preserving existing configuration values.</p>
 *
 * <p>The enrollment runs the live owner fence, the staged configuration write and the joined task
 * mutation in one caller-owned transaction and commits it. Publication ordering is reserved through
 * the supplied slot callback <em>before</em> that commit, and the reserved slot is confirmed (marked
 * committed) only after the commit, so the joined mutation's returned state is treated as proposed
 * until then. Failure contract:</p>
 *
 * <ul>
 *   <li>{@link TaskMutationNotCommittedException} or an {@link A2AError}: the transaction definitively
 *       did not commit; neither write is visible and the reserved slot is cancelled.</li>
 *   <li>{@link TaskMutationOutcomeUnknownException}: the commit outcome cannot be established; the
 *       reserved slot is cancelled (suppressing speculative publication) without claiming rollback.</li>
 * </ul>
 */
public interface CombinedInputEnrollment {

    /**
     * Whether this enrollment's task store shares one persistence unit and one caller-owned transaction
     * with the given configuration store. Combined input is refused for stores that return
     * {@code false}.
     */
    boolean supportsCombinedInput(PushNotificationConfigStore configStore);

    /**
     * Runs the owner fence, the staged configuration write and the joined task mutation in one
     * caller-owned transaction and commits it. The slot callback reserves publication ordering before
     * the commit; the caller confirms the slot only after this method returns normally.
     *
     * @param configStore the handler's actual configuration store, verified to share the transaction
     * @param taskId the task the input mutates (existing, or the task the opening input creates)
     * @param liveClaim the exact LIVE execution claim fenced in that transaction
     * @param config the inline push notification configuration, task ID defaulted to {@code taskId}
     * @param protocolVersion the creating request's version, possibly absent
     * @param mutation the input mutation, planned inside the transaction against the locked task
     * @param slotCallback the ordered publication reservation callback, invoked before the commit
     * @return the confirmed committed mutation
     * @throws TaskMutationNotCommittedException on a definite non-commit
     * @throws TaskMutationOutcomeUnknownException when the commit outcome cannot be established
     * @throws A2AError for a definitive protocol-level rejection
     */
    CommittedMutation enrollAndCommit(PushNotificationConfigStore configStore, String taskId,
            ExecutionClaim liveClaim, TaskPushNotificationConfig config, @Nullable String protocolVersion,
            TaskMutation mutation, TaskCommitSlotCallback slotCallback);
}
