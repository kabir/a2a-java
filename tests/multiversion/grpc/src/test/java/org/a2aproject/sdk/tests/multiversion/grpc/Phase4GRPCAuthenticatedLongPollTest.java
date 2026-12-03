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
import java.util.concurrent.TimeUnit;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * P4-T08 review M1: a long-poll {@code GetTask} leaves the thread the gRPC call arrived on, so the CDI request context
 * that the call runs in (and that identity, tracing and deployer beans read) must follow it. The owner is read, a
 * non-owner is told the task does not exist, and the request context is active where the request handler runs.
 */
@QuarkusTest
@TestProfile(Phase4GRPCAuthenticatedLongPollTest.AuthenticatedPhase4Profile.class)
public class Phase4GRPCAuthenticatedLongPollTest {

    private static final Metadata.Key<String> VERSION = Metadata.Key.of("a2a-version", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    /** The Phase 3 gRPC profile (agent, bounds, alternatives) plus the task-authorization security profile. */
    public static class AuthenticatedPhase4Profile extends Phase3GrpcTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.putAll(new TaskAuthorizationTestProfile().getConfigOverrides());
            return overrides;
        }
    }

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

    private A2AServiceGrpc.A2AServiceBlockingStub stub(String user, String password) {
        Metadata headers = new Metadata();
        headers.put(VERSION, "1.1");
        headers.put(AUTHORIZATION, "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)));
        return A2AServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }
}
