package org.a2aproject.sdk.server.common.quarkus.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveInputSession;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.AuthenticatedUser;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.command.LiveCommand;
import org.a2aproject.sdk.server.command.LiveCommandClock;
import org.a2aproject.sdk.server.command.LiveCommandReply;
import org.a2aproject.sdk.server.command.TransferableSubject;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenParams;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenResult;
import org.a2aproject.sdk.server.requesthandlers.LiveRequestExchange;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TextPart;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.vertx.core.Vertx;

/**
 * Phase 5 (T03a) focused evidence for the reference bridge between the reviewed private
 * mutual-TLS command route and the core live-command forwarding seam. Two real
 * {@code DefaultRequestHandler} nodes share one task store and are connected only through their
 * real TLS command routes: the ingress plans and mints the core command, the bridge conveys it
 * with the exact owner/epoch and immutable expiry, the owner reauthorizes the transferred subject
 * through the same core path, and the committed reply is tied to the exact command. Everything
 * runs in-process against real Vert.x TLS listeners; nothing here uses a mock transport.
 */
@Timeout(60)
class Phase5LiveCommandAdapterTest {

    static final String PASSWORD = "live-command-fixture";
    static final Instant T0 = Instant.parse("2026-12-15T00:00:00Z");
    static final Duration SKEW = Duration.ofSeconds(1);
    static final Duration BUDGET = Duration.ofSeconds(30);

    static Vertx vertx;
    static Path keystoreOwner;
    static Path keystoreIngress;
    static Path keystoreRogue;
    static Path sharedTruststore;
    static String fingerprintOwner;
    static String fingerprintIngress;

    @TempDir
    static Path work;

    @BeforeAll
    static void startTopology() throws Exception {
        vertx = Vertx.vertx();
        keystoreOwner = keystore("node-owner");
        keystoreIngress = keystore("node-ingress");
        keystoreRogue = keystore("node-rogue");
        fingerprintOwner = fingerprint(keystoreOwner);
        fingerprintIngress = fingerprint(keystoreIngress);
        sharedTruststore = truststore();
    }

    @AfterAll
    static void stopTopology() {
        if (vertx != null) {
            vertx.close();
        }
    }

    // ------------------------------------------------------------------ focused tests --

    @Test
    void forwardedInputCommitsOnTheRemoteOwnerOverMutualTls() throws Exception {
        try (BridgeRig rig = new BridgeRig()) {
            try (LiveRequestExchange ownerExchange = rig.owner.handler.onOpenLiveExchange(authenticated("alice"));
                    LiveRequestExchange ingressExchange =
                            rig.ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                LiveOpenResult opened = ownerExchange.open(LiveOpenParams.input(openingInput()));
                String taskId = opened.taskId();
                Task openedTask = opened.baseline();
                assertNotNull(openedTask, "the opening result carries the committed task");
                ExecutionClaim claim = rig.store.currentExecutionClaim(taskId);
                assertNotNull(claim);
                assertEquals("node-owner", claim.owner(), "the owner mints claim owners in the node-identity form");

                // The ingress input has no local owner: the core plans remote forwarding over the bridge.
                LiveOpenResult forwarded = ingressExchange
                        .open(LiveOpenParams.input(input(taskId, openedTask.contextId(), "remote-hello")));
                assertEquals(opened.generation() + 1, forwarded.generation());
                assertEquals(forwarded.generation(), forwarded.lastGeneration());
                assertNotNull(forwarded.baseline());
                assertEquals(forwarded.generation(), rig.store.readSnapshot(taskId).task().generation(),
                        "the remote owner committed the input");

                // The owner-side command preserved the exact core context end-to-end.
                assertEquals(1, rig.capturedCommands.size(), "exactly one owner-side command");
                LiveCommand captured = rig.capturedCommands.get(0);
                assertEquals("node-ingress", rig.capturedSenders.get(0),
                        "only the route-authenticated peer identity reaches the core");
                assertEquals(claim.owner(), captured.claimOwner());
                assertEquals(claim.epoch(), captured.claimEpoch());
                assertEquals(taskId, captured.taskId());
                assertEquals(openedTask.contextId(), captured.contextId());
                assertEquals(T0.plus(BUDGET).minus(SKEW), captured.expiresAt(),
                        "the immutable absolute expiry is preserved exactly");
                assertEquals(new TransferableSubject("alice", Map.of()), captured.subject());
                assertEquals("1.1", captured.requestedProtocolVersion());
                List<String> texts = new ArrayList<>();
                captured.input().message().parts().forEach(part -> {
                    if (part instanceof TextPart text) {
                        texts.add(text.text());
                    }
                });
                assertEquals(List.of("remote-hello"), texts);
            }
        }
    }

