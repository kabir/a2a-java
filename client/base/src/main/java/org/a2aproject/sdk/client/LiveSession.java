package org.a2aproject.sdk.client;

import java.util.concurrent.CompletionStage;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.SendInputParams;
import org.jspecify.annotations.Nullable;

/** One task-bound live exchange, with independent readiness, observation and input outcomes. */
public interface LiveSession extends AutoCloseable {
    TaskObservation observation();

    /** Opening input, or {@code null} when this session was opened by subscription. */
    @Nullable InputHandle openingInput();

    /** Completes when the transport is ready and a task identity is available for input routing. */
    CompletionStage<Void> ready();

    /** Admits one input. Capacity, version, reuse and identity failures complete locally as NOT_SENT. */
    InputHandle sendInput(SendInputParams params, @Nullable ClientCallContext context);

    /**
     * Stops input admission, drains admitted writes, and half-closes only the uplink. If the client's
     * notification limit is exhausted, returns a failed stage without closing input admission; retry is allowed.
     */
    CompletionStage<Void> halfCloseInput();

    /** Idempotently cancels this exchange and its owned observation/input resources. */
    @Override
    void close();
}
