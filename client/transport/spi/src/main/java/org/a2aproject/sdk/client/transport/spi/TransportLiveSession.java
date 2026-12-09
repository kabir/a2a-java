package org.a2aproject.sdk.client.transport.spi;

import java.time.Duration;
import java.util.concurrent.CompletionStage;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.spec.SendInputParams;
import org.jspecify.annotations.Nullable;

/** Transport-owned live exchange. Closing it closes only resources owned by this exchange. */
public interface TransportLiveSession extends AutoCloseable {
    TransportObservation observation();

    /** Captures call-local context at public admission before a deferred input is submitted. */
    default @Nullable ClientCallContext captureCallContext(@Nullable ClientCallContext context) {
        return context;
    }

    /** The opening input, if the opener sent one. */
    @Nullable TransportInput openingInput();

    /** Submits an input on the established exchange. */
    TransportInput submitInput(SendInputParams params, SpiCallOptions options,
            @Nullable ClientCallContext context);

    /**
     * Submits an input with a client-owned decision hook that the adapter must invoke immediately before writing.
     * If the returned input rejects the permit, the adapter must not write any bytes. The remaining admission
     * deadline lets the adapter bound work before reaching that boundary. Live implementations should override
     * this additive method; its default fails closed so existing implementations remain source compatible. The
     * adapter creates the input with {@code TransportInput.create(localId, cancelAction, dispatchPermit)} and calls
     * {@link TransportInput#markDispatched()} immediately before the write; a false return forbids the write.
     */
    default TransportInput submitInput(SendInputParams params, SpiCallOptions options,
            @Nullable ClientCallContext context, Duration remainingAdmissionDeadline,
            TransportInput.DispatchPermit dispatchPermit) {
        throw new UnsupportedOperationException("Live input pre-write permit is not supported");
    }

    /**
     * Initiates submission of a client-prepared input. Use the supplied input for pre-write authorization,
     * cancellation and results. Call its {@link TransportInput#markDispatched()} once immediately before writing;
     * false forbids the write. This method must return promptly, without waiting for a write or reply.
     */
    default void submitPreparedInput(SendInputParams params, SpiCallOptions options,
            @Nullable ClientCallContext context, Duration remainingAdmissionDeadline, TransportInput input) {
        throw new UnsupportedOperationException("Prepared live input is not supported");
    }

    /**
     * Stops the uplink after previously admitted inputs have been drained. The adapter must order EOF behind
     * every write for which it has acquired a permit, including writes still in progress when this is called.
     */
    CompletionStage<Void> halfCloseInput();

    /** Half-close variant carrying context captured when the public half-close was admitted. */
    default CompletionStage<Void> halfCloseInput(@Nullable ClientCallContext context) {
        return halfCloseInput();
    }

    /** Half-close variant whose observer stage reflects the outcome selected by the public client lifecycle. */
    default CompletionStage<Void> halfCloseInput(@Nullable ClientCallContext context,
            CompletionStage<?> authoritativeOutcome) {
        return halfCloseInput(context);
    }

    /** Local idempotent closure. */
    @Override
    void close();
}
