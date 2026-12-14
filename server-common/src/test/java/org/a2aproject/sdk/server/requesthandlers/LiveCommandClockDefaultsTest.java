package org.a2aproject.sdk.server.requesthandlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.a2aproject.sdk.server.command.LiveCommand;
import org.a2aproject.sdk.server.command.LiveCommandClock;
import org.a2aproject.sdk.server.command.LiveCommandLimits;
import org.a2aproject.sdk.server.command.LiveCommandReply;
import org.a2aproject.sdk.server.command.TransferableSubject;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

/**
 * Focused T03a evidence that the unattested convenience clock default never reports
 * synchronization health: a JVM system UTC reading is not evidence of cluster synchronization.
 * The default keeps its time readings and bounded local timeouts but fails closed for new
 * remote-command admission and suspends time-based eviction, while explicitly injected
 * synchronized clocks keep admitting.
 */
class LiveCommandClockDefaultsTest {

    private static final Instant T0 = Instant.parse("2026-12-15T00:00:00Z");

    @Test
    void systemUtcDefaultRetainsTimeReadingsButNeverReportsSynchronization() {
        LiveCommandClock defaultClock = LiveCommandClock.systemUtc();
        assertFalse(defaultClock.isSynchronized(), "the unattested default never reports health");
        assertFalse(defaultClock.isSynchronized(), "health stays unavailable on repeated reads");
        assertNotNull(defaultClock.utcNow(), "the UTC reading is retained");
        assertTrue(defaultClock.utcNow().isAfter(Instant.EPOCH), "the UTC reading is usable");
        long firstMono = defaultClock.monotonicNanos();
        assertTrue(defaultClock.monotonicNanos() - firstMono >= 0,
                "the monotonic reading for local budgets is retained");
        assertTrue(!defaultClock.uncertaintyBound().isNegative() && !defaultClock.uncertaintyBound().isZero(),
                "the bound stays positive");
        assertTrue(defaultClock.uncertaintyBound().compareTo(Duration.ofSeconds(Long.MAX_VALUE)) < 0,
                "the bound stays finite");
    }

    @Test
    void systemUtcDefaultFailsClosedAtTheOwnerEndpoint() {
        LiveCommandEndpoint endpoint = new LiveCommandEndpoint(LiveCommandClock.systemUtc(),
                LiveCommandLimits.DEFAULTS);
        LiveCommand command = command(Instant.now().plusSeconds(60));
        assertFalse(endpoint.admits(command), "admission fails closed without an authoritative provider");
        AtomicBoolean accepted = new AtomicBoolean();
        LiveCommandReply reply = endpoint.receive("node-ingress", command, ignored -> {
            accepted.set(true);
            throw new RuntimeException("the owner acceptance must not run without clock health");
        });
        assertEquals(LiveCommandReply.Status.REJECTED, reply.status());
        assertEquals(LiveCommandReply.RejectionReason.CLOCK_UNSYNCHRONIZED, reply.rejection());
        assertFalse(accepted.get(), "the owner acceptance never runs without clock health");
        assertEquals(0, endpoint.cacheSize(), "no record is admitted without clock health");
    }

    @Test
    void explicitlyInjectedSynchronizedClockStillAdmits() {
        LiveCommandClock injected = fixedClock(T0, true);
        LiveCommandEndpoint endpoint = new LiveCommandEndpoint(injected, LiveCommandLimits.DEFAULTS);
        LiveCommand command = command(T0.plus(Duration.ofSeconds(60)));
        assertTrue(endpoint.admits(command), "explicitly injected synchronized clocks keep admitting");
        AtomicBoolean accepted = new AtomicBoolean();
        LiveCommandReply reply = endpoint.receive("node-ingress", command, ignored -> {
            accepted.set(true);
            return LiveCommandReply.unknown(ignored, "test placeholder outcome");
        });
        assertTrue(accepted.get(), "the owner acceptance runs with an injected healthy clock");
        assertEquals(LiveCommandReply.Status.UNKNOWN, reply.status());
        assertEquals(1, endpoint.cacheSize(), "the record is admitted with an injected healthy clock");
    }

    private static LiveCommandClock fixedClock(Instant now, boolean synchronizedClock) {
        return new LiveCommandClock() {
            @Override
            public Instant utcNow() {
                return now;
            }

            @Override
            public long monotonicNanos() {
                return 0L;
            }

            @Override
            public boolean isSynchronized() {
                return synchronizedClock;
            }

            @Override
            public Duration uncertaintyBound() {
                return Duration.ofSeconds(1);
            }
        };
    }

    private static LiveCommand command(Instant expiresAt) {
        return new LiveCommand("command-default-clock", "node-owner", 1, "task-1", "task-1-context", null, "1.1",
                new TransferableSubject("alice", Map.of()),
                SendInputParams.builder().message(Message.builder().taskId("task-1").contextId("task-1-context")
                        .messageId("message-1").role(Message.Role.ROLE_USER)
                        .parts(List.of(new TextPart("x"))).build()).build(),
                expiresAt);
    }
}
