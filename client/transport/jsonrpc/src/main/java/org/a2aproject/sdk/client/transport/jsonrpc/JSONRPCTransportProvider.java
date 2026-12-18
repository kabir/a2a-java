package org.a2aproject.sdk.client.transport.jsonrpc;

import java.util.Map;
import java.util.Set;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.ClientTransportProvider;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.jspecify.annotations.Nullable;

public class JSONRPCTransportProvider implements ClientTransportProvider<JSONRPCTransport, JSONRPCTransportConfig> {

    private static final Set<ClientFeature> ONE_ONE_CAPABILITIES = Set.of(ClientFeature.ORDINARY,
            ClientFeature.GUARDED_INPUT, ClientFeature.ARTIFACT_INPUT, ClientFeature.UNKNOWN_VARIANT_SKIP);

    @Override
    public Map<String, Set<ClientFeature>> capabilities() {
        return Map.of(ProtocolVersions.V1_0, Set.of(ClientFeature.ORDINARY),
                ProtocolVersions.V1_1, ONE_ONE_CAPABILITIES);
    }

    @Override
    public boolean supportsTenantRouting() {
        return true;
    }

    @Override
    public JSONRPCTransport create(@Nullable JSONRPCTransportConfig clientTransportConfig, AgentCard agentCard, AgentInterface agentInterface) throws A2AClientException {
        JSONRPCTransportConfig config = clientTransportConfig == null ? new JSONRPCTransportConfig() : clientTransportConfig;
        try {
            return new JSONRPCTransport(config.getHttpClient(), agentCard, agentInterface,
                    config.getInterceptors(),
                    config.createPostRedirectPolicy(),
                    config.httpClientConfiguration());
        } catch (IllegalArgumentException e) {
            throw new A2AClientException("Invalid HTTP transport endpoint", e);
        }
    }

    @Override
    public String getTransportProtocol() {
        return TransportProtocol.JSONRPC.asString();
    }

    @Override
    public Class<JSONRPCTransport> getTransportProtocolClass() {
        return JSONRPCTransport.class;
    }
}
