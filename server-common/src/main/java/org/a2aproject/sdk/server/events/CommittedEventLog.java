package org.a2aproject.sdk.server.events;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

/**
 * A bounded, node-local log of the committed task events this node has seen, fed by the committed-batch tap
 * ({@link MainEventBusProcessor#addCommittedBatchListener}), so a cursor observation can replay the events strictly
 * after its cursor instead of starting from a snapshot.
 *
 * <p><b>Node-local, restart means snapshot.</b> The log lives in memory on one node. It is not shared with other nodes
 * (an event committed on another node enters this log only through the replicated committed envelope that node
 * sends) and it is empty after a restart. Whatever the log cannot prove it holds is simply not replayed: the observer
 * gets the current snapshot at its stored generation instead, which is always a valid answer for an unavailable cursor.</p>
 *
 * <p><b>Finite.</b> Per task the log keeps at most {@link Limits#maxEventsPerTask()} events and
 * {@link Limits#maxBytesPerTask()} encoded bytes, drops events older than {@link Limits#retention()}, and evicts the
 * oldest events first. It tracks at most {@link Limits#maxTasks()} tasks and {@link Limits#maxTotalBytes()} encoded
 * bytes overall, least recently used first. Every commit also drops the tasks, starting from the least recently used
 * end, whose events have all expired. A task is forgotten as soon as a terminal batch commits (a finished task cannot be subscribed to). Eviction is deterministic for the
 * injected clock and sizer.</p>
 *
 * <p>Replay is only a read of events that are already committed. It never mutates a task, sends a webhook,
 * replicates, or assigns a generation.</p>
 */
public final class CommittedEventLog implements CommittedBatchListener {

    /**
     * Finite retention bounds. The values are SDK policy, not protocol requirements.
     *
     * @param maxEventsPerTask most events kept for one task
     * @param maxBytesPerTask most encoded bytes kept for one task
     * @param maxTotalBytes most encoded bytes kept across all tasks; the least recently used tasks go first. A value
     *        below {@code maxBytesPerTask} means one large task can evict everything else.
     * @param maxTasks most tasks tracked at once
     * @param retention longest an event is kept; at most {@code Long.MAX_VALUE} nanoseconds (about 292 years)
     */
    public record Limits(int maxEventsPerTask, long maxBytesPerTask, long maxTotalBytes, int maxTasks,
            Duration retention) {

        /** 128 events and 2 MiB per task, 64 MiB in total, 1024 tasks, 10 minutes. */
        public static final Limits DEFAULTS = new Limits(128, 2L * 1024 * 1024, 64L * 1024 * 1024, 1024,
                Duration.ofMinutes(10));

        public Limits {
            Assert.checkNotNullParam("retention", retention);
            if (maxEventsPerTask <= 0 || maxBytesPerTask <= 0 || maxTotalBytes <= 0 || maxTasks <= 0
                    || retention.isNegative() || retention.isZero()) {
                throw new IllegalArgumentException("Every replay log bound must be positive");
            }
            if (retention.compareTo(Duration.ofNanos(Long.MAX_VALUE)) > 0) {
                throw new IllegalArgumentException("The replay log retention must fit in nanoseconds");
            }
        }
    }

    private final Limits limits;
    private final LongSupplier nanoClock;
    private final ToLongFunction<Event> sizer;
    private final Object lock = new Object();
    private final LinkedHashMap<String, TaskLog> tasks = new LinkedHashMap<>(16, 0.75f, true);
    private long totalBytes;

    /** Creates a log with the {@linkplain Limits#DEFAULTS default bounds}. */
    public CommittedEventLog() {
        this(Limits.DEFAULTS);
    }

    /** Creates a log with the given bounds. */
    public CommittedEventLog(Limits limits) {
        this(limits, System::nanoTime, CommittedEventLog::encodedSize);
    }

    CommittedEventLog(Limits limits, LongSupplier nanoClock, ToLongFunction<Event> sizer) {
        this.limits = Assert.checkNotNullParam("limits", limits);
        this.nanoClock = Assert.checkNotNullParam("nanoClock", nanoClock);
        this.sizer = Assert.checkNotNullParam("sizer", sizer);
    }

    @Override
    public void onCommittedBatch(CommittedTaskBatch batch) {
        String taskId = batch.taskId();
        if (batch.isFinal()) {
            synchronized (lock) {
                drop(taskId);
            }
            return;
        }
        List<StreamingEventKind> events = batch.events();
        List<Long> generations = batch.generationPositions();
        long[] bytes = new long[events.size()];
        for (int index = 0; index < bytes.length; index++) {
            bytes[index] = sizer.applyAsLong(events.get(index));
        }
        synchronized (lock) {
            long now = nanoClock.getAsLong();
            TaskLog log = tasks.computeIfAbsent(taskId, id -> new TaskLog());
            for (int index = 0; index < bytes.length; index++) {
                log.put(generations.get(index), new Entry(events.get(index), bytes[index], now));
            }
            log.trim(now);
            if (log.entries.isEmpty()) {
                // Every event was larger than the per-task byte bound, so nothing is retained for this task.
                tasks.remove(taskId);
            }
            sweepExpired(now);
            while (tasks.size() > limits.maxTasks() || totalBytes > limits.maxTotalBytes()) {
                drop(tasks.keySet().iterator().next());
            }
        }
    }

