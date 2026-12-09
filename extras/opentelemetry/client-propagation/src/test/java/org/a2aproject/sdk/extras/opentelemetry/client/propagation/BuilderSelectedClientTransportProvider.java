package org.a2aproject.sdk.extras.opentelemetry.client.propagation;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.ClientTransportConfig;
import org.a2aproject.sdk.client.transport.spi.ClientTransportProvider;
import org.a2aproject.sdk.client.transport.spi.VersionedClientTransport;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;

/** Test-only provider allowing ClientBuilder to select the real registered wrapper chain. */
public final class BuilderSelectedClientTransportProvider
        implements ClientTransportProvider<BuilderSelectedClientTransportProvider.TestTransport,
                ClientTransportConfig<BuilderSelectedClientTransportProvider.TestTransport>> {

    static volatile @org.jspecify.annotations.Nullable TestTransport nextTransport;

    public interface TestTransport extends VersionedClientTransport {
    }

    @Override
    public Map<String, Set<ClientFeature>> capabilities() {
        return Map.of("1.1", Set.of(ClientFeature.ORDINARY, ClientFeature.LIVE));
    }

    @Override
    public TestTransport create(ClientTransportConfig<TestTransport> config, AgentCard card,
            AgentInterface agentInterface) throws A2AClientException {
        return Objects.requireNonNull(nextTransport, "test transport was not installed");
    }

    @Override
    public String getTransportProtocol() {
        return "P5TEST";
    }

    @Override
    public Class<TestTransport> getTransportProtocolClass() {
        return TestTransport.class;
    }
}
