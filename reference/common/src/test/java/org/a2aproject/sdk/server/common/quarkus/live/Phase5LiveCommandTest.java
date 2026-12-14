package org.a2aproject.sdk.server.common.quarkus.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.vertx.core.Vertx;

/**
 * Phase 5 (T03a) focused evidence for the private HTTPS command route: authenticated node identity via mutual TLS,
 * immutable absolute expiry with the per-node skew bound at both clock edges, bounded duplicate suppression with a
 * safe eviction horizon, bounded inbound and outbound lanes that stay independent, fail-closed clock health and
 * loss-after-dispatch uncertainty. Everything runs in-process against a real Vert.x TLS listener; nothing here uses
 * a mock transport.
 */
class Phase5LiveCommandTest {

    /** Controllable clocks: deterministic UTC and monotonic samples, controllable health. */
    static final class MutableClocks implements LiveCommandClocks {
        volatile Instant utc = Instant.parse("2026-12-14T12:00:00Z");
        volatile long mono = 1_000_000_000L;
        final Duration skew = Duration.ofSeconds(1);
        volatile boolean healthy = true;

        void advanceUtc(Duration by) {
            utc = utc.plus(by);
        }

        void resetUtc() {
            utc = Instant.parse("2026-12-14T12:00:00Z");
            healthy = true;
        }

        @Override
        public Instant utcNow() {
            return utc;
        }

        @Override
        public long monotonicNanos() {
            return mono;
        }

        @Override
        public Duration skewBound() {
            return skew;
        }

        @Override
        public boolean healthy() {
            return healthy;
        }
    }

    static final String PASSWORD = "live-command-fixture";

    static Vertx vertx;
    static MutableClocks clocks;
    static Path nodeAKeystore;
    static Path nodeBKeystore;
    static Path rogueKeystore;
    static Path sharedTruststore;
    static String fingerprintA;
    static String fingerprintB;
    static LiveCommandRoute route;
    static LiveCommandSender senderOnB;
    static LiveCommandSender rogueSender;

    /** Command IDs handed to the owner handler, in arrival order. */
    static final ConcurrentLinkedQueue<String> executed = new ConcurrentLinkedQueue<>();
    static volatile CountDownLatch handlerGate;

    @TempDir
    static Path work;

    @BeforeAll
    static void startTopology() throws Exception {
        vertx = Vertx.vertx();
        clocks = new MutableClocks();
        nodeAKeystore = keystore("nodeA");
        nodeBKeystore = keystore("nodeB");
        rogueKeystore = keystore("rogue");
        fingerprintA = fingerprint(nodeAKeystore);
        fingerprintB = fingerprint(nodeBKeystore);
        sharedTruststore = truststore();
        route = startRoute(0, 16, 64);
        senderOnB = sender(LiveCommandSender.DEFAULT_OUTBOUND_LANE_PERMITS, "nodeB", nodeBKeystore, route);
        rogueSender = sender(4, "rogue", rogueKeystore, route);
    }

    @AfterAll
    static void stopTopology() {
        if (route != null) {
            route.close();
        }
        if (vertx != null) {
            vertx.close();
        }
    }

    @AfterEach
    void resetState() {
        handlerGate = null;
        clocks.resetUtc();
    }

    static LiveCommandRoute startRoute(int port, int lane, int cacheCapacity) throws IOException {
        return startRoute(port, lane, cacheCapacity, LiveCommandRoute.DEFAULT_MAX_BODY_BYTES,
                LiveCommandRoute.DEFAULT_OWNER_REPLY_WAIT);
    }

    static LiveCommandRoute startRoute(int port, int lane, int cacheCapacity, LiveCommandClocks routeClocks)
            throws IOException {
        return LiveCommandRoute.start(vertx, new LiveCommandRoute.Config("nodeA", "localhost", port, nodeAKeystore,
                PASSWORD, sharedTruststore, PASSWORD, Map.of(fingerprintA, "nodeA", fingerprintB, "nodeB"), lane,
                cacheCapacity, LiveCommandRoute.DEFAULT_MAX_BODY_BYTES, LiveCommandRoute.DEFAULT_OWNER_REPLY_WAIT),
                routeClocks, command -> {
                    executed.add(command.commandId());
                    if (handlerGate != null) {
                        handlerGate.await();
                    }
                    return LiveClusterCommandReply.committed(command.commandId(), command.ownerEpoch(),
                            "{\"id\":\"task-1\"}", command.ownerEpoch() * 10, command.ownerEpoch() * 10 + 1);
                });
    }