    @Test
    void committedReplyIsTiedToTheExactCommandAndEpoch() throws Exception {
        try (BridgeRig rig = new BridgeRig()) {
            OpenedTask opened = rig.openLiveTaskOnOwner("alice");
            LiveCommand command = rig.command(opened, "committed-tie");
            LiveCommandReply reply = rig.ingress.adapter.send("node-owner", command);
            assertEquals(LiveCommandReply.Status.COMMITTED, reply.status());
            assertTrue(reply.matchesCommand(command), "the reply is tied to the exact command and epoch");
            assertNotNull(reply.committedTask());
            assertEquals(opened.task.generation() + 1, reply.committedTask().generation());
            assertNotNull(reply.batchRange());
            assertEquals(reply.committedTask().generation(), reply.batchRange().lastGeneration());

            // A reply that is not tied to the dispatched claim epoch proves nothing and stays unknown.
            LiveClusterCommandReply wrongEpoch = LiveClusterCommandReply.committed(command.commandId(),
                    command.claimEpoch() + 1, JsonUtil.OBJECT_MAPPER.toJson(reply.committedTask()), 5, 6);
            assertEquals(LiveCommandReply.Status.UNKNOWN, LiveCommandRouteAdapter.toCoreReply(wrongEpoch, command)
                    .status());
            // A committed payload that cannot be reconstructed preserves uncertainty, never a rejection.
            LiveClusterCommandReply garbage = LiveClusterCommandReply.committed(command.commandId(),
                    command.claimEpoch(), "{not-a-task", 5, 6);
            assertEquals(LiveCommandReply.Status.UNKNOWN, LiveCommandRouteAdapter.toCoreReply(garbage, command)
                    .status());
        }
    }

    @Test
    void staleOwnerEpochIsRejectedThroughTheRouteWithoutSideEffects() throws Exception {
        try (BridgeRig rig = new BridgeRig()) {
            OpenedTask opened = rig.openLiveTaskOnOwner("alice");
            LiveCommand stale = new LiveCommand("command-stale-epoch", opened.claim.owner(),
                    opened.claim.epoch() + 1, opened.task.id(), opened.task.contextId(), null, "1.1",
                    new TransferableSubject("alice", Map.of()), input(opened.task.id(), opened.task.contextId(),
                            "stale-message"),
                    T0.plus(BUDGET).minus(SKEW));
            LiveCommandReply reply = rig.ingress.adapter.send("node-owner", stale);
            assertEquals(LiveCommandReply.Status.REJECTED, reply.status());
            assertEquals(LiveCommandReply.RejectionReason.STALE_OWNER, reply.rejection(),
                    "the exact owner/epoch fence is conveyed through the wire mapping");
            assertEquals(opened.task.generation(), rig.store.readSnapshot(opened.task.id()).task().generation(),
                    "a stale owner never mutates the task");
        }
    }

