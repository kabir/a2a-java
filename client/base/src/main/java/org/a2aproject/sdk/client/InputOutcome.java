package org.a2aproject.sdk.client;

import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

/** Evidence-bounded result for one input admitted to a {@link LiveSession}. */
public record InputOutcome(Kind kind, Evidence evidence, @Nullable String taskId,
        @Nullable String protocolReference, @Nullable Throwable cause) {
    public enum Kind {
        NOT_SENT,
        REJECTED,
        COMMITTED,
        INDETERMINATE
    }

    public enum Evidence {
        NONE,
        PRE_DISPATCH,
        EXACT_MESSAGE_UPDATE,
        EXACT_REQUEST_ACKNOWLEDGEMENT,
        EXACT_REQUEST_REJECTION
    }

    public InputOutcome {
        Assert.checkNotNullParam("kind", kind);
        Assert.checkNotNullParam("evidence", evidence);
    }
}
