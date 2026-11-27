package org.a2aproject.sdk.tests.multiversion.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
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
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.ClientBuilder;
import org.a2aproject.sdk.client.transport.grpc.GrpcManagedChannelOptions;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransport;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransportConfigBuilder;
import org.a2aproject.sdk.compat03.conversion.Convert_v0_3_To10RequestHandler;
import org.a2aproject.sdk.compat03.spec.Artifact_v0_3;
import org.a2aproject.sdk.compat03.spec.Message_v0_3;
import org.a2aproject.sdk.compat03.spec.StreamingEventKind_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskArtifactUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskIdParams_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskStatusUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.Task_v0_3;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.Artifact;
import org.a2aproject.sdk.grpc.Part;
import org.a2aproject.sdk.grpc.Role;
import org.a2aproject.sdk.grpc.SendMessageRequest;
import org.a2aproject.sdk.grpc.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.apps.common.Phase3MutationScenarios;
import org.a2aproject.sdk.server.apps.common.Phase3OldObserver;
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.version.VersionedOutputProjector;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** P3-T19 gRPC production slice: the shared scenarios against the real reference gRPC server. */
@QuarkusTest
@TestProfile(Phase3GrpcTestProfile.class)
public class Phase3GrpcMutationTest extends Phase3MutationScenarios {

    private static final Metadata.Key<String> VERSION = Metadata.Key.of("a2a-version", Metadata.ASCII_STRING_MARSHALLER);

    @Inject
    ProtocolVersionCapture ingress;

    @Inject
    TestUtilsBean testUtils;

    @Inject
    RequestHandler requestHandler;

    @Inject
    Convert_v0_3_To10RequestHandler convert03;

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
    protected List<String> drainIngress() {
        return ingress.drainProtocolVersions();
    }

    @Override
    protected void commitWithoutPublication(Task task) {
        testUtils.saveTask(task);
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
    protected void send03Message(String taskId, String contextId, String text) throws Exception {
        Public03ClientSupport.sendToTask(transportUrl(), taskId, contextId, text);
    }

    /**
     * The gRPC handler subscribes with request(1) and replenishes one item per delivered event
     * ({@code GrpcHandler.convertToStreamResponse}), but a real client cannot make a filtered stream observable at a
     * finite demand, so the finite demand is applied to the very publisher the handler subscribes to: the request
     * handler's subscription stream through the same version projection the gRPC handler applies for 1.0, and the 0.3
     * conversion handler the 0.3 gRPC handler delegates to.
     */
    @Override
    protected Phase3OldObserver<?> observeUnderFiniteDemand(String version, String taskId) throws Exception {
        if (version.equals("1.0")) {
            Phase3OldObserver<StreamingEventKind> observer = new Phase3OldObserver<>(Phase3GrpcMutationTest::frame10);
            ServerCallContext context = context("1.0");
            VersionedOutputProjector.projectStream(requestHandler.onSubscribeToTask(new TaskIdParams(taskId), context),
                    context.getVersionPolicy()).subscribe(observer);
            return observer;
        }
        Phase3OldObserver<StreamingEventKind_v0_3> observer = new Phase3OldObserver<>(Phase3GrpcMutationTest::frame03);
        convert03.onResubscribeToTask(new TaskIdParams_v0_3(taskId), context("0.3")).subscribe(observer);
        return observer;
    }

    private static ServerCallContext context(String version) {
        HashMap<String, Object> state = new HashMap<>();
        state.put(ServerCallContext.TRANSPORT_KEY, TransportProtocol.GRPC);
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, state, Set.of(), version);
    }

    private static Phase3OldObserver.Frame frame10(StreamingEventKind event) {
        if (event instanceof Task task) {
            return new Phase3OldObserver.Frame("task", task.generation(), null, state10(task.status().state()),
                    task.artifacts().stream().map(org.a2aproject.sdk.spec.Artifact::artifactId).toList());
        }
        if (event instanceof org.a2aproject.sdk.spec.TaskStatusUpdateEvent status) {
            return new Phase3OldObserver.Frame("status", status.generation(), null, state10(status.status().state()),
                    List.of());
        }
        if (event instanceof org.a2aproject.sdk.spec.TaskArtifactUpdateEvent artifact) {
            return new Phase3OldObserver.Frame("artifact", artifact.generation(), artifact.artifact().artifactId(), null,
                    List.of());
        }
        if (event instanceof TaskMessageUpdateEvent message) {
            return new Phase3OldObserver.Frame("message", message.generation(), null, null, List.of());
        }
        return new Phase3OldObserver.Frame("other:" + event.getClass().getSimpleName(), 0, null, null, List.of());
    }

    private static @Nullable String state10(org.a2aproject.sdk.spec.TaskState state) {
        return state == org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED ? "completed" : state.name();
    }