    @Test
    void expiredCommandIsRefusedBeforeCacheAdmissionOrMutation() throws Exception {
        try (BridgeRig rig = new BridgeRig()) {
            OpenedTask opened = rig.openLiveTaskOnOwner("alice");
            LiveCommand command = rig.command(opened, "expired");
            try {
                // At the owner's admission boundary (ownerUtcNow + S == expiresAt) the route refuses the
                // command before cache admission, mailbox reservation or mutation.
                rig.clock.advance(BUDGET.minus(SKEW));
                LiveCommandReply boundary = rig.ingress.adapter.send("node-owner", command);
                assertEquals(LiveCommandReply.Status.REJECTED, boundary.status());
                assertEquals(LiveCommandReply.RejectionReason.EXPIRED, boundary.rejection());
                assertEquals(opened.task.generation(),
                        rig.store.readSnapshot(opened.task.id()).task().generation());
                assertNull(rig.owner.adapter.route().cache().record("node-ingress", command.commandId()),
                        "the expired command leaves no cache record");

                // Past the horizon the bridge itself declines to dispatch anything at all.
                rig.clock.advance(SKEW);
                LiveCommandReply notDispatched = rig.ingress.adapter.send("node-owner", command);
                assertEquals(LiveCommandReply.Status.REJECTED, notDispatched.status());
                assertEquals(LiveCommandReply.RejectionReason.EXPIRED, notDispatched.rejection());
                assertTrue(notDispatched.message().contains("nothing was dispatched"));
            } finally {
                rig.clock.reset();
            }
        }
    }

    @Test
    void reauthorizationDenialSurfacesAsTaskNotFoundAtIngress() throws Exception {
        try (BridgeRig rig = new BridgeRig(denyAlice())) {
            OpenedTask opened = rig.openLiveTaskOnOwner("alice");
            try (LiveRequestExchange exchange = rig.ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                // The owner reauthorizes the forwarded subject with the same deployment policy and the
                // denial reaches the ingress as the same typed error as a local one.
                TaskNotFoundError denied = assertThrows(TaskNotFoundError.class,
                        () -> exchange.open(LiveOpenParams.input(input(opened.task.id(), opened.task.contextId(),
                                "denied-message"))));
                assertNotNull(denied);
            }
            assertEquals(opened.task.generation(), rig.store.readSnapshot(opened.task.id()).task().generation(),
                    "a denied subject never mutates the task");
        }
    }

    @Test
    void untrustedCertificatePeerPreservesUncertainty() throws Exception {
        try (BridgeRig rig = new BridgeRig()) {
            OpenedTask opened = rig.openLiveTaskOnOwner("alice");
            LiveCommand command = rig.command(opened, "rogue");
            try (LiveCommandRouteAdapter rogue = LiveCommandRouteAdapter.start(vertx,
                    new LiveCommandRoute.Config("node-rogue", "localhost", 0, keystoreRogue, PASSWORD,
                            sharedTruststore, PASSWORD, Map.of(), 4, 8, LiveCommandRoute.DEFAULT_MAX_BODY_BYTES,
                            LiveCommandRoute.DEFAULT_OWNER_REPLY_WAIT),
                    Map.of("node-owner", URI.create("https://localhost:" + rig.owner.adapter.actualPort())),
                    rig.clock)) {
                // The owner does not trust the rogue certificate: the exchange fails after dispatch
                // initiation and the outcome stays unknown, never a fabricated reply.
                LiveCommandReply refused = rogue.send("node-owner", command);
                assertEquals(LiveCommandReply.Status.UNKNOWN, refused.status());
                assertEquals(opened.task.generation(),
                        rig.store.readSnapshot(opened.task.id()).task().generation());
            }
        }
    }

    @Test
    void unhealthyClockFailsClosedBeforeDispatch() throws Exception {
        try (BridgeRig rig = new BridgeRig()) {
            OpenedTask opened = rig.openLiveTaskOnOwner("alice");
            try {
                rig.clock.synchronizedClock = false;
                // The bridge itself fails closed for new commands when health is unavailable.
                LiveCommandReply declined = rig.ingress.adapter.send("node-owner", rig.command(opened, "unhealthy"));
                assertEquals(LiveCommandReply.Status.REJECTED, declined.status());
                assertEquals(LiveCommandReply.RejectionReason.CLOCK_UNSYNCHRONIZED, declined.rejection());
                assertTrue(rig.capturedCommands.isEmpty(), "nothing reached the owner");
                assertEquals(opened.task.generation(),
                        rig.store.readSnapshot(opened.task.id()).task().generation());
            } finally {
                rig.clock.synchronizedClock = true;
            }
        }
    }

