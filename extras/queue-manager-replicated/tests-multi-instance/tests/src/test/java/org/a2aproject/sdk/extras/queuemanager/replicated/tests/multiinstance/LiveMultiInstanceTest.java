package org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.a2aproject.sdk.A2A;
import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.testutils.docker.RequiresDocker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Phase 5 (T03a) packaged two-node authority fixture: real PostgreSQL 16, real SASL/ACL Kafka, two real packaged
 * Quarkus applications built from the existing {@code quarkus-app-1/2} modules, one shared deployment writer epoch.
 *
 * <p>The authority contention evidence uses two in-process test drivers, one inside each real app, that call the
 * production JPA claim seam ({@code JpaTaskExecutionOwnerTransactions}) directly under the same deployment writer
 * epoch, exactly as the T03a plan allows for a test-only barrier/control. Transaction barriers establish the winner
 * inside its still-open claim transaction (the durable anchor row lock is held across the barrier) before the
 * competing authority request on the other node contends; the real database serializes the race. Both winner orders
 * are covered: LIVE on A against ORDINARY on B, then ORDINARY against LIVE on a fresh task.
 *
 * <p>The production store keeps {@code liveCohortEnabled() == false} in this fixture: the drivers are not public
 * acquisition, no test route delivers task input, and nothing here simulates public message delivery. The final
 * probe shows the existing packaged-mode gate refuses the process-local gRPC live fixture in a packaged runner,
 * without weakening the gate or adding any profile selector.
 */
