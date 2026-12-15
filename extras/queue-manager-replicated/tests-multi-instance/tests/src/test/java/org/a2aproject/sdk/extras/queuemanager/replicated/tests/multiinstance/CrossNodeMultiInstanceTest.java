package org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.a2aproject.sdk.A2A;
import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.ObservationUpdate;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskObservation;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.testutils.docker.RequiresDocker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Phase 4 (T07) cross-node infrastructure check (traces R9 and L6).
 * Demonstrates that a commit on one node answers a pending long-poll on another node within the documented bound,
 * and that a cursor retained on one node only falls back to a snapshot on the other.
 */
@Testcontainers
@RequiresDocker
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class CrossNodeMultiInstanceTest {

    /** Documented cross-node wake bound: recheck interval + read deadline + 250 ms tick (see configuration.md). */
    private static final long RECHECK_BOUND_MILLIS = 10_250;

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

    private static Message text(String text, Task task) {
        Message.Builder builder = Message.builder(A2A.toUserMessage(text));
        if (task != null) {
            builder.taskId(task.id()).contextId(task.contextId());
        }
        return builder.build();
    }

    private static Task send(MultiInstanceCluster.Node node, String text, Task task) throws Exception {
        CompletableFuture<Task> done = new CompletableFuture<>();
        List<Task> seen = new CopyOnWriteArrayList<>();
        try (Client client = node.client()) {
            SendInputParams params = SendInputParams.builder().message(text(text, task)).build();
            client.sendInput(params, List.of((ClientEvent event, org.a2aproject.sdk.spec.AgentCard card) -> {
                if (event instanceof TaskEvent taskEvent) {
                    seen.add(taskEvent.getTask());
                } else if (event instanceof TaskUpdateEvent update) {
                    seen.add(update.getTask());
                }
            }), error -> {
                if (error != null) {
                    done.completeExceptionally(error);
                } else {
                    done.complete(seen.isEmpty() ? null : seen.get(seen.size() - 1));
                }
            }, null);
            return done.get(60, TimeUnit.SECONDS);
        }
    }

    /** The stored task as the given node reads it from the shared authority. */
    private static Task read(MultiInstanceCluster.Node node, String taskId) throws Exception {
        try (Client client = node.client()) {
            return client.getTask(TaskQueryParams.builder().id(taskId).build(), null);
        }
    }

    private static long generationOf(StreamingEventKind event) {
        if (event instanceof Task task) {
            return task.generation();
        }
        if (event instanceof TaskStatusUpdateEvent status) {
            return status.generation();
        }
        if (event instanceof TaskArtifactUpdateEvent artifact) {
            return artifact.generation();
        }
        if (event instanceof TaskMessageUpdateEvent message) {
            return message.generation();
        }
        return -1;
    }

    private static final class Collector implements Flow.Subscriber<ObservationUpdate> {
        final List<ObservationUpdate> updates = new CopyOnWriteArrayList<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(ObservationUpdate item) {
            updates.add(item);
        }

        @Override
        public void onError(Throwable throwable) {
            error.set(throwable);
        }

        @Override
        public void onComplete() {
        }

        long maxGeneration() {
            return updates.stream().mapToLong(update -> generationOf(update.event())).max().orElse(-1);
        }

        boolean awaitGeneration(long generation, long timeoutMillis) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMillis;
            while (maxGeneration() < generation && error.get() == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            return maxGeneration() >= generation;
        }
    }

    /**
     * L6 / R9 (a): a commit on node A answers a long-poll that is pending on node B, within the documented recheck
     * bound. The poll starts at the generation node B itself reads, so it cannot be answered before the commit; the
     * test fails if it is. The answer may be any generation the commit sequence passes through, because one message
     * commits more than one generation.
     */
    @Test
    @Order(1)
    void eventCommittedOnNodeAWakesLongPollOnNodeBWithinRecheckBound() throws Exception {
        Task created = send(cluster.app1, "create-task-l6", null);
        assertNotNull(created);
        long polled = read(cluster.app2, created.id()).generation();

        AtomicLong answeredAtNanos = new AtomicLong();
        CompletableFuture<Task> longPollFuture;
        try (Client clientB = cluster.app2.client()) {
            longPollFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    Task task = clientB.getTask(TaskQueryParams.builder().id(created.id())
                            .currentGeneration(polled).build(), null);
                    answeredAtNanos.set(System.nanoTime());
                    return task;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            // Nothing has been committed since the generation the poll asks for: it must still be waiting.
            try {
                Task early = longPollFuture.get(2, TimeUnit.SECONDS);
                throw new AssertionError("the long-poll on node B answered before any commit, at generation "
                        + early.generation() + " (polled " + polled + ")");
            } catch (TimeoutException expected) {
                // still pending, as required
            }

            Task updatedOnA = send(cluster.app1, "update-on-a", created);
            long commitDoneNanos = System.nanoTime();
            assertNotNull(updatedOnA);
            assertTrue(updatedOnA.generation() > polled, "the commit on node A must advance the generation");

            Task resultOnB = longPollFuture.get(RECHECK_BOUND_MILLIS + 5_000, TimeUnit.MILLISECONDS);
            long afterCommitMillis = TimeUnit.NANOSECONDS.toMillis(answeredAtNanos.get() - commitDoneNanos);
            System.out.println("PHASE4-EVIDENCE cross-node long-poll answered " + afterCommitMillis
                    + " ms after node A's send completed (negative: before it); polled generation " + polled
                    + ", answered " + resultOnB.generation() + ", node A reported " + updatedOnA.generation());

            assertTrue(resultOnB.generation() > polled, "node B must answer with a newer generation than it polled");
            assertTrue(afterCommitMillis <= RECHECK_BOUND_MILLIS,
                    "node B must answer within the recheck bound of node A's commit: " + afterCommitMillis + " ms");
            assertTrue(read(cluster.app2, created.id()).generation() >= updatedOnA.generation(),
                    "node B must read the generation node A committed");
        }
    }

    /**
     * R9 (b): a cursor retained on node A only falls back to an opening Task snapshot when observing on node B, whose
     * local committed event log is empty after its restart.
     */
    @Test
    @Order(2)
    void cursorRetainedOnNodeAOnlyFallsBackToSnapshotOnNodeB() throws Exception {
        Task created = send(cluster.app1, "create-task-r9", null);
        assertNotNull(created);
        long cursor = read(cluster.app1, created.id()).generation();

        // Mutate on node A so that node A has the events in its committed log
        send(cluster.app1, "update-on-a-r9", created);
        long head = read(cluster.app1, created.id()).generation();
        assertTrue(head > cursor, "the mutation on node A must advance the generation");

        // Restart node B so its in-memory committed event log is cleared while node A retains the cursor
        cluster.app2.restart(cluster.authorityEnv(1));

        // 1. Node A retains the cursor: replay strictly after it, no opening Task
        try (Client clientA = cluster.app1.streamingClient()) {
            TaskObservation observationA = clientA.observeTask(new ObserveTaskParams(created.id(), cursor, null), null);
            Collector collectorA = new Collector();
            observationA.updates().subscribe(collectorA);
            observationA.ready().toCompletableFuture().get(10, TimeUnit.SECONDS);

            assertTrue(collectorA.awaitGeneration(head, 10_000), "node A must replay up to the head " + head);
            assertNull(collectorA.error.get(), String.valueOf(collectorA.error.get()));
            for (ObservationUpdate update : collectorA.updates) {
                assertFalse(update.event() instanceof Task, "a retained cursor replays without an opening Task");
                assertTrue(generationOf(update.event()) > cursor, "replay must be strictly after the cursor "
                        + cursor + ": " + update.event());
            }
            assertEquals(head, collectorA.maxGeneration());
            observationA.close();
        }

        // 2. Node B does not hold node A's batch: it opens with the authoritative snapshot at the stored generation
        try (Client clientB = cluster.app2.streamingClient()) {
            TaskObservation observationB = clientB.observeTask(new ObserveTaskParams(created.id(), cursor, null), null);
            Collector collectorB = new Collector();
            observationB.updates().subscribe(collectorB);
            observationB.ready().toCompletableFuture().get(10, TimeUnit.SECONDS);

            assertTrue(collectorB.awaitGeneration(head, 10_000), "node B must deliver the snapshot");
            assertNull(collectorB.error.get(), String.valueOf(collectorB.error.get()));
            Task snapshot = assertInstanceOf(Task.class, collectorB.updates.get(0).event(),
                    "a cursor missing from node B's local log must fall back to an opening Task");
            assertEquals(head, snapshot.generation(), "the snapshot is at the stored generation");
            observationB.close();
        }
    }
}
