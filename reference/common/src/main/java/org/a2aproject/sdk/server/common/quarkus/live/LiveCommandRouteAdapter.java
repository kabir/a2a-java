package org.a2aproject.sdk.server.common.quarkus.live;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.server.command.LiveCommand;
import org.a2aproject.sdk.server.command.LiveCommandAdapter;
import org.a2aproject.sdk.server.command.LiveCommandClock;
import org.a2aproject.sdk.server.command.LiveCommandReply;
import org.a2aproject.sdk.server.command.LiveCommandReply.RejectionReason;
import org.a2aproject.sdk.server.command.TransferableSubject;
import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

import com.google.gson.Gson;

import io.vertx.core.Vertx;

/**
 * The reference bridge between the private mutual-TLS cluster command route and the core
 * live-command forwarding seam.
 *
 * <p>One adapter instance is one cluster node's command lane. It implements the core
 * {@link LiveCommandAdapter} SPI on the outbound side: the core mints one immutable absolute
 * command expiry at ingress, and this adapter dispatches the wire command over the reviewed
 * private HTTPS route with that exact expiry preserved (it never re-mints one). On the inbound
 * side it owns a {@link LiveCommandRoute} listener whose {@link LiveCommandHandler} forwards each
 * admitted command to the node's core handler through
 * {@code DefaultRequestHandler.receiveLiveCommand}, so the owner reauthorizes the reconstructed
 * subject with the same deployment policy, checks the exact claim owner/epoch and commits through
 * the same fenced acceptance path as a local input.</p>
 *
 * <p><b>Trust and identity.</b> Only the route-authenticated TLS peer is trusted: the route
 * matches the peer certificate to an allowlisted node identity and to the command's claimed
 * sender, and this adapter passes exactly that verified identity as the authenticated sender node
 * to the core; no caller-supplied metadata is trusted for identity. The subject is the core's
 * {@link TransferableSubject} wire form (username and conveyable attributes only), so no raw
 * bearer credentials, headers or other transport material ever cross the hop.</p>
 *
 * <p><b>Owner identity policy.</b> The reviewed wire command conveys the intended owner as a node
 * identity plus claim epoch. This adapter therefore mints claim owners in the node-identity form
 * ({@link #mintClaimOwner()} returns {@link #localNodeIdentity()}), so the exact owner string and
 * epoch survive the hop and the core's exact owner/epoch fence stays meaningful; the claim epoch
 * remains the fencing token. {@link #ownerNode(String)} also resolves the core default
 * {@code node/uuid} form, but claims minted in that form by other deployments are not conveyable
 * over this route: they fail closed on the owner as a stale-owner rejection.</p>
 *
 * <p><b>Uncertainty.</b> The adapter never retransmits. Failures that are certainly
 * pre-dispatch (no configured node address, unavailable clock health, an already-passed admission
 * horizon) are definitive rejections with no side effect; any failure at or after dispatch
 * preserves uncertainty as {@link LiveCommandReply.Status#UNKNOWN}, never a fabricated positive
 * result and never a rollback claim.</p>
 *
 * <p><b>Reply mapping.</b> Owner-side core rejection reasons are conveyed in the wire reply
 * detail with a {@code REASON:message} prefix so the ingress can reconstruct the exact core
 * reason (for example a reauthorization denial surfaces as the same typed error as a local one).
 * Route-level statuses map onto the closest core reason; an unprefixed route rejection is the
 * route's not-intended-owner refusal and maps to {@link RejectionReason#STALE_OWNER}. Only the
 * committed shape is epoch-tied proof; a committed reply that does not match the dispatched
 * command's claim epoch proves nothing and stays {@link LiveCommandReply.Status#UNKNOWN}.</p>
 *
 * <p><b>Clocks and admission.</b> The route's {@link LiveCommandClocks} are bridged from the
 * deployment's core {@link LiveCommandClock}: UTC, monotonic time, the uncertainty bound and the
 * synchronization health all come from that single explicit source, and this adapter never
 * substitutes a hardcoded healthy provider. Admission stays fail-closed at both layers: the route
 * bounds transport admission (authenticated peer, intended owner, digest, body bound, expiry,
 * duplicate cache, inbound lane) and the core endpoint bounds semantic admission (expiry, core
 * duplicate cache, receive permits) before the same reauthorization and fenced acceptance run.</p>
 *
 * <p><b>Wiring.</b> This adapter is programmatic/fixture opt-in only: it registers no CDI
 * producer, no configuration property, no public A2A route, no discovery entry and no agent-card
 * change, and production live wiring stays disabled until a later row wires it. Construct it with
 * {@link #start(Vertx, LiveCommandRoute.Config, Map, LiveCommandClock)}, install it on the node's
 * {@code DefaultRequestHandler} through {@code Builder.liveCommandAdapter}, and then
 * {@link #bindReceiver(CoreReceiver)} the same handler so received commands reach the core.</p>
 */
