package org.a2aproject.sdk.server.apps.common;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.quarkus.arc.ClientProxy;
import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.ObservationEnd;
import org.a2aproject.sdk.client.TaskObservation;
import org.a2aproject.sdk.server.events.LongPollWaiters;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;

/**
 * Long-poll hooks and helpers shared by the Phase 4 scenario families ({@link Phase4LongPollScenarios} and
 * {@link Phase4CursorScenarios}), run with the Phase 3 test profile's long-poll bounds
 * ({@code a2a.long-poll.max-wait.millis=4000}).
 */
public abstract class Phase4ScenarioSupport extends Phase3ScenarioSupport {

    /** The configured long-poll maximum wait in the test profile. */
    protected static final long MAX_WAIT_MILLIS = 4000;

    /** The number of waiters registered in the server's long-poll registry. */
    protected abstract int longPollWaiterCount();

    protected abstract int childQueueCount(String taskId);

    /**
     * Reads the waiter count of the {@code DefaultRequestHandler} behind {@code requestHandler}. The registry is a
     * private field with no accessor, and production code is not changed for a test hook, so the field is read
     * through the CDI client proxy.
     */
    protected static int waitersOf(Object requestHandler) {
        try {
            Object target = requestHandler instanceof ClientProxy ? ClientProxy.unwrap(requestHandler) : requestHandler;
            Class<?> type = target.getClass();
            while (!type.getSimpleName().equals("DefaultRequestHandler")) {
                type = type.getSuperclass();
            }
            Field field = type.getDeclaredField("longPoll");
            field.setAccessible(true);
            LongPollWaiters waiters = (LongPollWaiters) field.get(target);
            assertNotNull(waiters, "long-poll must be installed in the reference server");
            return waiters.waiterCount();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterEach
    void phase4NoLeakedWaiters() throws InterruptedException {
        assertTrue(awaitWaiters(0, MAX_WAIT_MILLIS + 3000), "no long-poll waiter may outlive its test");
    }

    // ---- results ----------------------------------------------------------------------------------------------

    protected record PollResult(@Nullable Task task, @Nullable Throwable failure, long elapsedMillis) {
    }

    protected final PollResult poll(Client client, String taskId, long currentGeneration) throws InterruptedException {
        long start = System.nanoTime();
        try {
            return finish(start, client.pollTask(query(taskId, currentGeneration), null));
        } catch (A2AClientException failure) {
            return new PollResult(null, failure, elapsedSince(start));
        }
    }

    protected final PollResult finish(long startNanos, TaskObservation observation) throws InterruptedException {
        try {
            ObservationEnd end = observation.completion().toCompletableFuture().get(20, TimeUnit.SECONDS);
            if (end.kind() != ObservationEnd.Kind.COMPLETED) {
                return new PollResult(null, end.cause() == null
                        ? new IllegalStateException("observation " + end.kind()) : end.cause(), elapsedSince(startNanos));
            }
            return new PollResult(end.finalView().task(), null, elapsedSince(startNanos));
        } catch (ExecutionException | TimeoutException failure) {
            return new PollResult(null, failure, elapsedSince(startNanos));
        }
    }

    protected static TaskQueryParams query(String taskId, long currentGeneration) {
        return TaskQueryParams.builder().id(taskId).currentGeneration(currentGeneration).build();
    }

    protected static long elapsedSince(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    protected final boolean awaitWaiters(int expected, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (longPollWaiterCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        return longPollWaiterCount() == expected;
    }
}
