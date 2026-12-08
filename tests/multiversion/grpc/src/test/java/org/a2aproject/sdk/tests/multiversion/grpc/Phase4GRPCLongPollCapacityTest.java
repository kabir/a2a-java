package org.a2aproject.sdk.tests.multiversion.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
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
import org.a2aproject.sdk.client.ClientBuilder;
import org.a2aproject.sdk.client.transport.grpc.GrpcManagedChannelOptions;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransport;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransportConfigBuilder;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.GetTaskRequest;
import org.a2aproject.sdk.server.apps.common.Phase4ScenarioSupport;
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * P4-T09 (T08 review carry-over): the long-poll capacity error on the real gRPC wire. With
 * {@code a2a.long-poll.max-waiters=1} one waiter fills the registry. The next poll fails at once with the transport's
 * own {@code INTERNAL} status (by decision there is no spec error for "busy", see the P4-T03 handoff), the held waiter
 * is unaffected, and the waiter count returns to 0 when it ends.
 */
@QuarkusTest
@TestProfile(Phase4GRPCLongPollCapacityTest.CapacityOneProfile.class)
public class Phase4GRPCLongPollCapacityTest extends Phase4ScenarioSupport {

    private static final Metadata.Key<String> VERSION = Metadata.Key.of("a2a-version", Metadata.ASCII_STRING_MARSHALLER);

    /** The Phase 3 gRPC profile with a registry that holds a single waiter. */
    public static class CapacityOneProfile extends Phase3GrpcTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("a2a.long-poll.max-waiters", "1");
            return overrides;
        }
    }

    @Inject
    TestUtilsBean testUtils;

    @Inject
    RequestHandler requestHandler;

    @Override
    protected String transportProtocol() {
        return TransportProtocol.GRPC.asString();
    }

    @Override
    protected String transportUrl() {
        return "localhost:8081";
    }

    @Override
    protected void configureTransport(ClientBuilder builder) {
        builder.withTransport(GrpcTransport.class,
                new GrpcTransportConfigBuilder().managedChannel(GrpcManagedChannelOptions.builder().usePlaintext().build()));
    }

    @Override
    protected @Nullable Task storedTask(String taskId) {
        return testUtils.getTask(taskId);
    }

    @Override
    protected void deleteStoredTask(String taskId) {
        testUtils.deleteTask(taskId);
    }

    @Override
    protected int childQueueCount(String taskId) {
        return testUtils.getChildQueueCount(taskId);
    }

    @Override
    protected int longPollWaiterCount() {
        return waitersOf(requestHandler);
    }

    @Test
    public void aFullRegistryAnswersTheSecondPollWithInternalAndFreesItsCapacityAgain() throws Exception {
        Task base = createWorkingTask();
        ManagedChannel channel = ManagedChannelBuilder.forTarget(transportUrl()).usePlaintext().build();
        try {
            Metadata headers = new Metadata();
            headers.put(VERSION, "1.1");
            A2AServiceGrpc.A2AServiceBlockingStub stub = A2AServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
            GetTaskRequest atHead = GetTaskRequest.newBuilder().setId(base.id())
                    .setCurrentGeneration(base.generation()).build();

            // The first poll takes the only slot.
            CompletableFuture<org.a2aproject.sdk.grpc.Task> held = CompletableFuture.supplyAsync(() -> stub.getTask(atHead));
            assertTrue(awaitWaiters(1, 3000), "the first poll must hold the only waiter slot");

            StatusRuntimeException invalidId = assertThrows(StatusRuntimeException.class,
                    () -> stub.getTask(GetTaskRequest.newBuilder().setId(" ").setCurrentGeneration(0).build()));
            assertEquals(Status.Code.INVALID_ARGUMENT, invalidId.getStatus().getCode(), invalidId.toString());
            assertTrue(String.valueOf(invalidId.getStatus().getDescription()).contains("id is required"),
                    "task ID validation precedes the full-lane capacity error: " + invalidId);
            assertEquals(1, longPollWaiterCount(), "invalid input does not consume or disturb the held waiter");

            long start = System.nanoTime();
            StatusRuntimeException full = assertThrows(StatusRuntimeException.class, () -> stub.getTask(atHead));
            long elapsed = elapsedSince(start);
            assertEquals(Status.Code.INTERNAL, full.getStatus().getCode(), full.toString());
            assertTrue(String.valueOf(full.getStatus().getDescription()).contains("Too many concurrent long-poll requests"),
                    "the capacity message must reach the client: " + full);
            assertTrue(elapsed < MAX_WAIT_MILLIS - 1000, "a full registry fails at once, it does not wait: " + elapsed);
            assertEquals(1, longPollWaiterCount(), "the rejected poll registers nothing and the held waiter stays");
            assertFalse(held.isDone(), "the held poll is unaffected by the rejected one");

            // Commit an update: the held waiter is woken, and the count returns to zero.
            assertNull(observe(open("1.1", false, false), input(base, "p4-cap-wake", "phase3:work", null)).failure());
            org.a2aproject.sdk.grpc.Task woken = held.get(MAX_WAIT_MILLIS, TimeUnit.MILLISECONDS);
            assertTrue(woken.getGeneration() > base.generation(), "the commit woke the held poll");
            assertTrue(awaitWaiters(0, 3000), "the waiter count must return to 0");

            // The slot is free again: a new poll registers and ends at the maximum wait.
            Task current = storedTask(base.id());
            assertNotNull(current);
            CompletableFuture<org.a2aproject.sdk.grpc.Task> again = CompletableFuture.supplyAsync(() -> stub.getTask(
                    GetTaskRequest.newBuilder().setId(base.id()).setCurrentGeneration(current.generation()).build()));
            assertTrue(awaitWaiters(1, 3000), "the freed slot must be usable");
            assertEquals(current.generation(), again.get(MAX_WAIT_MILLIS + 6000, TimeUnit.MILLISECONDS).getGeneration());
        } finally {
            channel.shutdownNow();
            channel.awaitTermination(10, TimeUnit.SECONDS);
        }
        assertTrue(awaitWaiters(0, 3000), "no waiter may be left behind");
    }
}