    /** Forgets everything; for a handler that is shutting down. */
    public void clear() {
        synchronized (lock) {
            tasks.clear();
            totalBytes = 0;
        }
    }

    /** Removes {@code taskId} and its bytes. Must hold {@code lock}. */
    private void drop(String taskId) {
        TaskLog removed = tasks.remove(taskId);
        if (removed != null) {
            totalBytes -= removed.bytes;
        }
    }

    /**
     * Drops tasks whose retained events have all expired, starting from the least recently used, so an idle task does
     * not hold memory until something evicts it. Stops at the first task that still holds an event. Must hold {@code lock}.
     */
    private void sweepExpired(long now) {
        Iterator<Map.Entry<String, TaskLog>> eldest = tasks.entrySet().iterator();
        while (eldest.hasNext()) {
            TaskLog log = eldest.next().getValue();
            log.trim(now);
            if (!log.entries.isEmpty()) {
                return;
            }
            eldest.remove();
        }
    }

    /**
     * Completes {@code attachment}, an observation installed with {@link PublicationReconciler#attach} <em>before</em>
     * the authoritative snapshot at generation {@code head} was read, for a client that last saw {@code cursor}.
     *
     * <p>When the cursor is retained, that is {@code cursor == head} or every generation {@code cursor + 1 .. head} is
     * in this log, the observation resumes strictly after the cursor: the retained events are delivered first, then the
     * live ones, with no opening Task and no duplicate. Otherwise (cursor above the head or negative, evicted, never
     * seen by this node, or not fitting the observation's buffer) the observation is completed with the snapshot at
     * {@code head} exactly as {@link PublicationReconciler.Attachment#complete(long)} does.</p>
     *
     * @return {@code true} if the observation resumes after the cursor and the caller must <em>not</em> send the
     *         snapshot; {@code false} if it was completed from the snapshot and the caller must send it first
     */
    public boolean completeAttach(PublicationReconciler.Attachment attachment, long cursor, long head) {
        Assert.checkNotNullParam("attachment", attachment);
        if (cursor < 0 || cursor > head || !(attachment instanceof PublicationReconciler.Observation observation)) {
            attachment.complete(head);
            return false;
        }
        if (cursor == head) {
            attachment.complete(head);
            return true;
        }
        @Nullable List<EventQueueItem> replay = retained(observation.taskId(), cursor, head);
        if (replay == null) {
            attachment.complete(head);
            return false;
        }
        return observation.completeWithReplay(head, replay);
    }

    /**
     * Returns the contiguous retained items for {@code taskId} strictly after {@code cursor} through {@code head},
     * or {@code null} if the task is not tracked, has expired, or does not retain the complete contiguous range.
     */
    @Nullable List<EventQueueItem> retained(String taskId, long cursor, long head) {
        if (cursor < 0 || cursor > head) {
            return null;
        }
        if (cursor == head) {
            return List.of();
        }
        synchronized (lock) {
            TaskLog log = tasks.get(taskId);
            if (log == null) {
                return null;
            }
            log.trim(nanoClock.getAsLong());
            Map<Long, Entry> wanted = log.entries.subMap(cursor + 1, true, head, true);
            if (wanted.size() != head - cursor) {
                return null;
            }
            List<EventQueueItem> items = new ArrayList<>(wanted.size());
            for (Map.Entry<Long, Entry> entry : wanted.entrySet()) {
                items.add(new LocalEventQueueItem(entry.getValue().event, null, false, null, false, false, -1,
                        entry.getKey()));
            }
            return items;
        }
    }

    /** Number of events retained for {@code taskId}; test and diagnostics visibility. */
    public int retainedEvents(String taskId) {
        synchronized (lock) {
            TaskLog log = tasks.get(taskId);
            return log == null ? 0 : log.entries.size();
        }
    }

    /** Encoded bytes retained across all tasks. */
    long retainedBytes() {
        synchronized (lock) {
            return totalBytes;
        }
    }

    int retainedTasks() {
        synchronized (lock) {
            return tasks.size();
        }
    }

    private static long encodedSize(Event event) {
        try {
            return JsonUtil.toJson(event).getBytes(UTF_8).length;
        } catch (Exception encodingFailure) {
            return event.toString().getBytes(UTF_8).length;
        }
    }

    private record Entry(StreamingEventKind event, long bytes, long storedAtNanos) {
    }

    private final class TaskLog {

        private final TreeMap<Long, Entry> entries = new TreeMap<>();
        private long bytes;

        private void put(long generation, Entry entry) {
            Entry replaced = entries.put(generation, entry);
            if (replaced != null) {
                bytes -= replaced.bytes;
                totalBytes -= replaced.bytes;
            }
            bytes += entry.bytes;
            totalBytes += entry.bytes;
        }

        /** Drops expired events, then the oldest ones until the per-task bounds hold. */
        private void trim(long now) {
            long retentionNanos = limits.retention().toNanos();
            while (!entries.isEmpty() && (entries.size() > limits.maxEventsPerTask()
                    || bytes > limits.maxBytesPerTask()
                    || now - entries.firstEntry().getValue().storedAtNanos >= retentionNanos)) {
                long evicted = entries.pollFirstEntry().getValue().bytes;
                bytes -= evicted;
                totalBytes -= evicted;
            }
        }
    }
}