    static LiveCommandRoute startRoute(int port, int lane, int cacheCapacity, int maxBodyBytes,
            Duration ownerReplyWait) throws IOException {
        return LiveCommandRoute.start(vertx, new LiveCommandRoute.Config("nodeA", "localhost", port, nodeAKeystore,
                PASSWORD, sharedTruststore, PASSWORD, Map.of(fingerprintA, "nodeA", fingerprintB, "nodeB"), lane,
                cacheCapacity, maxBodyBytes, ownerReplyWait), clocks, command -> {
            executed.add(command.commandId());
            if (handlerGate != null) {
                handlerGate.await();
            }
            return LiveClusterCommandReply.committed(command.commandId(), command.ownerEpoch(), "{\"id\":\"task-1\"}",
                    command.ownerEpoch() * 10, command.ownerEpoch() * 10 + 1);
        });
    }

    static LiveCommandSender sender(int outboundPermits, String localNodeId, Path keystore, LiveCommandRoute target)
            throws IOException {
        return sender(outboundPermits, localNodeId, keystore, target, clocks);
    }

    static LiveCommandSender sender(int outboundPermits, String localNodeId, Path keystore, LiveCommandRoute target,
            LiveCommandClocks senderClocks) throws IOException {
        return new LiveCommandSender(new LiveCommandSender.Config(localNodeId,
                Map.of("nodeA", URI.create("https://localhost:" + target.actualPort()), "nodeB",
                        URI.create("https://localhost:" + target.actualPort())),
                keystore, PASSWORD, sharedTruststore, PASSWORD, outboundPermits), senderClocks);
    }

    static LiveCommandSender.Outcome send(LiveCommandSender sender, String commandId, long epoch, String inputJson,
            Duration budget) {
        return sender.send(commandId,
                new LiveCommandSender.Dispatch("nodeA", epoch, "tenant-1", "1.1", "task-1", "ctx-1",
                        "authorized-subject", inputJson),
                budget, Duration.ofSeconds(15));
    }

    // ---- committed reply tied to the command ----

    @Test
    void committedReplyIsTiedToTheExactCommandAndEpoch() {
        LiveCommandSender.Outcome outcome = send(senderOnB, "cmd-committed", 3, "{\"text\":\"hi\"}",
                Duration.ofSeconds(10));
        assertTrue(outcome.dispatched(), String.valueOf(outcome.notDispatchedDetail()));
        LiveClusterCommandReply reply = outcome.reply();
        assertEquals(LiveClusterCommandReply.Status.COMMITTED, reply.status());
        assertEquals("cmd-committed", reply.commandId());
        assertEquals(3L, reply.ownerEpoch());
        assertEquals(30L, reply.firstGeneration());
        assertEquals(31L, reply.lastGeneration());
        assertEquals("{\"id\":\"task-1\"}", reply.taskJson());
    }

    // ---- duplicate suppression ----

