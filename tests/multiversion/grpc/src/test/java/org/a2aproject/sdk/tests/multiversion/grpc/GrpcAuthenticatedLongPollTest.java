package org.a2aproject.sdk.tests.multiversion.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import jakarta.inject.Inject;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.GetTaskRequest;
import org.a2aproject.sdk.grpc.Message;
import org.a2aproject.sdk.grpc.Part;
import org.a2aproject.sdk.grpc.Role;
import org.a2aproject.sdk.grpc.SendMessageConfiguration;
import org.a2aproject.sdk.grpc.SendMessageRequest;
import org.a2aproject.sdk.grpc.Task;
import org.a2aproject.sdk.grpc.TaskState;
import org.a2aproject.sdk.server.apps.common.LongPollScenarioSupport;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * P4-T08 review M1: a long-poll {@code GetTask} leaves the thread the gRPC call arrived on, so the CDI request context
 * that the call runs in (and that identity, tracing and deployer beans read) must follow it. The owner is read, a
 * non-owner is told the task does not exist, and the request context is active where the request handler runs.
 */
@QuarkusTest
@TestProfile(GrpcAuthenticatedLongPollTest.AuthenticatedLongPollProfile.class)
public class GrpcAuthenticatedLongPollTest {

    private static final Metadata.Key<String> VERSION = Metadata.Key.of("a2a-version", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    /** The Phase 3 gRPC profile (agent, bounds, alternatives) plus the task-authorization security profile. */
    public static class AuthenticatedLongPollProfile extends GrpcScenarioTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.putAll(new TaskAuthorizationTestProfile().getConfigOverrides());
            return overrides;
        }
    }

    /** The profile's long-poll maximum wait ({@code a2a.long-poll.max-wait.millis}, see ScenarioTestProfile). */
    private static final long MAX_WAIT_MILLIS = 4000;

    @Inject
    RequestHandler requestHandler;

    private ManagedChannel channel;

    @BeforeEach
    public void open() {
        channel = ManagedChannelBuilder.forTarget("localhost:8081").usePlaintext().build();
        RequestContextProbeDecorator.GET_TASK_CONTEXT_ACTIVE.clear();
    }

    @AfterEach
    public void close() throws InterruptedException {
        channel.shutdownNow();
        channel.awaitTermination(10, TimeUnit.SECONDS);
    }

    @Test
    public void aLongPollRunsInTheRequestContextAndKeepsTheOwnerCheck() {
        A2AServiceGrpc.A2AServiceBlockingStub owner = stub("testuser", "testpass");
        Task created = owner.sendMessage(SendMessageRequest.newBuilder()
                .setMessage(Message.newBuilder().setMessageId("p4-auth-" + UUID.randomUUID())
                        .setContextId("p4-auth-ctx-" + UUID.randomUUID()).setRole(Role.ROLE_USER)
                        .addParts(Part.newBuilder().setText("phase3:work")))
                .setConfiguration(SendMessageConfiguration.newBuilder().setReturnImmediately(true)).build())
                .getTask();
        assertFalse(created.getId().isEmpty());
        RequestContextProbeDecorator.GET_TASK_CONTEXT_ACTIVE.clear();

        // A cursor behind the head answers at once, but it still takes the long-poll path (currentGeneration is set).
        Task read = owner.getTask(GetTaskRequest.newBuilder().setId(created.getId())
                .setCurrentGeneration(created.getGeneration() - 1).build());
        assertEquals(created.getId(), read.getId());
        assertEquals(List.of(true), RequestContextProbeDecorator.GET_TASK_CONTEXT_ACTIVE,
                "the request handler must run in the request context of the call");

        StatusRuntimeException notOwner = assertThrows(StatusRuntimeException.class,
                () -> stub("userB", "passB").getTask(GetTaskRequest.newBuilder().setId(created.getId())
                        .setCurrentGeneration(created.getGeneration() - 1).build()));
        assertEquals(Status.Code.NOT_FOUND, notOwner.getStatus().getCode(), notOwner.toString());
        assertTrue(RequestContextProbeDecorator.GET_TASK_CONTEXT_ACTIVE.stream().allMatch(Boolean::booleanValue),
                "the non-owner read must also run in the request context");
    }

    /**
     * P4-T09 (T08 review carry-over): a poll that really waits. An update committed by a second call wakes it, and the
     * request context, the request-scoped identity and the owner check are all still valid when the wait ends.
     */
    @Test
    public void aWaitingLongPollWokenByAnUpdateKeepsTheRequestContextIdentityAndOwnerCheck() throws Exception {
        A2AServiceGrpc.A2AServiceBlockingStub owner = stub("testuser", "testpass");
        Task created = createWorkingTask(owner);
        long polled = created.getGeneration();
        RequestContextProbeDecorator.GET_TASK_CONTEXT_ACTIVE.clear();
        RequestContextProbeDecorator.GET_TASK_AFTER.clear();

        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            long start = System.nanoTime();
            Future<Task> waiting = caller.submit(() -> owner.getTask(GetTaskRequest.newBuilder()
                    .setId(created.getId()).setCurrentGeneration(polled).build()));
            assertTrue(awaitWaiters(1, 3000), "the poll at the current generation must register a waiter");
            assertFalse(waiting.isDone(), "an equal generation must wait, not answer");
            assertEquals(List.of(), RequestContextProbeDecorator.GET_TASK_AFTER, "the read has not returned yet");

            // The second call commits an update to the same task as the same owner.
            stub("testuser", "testpass").sendMessage(SendMessageRequest.newBuilder()
                    .setMessage(Message.newBuilder().setMessageId("p4-auth-wake-" + UUID.randomUUID())
                            .setTaskId(created.getId()).setContextId(created.getContextId()).setRole(Role.ROLE_USER)
                            .addParts(Part.newBuilder().setText("phase3:work")))
                    .setConfiguration(SendMessageConfiguration.newBuilder().setReturnImmediately(true)).build());

            Task woken = waiting.get(MAX_WAIT_MILLIS, TimeUnit.MILLISECONDS);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertEquals(created.getId(), woken.getId());
            assertTrue(woken.getGeneration() > polled,
                    "the wake must deliver a newer generation, not the unchanged task at the deadline: " + woken.getGeneration());
            assertTrue(elapsedMillis < MAX_WAIT_MILLIS, "woken before the maximum wait: " + elapsedMillis + " ms");
        } finally {
            caller.shutdownNow();
        }

        assertEquals(List.of(true), RequestContextProbeDecorator.GET_TASK_CONTEXT_ACTIVE);
        assertEquals(List.of("active:testuser"), RequestContextProbeDecorator.GET_TASK_AFTER,
                "after the wait the request context is still active and the identity is still the owner");
        assertTrue(awaitWaiters(0, 3000), "no waiter may be left behind");
    }

    /**
     * P4-T09 (T08 review carry-over): the other way a poll ends. A caller ahead of the head waits the profile's maximum
     * wait and gets the unchanged task, still inside the request context and still as the owner.
     */
    @Test
    public void aLongPollThatWaitsTheMaximumKeepsTheRequestContextAndIdentity() throws Exception {
        A2AServiceGrpc.A2AServiceBlockingStub owner = stub("testuser", "testpass");
        Task created = createWorkingTask(owner);
        RequestContextProbeDecorator.GET_TASK_CONTEXT_ACTIVE.clear();
        RequestContextProbeDecorator.GET_TASK_AFTER.clear();

        long start = System.nanoTime();
        Task unchanged = owner.getTask(GetTaskRequest.newBuilder().setId(created.getId())
                .setCurrentGeneration(created.getGeneration() + 1000).build());
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertEquals(created.getId(), unchanged.getId());
        assertEquals(created.getGeneration(), unchanged.getGeneration(), "a deadline answers with the unchanged task");
        assertTrue(elapsedMillis >= MAX_WAIT_MILLIS - 500,
                "the call must really wait for the profile's maximum (4 s): " + elapsedMillis + " ms");
        assertEquals(List.of(true), RequestContextProbeDecorator.GET_TASK_CONTEXT_ACTIVE);
        assertEquals(List.of("active:testuser"), RequestContextProbeDecorator.GET_TASK_AFTER,
                "after the wait the request context is still active and the identity is still the owner");
        assertTrue(awaitWaiters(0, 3000), "no waiter may be left behind");
    }

    /** Creates a task and returns the stored task once the agent has left it WORKING, so its generation is stable. */
    private Task createWorkingTask(A2AServiceGrpc.A2AServiceBlockingStub owner) throws InterruptedException {
        Task created = owner.sendMessage(SendMessageRequest.newBuilder()
                .setMessage(Message.newBuilder().setMessageId("p4-auth-" + UUID.randomUUID())
                        .setContextId("p4-auth-ctx-" + UUID.randomUUID()).setRole(Role.ROLE_USER)
                        .addParts(Part.newBuilder().setText("phase3:work")))
                .setConfiguration(SendMessageConfiguration.newBuilder().setReturnImmediately(true)).build())
                .getTask();
        assertFalse(created.getId().isEmpty());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Task stored = owner.getTask(GetTaskRequest.newBuilder().setId(created.getId()).build());
        while (stored.getStatus().getState() != TaskState.TASK_STATE_WORKING && System.nanoTime() < deadline) {
            Thread.sleep(25);
            stored = owner.getTask(GetTaskRequest.newBuilder().setId(created.getId()).build());
        }
        assertEquals(TaskState.TASK_STATE_WORKING, stored.getStatus().getState(), "the agent must reach WORKING");
        return stored;
    }

    private boolean awaitWaiters(int expected, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (LongPollScenarioSupport.waitersOf(requestHandler) != expected && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        return LongPollScenarioSupport.waitersOf(requestHandler) == expected;
    }

    private A2AServiceGrpc.A2AServiceBlockingStub stub(String user, String password) {
        Metadata headers = new Metadata();
        headers.put(VERSION, "1.1");
        headers.put(AUTHORIZATION, "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)));
        return A2AServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }
}
