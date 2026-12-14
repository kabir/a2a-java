package org.a2aproject.sdk.server.common.quarkus.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.a2aproject.sdk.util.Assert;

/**
 * The only reply sent on the private command route. The single success shape is the committed result tied to the
 * exact command and owner epoch; every other shape is a definitive rejection or a bounded statement of uncertainty.
 * A lost or timed-out exchange never fabricates a reply: the caller keeps {@link Status#UNKNOWN} until independent
 * evidence arrives.
 */
public record LiveClusterCommandReply(String commandId, Status status, long ownerEpoch, String taskJson,
        long firstGeneration, long lastGeneration, String detail) {

    static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();

    public LiveClusterCommandReply {
        Assert.checkNotNullParam("commandId", commandId);
        Assert.checkNotNullParam("status", status);
        if (taskJson == null) {
            taskJson = "";
        }
        if (detail == null) {
            detail = "";
        }
    }

    /** Replies that can be minted without observing the task. */
    static LiveClusterCommandReply of(String commandId, Status status, String detail) {
        return new LiveClusterCommandReply(commandId, status, 0, "", 0, 0, detail == null ? "" : detail);
    }

    /** The committed result for the exact command and epoch. */
    public static LiveClusterCommandReply committed(String commandId, long ownerEpoch, String taskJson,
            long firstGeneration, long lastGeneration) {
        return new LiveClusterCommandReply(commandId, Status.COMMITTED, ownerEpoch, taskJson, firstGeneration,
                lastGeneration, "");
    }

    public String toJson() {
        return JSON.toJson(this);
    }

    /** Parses a reply body; {@code null} when it is not a well-formed reply for the expected command. */
    public static LiveClusterCommandReply fromJson(String commandId, String body) {
        try {
            LiveClusterCommandReply parsed = JSON.fromJson(Assert.checkNotNullParam("body", body),
                    LiveClusterCommandReply.class);
            return parsed != null && parsed.commandId.equals(commandId) ? parsed : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    /** Outcome kinds of one command exchange. */
    public enum Status {
        /** The owner committed the input; the reply carries the batch-final Task and batch range. */
        COMMITTED,
        /** The owner definitively rejected the command before commitment. */
        REJECTED,
        /** The command was expired at admission or at the recheck after waiting; nothing was reserved or mutated. */
        EXPIRED,
        /** A duplicate of a still in-flight command; the reply carries the original result when it completes. */
        DUPLICATE,
        /** The command ID was reused with a different payload, or the digest was invalid. */
        INVALID,
        /** Admission capacity was exhausted, the clock health was unavailable, or the target refused the command. */
        UNAVAILABLE,
        /** The exchange was lost after dispatch; commitment of the original command is unknown. */
        UNKNOWN
    }
}
