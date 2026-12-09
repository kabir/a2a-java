package org.a2aproject.sdk.client.transport.spi;

import org.jspecify.annotations.Nullable;

/** Final transport-side classification for one input; evidence is supplied only when the binding observed it. */
public record TransportInputResult(Kind kind, Evidence evidence, @Nullable String taskId,
        @Nullable String protocolReference, boolean afterDispatch, boolean replayed, @Nullable Throwable cause) {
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

    public TransportInputResult {
        if (kind == null || evidence == null) {
            throw new IllegalArgumentException("kind and evidence must not be null");
        }
        if ((kind == Kind.COMMITTED && evidence != Evidence.EXACT_MESSAGE_UPDATE
                && evidence != Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT)
                || (kind == Kind.REJECTED && evidence != Evidence.EXACT_REQUEST_REJECTION)
                || (kind == Kind.NOT_SENT && evidence != Evidence.PRE_DISPATCH)) {
            throw new IllegalArgumentException("Input classification requires matching evidence");
        }
        if ((kind == Kind.COMMITTED || kind == Kind.REJECTED) && !afterDispatch) {
            throw new IllegalArgumentException("Definitive input evidence must follow dispatch");
        }
    }

    public static TransportInputResult notSent(@Nullable String taskId, @Nullable Throwable cause) {
        return new TransportInputResult(Kind.NOT_SENT, Evidence.PRE_DISPATCH, taskId, null, false, false, cause);
    }

    public static TransportInputResult rejected(String taskId, String reference, Throwable cause) {
        return new TransportInputResult(Kind.REJECTED, Evidence.EXACT_REQUEST_REJECTION, taskId, reference,
                true, false, cause);
    }

    public static TransportInputResult committed(String taskId, String reference, Evidence evidence) {
        return new TransportInputResult(Kind.COMMITTED, evidence, taskId, reference, true, false, null);
    }

    public static TransportInputResult indeterminate(@Nullable String taskId, @Nullable String reference,
            @Nullable Throwable cause) {
        return new TransportInputResult(Kind.INDETERMINATE, Evidence.NONE, taskId, reference,
                false, false, cause);
    }
}
