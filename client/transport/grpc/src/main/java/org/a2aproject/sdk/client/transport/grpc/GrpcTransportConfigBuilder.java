package org.a2aproject.sdk.client.transport.grpc;

import java.util.ArrayList;
import java.util.function.Function;

import org.a2aproject.sdk.client.transport.grpc.binding.GrpcTargetBinding;
import org.a2aproject.sdk.client.transport.spi.ClientTransportConfigBuilder;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallInterceptor;
import org.a2aproject.sdk.client.transport.spi.interceptors.auth.AuthInterceptor;
import org.a2aproject.sdk.client.transport.spi.interceptors.auth.CredentialService;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.util.Assert;

import io.grpc.Channel;
import org.jspecify.annotations.Nullable;

/**
 * Builds either an SDK-owned managed channel, a trusted channel binding with credential
 * binding, or a legacy raw channel factory configuration.
 */
public class GrpcTransportConfigBuilder extends ClientTransportConfigBuilder<GrpcTransportConfig, GrpcTransportConfigBuilder> {

    private @Nullable Function<String, Channel> channelFactory;
    private @Nullable GrpcManagedChannelOptions managedOptions;
    private @Nullable Function<AgentInterface, GrpcTargetBinding> bindingFactory;
    private boolean allowInsecureAuthentication;
    private boolean applicationManagedAuthentication;
    private boolean liveFixtureEnabled;
    private @Nullable CredentialService credentialService;

    public GrpcTransportConfigBuilder enableLiveFixture() {
        liveFixtureEnabled = true;
        return this;
    }

    public GrpcTransportConfigBuilder managedChannel(GrpcManagedChannelOptions options) {
        this.managedOptions = Assert.checkNotNullParam("options", options);
        return this;
    }

    public GrpcTransportConfigBuilder credentialService(CredentialService service) {
        this.credentialService = Assert.checkNotNullParam("service", service);
        return this;
    }

    public GrpcTransportConfigBuilder channelBindingFactory(Function<AgentInterface, GrpcTargetBinding> factory) {
        this.bindingFactory = Assert.checkNotNullParam("factory", factory);
        return this;
    }

    public GrpcTransportConfigBuilder applicationManagedAuthentication(boolean enabled) {
        this.applicationManagedAuthentication = enabled;
        return this;
    }

    public GrpcTransportConfigBuilder allowInsecureAuthentication(boolean allow) {
        this.allowInsecureAuthentication = allow;
        return this;
    }

    public GrpcTransportConfigBuilder channelFactory(Function<String, Channel> channelFactory) {
        this.channelFactory = Assert.checkNotNullParam("channelFactory", channelFactory);
        return this;
    }

    @Override
    public GrpcTransportConfig build() {
        if (channelFactory != null && (managedOptions != null || bindingFactory != null)) {
            throw new IllegalStateException("Configure only one gRPC channel source");
        }
        if (managedOptions != null && bindingFactory != null) {
            throw new IllegalStateException("Configure either managed channels or a trusted channel binding");
        }
        if (channelFactory == null && managedOptions == null && bindingFactory == null) {
            throw new IllegalStateException("A managed channel, channel factory, or trusted binding must be configured");
        }

        GrpcTransportConfig config = bindingFactory != null
                ? new GrpcTransportConfig()
                : new GrpcTransportConfig(channelFactory != null ? channelFactory
                        : OwnedGrpcChannel.factory(Assert.checkNotNullParam("managedOptions", managedOptions)));
        if (bindingFactory != null) {
            config.setBindingFactory(bindingFactory);
        }
        config.setAllowInsecureAuthentication(allowInsecureAuthentication);
        config.setApplicationManagedAuthentication(applicationManagedAuthentication);
        config.setLiveFixtureEnabled(liveFixtureEnabled);

        ArrayList<ClientCallInterceptor> configuredInterceptors = new ArrayList<>(interceptors);
        long authCount = configuredInterceptors.stream().filter(AuthInterceptor.class::isInstance).count();
        if (authCount > 1 || (authCount != 0 && credentialService != null)) {
            throw new IllegalStateException("Configure exactly one gRPC authentication source");
        }
        if (applicationManagedAuthentication && (authCount != 0 || credentialService != null)) {
            throw new IllegalStateException("Application-managed gRPC authentication cannot be combined with SDK-managed authentication");
        }
        if ((authCount != 0 || credentialService != null) && bindingFactory == null) {
            throw new IllegalStateException("gRPC authentication requires a trusted channel binding");
        }
        if (credentialService != null) {
            configuredInterceptors.add(new AuthInterceptor(credentialService));
        }
        config.setInterceptors(configuredInterceptors);
        return config;
    }
}