public final class LiveCommandRouteAdapter implements LiveCommandAdapter, AutoCloseable {

    /** The canonical SDK serializer for the conveyed spec and subject payloads. */
    static final Gson JSON = JsonUtil.OBJECT_MAPPER;

    /** Default connect bound of one outbound command exchange. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    /** The owner-side core entry point this adapter bridges received commands into. */
    @FunctionalInterface
    public interface CoreReceiver {

        /**
         * Receives one admitted command from the authenticated sender node. This is
         * {@code DefaultRequestHandler.receiveLiveCommand(String, LiveCommand)}.
         *
         * @param authenticatedSenderNode the route-authenticated sender node identity
         * @param command the reconstructed core command
         * @return the owner's reply; never {@code null}
         */
        LiveCommandReply receiveLiveCommand(String authenticatedSenderNode, LiveCommand command);
    }

    private final LiveCommandRoute.Config config;
    private final Map<String, URI> nodeAddresses;
    private final LiveCommandClock clock;
    private final LiveCommandRoute route;
    private final HttpClient client;
    private final AtomicReference<@Nullable CoreReceiver> receiver = new AtomicReference<>();

    private LiveCommandRouteAdapter(Vertx vertx, LiveCommandRoute.Config config, Map<String, URI> nodeAddresses,
            LiveCommandClock clock) throws IOException {
        this.config = config;
        this.nodeAddresses = Map.copyOf(nodeAddresses);
        this.clock = clock;
        this.route = LiveCommandRoute.start(vertx, config, bridgedClocks(), this::handleWireCommand);
        this.client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .sslContext(sslContext())
                .build();
    }

    /**
     * Creates and starts one node's bridge: the private mutual-TLS listener plus the outbound
     * dispatch side, both bridged to the core seam through the given explicit clock.
     *
     * @param vertx the shared Vert.x instance of the node
     * @param config the reviewed private-listener configuration; its local node identity is this
     *        adapter's cluster identity, and its key material serves both the listener and dispatch
     * @param nodeAddresses the configured node-to-address mappings used to resolve dispatch targets
     * @param clock the core live-command clock whose UTC, monotonic time, uncertainty bound and
     *        synchronization health govern both sides; never a hardcoded healthy provider
     * @return the started adapter
     */
    public static LiveCommandRouteAdapter start(Vertx vertx, LiveCommandRoute.Config config,
            Map<String, URI> nodeAddresses, LiveCommandClock clock) throws IOException {
        Assert.checkNotNullParam("vertx", vertx);
        Assert.checkNotNullParam("config", config);
        Assert.checkNotNullParam("nodeAddresses", nodeAddresses);
        Assert.checkNotNullParam("clock", clock);
        return new LiveCommandRouteAdapter(vertx, config, nodeAddresses, clock);
    }

    // ------------------------------------------------------------------ core adapter (outbound) --

    @Override
    public String localNodeIdentity() {
        return config.localNodeId();
    }

    /**
     * Mints claim owners in the node-identity form so the reviewed wire command (intended owner
     * node plus claim epoch) conveys them exactly; the claim epoch remains the fencing token.
     */
    @Override
    public String mintClaimOwner() {
        return config.localNodeId();
    }

    /** Resolves both this adapter's node-identity form and the core default {@code node/uuid} form. */
    @Override
    public @Nullable String ownerNode(String claimOwner) {
        Assert.checkNotNullParam("claimOwner", claimOwner);
        int separator = claimOwner.indexOf('/');
        return separator > 0 ? claimOwner.substring(0, separator) : claimOwner;
    }

