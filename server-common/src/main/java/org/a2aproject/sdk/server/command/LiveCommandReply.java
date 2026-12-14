package org.a2aproject.sdk.server.command;

import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

/**
 * The owner node's reply to one {@link LiveCommand}. The only success reply is
 * {@link Status#COMMITTED}: the committed result with the exact command, claim owner and epoch.
 * A {@link Status#REJECTED} reply is a definitive refusal with no side effect; a
 * {@link Status#UNKNOWN} reply preserves uncertainty (for example loss after dispatch) and must
 * never be treated as a rollback or a non-commit.
 */
public record LiveCommandReply(String commandId, String claimOwner, long claimEpoch, Status status,
        RejectionReason rejection, @Nullable Task committedTask, LiveInput.@Nullable BatchRange batchRange,
        @Nullable String message) {

    public LiveCommandReply {
        Assert.checkNotNullParam("commandId", commandId);
        Assert.checkNotNullParam("claimOwner", claimOwner);
        Assert.checkNotNullParam("status", status);
        Assert.checkNotNullParam("rejection", rejection);
        if (status == Status.COMMITTED) {
            Assert.checkNotNullParam("committedTask", committedTask);
            Assert.checkNotNullParam("batchRange", batchRange);
            if (rejection != RejectionReason.NONE) {
                throw new IllegalArgumentException("a committed reply carries no rejection reason");
            }
        } else {
            if (committedTask != null || batchRange != null) {
                throw new IllegalArgumentException("a rejected or unknown reply carries no committed result");
            }
            if (status == Status.REJECTED && rejection == RejectionReason.NONE) {
                throw new IllegalArgumentException("a rejected reply requires a rejection reason");
            }
        }
    }

    /** The committed success reply tied to the exact command and epoch. */
    public static LiveCommandReply committed(LiveCommand command, Task committedTask,
            LiveInput.BatchRange batchRange) {
        return new LiveCommandReply(command.commandId(), command.claimOwner(), command.claimEpoch(),
                Status.COMMITTED, RejectionReason.NONE, committedTask, batchRange, null);
    }

    /** A definitive refusal with no side effect. */
    public static LiveCommandReply rejected(LiveCommand command, RejectionReason reason,
            @Nullable String message) {
        return new LiveCommandReply(command.commandId(), command.claimOwner(), command.claimEpoch(),
                Status.REJECTED, reason, null, null, message);
    }

    /** An uncertain outcome: the commit status of the command is not known. */
    public static LiveCommandReply unknown(LiveCommand command, @Nullable String message) {
        return new LiveCommandReply(command.commandId(), command.claimOwner(), command.claimEpoch(),
                Status.UNKNOWN, RejectionReason.NONE, null, null, message);
    }

    /** Whether this reply is tied to the exact command identity the ingress dispatched. */
    public boolean matchesCommand(LiveCommand command) {
        return commandId.equals(command.commandId()) && claimOwner.equals(command.claimOwner())
                && claimEpoch == command.claimEpoch();
    }

    public enum Status {
        COMMITTED,
        REJECTED,
        UNKNOWN
    }

    public enum RejectionReason {
        NONE,
        /** The command's expiry passed the admission threshold before it could be executed. */
        EXPIRED,
        /** Clock synchronization health is unavailable, so admission fails closed. */
        CLOCK_UNSYNCHRONIZED,
        /** The same sender reused a command ID with a different payload. */
        DUPLICATE_COMMAND_ID,
        /** The command cache or the receive lane is full. */
        CAPACITY,
        /** The intended owner or epoch does not match the local live owner. */
        STALE_OWNER,
        /** The forwarded subject is not authorized for the task under the same policy. */
        TASK_NOT_FOUND,
        INVALID_PARAMS,
        UNSUPPORTED,
        INTERNAL
    }
}
