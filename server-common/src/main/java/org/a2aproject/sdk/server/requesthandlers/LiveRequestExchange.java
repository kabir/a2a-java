package org.a2aproject.sdk.server.requesthandlers;

import java.util.concurrent.Flow;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.UnsupportedOperationError;

/** A request-local live exchange whose observation and executor have independent lifetimes. */
public interface LiveRequestExchange extends AutoCloseable {

    /** Tries one raw opener. A definitive rejection leaves this exchange available for a corrected opener. */
    LiveOpenResult open(LiveOpenParams opener) throws A2AError;

    /** Submits input after this exchange has been attached to a task. */
    LiveAcceptanceResult submitInput(SendInputParams input) throws A2AError;

    /** Submits input after authorizing the short call with its own authenticated context. */
    default LiveAcceptanceResult submitInput(SendInputParams input, ServerCallContext shortCallContext)
            throws A2AError {
        throw new UnsupportedOperationError();
    }

    /** Returns the one task observation established by a successful opener. */
    Flow.Publisher<StreamingEventKind> observation();

    /** Whether a valid opener has established the exchange's task identity and observation baseline. */
    boolean isBound();

    /** Detaches this exchange's observation without shutting down its executor. */
    @Override
    void close();
}