    @Test
    void duplicateCommandObservesTheOriginalResultWithoutReExecution() throws Exception {
        try (BridgeRig rig = new BridgeRig()) {
            OpenedTask opened = rig.openLiveTaskOnOwner("alice");
            LiveCommand command = rig.command(opened, "duplicate");
            LiveCommandReply first = rig.ingress.adapter.send("node-owner", command);
            assertEquals(LiveCommandReply.Status.COMMITTED, first.status());
            // The bridge never replays on its own; a deliberate duplicate observes the original result.
            LiveCommandReply duplicate = rig.ingress.adapter.send("node-owner", command);
            assertEquals(LiveCommandReply.Status.COMMITTED, duplicate.status());
            assertEquals(first.committedTask().generation(), duplicate.committedTask().generation());
            assertEquals(first.batchRange(), duplicate.batchRange());
            assertEquals(1, rig.capturedCommands.size(), "the duplicate never reaches the core a second time");
            assertEquals(opened.task.generation() + 1,
                    rig.store.readSnapshot(opened.task.id()).task().generation(),
                    "the input executed exactly once");
        }
    }

    @Test
    void claimOwnersAreMintedInConveyableFormAndResolveBothForms() throws Exception {
        try (BridgeRig rig = new BridgeRig()) {
            assertEquals("node-ingress", rig.ingress.adapter.mintClaimOwner());
            assertEquals("node-ingress", rig.ingress.adapter.localNodeIdentity());
            assertEquals("node-owner", rig.ingress.adapter.ownerNode("node-owner"));
            assertEquals("node-owner", rig.ingress.adapter.ownerNode("node-owner/uuid-legacy"),
                    "the core default owner form still resolves");
            assertEquals("node-x", rig.ingress.adapter.ownerNode("node-x"));
        }
    }

    @Test
    void unboundReceiverFailsClosed() throws Exception {
        try (BridgeRig rig = new BridgeRig(null, false)) {
            OpenedTask opened = rig.openLiveTaskOnOwner("alice");
            LiveCommand command = rig.command(opened, "unbound");
            LiveCommandReply reply = rig.ingress.adapter.send("node-owner", command);
            assertEquals(LiveCommandReply.Status.REJECTED, reply.status());
            assertEquals(LiveCommandReply.RejectionReason.UNSUPPORTED, reply.rejection());
            assertEquals(opened.task.generation(), rig.store.readSnapshot(opened.task.id()).task().generation(),
                    "no side effect without a bound core receiver");
        }
    }

    // ------------------------------------------------------------------ rig --

    /** Controllable core clock shared by both nodes: deterministic UTC and health. */
    static final class MutableClock implements LiveCommandClock {
        volatile Instant now = T0;
        volatile long monotonic;
        volatile boolean synchronizedClock = true;

        void advance(Duration by) {
            now = now.plus(by);
            monotonic += by.toNanos();
        }

        void reset() {
            now = T0;
            monotonic = 0;
            synchronizedClock = true;
        }

        @Override
        public Instant utcNow() {
            return now;
        }

        @Override
        public long monotonicNanos() {
            return monotonic;
        }

        @Override
        public boolean isSynchronized() {
            return synchronizedClock;
        }

        @Override
        public Duration uncertaintyBound() {
            return SKEW;
        }
    }

    /** One cluster node: a real adapter over a real TLS route bridged to a real core handler. */
    static final class Node implements AutoCloseable {
        final String nodeName;
        final LiveCommandRouteAdapter adapter;
        final DefaultRequestHandler handler;
        final MainEventBusProcessor processor;
        /**
         * The blocking live-event consumer loop must never run on the caller thread: a live task's
         * queue stays open for future inputs, so {@code EventConsumer.consumeAll} polls until the
         * exchange closes. Run it on this dedicated bounded daemon pool (the reference/common
         * fixture pattern) and shut it down deterministically in {@link #close()}.
         */
        final ThreadPoolExecutor consumerExecutor;
        /** Released at node close so a live agent holding its claim stops deterministically. */
        final CountDownLatch agentStop = new CountDownLatch(1);

