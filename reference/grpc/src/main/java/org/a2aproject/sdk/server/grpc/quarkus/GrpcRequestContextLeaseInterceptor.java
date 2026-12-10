package org.a2aproject.sdk.server.grpc.quarkus;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.Prioritized;

import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCall.Listener;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.quarkus.arc.Arc;
import io.quarkus.arc.InjectableContext;
import io.quarkus.arc.ManagedContext;
import io.vertx.core.Vertx;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.transport.grpc.context.GrpcContextKeys;
import org.jspecify.annotations.Nullable;

/** Owns the Arc request state for reference GetTask calls until terminal delivery and worker exit. */
@ApplicationScoped
@Priority(Integer.MAX_VALUE - 49)
public class GrpcRequestContextLeaseInterceptor implements ServerInterceptor, Prioritized {

    // Quarkus gRPC 3.40.1.2 orders these after the duplicated Vert.x context and before its request-context owner.
    static final int REQUEST_CONTEXT_PRIORITY = Integer.MAX_VALUE - 49;

    private static final Context.Key<RequestLease> REQUEST_LEASE = Context.key("a2a-reference-request-lease");
    private static final Map<InjectableContext.ContextState, RequestLease> ACTIVE_STATES = new ConcurrentHashMap<>();

    @Override
    public int getPriority() {
        return REQUEST_CONTEXT_PRIORITY;
    }

