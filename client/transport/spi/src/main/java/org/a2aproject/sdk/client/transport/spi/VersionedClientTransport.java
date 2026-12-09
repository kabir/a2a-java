package org.a2aproject.sdk.client.transport.spi;

import java.util.List;
import java.util.Set;

import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.jspecify.annotations.Nullable;

/**
 * Additive companion for transports with an immutable, exact protocol selection.
 * <p>
 * <b>Migrating a custom provider or wrapper.</b> Every companion operation is a default method that throws
 * {@link UnsupportedOperationException}, so existing implementations keep compiling. Cursor observation
 * ({@code ObserveTaskParams#lastSeenGeneration}) and long-poll ({@code TaskQueryParams#currentGeneration}) are
 * carried by {@link #observe} and {@link #getTaskAsync}/{@link #getTaskDecoded}. A provider that does not override
 * them is rejected by the client with an {@code A2AClientException} whose cause is the
 * {@code UnsupportedOperationException} naming the missing operation; the established
 * {@code subscribeToTask}/{@code getTask} are never used as a fallback because they would silently drop the cursor
 * or the generation. A provider overrides only what it can honour and must reject (not ignore) a parameter it
 * cannot carry:
 * <pre>{@code
 * public final class MyTransport implements VersionedClientTransport {
 *     public TransportObservation observe(ObserveTaskParams params, SpiCallOptions options,
 *             ClientCallContext context) {
 *         if (params.lastSeenGeneration() != null && !supportsCursor) {
 *             throw new UnsupportedOperationException("Cursor observation is not supported");
 *         }
 *         return openStream(params, options, context);
 *     }
 *
 *     public TransportCall<TransportResult<Task>> getTaskAsync(TaskQueryParams params, SpiCallOptions options,
 *             ClientCallContext context) {
 *         return startRead(params, options, context); // encodes params.currentGeneration() when present
 *     }
 * }
 * }</pre>
 * A wrapper (decorator, tracer, header injector) must forward the same methods to its delegate and must not
 * replace them with the established calls; a wrapper that does not forward them makes the new operations fail
 * clearly rather than bypass the wrapper:
 * <pre>{@code
 * public TransportObservation observe(ObserveTaskParams params, SpiCallOptions options, ClientCallContext context) {
 *     return ((VersionedClientTransport) delegate).observe(params, options, decorate(context));
 * }
 * }</pre>
 */
public interface VersionedClientTransport extends ClientTransport {
    String protocolVersion();

    /** Implemented capabilities for this instance's selected version. */
    Set<ClientFeature> capabilities();

    /** Starts an asynchronous input request with the full decoded response envelope. */
    default TransportCall<TransportResult<EventKind>> sendInput(SendInputParams params, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        throw unsupported("sendInput");
    }

    /** Starts a streaming input observation. */
    default TransportObservation streamInput(SendInputParams params, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        throw unsupported("streamInput");
    }

    /** Starts an observation from a task cursor. */
    default TransportObservation observe(ObserveTaskParams params, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        throw unsupported("observe");
    }

    /** Opens a task-bound live session. Legacy providers remain source and binary compatible and fail closed. */
    default TransportLiveSession openLive(LiveOpenParams params, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        throw unsupported("openLive");
    }

    /** Starts an asynchronous get with its decoded timeline evidence. */
    default TransportCall<TransportResult<Task>> getTaskAsync(TaskQueryParams params, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        throw unsupported("getTaskAsync");
    }

    /** Performs an ordinary get while retaining per-task decode evidence. */
    default TransportResult<Task> getTaskDecoded(TaskQueryParams params, @Nullable ClientCallContext context) {
        throw unsupported("getTaskDecoded");
    }

    /** Performs an ordinary list while retaining per-task decode evidence. */
    default TransportResult<ListTasksResult> listTasksDecoded(ListTasksParams params,
            @Nullable ClientCallContext context) {
        throw unsupported("listTasksDecoded");
    }

    private static UnsupportedOperationException unsupported(String operation) {
        return new UnsupportedOperationException("Transport does not support " + operation);
    }
}