        Node(String nodeName, Path keystore, Map<String, URI> addresses, MutableClock clock, InMemoryTaskStore store,
                @Nullable TaskAuthorizationProvider authorizationProvider) throws IOException {
            this.nodeName = nodeName;
            this.consumerExecutor = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(16), runnable -> {
                        Thread thread = new Thread(runnable, "a2a-test-live-consumer-" + nodeName);
                        thread.setDaemon(true);
                        return thread;
                    });
            this.adapter = LiveCommandRouteAdapter.start(vertx,
                    new LiveCommandRoute.Config(nodeName, "localhost", 0, keystore, PASSWORD, sharedTruststore,
                            PASSWORD, Map.of(fingerprintOwner, "node-owner", fingerprintIngress, "node-ingress"),
                            16, 64, LiveCommandRoute.DEFAULT_MAX_BODY_BYTES,
                            LiveCommandRoute.DEFAULT_OWNER_REPLY_WAIT),
                    addresses, clock);
            MainEventBus bus = new MainEventBus();
            InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
            MainEventBusProcessor built = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
            built.setPushNotificationExecutor(Runnable::run);
            this.processor = built;
            this.handler = DefaultRequestHandler.builder()
                    .agentExecutor(heldLiveExecutor()).taskStore(store).queueManager(queues)
                    .pushConfigStore(new InMemoryPushNotificationConfigStore()).mainEventBusProcessor(built)
                    .executor(consumerExecutor).eventConsumerExecutor(consumerExecutor)
                    .authorizationRequired(false).authorizationProvider(authorizationProvider)
                    .liveCommandClock(clock).liveCommandAdapter(adapter).build();
        }

        @Override
        public void close() {
            // The private listener and its lane are the only resources this rig owns directly; the
            // in-process event processor uses daemon threads and needs no explicit stop here.
            adapter.close();
            // Interrupt the blocking consumer loops and the held live agents so they exit now
            // instead of idling until JVM exit, and release their claims deterministically.
            consumerExecutor.shutdownNow();
            agentStop.countDown();
            try {
                consumerExecutor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        /**
         * A real live agent: marks the session ready and then keeps holding the task's execution
         * claim until the node closes. An agent that returned at once would exit and release the
         * claim immediately, so no live claim would ever exist for the forwarded commands.
         */
        LiveAgentExecutor heldLiveExecutor() {
            return new LiveAgentExecutor() {
                @Override
                public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
                }

                @Override
                public void executeLive(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter,
                        LiveInputSession session) {
                    session.markReady();
                    try {
                        agentStop.await();
                    } catch (InterruptedException stopped) {
                        // Node teardown interrupts the held agent: its claim is released on exit.
                    }
                }
            };
        }
    }

    /** The live task opened on the owner through the public exchange path. */
    record OpenedTask(Task task, ExecutionClaim claim) {
    }

    /**
     * The two-node rig: one shared store and clock, an owner and an ingress connected only through
     * their private mutual-TLS command routes.
     */
    static final class BridgeRig implements AutoCloseable {
        final InMemoryTaskStore store = new InMemoryTaskStore(true);
        final MutableClock clock = new MutableClock();
        final Node owner;
        final Node ingress;
        final List<String> capturedSenders = new ArrayList<>();
        final List<LiveCommand> capturedCommands = new ArrayList<>();

        BridgeRig() throws IOException {
            this(null, true);
        }

        BridgeRig(@Nullable TaskAuthorizationProvider ownerAuthorization) throws IOException {
            this(ownerAuthorization, true);
        }

