package org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;
import org.a2aproject.sdk.A2A;
import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.InputOutcome;
import org.a2aproject.sdk.client.LiveSession;
import org.a2aproject.sdk.client.LiveSessionOptions;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.transport.grpc.GrpcManagedChannelOptions;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransport;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransportConfigBuilder;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.testutils.docker.RequiresDocker;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Phase 5 (T03a/T03b) missing packaged PUBLIC live evidence: real public A2A SDK gRPC ingress on both actual
 * packaged Quarkus nodes, the durable shared JPA authority, and the reviewed private mutual-TLS command route.
 *
 * <p>Both nodes boot from the real packaged app images in the explicit test-only fixture profile
 * ({@code a2a.test.phase5-live-fixture=true}), which declares the Quarkus test launch profile for the gated gRPC
 * live fixture registration while leaving the NORMAL production gate and every production JPA default untouched:
 * {@code LiveMultiInstanceTest} still proves that an un-opted packaged runner refuses the fixture at
 * startup.
 *
 * <p>Coverage: the ordinary gRPC 1.0 public control; a public gRPC live opener on A with a subsequent input
 * forwarded from B over the actual private command route to A's ready live owner, asserted through the exact
 * committed acknowledgement, the single owner-side delivery, the authenticated embedded caller on both nodes
 * and the same command ID correlated across B's send and A's receive/COMMITTED reply; and positive combined
 * enrollment (inline webhook configuration) at the opener, visible on both nodes before the first eligible
 * webhook delivery. No admin route substitutes for a public client call: the admin surface is used only for
 * barrier control and trace evidence, exactly as the accepted authority races do.
 */
@Testcontainers
@RequiresDocker
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 20, unit = TimeUnit.MINUTES)
public class LivePublicMultiInstanceTest {

    private static final String KEYSTORE_PASSWORD = "phase5-live";
    private static final String BASIC_AUTH = "Basic bGl2ZXVzZXI6bGl2ZXBhc3M=";
    private static final String PRIVATE_ENDPOINT = "grpc://p5-live-private";

    private static MultiInstanceCluster cluster;
    private static MultiInstanceCluster.Node live1;
    private static MultiInstanceCluster.Node live2;
    private static Path work;

    @BeforeAll
    static void setup() throws Exception {
        cluster = new MultiInstanceCluster();
        cluster.startInfrastructure();

        work = Files.createTempDirectory("phase5-live-public");
        Path keystore1 = keystore("live1");
        Path keystore2 = keystore("live2");
        Path truststore = truststore(List.of("live1", "live2"));
        String fingerprint1 = fingerprint(keystore1);
        String fingerprint2 = fingerprint(keystore2);
        Map<String, String> peers = Map.of(
                "live1", "https://app1:9443",
                "live2", "https://app2:9444");
        Map<String, String> fingerprints = Map.of(
                fingerprint1, "live1",
                fingerprint2, "live2");

        live1 = cluster.startLiveNode("app1", 8081, "../quarkus-app-1", "live1", 9443, keystore1, truststore,
                KEYSTORE_PASSWORD, peers, fingerprints);
        live2 = cluster.startLiveNode("app2", 8082, "../quarkus-app-2", "live2", 9444, keystore2, truststore,
                KEYSTORE_PASSWORD, peers, fingerprints);
    }

    @AfterAll
    static void teardown() {
        if (cluster != null) {
            cluster.stop();
        }
    }

    // ---- fixture helpers ----

    private static void runKeytool(String... args) throws IOException {
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        List<String> command = new ArrayList<>(List.of(keytool));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            if (process.waitFor() != 0) {
                throw new IOException("keytool failed: " + output);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("keytool interrupted");
        }
    }

    private static Path keystore(String alias) throws IOException {
        Path file = work.resolve(alias + ".p12");
        runKeytool("-genkeypair", "-alias", alias, "-dname", "CN=" + alias, "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "1", "-ext", "SAN=dns:localhost,dns:" + alias + ",dns:app1,dns:app2", "-keystore",
                file.toString(), "-storepass", KEYSTORE_PASSWORD, "-storetype", "PKCS12");
        return file;
    }

