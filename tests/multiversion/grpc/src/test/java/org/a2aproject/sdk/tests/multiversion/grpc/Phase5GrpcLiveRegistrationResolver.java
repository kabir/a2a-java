package org.a2aproject.sdk.tests.multiversion.grpc;

import java.util.Set;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.server.version.InterfaceRegistrationResolver;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.jspecify.annotations.Nullable;

/** Registers the public 1.0 gRPC endpoint that the 1.1 live fixture privately dispatches through. */
@ApplicationScoped
@Alternative
public class Phase5GrpcLiveRegistrationResolver implements InterfaceRegistrationResolver {
    @Override
    public @Nullable InterfaceRegistration resolve(TransportProtocol binding, @Nullable String tenant) {
        if (binding != TransportProtocol.GRPC || tenant != null && !tenant.isBlank()) {
            return null;
        }
        return new InterfaceRegistration(TransportProtocol.GRPC, "localhost:8081", null, Set.of("1.0"), false);
    }
}
