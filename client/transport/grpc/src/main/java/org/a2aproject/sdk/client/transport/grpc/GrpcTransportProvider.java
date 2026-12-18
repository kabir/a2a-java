package org.a2aproject.sdk.client.transport.grpc;

import static org.a2aproject.sdk.util.Assert.checkNotNullParam;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.a2aproject.sdk.client.transport.grpc.binding.GrpcTargetBinding;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.ClientProtocolVersion;
import org.a2aproject.sdk.client.transport.spi.ClientTransportProvider;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.a2aproject.sdk.spec.util.Utils;

import io.grpc.Channel;

public class GrpcTransportProvider implements ClientTransportProvider<GrpcTransport, GrpcTransportConfig> {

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
    public GrpcTransport create(GrpcTransportConfig grpcTransportConfig, AgentCard agentCard, AgentInterface agentInterface)
            throws A2AClientException {
        checkNotNullParam("agentCard", agentCard);
        checkNotNullParam("agentInterface", agentInterface);
        ClientProtocolVersion.validate(agentInterface.protocolVersion());
        Utils.validateTenant(agentInterface.tenant());

        Function<AgentInterface, GrpcTargetBinding> bindingFactory = grpcTransportConfig.getBindingFactory();
        if (bindingFactory != null) {
            GrpcTargetBinding binding = bindingFactory.apply(agentInterface);
            if (binding == null) {
                throw new A2AClientException("No trusted gRPC channel binding configured");
            }
            return grpcTransportConfig.isApplicationManagedAuthentication()
                    ? GrpcTransport.withBinding(binding, agentCard, agentInterface.tenant(),
                            grpcTransportConfig.getInterceptors())
                    : grpcTransportConfig.isInsecureAuthenticationAllowed()
                            ? GrpcTransport.withInsecureBinding(binding, agentCard, agentInterface.tenant(),
                                    grpcTransportConfig.getInterceptors())
                            : GrpcTransport.withBinding(binding, agentCard, agentInterface.tenant(),
                                    grpcTransportConfig.getInterceptors());
        }

        Function<String, Channel> channelFactory = grpcTransportConfig.getChannelFactory()
                .filter(OwnedGrpcChannel::isOwnedFactory)
                .orElseThrow(() -> new A2AClientException(
                        "Opaque gRPC channel factories are unsupported; migrate to managedChannel or a trusted binding"));
        Channel channel = channelFactory.apply(agentInterface.url());
        if (channel == null) {
            throw new A2AClientException("Missing required GrpcTransportConfig");
        }
        try {
            return GrpcTransport.forInterface(channel, agentCard, agentInterface, grpcTransportConfig.getInterceptors(),
                    grpcTransportConfig.isLiveFixtureEnabled());
        } catch (RuntimeException | Error failure) {
            try {
                ((OwnedGrpcChannel) channel).close();
            } catch (RuntimeException | Error cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    @Override
    public Class<GrpcTransport> getTransportProtocolClass() {
        return GrpcTransport.class;
    }

    @Override
    public String getTransportProtocol() {
        return "GRPC";
    }
}
