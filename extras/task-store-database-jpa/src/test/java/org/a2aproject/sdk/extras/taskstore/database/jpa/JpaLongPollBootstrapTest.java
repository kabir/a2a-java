package org.a2aproject.sdk.extras.taskstore.database.jpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.a2aproject.sdk.server.events.LongPollWaiters;
import org.a2aproject.sdk.server.tasks.TaskManager;
import org.a2aproject.sdk.spec.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * L6: a generation change that never produces a tapped batch. A legacy row is at generation 0; when the writer epoch is
 * activated, the next authoritative read baselines it to generation 1 with no event. The tap is never connected here,
 * so only the periodic authority recheck can wake the waiter. H2 only: the baseline is storage-independent logic and the
 * database fence is proven on PostgreSQL in {@link JpaWriterFencePostgresTest}.
 */
@QuarkusTest
@TestProfile(JpaTaskMigrationTest.NodeEpochTwo.class)
class JpaLongPollBootstrapTest {

    private static final int WAIT_SECONDS = 20;
    private static final LongPollWaiters.Limits QUICK = new LongPollWaiters.Limits(Duration.ofSeconds(30),
            Duration.ofMillis(100), Duration.ofSeconds(5), 8);

    @Inject
    JpaDatabaseTaskStore store;

    @Inject
    JpaTaskMigration migration;

    @Inject
    EntityManager em;

    @BeforeEach
    @AfterEach
    void clean() {
        QuarkusTransaction.requiringNew().run(() -> {
            em.createQuery("DELETE FROM JpaWebhookDispatchLoss").executeUpdate();
            em.createQuery("DELETE FROM JpaWebhookDispatchLane").executeUpdate();
            em.createQuery("DELETE FROM JpaTask").executeUpdate();
            em.createQuery("DELETE FROM JpaWriterEpoch").executeUpdate();
        });
    }

    @Test
    void aBaselineThatProducesNoEventWakesTheWaiterThroughTheAuthorityRecheck() throws Exception {
        String id = JpaAtomicTaskMutationTest.id();
        store.save(JpaTaskMigrationTest.legacyTask(id), false);
        BlockingQueue<Integer> reads = new LinkedBlockingQueue<>();
        AtomicInteger readCount = new AtomicInteger();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (LongPollWaiters registry = LongPollWaiters.forTaskStore(store, QUICK)) {
            Future<Task> poll = executor.submit(() -> registry.poll(id, 0, () -> {
                Task read = TaskManager.readAuthoritativeTask(store, id);
                reads.add(readCount.incrementAndGet());
                return read;
            }, null));
            assertEquals(1, (int) reads.poll(WAIT_SECONDS, TimeUnit.SECONDS), "check, still legacy at generation 0");
            assertEquals(2, (int) reads.poll(WAIT_SECONDS, TimeUnit.SECONDS), "recheck after registration");
            assertNull(QuarkusTransaction.requiringNew().call(() -> migration.storedEpoch()), "no epoch yet");

            migration.activate(2);

            Task result = poll.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(1, result.generation(), "baselined by the recheck read, not by any event");
            assertEquals(0, registry.waiterCount());
        } finally {
            executor.shutdownNow();
        }
    }
}