    @Override
    public <ReqT, RespT> Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
            ServerCallHandler<ReqT, RespT> next) {
        if (!isRetainedCall(call)) {
            return next.startCall(call, headers);
        }

        ManagedContext requestContext = Arc.container().requestContext();
        // Quarkus's normal gRPC path reaches this per-service interceptor inside the duplicated Vert.x context.
        // Leave any pre-existing owner alone; retainCurrent() will fail closed if this becomes a guarded wire poll.
        if (Vertx.currentContext() == null || requestContext.isActive()) {
            return next.startCall(call, headers);
        }

        InjectableContext.ContextState state = requestContext.activate();
        RequestLease lease = new RequestLease(requestContext, state);
        RequestLease previousOwner = ACTIVE_STATES.putIfAbsent(state, lease);
        if (previousOwner != null) {
            try {
                requestContext.deactivate();
            } finally {
                requestContext.destroy(state);
            }
            throw new IllegalStateException("Arc request state already has a gRPC lease owner");
        }

        Context grpcContext = Context.current().withValue(REQUEST_LEASE, lease);
        Context previousGrpcContext = null;
        boolean grpcContextAttached = false;
        @Nullable Listener<ReqT> listener = null;
        @Nullable Throwable startFailure = null;
        try {
            previousGrpcContext = grpcContext.attach();
            grpcContextAttached = true;
            listener = next.startCall(call, headers);
        } catch (RuntimeException | Error failure) {
            startFailure = failure;
        }
        if (grpcContextAttached) {
            try {
                grpcContext.detach(previousGrpcContext);
            } catch (RuntimeException | Error cleanupFailure) {
                startFailure = combine(startFailure, cleanupFailure);
            }
        }
        try {
            requestContext.deactivate();
        } catch (RuntimeException | Error cleanupFailure) {
            startFailure = combine(startFailure, cleanupFailure);
        }
        if (startFailure != null) {
            lease.finishCall();
            if (startFailure instanceof RuntimeException runtimeFailure) {
                throw runtimeFailure;
            }
            throw (Error) startFailure;
        }

        if (listener == null) {
            lease.finishCall();
            throw new IllegalStateException("gRPC GetTask interceptor chain returned no listener");
        }
        Listener<ReqT> downstream = Objects.requireNonNull(listener);
        return new Listener<>() {
            @Override
            public void onMessage(ReqT message) {
                invoke(() -> downstream.onMessage(message));
            }

            @Override
            public void onHalfClose() {
                invoke(downstream::onHalfClose);
            }

            @Override
            public void onReady() {
                invoke(downstream::onReady);
            }

            @Override
            public void onCancel() {
                try {
                    invoke(downstream::onCancel);
                } finally {
                    lease.finishCall();
                }
            }

            @Override
            public void onComplete() {
                try {
                    invoke(downstream::onComplete);
                } finally {
                    lease.finishCall();
                }
            }

            private void invoke(Runnable callback) {
                boolean activated = false;
                if (requestContext.isActive()) {
                    if (requestContext.getState() != lease.state) {
                        throw new IllegalStateException("gRPC callback entered with a different Arc request state");
                    }
                } else {
                    requestContext.activate(lease.state);
                    activated = true;
                }
                try {
                    callback.run();
                } finally {
                    if (activated) {
                        requestContext.deactivate();
                    }
                }
            }
        };
    }

    private static boolean isRetainedCall(ServerCall<?, ?> call) {
        String methodName = call.getMethodDescriptor().getFullMethodName();
        return A2AServiceGrpc.getGetTaskMethod().getFullMethodName().equals(methodName)
                || A2AServiceGrpc.getSendLiveMessageMethod().getFullMethodName().equals(methodName);
    }

    private static Throwable combine(@Nullable Throwable prior, Throwable additional) {
        if (prior == null) {
            return additional;
        }
        prior.addSuppressed(additional);
        return prior;
    }

    /** Retains an owned reference call across one executor handoff. Direct handler fixtures remain unleased. */
    static WorkerReference retainCurrent() {
        return retainCurrent(false);
    }

    /** A guarded wire poll must never enter the shared lane without its service-scoped owner. */
    static WorkerReference retainForLongPoll() {
        return retainCurrent(true);
    }

    static WorkerReference retainForLiveControl() {
        return retainCurrent(true);
    }

    static int activeLeaseCount() {
        return ACTIVE_STATES.size();
    }

    private static WorkerReference retainCurrent(boolean requireReferenceOwner) {
        ManagedContext requestContext = Arc.container().requestContext();
        RequestLease contextLease = REQUEST_LEASE.get();
        RequestLease stateLease = requestContext.isActive() ? ACTIVE_STATES.get(requestContext.getState()) : null;

        if (stateLease != null && contextLease != null && stateLease != contextLease) {
            throw new IllegalStateException("gRPC context and Arc request state have different lease owners");
        }
        RequestLease lease = stateLease == null ? contextLease : stateLease;
        if (lease != null) {
            if (stateLease != null && !lease.owns(requestContext.getState())) {
                throw new IllegalStateException("gRPC request lease does not own the active Arc state");
            }
            return lease.retain();
        }

        String methodName = GrpcContextKeys.GRPC_METHOD_NAME_KEY.get();
        if (requireReferenceOwner && (A2AServiceGrpc.getGetTaskMethod().getFullMethodName().equals(methodName)
                || A2AServiceGrpc.getSendLiveMessageMethod().getFullMethodName().equals(methodName))) {
            throw new IllegalStateException("Reference gRPC call has no owned Arc request context lease");
        }
        return WorkerReference.unleased();
    }

    /** Captures this call's terminal callback so the inner listener can finish it after blocking replay delivery. */
    static @Nullable Runnable terminalCallbackForCurrentCall() {
        RequestLease lease = REQUEST_LEASE.get();
        return lease == null ? null : lease::finishCall;
    }

    /** Prevents accepted work from starting as soon as grpc-java observes cancellation. */
    static @Nullable Runnable earlyCancellationForCurrentCall() {
        RequestLease lease = REQUEST_LEASE.get();
        return lease == null ? null : lease::markEarlyCancellation;
    }

    static final class WorkerReference implements Runnable {
        private static final WorkerReference UNLEASED = new WorkerReference(null);

        private final RequestLease lease;
        private final AtomicBoolean released = new AtomicBoolean();

        private WorkerReference(RequestLease lease) {
            this.lease = lease;
        }

        static WorkerReference unleased() {
            return UNLEASED;
        }

        /** Returns false when terminal delivery won before this accepted handoff began. */
        boolean beginInvocation() {
            return lease == null || lease.beginInvocation(released);
        }

        @Override
        public void run() {
            if (lease != null && released.compareAndSet(false, true)) {
                lease.release();
            }
        }
    }

    private static final class RequestLease {
        private final ManagedContext context;
        private final InjectableContext.ContextState state;
        private int workers;
        private boolean callFinished;
        private boolean earlyCancellation;
        private boolean destroyed;

        private RequestLease(ManagedContext context, InjectableContext.ContextState state) {
            this.context = context;
            this.state = state;
        }

        private boolean owns(InjectableContext.ContextState candidate) {
            return state == candidate;
        }

        private synchronized WorkerReference retain() {
            if (callFinished || earlyCancellation || destroyed) {
                throw new IllegalStateException("gRPC request finished before reference work was admitted");
            }
            workers++;
            return new WorkerReference(this);
        }

        private synchronized boolean beginInvocation(AtomicBoolean released) {
            return !released.get() && !callFinished && !earlyCancellation && !destroyed;
        }

        private synchronized void markEarlyCancellation() {
            earlyCancellation = true;
        }

        private void finishCall() {
            boolean destroy;
            synchronized (this) {
                if (callFinished) {
                    return;
                }
                callFinished = true;
                destroy = claimDestroy();
            }
            destroyIfClaimed(destroy);
        }

        private void release() {
            boolean destroy;
            synchronized (this) {
                if (workers <= 0) {
                    throw new IllegalStateException("gRPC request lease reference released more than once");
                }
                workers--;
                destroy = claimDestroy();
            }
            destroyIfClaimed(destroy);
        }

        private boolean claimDestroy() {
            if (!callFinished || workers != 0 || destroyed) {
                return false;
            }
            destroyed = true;
            ACTIVE_STATES.remove(state, this);
            return true;
        }

        private void destroyIfClaimed(boolean destroy) {
            if (destroy) {
                context.destroy(state);
            }
        }
    }
}
