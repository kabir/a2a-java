package org.a2aproject.sdk.server.common.quarkus;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Process-wide admission for guarded reference GetTask polls. A direct-handoff pool ensures that
 * admitted polls never queue in front of the reference worker pool.
 */
@Singleton
public final class ReferenceLongPollAdmission implements AutoCloseable {

    public static final int LANE_SLOTS = 16;
    private static final AtomicInteger THREAD_SEQUENCE = new AtomicInteger();

    private final int capacity;
    private final AtomicInteger admitted = new AtomicInteger();
    private final AtomicLong observedDisconnects = new AtomicLong();
    private final ThreadPoolExecutor executor;
    private final AtomicBoolean closed = new AtomicBoolean();

    @Inject
    public ReferenceLongPollAdmission(
            @ConfigProperty(name = "a2a.long-poll.max-waiters", defaultValue = "1024") int configuredMaxWaiters) {
        this(configuredMaxWaiters, LANE_SLOTS);
    }

    ReferenceLongPollAdmission(int configuredMaxWaiters, int laneSlots) {
        if (configuredMaxWaiters <= 0 || laneSlots <= 0) {
            throw new IllegalArgumentException("long-poll admission limits must be positive");
        }
        capacity = Math.min(configuredMaxWaiters, laneSlots);
        executor = new ThreadPoolExecutor(0, laneSlots, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable,
                            "a2a-reference-long-poll-" + THREAD_SEQUENCE.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
    }

    /**
     * Submits one poll if capacity is available. The permit covers the initial authority read,
     * registration, wait and final read, and is released only after the worker exits.
     *
     * @throws RejectedExecutionException when the shared reference lane is full or shutting down
     */
    public void execute(Runnable task) {
        if (closed.get()) {
            throw new RejectedExecutionException("Reference long-poll lane is shutting down");
        }
        int count = admitted.incrementAndGet();
        if (count > capacity) {
            admitted.decrementAndGet();
            throw new CapacityExceededException();
        }
        AtomicBoolean released = new AtomicBoolean();
        Runnable release = () -> {
            if (released.compareAndSet(false, true)) {
                admitted.decrementAndGet();
            }
        };
        try {
            executor.execute(() -> {
                try {
                    task.run();
                } finally {
                    release.run();
                }
            });
        } catch (RuntimeException | Error failure) {
            release.run();
            throw failure;
        }
    }

    public int capacity() {
        return capacity;
    }

    public int admittedCount() {
        return admitted.get();
    }

    /** Records an HTTP close observed by the reference request wrapper; exposed for deterministic diagnostics. */
    public long recordObservedDisconnect() {
        return observedDisconnects.incrementAndGet();
    }

    /** Number of HTTP closes observed by this process reference request wrapper. */
    public long observedDisconnectCount() {
        return observedDisconnects.get();
    }

    @Override
    @PreDestroy
    public void close() {
        if (closed.compareAndSet(false, true)) {
            executor.shutdownNow();
        }
    }

    /** The configured limit rejected a new poll before its worker was admitted. */
    public static final class CapacityExceededException extends RejectedExecutionException {
        private CapacityExceededException() {
            super("Reference long-poll lane is full");
        }
    }
}