    private static Phase3OldObserver.Frame frame03(StreamingEventKind_v0_3 event) {
        if (event instanceof Task_v0_3 task) {
            return new Phase3OldObserver.Frame("task", 0, null, task.status().state().asString(),
                    task.artifacts().stream().map(Artifact_v0_3::artifactId).toList());
        }
        if (event instanceof TaskStatusUpdateEvent_v0_3 status) {
            return new Phase3OldObserver.Frame("status", 0, null, status.status().state().asString(), List.of());
        }
        if (event instanceof TaskArtifactUpdateEvent_v0_3 artifact) {
            return new Phase3OldObserver.Frame("artifact", 0, artifact.artifact().artifactId(), null, List.of());
        }
        if (event instanceof Message_v0_3) {
            return new Phase3OldObserver.Frame("message", 0, null, null, List.of());
        }
        return new Phase3OldObserver.Frame("other:" + event.getClass().getSimpleName(), 0, null, null, List.of());
    }

    @Override
    protected Phase3OldObserver.TaskRead read03Task(String taskId) throws Exception {
        Task_v0_3 task = Public03ClientSupport.getTask(transportUrl(), taskId);
        return new Phase3OldObserver.TaskRead(task.status().state().asString(), task.status().state().isFinal(),
                task.artifacts().stream().map(Artifact_v0_3::artifactId).toList(),
                task.history().stream().map(Message_v0_3::messageId).toList());
    }

    /**
     * Sends raw selected-1.1 protobuf requests whose final artifact element is malformed. This supplements the
     * DTO-valid public-client cases; the server must answer {@code INVALID_PARAMS} in the protocol {@code ErrorInfo}.
     */
    @Override
    protected void assertRawMalformedFinalArtifactRejected(String taskId, String contextId, String otherTaskId)
            throws Exception {
        ManagedChannel channel = ManagedChannelBuilder.forTarget(transportUrl()).usePlaintext().build();
        try {
            Metadata headers = new Metadata();
            headers.put(VERSION, "1.1");
            var stub = A2AServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
            TaskArtifactUpdateEvent ok = update(taskId, contextId, "raw-ok");
            for (TaskArtifactUpdateEvent finalElement : List.of(
                    TaskArtifactUpdateEvent.newBuilder().setTaskId(taskId).setContextId(contextId).build(),
                    update(taskId, contextId, ""),
                    update(otherTaskId, contextId, "raw-other"))) {
                SendMessageRequest request = SendMessageRequest.newBuilder()
                        .setMessage(org.a2aproject.sdk.grpc.Message.newBuilder().setMessageId("raw-malformed-msg")
                                .setTaskId(taskId).setContextId(contextId).setRole(Role.ROLE_USER)
                                .addParts(Part.newBuilder().setText("phase3:noop")))
                        .addArtifactUpdates(ok).addArtifactUpdates(finalElement).build();
                StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                        () -> stub.sendMessage(request), "a malformed final artifact element must be rejected");
                assertEquals(Status.Code.INVALID_ARGUMENT, error.getStatus().getCode(), error.getMessage());
                com.google.rpc.Status status = StatusProto.fromThrowable(error);
                assertNotNull(status, error.getMessage());
                boolean invalidParams = false;
                for (var detail : status.getDetailsList()) {
                    if (detail.is(ErrorInfo.class)) {
                        invalidParams |= detail.unpack(ErrorInfo.class).getReason().equals("INVALID_PARAMS");
                    }
                }
                assertTrue(invalidParams, "the rejection carries the protocol ErrorInfo reason: " + error.getMessage());
            }
        } finally {
            channel.shutdownNow();
            channel.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    public void closingAPublicSubscriptionReleasesTheServerChildQueue() throws Exception {
        Task base = createWorkingTask();
        Client subscriber = open("1.1", true, false);
        CountDownLatch snapshot = new CountDownLatch(1);
        subscriber.subscribeToTask(new TaskIdParams(base.id()), List.of((event, card) -> snapshot.countDown()),
                error -> { }, null);
        assertTrue(snapshot.await(10, TimeUnit.SECONDS), "initial snapshot");
        assertTrue(awaitChildQueueCount(base.id(), 1), "the open subscription holds one child queue");

        subscriber.close();

        assertTrue(awaitChildQueueCount(base.id(), 0),
                "the cancelled subscription releases its child queue, count=" + childQueueCount(base.id()));
    }

    private boolean awaitChildQueueCount(String taskId, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (childQueueCount(taskId) == expected) {
                return true;
            }
            Thread.sleep(20);
        }
        return childQueueCount(taskId) == expected;
    }

    private static TaskArtifactUpdateEvent update(String taskId, String contextId, String artifactId) {
        return TaskArtifactUpdateEvent.newBuilder().setTaskId(taskId).setContextId(contextId)
                .setArtifact(Artifact.newBuilder().setArtifactId(artifactId).addParts(Part.newBuilder().setText("x")))
                .build();
    }
}
