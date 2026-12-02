package org.a2aproject.sdk.server.apps.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import io.quarkus.arc.ClientProxy;
import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.ObservationEnd;
import org.a2aproject.sdk.client.TaskObservation;
import org.a2aproject.sdk.server.events.LongPollWaiters;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * P4-T06 public-client scenarios for the unary long-poll read and the webhook delivery version: trace rows L1, L3, L4
 * (non-authorization part) and W1-W3 of the Phase 4 plan. A transport supplies only the server hooks; the scenarios
 * run through a real public {@link Client} against the real reference server, with the Phase 3 test profile's long-poll
 * bounds ({@code a2a.long-poll.max-wait.millis=4000}).
 *
 * <p>Authorization on the call and on every wake (L4) is not observable through a public client in this
 * profile, which authenticates every caller as the same identity, so it stays at server-common
 * ({@code LongPollWaitersTest}, {@code LongPollGetTaskTest}).
 */
public abstract class Phase4LongPollScenarios extends Phase3ScenarioSupport {

    /** The configured long-poll maximum wait in the test profile. */
    protected static final long MAX_WAIT_MILLIS = 4000;

    /** The number of waiters registered in the server's long-poll registry. */
    protected abstract int longPollWaiterCount();

    protected abstract int childQueueCount(String taskId);

    protected abstract int pushConfigCount(String taskId);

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

