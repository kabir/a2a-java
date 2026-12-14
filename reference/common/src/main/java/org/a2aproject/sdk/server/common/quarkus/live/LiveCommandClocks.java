package org.a2aproject.sdk.server.common.quarkus.live;

import java.time.Duration;
import java.time.Instant;

/**
 * The clocks of one command-route endpoint. UTC (the clock used for command expiry) and the monotonic clock (the
 * clock used for local transport timeouts) are deliberately separate: a UTC sample decides absolute expiry, while a
 * monotonic sample bounds local waits so a wall-clock jump can neither stretch nor shrink a bounded lane.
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

    /** Production clocks: system UTC, system monotonic, fixed configured bound, always healthy. */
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
                return true;
            }

            @Override
            public String toString() {
                return "LiveCommandClocks[system, sampledAt=" + sampled + ", mono=" + mono + "]";
            }
        };
    }
}
