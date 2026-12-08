package org.a2aproject.sdk.server.grpc.quarkus;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.Prioritized;

import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCall.Listener;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;

/** Completes reference GetTask ownership inside Quarkus's blocking callback replay. */
@ApplicationScoped
@Priority(Integer.MAX_VALUE - 61)
public class GrpcTerminalCallbackInterceptor implements ServerInterceptor, Prioritized {

    // Quarkus gRPC 3.40.1.2 replays callbacks at MAX_VALUE - 60.
    static final int TERMINAL_CALLBACK_PRIORITY = Integer.MAX_VALUE - 61;

    @Override
    public int getPriority() {
        return TERMINAL_CALLBACK_PRIORITY;
    }

    @Override
    public <ReqT, RespT> Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
            ServerCallHandler<ReqT, RespT> next) {
        Runnable finishCall = GrpcRequestContextLeaseInterceptor.terminalCallbackForCurrentCall();
        Listener<ReqT> listener = next.startCall(call, headers);
        if (finishCall == null) {
            return listener;
        }
        return new SimpleForwardingServerCallListener<>(listener) {
            @Override
            public void onCancel() {
                try {
                    super.onCancel();
                } finally {
                    finishCall.run();
                }
            }

            @Override
            public void onComplete() {
                try {
                    super.onComplete();
                } finally {
                    finishCall.run();
                }
            }
        };
    }
}
