package org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance.common;

import io.grpc.stub.StreamObserver;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.grpc.quarkus.QuarkusCallContextFactory;
import org.a2aproject.sdk.transport.grpc.handler.CallContextFactory;

/**
 * Test-only observation point for the gRPC call context of the packaged live fixture nodes.
 *
 * <p>It delegates every call unchanged to the reviewed {@link QuarkusCallContextFactory} and only traces the
 * resolved user identity, so the packaged Phase 5 evidence can show exactly which subject the live gRPC
 * ingress resolved for each exchange. Without the live fixture profile the bean is inert: it still delegates
 * identically, and legacy packaged profiles make no gRPC calls at all. No public wire semantics change.
 */
@ApplicationScoped
@Alternative
@Priority(100)
public class Phase5LiveCallContextTracer extends QuarkusCallContextFactory implements CallContextFactory {

    @Override
    public <V> ServerCallContext create(StreamObserver<V> responseObserver) {
        ServerCallContext context = super.create(responseObserver);
        if (Phase5LiveProfile.enabled()) {
            Phase3Instrumentation.trace("grpc-call-context",
                    "user=" + (context.getUser() == null ? "<none>" : context.getUser().getUsername())
                            + " authenticated=" + (context.getUser() != null && context.getUser().isAuthenticated())
                            + " version=" + context.getRequestedProtocolVersion());
        }
        return context;
    }
}
