package org.a2aproject.sdk.server.grpc.quarkus;

import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.Prioritized;
import jakarta.inject.Inject;

import io.grpc.ForwardingServerCall;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.quarkus.runtime.LaunchMode;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Sends headers at the transport boundary for the explicitly enabled local live fixture. */
@ApplicationScoped
@Priority(Integer.MAX_VALUE - 48)
public class GrpcLiveEarlyHeadersInterceptor implements ServerInterceptor, Prioritized {

    @Inject
    @ConfigProperty(name = "a2a.grpc.live.fixture.enabled", defaultValue = "false")
    boolean enabled;

    @Override
    public int getPriority() {
        return Integer.MAX_VALUE - 48;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
            Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        if (!enabled || LaunchMode.current() == LaunchMode.NORMAL
                || !A2AServiceGrpc.getSendLiveMessageMethod().getFullMethodName()
                        .equals(call.getMethodDescriptor().getFullMethodName())) {
            return next.startCall(call, headers);
        }

        call.sendHeaders(new Metadata());
        AtomicBoolean headersSent = new AtomicBoolean(true);
        ServerCall<ReqT, RespT> wrapped = new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
            @Override
            public void sendHeaders(Metadata responseHeaders) {
                if (headersSent.compareAndSet(false, true)) {
                    super.sendHeaders(responseHeaders);
                }
            }
        };
        return next.startCall(wrapped, headers);
    }
}
