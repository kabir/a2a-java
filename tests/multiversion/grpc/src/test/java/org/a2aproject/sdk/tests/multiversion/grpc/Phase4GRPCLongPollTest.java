package org.a2aproject.sdk.tests.multiversion.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;

import jakarta.inject.Inject;

import com.google.rpc.ErrorInfo;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.MetadataUtils;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.a2aproject.sdk.client.ClientBuilder;
import org.a2aproject.sdk.client.transport.grpc.GrpcManagedChannelOptions;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransport;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransportConfigBuilder;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.GetTaskRequest;
import org.a2aproject.sdk.grpc.TaskPushNotificationConfig;
import org.a2aproject.sdk.server.apps.common.Phase3Webhook;
import org.a2aproject.sdk.server.apps.common.Phase4LongPollScenarios;
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * P4-T08 gRPC slice: the shared long-poll and delivery-version scenarios against the real reference server, plus the
 * raw wire cases that the public client can hide (gRPC status and {@code ErrorInfo} reason).
 */
@QuarkusTest
@TestProfile(Phase3GrpcTestProfile.class)
public class Phase4GRPCLongPollTest extends Phase4LongPollScenarios {

    private static final Metadata.Key<String> VERSION = Metadata.Key.of("a2a-version", Metadata.ASCII_STRING_MARSHALLER);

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
        // The SDK-owned channel: the public client creates, claims and closes it; no raw channel is injected.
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
    protected int pushConfigCount(String taskId) {
        return testUtils.pushConfigCount(taskId);
    }

    @Override
    protected int longPollWaiterCount() {
        return waitersOf(requestHandler);
    }

    /** B2: the reference run decorates the request handler with the OpenTelemetry decorator. */
    @Test
    public void theReferenceRunDecoratesTheRequestHandlerWithOpenTelemetry() {
        Object target = ClientProxy.unwrap(requestHandler);

        assertTrue(target.getClass().getSimpleName().endsWith("_Subclass"),
                "the request handler must be decorated in the reference run: " + target.getClass());
    }

    // ---- gRPC-specific: raw wire results ----------------------------------------------------------------------------

    @Test
    public void rawSelectedOneZeroKeepsUnsupportedOperationForCurrentGenerationAndDeliveryVersion() throws Exception {
        Task base = createWorkingTask();

        try (Raw raw = new Raw("1.0")) {
            Failure longPoll = raw.failure(() -> raw.stub.getTask(
                    GetTaskRequest.newBuilder().setId(base.id()).setCurrentGeneration(0).build()));
            assertEquals("UNSUPPORTED_OPERATION", longPoll.reason(), longPoll.toString());
            assertEquals(Status.Code.UNIMPLEMENTED, longPoll.code(), longPoll.toString());

            Failure versioned = raw.failure(() -> raw.stub.createTaskPushNotificationConfig(
                    TaskPushNotificationConfig.newBuilder().setTaskId(base.id()).setId("raw-10")
                            .setUrl(Phase3Webhook.url()).setProtocolVersion("1.1").build()));
            assertEquals("UNSUPPORTED_OPERATION", versioned.reason(), versioned.toString());
            assertEquals(longPoll.code(), versioned.code(), "both rejections use the same gRPC status");
        }
        assertEquals(0, pushConfigCount(base.id()), "a rejected request stores nothing");
        assertEquals(0, longPollWaiterCount());
    }

    @Test
    public void rawSelectedOneOnePassesCurrentGenerationAndDeliveryVersionAndRejectsInvalidValues() throws Exception {
        Task base = createWorkingTask();

        try (Raw raw = new Raw("1.1")) {
            org.a2aproject.sdk.grpc.Task behind = raw.stub.getTask(GetTaskRequest.newBuilder().setId(base.id())
                    .setCurrentGeneration(base.generation() - 1).build());
            assertEquals(base.id(), behind.getId());

            Failure negative = raw.failure(() -> raw.stub.getTask(
                    GetTaskRequest.newBuilder().setId(base.id()).setCurrentGeneration(-1).build()));
            assertEquals(Status.Code.INVALID_ARGUMENT, negative.code(), negative.toString());
            assertEquals("INVALID_PARAMS", negative.reason(), negative.toString());

            TaskPushNotificationConfig versioned = raw.stub.createTaskPushNotificationConfig(
                    TaskPushNotificationConfig.newBuilder().setTaskId(base.id()).setId("raw-11")
                            .setUrl(Phase3Webhook.url()).setProtocolVersion("1.0").build());
            assertEquals("1.0", versioned.getProtocolVersion());

            Failure invalid = raw.failure(() -> raw.stub.createTaskPushNotificationConfig(
                    TaskPushNotificationConfig.newBuilder().setTaskId(base.id()).setId("raw-bad")
                            .setUrl(Phase3Webhook.url()).setProtocolVersion("2.0").build()));
            assertEquals(Status.Code.INVALID_ARGUMENT, invalid.code(), invalid.toString());
            assertEquals("INVALID_PARAMS", invalid.reason(), invalid.toString());
        }
        assertEquals(1, pushConfigCount(base.id()), "only the valid configuration is stored");
        assertEquals(0, longPollWaiterCount());
    }

    private record Failure(Status.Code code, String reason, String message) {
    }

    /** A raw channel whose calls carry an explicit {@code a2a-version} header. */
    private final class Raw implements AutoCloseable {
        private final ManagedChannel channel = ManagedChannelBuilder.forTarget(transportUrl()).usePlaintext().build();
        private final A2AServiceGrpc.A2AServiceBlockingStub stub;

        Raw(String version) {
            Metadata headers = new Metadata();
            headers.put(VERSION, version);
            stub = A2AServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
        }

        Failure failure(Executable call) {
            StatusRuntimeException error = assertThrows(StatusRuntimeException.class, call);
            String reason = "";
            com.google.rpc.Status status = StatusProto.fromThrowable(error);
            if (status != null) {
                for (var detail : status.getDetailsList()) {
                    if (detail.is(ErrorInfo.class)) {
                        try {
                            reason = detail.unpack(ErrorInfo.class).getReason();
                        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
                            throw new AssertionError(e);
                        }
                    }
                }
            }
            return new Failure(error.getStatus().getCode(), reason, String.valueOf(error.getMessage()));
        }

        @Override
        public void close() throws InterruptedException {
            channel.shutdownNow();
            channel.awaitTermination(10, TimeUnit.SECONDS);
        }
    }
}