    /**
     * Dispatches one core command to the remote node over the private mutual-TLS route. The
     * command's immutable absolute expiry is preserved exactly; the bounded exchange wait never
     * runs past the command's own admission horizon. Failures that are certainly pre-dispatch are
     * definitive rejections; anything at or after dispatch preserves uncertainty. Never
     * retransmits.
     */
    @Override
    public LiveCommandReply send(String remoteNodeIdentity, LiveCommand command) {
        Objects.requireNonNull(remoteNodeIdentity, "remoteNodeIdentity");
        Objects.requireNonNull(command, "command");
        URI target = nodeAddresses.get(remoteNodeIdentity);
        if (target == null) {
            return LiveCommandReply.rejected(command, RejectionReason.UNSUPPORTED,
                    "no configured cluster address for node " + remoteNodeIdentity);
        }
        if (!clock.isSynchronized()) {
            // Fail closed for new commands when synchronization health is unavailable: nothing is dispatched.
            return LiveCommandReply.rejected(command, RejectionReason.CLOCK_UNSYNCHRONIZED,
                    "clock synchronization health is unavailable; nothing was dispatched");
        }
        Duration remaining = Duration.between(clock.utcNow(), command.expiresAt());
        if (remaining.isZero() || remaining.isNegative()) {
            // The command's admission horizon already passed: nothing is dispatched.
            return LiveCommandReply.rejected(command, RejectionReason.EXPIRED,
                    "the command's admission horizon already passed; nothing was dispatched");
        }
        LiveClusterCommand wire;
        try {
            wire = toWireCommand(remoteNodeIdentity, command);
        } catch (RuntimeException unconveyable) {
            // The core command cannot be faithfully conveyed: nothing is dispatched.
            return LiveCommandReply.rejected(command, RejectionReason.UNSUPPORTED,
                    "the command cannot be conveyed: " + unconveyable.getClass().getSimpleName());
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(target.resolve("/a2a-live/command"))
                    .header("Content-Type", "application/json")
                    .timeout(remaining)
                    .POST(HttpRequest.BodyPublishers.ofString(wire.toJson(), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            LiveClusterCommandReply reply = LiveClusterCommandReply.fromJson(command.commandId(), response.body());
            if (reply == null) {
                return LiveCommandReply.unknown(command, "the owner reply was not a well-formed reply");
            }
            return toCoreReply(reply, command);
        } catch (java.net.http.HttpTimeoutException timedOut) {
            // Loss after dispatch preserves uncertainty; no retransmit.
            return LiveCommandReply.unknown(command, "the owner exchange timed out after dispatch");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return LiveCommandReply.unknown(command, "the owner exchange was interrupted after dispatch");
        } catch (IOException unreachableOrFailed) {
            return LiveCommandReply.unknown(command,
                    "the owner exchange failed after dispatch: " + unreachableOrFailed.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ route handler (inbound) --

    /**
     * Binds the core owner-side receiver of this node. Must be called before the private listener
     * can execute commands; until then received commands fail closed as a definitive refusal.
     *
     * @param receiver the node's {@code DefaultRequestHandler} receive entry, or an equivalent
     *        test double
     */
    public void bindReceiver(CoreReceiver receiver) {
        this.receiver.set(Objects.requireNonNull(receiver, "receiver"));
    }

    /**
     * The route-side execution seam: reconstructs the core command from the admitted wire command
     * and forwards it to the bound core receiver with only the route-authenticated sender identity.
     */
    LiveClusterCommandReply handleWireCommand(LiveClusterCommand wire) {
        CoreReceiver bound = receiver.get();
        if (bound == null) {
            return LiveClusterCommandReply.of(wire.commandId(), LiveClusterCommandReply.Status.REJECTED,
                    RejectionReason.UNSUPPORTED.name() + ":no core live-command receiver is bound on this node");
        }
        LiveCommand core;
        try {
            core = toCoreCommand(wire);
        } catch (RuntimeException malformed) {
            // Nothing was executed: the payload cannot be conveyed to the core seam.
            return LiveClusterCommandReply.of(wire.commandId(), LiveClusterCommandReply.Status.INVALID,
                    "the command payload cannot be conveyed: " + malformed.getClass().getSimpleName());
        }
        // The route matched the authenticated TLS peer to this claimed sender; only that verified
        // identity reaches the core, never caller-supplied metadata.
        return toWireReply(bound.receiveLiveCommand(wire.senderNodeId(), core), wire);
    }

    // ------------------------------------------------------------------ command mapping --

    /** Mints the wire command for one core dispatch; the expiry is preserved exactly, never re-minted. */
    static LiveClusterCommand toWireCommand(String remoteNodeIdentity, LiveCommand core, String localNodeId) {
        return LiveClusterCommand.mint(core.commandId(), localNodeId, remoteNodeIdentity, core.claimEpoch(),
                core.tenant() == null ? "" : core.tenant(),
                core.requestedProtocolVersion() == null ? "" : core.requestedProtocolVersion(), core.taskId(),
                core.contextId(), JSON.toJson(core.subject()), JSON.toJson(core.input()),
                core.expiresAt().toEpochMilli());
    }

    private LiveClusterCommand toWireCommand(String remoteNodeIdentity, LiveCommand core) {
        return toWireCommand(remoteNodeIdentity, core, config.localNodeId());
    }

    /**
     * Reconstructs the core command from one admitted wire command. Throws on any payload that
     * cannot be faithfully conveyed (malformed JSON, non-conveyable subject); the caller maps that
     * to a definitive invalid refusal before anything is executed.
     */
    static LiveCommand toCoreCommand(LiveClusterCommand wire) {
        if (wire.contextId() == null || wire.contextId().isBlank()) {
            throw new IllegalArgumentException("the command carries no context ID");
        }
        TransferableSubject subject = JSON.fromJson(wire.subject(), TransferableSubject.class);
        if (subject == null) {
            throw new IllegalArgumentException("the command carries no subject");
        }
        SendInputParams input = JSON.fromJson(wire.inputJson(), SendInputParams.class);
        if (input == null) {
            throw new IllegalArgumentException("the command carries no input");
        }
        return new LiveCommand(wire.commandId(), wire.intendedOwnerNodeId(), wire.ownerEpoch(), wire.taskId(),
                wire.contextId(), blankToNull(wire.tenant()), blankToNull(wire.version()), subject, input,
                Instant.ofEpochMilli(wire.expiresAtEpochMs()));
    }

    // ------------------------------------------------------------------ reply mapping --

    /** Maps one core reply onto the reviewed wire reply, prefixing the exact core rejection reason. */
    static LiveClusterCommandReply toWireReply(LiveCommandReply reply, LiveClusterCommand wire) {
        return switch (reply.status()) {
            case COMMITTED -> LiveClusterCommandReply.committed(reply.commandId(), reply.claimEpoch(),
                    JSON.toJson(Objects.requireNonNull(reply.committedTask(), "committed reply task")),
                    Objects.requireNonNull(reply.batchRange(), "committed reply range").firstGeneration(),
                    Objects.requireNonNull(reply.batchRange(), "committed reply range").lastGeneration());
            case REJECTED -> LiveClusterCommandReply.of(reply.commandId(), wireStatusOf(reply.rejection()),
                    reply.rejection().name() + ":" + (reply.message() == null ? "" : reply.message()));
            case UNKNOWN -> LiveClusterCommandReply.of(reply.commandId(), LiveClusterCommandReply.Status.UNKNOWN,
                    reply.message() == null ? "" : reply.message());
        };
    }

    /** The wire status of one core rejection reason. */
    static LiveClusterCommandReply.Status wireStatusOf(RejectionReason reason) {
        return switch (reason) {
            case EXPIRED -> LiveClusterCommandReply.Status.EXPIRED;
            case CLOCK_UNSYNCHRONIZED, CAPACITY -> LiveClusterCommandReply.Status.UNAVAILABLE;
            case DUPLICATE_COMMAND_ID -> LiveClusterCommandReply.Status.INVALID;
            default -> LiveClusterCommandReply.Status.REJECTED;
        };
    }

    /**
     * Maps one wire reply onto the core reply for the dispatched command. Only the committed shape
     * is epoch-tied proof: minted rejections and uncertainty statements carry no observed epoch, so
     * the command identity is their tie. Committed replies not tied to the exact claim epoch, and
     * committed payloads that cannot be reconstructed, preserve uncertainty instead of guessing.
     */
    static LiveCommandReply toCoreReply(LiveClusterCommandReply wire, LiveCommand dispatched) {
        if (wire.status() == LiveClusterCommandReply.Status.COMMITTED
                && wire.ownerEpoch() != dispatched.claimEpoch()) {
            // A committed reply that is not tied to the dispatched claim epoch proves nothing.
            return LiveCommandReply.unknown(dispatched,
                    "the owner reply is not tied to the dispatched claim epoch");
        }
        return switch (wire.status()) {
            case COMMITTED -> committedCoreReply(wire, dispatched);
            case REJECTED -> LiveCommandReply.rejected(dispatched, coreReasonOf(wire.detail()),
                    coreMessageOf(wire.detail()));
            case EXPIRED -> LiveCommandReply.rejected(dispatched, RejectionReason.EXPIRED, wire.detail());
            case INVALID -> LiveCommandReply.rejected(dispatched, RejectionReason.DUPLICATE_COMMAND_ID,
                    wire.detail());
            case UNAVAILABLE -> LiveCommandReply.rejected(dispatched,
                    wire.detail().contains("clock") ? RejectionReason.CLOCK_UNSYNCHRONIZED
                            : RejectionReason.CAPACITY,
                    wire.detail());
            default -> LiveCommandReply.unknown(dispatched, wire.detail().isEmpty()
                    ? "the owner could not confirm the command outcome" : wire.detail());
        };
    }

    private static LiveCommandReply committedCoreReply(LiveClusterCommandReply wire, LiveCommand dispatched) {
        try {
            Task committed = JSON.fromJson(wire.taskJson(), Task.class);
            if (committed == null) {
                throw new IllegalArgumentException("the committed reply carries no task");
            }
            return LiveCommandReply.committed(dispatched, committed,
                    new LiveInput.BatchRange(wire.firstGeneration(), wire.lastGeneration()));
        } catch (RuntimeException malformed) {
            // A committed reply that cannot be reconstructed preserves uncertainty; it is never a rejection.
            return LiveCommandReply.unknown(dispatched,
                    "the committed owner reply could not be reconstructed: "
                            + malformed.getClass().getSimpleName());
        }
    }

    /**
     * The core rejection reason of one wire rejection detail. Owner-side core rejections carry a
     * {@code REASON:message} prefix; the route's only unprefixed rejection is its
     * not-intended-owner refusal, which is a stale-owner condition for the dispatched command.
     */
    static RejectionReason coreReasonOf(String detail) {
        int separator = detail.indexOf(':');
        if (separator > 0) {
            try {
                RejectionReason prefixed = RejectionReason.valueOf(detail.substring(0, separator));
                if (prefixed != RejectionReason.NONE) {
                    return prefixed;
                }
            } catch (IllegalArgumentException notAReason) {
                // Not a prefixed core reason: fall through to the route-level default.
            }
        }
        return RejectionReason.STALE_OWNER;
    }

    /** The message part of one prefixed wire rejection detail. */
    static String coreMessageOf(String detail) {
        int separator = detail.indexOf(':');
        return separator >= 0 ? detail.substring(separator + 1) : detail;
    }

    // ------------------------------------------------------------------ wiring helpers --

    /**
     * Bridges the core live-command clock into the route's clocks: UTC, monotonic time, the
     * uncertainty bound and the synchronization health all come from the deployment's single
     * explicit clock source; this adapter never synthesizes health.
     */
    LiveCommandClocks bridgedClocks() {
        return new LiveCommandClocks() {
            @Override
            public Instant utcNow() {
                return clock.utcNow();
            }

            @Override
            public long monotonicNanos() {
                return clock.monotonicNanos();
            }

            @Override
            public Duration skewBound() {
                return clock.uncertaintyBound();
            }

            @Override
            public boolean healthy() {
                return clock.isSynchronized();
            }

            @Override
            public String toString() {
                return "LiveCommandClocks[bridged from " + clock + "]";
            }
        };
    }

    /** The private command listener this adapter owns (test-visible). */
    LiveCommandRoute route() {
        return route;
    }

    /** The actual bound port of the private listener (useful when configured with port 0). */
    public int actualPort() {
        return route.actualPort();
    }

    @Override
    public void close() {
        route.close();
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
            throw new IOException("Live command adapter SSL setup failed: " + failure.getMessage(), failure);
        }
    }

    private static @Nullable String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
