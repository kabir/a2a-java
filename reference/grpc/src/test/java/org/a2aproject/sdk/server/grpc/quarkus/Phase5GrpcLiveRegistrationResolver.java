package org.a2aproject.sdk.server.grpc.quarkus;

import java.util.Set;

import jakarta.enterprise.context.ApplicationScoped;

import io.quarkus.arc.properties.IfBuildProperty;
import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.server.version.InterfaceRegistrationResolver;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.jspecify.annotations.Nullable;

@ApplicationScoped
@IfBuildProperty(name = "test.a2a.p5-live-fixture", stringValue = "true")
class Phase5GrpcLiveRegistrationResolver implements InterfaceRegistrationResolver {
    @Override
    public @Nullable InterfaceRegistration resolve(TransportProtocol binding, @Nullable String tenant) {
        if (binding != TransportProtocol.GRPC || tenant != null && !tenant.isBlank()) {
            return null;
        }
        return new InterfaceRegistration(TransportProtocol.GRPC, "localhost:8081", null, Set.of("1.0"), false);
    }
}
