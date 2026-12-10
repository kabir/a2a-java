package org.a2aproject.sdk.server.grpc.quarkus;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Bounded process-local admission for live gRPC calls and serialized control invocations. */
@Singleton
public final class ReferenceLiveControlAdmission implements AutoCloseable {

    private static final AtomicInteger THREAD_SEQUENCE = new AtomicInteger();

    private final int callCapacity;
    private final int workCapacity;
    private final AtomicInteger activeCalls = new AtomicInteger();
    private final AtomicInteger activeWork = new AtomicInteger();
    private final ThreadPoolExecutor executor;
    private final AtomicBoolean closed = new AtomicBoolean();

    @Inject
    public ReferenceLiveControlAdmission(
            @ConfigProperty(name = "a2a.grpc.live.max-calls", defaultValue = "128") int callCapacity,
            @ConfigProperty(name = "a2a.grpc.live.max-control-work", defaultValue = "16") int workCapacity) {
        if (callCapacity <= 0 || workCapacity <= 0) {
            throw new IllegalArgumentException("live gRPC admission limits must be positive");
        }
        this.callCapacity = callCapacity;
        this.workCapacity = workCapacity;
        executor = new ThreadPoolExecutor(0, workCapacity, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable,
                            "a2a-reference-live-control-" + THREAD_SEQUENCE.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
    }

    public CallPermit admitCall() {
        if (closed.get()) {
            throw new RejectedExecutionException("Reference live control lane is shutting down");
        }
        int admitted = activeCalls.incrementAndGet();
        if (admitted > callCapacity) {
            activeCalls.decrementAndGet();
            throw new RejectedExecutionException("Reference live call capacity is full");
        }
        return new CallPermit();
    }

    public int activeCallCount() {
        return activeCalls.get();
    }

    public int activeWorkCount() {
        return activeWork.get();
    }

    private void execute(Runnable command) {
        if (closed.get()) {
            throw new RejectedExecutionException("Reference live control lane is shutting down");
        }
        int work = activeWork.incrementAndGet();
        if (work > workCapacity) {
            activeWork.decrementAndGet();
            throw new RejectedExecutionException("Reference live control work capacity is full");
        }
        AtomicBoolean released = new AtomicBoolean();
        Runnable release = () -> {
            if (released.compareAndSet(false, true)) {
                activeWork.decrementAndGet();
            }
        };
        try {
            executor.execute(() -> {
                try {
                    command.run();
                } finally {
                    release.run();
                }
            });
        } catch (RuntimeException | Error failure) {
            release.run();
            throw failure;
        }
    }

    @Override
    @PreDestroy
    public void close() {
        if (closed.compareAndSet(false, true)) {
            executor.shutdownNow();
        }
    }

    public final class CallPermit implements AutoCloseable {
        private final AtomicBoolean released = new AtomicBoolean();

        private CallPermit() {
        }

        public void execute(Runnable command) {
            if (released.get()) {
                throw new RejectedExecutionException("Live call permit is already released");
            }
            ReferenceLiveControlAdmission.this.execute(command);
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                activeCalls.decrementAndGet();
            }
        }
    }
}
