package org.a2aproject.sdk.tests.multiversion.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.List;
import java.util.Set;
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
import org.a2aproject.sdk.client.ClientBuilder;
import org.a2aproject.sdk.client.transport.grpc.GrpcManagedChannelOptions;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransport;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransportConfigBuilder;
import org.a2aproject.sdk.compat03.conversion.Convert_v0_3_To10RequestHandler;
import org.a2aproject.sdk.compat03.spec.Artifact_v0_3;
import org.a2aproject.sdk.compat03.spec.StreamingEventKind_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskArtifactUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskIdParams_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskStatusUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.Task_v0_3;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.SubscribeToTaskRequest;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.apps.common.OldVersionObserver;
import org.a2aproject.sdk.server.apps.common.CursorPaginationScenarios;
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

/**
 * P4-T08 gRPC slice: cursor observation scenarios against the reference server, plus the raw wire cases of the cursor
 * rules (gRPC status and {@code ErrorInfo} reason), which the public client can hide.
 */
@QuarkusTest
@TestProfile(GrpcScenarioTestProfile.class)
public class GrpcCursorPaginationTest extends CursorPaginationScenarios {

    private static final Metadata.Key<String> VERSION = Metadata.Key.of("a2a-version", Metadata.ASCII_STRING_MARSHALLER);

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

    @Override
    protected void commitWithoutPublication(Task task) {
        testUtils.saveTask(task);
    }

    /**
     * As {@code GrpcMutationTest}: a real client cannot make a filtered stream observable at a finite demand, so
     * the finite demand is applied to the very publisher the gRPC handler subscribes to.
     */
    @Override
    protected OldVersionObserver<?> observeUnderFiniteDemand(String version, String taskId) throws Exception {
        if (version.equals("1.0")) {
            OldVersionObserver<StreamingEventKind> observer = new OldVersionObserver<>(GrpcCursorPaginationTest::frame10);
            ServerCallContext context = context("1.0");
            VersionedOutputProjector.projectStream(requestHandler.onSubscribeToTask(new TaskIdParams(taskId), context),
                    context.getVersionPolicy()).subscribe(observer);
            return observer;
        }
        OldVersionObserver<StreamingEventKind_v0_3> observer = new OldVersionObserver<>(GrpcCursorPaginationTest::frame03);
        convert03.onResubscribeToTask(new TaskIdParams_v0_3(taskId), context("0.3")).subscribe(observer);
        return observer;
    }

    // ---- gRPC-specific: raw wire results of the cursor rules ----------------------------------------------------

    @Test
    public void rawSelectedOneZeroRejectsAnyCursorWithUnsupportedOperation() throws Exception {
        Task base = createWorkingTask();

        for (long cursor : new long[] {0, base.generation(), 1000, -1}) {
            Failure failure = subscribe("1.0", base.id(), cursor);
            assertEquals("UNSUPPORTED_OPERATION", failure.reason(), "selected 1.0 with cursor " + cursor + ": " + failure);
            assertEquals(Status.Code.UNIMPLEMENTED, failure.code(), "selected 1.0 with cursor " + cursor + ": " + failure);
        }
        assertEquals(0, childQueueCount(base.id()), "a rejected observation leaves no child queue");
    }

    @Test
    public void rawSelectedOneOneRejectsNegativeCursorAsInvalidParams() throws Exception {
        Task base = createWorkingTask();

        Failure negative = subscribe("1.1", base.id(), -1);

        assertEquals(Status.Code.INVALID_ARGUMENT, negative.code(), negative.toString());
        assertEquals("INVALID_PARAMS", negative.reason(), negative.toString());
        assertEquals(0, childQueueCount(base.id()), "a rejected observation leaves no child queue");
    }

    @Test
    public void rawSelectedOneOneCursorOnUnknownTaskIsTaskNotFound() throws Exception {
        Failure unknown = subscribe("1.1", "p4-unknown-" + System.nanoTime(), 3);

        assertEquals(Status.Code.NOT_FOUND, unknown.code(), unknown.toString());
        assertEquals("TASK_NOT_FOUND", unknown.reason(), unknown.toString());
    }

