package org.a2aproject.sdk.tests.multiversion.grpc;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;

import io.grpc.ForwardingServerCall.SimpleForwardingServerCall;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.quarkus.grpc.GlobalInterceptor;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.StreamRequest;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenParams;
import org.jspecify.annotations.Nullable;

/** Call-local wire and attach barriers for the public SDK duplex fixture. */
@ApplicationScoped
@GlobalInterceptor
@Priority(Integer.MAX_VALUE - 61)
public class Phase5GrpcLiveWireProbe implements ServerInterceptor {
    private static final ConcurrentMap<String, Trace> TRACES = new ConcurrentHashMap<>();

    static Trace expect(LiveOpenParams opener, boolean sendEarlyHeaders, boolean holdOpener) {
        Trace trace = new Trace(key(opener), sendEarlyHeaders, holdOpener);
        Trace previous = TRACES.putIfAbsent(trace.key, trace);
        if (previous != null) {
            throw new IllegalStateException("A live wire trace is already armed for this opener");
        }
        return trace;
    }

    static void reset() {
        TRACES.clear();
    }

    static String key(LiveOpenParams opener) {
        if (opener.subscription() != null) {
            return subscribeKey(opener.subscription().id(), opener.subscription().lastSeenGeneration());
        }
        return sendKey(opener.input().message().messageId());
    }

    static void attached(LiveOpenParams opener, String taskId) {
        Trace trace = TRACES.get(key(opener));
        if (trace != null) {
            trace.attachedTaskId = taskId;
            trace.attached.countDown();
        }
    }

    static void exchangeReleased(LiveOpenParams opener) {
        Trace trace = TRACES.get(key(opener));
        if (trace != null) {
            trace.released.countDown();
        }
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
            Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        if (!A2AServiceGrpc.getSendLiveMessageMethod().getFullMethodName()
                .equals(call.getMethodDescriptor().getFullMethodName())) {
            return next.startCall(call, headers);
        }

        ServerCall<ReqT, RespT> observedCall = new SimpleForwardingServerCall<>(call) {
        };
        ServerCall.Listener<ReqT> listener = next.startCall(observedCall, headers);
        AtomicReference<Trace> callTrace = new AtomicReference<>();
        return new SimpleForwardingServerCallListener<>(listener) {
            @Override
            public void onMessage(ReqT message) {
                if (message instanceof StreamRequest frame) {
                    Trace trace = callTrace.get();
                    boolean opener = trace == null;
                    if (opener) {
                        trace = TRACES.get(key(frame));
                        if (trace != null && callTrace.compareAndSet(null, trace)) {
                            trace.recordOpener(frame);
                            if (trace.sendEarlyHeaders) {
                                observedCall.sendHeaders(new Metadata());
                                trace.earlyHeadersSent.countDown();
                            }
                            if (trace.holdOpener) {
                                trace.awaitOpenerRelease();
                            }
                        } else {
                            trace = callTrace.get();
                        }
                    } else {
                        trace.recordSubsequent(frame);
                    }
                }
                super.onMessage(message);
            }

            @Override
            public void onHalfClose() {
                try {
                    super.onHalfClose();
                } finally {
                    Trace trace = callTrace.get();
                    if (trace != null) {
                        trace.halfClosed.countDown();
                    }
                }
            }

            @Override
            public void onCancel() {
                try {
                    super.onCancel();
                } finally {
                    releaseCallTrace();
                }
            }

            @Override
            public void onComplete() {
                try {
                    super.onComplete();
                } finally {
                    releaseCallTrace();
                }
            }

            private void releaseCallTrace() {
                Trace trace = callTrace.get();
                if (trace != null) {
                    trace.released.countDown();
                }
            }
        };
    }

    private static String key(StreamRequest frame) {
        return switch (frame.getPayloadCase()) {
            case SUBSCRIBE -> subscribeKey(frame.getSubscribe().getId(),
                    frame.getSubscribe().hasLastSeenGeneration()
                            ? frame.getSubscribe().getLastSeenGeneration() : null);
            case SEND_MESSAGE -> sendKey(frame.getSendMessage().getMessage().getMessageId());
            case PAYLOAD_NOT_SET -> "unset";
        };
    }

    private static String subscribeKey(String taskId, @Nullable Long generation) {
        return "subscribe\u0000" + taskId + "\u0000" + generation;
    }

    private static String sendKey(String messageId) {
        return "send\u0000" + messageId;
    }

    static final class Trace {
        private final String key;
        private final boolean sendEarlyHeaders;
        private final boolean holdOpener;
        private final CountDownLatch openerReceived = new CountDownLatch(1);
        private final CountDownLatch earlyHeadersSent = new CountDownLatch(1);
        private final CountDownLatch openerRelease;
        private final CountDownLatch attached = new CountDownLatch(1);
        private final CountDownLatch halfClosed = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private final List<String> subsequentMessageIds = new CopyOnWriteArrayList<>();
        private int openerFrames;
        private int subsequentFrames;
        private volatile @Nullable String attachedTaskId;

        private Trace(String key, boolean sendEarlyHeaders, boolean holdOpener) {
            this.key = key;
            this.sendEarlyHeaders = sendEarlyHeaders;
            this.holdOpener = holdOpener;
            this.openerRelease = new CountDownLatch(holdOpener ? 1 : 0);
        }

        private synchronized void recordOpener(StreamRequest frame) {
            openerFrames++;
            openerReceived.countDown();
        }

        private synchronized void recordSubsequent(StreamRequest frame) {
            subsequentFrames++;
            if (frame.hasSendMessage()) {
                subsequentMessageIds.add(frame.getSendMessage().getMessage().getMessageId());
            }
        }

        private void awaitOpenerRelease() {
            try {
                openerRelease.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        void releaseOpener() {
            openerRelease.countDown();
        }

        boolean awaitOpener(long timeout, TimeUnit unit) throws InterruptedException {
            return openerReceived.await(timeout, unit);
        }

        boolean awaitEarlyHeaders(long timeout, TimeUnit unit) throws InterruptedException {
            return earlyHeadersSent.await(timeout, unit);
        }

        boolean awaitAttached(long timeout, TimeUnit unit) throws InterruptedException {
            return attached.await(timeout, unit);
        }

        boolean awaitHalfClosed(long timeout, TimeUnit unit) throws InterruptedException {
            return halfClosed.await(timeout, unit);
        }

        boolean awaitReleased(long timeout, TimeUnit unit) throws InterruptedException {
            return released.await(timeout, unit);
        }

        synchronized int openerFrames() {
            return openerFrames;
        }

        synchronized int subsequentFrames() {
            return subsequentFrames;
        }

        List<String> subsequentMessageIds() {
            return List.copyOf(subsequentMessageIds);
        }

        @Nullable String attachedTaskId() {
            return attachedTaskId;
        }
    }
}
