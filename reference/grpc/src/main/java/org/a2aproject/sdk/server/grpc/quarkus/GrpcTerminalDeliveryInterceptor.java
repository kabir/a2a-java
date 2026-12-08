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

/** Signals cancellation before Quarkus queues blocking callback replay. */
@ApplicationScoped
@Priority(Integer.MAX_VALUE - 59)
public class GrpcTerminalDeliveryInterceptor implements ServerInterceptor, Prioritized {

    // This callback must be outside replay so cancellation gates queued worker handoffs immediately.
    static final int EARLY_CANCELLATION_PRIORITY = Integer.MAX_VALUE - 59;

    @Override
    public int getPriority() {
        return EARLY_CANCELLATION_PRIORITY;
    }

    @Override
    public <ReqT, RespT> Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
            ServerCallHandler<ReqT, RespT> next) {
        Runnable markCancellation = GrpcRequestContextLeaseInterceptor.earlyCancellationForCurrentCall();
        Listener<ReqT> listener = next.startCall(call, headers);
        if (markCancellation == null) {
            return listener;
        }

        return new SimpleForwardingServerCallListener<>(listener) {
            @Override
            public void onCancel() {
                markCancellation.run();
                super.onCancel();
            }

            @Override
            public void onComplete() {
                super.onComplete();
            }
        };
    }
}
