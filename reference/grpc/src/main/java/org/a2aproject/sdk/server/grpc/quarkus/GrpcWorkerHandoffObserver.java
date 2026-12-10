package org.a2aproject.sdk.server.grpc.quarkus;

import jakarta.enterprise.context.ApplicationScoped;

/** Internal seam for observing accepted gRPC worker handoffs. */
@ApplicationScoped
public class GrpcWorkerHandoffObserver {

    public enum Handoff {
        SDK_HANDLER,
        LONG_POLL,
        LIVE_CONTROL
    }

    public void beforeInvocation(Handoff handoff) {
        // Production no-op. Tests can select an alternative to hold an accepted handoff deterministically.
    }

    public void afterSkippedInvocation(Handoff handoff) {
        // Production no-op. Called after context restoration and lease release when the gate declined invocation.
    }
}
