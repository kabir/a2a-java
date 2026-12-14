package org.a2aproject.sdk.server.common.quarkus.live;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

/**
 * The outbound side of the private point-to-point command route.
 *
 * <p>Ingress mints each command's immutable absolute expiry exactly once as
 * {@code expiresAt = ingressUtcNow + remainingBudget - S} on the capped command budget, and declines to dispatch
 * when the budget is already exhausted after the adjustment. The outbound wait uses its own bounded lane (default
 * 16 concurrent live/command blocking operations), fully independent of any peer's inbound lane, so a slow owner
 * cannot consume the local receiving capacity. Local transport timeouts run on the monotonic clock; a lost or
 * timed-out exchange returns {@link LiveClusterCommandReply.Status#UNKNOWN} and the outcome of the original command
 * stays unknown. There is no automatic forwarding across lease changes and no retransmit after ambiguous
 * dispatch.</p>
 */
public final class LiveCommandSender implements AutoCloseable {

    /** Default bound of concurrent outbound live/command blocking operations. */
    public static final int DEFAULT_OUTBOUND_LANE_PERMITS = 16;

    /** Configuration of the outbound lane. */
    public record Config(String localNodeId, Map<String, URI> nodeAddresses, Path keystorePath, String keystorePassword,
            Path truststorePath, String truststorePassword, int outboundLanePermits) {
        public Config {
            Assert.checkNotNullParam("localNodeId", localNodeId);
            Assert.checkNotNullParam("nodeAddresses", nodeAddresses);
            Assert.checkNotNullParam("keystorePath", keystorePath);
            Assert.checkNotNullParam("keystorePassword", keystorePassword);
            Assert.checkNotNullParam("truststorePath", truststorePath);
            Assert.checkNotNullParam("truststorePassword", truststorePassword);
            if (outboundLanePermits <= 0) {
                throw new IllegalArgumentException("outboundLanePermits must be positive");
            }
            nodeAddresses = Map.copyOf(nodeAddresses);
        }
    }

    /** One dispatch request: everything needed to mint the command except the minted identity and expiry. */
    public record Dispatch(String intendedOwnerNodeId, long ownerEpoch, String tenant, String version, String taskId,
            @Nullable String contextId, String subject, String inputJson) {
        public Dispatch {
            Assert.checkNotNullParam("intendedOwnerNodeId", intendedOwnerNodeId);
            Assert.checkNotNullParam("tenant", tenant);
            Assert.checkNotNullParam("version", version);
            Assert.checkNotNullParam("taskId", taskId);
            Assert.checkNotNullParam("subject", subject);
            Assert.checkNotNullParam("inputJson", inputJson);
        }
    }

    /** The dispatch outcome: the reply when the exchange completed, or the local bounded failure kind. */
    public record Outcome(@Nullable LiveClusterCommandReply reply, @Nullable String notDispatchedDetail) {

        static Outcome notDispatched(String detail) {
            return new Outcome(null, detail);
        }

        /** The reply, when the exchange completed. */
        public LiveClusterCommandReply reply() {
            return Objects.requireNonNull(reply, "not dispatched: " + notDispatchedDetail);
        }

        public boolean dispatched() {
            return reply != null;
        }
    }

    private final Config config;
    private final LiveCommandClocks clocks;
    private final HttpClient client;
    private final Semaphore outboundLane;

    public LiveCommandSender(Config config, LiveCommandClocks clocks) throws IOException {
        this.config = config;
        this.clocks = clocks;
        this.outboundLane = new Semaphore(config.outboundLanePermits());
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .sslContext(sslContext())
                .build();
    }

    /** The bounded outbound lane (test-visible). */
    Semaphore outboundLane() {
        return outboundLane;
    }

    private SSLContext sslContext() throws IOException {
        try {
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(config.keystorePath())) {
                keyStore.load(input, config.keystorePassword().toCharArray());
            }
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(keyStore, config.keystorePassword().toCharArray());
            KeyStore trustStore = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(config.truststorePath())) {
                trustStore.load(input, config.truststorePassword().toCharArray());
            }
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(trustStore);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
            return context;
        } catch (IOException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException("Live command sender SSL setup failed: " + failure.getMessage(), failure);
        }
    }

    /**
     * Mints and dispatches one command. The expiry is minted once here; a dispatch that cannot finish within its
     * own budget returns bounded uncertainty instead of a fabricated result.
     */
    public Outcome send(String commandId, Dispatch dispatch, Duration commandBudget, Duration transportTimeout) {
        Objects.requireNonNull(commandId);
        Objects.requireNonNull(dispatch);
        Objects.requireNonNull(commandBudget);
        Objects.requireNonNull(transportTimeout);
        URI target = config.nodeAddresses().get(dispatch.intendedOwnerNodeId());
        if (target == null) {
            return Outcome.notDispatched("no configured address for node " + dispatch.intendedOwnerNodeId());
        }
        if (!clocks.healthy()) {
            // Fail closed for new commands when synchronization health is unavailable.
            return Outcome.notDispatched("clock synchronization health is unavailable");
        }
        long remainingBudgetMs = commandBudget.toMillis() - clocks.skewBound().toMillis();
        if (remainingBudgetMs <= 0) {
            return Outcome.notDispatched("command budget exhausted after the skew adjustment");
        }
        long expiresAt = clocks.utcNow().plusMillis(remainingBudgetMs).toEpochMilli();
        LiveClusterCommand command = LiveClusterCommand.mint(commandId, config.localNodeId(),
                dispatch.intendedOwnerNodeId(), dispatch.ownerEpoch(), dispatch.tenant(), dispatch.version(),
                dispatch.taskId(), dispatch.contextId(), dispatch.subject(), dispatch.inputJson(), expiresAt);
        long deadlineNanos = clocks.monotonicNanos() + transportTimeout.toNanos();
        try {
            if (!outboundLane.tryAcquire(Math.max(1L, deadlineNanos - clocks.monotonicNanos()),
                    TimeUnit.NANOSECONDS)) {
                return Outcome.notDispatched("outbound command lane is saturated");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Outcome.notDispatched("interrupted before dispatch");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(target.resolve("/a2a-live/command"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofNanos(Math.max(1L, deadlineNanos - clocks.monotonicNanos())))
                    .POST(HttpRequest.BodyPublishers.ofString(command.toJson(), StandardCharsets.UTF_8)).build();
            try {
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                LiveClusterCommandReply reply = LiveClusterCommandReply.fromJson(commandId, response.body());
                if (reply == null) {
                    return new Outcome(LiveClusterCommandReply.of(commandId,
                            LiveClusterCommandReply.Status.UNKNOWN, "unparseable owner reply"), null);
                }
                return new Outcome(reply, null);
            } catch (java.net.http.HttpTimeoutException timedOut) {
                // Loss after dispatch preserves uncertainty; no retransmit.
                return new Outcome(LiveClusterCommandReply.of(commandId, LiveClusterCommandReply.Status.UNKNOWN,
                        "owner exchange timed out after dispatch"), null);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return new Outcome(LiveClusterCommandReply.of(commandId, LiveClusterCommandReply.Status.UNKNOWN,
                        "owner exchange interrupted after dispatch"), null);
            } catch (IOException unreachableOrFailed) {
                return new Outcome(LiveClusterCommandReply.of(commandId, LiveClusterCommandReply.Status.UNKNOWN,
                        "owner exchange failed after dispatch: " + unreachableOrFailed),
                        null);
            }
        } finally {
            outboundLane.release();
        }
    }

    @Override
    public void close() {
        // The JDK HttpClient has no explicit lifecycle; the bounded lane simply becomes unavailable.
    }
}
