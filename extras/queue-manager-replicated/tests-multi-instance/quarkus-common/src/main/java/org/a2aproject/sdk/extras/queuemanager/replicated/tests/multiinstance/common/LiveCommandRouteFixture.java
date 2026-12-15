package org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance.common;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

import org.a2aproject.sdk.server.command.LiveCommandAdapter;
import org.a2aproject.sdk.server.command.LiveCommandClock;
import org.a2aproject.sdk.server.command.LiveCommandReply;
import org.a2aproject.sdk.server.common.quarkus.live.LiveCommandRoute;
import org.a2aproject.sdk.server.common.quarkus.live.LiveCommandRouteAdapter;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.spec.SendInputParams;
import org.jspecify.annotations.Nullable;

import io.vertx.core.Vertx;

/**
 * Test-only wiring of the reviewed private mutual-TLS cluster command route into the packaged fixture
 * node's core seam, using the existing {@link LiveCommandRouteAdapter}.
 *
 * <p>The adapter is programmatic opt-in only (it registers no CDI producer in production), so this
 * fixture provides the one: when the explicit fixture profile enables the lane, the producer starts the
 * real listener with real PKCS12 credentials, bridges the deployment's system clock, and binds the
 * node's {@link DefaultRequestHandler#receiveLiveCommand} as the owner-side receiver, so a forwarded
 * input runs through the same reauthorization, fenced acceptance and publication path as a local one.
 *
 * <p>Without the fixture opt-in the produced bean is an inert disabled adapter: it forwards nothing,
 * claims stay request-local, and every packaged legacy profile keeps its existing behavior. The
 * production JPA defaults and the NORMAL production gate are untouched.
 */
@ApplicationScoped
public class LiveCommandRouteFixture {

    private @Nullable LiveCommandRouteAdapter started;

    /**
     * The single fixture-only live-command clock. The two packaged nodes run as containers on one host, so the
     * host clock is the known shared test clock domain; when the explicit live fixture profile enables the
     * command lane, the produced clock attests synchronization within a small explicit bound, which the CDI
     * {@link DefaultRequestHandler} resolves through this same bean. Every other profile gets the unattested
     * {@link LiveCommandClock#systemUtc()} default, so remote-command admission stays fail-closed there and the
     * production default is unchanged.
     */
    @Produces
    @Singleton
    LiveCommandClock liveCommandClock() {
        if (!LiveFixtureProfile.commandEnabled()) {
            return LiveCommandClock.systemUtc();
        }
        return new AttestedFixtureClock();
    }

    /** One shared test clock domain: the host clock of the single test machine both nodes run on. */
    static final class AttestedFixtureClock implements LiveCommandClock {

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
            return true;
        }

        @Override
        public Duration uncertaintyBound() {
            return Duration.ofMillis(500);
        }
    }

    @Produces
    @Singleton
    LiveCommandAdapter liveCommandAdapter() {
        if (!LiveFixtureProfile.commandEnabled()) {
            return new DisabledAdapter();
        }
        // The same produced LiveCommandClock bean the CDI DefaultRequestHandler resolves: one explicit
        // fixture-only attestation shared by the route adapter and the handler.
        LiveCommandClock clock = jakarta.enterprise.inject.spi.CDI.current().select(LiveCommandClock.class).get();
        LiveFixtureProfile.CommandConfig config = LiveFixtureProfile.commandConfig();
        try {
            LiveCommandRouteAdapter adapter = LiveCommandRouteAdapter.start(Vertx.vertx(),
                    new LiveCommandRoute.Config(config.localNodeId(), config.host(), config.port(),
                            config.keystore(), config.keystorePassword(), config.truststore(),
                            config.truststorePassword(), config.allowlistedFingerprints(),
                            config.inboundLanePermits(), config.cacheCapacity(),
                            LiveCommandRoute.DEFAULT_MAX_BODY_BYTES, config.ownerReplyWait()),
                    config.peerAddresses(), clock);
            // The owner-side receiver resolves the node's real handler lazily: this producer itself runs
            // while the handler bean is being created, so the handler cannot be a direct dependency.
            adapter.bindReceiver((sender, command) -> {
                ClusterInstrumentation.trace("live-command-received", "sender=" + sender + " task="
                        + command.taskId() + " id=" + command.commandId());
                org.a2aproject.sdk.server.command.LiveCommandReply reply = jakarta.enterprise.inject.spi.CDI
                        .current().select(DefaultRequestHandler.class).get()
                        .receiveLiveCommand(sender, command);
                ClusterInstrumentation.trace("live-command-reply", "task=" + command.taskId() + " id="
                        + command.commandId() + " status=" + reply.status() + " rejection=" + reply.rejection()
                        + " message=" + reply.message());
                return reply;
            });
            started = adapter;
            ClusterInstrumentation.trace("phase5-live-command-route", "node=" + config.localNodeId()
                    + " port=" + config.port() + " actualPort=" + adapter.actualPort()
                    + " peers=" + config.peerAddresses().keySet());
            // Trace every dispatched command and its exact reply so the packaged evidence shows the private
            // lane's outcomes; the wrapper delegates identity minting and owner resolution unchanged.
            return new LiveCommandAdapter() {
                @Override
                public String localNodeIdentity() {
                    return adapter.localNodeIdentity();
                }

                @Override
                public String mintClaimOwner() {
                    return adapter.mintClaimOwner();
                }

                @Override
                public @Nullable String ownerNode(String claimOwner) {
                    return adapter.ownerNode(claimOwner);
                }

                @Override
                public LiveCommandReply send(String remoteNodeIdentity,
                        org.a2aproject.sdk.server.command.LiveCommand command) {
                    LiveCommandReply reply = adapter.send(remoteNodeIdentity, command);
                    ClusterInstrumentation.trace("live-command-sent", "target=" + remoteNodeIdentity
                            + " task=" + command.taskId() + " id=" + command.commandId() + " status="
                            + reply.status() + " rejection=" + reply.rejection() + " message=" + reply.message());
                    return reply;
                }
            };
        } catch (IOException failure) {
            throw new IllegalStateException("The Phase 5 live command route failed to start: " + failure, failure);
        }
    }

    void stop(@Observes @jakarta.annotation.Priority(1) io.quarkus.runtime.ShutdownEvent event) {
        if (started != null) {
            // Idempotent: the route and the produced adapter both guard double close.
            started.close();
        }
    }

    /** Inert adapter for every non-live profile: no forwarding, no cluster identity changes. */
    static final class DisabledAdapter implements LiveCommandAdapter {

        @Override
        public String localNodeIdentity() {
            return LiveFixtureProfile.nodeId();
        }

        @Override
        public LiveCommandReply send(String remoteNodeIdentity,
                org.a2aproject.sdk.server.command.LiveCommand command) {
            return LiveCommandReply.rejected(command,
                    org.a2aproject.sdk.server.command.LiveCommandReply.RejectionReason.UNSUPPORTED,
                    "the live command lane is not enabled in this profile");
        }
    }
}
