package org.a2aproject.sdk.server.common.quarkus.live;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.net.PfxOptions;
import io.vertx.ext.web.Router;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The private point-to-point HTTPS command listener of one cluster node.
 *
 * <p>The listener is a dedicated Vert.x HTTPS server with mutual TLS: a peer is admitted only when its client
 * certificate is trusted and its SHA-256 fingerprint is allowlisted to exactly one node identity, and that identity
 * must match the command's claimed sender. The intended owner must match the local node identity. A received body
 * is refused against an explicit finite byte admission bound before parsing, cache admission, mailbox reservation
 * or mutation. A command is also refused before cache admission, mailbox reservation or mutation once
 * {@code ownerUtcNow + S >= expiresAt}; the check is repeated immediately before execution when the request
 * waited for its inbound-lane permit. The completion callback retains the definitive result on the duplicate
 * record even when the owner's bounded reply wait ends early, and inbound-lane capacity is released at the
 * actual end of work. Duplicate
 * command IDs are suppressed through the bounded {@link LiveCommandCache}. Inbound owner work runs on a bounded
 * dedicated lane whose permits and threads are completely independent of any outbound {@link LiveCommandSender}
 * budget, so an ingress swarm cannot consume the receiving lane of the peer and vice versa.</p>
 *
 * <p>This route is off the public A2A routes: it registers no card entry, is never discoverable, and carries no
 * public protocol operation. On invalid configuration the route refuses to start and cluster live stays disabled
 * (local-only fallback).</p>
 */