    private static Path truststore(List<String> aliases) throws IOException {
        Path file = work.resolve("truststore.p12");
        for (String alias : aliases) {
            Path cert = work.resolve(alias + ".pem");
            runKeytool("-exportcert", "-rfc", "-alias", alias, "-keystore",
                    work.resolve(alias + ".p12").toString(), "-storepass", KEYSTORE_PASSWORD, "-storetype", "PKCS12",
                    "-file", cert.toString());
            runKeytool("-importcert", "-alias", alias, "-file", cert.toString(), "-keystore", file.toString(),
                    "-storepass", KEYSTORE_PASSWORD, "-storetype", "PKCS12", "-noprompt");
        }
        return file;
    }

    /** SHA-256 of the certificate's DER encoding, exactly as the command route's allowlist expects. */
    private static String fingerprint(Path keystore) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(keystore)) {
            store.load(input, KEYSTORE_PASSWORD.toCharArray());
        }
        byte[] encoded = store.getCertificate(store.aliases().nextElement()).getEncoded();
        StringBuilder out = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(encoded)) {
            out.append(String.format("%02x", b));
        }
        return out.toString();
    }

    private static AgentCard grpcCard(MultiInstanceCluster.Node node, String version) throws Exception {
        AgentCard fetched = A2A.getAgentCard(node.url);
        return AgentCard.builder(fetched)
                .supportedInterfaces(List.of(new AgentInterface(TransportProtocol.GRPC.asString(),
                        "localhost:" + node.container.getMappedPort(node.port), null, version)))
                .build();
    }

    /** The public gRPC live fixture client: 1.1 streaming with the explicit live-fixture opt-in. */
    private static Client liveClient(MultiInstanceCluster.Node node) throws Exception {
        return Client.builder(grpcCard(node, "1.1"))
                .withTransport(GrpcTransport.class, new GrpcTransportConfigBuilder()
                        .managedChannel(GrpcManagedChannelOptions.builder().usePlaintext()
                                .authentication(Map.of("authorization", BASIC_AUTH)).build())
                        .enableLiveFixture())
                .clientConfig(new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true).build())
                .build();
    }

    /** The ordinary public gRPC client on the registered 1.0 tuple: the ordinary success control. */
    private static Client ordinaryClient(MultiInstanceCluster.Node node) throws Exception {
        return Client.builder(grpcCard(node, "1.0"))
                .withTransport(GrpcTransport.class, new GrpcTransportConfigBuilder()
                        .managedChannel(GrpcManagedChannelOptions.builder().usePlaintext()
                                .authentication(Map.of("authorization", BASIC_AUTH)).build()))
                .clientConfig(new ClientConfig.Builder().setProtocolVersion("1.0").setStreaming(false).build())
                .build();
    }

    private static SendInputParams input(String id, @Nullable Task task, String text,
            @Nullable TaskPushNotificationConfig config) {
        Message.Builder builder = Message.builder().messageId(id).role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart(text)));
        if (task != null) {
            builder.taskId(task.id()).contextId(task.contextId());
        }
        MessageSendConfiguration configuration = config == null ? null
                : new MessageSendConfiguration(null, null, config, false);
        return SendInputParams.from(new MessageSendParams(builder.build(), configuration, null));
    }

    /**
     * The task's currently visible push configuration at the node, read through the public get-by-id query
     * with the exact enrolled configuration id, or {@code null} while not yet visible.
     */
    private static @Nullable TaskPushNotificationConfig visibleConfig(MultiInstanceCluster.Node node, String taskId,
            String configId, String expectedUrl) {
        try (Client client = ordinaryClient(node)) {
            TaskPushNotificationConfig config = client.getTaskPushNotificationConfiguration(
                    new org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams(taskId, configId, null), null);
            return expectedUrl.equals(config.url()) ? config : null;
        } catch (Exception notVisibleYet) {
            if (CONFIG_FAILURE_REPORTED.compareAndSet(false, true)) {
                System.out.println("PHASE5-DIAG config query failed at " + node.name + ": " + notVisibleYet);
            }
            return null;
        }
    }

    private static final java.util.concurrent.atomic.AtomicBoolean CONFIG_FAILURE_REPORTED = new java.util.concurrent.atomic.AtomicBoolean();

    private static void awaitVisibleConfig(MultiInstanceCluster.Node node, String taskId, String configId, String url) {
        await().atMost(Duration.ofSeconds(30))
                .until(() -> visibleConfig(node, taskId, configId, url) != null);
    }

    private static String imageId(GenericContainer<?> container) {
        try {
            return container.getDockerClient().inspectContainerCmd(container.getContainerId()).exec().getImageId();
        } catch (Exception e) {
            return "<unavailable: " + e + ">";
        }
    }

    /** Compact node diagnostics: the instrumentation trace plus a log tail, for failure analysis. */
    private static String diagnostics(MultiInstanceCluster.Node node) {
        StringBuilder out = new StringBuilder("\n--- node " + node.name + " trace ---\n");
        try {
            for (var line : node.trace()) {
                out.append(line).append('\n');
            }
        } catch (Exception e) {
            out.append("<trace unavailable: ").append(e).append(">\n");
        }
        out.append("--- node ").append(node.name).append(" log tail ---\n");
        String[] lines = node.logs().split("\\n");
        for (int i = Math.max(0, lines.length - 250); i < lines.length; i++) {
            out.append(lines[i]).append('\n');
        }
        return out.toString();
    }

    /** The durable execution-owner anchor state as both nodes and the database see it. */
    private static String claimState(String taskId) {
        StringBuilder out = new StringBuilder("\n--- execution-owner anchor for task " + taskId + " ---\n");
        for (MultiInstanceCluster.Node node : List.of(live1, live2)) {
            try {
                out.append(node.name).append(" current=")
                        .append(cluster.adminJson(node, "GET", "/phase5/authority/current?task=" + taskId))
                        .append('\n');
            } catch (Exception e) {
                out.append(node.name).append(" current=<unavailable: ").append(e).append(">\n");
            }
        }
        try {
            String rows = cluster.query(
                    "SELECT task_id, owner_id, mode, owner_epoch FROM a2a_task_execution_owners WHERE task_id = ?",
                    rs -> {
                        StringBuilder rowOut = new StringBuilder();
                        while (rs.next()) {
                            rowOut.append("[").append(rs.getString(1)).append(" owner=").append(rs.getString(2))
                                    .append(" mode=").append(rs.getString(3)).append(" epoch=").append(rs.getLong(4))
                                    .append("] ");
                        }
                        return rowOut.toString();
                    }, taskId);
            out.append("postgres rows=").append(rows).append('\n');
        } catch (Exception e) {
            out.append("postgres rows=<unavailable: ").append(e).append(">\n");
        }
        return out.toString();
    }

    /** Extracts the {@code id=<commandId>} token from a live-command trace detail. */
    private static String commandIdOf(JsonObject traceLine) {
        String detail = traceLine.get("detail").getAsString();
        int idAt = detail.indexOf("id=");
        int end = detail.indexOf(' ', idAt);
        return detail.substring(idAt + 3, end < 0 ? detail.length() : end);
    }

    // ---- evidence ----

    @Test
    @Order(1)
    void bothLiveNodesBootedTheExplicitFixtureProfileWithThePrivateCommandLane() throws Exception {
        JsonObject node1 = live1.nodeInfo();
        JsonObject node2 = live2.nodeInfo();
        System.out.println("PHASE5-EVIDENCE live1=" + node1);
        System.out.println("PHASE5-EVIDENCE live2=" + node2);
        System.out.println("PHASE5-EVIDENCE live1 container=" + live1.container.getContainerId() + " image="
                + imageId(live1.container));
        System.out.println("PHASE5-EVIDENCE live2 container=" + live2.container.getContainerId() + " image="
                + imageId(live2.container));
        assertNotEquals(node1.get("bootId").getAsString(), node2.get("bootId").getAsString());
        assertEquals(1L, cluster.storedEpoch());
        assertTrue(cluster.adminJson(live1, "GET", "/phase5/authority/schema").get("installed").getAsBoolean(),
                "the durable execution-owner schema is installed for live1");
        assertTrue(cluster.adminJson(live2, "GET", "/phase5/authority/schema").get("installed").getAsBoolean(),
                "the durable execution-owner schema is installed for live2");
        assertTrue(!live1.trace("liveCohort=true", "phase5-live-store").isEmpty(),
                "live1 uses the fixture store alternative");
        assertTrue(!live2.trace("liveCohort=true", "phase5-live-store").isEmpty(),
                "live2 uses the fixture store alternative");
        // Public discovery keeps the experimental entry private and user artifacts unadvertised. The gated
        // ordinary gRPC 1.0 tuple is the plan's explicit reference-route registration; the experimental 1.1 live
        // fixture tuple never reaches either discovery card.
        AgentCard publicCard = A2A.getAgentCard(live1.url);
        assertTrue(publicCard.capabilities().streaming());
        assertTrue(publicCard.capabilities().pushNotifications());
        assertFalse(publicCard.capabilities().userArtifacts(), "ordinary public discovery keeps userArtifacts off");
        assertTrue(publicCard.supportedInterfaces().stream()
                .noneMatch(descriptor -> PRIVATE_ENDPOINT.equals(descriptor.url())),
                "ordinary public discovery omits the experimental live fixture entry");
        assertTrue(publicCard.supportedInterfaces().stream()
                .noneMatch(descriptor -> TransportProtocol.GRPC.asString().equals(descriptor.protocolBinding())
                        && "1.1".equals(descriptor.protocolVersion())),
                "the experimental 1.1 live fixture tuple is not added to public discovery");
        assertTrue(publicCard.supportedInterfaces().stream()
                .anyMatch(descriptor -> TransportProtocol.GRPC.asString().equals(descriptor.protocolBinding())
                        && "1.0".equals(descriptor.protocolVersion())),
                "the gated ordinary gRPC 1.0 reference tuple is exposed at the registered endpoint");
    }

    @Test
    @Order(2)
    void ordinaryGrpcPublicControlSucceedsOnBothLiveNodes() throws Exception {
        try (Client client1 = ordinaryClient(live1)) {
            Task task = sendOrdinary(client1, "p5-ordinary-1", "ordinary grpc control on live1");
            assertNotNull(task, "the ordinary 1.0 gRPC control creates a task on live1");
            System.out.println("PHASE5-EVIDENCE ordinary 1.0 gRPC control on live1 created " + task.id()
                    + " state=" + task.status().state());
        }
        try (Client client2 = ordinaryClient(live2)) {
            Task task = sendOrdinary(client2, "p5-ordinary-2", "ordinary grpc control on live2");
            assertNotNull(task, "the ordinary 1.0 gRPC control creates a task on live2");
            System.out.println("PHASE5-EVIDENCE ordinary 1.0 gRPC control on live2 created " + task.id()
                    + " state=" + task.status().state());
        }
    }

    /** One ordinary blocking send through the public gRPC 1.0 tuple. */
    private static Task sendOrdinary(Client client, String messageId, String text) throws Exception {
        CompletableFuture<Task> done = new CompletableFuture<>();
        client.sendMessage(Message.builder().messageId(messageId).role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart(text))).build(),
                List.of((event, card) -> {
                    if (event instanceof TaskEvent taskEvent) {
                        done.complete(taskEvent.getTask());
                    }
                }), error -> done.completeExceptionally(error), null);
        return done.get(60, TimeUnit.SECONDS);
    }

    @Test
    @Order(3)
    void publicLiveOpenerOnAAndRemoteDeliveryThroughBsActualCommandRoute() throws Exception {
        try (Client clientA = liveClient(live1)) {
            String openingId = "p5-remote-opening-" + UUID.randomUUID();
            LiveSession opener = clientA.openLive(LiveOpenParams.sendInput(input(openingId, null,
                    "public live opener on live1", null)), null,
                    LiveSessionOptions.builder().openingTimeout(Duration.ofSeconds(30))
                            .inputTimeout(Duration.ofSeconds(30)).build());
            try {
                opener.ready().toCompletableFuture().get(30, TimeUnit.SECONDS);
                InputOutcome opening = opener.openingInput().result().toCompletableFuture().get(30, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.COMMITTED, opening.kind(),
                        "the public gRPC live opener commits: " + opening);
                Task task = opener.observation().currentView().task();
                assertNotNull(task, "the opening Task must establish the baseline");
                System.out.println("PHASE5-EVIDENCE public live task " + task.id() + " opened on live1"
                        + " outcome-evidence=" + opening.evidence());

                // The remote input goes through B's public gRPC front door; B holds no live owner, so the
                // existing-task input must reach A's ready live owner over the private mutual-TLS command route.
                try (Client clientB = liveClient(live2)) {
                    String remoteId = "p5-remote-input-" + UUID.randomUUID();
                    LiveSession forwarded = clientB.openLive(LiveOpenParams.sendInput(input(remoteId, task,
                            "remote input through live2", null)), null,
                            LiveSessionOptions.builder().openingTimeout(Duration.ofSeconds(60))
                                    .inputTimeout(Duration.ofSeconds(60)).build());
                    try {
                        forwarded.ready().toCompletableFuture().get(60, TimeUnit.SECONDS);
                        InputOutcome remote = forwarded.openingInput().result().toCompletableFuture()
                                .get(60, TimeUnit.SECONDS);
                        assertEquals(InputOutcome.Kind.COMMITTED, remote.kind(),
                                "the remote input commits through the command route: " + remote);
                        System.out.println("PHASE5-EVIDENCE remote input " + remoteId + " committed via live2"
                                + " outcome-evidence=" + remote.evidence());

                        // Delivery happened at the owner (A), exactly once, never on the ingress node (B).
                        await().atMost(Duration.ofSeconds(30))
                                .until(() -> !live1.trace("message-id=" + remoteId, "live-delivered").isEmpty());
                        assertEquals(1, live1.trace("message-id=" + remoteId, "live-delivered").size(),
                                "the remote input is delivered exactly once to the owner node");
                        assertTrue(live2.trace("message-id=" + remoteId, "live-delivered").isEmpty(),
                                "the ingress node never runs the live executor");
                        System.out.println("PHASE5-EVIDENCE live1 delivered the remotely forwarded input "
                                + remoteId + " exactly once to its ready live owner; live2 delivered nothing");

                        // The actual authenticated caller is resolved on both nodes of this public exchange: the
                        // embedded identity provider behind the SDK's Basic credentials (version=1.1 isolates this
                        // exchange's live fixture tuples from the ordinary 1.0 control).
                        assertTrue(!live1.trace("user=liveuser authenticated=true version=1.1", "grpc-call-context")
                                .isEmpty(), "the public live caller is an authenticated embedded user on live1");
                        assertTrue(!live2.trace("user=liveuser authenticated=true version=1.1", "grpc-call-context")
                                .isEmpty(), "the public live caller is an authenticated embedded user on live2");
                        System.out.println("PHASE5-EVIDENCE authenticated caller on live1="
                                + live1.trace("version=1.1", "grpc-call-context") + " on live2="
                                + live2.trace("version=1.1", "grpc-call-context"));

                        // The private command route was really used by both sides of this public exchange.
                        assertTrue(!live1.trace("node=live1", "phase5-live-command-route").isEmpty(),
                                "live1's private mutual-TLS command route is up: " + diagnostics(live1));
                        assertTrue(!live2.trace("node=live2", "phase5-live-command-route").isEmpty(),
                                "live2's private mutual-TLS command route is up: " + diagnostics(live2));

                        // The same command ID is correlated across B's send and A's receive and COMMITTED reply.
                        String commandId = commandIdOf(
                                live2.trace("task=" + task.id(), "live-command-sent").get(0));
                        List<JsonObject> received = live1.trace("id=" + commandId, "live-command-received");
                        assertEquals(1, received.size(), "A received exactly the command B sent over the route");
                        assertTrue(received.get(0).get("detail").getAsString().contains("task=" + task.id()),
                                "the received command carries the live task: " + received.get(0));
                        List<JsonObject> replies = live1.trace("id=" + commandId, "live-command-reply");
                        assertEquals(1, replies.size(), "A replied exactly once to the forwarded command");
                        String replyDetail = replies.get(0).get("detail").getAsString();
                        assertTrue(replyDetail.contains("status=COMMITTED")
                                && replyDetail.contains("rejection=NONE"),
                                "the owner committed the forwarded command: " + replyDetail);
                        System.out.println("PHASE5-EVIDENCE command " + commandId
                                + " correlated across B send=" + live2.trace("id=" + commandId,
                                        "live-command-sent")
                                + " A receive=" + received + " A reply=" + replies);
                        System.out.println("PHASE5-EVIDENCE command route traces: live1="
                                + live1.trace("node=live1", "phase5-live-command-route")
                                + " live2=" + live2.trace("node=live2", "phase5-live-command-route"));
                    } catch (Throwable failure) {
                        System.out.println("PHASE5-DIAG remote delivery failed; " + diagnostics(live1)
                                + diagnostics(live2) + claimState(task.id()));
                        throw failure;
                    } finally {
                        forwarded.close();
                    }
                }
            } finally {
                opener.close();
            }
        }
    }

    @Test
    @Order(4)
    void combinedEnrollmentAtThePublicOpenerIsVisibleBeforeFirstEligibleDelivery() throws Exception {
        String hook = "live-combined-opener";
        String barrier = "webhook-hold-opener";
        // The owner node's live executor holds at this barrier before its first echo is published.
        live1.arm("executor", barrier);
        String webhookUrl = cluster.receiver.urlFor(hook);
        try (Client clientA = liveClient(live1)) {
            String openingId = "p5-combined-opening-" + UUID.randomUUID();
            TaskPushNotificationConfig enrolled = new TaskPushNotificationConfig("cfg-opener-" + UUID.randomUUID(),
                    null, webhookUrl, null, null, null);
            LiveSession opener = clientA.openLive(LiveOpenParams.sendInput(input(openingId, null,
                    "combined opener on live1 hold:" + barrier, enrolled)), null,
                    LiveSessionOptions.builder().openingTimeout(Duration.ofSeconds(30))
                            .inputTimeout(Duration.ofSeconds(30)).build());
            try {
                opener.ready().toCompletableFuture().get(30, TimeUnit.SECONDS);
                InputOutcome opening = opener.openingInput().result().toCompletableFuture().get(30, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.COMMITTED, opening.kind(),
                        "the combined live opener commits atomically: " + opening);
                Task task = opener.observation().currentView().task();
                assertNotNull(task);
                String taskId = task.id();
                System.out.println("PHASE5-EVIDENCE combined opener committed task " + taskId
                        + " with inline webhook config");

                // The enrolled configuration is visible on BOTH nodes while the executor is still held at the
                // barrier. The opening batch's own publication is the first webhook-eligible delivery: its
                // dispatch already used the atomically enrolled config, which is the exact T03b property.
                awaitVisibleConfig(live1, taskId, enrolled.id(), webhookUrl);
                awaitVisibleConfig(live2, taskId, enrolled.id(), webhookUrl);
                assertEquals(webhookUrl, visibleConfig(live1, taskId, enrolled.id(), webhookUrl).url(),
                        "the config is visible at the owner node");
                assertEquals(webhookUrl, visibleConfig(live2, taskId, enrolled.id(), webhookUrl).url(),
                        "the config is visible at the other node through the shared JPA profile");
                assertEquals(1, cluster.query("SELECT count(*) FROM a2a_push_notification_configs WHERE task_id = ?",
                        rs -> {
                            rs.next();
                            return rs.getInt(1);
                        }, taskId).intValue(), "exactly one enrollment row exists");
                await().atMost(Duration.ofSeconds(60))
                        .until(() -> !cluster.receiver.arrivalsFor(hook).isEmpty());
                String firstDelivery = cluster.receiver.arrivalsFor(hook).get(0).body();
                assertTrue(firstDelivery.contains(taskId) || firstDelivery.contains(openingId),
                        "the first eligible delivery arrived through the atomically enrolled config: "
                                + firstDelivery);
                System.out.println("PHASE5-EVIDENCE first eligible delivery used the enrolled config: "
                        + firstDelivery.substring(0, Math.min(200, firstDelivery.length())));
                // Residual (2026-12-14, both prior runs): the released executor's echo is published to the live
                // session observation, but no further webhook delivery of that echo is observable within 60 s.
                // The live-session executor output path's webhook dispatch remains an unproved public trace and is
                // not asserted by this candidate.
            } finally {
                live1.release(barrier);
                opener.close();
            }
        }
    }
}
