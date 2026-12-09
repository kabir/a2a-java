package org.a2aproject.sdk.client;

import java.util.Map;
import java.util.Set;

import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.ClientTransportConfig;
import org.a2aproject.sdk.client.transport.spi.ClientTransportProvider;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;

/** ServiceLoader fixture that drives the regular ClientBuilder selection path. */
public final class Phase5TestClientTransportProvider implements
        ClientTransportProvider<Phase5LiveSessionTest.ScriptedTransport, Phase5TestClientTransportConfig> {
    static final String PROTOCOL = "P5_SCRIPTED";
    static volatile Phase5LiveSessionTest.ScriptedTransport nextTransport;

    @Override
    public Map<String, Set<ClientFeature>> capabilities() {
        return Map.of("1.1", Set.of(ClientFeature.ORDINARY, ClientFeature.LIVE,
                ClientFeature.GUARDED_INPUT, ClientFeature.ARTIFACT_INPUT, ClientFeature.UNKNOWN_VARIANT_SKIP));
    }

    @Override
    public Phase5LiveSessionTest.ScriptedTransport create(Phase5TestClientTransportConfig config,
            AgentCard agentCard, AgentInterface agentInterface) throws A2AClientException {
        Phase5LiveSessionTest.ScriptedTransport selected = nextTransport;
        if (selected == null) {
            throw new A2AClientException("No scripted peer was installed for the builder test");
        }
        return selected;
    }

    @Override
    public String getTransportProtocol() {
        return PROTOCOL;
    }

    @Override
    public Class<Phase5LiveSessionTest.ScriptedTransport> getTransportProtocolClass() {
        return Phase5LiveSessionTest.ScriptedTransport.class;
    }
}

final class Phase5TestClientTransportConfig extends ClientTransportConfig<Phase5LiveSessionTest.ScriptedTransport> {
}
