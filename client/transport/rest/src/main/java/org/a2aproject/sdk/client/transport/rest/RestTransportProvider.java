package org.a2aproject.sdk.client.transport.rest;

import java.util.Map;
import java.util.Set;
import org.a2aproject.sdk.client.http.A2AHttpClientFactory;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.ClientTransportProvider;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.spec.util.ProtocolVersions;

public class RestTransportProvider implements ClientTransportProvider<RestTransport, RestTransportConfig> {

    @Override
    public Map<String, Set<ClientFeature>> capabilities() {
        return Map.of(ProtocolVersions.V1_0, Set.of(ClientFeature.ORDINARY), ProtocolVersions.V1_1,
                Set.of(ClientFeature.ORDINARY, ClientFeature.GUARDED_INPUT, ClientFeature.ARTIFACT_INPUT,
                        ClientFeature.UNKNOWN_VARIANT_SKIP));
    }

    @Override
    public boolean supportsTenantRouting() {
        return true;
    }

    @Override
    public String getTransportProtocol() {
        return TransportProtocol.HTTP_JSON.asString();
    }

    @Override
    public RestTransport create(RestTransportConfig clientTransportConfig, AgentCard agentCard, AgentInterface agentInterface) throws A2AClientException {
        RestTransportConfig transportConfig = clientTransportConfig == null ? new RestTransportConfig() : clientTransportConfig;
        try {
            return new RestTransport(transportConfig.getHttpClient(), agentCard, agentInterface,
                    transportConfig.getInterceptors(),
                    transportConfig.createPostRedirectPolicy(),
                    () -> A2AHttpClientFactory.createWithOwnership(transportConfig.httpClientConfiguration()));
        } catch (IllegalArgumentException e) {
            throw new A2AClientException("Invalid HTTP transport endpoint", e);
        }
    }

    @Override
    public Class<RestTransport> getTransportProtocolClass() {
        return RestTransport.class;
    }
}
