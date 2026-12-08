package org.a2aproject.sdk.server.grpc.quarkus;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import io.grpc.Context;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import org.a2aproject.sdk.server.util.async.Internal;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.jspecify.annotations.Nullable;

/**
 * gRPC server interceptor that offloads handler execution from the Vert.x event loop
 * to a worker thread, using a forked gRPC {@link Context}.
 *
 * <p>In Quarkus separate-server mode ({@code quarkus.grpc.server.use-separate-server=true}),
 * the {@code @Blocking} annotation is ignored and gRPC handlers run on the Vert.x event loop.
 * Synchronous operations like {@code sendMessage()} deadlock the event loop. This interceptor
 * wraps the {@code onHalfClose()} callback to run the handler on a worker thread instead.
 *
 * <p>The context is forked ({@link Context#fork()}) so that the handler's outbound gRPC calls
 * do not inherit the inbound call's cancellation signal. Without this, Quarkus'
 * {@code ContextStorageOverride} propagates the server context through the
 * {@code ManagedExecutor}, causing outbound client calls to be cancelled when the
 * inbound caller disconnects.
 *
 * <p>This applies to both unary and server-streaming methods (which both have a single
 * inbound request). Client-streaming and bidi-streaming methods are excluded.
 */
@ApplicationScoped
public class BlockingOffloadInterceptor implements ServerInterceptor {

    private final Executor executor;

    @Inject
    GrpcWorkerHandoffObserver handoffObserver;

    @Inject
    public BlockingOffloadInterceptor(@Internal Executor executor) {
        this.executor = executor;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
            ServerCall<ReqT, RespT> call,
            Metadata headers,
            ServerCallHandler<ReqT, RespT> next) {

        MethodDescriptor.MethodType type = call.getMethodDescriptor().getType();
        if (type == MethodDescriptor.MethodType.CLIENT_STREAMING
                || type == MethodDescriptor.MethodType.BIDI_STREAMING) {
            return next.startCall(call, headers);
        }

        ServerCall.Listener<ReqT> delegate = next.startCall(call, headers);

        return new SimpleForwardingServerCallListener<ReqT>(delegate) {
            @Override
            public void onHalfClose() {
                GrpcRequestContextLeaseInterceptor.WorkerReference requestContextReference =
                        GrpcRequestContextLeaseInterceptor.retainCurrent();
                try {
                    Context grpcContext = Context.current().fork();
                    BooleanSupplier invocation = () -> {
                        handoffObserver.beforeInvocation(GrpcWorkerHandoffObserver.Handoff.SDK_HANDLER);
                        Context previous = grpcContext.attach();
                        try {
                            if (!requestContextReference.beginInvocation()) {
                                return false;
                            }
                            super.onHalfClose();
                            return true;
                        } finally {
                            grpcContext.detach(previous);
                        }
                    };
                    submitWithOwnership(invocation, requestContextReference, call);
                } catch (RuntimeException e) {
                    requestContextReference.run();
                    if (!call.isCancelled()) {
                        call.close(Status.INTERNAL.withDescription("Failed to offload to worker thread: " + e.getMessage()),
                                new Metadata());
                    }
                } catch (Error failure) {
                    requestContextReference.run();
                    throw failure;
                }
            }
        };
    }

    private void submitWithOwnership(BooleanSupplier invocation,
            GrpcRequestContextLeaseInterceptor.WorkerReference requestContextReference, ServerCall<?, ?> call) {
        if (executor instanceof ManagedExecutor managedExecutor) {
            CompletableFuture<Boolean> execution = managedExecutor.supplyAsync(invocation::getAsBoolean);
            // Bridge to a plain JDK future. SmallRye's contextual future wraps even callbacks with an explicit executor.
            CompletableFuture.allOf(execution).whenCompleteAsync((ignored, failure) ->
                    finishHandoff(requestContextReference, call, failure == null && !execution.join(), failure),
                    Infrastructure.getDefaultWorkerPool());
            return;
        }
        executor.execute(() -> {
            boolean skipped = false;
            Throwable failure = null;
            try {
                skipped = !invocation.getAsBoolean();
            } catch (Throwable invocationFailure) {
                failure = invocationFailure;
            }
            finishHandoff(requestContextReference, call, skipped, failure);
        });
    }

    private void finishHandoff(GrpcRequestContextLeaseInterceptor.WorkerReference requestContextReference,
            ServerCall<?, ?> call, boolean skipped, @Nullable Throwable failure) {
        try {
            if (failure != null && !call.isCancelled()) {
                call.close(Status.INTERNAL.withDescription("Error during execution: " + failure.getMessage()),
                        new Metadata());
            }
        } finally {
            requestContextReference.run();
        }
        if (skipped) {
            handoffObserver.afterSkippedInvocation(GrpcWorkerHandoffObserver.Handoff.SDK_HANDLER);
        }
    }
}