public final class LiveCommandRoute implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(LiveCommandRoute.class);

    /** Default bound of concurrent live/command blocking operations on one node's inbound lane. */
    public static final int DEFAULT_INBOUND_LANE_PERMITS = 16;

    /** Default retained-command evidence budget of one node. */
    public static final int DEFAULT_CACHE_CAPACITY = 64;

    /** Default finite admission bound of one received command body in bytes (1 MiB). */
    public static final int DEFAULT_MAX_BODY_BYTES = 1024 * 1024;

    /** Default bounded wait for the owner's reply after a command was admitted and submitted. */
    public static final Duration DEFAULT_OWNER_REPLY_WAIT = Duration.ofSeconds(60);

    private static final long EXECUTION_WAIT_NANOS = TimeUnit.SECONDS.toNanos(60);

    /** Configuration of one private command listener. */
    public record Config(String localNodeId, String host, int port, Path keystorePath, String keystorePassword,
            Path truststorePath, String truststorePassword, Map<String, String> allowlistedFingerprints,
            int inboundLanePermits, int cacheCapacity, int maxBodyBytes, Duration ownerReplyWait) {
        public Config {
            Assert.checkNotNullParam("localNodeId", localNodeId);
            Assert.checkNotNullParam("host", host);
            Assert.checkNotNullParam("keystorePath", keystorePath);
            Assert.checkNotNullParam("keystorePassword", keystorePassword);
            Assert.checkNotNullParam("truststorePath", truststorePath);
            Assert.checkNotNullParam("truststorePassword", truststorePassword);
            Assert.checkNotNullParam("allowlistedFingerprints", allowlistedFingerprints);
            Assert.checkNotNullParam("ownerReplyWait", ownerReplyWait);
            if (port < 0) {
                throw new IllegalArgumentException("port must not be negative");
            }
            if (inboundLanePermits <= 0) {
                throw new IllegalArgumentException("inboundLanePermits must be positive");
            }
            if (cacheCapacity <= 0) {
                throw new IllegalArgumentException("cacheCapacity must be positive");
            }
            if (maxBodyBytes <= 0) {
                throw new IllegalArgumentException("maxBodyBytes must be positive");
            }
            if (ownerReplyWait.isZero() || ownerReplyWait.isNegative()) {
                throw new IllegalArgumentException("ownerReplyWait must be positive");
            }
            allowlistedFingerprints = Map.copyOf(allowlistedFingerprints);
        }
    }

    private final Vertx vertx;
    private final Config config;
    private final LiveCommandClocks clocks;
    private final LiveCommandHandler handler;
    private final LiveCommandCache cache;
    private final Semaphore inboundLane;
    private final ExecutorService laneExecutor;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile HttpServer server;

    private LiveCommandRoute(Vertx vertx, Config config, LiveCommandClocks clocks, LiveCommandHandler handler) {
        this.vertx = vertx;
        this.config = config;
        this.clocks = clocks;
        this.handler = handler;
        this.cache = new LiveCommandCache(config.cacheCapacity());
        this.inboundLane = new Semaphore(config.inboundLanePermits());
        this.laneExecutor = Executors.newFixedThreadPool(config.inboundLanePermits(), runnable -> {
            Thread thread = new Thread(runnable, "a2a-live-command-inbound");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** The bounded inbound lane (test-visible). */
    Semaphore inboundLane() {
        return inboundLane;
    }

    /** The bounded duplicate cache retained by this route (test-visible). */
    LiveCommandCache cache() {
        return cache;
    }

    /** The actual bound port once started (useful when configured with port 0). */
    public int actualPort() {
        HttpServer current = server;
        if (current == null) {
            return -1;
        }
        return current.actualPort();
    }

    /** Creates and starts the listener, failing closed on invalid configuration. */
    public static LiveCommandRoute start(Vertx vertx, Config config, LiveCommandClocks clocks,
            LiveCommandHandler handler) throws IOException {
        LiveCommandRoute route = new LiveCommandRoute(vertx, config, clocks, handler);
        route.start();
        return route;
    }

    private void start() throws IOException {
        if (!Files.isRegularFile(config.keystorePath())) {
            throw new IOException("Live command route keystore is missing: " + config.keystorePath());
        }
        if (!Files.isRegularFile(config.truststorePath())) {
            throw new IOException("Live command route truststore is missing: " + config.truststorePath());
        }
        HttpServerOptions options = new HttpServerOptions()
                .setHost(config.host())
                .setPort(config.port())
                .setSsl(true)
                .setClientAuth(io.vertx.core.http.ClientAuth.REQUIRED)
                .setKeyCertOptions(new PfxOptions().setPath(config.keystorePath().toString())
                        .setPassword(config.keystorePassword()))
                .setTrustOptions(new PfxOptions().setPath(config.truststorePath().toString())
                        .setPassword(config.truststorePassword()));
        Router router = Router.router(vertx);
        // The finite body admission bound also applies while the body is received, so an oversized body is
        // never buffered at all; the handler-level check repeats it for direct admission calls.
        router.route().handler(io.vertx.ext.web.handler.BodyHandler.create(false)
                .setBodyLimit(config.maxBodyBytes()));
        // Unordered: concurrent commands execute in parallel; the bounded inbound lane, not the Vert/x worker
        // queue, defines the concurrency limit.
        router.post("/a2a-live/command").blockingHandler(ctx -> {
            LiveClusterCommandReply reply;
            try {
                ReplyBox box = new ReplyBox();
                handle(ctx.body().asString() == null ? "" : ctx.body().asString(), peerFingerprint(ctx),
                        box::set);                reply = box.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                reply = null;
            }
            ctx.response().putHeader("Content-Type", "application/json");
            ctx.response().end(reply == null ? "{\"commandId\":\"\",\"status\":\"UNAVAILABLE\",\"detail\":\""
                    + "interrupted\"}" : reply.toJson());
        }, false);
        java.util.concurrent.CompletableFuture<HttpServer> started = new java.util.concurrent.CompletableFuture<>();
        server = vertx.createHttpServer(options).requestHandler(router);
        server.listen(result -> {
            if (result.succeeded()) {
                started.complete(result.result());
            } else {
                started.completeExceptionally(result.cause());
            }
        });
        try {
            started.get(30, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new IOException("Live command route failed to start: " + failure.getMessage(), failure);
        }
        LOGGER.info("Live command route listening on {}:{} as node {}", config.host(), config.port(),
                config.localNodeId());
    }

    @Nullable
    private static String peerFingerprint(io.vertx.ext.web.RoutingContext ctx) {
        try {
            javax.net.ssl.SSLSession session = ctx.request().sslSession();
            if (session == null) {
                return null;
            }
            java.security.cert.Certificate[] peers = session.getPeerCertificates();
            if (peers.length == 0 || !(peers[0] instanceof X509Certificate certificate)) {
                return null;
            }
            return LiveClusterCommand.sha256Hex(certificate.getEncoded());
        } catch (RuntimeException | IOException | CertificateEncodingException failure) {
            return null;
        }
    }

    /** One reply slot that the admission pipeline fills exactly once. */
    private static final class ReplyBox {
        private volatile LiveClusterCommandReply reply;

        void set(LiveClusterCommandReply value) {
            reply = value;
        }

        LiveClusterCommandReply await() {
            return reply;
        }
    }

    /**
     * Runs the admission pipeline for one received body on the calling thread. The duplicate-suppression wait is
     * bounded by the command's own expiry; admitted commands execute on the dedicated bounded inbound lane.
     */
    void handle(String body, @Nullable String peerFingerprint, Consumer<LiveClusterCommandReply> reply)
            throws InterruptedException {
        Assert.checkNotNullParam("body", body);
        // Finite body admission bound: refused before parsing, cache admission, mailbox reservation or mutation.
        if (body.getBytes(StandardCharsets.UTF_8).length > config.maxBodyBytes()) {
            reply.accept(LiveClusterCommandReply.of("", LiveClusterCommandReply.Status.INVALID,
                    "command body exceeds the admission bound"));
            return;
        }
        LiveClusterCommand command = LiveClusterCommand.fromJson(body);
        if (command == null) {
            reply.accept(LiveClusterCommandReply.of("", LiveClusterCommandReply.Status.INVALID,
                    "malformed command body"));
            return;
        }
        String authenticatedSender = peerFingerprint == null ? null
                : config.allowlistedFingerprints().get(peerFingerprint);
        if (authenticatedSender == null || !authenticatedSender.equals(command.senderNodeId())) {
            reply.accept(LiveClusterCommandReply.of(command.commandId(), LiveClusterCommandReply.Status.INVALID,
                    "sender is not the authenticated TLS peer"));
            return;
        }
        if (!command.intendedOwnerNodeId().equals(config.localNodeId())) {
            reply.accept(LiveClusterCommandReply.of(command.commandId(), LiveClusterCommandReply.Status.REJECTED,
                    "this node is not the intended owner"));
            return;
        }
        // Fail closed for new commands when synchronization health is unavailable.
        if (!clocks.healthy()) {
            reply.accept(LiveClusterCommandReply.of(command.commandId(), LiveClusterCommandReply.Status.UNAVAILABLE,
                    "clock synchronization health is unavailable"));
            return;
        }
        if (LiveCommandCache.expiredForAdmission(clocks, command.expiresAtEpochMs())) {
            // Refused before cache admission, mailbox reservation or mutation.
            reply.accept(LiveClusterCommandReply.of(command.commandId(), LiveClusterCommandReply.Status.EXPIRED,
                    "command expired at admission"));
            return;
        }
        cache.evictCompleted(clocks);
        LiveCommandCache.Admission admission = cache.admit(command.senderNodeId(), command.commandId(),
                command.digest(), command.expiresAtEpochMs());
        switch (admission.decision()) {
            case FULL -> reply.accept(LiveClusterCommandReply.of(command.commandId(),
                    LiveClusterCommandReply.Status.UNAVAILABLE, "command retention budget is full"));
            case INVALID_REUSE -> reply.accept(LiveClusterCommandReply.of(command.commandId(),
                    LiveClusterCommandReply.Status.INVALID, "command ID reused with a different payload"));
            case DUPLICATE_COMPLETED -> reply.accept(admission.record().result().getNow(null));
            case DUPLICATE_IN_FLIGHT -> {
                // A duplicate observation never proves noncommit of the original; wait for the original outcome.
                long deadlineNanos = clocks.monotonicNanos()
                        + remainingAdmissionNanos(command.expiresAtEpochMs());
                while (!admission.record().result().isDone()) {
                    long remaining = deadlineNanos - clocks.monotonicNanos();
                    if (remaining <= 0) {
                        reply.accept(LiveClusterCommandReply.of(command.commandId(),
                                LiveClusterCommandReply.Status.EXPIRED,
                                "duplicate wait reached the command expiry"));
                        return;
                    }
                    long sleepMillis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(Math.min(remaining, 50_000_000L)));
                    Thread.sleep(sleepMillis);
                }
                reply.accept(admission.record().result().getNow(null));
            }
            case ADMIT_NEW -> execute(command, admission.record(), reply);
        }
    }

    private long remainingAdmissionNanos(long expiresAtEpochMs) {
        long remainingMs = expiresAtEpochMs - clocks.utcNow().plus(clocks.skewBound()).toEpochMilli();
        return Math.max(0L, TimeUnit.MILLISECONDS.toNanos(remainingMs));
    }

    private void execute(LiveClusterCommand command, LiveCommandCache.Record record,
            Consumer<LiveClusterCommandReply> reply) throws InterruptedException {
        if (!inboundLane.tryAcquire(EXECUTION_WAIT_NANOS, TimeUnit.NANOSECONDS)) {
            cache.discard(command.senderNodeId(), command.commandId(), record);
            reply.accept(LiveClusterCommandReply.of(command.commandId(), LiveClusterCommandReply.Status.UNAVAILABLE,
                    "inbound command lane is saturated"));
            return;
        }
        boolean laneReleasedByWork = false;
        try {
            // Recheck immediately before starting the fenced input mutation in case the request waited.
            if (!clocks.healthy() || LiveCommandCache.expiredForAdmission(clocks, command.expiresAtEpochMs())) {
                cache.discard(command.senderNodeId(), command.commandId(), record);
                reply.accept(LiveClusterCommandReply.of(command.commandId(),
                        LiveClusterCommandReply.Status.EXPIRED, "command expired before mutation"));
                return;
            }
            java.util.concurrent.CompletableFuture<LiveClusterCommandReply> execution =
                    new java.util.concurrent.CompletableFuture<>();
            try {
                laneExecutor.submit(() -> {
                    try {
                        LiveClusterCommandReply result;
                        try {
                            result = Objects.requireNonNull(handler.handle(command), "handler returned null");
                        } catch (Exception failure) {
                            LOGGER.error("Live command {} failed on owner {}", command.commandId(),
                                    config.localNodeId(), failure);
                            // An unexpected failure is bounded uncertainty, never proof of noncommit.
                            result = LiveClusterCommandReply.of(command.commandId(),
                                    LiveClusterCommandReply.Status.UNKNOWN,
                                    "owner-side failure: " + failure.getClass().getSimpleName());
                        }
                        // The completion callback retains the definitive result on the record even when the
                        // owner's bounded reply wait already ended early, so a later duplicate observes it.
                        record.result().complete(result);
                        execution.complete(result);
                    } finally {
                        // Capacity is released at the actual end of work, not when the owner reply wait ends.
                        inboundLane.release();
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                cache.discard(command.senderNodeId(), command.commandId(), record);
                reply.accept(LiveClusterCommandReply.of(command.commandId(),
                        LiveClusterCommandReply.Status.UNKNOWN, "owner execution failed to start"));
                return;
            }
            laneReleasedByWork = true;
            try {
                // The owner's reply wait is a bounded observer of the execution, not its owner.
                reply.accept(execution.get(config.ownerReplyWait().toNanos(), TimeUnit.NANOSECONDS));
            } catch (java.util.concurrent.ExecutionException rejected) {
                // Unreachable by construction (the worker never fails the future); bounded uncertainty if it ever
                // happens, and the completion callback still owns the record and the lane release.
                reply.accept(LiveClusterCommandReply.of(command.commandId(),
                        LiveClusterCommandReply.Status.UNKNOWN, "owner execution failed to start"));
            } catch (java.util.concurrent.TimeoutException timedOut) {
                // The command stays in flight on the record: its outcome is unknown to this requester, a
                // duplicate still observes nothing new here, and the completion callback retains the
                // definitive result once the actual work ends.
                reply.accept(LiveClusterCommandReply.of(command.commandId(),
                        LiveClusterCommandReply.Status.UNKNOWN, "owner execution exceeded the bounded wait"));
            }
        } finally {
            if (!laneReleasedByWork) {
                inboundLane.release();
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        laneExecutor.shutdownNow();
        if (server != null) {
            server.close();
        }
    }
}
