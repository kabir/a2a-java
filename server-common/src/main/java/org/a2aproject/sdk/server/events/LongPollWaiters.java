package org.a2aproject.sdk.server.events;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.tasks.TaskManager;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Registry of Get Task long-poll waiters: a request that carries {@code currentGeneration} waits here until the task's
 * generation is strictly greater, the task is terminal, the finite deadline passes, the call is cancelled or the
 * registry is closed.
 *
 * <h2>No lost wakeup</h2>
 * <p>{@link #poll} reads the task (check), registers a waiter, then reads the task again (recheck) before it waits.
 * A commit that lands before the registration is seen by the recheck; one that lands after it signals the waiter,
 * and a signal that arrives before the wait begins is retained, so the wait returns at once.</p>
 *
 * <h2>Wake sources</h2>
 * <ul>
 *   <li>The node-local committed-batch tap ({@link #onCommittedBatch}, registered with
 *       {@link MainEventBusProcessor#addCommittedBatchListener}). It wakes a waiter of a task whose committed batch
 *       carries a newer generation or is terminal. The tap tolerates batches that arrive out of generation order.</li>
 *   <li>A periodic authority recheck, coalesced per task, that reads the head generation through
 *       {@link PublicationReconciler.AuthorityHead}. It is the only source for a commit made on another node and for a
 *       generation change the tap does not report (a compatibility bootstrap, or a commit with no events). Its bound
 *       is {@link Limits#recheckInterval()} plus {@link Limits#authorityReadDeadline()} plus the scheduler tick.</li>
 * </ul>
 *
 * <h2>Resources</h2>
 * <p>Waiters are bounded by {@link Limits#maxWaiters()} (a further request fails with {@link InternalError}) and each
 * ends at {@link Limits#maxWait()}, where the caller receives the current state. A waiter is unregistered when the
 * wait ends for any reason, including cancellation through the call context and thread interruption. The scheduler
 * thread exists only while a waiter is registered. A reader that does not finish within the authority read deadline is
 * abandoned; a failed read leaves the waiters to their own deadline.</p>
 *
 * <p>The registry never reads authorization or mutates anything: the caller supplies the {@link TaskReader}, which
 * is invoked again on every register and wake so that authorization is enforced on each leg. It creates no
 * mutation, webhook, replication or generation.</p>
 */
public final class LongPollWaiters implements CommittedBatchListener, AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(LongPollWaiters.class);
    private static final long TICK_MILLIS = 250;
    private static final int MAX_CONCURRENT_AUTHORITY_READS = 4;
    private static final int MAX_QUEUED_AUTHORITY_READS = 1024;

    /**
     * Finite long-poll bounds. The values are SDK policy, not protocol requirements.
     *
     * @param maxWait longest time one request waits before it returns the current state
     * @param recheckInterval delay between authority rechecks of a task that has waiters
     * @param authorityReadDeadline maximum wait for one authoritative head read
     * @param maxWaiters maximum number of concurrently registered waiters
     */
    public record Limits(Duration maxWait, Duration recheckInterval, Duration authorityReadDeadline,
            int maxWaiters) {

        /** 30s wait, 5s recheck interval, 5s read deadline and 1024 waiters. */
        public static final Limits DEFAULTS = new Limits(Duration.ofSeconds(30), Duration.ofSeconds(5),
                Duration.ofSeconds(5), 1024);

        public Limits {
            Assert.checkNotNullParam("maxWait", maxWait);
            Assert.checkNotNullParam("recheckInterval", recheckInterval);
            Assert.checkNotNullParam("authorityReadDeadline", authorityReadDeadline);
            if (maxWait.isNegative() || maxWait.isZero() || recheckInterval.isNegative() || recheckInterval.isZero()
                    || authorityReadDeadline.isNegative() || authorityReadDeadline.isZero() || maxWaiters <= 0) {
                throw new IllegalArgumentException("Every long-poll bound must be positive");
            }
            try {
                maxWait.plus(authorityReadDeadline).plusSeconds(1).toNanos();
                recheckInterval.toNanos();
                authorityReadDeadline.toNanos();
            } catch (ArithmeticException overflow) {
                throw new IllegalArgumentException("Long-poll bound exceeds nanosecond range: " + overflow.getMessage(),
                        overflow);
            }
        }
    }

    /** Reads the task for one leg of a long poll, enforcing authorization; throws when it is absent or denied. */
    @FunctionalInterface
    public interface TaskReader {

        Task read() throws A2AError;
    }

    private enum End {
        TIMEOUT, CANCELLED, CLOSED
    }

    private final Limits limits;
    private final PublicationReconciler.AuthorityHead authorityHead;
    private final LongSupplier nanoClock;
    private final @Nullable ScheduledExecutorService externalScheduler;
    private final Object lock = new Object();
    private final Map<String, TaskEntry> tasks = new HashMap<>();
    private int waiterCount;
    private long readTokens;
    private @Nullable ScheduledFuture<?> schedule;
    private @Nullable ScheduledThreadPoolExecutor ownedScheduler;
    private boolean closed;

    /** Creates a registry that rechecks heads through {@code authorityHead} on its own scheduler thread. */
    public LongPollWaiters(Limits limits, PublicationReconciler.AuthorityHead authorityHead) {
        this(limits, authorityHead, System::nanoTime, null);
    }

    LongPollWaiters(Limits limits, PublicationReconciler.AuthorityHead authorityHead, LongSupplier nanoClock,
            @Nullable ScheduledExecutorService scheduler) {
        this.limits = Assert.checkNotNullParam("limits", limits);
        this.authorityHead = Assert.checkNotNullParam("authorityHead", authorityHead);
        this.nanoClock = Assert.checkNotNullParam("nanoClock", nanoClock);
        this.externalScheduler = scheduler;
    }

    /**
     * Creates a registry that rechecks the head from {@code store} on a small bounded reader pool. A store without an
     * atomic head has no canonical generation to wait on, so callers should not long-poll against it.
     */
    public static LongPollWaiters forTaskStore(TaskStore store, Limits limits) {
        return new LongPollWaiters(limits, new StoreAuthorityHead(Assert.checkNotNullParam("store", store)));
    }

    static LongPollWaiters forTaskStore(TaskStore store, Limits limits, LongSupplier nanoClock,
            @Nullable ScheduledExecutorService scheduler) {
        return new LongPollWaiters(limits, new StoreAuthorityHead(Assert.checkNotNullParam("store", store)),
                nanoClock, scheduler);
    }

    /** The bounds this registry enforces. */
    public Limits limits() {
        return limits;
    }

    /** Number of currently registered waiters. */
    public int waiterCount() {
        synchronized (lock) {
            return waiterCount;
        }
    }

    /**
     * Waits until the task generation is strictly greater than {@code currentGeneration}, then returns the task.
     * It returns at once when the task is already newer or terminal, and otherwise at the deadline, on cancellation
     * through {@code context}, or when this registry is closed, with the task state read at that time. Each read is
     * made through {@code reader}, so authorization is enforced on the check, the recheck after registration and
     * every wake. The caller's own store reads are not deadline-bounded (matching plain GetTask behavior), so only the
     * waiting period is bounded.
     *
     * @param taskId the task ID
     * @param currentGeneration the generation the caller already has
     * @param reader reads the task for one leg; it must enforce authorization
     * @param context the call context whose cancel callback ends this wait on disconnect, may be {@code null}
     * @return the task as read last
     * @throws InternalError when the waiter capacity is exhausted, the registry is closed, or the thread is interrupted
     */
    public Task poll(String taskId, long currentGeneration, TaskReader reader, @Nullable ServerCallContext context)
            throws A2AError {
        Assert.checkNotNullParam("taskId", taskId);
        Assert.checkNotNullParam("reader", reader);
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicReference<Waiter> waiterRef = new AtomicReference<>();
        if (context != null) {
            context.setEventConsumerCancelCallback(() -> {
                cancelled.set(true);
                Waiter current = waiterRef.get();
                if (current != null) {
                    current.end(End.CANCELLED);
                }
            });
        }
        Waiter waiter = null;
        try {
            Task task = reader.read();
            if (cancelled.get() || !mustWait(task, currentGeneration)) {
                return task;
            }
            waiter = register(taskId, currentGeneration);
            waiterRef.set(waiter);
            if (cancelled.get()) {
                waiter.end(End.CANCELLED);
            }
            while (true) {
                waiter.rearm();
                task = reader.read();
                if (!mustWait(task, currentGeneration) || waiter.ended()) {
                    return task;
                }
                waiter.await(limits.maxWait().plus(limits.authorityReadDeadline()).plusSeconds(1).toNanos());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InternalError("The long-poll request was interrupted");
        } finally {
            if (context != null) {
                context.setEventConsumerCancelCallback(null);
            }
            if (waiter != null) {
                unregister(waiter);
            }
        }
    }

    /** Whether a caller that has {@code currentGeneration} still has to wait for this state. */
    private static boolean mustWait(Task task, long currentGeneration) {
        return task.generation() <= currentGeneration && !task.status().state().isFinal();
    }

    /**
     * Wakes the waiters of the batch's task that are behind it. Terminal batches wake every waiter of the task. May be
     * called from any thread and never blocks.
     */
    @Override
    public void onCommittedBatch(CommittedTaskBatch batch) {
        signalFor(batch);
    }

    /** Returns the number of waiters signalled. */
    int signalFor(CommittedTaskBatch batch) {
        long newest = batch.snapshot().task().generation();
        for (long generation : batch.generationPositions()) {
            newest = Math.max(newest, generation);
        }
        boolean terminal = batch.isFinal();
        List<Waiter> woken = new ArrayList<>();
        synchronized (lock) {
            TaskEntry entry = tasks.get(batch.taskId());
            if (entry == null) {
                return 0;
            }
            for (Waiter waiter : entry.waiters) {
                if (terminal || waiter.generation < newest) {
                    woken.add(waiter);
                }
            }
        }
        woken.forEach(Waiter::signal);
        return woken.size();
    }

    /**
     * Runs one scheduler pass: ends waiters whose deadline has passed, abandons a head read that is past its
     * deadline, and starts the next coalesced head read of every task that has waiters and is due.
     */
    void tick() {
        long now = nanoClock.getAsLong();
        long intervalNanos = limits.recheckInterval().toNanos();
        long readDeadlineNanos = limits.authorityReadDeadline().toNanos();
        List<Waiter> expired = new ArrayList<>();
        List<Runnable> reads = new ArrayList<>();
        synchronized (lock) {
            for (TaskEntry entry : tasks.values()) {
                for (Waiter waiter : entry.waiters) {
                    if (now - waiter.deadline >= 0) {
                        expired.add(waiter);
                    }
                }
                if (entry.readInFlight && now - entry.readStarted >= readDeadlineNanos) {
                    // The late answer is ignored by its token; the waiters keep to their own deadline.
                    entry.readInFlight = false;
                    entry.nextRead = entry.readStarted + intervalNanos;
                }
                if (!entry.readInFlight && now - entry.nextRead >= 0) {
                    entry.readInFlight = true;
                    entry.readStarted = now;
                    long token = ++readTokens;
                    entry.readToken = token;
                    String taskId = entry.taskId;
                    reads.add(() -> startRead(taskId, token));
                }
            }
        }
        expired.forEach(waiter -> waiter.end(End.TIMEOUT));
        reads.forEach(Runnable::run);
    }

    private void startRead(String taskId, long token) {
        try {
            authorityHead.read(taskId).whenComplete((head, failure) -> readDone(taskId, token, head, failure));
        } catch (RuntimeException failure) {
            readDone(taskId, token, null, failure);
        }
    }

    private void readDone(String taskId, long token, @Nullable OptionalLong head, @Nullable Throwable failure) {
        List<Waiter> woken = new ArrayList<>();
        synchronized (lock) {
            TaskEntry entry = tasks.get(taskId);
            if (entry == null || entry.readToken != token || !entry.readInFlight) {
                return;
            }
            entry.readInFlight = false;
            entry.nextRead = entry.readStarted + limits.recheckInterval().toNanos();
            if (failure != null || head == null) {
                LOGGER.debug("Long-poll authority recheck of task {} failed; waiters keep to their deadline",
                        taskId, failure);
                return;
            }
            for (Waiter waiter : entry.waiters) {
                // An empty head means the task is gone: the caller's next read reports it.
                if (head.isEmpty() || waiter.generation < head.getAsLong()) {
                    woken.add(waiter);
                }
            }
        }
        woken.forEach(Waiter::signal);
    }

    private Waiter register(String taskId, long currentGeneration) throws InternalError {
        synchronized (lock) {
            if (closed) {
                throw new InternalError("Long-poll is not available: the server is shutting down");
            }
            if (waiterCount >= limits.maxWaiters()) {
                throw new InternalError("Too many concurrent long-poll requests; retry later or call GetTask "
                        + "without currentGeneration");
            }
            if (schedule == null) {
                try {
                    startScheduler();
                } catch (RuntimeException failure) {
                    stopScheduler();
                    throw new InternalError("Long-poll is not available: " + failure.getMessage());
                }
            }
            long now = nanoClock.getAsLong();
            Waiter waiter = new Waiter(taskId, currentGeneration, now + limits.maxWait().toNanos());
            tasks.computeIfAbsent(taskId, id -> new TaskEntry(id, now + limits.recheckInterval().toNanos()))
                    .waiters.add(waiter);
            waiterCount++;
            return waiter;
        }
    }

    private void unregister(Waiter waiter) {
        synchronized (lock) {
            TaskEntry entry = tasks.get(waiter.taskId);
            if (entry == null || !entry.waiters.remove(waiter)) {
                return;
            }
            waiterCount--;
            if (entry.waiters.isEmpty()) {
                tasks.remove(waiter.taskId);
            }
            if (waiterCount == 0) {
                stopScheduler();
            }
        }
    }

    private void startScheduler() {
        ScheduledExecutorService scheduler = externalScheduler;
        if (scheduler == null) {
            ScheduledThreadPoolExecutor owned = new ScheduledThreadPoolExecutor(1, daemonThreads("a2a-long-poll"));
            owned.setRemoveOnCancelPolicy(true);
            ownedScheduler = owned;
            scheduler = owned;
        }
        schedule = scheduler.scheduleWithFixedDelay(this::runTick, TICK_MILLIS, TICK_MILLIS, TimeUnit.MILLISECONDS);
    }

    private void runTick() {
        try {
            tick();
        } catch (RuntimeException failure) {
            LOGGER.warn("Long-poll scheduler pass failed", failure);
        }
    }

    private void stopScheduler() {
        ScheduledFuture<?> current = schedule;
        schedule = null;
        if (current != null) {
            current.cancel(false);
        }
        ScheduledThreadPoolExecutor owned = ownedScheduler;
        ownedScheduler = null;
        if (owned != null) {
            owned.shutdownNow();
        }
    }

    /** Ends every waiter and releases the scheduler and the reader pool. Later polls fail. */
    @Override
    public void close() {
        List<Waiter> all = new ArrayList<>();
        synchronized (lock) {
            closed = true;
            tasks.values().forEach(entry -> all.addAll(entry.waiters));
            stopScheduler();
        }
        all.forEach(waiter -> waiter.end(End.CLOSED));
        if (authorityHead instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception failure) {
                LOGGER.debug("Closing the long-poll authority reader failed", failure);
            }
        }
    }

    private static ThreadFactory daemonThreads(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    private static final class TaskEntry {

        private final String taskId;
        private final List<Waiter> waiters = new ArrayList<>();
        private long nextRead;
        private boolean readInFlight;
        private long readStarted;
        private long readToken;

        private TaskEntry(String taskId, long nextRead) {
            this.taskId = taskId;
            this.nextRead = nextRead;
        }
    }

    /** One registered long-poll request. A signal is retained until the owner re-arms, so none is lost. */
    private static final class Waiter {

        private final String taskId;
        private final long generation;
        private final long deadline;
        private boolean signalled;
        private @Nullable End ended;

        private Waiter(String taskId, long generation, long deadline) {
            this.taskId = taskId;
            this.generation = generation;
            this.deadline = deadline;
        }

        synchronized void signal() {
            signalled = true;
            notifyAll();
        }

        synchronized void end(End reason) {
            if (ended == null) {
                ended = reason;
            }
            notifyAll();
        }

        synchronized boolean ended() {
            return ended != null;
        }

        /** Clears a consumed signal; call before the recheck read so a later signal is kept. */
        synchronized void rearm() {
            signalled = false;
        }

        /** Blocks until signalled or ended; a real-time backstop ends the wait if the scheduler never does. */
        synchronized void await(long backstopNanos) throws InterruptedException {
            long remaining = backstopNanos;
            long start = System.nanoTime();
            while (!signalled && ended == null) {
                if (remaining <= 0) {
                    ended = End.TIMEOUT;
                    return;
                }
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
                remaining = backstopNanos - (System.nanoTime() - start);
            }
        }
    }

    /** Reads the head generation on a bounded, idle-releasing reader pool. */
    private static final class StoreAuthorityHead implements PublicationReconciler.AuthorityHead, AutoCloseable {

        private final TaskStore store;
        private final ExecutorService readers;

        private StoreAuthorityHead(TaskStore store) {
            this.store = store;
            ThreadPoolExecutor pool = new ThreadPoolExecutor(MAX_CONCURRENT_AUTHORITY_READS,
                    MAX_CONCURRENT_AUTHORITY_READS, 5, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(MAX_QUEUED_AUTHORITY_READS), daemonThreads("a2a-long-poll-authority-read"));
            pool.allowCoreThreadTimeOut(true);
            this.readers = pool;
        }

        @Override
        public CompletionStage<OptionalLong> read(String taskId) {
            CompletableFuture<OptionalLong> result = new CompletableFuture<>();
            try {
                readers.execute(() -> {
                    if (result.isDone()) {
                        return;
                    }
                    try {
                        Task task = TaskManager.readAuthoritativeTask(store, taskId);
                        result.complete(task == null ? OptionalLong.empty() : OptionalLong.of(task.generation()));
                    } catch (Throwable failure) {
                        result.completeExceptionally(failure);
                    }
                });
            } catch (RejectedExecutionException saturated) {
                result.completeExceptionally(saturated);
            }
            return result;
        }

        @Override
        public void close() {
            readers.shutdownNow();
        }
    }
}
