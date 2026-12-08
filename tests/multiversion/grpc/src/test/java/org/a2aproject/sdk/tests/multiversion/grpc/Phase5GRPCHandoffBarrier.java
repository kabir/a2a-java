package org.a2aproject.sdk.tests.multiversion.grpc;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;

import org.a2aproject.sdk.server.grpc.quarkus.GrpcWorkerHandoffObserver;

/** Test alternative that holds one already accepted gRPC handoff before its application callback starts. */
@Alternative
@Priority(1)
@ApplicationScoped
public class Phase5GRPCHandoffBarrier extends GrpcWorkerHandoffObserver {

    private static final AtomicReference<Handoff> TARGET = new AtomicReference<>();
    private static final AtomicReference<Handoff> FAIL_TARGET = new AtomicReference<>();
    private static volatile CountDownLatch entered = new CountDownLatch(0);
    private static volatile CountDownLatch release = new CountDownLatch(0);
    private static volatile CountDownLatch sdkWorkerSkipped = new CountDownLatch(0);

    static void arm(Handoff handoff) {
        entered = new CountDownLatch(1);
        release = new CountDownLatch(1);
        sdkWorkerSkipped = new CountDownLatch(handoff == Handoff.SDK_HANDLER ? 1 : 0);
        TARGET.set(handoff);
    }

    static boolean awaitEntered(long timeout, TimeUnit unit) throws InterruptedException {
        return entered.await(timeout, unit);
    }

    static boolean awaitSkippedSdkWorkerExit(long timeout, TimeUnit unit) throws InterruptedException {
        return sdkWorkerSkipped.await(timeout, unit);
    }

    static void release() {
        release.countDown();
    }

    static void failNext(Handoff handoff) {
        FAIL_TARGET.set(handoff);
    }

    static void reset() {
        TARGET.set(null);
        FAIL_TARGET.set(null);
        release.countDown();
        entered = new CountDownLatch(0);
        release = new CountDownLatch(0);
        sdkWorkerSkipped = new CountDownLatch(0);
    }

    @Override
    public void beforeInvocation(Handoff handoff) {
        if (FAIL_TARGET.compareAndSet(handoff, null)) {
            throw new IllegalStateException("simulated worker context handoff failure");
        }
        if (!TARGET.compareAndSet(handoff, null)) {
            return;
        }
        entered.countDown();
        try {
            release.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void afterSkippedInvocation(Handoff handoff) {
        if (handoff == Handoff.SDK_HANDLER) {
            sdkWorkerSkipped.countDown();
        }
    }
}
