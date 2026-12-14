package org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance.common;

import java.util.Set;

import jakarta.enterprise.context.ApplicationScoped;

import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.server.version.InterfaceRegistrationResolver;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jspecify.annotations.Nullable;

import io.quarkus.arc.profile.IfBuildProfile;

/**
 * Test-only explicit server-side gRPC registration for the packaged Phase 5 live fixture nodes.
 *
 * <p>The T03a plan requires an explicit server-side gRPC registration at the selected endpoint in
 * addition to the client descriptor. This resolver resolves nothing outside the fixture profile, so the
 * legacy packaged profiles keep their exact behavior (no resolver, JSON-RPC only, gRPC unregistered).
 * Inside the profile it registers exactly the ordinary gRPC 1.0 tuple that the ordinary public control
 * uses; the experimental 1.1 live fixture registration is built internally by the gRPC handler from the
 * {@code a2a.grpc.live.fixture.endpoint} configuration and is never added to any public card.
 *
 * <p>Build-time profile gate: the bean exists ONLY in the opt-in auth packaging
 * ({@code mvn -Pphase5-live-fixture}, which sets the Quarkus build profile {@code phase5-live}). The default
 * packaged build has no resolver bean at all, so the stock apps keep the exact pre-fixture behavior:
 * {@code VersionRouter.registration} sees an unsatisfied resolver {@code Instance} and takes the legacy
 * default JSON-RPC path. A satisfied resolver that returned {@code null} would make every stock JSON-RPC
 * request fail with {@code VersionNotSupportedError}, so this gate is load-bearing for the default build.
 */
@IfBuildProfile("phase5-live")
@ApplicationScoped
public class Phase5LiveGrpcRegistrationResolver implements InterfaceRegistrationResolver {

    @Override
    public @Nullable InterfaceRegistration resolve(TransportProtocol binding, @Nullable String tenant) {
        if (binding != TransportProtocol.GRPC || !Phase5LiveProfile.enabled()) {
            return null;
        }
        if (tenant != null && !tenant.isBlank()) {
            return null;
        }
        return new InterfaceRegistration(TransportProtocol.GRPC,
                "http://localhost:" + localGrpcPort(), null, Set.of("1.0"), false);
    }

    private static int localGrpcPort() {
        // gRPC shares the HTTP port in the packaged fixture (use-separate-server=false).
        return ConfigProvider.getConfig().getOptionalValue("quarkus.http.port", Integer.class).orElse(8080);
    }
}
