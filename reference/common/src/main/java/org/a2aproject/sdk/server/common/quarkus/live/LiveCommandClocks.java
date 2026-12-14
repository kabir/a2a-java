package org.a2aproject.sdk.server.common.quarkus.live;

import java.time.Duration;
import java.time.Instant;

/**
 * The clocks of one command-route endpoint. UTC (the clock used for command expiry) and the monotonic clock (the
 * clock used for local transport timeouts) are deliberately separate: a UTC sample decides absolute expiry, while a
 * monotonic sample bounds local waits so a wall-clock jump can neither stretch nor shrink a bounded lane.
 *
 * <p>A JVM system UTC reading alone does not prove that the node is synchronized with its cluster peers. The
 * {@link #system(Duration)} convenience default therefore <em>never</em> reports health: it keeps reading UTC and
 * the monotonic clock for local time readings and bounded local timeouts, but new remote-command admission fails
 * closed and time-based eviction stays suspended until a deployment supplies clocks backed by an authoritative
 * time-synchronization provider.
 */
public interface LiveCommandClocks {

    /** The current UTC instant used for command expiry admission and cache eviction. */
    Instant utcNow();

    /** The current monotonic sample in nanoseconds used for local lane and transport timeouts. */
    long monotonicNanos();

    /** The validated per-node clock-uncertainty bound {@code S}. */
    Duration skewBound();

    /**
     * Whether the UTC clock's synchronization health is currently within {@link #skewBound()}. When this is
     * {@code false}, new commands fail closed, time-based cache eviction is suspended, and expired rejections keep
     * the recorded evidence until health returns.
     */
    boolean healthy();

    /**
     * The unattested convenience default: the system UTC and monotonic clocks with the configured bound, with
     * synchronization health permanently unavailable. It keeps {@link #utcNow()} and {@link #monotonicNanos()} for
     * local time readings and bounded local timeouts, but it never reports {@link #healthy()}: new command
     * admission fails closed and time-based eviction stays suspended, because a system UTC reading is not evidence
     * of cluster synchronization. A deployment that needs live-command admission must supply clocks backed by an
     * authoritative time-synchronization provider.
     */
    static LiveCommandClocks system(Duration skewBound) {
        Instant sampled = Instant.now();
        long mono = System.nanoTime();
        return new LiveCommandClocks() {
            @Override
            public Instant utcNow() {
                return Instant.now();
            }

            @Override
            public long monotonicNanos() {
                return System.nanoTime();
            }

            @Override
            public Duration skewBound() {
                return skewBound;
            }

            @Override
            public boolean healthy() {
                return false;
            }

            @Override
            public String toString() {
                return "LiveCommandClocks[system-unsynchronized, sampledAt=" + sampled + ", mono=" + mono + "]";
            }
        };
    }
}