@Testcontainers
@RequiresDocker
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class LiveMultiInstanceTest {

    private static MultiInstanceCluster cluster;

    @BeforeAll
    static void setup() throws Exception {
        cluster = new MultiInstanceCluster();
        cluster.start();
    }

    @AfterAll
    static void teardown() {
        if (cluster != null) {
            cluster.stop();
        }
    }

    // ---- helpers ----

    /** One authority race: expected winner identity/mode on one node, expected loser identity/mode on the other. */
    record RaceResult(JsonObject won, JsonObject lost, long revisionBefore, long generationBefore, int kafkaBefore,
            int pushConfigsBefore, int executorTracesBefore, String laneBefore) {
    }

    private static Message text(String text, Task task) {
        Message.Builder builder = Message.builder(A2A.toUserMessage(text));
        if (task != null) {
            builder.taskId(task.id()).contextId(task.contextId());
        }
        return builder.build();
    }

    private static Task send(MultiInstanceCluster.Node node, String text, Task task) throws Exception {
        CompletableFuture<Task> done = new CompletableFuture<>();
        try (Client client = node.client()) {
            client.sendInput(SendInputParams.builder().message(text(text, task)).build(),
                    List.of((event, card) -> {
                        if (event instanceof TaskEvent taskEvent) {
                            done.complete(taskEvent.getTask());
                        }
                    }), error -> done.completeExceptionally(error), null);
            return done.get(60, TimeUnit.SECONDS);
        }
    }

    private static Task get(MultiInstanceCluster.Node node, String taskId) throws Exception {
        try (Client client = node.client()) {
            return client.getTask(new TaskQueryParams(taskId), null);
        }
    }

    private static JsonObject authority(MultiInstanceCluster.Node node, String method, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(node.url + path))
                .method(method, HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(60)).build();
        HttpResponse<String> response = cluster.http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(),
                node.name + " " + method + " " + path + " -> " + response.statusCode() + " " + response.body());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static JsonObject currentClaim(MultiInstanceCluster.Node node, String taskId) throws Exception {
        return authority(node, "GET", "/phase5/authority/current?task=" + taskId);
    }

    private static JsonObject validate(MultiInstanceCluster.Node node, JsonObject claim) throws Exception {
        return authority(node, "POST", claimPath("/phase5/authority/validate", claim));
    }

    private static JsonObject renew(MultiInstanceCluster.Node node, JsonObject claim, long leaseSeconds) throws Exception {
        return authority(node, "POST", claimPath("/phase5/authority/renew", claim) + "&leaseSeconds=" + leaseSeconds);
    }

    private static JsonObject release(MultiInstanceCluster.Node node, JsonObject claim) throws Exception {
        return authority(node, "POST", claimPath("/phase5/authority/release", claim));
    }

    private static String claimPath(String prefix, JsonObject claim) {
        return prefix + "?task=" + claim.get("taskId").getAsString() + "&owner=" + claim.get("owner").getAsString()
                + "&mode=" + claim.get("mode").getAsString() + "&epoch=" + claim.get("epoch").getAsLong()
                + "&expiresAt=" + MultiInstanceCluster.encode(claim.get("expiresAt").getAsString());
    }

    /** A stale variation of the token: right task, superseded or mismatched identity parts. */
    private static JsonObject staleByOwner(JsonObject claim, String owner) {
        JsonObject copy = claim.deepCopy();
        copy.addProperty("owner", owner);
        return copy;
    }

    private static JsonObject staleByExpiry(JsonObject claim) {
        JsonObject copy = claim.deepCopy();
        copy.addProperty("expiresAt", Instant.parse(claim.get("expiresAt").getAsString()).plusSeconds(1).toString());
        return copy;
    }

    private static long revisionOf(String taskId) throws Exception {
        return cluster.query("SELECT store_revision FROM a2a_tasks WHERE task_id = ?", rs -> {
            rs.next();
            return rs.getLong(1);
        }, taskId);
    }

    private static int countPushConfigs(String taskId) throws Exception {
        return cluster.query("SELECT count(*) FROM a2a_push_notification_configs WHERE task_id = ?", rs -> {
            rs.next();
            return rs.getInt(1);
        }, taskId);
    }

    private static int countAnchorLockWaiters() throws Exception {
        return cluster.query("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type IS NOT NULL "
                + "AND state = 'active' AND query LIKE '%a2a_task_execution_owners%'", rs -> {
                    rs.next();
                    return rs.getInt(1);
                });
    }

    private static int executorTraces(MultiInstanceCluster.Node node, String taskId) throws Exception {
        return node.trace(taskId, "executor-hold", "executor-emit").size();
    }

    private static int kafkaLinesFor(String taskId) throws Exception {
        return cluster.readTopic().stream().filter(line -> line.contains(taskId)).toList().size();
    }

    /** Starts one contender on the node's fixture executor and returns its call handle. */
    private static String contend(MultiInstanceCluster.Node node, String taskId, String owner, String mode,
            String holdBarrier) {
        try {
            JsonObject started = authority(node, "POST", "/phase5/authority/contend?task=" + taskId
                    + "&owner=" + owner + "&mode=" + mode + "&leaseSeconds=180"
                    + (holdBarrier == null ? "" : "&hold=" + holdBarrier));
            assertTrue(started.get("started").getAsBoolean(), "contender started: " + started);
            return started.get("call").getAsString();
        } catch (Exception e) {
            throw new IllegalStateException("contend failed on " + node.name, e);
        }
    }

    /** Waits (bounded) for a contender to finish and returns its result object. */
    private static JsonObject contendResult(MultiInstanceCluster.Node node, String call) throws Exception {
        JsonObject state = null;
        for (int i = 0; i < 300; i++) {
            state = authority(node, "GET", "/phase5/authority/result?call=" + call);
            if (state.get("done").getAsBoolean()) {
                break;
            }
            Thread.sleep(100);
        }
        assertTrue(state != null && state.get("done").getAsBoolean(),
                "contender " + call + " never finished on " + node.name + ": " + state);
        if (state.has("error")) {
            throw new IllegalStateException("contender " + call + " failed on " + node.name + ": "
                    + state.get("error").getAsString());
        }
        return state.getAsJsonObject("result");
    }

    private static void awaitIdleAnchor(String taskId) throws Exception {
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            JsonObject onA = currentClaim(cluster.app1, taskId);
            JsonObject onB = currentClaim(cluster.app2, taskId);
            return !onA.get("present").getAsBoolean() && !onB.get("present").getAsBoolean();
        });
    }

    /**
     * Runs one transaction-barrier authority race. The winner acquires its claim inside an open transaction and
     * holds at the named barrier (keeping the durable anchor row lock), then the loser contends from the other node
     * and verifiably blocks on that lock in the real database before the winner is released to commit. The loser
     * then observes the occupied anchor and receives a definitive refusal.
     */
    private static RaceResult race(MultiInstanceCluster.Node winner, String winnerOwner, String winnerMode,
            MultiInstanceCluster.Node loser, String loserOwner, String loserMode, Task task, String barrierName)
            throws Exception {
        awaitIdleAnchor(task.id());

        long revisionBefore = revisionOf(task.id());
        long generationBefore = get(winner, task.id()).generation();
        int kafkaBefore = kafkaLinesFor(task.id());
        int pushConfigsBefore = countPushConfigs(task.id());
        int executorTracesBefore = executorTraces(winner, task.id()) + executorTraces(loser, task.id());
        String laneBefore = cluster.laneRow(task.id());

        winner.arm(barrierName, task.id());
        try {
            String wonCall = contend(winner, task.id(), winnerOwner, winnerMode, barrierName);
            boolean arrived = false;
            for (int i = 0; i < 40 && !arrived; i++) {
                JsonObject state = authority(winner, "GET", "/phase5/authority/result?call=" + wonCall);
                if (state.get("done").getAsBoolean()) {
                    throw new IllegalStateException("winner contend finished early instead of holding: " + state
                            + "\nnode logs:\n" + tail(winner.logs(), 40));
                }
                arrived = winner.waiting(barrierName) >= 1;
                if (!arrived) {
                    Thread.sleep(500);
                }
            }
            if (!arrived) {
                throw new IllegalStateException("winner never reached the barrier; barrier="
                        + winner.admin("GET", "/phase3/barrier?name=" + barrierName) + "\nnode logs:\n"
                        + tail(winner.logs(), 40));
            }
            System.out.println("PHASE5-EVIDENCE " + barrierName + ": winner " + winner.name + " (" + winnerOwner
                    + ", " + winnerMode + ") acquired inside its open transaction and holds the anchor row lock");

            String lostCall = contend(loser, task.id(), loserOwner, loserMode, null);
            boolean blocked = false;
            for (int i = 0; i < 100 && !blocked; i++) {
                blocked = countAnchorLockWaiters() >= 1;
                if (!blocked) {
                    Thread.sleep(100);
                }
            }
            if (!blocked) {
                throw new IllegalStateException("loser never blocked on the anchor row lock\nwinner logs:\n"
                        + tail(winner.logs(), 40) + "\nloser logs:\n" + tail(loser.logs(), 40));
            }
            System.out.println("PHASE5-EVIDENCE " + barrierName + ": loser " + loser.name + " (" + loserOwner
                    + ", " + loserMode + ") is blocked on the execution-owner anchor row lock (pg_stat_activity)");

            winner.release(barrierName);
            JsonObject winResult = contendResult(winner, wonCall);
            JsonObject loseResult = contendResult(loser, lostCall);
            System.out.println("PHASE5-EVIDENCE " + barrierName + ": winner-result=" + winResult + " loser-result="
                    + loseResult);
            return new RaceResult(winResult, loseResult, revisionBefore, generationBefore, kafkaBefore,
                    pushConfigsBefore, executorTracesBefore, laneBefore);
        } catch (Throwable t) {
            System.out.println("PHASE5-DIAG " + barrierName + " failed; winner " + winner.name + " logs tail:\n"
                    + tail(winner.logs(), 120));
            System.out.println("PHASE5-DIAG " + barrierName + " failed; loser " + loser.name + " logs tail:\n"
                    + tail(loser.logs(), 120));
            throw t;
        }
    }

    /** Full exclusive-token and no-side-effect battery after one race. */
    private static void assertRaceOutcome(RaceResult race, String winnerMode, String taskId, String winnerLabel,
            String loserLabel, MultiInstanceCluster.Node winner, MultiInstanceCluster.Node loser) throws Exception {
        assertTrue(race.won().get("acquired").getAsBoolean(), "winner must hold exactly one token: " + race.won());
        assertFalse(race.lost().get("acquired").getAsBoolean(),
                "loser must be definitively refused, not errored: " + race.lost());
        JsonObject claim = race.won().getAsJsonObject("claim");
        assertEquals(winnerMode, claim.get("mode").getAsString());
        assertEquals(1, claim.get("epoch").getAsLong(), "first claim on a fresh anchor has epoch 1");
        assertEquals(taskId, claim.get("taskId").getAsString());

        // No side effects: the losing contention changed no generation, no queue record, no enrollment, no lane and
        // launched no executor.
        assertEquals(race.revisionBefore(), revisionOf(taskId), "no task revision change");
        assertEquals(race.generationBefore(), get(loser, taskId).generation(), "no generation change");
        assertEquals(race.kafkaBefore(), kafkaLinesFor(taskId), "no new broker records");
        assertEquals(race.pushConfigsBefore(), countPushConfigs(taskId), "no enrollment effect");
        assertEquals(race.laneBefore(), cluster.laneRow(taskId),
                "the webhook lane is unchanged (no claim taken, no generation consumed): " + cluster.laneRow(taskId));
        assertEquals(race.executorTracesBefore(), executorTraces(winner, taskId) + executorTraces(loser, taskId),
                "no executor launch");
        assertTrue(cluster.receiver.arrivals.isEmpty(), "no webhook deliveries");

        // Both nodes read the same winning token from the shared authority.
        JsonObject currentOnLoser = currentClaim(loser, taskId);
        assertTrue(currentOnLoser.get("present").getAsBoolean());
        assertEquals(claim, currentOnLoser.getAsJsonObject("claim"), "cross-node authority reads agree");

        // Stale-token releases must be refused and must not release the winner.
        assertFalse(release(loser, staleByOwner(claim, "wrong-owner")).get("released").getAsBoolean());
        assertFalse(release(winner, staleByExpiry(claim)).get("released").getAsBoolean());
        assertTrue(validate(loser, claim).get("valid").getAsBoolean(), "winner still valid cross-node");

        // Renew supersedes the token: the old token can neither validate nor release.
        JsonObject renewed = renew(winner, claim, 180);
        assertTrue(renewed.get("renewed").getAsBoolean(), "renew from the owning node: " + renewed);
        JsonObject renewedClaim = renewed.getAsJsonObject("claim");
        assertNotEquals(claim.get("expiresAt").getAsString(), renewedClaim.get("expiresAt").getAsString());
        assertEquals(claim.get("epoch").getAsLong(), renewedClaim.get("epoch").getAsLong());
        assertFalse(validate(loser, claim).get("valid").getAsBoolean(), "old token is stale after renewal");
        assertFalse(release(loser, claim).get("released").getAsBoolean(), "no stale-token release after renewal");
        assertTrue(validate(winner, renewedClaim).get("valid").getAsBoolean());

        // Exact-token release from the other node, then the released token can never release again.
        assertTrue(release(loser, renewedClaim).get("released").getAsBoolean(), "cross-node exact release");
        JsonObject idle = currentClaim(winner, taskId);
        assertFalse(idle.get("present").getAsBoolean(), "anchor is idle after release");
        assertFalse(release(winner, renewedClaim).get("released").getAsBoolean(), "no stale-token replay release");
        assertFalse(release(loser, renewedClaim).get("released").getAsBoolean());

        // Releases changed nothing either.
        assertEquals(race.revisionBefore(), revisionOf(taskId), "no task revision change from releases");
        assertEquals(race.generationBefore(), get(winner, taskId).generation());
        System.out.println("PHASE5-EVIDENCE " + winnerLabel + " won the " + winnerMode + " token and " + loserLabel
                + " was refused with no side effects and no stale release");
    }

    private static String imageId(GenericContainer<?> container) {
        try {
            return container.getDockerClient().inspectContainerCmd(container.getContainerId()).exec().getImageId();
        } catch (Exception e) {
            return "<unavailable: " + e + ">";
        }
    }

    /** Last {@code lines} log lines of a node container, for failure diagnosis. */
    private static String tail(String logs, int lines) {
        String[] all = logs.split("\n");
        StringBuilder out = new StringBuilder();
        for (int i = Math.max(0, all.length - lines); i < all.length; i++) {
            out.append(all[i]).append('\n');
        }
        return out.toString();
    }

    /** Best-effort inter-test cleanup: release any barrier a failed scenario left armed. */
    @AfterEach
    void releaseLeftoverBarriers() throws Exception {
        for (String name : List.of("live-hold", "ordinary-hold")) {
            try {
                cluster.app1.release(name);
                cluster.app2.release(name);
            } catch (Exception ignored) {
                // best effort only
            }
        }
    }

    // ---- evidence ----

    @Test
    @Order(1)
    void bothPackagedNodesShareTheDurableAuthorityAndOneEpoch() throws Exception {
        JsonObject node1 = cluster.app1.nodeInfo();
        JsonObject node2 = cluster.app2.nodeInfo();
        System.out.println("PHASE5-EVIDENCE node1=" + node1);
        System.out.println("PHASE5-EVIDENCE node2=" + node2);
        System.out.println("PHASE5-EVIDENCE app1 container=" + cluster.app1.container.getContainerId()
                + " image=" + imageId(cluster.app1.container));
        System.out.println("PHASE5-EVIDENCE app2 container=" + cluster.app2.container.getContainerId()
                + " image=" + imageId(cluster.app2.container));
        System.out.println("PHASE5-EVIDENCE postgres=" + cluster.postgresVersion());
        assertNotEquals(node1.get("bootId").getAsString(), node2.get("bootId").getAsString());
        assertNotEquals(node1.get("pid").getAsString(), node2.get("pid").getAsString());
        assertEquals(1L, node1.get("nodeEpoch").getAsLong());
        assertEquals(1L, node2.get("nodeEpoch").getAsLong());
        assertEquals(1L, cluster.storedEpoch());
        assertTrue(authority(cluster.app1, "GET", "/phase5/authority/schema").get("installed").getAsBoolean(),
                "the durable execution-owner schema is installed in packaged app1");
        assertTrue(authority(cluster.app2, "GET", "/phase5/authority/schema").get("installed").getAsBoolean(),
                "the durable execution-owner schema is installed in packaged app2");
    }

    @Test
    @Order(2)
    void liveClaimOnAWinsAgainstOrdinaryClaimOnB() throws Exception {
        Task task = send(cluster.app1, "open phase5 live-race", null);
        System.out.println("PHASE5-EVIDENCE materialized nonterminal task " + task.id() + " state="
                + task.status().state());
        assertFalse(task.status().state().isFinal(), "the raced task is nonterminal");

        RaceResult race = race(cluster.app1, "live-owner-a", "LIVE", cluster.app2, "ordinary-owner-b", "ORDINARY",
                task, "live-hold");
        assertRaceOutcome(race, "LIVE", task.id(), "app1(A,LIVE)", "app2(B,ORDINARY)", cluster.app1, cluster.app2);
    }

    @Test
    @Order(3)
    void ordinaryClaimWinsAgainstLiveClaimOnFreshTask() throws Exception {
        Task task = send(cluster.app2, "open phase5 ordinary-race", null);
        System.out.println("PHASE5-EVIDENCE materialized fresh nonterminal task " + task.id() + " state="
                + task.status().state());
        assertFalse(task.status().state().isFinal(), "the raced task is nonterminal");

        RaceResult race = race(cluster.app2, "ordinary-owner-b", "ORDINARY", cluster.app1, "live-owner-a", "LIVE",
                task, "ordinary-hold");
        assertRaceOutcome(race, "ORDINARY", task.id(), "app2(B,ORDINARY)", "app1(A,LIVE)", cluster.app2, cluster.app1);
    }

    @Test
    @Order(4)
    void ordinaryControlIsExclusiveAndTheTaskStaysPubliclyUsable() throws Exception {
        Task task = send(cluster.app1, "open phase5 ordinary-control", null);
        long generationBefore = get(cluster.app1, task.id()).generation();

        // Uncontended ordinary control through the production seam on B.
        JsonObject acquired = contendResult(cluster.app2,
                contend(cluster.app2, task.id(), "ordinary-control", "ORDINARY", null));
        assertTrue(acquired.get("acquired").getAsBoolean(), "uncontended ordinary control acquires: " + acquired);
        JsonObject control = acquired.getAsJsonObject("claim");

        // A concurrent ordinary contender on A is refused while the control holds the claim.
        JsonObject second = contendResult(cluster.app1,
                contend(cluster.app1, task.id(), "ordinary-control-2", "ORDINARY", null));
        assertFalse(second.get("acquired").getAsBoolean(), "ordinary claims are mutually exclusive: " + second);

        // Exact release, then the released token is stale forever.
        assertTrue(validate(cluster.app1, control).get("valid").getAsBoolean(), "cross-node validate of the control");
        assertTrue(release(cluster.app1, control).get("released").getAsBoolean(), "cross-node exact release");
        assertFalse(release(cluster.app2, control).get("released").getAsBoolean(), "no stale replay release");

        // Ordinary success control through the actual public front door: the task remains usable and the ordinary
        // launch leaves no durable claim behind (the production store keeps live admission disabled).
        Task updated = send(cluster.app1, "phase5 ordinary-control follow-up", get(cluster.app1, task.id()));
        assertTrue(updated.generation() > generationBefore, "the ordinary public control committed a new generation");
        awaitIdleAnchor(task.id());
        System.out.println("PHASE5-EVIDENCE ordinary control: exclusive claim, exact release, public generation "
                + generationBefore + " -> " + updated.generation());
    }

    @Test
    @Order(5)
    void packagedNormalModeCannotRunTheGrpcLiveFixture() throws Exception {
        // The existing mode gate confines the process-local gRPC live fixture to test/dev launch modes. A packaged
        // runner boots LaunchMode.NORMAL, so opting in must refuse startup instead of exposing the experimental
        // route. This probe keeps the gate untouched and invents no profile selector.
        GenericContainer<?> probe = new GenericContainer<>(cluster.app1.image)
                .withNetwork(cluster.network).withNetworkAliases("grpc-probe")
                .withEnv("KAFKA_BOOTSTRAP_SERVERS", "kafka:19092")
                .withEnv("DATABASE_URL", "jdbc:postgresql://postgres:5432/a2adb")
                .withEnv("DATABASE_USER", "a2auser")
                .withEnv("DATABASE_PASSWORD", "a2apass")
                .withEnv("A2A_GRPC_LIVE_FIXTURE_ENABLED", "true")
                .withEnv("A2A_GRPC_LIVE_FIXTURE_ENDPOINT", "http://grpc-probe:8081")
                .withExposedPorts(8081)
                .waitingFor(Wait.forLogMessage(".*process-local gRPC live fixture is available only in test or dev"
                        + " mode.*", 1).withStartupTimeout(Duration.ofMinutes(3)));
        cluster.authorityEnv(1).forEach(probe::withEnv);
        probe.start();
        String logs = probe.getLogs();
        System.out.println("PHASE5-EVIDENCE grpc gate probe container=" + probe.getContainerId() + " image="
                + imageId(probe));
        for (String line : logs.split("\\n")) {
            if (line.contains("The process-local gRPC live fixture is available only in test or dev mode")) {
                System.out.println("PHASE5-EVIDENCE grpc gate probe refusal: " + line.strip());
            }
        }
        assertTrue(logs.contains("The process-local gRPC live fixture is available only in test or dev mode"),
                "the packaged NORMAL runner refuses the live gRPC fixture at startup");
        boolean exited = false;
        for (int i = 0; i < 60 && !exited; i++) {
            exited = !probe.getContainerInfo().getState().getRunning();
            if (!exited) {
                Thread.sleep(1000);
            }
        }
        System.out.println("PHASE5-EVIDENCE grpc gate probe exited on its own after the startup refusal: " + exited);
        probe.stop();
    }
}
