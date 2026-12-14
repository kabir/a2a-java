package org.a2aproject.sdk.server.command;

import java.time.Instant;

import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.util.Utils;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

/**
 * One immutable internal cluster live command: an authorized existing-task input forwarded by an
 * ingress node to the task's current execution owner.
 *
 * <p>The command carries the intended owner (execution-claim owner identity and exact epoch), the
 * authorized ingress subject, the normalized task/context/tenant/version identity, the input, an
 * internal unique command ID minted by the ingress, and an immutable absolute UTC expiry minted
 * once by the ingress as {@code ingressUtcNow + remainingBudget - clockSkewBound}.</p>
 *
 * <p>It carries no raw credentials and no caller-supplied identity metadata: the authenticated
 * sender node is established out of band by the transport (mutual TLS peer), and the owner
 * re-checks task access from {@link #subject()} using the same deployment policy.</p>
 */
public record LiveCommand(String commandId, String claimOwner, long claimEpoch, String taskId, String contextId,
        @Nullable String tenant, @Nullable String requestedProtocolVersion, TransferableSubject subject,
        SendInputParams input, Instant expiresAt) {

    public LiveCommand {
        Assert.checkNotNullParam("commandId", commandId);
        Assert.checkNotNullParam("claimOwner", claimOwner);
        Assert.checkNotNullParam("taskId", taskId);
        Assert.checkNotNullParam("contextId", contextId);
        Assert.checkNotNullParam("subject", subject);
        Assert.checkNotNullParam("input", input);
        Assert.checkNotNullParam("expiresAt", expiresAt);
        if (commandId.isBlank()) {
            throw new IllegalArgumentException("commandId must not be blank");
        }
        if (claimOwner.isBlank()) {
            throw new IllegalArgumentException("claimOwner must not be blank");
        }
        if (taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        if (contextId.isBlank()) {
            throw new IllegalArgumentException("contextId must not be blank");
        }
        if (claimEpoch <= 0) {
            throw new IllegalArgumentException("claimEpoch must be positive");
        }
        Utils.validateTenant(tenant);
    }
}
