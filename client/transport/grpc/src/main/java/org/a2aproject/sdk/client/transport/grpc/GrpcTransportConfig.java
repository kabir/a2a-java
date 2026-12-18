package org.a2aproject.sdk.client.transport.grpc;

import java.util.Optional;
import java.util.function.Function;

import org.a2aproject.sdk.client.transport.grpc.binding.GrpcTargetBinding;
import org.a2aproject.sdk.client.transport.spi.ClientTransportConfig;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.util.Assert;

import io.grpc.Channel;
import org.jspecify.annotations.Nullable;

/**
 * Configuration for SDK-owned gRPC channels and trusted channel bindings. SDK-managed
 * authentication requires a trusted binding so credentials cannot be redirected to another
 * target. Legacy raw channel factories are retained for compatibility but are rejected by the
 * transport provider before invocation.
 */
public class GrpcTransportConfig extends ClientTransportConfig<GrpcTransport> {

    private final @Nullable Function<String, Channel> channelFactory;
    private @Nullable Function<AgentInterface, GrpcTargetBinding> bindingFactory;
    private boolean allowInsecureAuthentication;
    private boolean applicationManagedAuthentication;
    private boolean liveFixtureEnabled;

    GrpcTransportConfig() {
        this.channelFactory = null;
    }

    public GrpcTransportConfig(Function<String, Channel> channelFactory) {
        Assert.checkNotNullParam("channelFactory", channelFactory);
        this.channelFactory = channelFactory;
    }

    void setBindingFactory(Function<AgentInterface, GrpcTargetBinding> factory) {
        this.bindingFactory = factory;
    }

    @Nullable Function<AgentInterface, GrpcTargetBinding> getBindingFactory() {
        return bindingFactory;
    }

    void setApplicationManagedAuthentication(boolean enabled) {
        this.applicationManagedAuthentication = enabled;
    }

    boolean isApplicationManagedAuthentication() {
        return applicationManagedAuthentication;
    }

    void setAllowInsecureAuthentication(boolean allow) {
        this.allowInsecureAuthentication = allow;
    }

    boolean isInsecureAuthenticationAllowed() {
        return allowInsecureAuthentication;
    }

    public Optional<Function<String, Channel>> getChannelFactory() {
        return Optional.ofNullable(channelFactory);
    }

    boolean isLiveFixtureEnabled() {
        return liveFixtureEnabled;
    }

    void setLiveFixtureEnabled(boolean enabled) {
        liveFixtureEnabled = enabled;
    }
}
