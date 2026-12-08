package org.a2aproject.sdk.tests.multiversion.grpc;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.Prioritized;
import jakarta.inject.Inject;

import io.grpc.ForwardingServerCall.SimpleForwardingServerCall;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.ServerCall.Listener;
import io.quarkus.grpc.GlobalInterceptor;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;

/** Wire barrier on the delegated side of Quarkus blocking replay for lifecycle checks. */
@ApplicationScoped
@GlobalInterceptor
@Priority(Integer.MAX_VALUE - 62)
public class Phase5GRPCBarrierTerminalDeliveryInterceptor implements ServerInterceptor, Prioritized {

    private static final Object TERMINAL_MONITOR = new Object();
    private static final AtomicInteger TERMINAL_DELIVERIES = new AtomicInteger();
    private static volatile CountDownLatch callStarted = new CountDownLatch(0);
    private static volatile CountDownLatch successfulCloseEntered = new CountDownLatch(0);
    private static volatile CountDownLatch successfulCloseRelease = new CountDownLatch(0);
    private static final AtomicBoolean BLOCK_SUCCESSFUL_CLOSE = new AtomicBoolean();
    private static volatile CountDownLatch cancellationDeliveryEntered = new CountDownLatch(0);
    private static volatile CountDownLatch cancellationDeliveryRelease = new CountDownLatch(0);
    private static final AtomicBoolean BLOCK_CANCELLATION_DELIVERY = new AtomicBoolean();

    @Inject
    Phase5GRPCBarrierTaskStore taskStore;

    static void reset() {
        TERMINAL_DELIVERIES.set(0);
        callStarted = new CountDownLatch(1);
        successfulCloseEntered = new CountDownLatch(0);
        successfulCloseRelease = new CountDownLatch(0);
        BLOCK_SUCCESSFUL_CLOSE.set(false);
        cancellationDeliveryEntered = new CountDownLatch(0);
        cancellationDeliveryRelease = new CountDownLatch(0);
        BLOCK_CANCELLATION_DELIVERY.set(false);
    }

    static void blockSuccessfulClose() {
        successfulCloseEntered = new CountDownLatch(1);
        successfulCloseRelease = new CountDownLatch(1);
        BLOCK_SUCCESSFUL_CLOSE.set(true);
    }

    static boolean awaitTerminalDeliveries(int expected, long timeout, TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        synchronized (TERMINAL_MONITOR) {
            while (TERMINAL_DELIVERIES.get() < expected) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(TERMINAL_MONITOR, remaining);
            }
            return true;
        }
    }

    static boolean awaitCallStarted(long timeout, TimeUnit unit) throws InterruptedException {
        return callStarted.await(timeout, unit);
    }

    static boolean awaitSuccessfulCloseEntered(long timeout, TimeUnit unit) throws InterruptedException {
        return successfulCloseEntered.await(timeout, unit);
    }

    static void releaseSuccessfulClose() {
        successfulCloseRelease.countDown();
    }

    static void blockCancellationDelivery() {
        cancellationDeliveryEntered = new CountDownLatch(1);
        cancellationDeliveryRelease = new CountDownLatch(1);
        BLOCK_CANCELLATION_DELIVERY.set(true);
    }

    static boolean awaitCancellationDeliveryEntered(long timeout, TimeUnit unit) throws InterruptedException {
        return cancellationDeliveryEntered.await(timeout, unit);
    }

    static void releaseCancellationDelivery() {
        cancellationDeliveryRelease.countDown();
    }

    @Override
    public int getPriority() {
        return Integer.MAX_VALUE - 62;
    }

    @Override
    public <ReqT, RespT> Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
            ServerCallHandler<ReqT, RespT> next) {
        if (!A2AServiceGrpc.getGetTaskMethod().getFullMethodName()
                .equals(call.getMethodDescriptor().getFullMethodName())) {
            return next.startCall(call, headers);
        }

        taskStore.observeCallRequestContext();
        callStarted.countDown();
        ServerCall<ReqT, RespT> observedCall = new SimpleForwardingServerCall<>(call) {
            @Override
            public void close(Status status, Metadata trailers) {
                super.close(status, trailers);
                if (status.isOk() && BLOCK_SUCCESSFUL_CLOSE.compareAndSet(true, false)) {
                    successfulCloseEntered.countDown();
                    try {
                        successfulCloseRelease.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };

        Listener<ReqT> listener = next.startCall(observedCall, headers);
        return new SimpleForwardingServerCallListener<>(listener) {
            @Override
            public void onCancel() {
                if (BLOCK_CANCELLATION_DELIVERY.compareAndSet(true, false)) {
                    cancellationDeliveryEntered.countDown();
                    try {
                        cancellationDeliveryRelease.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                try {
                    super.onCancel();
                } finally {
                    recordTerminalDelivery();
                }
            }

            @Override
            public void onComplete() {
                try {
                    super.onComplete();
                } finally {
                    recordTerminalDelivery();
                }
            }
        };
    }

    private static void recordTerminalDelivery() {
        TERMINAL_DELIVERIES.incrementAndGet();
        synchronized (TERMINAL_MONITOR) {
            TERMINAL_MONITOR.notifyAll();
        }
    }
}