    private static long elapsedSince(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    protected final boolean awaitWaiters(int expected, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (longPollWaiterCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        return longPollWaiterCount() == expected;
    }

    // ---- L1: below, equal and above the current generation -------------------------------------------------------

    @Test
    public void longPollBelowEqualAndAboveTheCurrentGeneration() throws Exception {
        Task base = createWorkingTask();
        long head = base.generation();
        assertTrue(head >= 1, "the working task must have a committed generation");
        Client poller = open("1.1", false, true);

        PollResult below = poll(poller, base.id(), head - 1);
        assertNull(below.failure(), String.valueOf(below.failure()));
        assertNotNull(below.task());
        assertEquals(head, below.task().generation(), "a caller behind the head gets the head at once");
        assertTrue(below.elapsedMillis() < 2000, "a caller behind the head must not wait: " + below.elapsedMillis());
        assertEquals(0, longPollWaiterCount(), "an immediate answer registers no waiter");

        long start = System.nanoTime();
        TaskObservation waiting = poller.pollTask(query(base.id(), head), null);
        assertTrue(awaitWaiters(1, 3000), "a caller at the head must register a waiter");
        Outcome mutation = observe(open("1.1", false, false), input(base, "p4-l1-equal", "phase3:work", null));
        assertNull(mutation.failure(), String.valueOf(mutation.failure()));
        PollResult equal = finish(start, waiting);
        assertNull(equal.failure(), String.valueOf(equal.failure()));
        assertNotNull(equal.task());
        assertTrue(equal.task().generation() > head, "a commit wakes the waiter with a newer generation");
        assertTrue(equal.elapsedMillis() < MAX_WAIT_MILLIS - 500, "the commit, not the timeout, ends the wait: "
                + equal.elapsedMillis());
        assertTrue(awaitWaiters(0, 2000), "the woken waiter is gone");

        Task current = storedTask(base.id());
        assertNotNull(current);
        PollResult above = poll(poller, base.id(), current.generation() + 5);
        assertNull(above.failure(), String.valueOf(above.failure()));
        assertNotNull(above.task());
        assertEquals(current.generation(), above.task().generation(),
                "a caller ahead of the head waits for the bound and gets the unchanged task");
        assertTrue(above.elapsedMillis() >= MAX_WAIT_MILLIS - 500, "a caller ahead of the head waits: "
                + above.elapsedMillis());
    }

    // ---- L3: finite bound, disconnect, no leak ----------------------------------------------------------------------

    @Test
    public void aTimedOutPollReturnsTheCurrentTaskInsideTheFiniteBoundAndLeavesNothingBehind() throws Exception {
        Task base = createWorkingTask();
        int queuesBefore = childQueueCount(base.id());
        Client poller = open("1.1", false, true);

        PollResult timedOut = poll(poller, base.id(), base.generation());

        assertNull(timedOut.failure(), "the server's maximum wait is an answer, not a client timeout: "
                + timedOut.failure());
        assertNotNull(timedOut.task());
        assertEquals(base.generation(), timedOut.task().generation(), "a timeout returns the unchanged task");
        assertTrue(timedOut.elapsedMillis() >= MAX_WAIT_MILLIS - 500, "the poll waited for the bound: "
                + timedOut.elapsedMillis());
        assertTrue(timedOut.elapsedMillis() < MAX_WAIT_MILLIS + 6000, "the wait is finite: " + timedOut.elapsedMillis());
        assertTrue(awaitWaiters(0, 2000), "a timed-out waiter is released");
        assertUntouched(base, storedTask(base.id()), "a long-poll read");
        assertEquals(queuesBefore, childQueueCount(base.id()), "a long-poll read opens no queue");
    }

    @Test
    public void cancellingOrClosingThePollObservationReleasesTheWaiterWellBeforeTheMaximumWait() throws Exception {
        for (String how : List.of("cancel", "close")) {
            Task base = createWorkingTask();
            int queuesBefore = childQueueCount(base.id());
            Client poller = open("1.1", false, true);
            TaskObservation waiting = poller.pollTask(query(base.id(), base.generation()), null);
            assertTrue(awaitWaiters(1, 3000), how + ": the poll must register a waiter");
            long start = System.nanoTime();

            if (how.equals("cancel")) {
                waiting.cancel();
            } else {
                waiting.close();
            }

            assertTrue(awaitWaiters(0, 2500), how + ": the disconnect must release the waiter");
            assertTrue(elapsedSince(start) < MAX_WAIT_MILLIS - 1000,
                    how + ": released by the disconnect, not by the timeout: " + elapsedSince(start));
            assertUntouched(base, storedTask(base.id()), how);
            assertEquals(queuesBefore, childQueueCount(base.id()), how + ": no queue is left behind");
        }
    }

    // ---- L4 (the part observable through a public client) -------------------------------------------------------------

    @Test
    public void aPollForAnUnknownTaskFailsWithTaskNotFoundAndRegistersNoWaiter() throws Exception {
        Client poller = open("1.1", false, true);

        PollResult missing = poll(poller, "p4-unknown-" + System.nanoTime(), 0);

        assertTypedFailure(missing.failure(), TaskNotFoundError.class, null);
        assertEquals(0, longPollWaiterCount());
        assertTrue(missing.elapsedMillis() < 2000, "a missing task answers at once: " + missing.elapsedMillis());
    }

    // ---- W1-W3: webhook delivery version ----------------------------------------------------------------------------

    @Test
    public void createConfigKeepsAnExplicitVersionOtherwiseTakesTheRequestVersionAndGetAndListRoundTripIt()
            throws Exception {
        Task base = createWorkingTask();
        Client client = open("1.1", false, false);

        TaskPushNotificationConfig explicit = client.createTaskPushNotificationConfiguration(
                config(base, "p4-explicit", "1.0"), null);
        TaskPushNotificationConfig inherited = client.createTaskPushNotificationConfiguration(
                config(base, "p4-request", null), null);
        TaskPushNotificationConfig patch = client.createTaskPushNotificationConfiguration(
                config(base, "p4-patch", "1.1.0"), null);

        assertEquals("1.0", explicit.protocolVersion(), "W1: an explicit version is kept");
        assertEquals("1.1", inherited.protocolVersion(), "W2: otherwise the request version");
        assertEquals("1.1", patch.protocolVersion(), "a patch level is dropped to the canonical major.minor");
        for (Map.Entry<String, String> expected : Map.of("p4-explicit", "1.0", "p4-request", "1.1", "p4-patch", "1.1")
                .entrySet()) {
            TaskPushNotificationConfig read = client.getTaskPushNotificationConfiguration(
                    new GetTaskPushNotificationConfigParams(base.id(), expected.getKey(), null), null);
            assertEquals(expected.getValue(), read.protocolVersion(), "get round-trips " + expected.getKey());
        }
        Map<String, String> listed = client.listTaskPushNotificationConfigurations(
                new ListTaskPushNotificationConfigsParams(base.id()), null).configs().stream()
                .collect(Collectors.toMap(TaskPushNotificationConfig::id, config -> String.valueOf(config.protocolVersion())));
        assertEquals(Map.of("p4-explicit", "1.0", "p4-request", "1.1", "p4-patch", "1.1"), listed,
                "list round-trips the canonical versions");
    }

    @Test
    public void createConfigRejectsAnInvalidOrUnsupportedVersionAndStoresNothing() throws Exception {
        Task base = createWorkingTask();
        Client client = open("1.1", false, false);
        int before = pushConfigCount(base.id());

        for (String bad : List.of("2.0", "not-a-version", "1", "1.1.x")) {
            A2AClientException failure = null;
            try {
                client.createTaskPushNotificationConfiguration(config(base, "p4-bad", bad), null);
            } catch (A2AClientException e) {
                failure = e;
            }
            assertTypedFailure(failure, InvalidParamsError.class, null);
        }

        assertEquals(before, pushConfigCount(base.id()), "W3: a rejected version stores nothing");
    }

    @Test
    public void inlineSendAndStreamingSendConfigsCarryTheirDeliveryVersion() throws Exception {
        Task unary = createWorkingTask();
        Outcome sent = observe(open("1.1", false, false), withConfig(unary, "p4-inline-unary", "1.0"));
        assertNull(sent.failure(), String.valueOf(sent.failure()));
        assertEquals(List.of("1.0"), versionsOf(open("1.1", false, false), unary), "unary send, explicit version");

        Task streamed = createWorkingTask();
        Outcome streaming = attemptCollected(open("1.1", true, false), withConfig(streamed, "p4-inline-stream", "1.0"));
        assertNull(streaming.failure(), String.valueOf(streaming.failure()));
        assertEquals(List.of("1.0"), versionsOf(open("1.1", false, false), streamed), "streaming send, explicit version");

        Task inherited = createWorkingTask();
        Outcome plain = observe(open("1.1", false, false), withConfig(inherited, "p4-inline-request", null));
        assertNull(plain.failure(), String.valueOf(plain.failure()));
        assertEquals(List.of("1.1"), versionsOf(open("1.1", false, false), inherited), "send, request version");

        Task invalid = createWorkingTask();
        Outcome rejected = observe(open("1.1", false, false), withConfig(invalid, "p4-inline-bad", "2.0"));
        assertTypedFailure(rejected.failure(), InvalidParamsError.class, null);
        assertEquals(0, pushConfigCount(invalid.id()), "W3: a rejected inline version stores nothing");
    }

    // ---- selected 1.0: unchanged ----------------------------------------------------------------------------------------

    @Test
    public void aSelectedOneZeroClientKeepsTheRejectionsAndSeesNoDeliveryVersion() throws Exception {
        Task base = createWorkingTask();
        Client legacy = open("1.0", false, false);

        assertThrows(A2AClientException.class, () -> legacy.pollTask(query(base.id(), 0), null));
        assertThrows(A2AClientException.class, () -> legacy.getTask(query(base.id(), 0), null));
        assertThrows(A2AClientException.class,
                () -> legacy.createTaskPushNotificationConfiguration(config(base, "p4-legacy-versioned", "1.1"), null));
        assertThrows(A2AClientException.class, () -> legacy.sendInput(withConfig(base, "p4-legacy-inline", "1.1")));
        assertEquals(0, pushConfigCount(base.id()), "a locally rejected input stores nothing");
        assertEquals(0, longPollWaiterCount());

        legacy.createTaskPushNotificationConfiguration(config(base, "p4-legacy", null), null);

        TaskPushNotificationConfig read = legacy.getTaskPushNotificationConfiguration(
                new GetTaskPushNotificationConfigParams(base.id(), "p4-legacy", null), null);
        assertNull(read.protocolVersion(), "a 1.0 caller sees no delivery version on get");
        assertEquals(List.of("null"), versionsOf(legacy, base), "a 1.0 caller sees no delivery version on list");
        assertEquals(List.of("1.0"), versionsOf(open("1.1", false, false), base),
                "the stored version is the 1.0 request version");
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    private static TaskPushNotificationConfig config(Task task, String id, @Nullable String version) {
        return TaskPushNotificationConfig.builder().id(id).taskId(task.id()).url(Phase3Webhook.url())
                .protocolVersion(version).build();
    }

    private static SendInputParams withConfig(Task task, String messageId, @Nullable String version) {
        return SendInputParams.builder().message(userMessage(task, messageId, "phase3:work"))
                .configuration(MessageSendConfiguration.builder()
                        .taskPushNotificationConfig(TaskPushNotificationConfig.builder().url(Phase3Webhook.url())
                                .protocolVersion(version).build()).build()).build();
    }

    private static List<String> versionsOf(Client reader, Task task) throws A2AClientException {
        return reader.listTaskPushNotificationConfigurations(new ListTaskPushNotificationConfigsParams(task.id()), null)
                .configs().stream().map(config -> String.valueOf(config.protocolVersion())).toList();
    }
}
