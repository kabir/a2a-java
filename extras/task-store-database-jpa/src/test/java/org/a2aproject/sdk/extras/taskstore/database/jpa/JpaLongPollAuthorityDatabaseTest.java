package org.a2aproject.sdk.extras.taskstore.database.jpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.inject.Inject;

import org.a2aproject.sdk.server.events.LongPollWaiters;
import org.a2aproject.sdk.server.tasks.TaskManager;
import org.a2aproject.sdk.spec.Task;
import org.junit.jupiter.api.Test;

/**
 * L6: a long-poll waiter on this node is found by the periodic authority recheck when the shared store is written by
 * another node. The tap is never connected here, which is exactly what another node's commit looks like. The wake bound
 * is the recheck interval plus the scheduler tick, so the intervals below are short and real time is used only as the
 * generous upper limit of a blocking wait.
 */
abstract class JpaLongPollAuthorityDatabaseTest {

    private static final int WAIT_SECONDS = 20;
    private static final LongPollWaiters.Limits QUICK = new LongPollWaiters.Limits(Duration.ofSeconds(30),
            Duration.ofMillis(100), Duration.ofSeconds(5), 8);

    @Inject
    JpaDatabaseTaskStore store;

    @Test
    void aWriteMadeByAnotherNodeWakesTheWaiterThroughTheAuthorityRecheck() throws Exception {
        String id = JpaAtomicTaskMutationTest.id();
        store.mutate(id, current -> JpaAtomicTaskMutationTest.plan(id, 1));
        BlockingQueue<Integer> reads = new LinkedBlockingQueue<>();
        AtomicInteger readCount = new AtomicInteger();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (LongPollWaiters registry = LongPollWaiters.forTaskStore(store, QUICK)) {
            Future<Task> poll = executor.submit(() -> registry.poll(id, 1, () -> {
                Task read = TaskManager.readAuthoritativeTask(store, id);
                reads.add(readCount.incrementAndGet());
                return read;
            }, null));
            assertEquals(1, (int) reads.poll(WAIT_SECONDS, TimeUnit.SECONDS), "check");
            assertEquals(2, (int) reads.poll(WAIT_SECONDS, TimeUnit.SECONDS), "recheck after registration");

            store.mutate(id, current -> JpaAtomicTaskMutationTest.plan(id, 2));

            Task result = poll.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(2, result.generation());
            assertEquals(0, registry.waiterCount());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void withNoWriteTheWaiterIsAnsweredWithTheCurrentStateAtItsDeadline() throws Exception {
        String id = JpaAtomicTaskMutationTest.id();
        store.mutate(id, current -> JpaAtomicTaskMutationTest.plan(id, 1));
        LongPollWaiters.Limits shortWait = new LongPollWaiters.Limits(Duration.ofMillis(500), Duration.ofMillis(100),
                Duration.ofSeconds(5), 8);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (LongPollWaiters registry = LongPollWaiters.forTaskStore(store, shortWait)) {
            long start = System.nanoTime();
            Future<Task> poll = executor.submit(
                    () -> registry.poll(id, 1, () -> TaskManager.readAuthoritativeTask(store, id), null));
            Task result = poll.get(WAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(1, result.generation());
            assertTrue(System.nanoTime() - start >= Duration.ofMillis(400).toNanos(), "it did wait");
            assertEquals(0, registry.waiterCount());
        } finally {
            executor.shutdownNow();
        }
    }
}
