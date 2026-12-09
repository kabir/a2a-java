package org.a2aproject.sdk.client;

import java.util.Set;

import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.ClientTransport;
import org.a2aproject.sdk.client.transport.spi.ClientTransportConfig;
import org.a2aproject.sdk.client.transport.spi.ClientTransportWrapper;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.VersionedClientTransport;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.jspecify.annotations.Nullable;

/** Conditional test decorator for the ClientBuilder's ServiceLoader wrapper chain. */
public final class Phase5TestClientTransportWrapper implements ClientTransportWrapper {
    enum Mode { OFF, FORWARD_LIVE, REMOVE_LIVE }

    static volatile Mode mode = Mode.OFF;

    @Override
    public ClientTransport wrap(ClientTransport transport, ClientTransportConfig<?> config) {
        if (!(transport instanceof Phase5LiveSessionTest.ScriptedTransport)) {
            return transport;
        }
        return switch (mode) {
            case OFF -> transport;
            case FORWARD_LIVE -> new TestWrapper((VersionedClientTransport) transport, true);
            case REMOVE_LIVE -> new TestWrapper((VersionedClientTransport) transport, false);
        };
    }

    private static final class TestWrapper extends StubVersionedTransport {
        private final VersionedClientTransport delegate;
        private final boolean preserveLive;
        private int openCount;

        private TestWrapper(VersionedClientTransport delegate, boolean preserveLive) {
            super(delegate.protocolVersion());
            this.delegate = delegate;
            this.preserveLive = preserveLive;
        }

        @Override
        public Set<ClientFeature> capabilities() {
            if (preserveLive) {
                return delegate.capabilities();
            }
            return Set.of(ClientFeature.ORDINARY, ClientFeature.GUARDED_INPUT,
                    ClientFeature.ARTIFACT_INPUT, ClientFeature.UNKNOWN_VARIANT_SKIP);
        }

        @Override
        public TransportLiveSession openLive(LiveOpenParams params, SpiCallOptions options,
                @Nullable ClientCallContext context) {
            openCount++;
            return delegate.openLive(params, options, context);
        }
    }
}