        BridgeRig(@Nullable TaskAuthorizationProvider ownerAuthorization, boolean bindOwnerReceiver)
                throws IOException {
            owner = new Node("node-owner", keystoreOwner, Map.of(), clock, store, ownerAuthorization);
            ingress = new Node("node-ingress", keystoreIngress,
                    Map.of("node-owner", URI.create("https://localhost:" + owner.adapter.actualPort())), clock,
                    store, null);
            ingress.adapter.bindReceiver(ingress.handler::receiveLiveCommand);
            if (bindOwnerReceiver) {
                owner.adapter.bindReceiver((sender, command) -> {
                    capturedSenders.add(sender);
                    capturedCommands.add(command);
                    return owner.handler.receiveLiveCommand(sender, command);
                });
            }
        }

        OpenedTask openLiveTaskOnOwner(String username) {            try (LiveRequestExchange exchange = owner.handler.onOpenLiveExchange(authenticated(username))) {
                LiveOpenResult opened = exchange.open(LiveOpenParams.input(openingInput()));
                Task task = opened.baseline();
                assertNotNull(task);
                ExecutionClaim claim = store.currentExecutionClaim(opened.taskId());
                assertNotNull(claim);
                return new OpenedTask(task, claim);
            }
        }

        /** A core command for the owner-held task, matching the current claim exactly. */
        LiveCommand command(OpenedTask opened, String text) {
            return new LiveCommand("command-" + text.hashCode(), opened.claim().owner(),
                    opened.claim().epoch(), opened.task().id(), opened.task().contextId(), null, "1.1",
                    new TransferableSubject("alice", Map.of()),
                    input(opened.task().id(), opened.task().contextId(), text), T0.plus(BUDGET).minus(SKEW));
        }

        @Override
        public void close() {
            ingress.close();
            owner.close();
        }
    }

    // ------------------------------------------------------------------ fixtures --

    /** Denies every write and read for alice, mirroring the core reauthorization fixture. */
    static TaskAuthorizationProvider denyAlice() {
        return new TaskAuthorizationProvider() {
            @Override
            public boolean checkRead(ServerCallContext context, String taskId, TaskOperation operation) {
                return !"alice".equals(context.getUser().getUsername());
            }

            @Override
            public boolean checkWrite(ServerCallContext context, String taskId, TaskOperation operation) {
                return !"alice".equals(context.getUser().getUsername());
            }

            @Override
            public boolean checkCreate(ServerCallContext context, TaskOperation operation) {
                return true;
            }

            @Override
            public boolean isTaskRecorded(String taskId) {
                return true;
            }

            @Override
            public void recordOwnership(ServerCallContext context, String taskId, TaskOperation operation) {
            }
        };
    }

    static ServerCallContext authenticated(String username) {
        return new ServerCallContext(new AuthenticatedUser(username, Map.of()), Map.of(), Set.of(), "1.1");
    }

    /** The opening input of a new live task: a message without task or context identity. */
    static SendInputParams openingInput() {
        return SendInputParams.builder().message(Message.builder().messageId("message-opening")
                .role(Message.Role.ROLE_USER).parts(List.of(new TextPart("opening"))).build()).build();
    }

    static SendInputParams input(String taskId, String contextId, String text) {
        return SendInputParams.builder().message(Message.builder().taskId(taskId).contextId(contextId)
                .messageId("message-" + text.hashCode()).role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart(text))).build()).build();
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
        Path file = work.resolve("bridge-truststore.p12");
        importCert("node-owner", file);
        importCert("node-ingress", file);
        return file;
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

    static void importCert(String alias, Path truststore) throws IOException {
        Path cert = work.resolve(alias + ".pem");
        runKeytool("-exportcert", "-rfc", "-alias", alias, "-keystore",
                work.resolve(alias + ".p12").toString(), "-storepass", PASSWORD, "-storetype", "PKCS12", "-file",
                cert.toString());
        runKeytool("-importcert", "-alias", alias, "-file", cert.toString(), "-keystore", truststore.toString(),
                "-storepass", PASSWORD, "-storetype", "PKCS12", "-noprompt");
    }
}