    @Test
    void duplicateInFlightIsSuppressedAndObservesTheOriginalResult() throws Exception {
        handlerGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<LiveCommandSender.Outcome> first = CompletableFuture.supplyAsync(
                    () -> send(senderOnB, "cmd-dup-inflight", 2, "{\"text\":\"a\"}", Duration.ofSeconds(10)), pool);
            awaitExecutionStarted("cmd-dup-inflight");
            CompletableFuture<LiveCommandSender.Outcome> duplicate = CompletableFuture.supplyAsync(
                    () -> send(senderOnB, "cmd-dup-inflight", 2, "{\"text\":\"a\"}", Duration.ofSeconds(10)), pool);
            Thread.sleep(300);
            handlerGate.countDown();
            LiveCommandSender.Outcome firstOutcome = first.get(20, TimeUnit.SECONDS);
            LiveCommandSender.Outcome duplicateOutcome = duplicate.get(20, TimeUnit.SECONDS);
            assertTrue(firstOutcome.dispatched() && duplicateOutcome.dispatched());            assertEquals(LiveClusterCommandReply.Status.COMMITTED, firstOutcome.reply().status());
            // The duplicate observes the original result; it never proves noncommit and never re-executes.
            assertEquals(firstOutcome.reply().status(), duplicateOutcome.reply().status());
            assertEquals(firstOutcome.reply().lastGeneration(), duplicateOutcome.reply().lastGeneration());
            assertEquals(1, executionsOf("cmd-dup-inflight"), "duplicate suppressed execution");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void duplicateAfterCompletionReturnsTheRecordedResultWithoutNewExecution() {
        send(senderOnB, "cmd-dup-done", 1, "{\"text\":\"b\"}", Duration.ofSeconds(10));
        LiveCommandSender.Outcome duplicate = send(senderOnB, "cmd-dup-done", 1, "{\"text\":\"b\"}",
                Duration.ofSeconds(10));
        assertTrue(duplicate.dispatched());
        assertEquals(LiveClusterCommandReply.Status.COMMITTED, duplicate.reply().status());
        assertEquals(1, executionsOf("cmd-dup-done"));
    }

    @Test
    void sameIdWithDifferentPayloadIsInvalidReuse() {
        send(senderOnB, "cmd-reuse", 1, "{\"text\":\"first\"}", Duration.ofSeconds(10));
        LiveCommandSender.Outcome reuse = send(senderOnB, "cmd-reuse", 1, "{\"text\":\"changed\"}",
                Duration.ofSeconds(10));
        assertTrue(reuse.dispatched());
        assertEquals(LiveClusterCommandReply.Status.INVALID, reuse.reply().status());
        assertEquals(1, executionsOf("cmd-reuse"));
    }

    // ---- expiry and clock skew ----

    @Test
    void commandExpiredAtAdmissionIsRejectedBeforeReservationOrMutation() throws Exception {
        // Ingress budget already smaller than the skew bound: never dispatched.
        LiveCommandSender.Outcome exhausted = send(senderOnB, "cmd-tiny", 1, "{\"text\":\"x\"}",
                Duration.ofMillis(500));
        assertFalse(exhausted.dispatched(), String.valueOf(exhausted.notDispatchedDetail()));

        // An expiry in the past is refused before cache admission, mailbox reservation or mutation.
        LiveClusterCommand expired = command("cmd-expired", 1, "{\"text\":\"x\"}",
                clocks.utcNow().minusSeconds(1).toEpochMilli());
        LiveClusterCommandReply rejected = rawSend(expired);
        assertEquals(LiveClusterCommandReply.Status.EXPIRED, rejected.status());
        assertEquals(0, executionsOf("cmd-expired"));
        assertNull(route.cache().record("nodeB", "cmd-expired"), "no cache record for expired command");

        // At the exact admission boundary (ownerUtcNow + S == expiresAt) the command counts as expired.
        LiveClusterCommand boundary = command("cmd-boundary", 1, "{\"text\":\"x\"}",
                clocks.utcNow().plus(clocks.skewBound()).toEpochMilli());
        assertEquals(LiveClusterCommandReply.Status.EXPIRED, rawSend(boundary).status());
        assertEquals(0, executionsOf("cmd-boundary"));
    }

    @Test
    void evictedExpiredRecordStillRejectsItsIdenticalDelayedCopyAtBothClockEdges() throws Exception {
        clocks.utc = Instant.parse("2026-12-14T13:00:00Z");
        // Short command lifetime: expiresAt = ingressUtcNow + (10s budget - 1s skew).
        long mintedAtMs = clocks.utcNow().toEpochMilli();
        LiveCommandSender.Outcome first = send(senderOnB, "cmd-evict", 4, "{\"text\":\"e\"}", Duration.ofSeconds(10));
        assertTrue(first.dispatched());
        assertEquals(LiveClusterCommandReply.Status.COMMITTED, first.reply().status());
        long expiresAt = mintedAtMs + 9_000;
        // The delayed copy carries the identical payload and the original immutable expiry.
        LiveClusterCommand delayed = command("cmd-evict", 4, "{\"text\":\"e\"}", expiresAt);

        // Before eviction, a duplicate still observes the recorded result.
        assertEquals(LiveClusterCommandReply.Status.COMMITTED, rawSend(delayed).status());

        // Reach the safe eviction threshold: ownerUtcNow - S >= expiresAt.
        clocks.utc = Instant.ofEpochMilli(expiresAt).plus(clocks.skewBound());
        route.cache().evictCompleted(clocks);
        assertNull(route.cache().record("nodeB", "cmd-evict"), "record evicted at the safe threshold");

        // The identical delayed copy is rejected with no new record, execution or mutation...
        assertEquals(LiveClusterCommandReply.Status.EXPIRED, rawSend(delayed).status());

        // ...even after moving the receiving clock to the slow edge of the allowed bound.
        clocks.utc = Instant.ofEpochMilli(expiresAt).minus(clocks.skewBound()).plusMillis(1);
        assertEquals(LiveClusterCommandReply.Status.EXPIRED, rawSend(delayed).status());
        assertEquals(1, executionsOf("cmd-evict"), "the delayed copy never executed");
        assertNull(route.cache().record("nodeB", "cmd-evict"), "the rejection left no cache entry");
    }

    @Test
    void waitingPastExpiryBeforeMutationRejectsWithoutExecuting() throws Exception {
        // Fill the inbound lane with blocked executions so the next command waits for its permit.
        handlerGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(17);
        try {
            List<CompletableFuture<LiveCommandSender.Outcome>> blocked = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                final int index = i;
                blocked.add(CompletableFuture.supplyAsync(() -> send(senderOnB, "cmd-lane-" + index, 1,
                        "{\"text\":\"lane\"}", Duration.ofSeconds(60)), pool));
            }
            awaitExecutionStarted("cmd-lane-0");
            // Every lane command must hold its permit before the waiting command is dispatched:
            // otherwise it could slip straight through admission before the clock advances.
            for (int i = 1; i < 16; i++) {
                awaitExecutionStarted("cmd-lane-" + i);
            }
            // This command is admitted by the cache but must wait for an inbound-lane permit.
            CompletableFuture<LiveCommandSender.Outcome> waiting = CompletableFuture.supplyAsync(
                    () -> send(senderOnB, "cmd-wait", 1, "{\"text\":\"wait\"}", Duration.ofSeconds(60)), pool);
            Thread.sleep(500);
            // The command expires while it waits for the permit.
            clocks.advanceUtc(Duration.ofMinutes(1));
            handlerGate.countDown();
            LiveCommandSender.Outcome outcome = waiting.get(90, TimeUnit.SECONDS);
            assertTrue(outcome.dispatched());
            assertEquals(LiveClusterCommandReply.Status.EXPIRED, outcome.reply().status());
            assertEquals(0, executionsOf("cmd-wait"), "the expired command was never handed to the owner handler");
            // The 16 admitted commands finish after the expiry: an admitted write holds the lane through completion.
            for (CompletableFuture<LiveCommandSender.Outcome> held : blocked) {
                LiveCommandSender.Outcome laneOutcome = held.get(90, TimeUnit.SECONDS);
                assertTrue(laneOutcome.dispatched());
                assertEquals(LiveClusterCommandReply.Status.COMMITTED, laneOutcome.reply().status());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- clock health ----

    @Test
    void unattestedSystemDefaultClocksFailClosedForAdmissionAndSuspendEviction() throws Exception {
        LiveCommandClocks systemDefaults = LiveCommandClocks.system(Duration.ofSeconds(1));
        // The default never reports health: a system UTC reading is not evidence of synchronization.
        assertFalse(systemDefaults.healthy());
        // The time readings and the configured bound are retained for local budgets and bounded timeouts.
        assertNotNull(systemDefaults.utcNow());
        long mono = systemDefaults.monotonicNanos();
        assertTrue(systemDefaults.monotonicNanos() - mono >= 0, "the monotonic reading is retained");
        assertEquals(Duration.ofSeconds(1), systemDefaults.skewBound());
        try (LiveCommandRoute closedRoute = startRoute(0, 4, 8, systemDefaults);
                LiveCommandSender closedSender = sender(4, "nodeB", nodeBKeystore, closedRoute, systemDefaults)) {
            // A sender built on the default fails closed for new commands before any dispatch.
            LiveCommandSender.Outcome declined = closedSender.send("cmd-system-default",
                    new LiveCommandSender.Dispatch("nodeA", 1, "tenant-1", "1.1", "task-1", "ctx-1",
                            "authorized-subject", "{\"text\":\"sd\"}"), Duration.ofSeconds(10),
                    Duration.ofSeconds(15));
            assertFalse(declined.dispatched(), String.valueOf(declined.notDispatchedDetail()));
            assertTrue(declined.notDispatchedDetail().contains("clock synchronization health is unavailable"));
            // The route fails closed independently of the sender's local decision.
            AtomicBoolean routeClosed = new AtomicBoolean();
            closedRoute.handle(command("cmd-system-default-route", 1, "{\"text\":\"sd\"}",
                    clocks.utcNow().plusSeconds(30).toEpochMilli()).toJson(), fingerprintB,
                    reply -> routeClosed.set(reply.status() == LiveClusterCommandReply.Status.UNAVAILABLE));
            assertTrue(routeClosed.get(), "the route fails closed on the unattested default clocks");
            assertEquals(0, executionsOf("cmd-system-default-route"));
        }
        // Time-based eviction is suspended on the default clocks: the completed record is retained.
        send(senderOnB, "cmd-system-default-evict", 1, "{\"text\":\"ev\"}", Duration.ofSeconds(10));
        clocks.advanceUtc(Duration.ofDays(1));
        assertEquals(0, route.cache().evictCompleted(systemDefaults));
        assertNotNull(route.cache().record("nodeB", "cmd-system-default-evict"));
        // The explicitly injected healthy clocks still evict at the safe horizon.
        route.cache().evictCompleted(clocks);
        assertNull(route.cache().record("nodeB", "cmd-system-default-evict"));
    }

    @Test
    void unhealthyClocksFailClosedAndSuspendEviction() throws Exception {
        send(senderOnB, "cmd-health", 1, "{\"text\":\"h\"}", Duration.ofSeconds(10));
        clocks.healthy = false;
        // The sender fails closed for new commands.
        LiveCommandSender.Outcome closed = send(senderOnB, "cmd-health-2", 1, "{\"text\":\"h2\"}",
                Duration.ofSeconds(10));
        assertFalse(closed.dispatched(), String.valueOf(closed.notDispatchedDetail()));
        // The route fails closed independently of the sender's local decision.
        AtomicBoolean routeClosed = new AtomicBoolean();
        route.handle(command("cmd-health-3", 1, "{\"text\":\"h3\"}",
                clocks.utcNow().plusSeconds(30).toEpochMilli()).toJson(), fingerprintB,
                reply -> routeClosed.set(reply.status() == LiveClusterCommandReply.Status.UNAVAILABLE));
        assertTrue(routeClosed.get(), "the route fails closed while clock health is unavailable");
        assertEquals(0, executionsOf("cmd-health-3"));
        // Eviction is suspended while unhealthy: the completed record is retained past its horizon.
        clocks.advanceUtc(Duration.ofDays(1));
        assertEquals(0, route.cache().evictCompleted(clocks));
        assertNotNull(route.cache().record("nodeB", "cmd-health"));
        clocks.healthy = true;
        route.cache().evictCompleted(clocks);
        assertNull(route.cache().record("nodeB", "cmd-health"));
    }

    // ---- bounded lanes ----

    @Test
    void cacheFullDeclinesNewCommandsBeforeReservation() throws Exception {
        try (LiveCommandRoute small = startRoute(0, 4, 2); LiveCommandSender smallSender = sender(4, "nodeB",
                nodeBKeystore, small)) {
            LiveCommandSender.Outcome one = smallSender.send("cmd-full-1",
                    new LiveCommandSender.Dispatch("nodeA", 1, "tenant-1", "1.1", "task-1", "ctx-1",
                            "authorized-subject", "{\"text\":\"1\"}"), Duration.ofSeconds(10),
                    Duration.ofSeconds(15));
            LiveCommandSender.Outcome two = smallSender.send("cmd-full-2",
                    new LiveCommandSender.Dispatch("nodeA", 1, "tenant-1", "1.1", "task-1", "ctx-1",
                            "authorized-subject", "{\"text\":\"2\"}"), Duration.ofSeconds(10),
                    Duration.ofSeconds(15));
            assertTrue(one.dispatched() && two.dispatched());
            LiveCommandSender.Outcome three = smallSender.send("cmd-full-3",
                    new LiveCommandSender.Dispatch("nodeA", 1, "tenant-1", "1.1", "task-1", "ctx-1",
                            "authorized-subject", "{\"text\":\"3\"}"), Duration.ofSeconds(10),
                    Duration.ofSeconds(15));
            assertTrue(three.dispatched());
            assertEquals(LiveClusterCommandReply.Status.UNAVAILABLE, three.reply().status());
            assertEquals(0, executionsOf("cmd-full-3"));
        }
    }

    @Test
    void saturatedOutboundLaneIsIndependentOfTheReceivingLane() throws Exception {
        assertEquals(16, LiveCommandSender.DEFAULT_OUTBOUND_LANE_PERMITS);
        assertEquals(16, senderOnB.outboundLane().availablePermits(), "outbound lane starts free");
        // Hold the whole outbound budget: the next dispatch declines locally without touching the peer.
        for (int i = 0; i < LiveCommandSender.DEFAULT_OUTBOUND_LANE_PERMITS; i++) {
            senderOnB.outboundLane().acquire();
        }
        LiveCommandSender.Outcome declined = send(senderOnB, "cmd-outbound", 1, "{\"text\":\"o\"}",
                Duration.ofSeconds(10));
        assertFalse(declined.dispatched());
        assertTrue(declined.notDispatchedDetail().contains("outbound command lane is saturated"));
        // The peer's inbound lane is untouched and still admits direct work.
        AtomicBoolean done = new AtomicBoolean();
        route.handle(command("cmd-direct", 1, "{\"text\":\"d\"}",
                clocks.utcNow().plusSeconds(30).toEpochMilli()).toJson(), fingerprintB,
                reply -> done.set(reply.status() == LiveClusterCommandReply.Status.COMMITTED));
        assertTrue(done.get(), "the receiving lane still admits while the outbound lane is saturated");
        for (int i = 0; i < LiveCommandSender.DEFAULT_OUTBOUND_LANE_PERMITS; i++) {
            senderOnB.outboundLane().release();
        }
    }

    // ---- identity and routing ----

    @Test
    void senderIdentityMustMatchTheTlsPeer() throws Exception {
        // nodeB's certificate, but the command claims nodeA: rejected as invalid before any execution.
        LiveClusterCommand forged = LiveClusterCommand.mint("cmd-forged", "nodeA", "nodeA", 1, "tenant-1", "1.1",
                "task-1", "ctx-1", "authorized-subject", "{\"text\":\"f\"}",
                clocks.utcNow().plusSeconds(30).toEpochMilli());
        assertEquals(LiveClusterCommandReply.Status.INVALID, directHandle(forged, fingerprintB).status());
        assertEquals(0, executionsOf("cmd-forged"));

        // An untrusted certificate cannot complete the mutual-TLS handshake: the exchange stays unknown, never a
        // fabricated reply.
        LiveCommandSender.Outcome refused = rogueSender.send("cmd-rogue",
                new LiveCommandSender.Dispatch("nodeA", 1, "tenant-1", "1.1", "task-1", "ctx-1", "authorized-subject",
                        "{\"text\":\"r\"}"),
                Duration.ofSeconds(30), Duration.ofSeconds(5));
        assertTrue(refused.dispatched(), "the TLS failure surfaces as bounded uncertainty, not silence");
        assertEquals(LiveClusterCommandReply.Status.UNKNOWN, refused.reply().status());
        assertEquals(0, executionsOf("cmd-rogue"));
    }

    @Test
    void wrongIntendedOwnerIsRejected() {
        LiveCommandSender.Outcome wrongOwner = senderOnB.send("cmd-wrong-owner",
                new LiveCommandSender.Dispatch("nodeB", 1, "tenant-1", "1.1", "task-1", "ctx-1", "authorized-subject",
                        "{\"text\":\"w\"}"),
                Duration.ofSeconds(10), Duration.ofSeconds(15));
        assertTrue(wrongOwner.dispatched(), String.valueOf(wrongOwner.notDispatchedDetail()));
        assertEquals(LiveClusterCommandReply.Status.REJECTED, wrongOwner.reply().status());
        assertEquals(0, executionsOf("cmd-wrong-owner"));
    }

    @Test
    void malformedBodyIsInvalid() throws Exception {
        AtomicBoolean invalid = new AtomicBoolean();
        route.handle("not a command", fingerprintB,
                reply -> invalid.set(reply.status() == LiveClusterCommandReply.Status.INVALID));
        assertTrue(invalid.get());
    }

    @Test
    void lostExchangeAfterDispatchStaysUnknown() throws Exception {
        int silentPort = freePort();
        try (ServerSocket silent = new ServerSocket(silentPort)) {
            LiveCommandSender toSilent = new LiveCommandSender(new LiveCommandSender.Config("nodeB",
                    Map.of("nodeA", URI.create("https://localhost:" + silentPort)), nodeBKeystore, PASSWORD,
                    sharedTruststore, PASSWORD, 4), clocks);
            LiveCommandSender.Outcome lost = toSilent.send("cmd-lost",
                    new LiveCommandSender.Dispatch("nodeA", 1, "tenant-1", "1.1", "task-1", "ctx-1",
                            "authorized-subject", "{\"text\":\"l\"}"),
                    Duration.ofSeconds(30), Duration.ofMillis(500));
            assertTrue(lost.dispatched());
            assertEquals(LiveClusterCommandReply.Status.UNKNOWN, lost.reply().status());
            // No automatic retransmit follows an ambiguous dispatch.
        }
    }

    // ---- unambiguous canonical encoding ----

    @Test
    void digestEncodingIsInjectiveAcrossFieldBoundaries() {
        long expiresAt = clocks.utcNow().plusSeconds(60).toEpochMilli();
        // Under the former \u0001 delimiter framing these two payloads shared one canonical string.
        LiveClusterCommand first = LiveClusterCommand.mint("cmd-frame", "nodeB", "nodeA", 1, "tenant-1", "1.1",
                "task\u0001ctx", "", "authorized-subject", "{\"text\":\"a\"}", expiresAt);
        LiveClusterCommand second = LiveClusterCommand.mint("cmd-frame", "nodeB", "nodeA", 1, "tenant-1", "1.1",
                "task", "ctx\u0001", "authorized-subject", "{\"text\":\"a\"}", expiresAt);
        assertNotEquals(first.digest(), second.digest());
        assertTrue(first.digestMatches());
        assertTrue(second.digestMatches());
    }

    @Test
    void cacheKeySeparatesSenderCommandPairsContainingTheFramingCharacters() {
        LiveCommandCache cache = new LiveCommandCache(4);
        long expiresAt = clocks.utcNow().plusSeconds(60).toEpochMilli();
        String digestOne = LiveClusterCommand.sha256Hex("one");
        String digestTwo = LiveClusterCommand.sha256Hex("two");
        assertEquals(LiveCommandCache.Decision.ADMIT_NEW,
                cache.admit("node\u0000B", "cmd-key", digestOne, expiresAt).decision());
        // Under the former \u0000 join these two pairs shared one cache key.
        assertEquals(LiveCommandCache.Decision.ADMIT_NEW,
                cache.admit("node", "B\u0000cmd-key", digestTwo, expiresAt).decision());
        // The exact original pair is still recognized against its own record.
        assertEquals(LiveCommandCache.Decision.DUPLICATE_IN_FLIGHT,
                cache.admit("node\u0000B", "cmd-key", digestOne, expiresAt).decision());
        assertEquals(2, cache.retainedCount());
    }

    // ---- finite body admission bound ----

    @Test
    void oversizedBodyIsRefusedBeforeAdmissionReservationOrMutation() throws Exception {
        assertEquals(1024 * 1024, LiveCommandRoute.DEFAULT_MAX_BODY_BYTES);
        assertThrows(IllegalArgumentException.class, () -> new LiveCommandRoute.Config("nodeA", "localhost", 0,
                nodeAKeystore, PASSWORD, sharedTruststore, PASSWORD, Map.of(fingerprintA, "nodeA"), 1, 4, 0,
                LiveCommandRoute.DEFAULT_OWNER_REPLY_WAIT));
        assertThrows(IllegalArgumentException.class, () -> new LiveCommandRoute.Config("nodeA", "localhost", 0,
                nodeAKeystore, PASSWORD, sharedTruststore, PASSWORD, Map.of(fingerprintA, "nodeA"), 1, 4,
                LiveCommandRoute.DEFAULT_MAX_BODY_BYTES, Duration.ZERO));
        try (LiveCommandRoute bounded = startRoute(0, 4, 4, 600, LiveCommandRoute.DEFAULT_OWNER_REPLY_WAIT);
                LiveCommandSender boundedSender = sender(4, "nodeB", nodeBKeystore, bounded)) {
            // Multibyte body: fewer than 600 chars but more than 600 UTF-8 bytes, proving the bound counts bytes.
            LiveClusterCommand big = command("cmd-body-big", 1,
                    "{\"text\":\"" + "\u20ac".repeat(200) + "\"}", clocks.utcNow().plusSeconds(60).toEpochMilli());
            String body = big.toJson();
            assertTrue(body.length() < 600, "precondition: " + body.length() + " chars");
            assertTrue(body.getBytes(StandardCharsets.UTF_8).length > 600, "precondition: byte length");
            LiveClusterCommandReply refused = directHandle(bounded, big, fingerprintB);
            assertEquals(LiveClusterCommandReply.Status.INVALID, refused.status());
            assertTrue(refused.detail().contains("exceeds"));
            assertNull(bounded.cache().record("nodeB", "cmd-body-big"), "oversized body never reached admission");
            assertEquals(0, executionsOf("cmd-body-big"));

            // A valid body inside the bound is still admitted and committed.
            LiveClusterCommandReply small = directHandle(bounded, command("cmd-body-small", 1, "{\"text\":\"s\"}",
                    clocks.utcNow().plusSeconds(60).toEpochMilli()), fingerprintB);
            assertEquals(LiveClusterCommandReply.Status.COMMITTED, small.status());

            // Over HTTP the transport-level bound refuses to buffer the oversized body: the exchange stays
            // bounded uncertainty for the sender and nothing is admitted or executed on the owner.
            LiveCommandSender.Outcome oversized = boundedSender.send("cmd-body-http",
                    new LiveCommandSender.Dispatch("nodeA", 1, "tenant-1", "1.1", "task-1", "ctx-1",
                            "authorized-subject", "{\"text\":\"" + "x".repeat(2000) + "\"}"),
                    Duration.ofSeconds(30), Duration.ofSeconds(10));
            assertTrue(oversized.dispatched());
            assertEquals(LiveClusterCommandReply.Status.UNKNOWN, oversized.reply().status());
            assertEquals(0, executionsOf("cmd-body-http"));
            assertNull(bounded.cache().record("nodeB", "cmd-body-http"));
        }
    }

    // ---- completion retains the definitive result after an early reply-wait end ----

    @Test
    void earlyEndedReplyWaitRetainsDefinitiveResultAndReleasesLaneAtTheActualEndOfWork() throws Exception {
        try (LiveCommandRoute shortWait = startRoute(0, 2, 4, LiveCommandRoute.DEFAULT_MAX_BODY_BYTES,
                Duration.ofMillis(300))) {
            handlerGate = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(1);
            try {
                LiveClusterCommand command = command("cmd-early-wait", 6, "{\"text\":\"w\"}",
                        clocks.utcNow().plusSeconds(60).toEpochMilli());
                CompletableFuture<LiveClusterCommandReply> early = CompletableFuture.supplyAsync(() -> {
                    CompletableFuture<LiveClusterCommandReply> slot = new CompletableFuture<>();
                    try {
                        shortWait.handle(command.toJson(), fingerprintB, slot::complete);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return slot.join();
                }, pool);
                // The owner's bounded reply wait ends before the gated handler finishes.
                LiveClusterCommandReply earlyReply = early.get(20, TimeUnit.SECONDS);
                assertEquals(LiveClusterCommandReply.Status.UNKNOWN, earlyReply.status());
                awaitExecutionStarted("cmd-early-wait");
                // The still-running work holds the inbound-lane capacity and the record has no definitive result.
                assertEquals(1, shortWait.inboundLane().availablePermits());
                LiveCommandCache.Record inFlight = shortWait.cache().record("nodeB", "cmd-early-wait");
                assertNotNull(inFlight);
                assertFalse(inFlight.completed());
                handlerGate.countDown();
                // The completion callback retains the definitive result on the record.
                assertEquals(LiveClusterCommandReply.Status.COMMITTED,
                        inFlight.result().get(20, TimeUnit.SECONDS).status());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (shortWait.inboundLane().availablePermits() < 2 && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                // Capacity is released at the actual end of work, not when the reply wait ended.
                assertEquals(2, shortWait.inboundLane().availablePermits());
                // A later duplicate observes the retained definitive result without a new execution.
                assertEquals(LiveClusterCommandReply.Status.COMMITTED,
                        directHandle(shortWait, command, fingerprintB).status());
                assertEquals(1, executionsOf("cmd-early-wait"));
            } finally {
                pool.shutdownNow();
            }
        }
    }

    // ---- helpers ----

    static LiveClusterCommand command(String commandId, long epoch, String inputJson, long expiresAtEpochMs) {
        return LiveClusterCommand.mint(commandId, "nodeB", "nodeA", epoch, "tenant-1", "1.1", "task-1", "ctx-1",
                "authorized-subject", inputJson, expiresAtEpochMs);
    }

    static int executionsOf(String commandId) {
        int count = 0;
        for (String item : executed) {
            if (item.equals(commandId)) {
                count++;
            }
        }
        return count;
    }

    static void awaitExecutionStarted(String commandId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (executionsOf(commandId) == 0) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("execution never started: " + commandId);
            }
            Thread.sleep(50);
        }
    }

    /** Sends a raw command over the real TLS route from nodeB's credentials. */
    static LiveClusterCommandReply rawSend(LiveClusterCommand command) throws Exception {
        HttpClient client = HttpClient.newBuilder().sslContext(sslContextOf(nodeBKeystore))
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest
                .newBuilder(URI.create("https://localhost:" + route.actualPort() + "/a2a-live/command"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(command.toJson()))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        LiveClusterCommandReply reply = LiveClusterCommandReply.fromJson(command.commandId(), response.body());
        assertNotNull(reply);
        return reply;
    }

    static LiveClusterCommandReply directHandle(LiveClusterCommand command, String fingerprint)
            throws Exception {
        return directHandle(route, command, fingerprint);
    }

    static LiveClusterCommandReply directHandle(LiveCommandRoute target, LiveClusterCommand command,
            String fingerprint) throws Exception {
        CompletableFuture<LiveClusterCommandReply> reply = new CompletableFuture<>();
        target.handle(command.toJson(), fingerprint, reply::complete);
        return reply.get(20, TimeUnit.SECONDS);
    }

    static SSLContext sslContextOf(Path keystore) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(keystore)) {
            store.load(input, PASSWORD.toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, PASSWORD.toCharArray());
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(sharedTruststore)) {
            trustStore.load(input, PASSWORD.toCharArray());
        }
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trustStore);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return context;
    }

    static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    static Path keystore(String alias) throws IOException {
        Path file = work.resolve(alias + ".p12");
        // SAN covers the JDK client's hostname verification when this node serves the TLS listener.
        runKeytool("-genkeypair", "-alias", alias, "-dname", "CN=" + alias, "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "1", "-ext", "SAN=dns:localhost,dns:" + alias, "-keystore", file.toString(),
                "-storepass", PASSWORD, "-storetype", "PKCS12");
        return file;
    }

    static Path truststore() throws IOException {
        Path file = work.resolve("truststore.p12");
        importCert("nodeA", file);
        importCert("nodeB", file);
        return file;
    }

    static void importCert(String alias, Path truststore) throws IOException {
        Path cert = work.resolve(alias + ".pem");
        runKeytool("-exportcert", "-rfc", "-alias", alias, "-keystore",
                work.resolve(alias + ".p12").toString(), "-storepass", PASSWORD, "-storetype", "PKCS12", "-file",
                cert.toString());
        runKeytool("-importcert", "-alias", alias, "-file", cert.toString(), "-keystore", truststore.toString(),
                "-storepass", PASSWORD, "-storetype", "PKCS12", "-noprompt");
    }

    static String fingerprint(Path keystore) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(keystore)) {
            store.load(input, PASSWORD.toCharArray());
        }
        return LiveClusterCommand.sha256Hex(store.getCertificate(store.aliases().nextElement()).getEncoded());
    }

    static void runKeytool(String... args) throws IOException {
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        List<String> command = new ArrayList<>();
        command.add(keytool);
        command.addAll(List.of(args));
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes());
            if (process.waitFor() != 0) {
                throw new IOException("keytool failed: " + output);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("keytool interrupted");
        }
    }
}
