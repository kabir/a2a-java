package org.a2aproject.sdk.server.command;

import java.time.Duration;
import java.time.Instant;

/**
 * The clock used for cluster live-command expiry, with synchronization health and the validated
 * per-node uncertainty bound {@code S} (proposed initial bound 1 s). Admission fails closed when
 * synchronization health is unavailable, and time-based cache eviction is suspended during that
 * condition. Local transport timeouts use {@link #monotonicNanos()}, which is unaffected by UTC
 * health.
 *
 * <p>A JVM system UTC reading alone does not prove that the node is synchronized with its cluster
 * peers. The {@link #systemUtc()} convenience default therefore <em>never</em> reports
 * synchronization health: it keeps reading UTC and the monotonic clock for local budgets, but it
 * fails closed for new remote-command admission and suspends time-based eviction until a
 * deployment injects a clock backed by an authoritative time-synchronization provider.
 */
public interface LiveCommandClock {

    /** The node's current best estimate of synchronized UTC. */
    Instant utcNow();

    /** A monotonic measure for local budgets and timeouts. */
    long monotonicNanos();

    /** Whether UTC synchronization health is currently available within the bound. */
    boolean isSynchronized();

    /** The validated per-node uncertainty bound {@code S}; new admission requires it to be positive and finite. */
    Duration uncertaintyBound();

    /**
     * The unattested convenience default: the system UTC and monotonic clocks, with synchronization
     * health permanently unavailable. It keeps {@link #utcNow()} and {@link #monotonicNanos()} for
     * local time readings and bounded local timeouts, but it never reports
     * {@link #isSynchronized()}: new remote-command admission fails closed and time-based eviction
     * stays suspended, because a system UTC reading is not evidence of cluster synchronization. A
     * deployment that needs live-command admission must inject a clock backed by an authoritative
     * time-synchronization provider.
     */
    static LiveCommandClock systemUtc() {
        return new LiveCommandClock() {
            @Override
            public Instant utcNow() {
                return Instant.now();
            }

            @Override
            public long monotonicNanos() {
                return System.nanoTime();
            }

            @Override
            public boolean isSynchronized() {
                return false;
            }

            @Override
            public Duration uncertaintyBound() {
                return Duration.ofSeconds(1);
            }
        };
    }
}
