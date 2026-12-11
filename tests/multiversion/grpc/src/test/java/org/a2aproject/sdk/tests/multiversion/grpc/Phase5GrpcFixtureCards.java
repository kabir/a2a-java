package org.a2aproject.sdk.tests.multiversion.grpc;

import java.lang.reflect.Method;
import java.util.Set;

import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.TransportProtocol;

/** Reads the effective private fixture card through the handler's protected test-fixture hook. */
final class Phase5GrpcFixtureCards {
    private static final String PRIVATE_ENDPOINT = "grpc://p5-live-private";

    private Phase5GrpcFixtureCards() {
    }

    static AgentCard resolve(AgentCard publicCard, boolean liveCohortEnabled) throws ReflectiveOperationException {
        Method method = Class.forName("org.a2aproject.sdk.server.grpc.quarkus.QuarkusGrpcHandler")
                .getDeclaredMethod("effectiveLiveFixtureAgentCard", AgentCard.class,
                        InterfaceRegistration.class, boolean.class);
        method.setAccessible(true);
        InterfaceRegistration registration = new InterfaceRegistration(TransportProtocol.GRPC,
                PRIVATE_ENDPOINT, null, Set.of("1.1"), true, true);
        return (AgentCard) method.invoke(null, publicCard, registration, liveCohortEnabled);
    }
}