    @Test
    public void rawSelectedOneOneCursorOnTerminalTaskIsUnsupportedOperation() throws Exception {
        Task base = createWorkingTask();
        Outcome done = observe(open("1.1", false, false), input(base, "raw-done", "phase3:artifacts-complete", null));
        assertNull(done.failure(), String.valueOf(done.failure()));

        Failure terminal = subscribe("1.1", base.id(), base.generation());

        assertEquals("UNSUPPORTED_OPERATION", terminal.reason(), terminal.toString());
        assertEquals(Status.Code.FAILED_PRECONDITION, terminal.code(), terminal.toString());
    }

    private record Failure(Status.Code code, String reason, String message) {
    }

    /** The subscription is a server stream: the rejection arrives with the first read. */
    private Failure subscribe(String version, String taskId, long cursor) throws Exception {
        ManagedChannel channel = ManagedChannelBuilder.forTarget(transportUrl()).usePlaintext().build();
        try {
            Metadata headers = new Metadata();
            headers.put(VERSION, version);
            var stub = A2AServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
            SubscribeToTaskRequest request = SubscribeToTaskRequest.newBuilder().setId(taskId)
                    .setTenant(streamingTenant(version)).setLastSeenGeneration(cursor).build();
            StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                    () -> stub.subscribeToTask(request).hasNext());
            String reason = "";
            com.google.rpc.Status status = StatusProto.fromThrowable(error);
            if (status != null) {
                for (var detail : status.getDetailsList()) {
                    if (detail.is(ErrorInfo.class)) {
                        reason = detail.unpack(ErrorInfo.class).getReason();
                    }
                }
            }
            return new Failure(error.getStatus().getCode(), reason, String.valueOf(error.getMessage()));
        } finally {
            channel.shutdownNow();
            channel.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    private static ServerCallContext context(String version) {
        HashMap<String, Object> state = new HashMap<>();
        state.put(ServerCallContext.TRANSPORT_KEY, TransportProtocol.GRPC);
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, state, Set.of(), version);
    }

    private static OldVersionObserver.Frame frame10(StreamingEventKind event) {
        if (event instanceof Task task) {
            return new OldVersionObserver.Frame("task", task.generation(), null, state10(task.status().state()),
                    task.artifacts().stream().map(org.a2aproject.sdk.spec.Artifact::artifactId).toList());
        }
        if (event instanceof org.a2aproject.sdk.spec.TaskStatusUpdateEvent status) {
            return new OldVersionObserver.Frame("status", status.generation(), null, state10(status.status().state()),
                    List.of());
        }
        if (event instanceof org.a2aproject.sdk.spec.TaskArtifactUpdateEvent artifact) {
            return new OldVersionObserver.Frame("artifact", artifact.generation(), artifact.artifact().artifactId(), null,
                    List.of());
        }
        if (event instanceof TaskMessageUpdateEvent message) {
            return new OldVersionObserver.Frame("message", message.generation(), null, null, List.of());
        }
        return new OldVersionObserver.Frame("other:" + event.getClass().getSimpleName(), 0, null, null, List.of());
    }

    private static @Nullable String state10(org.a2aproject.sdk.spec.TaskState state) {
        return state == org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED ? "completed" : state.name();
    }

    private static OldVersionObserver.Frame frame03(StreamingEventKind_v0_3 event) {
        if (event instanceof Task_v0_3 task) {
            return new OldVersionObserver.Frame("task", 0, null, task.status().state().asString(),
                    task.artifacts().stream().map(Artifact_v0_3::artifactId).toList());
        }
        if (event instanceof TaskStatusUpdateEvent_v0_3 status) {
            return new OldVersionObserver.Frame("status", 0, null, status.status().state().asString(), List.of());
        }
        if (event instanceof TaskArtifactUpdateEvent_v0_3 artifact) {
            return new OldVersionObserver.Frame("artifact", 0, artifact.artifact().artifactId(), null, List.of());
        }
        return new OldVersionObserver.Frame("other:" + event.getClass().getSimpleName(), 0, null, null, List.of());
    }
}
