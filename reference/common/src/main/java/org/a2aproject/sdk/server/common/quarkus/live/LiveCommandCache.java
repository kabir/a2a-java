package org.a2aproject.sdk.server.common.quarkus.live;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

/**
 * The process-local bounded duplicate cache of one command-route endpoint, keyed by the authenticated sender node
 * and the internal command ID.
 *
 * <p>Before expiry, a duplicate can observe the original in-flight/result record; execution is suppressed and the
 * duplicate waits on the original outcome. The same ID with a different payload is invalid reuse. A duplicate
 * observation never proves noncommit of the original. A completed record is evicted only once
 * {@code ownerUtcNow - S >= expiresAt} so another healthy clock sample can no longer admit the command; while the
 * clock health is unavailable, time-based eviction is suspended and expired records keep their evidence. When the
 * retention budget is full, new commands are refused before reservation.</p>
 *
 * <p>The cache is process-local and supplies no restart-safe deduplication.</p>
 */
final class LiveCommandCache {

    /** One retained record: the command identity, its expiry and its in-flight or completed result. */
    static final class Record {
        private final String digest;
        private final long expiresAtEpochMs;
        private final CompletableFuture<LiveClusterCommandReply> result = new CompletableFuture<>();

        Record(String digest, long expiresAtEpochMs) {
            this.digest = digest;
            this.expiresAtEpochMs = expiresAtEpochMs;
        }

        String digest() {
            return digest;
        }

        long expiresAtEpochMs() {
            return expiresAtEpochMs;
        }

        CompletableFuture<LiveClusterCommandReply> result() {
            return result;
        }

        boolean completed() {
            return result.isDone();
        }
    }

    /** The admission decision for one arriving command. */
    enum Decision {
        /** No record exists; the caller must execute the command and complete the retained record. */
        ADMIT_NEW,
        /** An identical in-flight record exists; the caller must wait on the original result, never re-execute. */
        DUPLICATE_IN_FLIGHT,
        /** An identical completed record exists; the caller must return the recorded original result. */
        DUPLICATE_COMPLETED,
        /** The ID is retained with a different payload. */
        INVALID_REUSE,
        /** The retention budget is full. */
        FULL
    }

    /** The admission outcome: the decision plus the retained record when one exists. */
    record Admission(Decision decision, @Nullable Record record) {
    }

    private final Map<String, Record> records = new ConcurrentHashMap<>();
    private final ReentrantLock admissionLock = new ReentrantLock();
    private final AtomicInteger retained = new AtomicInteger();
    private final int capacity;

    LiveCommandCache(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        this.capacity = capacity;
    }

    int capacity() {
        return capacity;
    }

    int retainedCount() {
        return retained.get();
    }

    /**
     * Admits one command. The key is the authenticated sender and command ID; the digest must be the command's
     * identity digest.
     */
    Admission admit(String senderNodeId, String commandId, String digest, long expiresAtEpochMs) {
        String key = key(senderNodeId, commandId);
        admissionLock.lock();
        try {
            Record existing = records.get(key);
            if (existing != null) {
                if (!existing.digest.equals(digest)) {
                    return new Admission(Decision.INVALID_REUSE, existing);
                }
                return new Admission(existing.completed() ? Decision.DUPLICATE_COMPLETED : Decision.DUPLICATE_IN_FLIGHT,
                        existing);
            }
            if (retained.get() >= capacity) {
                return new Admission(Decision.FULL, null);
            }
            Record created = new Record(digest, expiresAtEpochMs);
            records.put(key, created);
            retained.incrementAndGet();
            return new Admission(Decision.ADMIT_NEW, created);
        } finally {
            admissionLock.unlock();
        }
    }

    /** The retained record for the exact sender and command ID, when one exists (test/inspection seam). */
    @Nullable Record record(String senderNodeId, String commandId) {
        return records.get(key(senderNodeId, commandId));
    }

    /**
     * Evicts completed records whose eviction horizon has been reached: {@code ownerUtcNow - S >= expiresAt}.
     * Eviction is suspended while the clocks are unhealthy. In-flight records are never evicted here; they are
     * bounded by their own command deadline and their settlement completes or the process restarts.
     */
    int evictCompleted(LiveCommandClocks clocks) {
        if (!clocks.healthy()) {
            return 0;
        }
        Instant horizon = clocks.utcNow().minus(clocks.skewBound());
        long horizonMs = horizon.toEpochMilli();
        List<String> removable = new ArrayList<>();
        for (Map.Entry<String, Record> entry : records.entrySet()) {
            Record record = entry.getValue();
            if (record.completed() && record.expiresAtEpochMs <= horizonMs) {
                removable.add(entry.getKey());
            }
        }
        int evicted = 0;
        for (String key : removable) {
            if (records.remove(key) != null) {
                retained.decrementAndGet();
                evicted++;
            }
        }
        return evicted;
    }

    /** Drops one exact record (failed-admission cleanup). */
    void discard(String senderNodeId, String commandId, Record record) {
        if (records.remove(key(senderNodeId, commandId), record)) {
            retained.decrementAndGet();
        }
    }

    /** Runs the supplier only when the clock health currently permits command handling. */
    static <T> T failClosedWhenUnhealthy(LiveCommandClocks clocks, Supplier<T> unavailable, Supplier<T> action) {
        return clocks.healthy() ? action.get() : unavailable.get();
    }

    static boolean expiredForAdmission(LiveCommandClocks clocks, long expiresAtEpochMs) {
        // The owner refuses new admissions at ownerUtcNow + S >= expiresAt; equality counts as expired.
        return clocks.utcNow().plus(clocks.skewBound()).toEpochMilli() >= expiresAtEpochMs;
    }

    static boolean pastEvictionHorizon(LiveCommandClocks clocks, long expiresAtEpochMs) {
        return clocks.utcNow().minus(clocks.skewBound()).toEpochMilli() >= expiresAtEpochMs;
    }

    private static String key(String senderNodeId, String commandId) {
        // Length-prefixed framing: the (sender, command ID) pair maps injectively to one cache key, so no value
        // containing the framing characters of another pair can collide with it.
        String sender = Objects.requireNonNull(senderNodeId);
        String id = Objects.requireNonNull(commandId);
        return sender.getBytes(StandardCharsets.UTF_8).length + ":" + sender
                + id.getBytes(StandardCharsets.UTF_8).length + ":" + id;
    }
}
