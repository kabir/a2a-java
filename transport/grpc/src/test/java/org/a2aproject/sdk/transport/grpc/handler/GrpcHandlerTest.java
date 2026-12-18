package org.a2aproject.sdk.transport.grpc.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.protobuf.Empty;
import com.google.protobuf.Struct;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.internal.testing.StreamRecorder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import mutiny.zero.ZeroPublisher;
import org.a2aproject.sdk.grpc.AuthenticationInfo;
import org.a2aproject.sdk.grpc.CancelTaskRequest;
import org.a2aproject.sdk.grpc.DeleteTaskPushNotificationConfigRequest;
import org.a2aproject.sdk.grpc.GetTaskPushNotificationConfigRequest;
import org.a2aproject.sdk.grpc.GetTaskRequest;
import org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsRequest;
import org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsResponse;
import org.a2aproject.sdk.grpc.ListTasksRequest;
import org.a2aproject.sdk.grpc.ListTasksResponse;
import org.a2aproject.sdk.grpc.Message;
import org.a2aproject.sdk.grpc.Part;
import org.a2aproject.sdk.grpc.Role;
import org.a2aproject.sdk.grpc.SendMessageRequest;
import org.a2aproject.sdk.grpc.SendMessageResponse;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.grpc.SubscribeToTaskRequest;
import org.a2aproject.sdk.grpc.Task;
import org.a2aproject.sdk.grpc.TaskPushNotificationConfig;
import org.a2aproject.sdk.grpc.TaskState;
import org.a2aproject.sdk.grpc.TaskStatus;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.TransportMetadata;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.events.EventConsumer;
import org.a2aproject.sdk.server.multitenancy.AgentCardRouter;
import org.a2aproject.sdk.server.requesthandlers.AbstractA2ARequestHandlerTest;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentExtension;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.spec.TimelineEntry;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentMatchers;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.Mockito;

@Timeout(value = 1, unit = TimeUnit.MINUTES)
public class GrpcHandlerTest extends AbstractA2ARequestHandlerTest {

    @Test
    void rejectsInvalidClientRoleInSendAndStream() throws Exception {
        AtomicBoolean executed = new AtomicBoolean();
        agentExecutorExecute = (context, emitter) -> executed.set(true);
        GrpcHandler handler = new TestGrpcHandler(CARD, requestHandler, internalExecutor);
        for (Role role : List.of(Role.ROLE_AGENT, Role.ROLE_UNSPECIFIED)) {
            Message message = GRPC_MESSAGE.toBuilder().clearTaskId().clearContextId().setRole(role).build();
            SendMessageRequest request = SendMessageRequest.newBuilder().setMessage(message).build();
            StreamRecorder<SendMessageResponse> response = StreamRecorder.create();
            StreamRecorder<StreamResponse> stream = StreamRecorder.create();
            handler.sendMessage(request, response);
            handler.sendStreamingMessage(request, stream);
            assertGrpcReason(response, Status.Code.INVALID_ARGUMENT, "INVALID_PARAMS");
            assertGrpcReason(stream, Status.Code.INVALID_ARGUMENT, "INVALID_PARAMS");
        }
        Assertions.assertFalse(executed.get());
    }

    @Test
    void liveDuplexRouteIsDisabledByDefaultAndFixtureGatesRunBeforeExchangeOpen() {
        RequestHandler disabledHandler = Mockito.mock(RequestHandler.class, Mockito.CALLS_REAL_METHODS);
        GrpcHandler disabled = new TestGrpcHandler(selected11Card(), disabledHandler, internalExecutor);
        StreamRecorder<StreamResponse> disabledResponse = StreamRecorder.create();
        disabled.sendLiveMessage(disabledResponse);
        assertEquals(Status.Code.UNIMPLEMENTED,
                ((io.grpc.StatusRuntimeException) disabledResponse.getError()).getStatus().getCode());
        Mockito.verify(disabledHandler, Mockito.never()).onOpenLiveExchange(ArgumentMatchers.any());

        InterfaceRegistration registration = new InterfaceRegistration(TransportProtocol.GRPC,
                "grpc://fixture", null, Set.of("1.1"), true);
        for (FixtureCase fixtureCase : List.of(
                new FixtureCase("grpc://wrong", null, "1.1", "1.1", false),
                new FixtureCase("grpc://fixture", "tenant", "1.1", "1.1", false),
                new FixtureCase("grpc://fixture", null, null, "1.1", false),
                new FixtureCase("grpc://fixture", null, "1.0", "1.1", false),
                new FixtureCase("grpc://fixture", null, "1.1", "1.0", false),
                new FixtureCase("grpc://fixture", null, "1.1", "1.1", true))) {
            RequestHandler requestHandler = Mockito.mock(RequestHandler.class, Mockito.CALLS_REAL_METHODS);
            if (fixtureCase.denyAuthorization()) {
                Mockito.doThrow(new org.a2aproject.sdk.spec.TaskNotFoundError())
                        .when(requestHandler).authorizeTaskAccess(ArgumentMatchers.nullable(String.class),
                                ArgumentMatchers.any(), ArgumentMatchers.any());
            }
            AgentCard card = AgentCard.builder(selected11Card())
                    .supportedInterfaces(List.of(new AgentInterface("GRPC", "grpc://fixture", null, "1.1")))
                    .capabilities(AgentCapabilities.builder().streaming(true).build()).build();
            GrpcHandler handler = new FixtureGrpcHandler(card, requestHandler, registration,
                    fixtureCase.configuredEndpoint(), fixtureCase.contextFactoryVersion());
            ServerCallStreamObserver<StreamResponse> response = Mockito.mock(ServerCallStreamObserver.class);
            io.grpc.Context grpcContext = io.grpc.Context.current()
                    .withValue(org.a2aproject.sdk.transport.grpc.context.GrpcContextKeys.VERSION_HEADER_KEY,
                            fixtureCase.ingressVersion());
            io.grpc.Context previous = grpcContext.attach();
            try {
                StreamObserver<org.a2aproject.sdk.grpc.StreamRequest> input = handler.sendLiveMessage(response);
                if ("1.1".equals(fixtureCase.ingressVersion())) {
                    org.a2aproject.sdk.grpc.Message message = org.a2aproject.sdk.grpc.Message.newBuilder()
                            .setMessageId("live-message")
                            .setRole(Role.ROLE_USER)
                            .addParts(Part.newBuilder().setText("input"))
                            .build();
                    org.a2aproject.sdk.grpc.StreamRequest frame = org.a2aproject.sdk.grpc.StreamRequest.newBuilder()
                            .setSendMessage(SendMessageRequest.newBuilder().setMessage(message))
                            .setTenant(fixtureCase.tenant() == null ? "" : fixtureCase.tenant())
                            .build();
                    input.onNext(frame);
                }
            } finally {
                grpcContext.detach(previous);
            }
            Mockito.verify(requestHandler, Mockito.never()).onOpenLiveExchange(ArgumentMatchers.any());
        }
    }

    private record FixtureCase(String configuredEndpoint, String tenant, String ingressVersion,
            String contextFactoryVersion, boolean denyAuthorization) {
    }

    private static final Message GRPC_MESSAGE = Message.newBuilder()
            .setTaskId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
            .setContextId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.contextId())
            .setMessageId(AbstractA2ARequestHandlerTest.MESSAGE.messageId())
            .setRole(Role.ROLE_USER)
            .addParts(Part.newBuilder()
                    .setText(((TextPart) AbstractA2ARequestHandlerTest.MESSAGE.parts().get(0)).text())
                    .setMetadata(Struct.newBuilder().build())
                    .build())
            .setMetadata(Struct.newBuilder().build())
            .build();

    @Test
    void selected11ArtifactOnlyInputUsesCompanionBoundaryBeforeLegacyHandler() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class, Mockito.CALLS_REAL_METHODS);
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
        org.a2aproject.sdk.grpc.SendMessageRequest request = org.a2aproject.sdk.grpc.SendMessageRequest.newBuilder()
                .addArtifactUpdates(org.a2aproject.sdk.grpc.TaskArtifactUpdateEvent.newBuilder()
                        .setTaskId("task-1")
                        .setContextId("context-1")
                        .setArtifact(org.a2aproject.sdk.grpc.Artifact.newBuilder()
                                .setArtifactId("input-1")
                                .addParts(Part.newBuilder().setText("payload"))))
                .build();
        StreamRecorder<SendMessageResponse> recorder = StreamRecorder.create();

        io.grpc.Context grpcContext = io.grpc.Context.current()
                .withValue(org.a2aproject.sdk.transport.grpc.context.GrpcContextKeys.VERSION_HEADER_KEY, "1.1");
        io.grpc.Context previous = grpcContext.attach();
        try {
            handler.sendMessage(request, recorder);
        } finally {
            grpcContext.detach(previous);
        }
        recorder.awaitCompletion(5, TimeUnit.SECONDS);

        Assertions.assertInstanceOf(StatusRuntimeException.class, recorder.getError());
        assertEquals(Status.Code.FAILED_PRECONDITION,
                ((StatusRuntimeException) recorder.getError()).getStatus().getCode());
        Mockito.verify(customHandler, Mockito.never()).onMessageSend(Mockito.any(), Mockito.any());
    }

    @Test
    void selected11StreamingArtifactsAndGuardsReachCompanionStreamBoundary() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class, Mockito.CALLS_REAL_METHODS);
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
        List<SendMessageRequest> requests = List.of(
                SendMessageRequest.newBuilder()
                        .addArtifactUpdates(org.a2aproject.sdk.grpc.TaskArtifactUpdateEvent.newBuilder()
                                .setTaskId("task-1").setContextId("context-1")
                                .setArtifact(org.a2aproject.sdk.grpc.Artifact.newBuilder()
                                        .setArtifactId("input-1").addParts(Part.newBuilder().setText("payload"))))
                        .build(),
                SendMessageRequest.newBuilder().setMessage(GRPC_MESSAGE)
                        .setConfiguration(org.a2aproject.sdk.grpc.SendMessageConfiguration.newBuilder()
                                .setIfGenerationMatch(0))
                        .build());
        for (SendMessageRequest request : requests) {
            StreamRecorder<StreamResponse> recorder = StreamRecorder.create();
            withVersion("1.1", () -> handler.sendStreamingMessage(request, recorder));
            recorder.awaitCompletion(5, TimeUnit.SECONDS);
            // The default companion boundary refuses advanced input; transport admission must not.
            assertGrpcReason(recorder, Status.Code.FAILED_PRECONDITION, "UNSUPPORTED_OPERATION");
        }
        ArgumentCaptor<SendInputParams> captor = ArgumentCaptor.forClass(SendInputParams.class);
        Mockito.verify(customHandler, Mockito.times(2)).onSendInputStream(captor.capture(), Mockito.any());
        assertEquals(1, captor.getAllValues().get(0).artifactUpdates().size());
        assertEquals(0L, captor.getAllValues().get(1).configuration().ifGenerationMatch());
        Mockito.verify(customHandler, Mockito.never()).onMessageSendStream(Mockito.any(), Mockito.any());
    }

    @Test
    void selected11UnaryTimelineOptionReachesCompanionBoundary() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class, Mockito.CALLS_REAL_METHODS);
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .setConfiguration(org.a2aproject.sdk.grpc.SendMessageConfiguration.newBuilder().setTimelineLength(5))
                .build();
        StreamRecorder<SendMessageResponse> recorder = StreamRecorder.create();

        withVersion("1.1", () -> handler.sendMessage(request, recorder));
        recorder.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcReason(recorder, Status.Code.FAILED_PRECONDITION, "UNSUPPORTED_OPERATION");
        ArgumentCaptor<SendInputParams> captor = ArgumentCaptor.forClass(SendInputParams.class);
        Mockito.verify(customHandler).onSendInput(captor.capture(), Mockito.any());
        assertEquals(5, captor.getValue().configuration().timelineLength());
        Mockito.verify(customHandler, Mockito.never()).onMessageSend(Mockito.any(), Mockito.any());
    }

    @Test
    void selected11DeliveryVersionReachesTheCoreForSendStreamingSendAndCreateConfig() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(MINIMAL_TASK).when(customHandler).onSendInput(Mockito.any(), Mockito.any());
        Mockito.doNothing().when(customHandler).authorizeTaskAccess(Mockito.any(), Mockito.any(), Mockito.any());
        Mockito.doReturn(ZeroPublisher.fromItems(MINIMAL_TASK)).when(customHandler)
                .onSendInputStream(Mockito.any(), Mockito.any());
        Mockito.doAnswer(invocation -> invocation.getArgument(0)).when(customHandler)
                .onCreateTaskPushNotificationConfig(Mockito.any(), Mockito.any());
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
        TaskPushNotificationConfig versioned = TaskPushNotificationConfig.newBuilder().setTaskId("task-1")
                .setUrl("https://example.invalid/hook").setProtocolVersion("1.1").build();
        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .setConfiguration(org.a2aproject.sdk.grpc.SendMessageConfiguration.newBuilder()
                        .setTaskPushNotificationConfig(versioned.toBuilder().setProtocolVersion("1.0")))
                .build();
        StreamRecorder<SendMessageResponse> unary = StreamRecorder.create();
        StreamRecorder<StreamResponse> streaming = StreamRecorder.create();
        StreamRecorder<TaskPushNotificationConfig> created = StreamRecorder.create();

        withVersion("1.1", () -> handler.sendMessage(request, unary));
        withVersion("1.1", () -> handler.sendStreamingMessage(request, streaming));
        withVersion("1.1", () -> handler.createTaskPushNotificationConfig(versioned, created));
        unary.awaitCompletion(5, TimeUnit.SECONDS);
        streaming.awaitCompletion(5, TimeUnit.SECONDS);
        created.awaitCompletion(5, TimeUnit.SECONDS);

        Assertions.assertNull(unary.getError());
        Assertions.assertNull(streaming.getError());
        Assertions.assertNull(created.getError());
        ArgumentCaptor<SendInputParams> sends = ArgumentCaptor.forClass(SendInputParams.class);
        Mockito.verify(customHandler).onSendInput(sends.capture(), Mockito.any());
        assertEquals("1.0", sends.getValue().configuration().taskPushNotificationConfig().protocolVersion());
        ArgumentCaptor<SendInputParams> streams = ArgumentCaptor.forClass(SendInputParams.class);
        Mockito.verify(customHandler).onSendInputStream(streams.capture(), Mockito.any());
        assertEquals("1.0", streams.getValue().configuration().taskPushNotificationConfig().protocolVersion());
        ArgumentCaptor<org.a2aproject.sdk.spec.TaskPushNotificationConfig> configs =
                ArgumentCaptor.forClass(org.a2aproject.sdk.spec.TaskPushNotificationConfig.class);
        Mockito.verify(customHandler).onCreateTaskPushNotificationConfig(configs.capture(), Mockito.any());
        assertEquals("1.1", configs.getValue().protocolVersion());
        assertEquals("1.1", created.getValues().get(0).getProtocolVersion());
    }

    @Test
    void selected10DeliveryVersionIsRejectedAtEveryCallSiteBeforeTheCore() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class, Mockito.CALLS_REAL_METHODS);
        GrpcHandler handler = handlerWithVersion(CARD, customHandler, "1.0");
        TaskPushNotificationConfig versioned = TaskPushNotificationConfig.newBuilder().setTaskId("task-1")
                .setUrl("https://example.invalid/hook").setProtocolVersion("1.1").build();
        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .setConfiguration(org.a2aproject.sdk.grpc.SendMessageConfiguration.newBuilder()
                        .setTaskPushNotificationConfig(versioned))
                .build();
        StreamRecorder<SendMessageResponse> unary = StreamRecorder.create();
        StreamRecorder<StreamResponse> streaming = StreamRecorder.create();
        StreamRecorder<TaskPushNotificationConfig> created = StreamRecorder.create();

        withVersion("1.0", () -> handler.sendMessage(request, unary));
        withVersion("1.0", () -> handler.sendStreamingMessage(request, streaming));
        withVersion("1.0", () -> handler.createTaskPushNotificationConfig(versioned, created));
        unary.awaitCompletion(5, TimeUnit.SECONDS);
        streaming.awaitCompletion(5, TimeUnit.SECONDS);
        created.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcReason(unary, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        assertGrpcReason(streaming, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        assertGrpcReason(created, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        Mockito.verifyNoInteractions(customHandler);
    }

    @Test
    void explicit10AdvancedInputIsRejectedBeforeLegacyDispatch() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        GrpcHandler handler = handlerWithVersion(CARD, customHandler, "1.0");
        List<SendMessageRequest> requests = List.of(
                SendMessageRequest.newBuilder().setMessage(GRPC_MESSAGE)
                        .setConfiguration(org.a2aproject.sdk.grpc.SendMessageConfiguration.newBuilder()
                                .setIfGenerationMatch(0))
                        .build(),
                SendMessageRequest.newBuilder().setMessage(GRPC_MESSAGE)
                        .setConfiguration(org.a2aproject.sdk.grpc.SendMessageConfiguration.newBuilder()
                                .setTimelineLength(1))
                        .build(),
                SendMessageRequest.newBuilder()
                        .addArtifactUpdates(org.a2aproject.sdk.grpc.TaskArtifactUpdateEvent.newBuilder()
                                .setTaskId("task-1").setContextId("context-1")
                                .setArtifact(org.a2aproject.sdk.grpc.Artifact.newBuilder()
                                        .setArtifactId("input-1").addParts(Part.newBuilder().setText("payload"))))
                        .build());
        for (SendMessageRequest request : requests) {
            StreamRecorder<SendMessageResponse> unary = StreamRecorder.create();
            StreamRecorder<StreamResponse> streaming = StreamRecorder.create();
            withVersion("1.0", () -> handler.sendMessage(request, unary));
            withVersion("1.0", () -> handler.sendStreamingMessage(request, streaming));
            unary.awaitCompletion(5, TimeUnit.SECONDS);
            streaming.awaitCompletion(5, TimeUnit.SECONDS);
            assertGrpcReason(unary, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
            assertGrpcReason(streaming, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        }
        Mockito.verifyNoInteractions(customHandler);
    }

    @Test
    void timelineLengthOnQueriesIsForwardedFor11AndRejectedForExplicit10() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        Mockito.when(customHandler.onGetTask(Mockito.any(), Mockito.any())).thenReturn(MINIMAL_TASK);
        Mockito.when(customHandler.onListTasks(Mockito.any(), Mockito.any()))
                .thenReturn(new org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult(List.of(MINIMAL_TASK), 1, 1, null));
        GrpcHandler handler11 = handlerWithVersion(selected11Card(), customHandler, "1.1");
        StreamRecorder<Task> get = StreamRecorder.create();
        StreamRecorder<ListTasksResponse> list = StreamRecorder.create();

        withVersion("1.1", () -> handler11.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setTimelineLength(2).build(), get));
        withVersion("1.1", () -> handler11.listTasks(ListTasksRequest.newBuilder()
                .setTimelineLength(2).build(), list));
        get.awaitCompletion(5, TimeUnit.SECONDS);
        list.awaitCompletion(5, TimeUnit.SECONDS);

        Assertions.assertNull(get.getError());
        Assertions.assertNull(list.getError());
        ArgumentCaptor<org.a2aproject.sdk.spec.TaskQueryParams> getCaptor =
                ArgumentCaptor.forClass(org.a2aproject.sdk.spec.TaskQueryParams.class);
        Mockito.verify(customHandler).onGetTask(getCaptor.capture(), Mockito.any());
        assertEquals(2, getCaptor.getValue().timelineLength());
        ArgumentCaptor<org.a2aproject.sdk.spec.ListTasksParams> listCaptor =
                ArgumentCaptor.forClass(org.a2aproject.sdk.spec.ListTasksParams.class);
        Mockito.verify(customHandler).onListTasks(listCaptor.capture(), Mockito.any());
        assertEquals(2, listCaptor.getValue().timelineLength());

        RequestHandler legacyHandler = Mockito.mock(RequestHandler.class);
        GrpcHandler handler10 = handlerWithVersion(CARD, legacyHandler, "1.0");
        StreamRecorder<Task> get10 = StreamRecorder.create();
        StreamRecorder<ListTasksResponse> list10 = StreamRecorder.create();
        withVersion("1.0", () -> handler10.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setTimelineLength(2).build(), get10));
        withVersion("1.0", () -> handler10.listTasks(ListTasksRequest.newBuilder()
                .setTimelineLength(2).build(), list10));
        get10.awaitCompletion(5, TimeUnit.SECONDS);
        list10.awaitCompletion(5, TimeUnit.SECONDS);
        assertGrpcReason(get10, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        assertGrpcReason(list10, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        Mockito.verifyNoInteractions(legacyHandler);
    }

    @Test
    void selected11CurrentGenerationReachesTheCoreAndNegativeIsInvalidParams() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        Mockito.when(customHandler.onGetTask(Mockito.any(), Mockito.any())).thenReturn(MINIMAL_TASK);
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
        StreamRecorder<Task> zero = StreamRecorder.create();
        StreamRecorder<Task> positive = StreamRecorder.create();
        StreamRecorder<Task> negative = StreamRecorder.create();

        withVersion("1.1", () -> handler.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setCurrentGeneration(0).build(), zero));
        zero.awaitCompletion(5, TimeUnit.SECONDS);
        Assertions.assertNull(zero.getError());
        withVersion("1.1", () -> handler.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setCurrentGeneration(7).setTimelineLength(5).build(), positive));
        positive.awaitCompletion(5, TimeUnit.SECONDS);
        Assertions.assertNull(positive.getError());
        withVersion("1.1", () -> handler.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setCurrentGeneration(-1).build(), negative));
        zero.awaitCompletion(5, TimeUnit.SECONDS);
        negative.awaitCompletion(5, TimeUnit.SECONDS);

        Assertions.assertNull(zero.getError());
        assertGrpcReason(negative, Status.Code.INVALID_ARGUMENT, "INVALID_PARAMS");
        ArgumentCaptor<org.a2aproject.sdk.spec.TaskQueryParams> captor =
                ArgumentCaptor.forClass(org.a2aproject.sdk.spec.TaskQueryParams.class);
        Mockito.verify(customHandler, Mockito.times(2)).onGetTask(captor.capture(), Mockito.any());
        assertEquals(0L, captor.getAllValues().get(0).currentGeneration());
        assertEquals(7L, captor.getAllValues().get(1).currentGeneration());
        assertEquals(5, captor.getAllValues().get(1).timelineLength());
    }

    @Test
    void selected10CurrentGenerationStaysUnsupportedBeforeTheCore() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        GrpcHandler handler = handlerWithVersion(CARD, customHandler, "1.0");
        StreamRecorder<Task> zero = StreamRecorder.create();
        StreamRecorder<Task> positive = StreamRecorder.create();
        StreamRecorder<Task> negative = StreamRecorder.create();

        withVersion("1.0", () -> handler.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setCurrentGeneration(0).build(), zero));
        withVersion("1.0", () -> handler.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setCurrentGeneration(7).build(), positive));
        withVersion("1.0", () -> handler.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setCurrentGeneration(-1).build(), negative));
        zero.awaitCompletion(5, TimeUnit.SECONDS);
        positive.awaitCompletion(5, TimeUnit.SECONDS);
        negative.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcReason(zero, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        assertGrpcReason(positive, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        // Unchanged 1.0 behaviour: a negative value is rejected as invalid params before the version rule.
        assertGrpcReason(negative, Status.Code.INVALID_ARGUMENT, "INVALID_PARAMS");
        Mockito.verifyNoInteractions(customHandler);
    }

    // P4-T08 B: the unary GetTask long-poll is released when the client cancels the call.

    @SuppressWarnings("unchecked")
    private static ServerCallStreamObserver<Task> cancellableObserver(
            java.util.concurrent.atomic.AtomicReference<Runnable> cancelHandler) {
        ServerCallStreamObserver<Task> observer = Mockito.mock(ServerCallStreamObserver.class);
        Mockito.doAnswer(invocation -> {
            cancelHandler.set(invocation.getArgument(0));
            return null;
        }).when(observer).setOnCancelHandler(Mockito.any());
        return observer;
    }

    @Test
    void getTaskWithCurrentGenerationWaitsOffTheCallerThreadAndAClientCancelReleasesItsWaiterOnce() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Runnable> cancelHandler =
                new java.util.concurrent.atomic.AtomicReference<>();
        ServerCallStreamObserver<Task> observer = cancellableObserver(cancelHandler);
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        AtomicInteger callbackRuns = new AtomicInteger();
        AtomicBoolean cancelHandlerWasArmedFirst = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<Thread> serviceThread =
                new java.util.concurrent.atomic.AtomicReference<>();
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        Mockito.when(customHandler.onGetTask(Mockito.any(), Mockito.any())).thenAnswer(invocation -> {
            ServerCallContext callContext = invocation.getArgument(1);
            cancelHandlerWasArmedFirst.set(cancelHandler.get() != null);
            serviceThread.set(Thread.currentThread());
            callContext.setEventConsumerCancelCallback(() -> {
                callbackRuns.incrementAndGet();
                released.countDown();
            });
            waiting.countDown();
            released.await(10, TimeUnit.SECONDS);
            callContext.setEventConsumerCancelCallback(null);
            return MINIMAL_TASK;
        });
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
        Thread caller = Thread.currentThread();

        withVersion("1.1", () -> handler.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setCurrentGeneration(1).build(), observer));

        assertTrue(waiting.await(5, TimeUnit.SECONDS), "the read must be waiting when the service method has returned");
        Assertions.assertNotSame(caller, serviceThread.get(), "the long-poll must not hold the caller's thread");
        assertTrue(cancelHandlerWasArmedFirst.get(), "the cancel handler is armed before the handler call");
        cancelHandler.get().run();
        cancelHandler.get().run();
        assertTrue(released.await(5, TimeUnit.SECONDS), "a client cancel must release the waiting read");
        Mockito.verify(observer, Mockito.timeout(5000)).onNext(Mockito.any());
        Mockito.verify(observer, Mockito.timeout(5000)).onCompleted();
        assertEquals(1, callbackRuns.get(), "the cancel callback fires once");
    }

    @Test
    void aCancelAfterTheUnaryReadHasFinishedDoesNotInvokeTheCancelCallback() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Runnable> cancelHandler =
                new java.util.concurrent.atomic.AtomicReference<>();
        ServerCallStreamObserver<Task> observer = cancellableObserver(cancelHandler);
        AtomicInteger callbackRuns = new AtomicInteger();
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        Mockito.when(customHandler.onGetTask(Mockito.any(), Mockito.any())).thenAnswer(invocation -> {
            ServerCallContext callContext = invocation.getArgument(1);
            callContext.setEventConsumerCancelCallback(callbackRuns::incrementAndGet);
            return MINIMAL_TASK;
        });
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");

        withVersion("1.1", () -> handler.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setCurrentGeneration(1).build(), observer));
        Mockito.verify(observer, Mockito.timeout(5000)).onCompleted();
        cancelHandler.get().run();

        assertEquals(0, callbackRuns.get(), "the watch is disarmed once the read has finished");
    }

    @Test
    void aCallCancelledWhileTheReadWaitedForAThreadIsNotReadAtAll() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Runnable> cancelHandler =
                new java.util.concurrent.atomic.AtomicReference<>();
        ServerCallStreamObserver<Task> observer = cancellableObserver(cancelHandler);
        Mockito.when(observer.isCancelled()).thenReturn(true);
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");

        withVersion("1.1", () -> handler.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setCurrentGeneration(1).build(), observer));

        Mockito.verify(customHandler, Mockito.after(500).never()).onGetTask(Mockito.any(), Mockito.any());
        Mockito.verify(observer, Mockito.never()).onNext(Mockito.any());
        Mockito.verify(observer, Mockito.never()).onCompleted();
    }

    /**
     * P4-T09 (T08 review carry-over): the executor refuses the long-poll read. The call fails with the transport's own
     * internal error, the handler is never reached, and the disconnect watch is disarmed, so a later client cancel does
     * not call back into a read that never started.
     */
    @Test
    void anExecutorThatRejectsTheLongPollReadFailsTheCallAndDisarmsTheDisconnectWatch() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Runnable> cancelHandler =
                new java.util.concurrent.atomic.AtomicReference<>();
        ServerCallStreamObserver<Task> observer = cancellableObserver(cancelHandler);
        java.util.concurrent.atomic.AtomicReference<ServerCallContext> callContext =
                new java.util.concurrent.atomic.AtomicReference<>();
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        java.util.concurrent.Executor rejecting = command -> {
            throw new java.util.concurrent.RejectedExecutionException("saturated");
        };
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1", rejecting, callContext);

        withVersion("1.1", () -> handler.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setCurrentGeneration(1).build(), observer));

        ArgumentCaptor<Throwable> error = ArgumentCaptor.forClass(Throwable.class);
        Mockito.verify(observer).onError(error.capture());
        com.google.rpc.Status status = io.grpc.protobuf.StatusProto.fromThrowable(error.getValue());
        assertEquals(Status.Code.INTERNAL.value(), status.getCode(), status.toString());
        assertEquals("Internal error", status.getMessage(), "the rejection detail must not reach the client");
        Mockito.verify(observer, Mockito.never()).onNext(Mockito.any());
        Mockito.verify(observer, Mockito.never()).onCompleted();
        Mockito.verifyNoInteractions(customHandler);

        AtomicInteger callbackRuns = new AtomicInteger();
        callContext.get().setEventConsumerCancelCallback(callbackRuns::incrementAndGet);
        cancelHandler.get().run();
        assertEquals(0, callbackRuns.get(), "the watch is disarmed after the executor refused the read");
    }

    @Test
    void getTaskWithoutCurrentGenerationStaysOnTheCallerThread() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Thread> serviceThread =
                new java.util.concurrent.atomic.AtomicReference<>();
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        Mockito.when(customHandler.onGetTask(Mockito.any(), Mockito.any())).thenAnswer(invocation -> {
            serviceThread.set(Thread.currentThread());
            return MINIMAL_TASK;
        });
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
        StreamRecorder<Task> recorder = StreamRecorder.create();

        withVersion("1.1", () -> handler.getTask(GetTaskRequest.newBuilder().setId(MINIMAL_TASK.id()).build(), recorder));

        Assertions.assertSame(Thread.currentThread(), serviceThread.get());
        Assertions.assertNull(recorder.getError());
    }

    @Test
    void taskGenerationMismatchIsTypedErrorInfoForUnaryAndStreaming() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        Mockito.when(customHandler.onSendInput(Mockito.any(), Mockito.any()))
                .thenThrow(new org.a2aproject.sdk.spec.TaskGenerationMismatchError());
        Mockito.when(customHandler.onSendInputStream(Mockito.any(), Mockito.any()))
                .thenThrow(new org.a2aproject.sdk.spec.TaskGenerationMismatchError());
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
        SendMessageRequest request = SendMessageRequest.newBuilder().setMessage(GRPC_MESSAGE)
                .setConfiguration(org.a2aproject.sdk.grpc.SendMessageConfiguration.newBuilder()
                        .setIfGenerationMatch(3))
                .build();
        StreamRecorder<SendMessageResponse> unary = StreamRecorder.create();
        StreamRecorder<StreamResponse> streaming = StreamRecorder.create();

        withVersion("1.1", () -> handler.sendMessage(request, unary));
        withVersion("1.1", () -> handler.sendStreamingMessage(request, streaming));
        unary.awaitCompletion(5, TimeUnit.SECONDS);
        streaming.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcReason(unary, Status.Code.ABORTED, "TASK_GENERATION_MISMATCH");
        assertGrpcReason(streaming, Status.Code.ABORTED, "TASK_GENERATION_MISMATCH");
    }

    @Test
    void streamErrorTerminatesTheCallExactlyOnce() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        Mockito.when(customHandler.onSendInputStream(Mockito.any(), Mockito.any())).thenReturn(subscriber -> {
            subscriber.onSubscribe(new java.util.concurrent.Flow.Subscription() {
                @Override
                public void request(long n) {
                }

                @Override
                public void cancel() {
                }
            });
            subscriber.onError(new org.a2aproject.sdk.spec.TaskGenerationMismatchError());
        });
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
        java.util.concurrent.atomic.AtomicInteger errors = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger completions = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger values = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch errored = new java.util.concurrent.CountDownLatch(1);
        StreamObserver<StreamResponse> observer = new StreamObserver<>() {
            @Override
            public void onNext(StreamResponse value) {
                values.incrementAndGet();
            }

            @Override
            public void onError(Throwable t) {
                errors.incrementAndGet();
                errored.countDown();
            }

            @Override
            public void onCompleted() {
                completions.incrementAndGet();
            }
        };

        withVersion("1.1", () -> handler.sendStreamingMessage(SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE).build(), observer));
        assertTrue(errored.await(5, TimeUnit.SECONDS));
        Thread.sleep(200);

        assertEquals(1, errors.get());
        assertEquals(0, completions.get(), "an errored call must not also complete");
        assertEquals(0, values.get());
    }

    @Test
    void generationsAboveIntRangeAreForwardedUnchanged() throws Exception {
        long guard = 5_000_000_001L;
        RequestHandler customHandler = Mockito.mock(RequestHandler.class, Mockito.CALLS_REAL_METHODS);
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
        SendMessageRequest request = SendMessageRequest.newBuilder().setMessage(GRPC_MESSAGE)
                .setConfiguration(org.a2aproject.sdk.grpc.SendMessageConfiguration.newBuilder()
                        .setIfGenerationMatch(guard))
                .build();
        StreamRecorder<SendMessageResponse> recorder = StreamRecorder.create();

        withVersion("1.1", () -> handler.sendMessage(request, recorder));
        recorder.awaitCompletion(5, TimeUnit.SECONDS);

        ArgumentCaptor<SendInputParams> captor = ArgumentCaptor.forClass(SendInputParams.class);
        Mockito.verify(customHandler).onSendInput(captor.capture(), Mockito.any());
        assertEquals(guard, captor.getValue().configuration().ifGenerationMatch());
    }

    @Test
    void unspecifiedVersionStillRejectsTimelineOnQueries() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        AgentCard card = AgentCard.builder(CARD).supportedInterfaces(List.of(
                new AgentInterface("GRPC", "http://localhost:9999", null, "0.3"),
                new AgentInterface("GRPC", "http://localhost:9999", null, "1.0"),
                new AgentInterface("GRPC", "http://localhost:9999", null, "1.1"))).build();
        GrpcHandler handler = handlerWithVersion(card, customHandler, null);
        StreamRecorder<Task> get = StreamRecorder.create();
        StreamRecorder<ListTasksResponse> list = StreamRecorder.create();

        withVersion(null, () -> handler.getTask(GetTaskRequest.newBuilder()
                .setId(MINIMAL_TASK.id()).setTimelineLength(2).build(), get));
        withVersion(null, () -> handler.listTasks(ListTasksRequest.newBuilder().setTimelineLength(2).build(), list));
        get.awaitCompletion(5, TimeUnit.SECONDS);
        list.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcReason(get, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        assertGrpcReason(list, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        Mockito.verifyNoInteractions(customHandler);
    }

    @Test
    void selected11CursorReachesTheCoreIncludingZeroAndNegativeIsInvalidParams() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doNothing().when(customHandler).authorizeTaskAccess(Mockito.any(), Mockito.any(), Mockito.any());
        Mockito.doReturn(ZeroPublisher.fromItems(MINIMAL_TASK)).when(customHandler)
                .onObserveTask(Mockito.any(), Mockito.any());
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
        StreamRecorder<StreamResponse> three = StreamRecorder.create();
        StreamRecorder<StreamResponse> zero = StreamRecorder.create();
        StreamRecorder<StreamResponse> none = StreamRecorder.create();
        StreamRecorder<StreamResponse> negative = StreamRecorder.create();

        withVersion("1.1", () -> handler.subscribeToTask(
                SubscribeToTaskRequest.newBuilder().setId("task-1").setLastSeenGeneration(3).build(), three));
        withVersion("1.1", () -> handler.subscribeToTask(
                SubscribeToTaskRequest.newBuilder().setId("task-1").setLastSeenGeneration(0).build(), zero));
        withVersion("1.1", () -> handler.subscribeToTask(
                SubscribeToTaskRequest.newBuilder().setId("task-1").build(), none));
        withVersion("1.1", () -> handler.subscribeToTask(
                SubscribeToTaskRequest.newBuilder().setId("task-1").setLastSeenGeneration(-1).build(), negative));
        three.awaitCompletion(5, TimeUnit.SECONDS);
        zero.awaitCompletion(5, TimeUnit.SECONDS);
        none.awaitCompletion(5, TimeUnit.SECONDS);
        negative.awaitCompletion(5, TimeUnit.SECONDS);

        Assertions.assertNull(three.getError());
        Assertions.assertNull(zero.getError());
        Assertions.assertNull(none.getError());
        assertGrpcReason(negative, Status.Code.INVALID_ARGUMENT, "INVALID_PARAMS");
        ArgumentCaptor<org.a2aproject.sdk.spec.ObserveTaskParams> captor =
                ArgumentCaptor.forClass(org.a2aproject.sdk.spec.ObserveTaskParams.class);
        Mockito.verify(customHandler, Mockito.times(3)).onObserveTask(captor.capture(), Mockito.any());
        assertEquals(3L, captor.getAllValues().get(0).lastSeenGeneration());
        assertEquals(0L, captor.getAllValues().get(1).lastSeenGeneration());
        Assertions.assertNull(captor.getAllValues().get(2).lastSeenGeneration());
    }

    @Test
    void explicit10SubscriptionNegativeCursorIsUnsupportedBeforeInvalidParams() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        GrpcHandler handler = handlerWithVersion(CARD, customHandler, "1.0");
        StreamRecorder<StreamResponse> recorder = StreamRecorder.create();

        withVersion("1.0", () -> handler.subscribeToTask(
                SubscribeToTaskRequest.newBuilder().setId("task-1").setLastSeenGeneration(-1).build(), recorder));
        recorder.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcReason(recorder, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        Mockito.verifyNoInteractions(customHandler);
    }

    @Test
    void explicit10SubscriptionCursorIncludingZeroIsRejectedBeforeLegacyDispatch() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        GrpcHandler handler = handlerWithVersion(CARD, customHandler, "1.0");
        SubscribeToTaskRequest request = SubscribeToTaskRequest.newBuilder()
                .setId("task-1")
                .setLastSeenGeneration(0)
                .build();
        StreamRecorder<StreamResponse> recorder = StreamRecorder.create();

        io.grpc.Context grpcContext = io.grpc.Context.current()
                .withValue(org.a2aproject.sdk.transport.grpc.context.GrpcContextKeys.VERSION_HEADER_KEY, "1.0");
        io.grpc.Context previous = grpcContext.attach();
        try {
            handler.subscribeToTask(request, recorder);
        } finally {
            grpcContext.detach(previous);
        }
        recorder.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcReason(recorder, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        Mockito.verifyNoInteractions(customHandler);
    }

    @Test
    public void testOnGetTaskSuccess() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        GetTaskRequest request = GetTaskRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();

        StreamRecorder<Task> streamRecorder = StreamRecorder.create();
        handler.getTask(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        Assertions.assertNull(streamRecorder.getError());
        List<Task> result = streamRecorder.getValues();
        Assertions.assertNotNull(result);
        Assertions.assertEquals(1, result.size());
        Task task = result.get(0);
        assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), task.getId());
        assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.contextId(), task.getContextId());
        assertEquals(TaskState.TASK_STATE_SUBMITTED, task.getStatus().getState());
    }

    @Test
    public void legacyTaskOutputsAreProjectedAcrossGrpcBoundaries() throws Exception {
        org.a2aproject.sdk.spec.Task canonical = org.a2aproject.sdk.spec.Task.builder(MINIMAL_TASK)
                .generation(7)
                .timeline(List.of(new TimelineEntry(7,
                        new TimelineEntry.StatusValue(MINIMAL_TASK.status()))))
                .build();
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        Mockito.when(customHandler.onMessageSend(Mockito.any(), Mockito.any())).thenReturn(canonical);
        Mockito.when(customHandler.onGetTask(Mockito.any(), Mockito.any())).thenReturn(canonical);
        Mockito.when(customHandler.onCancelTask(Mockito.any(), Mockito.any())).thenReturn(canonical);
        Mockito.when(customHandler.onListTasks(Mockito.any(), Mockito.any()))
                .thenReturn(new org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult(List.of(canonical)));
        Mockito.when(customHandler.onSubscribeToTask(Mockito.any(), Mockito.any()))
                .thenReturn(ZeroPublisher.fromItems(canonical));
        GrpcHandler handler = handlerWithVersion(CARD, customHandler, "1.0");

        StreamRecorder<SendMessageResponse> send = StreamRecorder.create();
        handler.sendMessage(org.a2aproject.sdk.grpc.SendMessageRequest.newBuilder().setMessage(GRPC_MESSAGE).build(), send);
        send.awaitCompletion(5, TimeUnit.SECONDS);
        assertLegacyProtoTask(send.getValues().get(0).getTask());

        StreamRecorder<org.a2aproject.sdk.grpc.Task> get = StreamRecorder.create();
        handler.getTask(GetTaskRequest.newBuilder().setId(MINIMAL_TASK.id()).build(), get);
        get.awaitCompletion(5, TimeUnit.SECONDS);
        assertLegacyProtoTask(get.getValues().get(0));

        StreamRecorder<org.a2aproject.sdk.grpc.Task> cancel = StreamRecorder.create();
        handler.cancelTask(CancelTaskRequest.newBuilder().setId(MINIMAL_TASK.id()).build(), cancel);
        cancel.awaitCompletion(5, TimeUnit.SECONDS);
        assertLegacyProtoTask(cancel.getValues().get(0));

        StreamRecorder<ListTasksResponse> list = StreamRecorder.create();
        handler.listTasks(ListTasksRequest.getDefaultInstance(), list);
        list.awaitCompletion(5, TimeUnit.SECONDS);
        assertLegacyProtoTask(list.getValues().get(0).getTasks(0));

        StreamRecorder<StreamResponse> stream = StreamRecorder.create();
        handler.subscribeToTask(SubscribeToTaskRequest.newBuilder().setId(MINIMAL_TASK.id()).build(), stream);
        stream.awaitCompletion(5, TimeUnit.SECONDS);
        assertLegacyProtoTask(stream.getValues().get(0).getTask());
    }

    @Test
    void clientCancelHandlerCancelsTheUpstreamWhetherItRunsAfterOrBeforeTheSubscription() throws Exception {
        for (boolean cancelBeforeSubscribe : new boolean[] {false, true}) {
            RequestHandler customHandler = Mockito.mock(RequestHandler.class);
            CountDownLatch releaseSubscribe = new CountDownLatch(cancelBeforeSubscribe ? 1 : 0);
            CountDownLatch subscribed = new CountDownLatch(1);
            AtomicBoolean upstreamCancelled = new AtomicBoolean();
            Flow.Publisher<StreamingEventKind> publisher = subscriber -> {
                try {
                    releaseSubscribe.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                subscriber.onSubscribe(new Flow.Subscription() {
                    @Override
                    public void request(long n) {
                    }

                    @Override
                    public void cancel() {
                        upstreamCancelled.set(true);
                    }
                });
                subscribed.countDown();
            };
            Mockito.when(customHandler.onObserveTask(Mockito.any(), Mockito.any())).thenReturn(publisher);
            GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
            @SuppressWarnings("unchecked")
            ServerCallStreamObserver<StreamResponse> observer = Mockito.mock(ServerCallStreamObserver.class);

            withVersion("1.1", () -> handler.subscribeToTask(
                    SubscribeToTaskRequest.newBuilder().setId(MINIMAL_TASK.id()).build(), observer));

            ArgumentCaptor<Runnable> cancelHandler = ArgumentCaptor.forClass(Runnable.class);
            Mockito.verify(observer).setOnCancelHandler(cancelHandler.capture());
            if (!cancelBeforeSubscribe) {
                assertTrue(subscribed.await(5, TimeUnit.SECONDS));
            }
            cancelHandler.getValue().run();
            releaseSubscribe.countDown();
            assertTrue(subscribed.await(5, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!upstreamCancelled.get() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(upstreamCancelled.get(), "a client cancel reaches the upstream, cancelBeforeSubscribe="
                    + cancelBeforeSubscribe);
        }
    }

    @Test
    void aClientCancelThatArrivedBeforeTheCancelHandlerWasRegisteredStillCancelsTheUpstream() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        CountDownLatch subscribed = new CountDownLatch(1);
        AtomicBoolean upstreamCancelled = new AtomicBoolean();
        Flow.Publisher<StreamingEventKind> publisher = subscriber -> {
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long n) {
                }

                @Override
                public void cancel() {
                    upstreamCancelled.set(true);
                }
            });
            subscribed.countDown();
        };
        Mockito.when(customHandler.onObserveTask(Mockito.any(), Mockito.any())).thenReturn(publisher);
        GrpcHandler handler = handlerWithVersion(selected11Card(), customHandler, "1.1");
        @SuppressWarnings("unchecked")
        ServerCallStreamObserver<StreamResponse> observer = Mockito.mock(ServerCallStreamObserver.class);
        // The call was cancelled while the service method was still running: gRPC does not replay that to a handler
        // registered afterwards, so only isCancelled() reveals it.
        Mockito.when(observer.isCancelled()).thenReturn(true);

        withVersion("1.1", () -> handler.subscribeToTask(
                SubscribeToTaskRequest.newBuilder().setId(MINIMAL_TASK.id()).build(), observer));

        assertTrue(subscribed.await(5, TimeUnit.SECONDS));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!upstreamCancelled.get() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(upstreamCancelled.get(), "an already-cancelled call must cancel the upstream without any handler run");
    }

    private static void assertLegacyProtoTask(org.a2aproject.sdk.grpc.Task task) {
        assertEquals(0, task.getGeneration());
        assertEquals(0, task.getTimelineCount());
    }

    @Test
    public void resolverPolicyIsInitializedOnceAcrossRequests() throws Exception {
        AtomicInteger resolverCreations = new AtomicInteger();
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor) {
            @Override
            protected org.a2aproject.sdk.server.AgentCardResolver createAgentCardResolver() {
                resolverCreations.incrementAndGet();
                return super.createAgentCardResolver();
            }
        };
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        GetTaskRequest request = GetTaskRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();

        StreamRecorder<Task> first = StreamRecorder.create();
        StreamRecorder<Task> second = StreamRecorder.create();
        handler.getTask(request, first);
        handler.getTask(request, second);
        first.awaitCompletion(5, TimeUnit.SECONDS);
        second.awaitCompletion(5, TimeUnit.SECONDS);

        assertEquals(1, resolverCreations.get());
    }

    @Test
    public void testOnGetTaskNotFound() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        GetTaskRequest request = GetTaskRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();

        StreamRecorder<Task> streamRecorder = StreamRecorder.create();
        handler.getTask(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcError(streamRecorder, Status.Code.NOT_FOUND);
    }

    @Test
    public void testOnCancelTaskSuccess() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);

        agentExecutorCancel = (context, agentEmitter) -> {
            // We need to cancel the task or the EventConsumer never finds a 'final' event.
            // Looking at the Python implementation, they typically use AgentExecutors that
            // don't support cancellation. So my theory is the Agent updates the task to the CANCEL status
            org.a2aproject.sdk.spec.Task task = context.getTask();
            agentEmitter.cancel();
        };

        CancelTaskRequest request = CancelTaskRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<Task> streamRecorder = StreamRecorder.create();
        handler.cancelTask(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        Assertions.assertNull(streamRecorder.getError());
        List<Task> result = streamRecorder.getValues();
        Assertions.assertNotNull(result);
        Assertions.assertEquals(1, result.size());
        Task task = result.get(0);
        assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), task.getId());
        assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.contextId(), task.getContextId());
        assertEquals(TaskState.TASK_STATE_CANCELED, task.getStatus().getState());
    }

    @Test
    public void testOnCancelTaskNotSupported() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);

        agentExecutorCancel = (context, agentEmitter) -> {
            throw new UnsupportedOperationError();
        };

        CancelTaskRequest request = CancelTaskRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<Task> streamRecorder = StreamRecorder.create();
        handler.cancelTask(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testOnCancelTaskNotFound() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        CancelTaskRequest request = CancelTaskRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<Task> streamRecorder = StreamRecorder.create();
        handler.cancelTask(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcError(streamRecorder, Status.Code.NOT_FOUND);
    }

    @Test
    public void testOnMessageNewMessageSuccess() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.sendMessage(context.getMessage());
        };

        StreamRecorder<SendMessageResponse> streamRecorder = sendMessageRequest(handler);
        Assertions.assertNull(streamRecorder.getError());
        List<SendMessageResponse> result = streamRecorder.getValues();
        Assertions.assertNotNull(result);
        Assertions.assertEquals(1, result.size());
        SendMessageResponse response = result.get(0);
        assertEquals(GRPC_MESSAGE, response.getMessage());
    }

    @Test
    public void testOnMessageNewMessageWithExistingTaskSuccess() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.sendMessage(context.getMessage());
        };
        StreamRecorder<SendMessageResponse> streamRecorder = sendMessageRequest(handler);
        Assertions.assertNull(streamRecorder.getError());
        List<SendMessageResponse> result = streamRecorder.getValues();
        Assertions.assertNotNull(result);
        Assertions.assertEquals(1, result.size());
        SendMessageResponse response = result.get(0);
        assertEquals(GRPC_MESSAGE, response.getMessage());
    }

    @Test
    public void testOnMessageError() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.fail(new UnsupportedOperationError());
        };
        StreamRecorder<SendMessageResponse> streamRecorder = sendMessageRequest(handler);
        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testSetPushNotificationConfigSuccess() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        StreamRecorder<TaskPushNotificationConfig> streamRecorder = createTaskPushNotificationConfigRequest(handler,
                AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), "config456");

        Assertions.assertNull(streamRecorder.getError());
        List<TaskPushNotificationConfig> result = streamRecorder.getValues();
        Assertions.assertNotNull(result);
        Assertions.assertEquals(1, result.size());
        TaskPushNotificationConfig response = result.get(0);
        assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), response.getTaskId());
        assertEquals("config456", response.getId());
        assertEquals("http://example.com", response.getUrl());
        assertEquals(AuthenticationInfo.getDefaultInstance(), response.getAuthentication());
        Assertions.assertTrue(response.getToken().isEmpty());
    }

    @Test
    public void testGetPushNotificationConfigSuccess() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.emitEvent(context.getTask() != null ? context.getTask() : context.getMessage());
        };

        // first set the task push notification config
        StreamRecorder<TaskPushNotificationConfig> streamRecorder = createTaskPushNotificationConfigRequest(handler,
                AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), "config456");
        Assertions.assertNull(streamRecorder.getError());

        // then get the task push notification config
        streamRecorder = getTaskPushNotificationConfigRequest(handler, AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), "config456");
        Assertions.assertNull(streamRecorder.getError());
        List<TaskPushNotificationConfig> result = streamRecorder.getValues();
        Assertions.assertNotNull(result);
        Assertions.assertEquals(1, result.size());
        TaskPushNotificationConfig response = result.get(0);
        assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), response.getTaskId());
        assertEquals("config456", response.getId());
        assertEquals("http://example.com", response.getUrl());
        assertEquals(AuthenticationInfo.getDefaultInstance(), response.getAuthentication());
        Assertions.assertTrue(response.getToken().isEmpty());
    }

    @Test
    public void testPushNotificationsNotSupportedError() throws Exception {
        AgentCard card = AbstractA2ARequestHandlerTest.createAgentCard(true, false);
        GrpcHandler handler = new TestGrpcHandler(card, requestHandler, internalExecutor);
        StreamRecorder<TaskPushNotificationConfig> streamRecorder = createTaskPushNotificationConfigRequest(handler,
                AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), AbstractA2ARequestHandlerTest.MINIMAL_TASK.id());
        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testOnGetPushNotificationNoPushNotifierConfig() throws Exception {
        // Create request handler without a push notifier
        DefaultRequestHandler requestHandler = DefaultRequestHandler.builder()
                .agentExecutor(executor).taskStore(taskStore).queueManager(queueManager)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor).eventConsumerExecutor(internalExecutor)
                .authorizationRequired(false)
                .build();
        AgentCard card = AbstractA2ARequestHandlerTest.createAgentCard(false, true);
        GrpcHandler handler = new TestGrpcHandler(card, requestHandler, internalExecutor);
        StreamRecorder<TaskPushNotificationConfig> streamRecorder = getTaskPushNotificationConfigRequest(handler,
                AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), AbstractA2ARequestHandlerTest.MINIMAL_TASK.id());
        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testOnSetPushNotificationNoPushNotifierConfig() throws Exception {
        // Create request handler without a push notifier
        DefaultRequestHandler requestHandler = DefaultRequestHandler.builder()
                .agentExecutor(executor).taskStore(taskStore).queueManager(queueManager)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor).eventConsumerExecutor(internalExecutor)
                .authorizationRequired(false)
                .build();
        AgentCard card = AbstractA2ARequestHandlerTest.createAgentCard(false, true);
        GrpcHandler handler = new TestGrpcHandler(card, requestHandler, internalExecutor);
        StreamRecorder<TaskPushNotificationConfig> streamRecorder = createTaskPushNotificationConfigRequest(handler,
                AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), AbstractA2ARequestHandlerTest.MINIMAL_TASK.id());
        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testOnMessageStreamNewMessageSuccess() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.sendMessage(context.getMessage());
        };

        StreamRecorder<StreamResponse> streamRecorder = sendStreamingMessageRequest(handler);
        Assertions.assertNull(streamRecorder.getError());
        List<StreamResponse> result = streamRecorder.getValues();
        Assertions.assertNotNull(result);
        Assertions.assertEquals(1, result.size());
        StreamResponse response = result.get(0);
        Assertions.assertTrue(response.hasMessage());
        Message message = response.getMessage();
        Assertions.assertEquals(GRPC_MESSAGE, message);
    }

    @Test
    public void testOnMessageStreamNewMessageExistingTaskSuccess() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.emitEvent(context.getTask() != null ? context.getTask() : context.getMessage());
        };

        org.a2aproject.sdk.spec.Task task = org.a2aproject.sdk.spec.Task.builder(AbstractA2ARequestHandlerTest.MINIMAL_TASK)
                .history(new ArrayList<>())
                .build();
        taskStore.save(task, false);

        List<StreamResponse> results = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        final CountDownLatch latch = new CountDownLatch(1);
        httpClient.latch = latch;
        StreamObserver<StreamResponse> streamObserver = new StreamObserver<>() {
            @Override
            public void onNext(StreamResponse streamResponse) {
                results.add(streamResponse);
                latch.countDown();
            }

            @Override
            public void onError(Throwable throwable) {
                errors.add(throwable);
            }

            @Override
            public void onCompleted() {
            }
        };
        sendStreamingMessageRequest(handler, streamObserver);
        Assertions.assertTrue(latch.await(1, TimeUnit.SECONDS));
        Assertions.assertTrue(errors.isEmpty());
        Assertions.assertEquals(1, results.size());
        StreamResponse response = results.get(0);
        Assertions.assertTrue(response.hasTask());
        Task taskResponse = response.getTask();

        Task expected = Task.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .setContextId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.contextId())
                .addAllHistory(List.of(GRPC_MESSAGE))
                .setStatus(TaskStatus.newBuilder().setStateValue(TaskState.TASK_STATE_SUBMITTED_VALUE))
                .build();
        assertEquals(expected.getId(), taskResponse.getId());
        assertEquals(expected.getContextId(), taskResponse.getContextId());
        assertEquals(expected.getStatus().getState(), taskResponse.getStatus().getState());
        assertEquals(expected.getHistoryList(), taskResponse.getHistoryList());
    }

    @Test
    public void testOnMessageStreamNewMessageExistingTaskSuccessMocks() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);

        org.a2aproject.sdk.spec.Task task = org.a2aproject.sdk.spec.Task.builder(AbstractA2ARequestHandlerTest.MINIMAL_TASK)
                .history(new ArrayList<>())
                .build();
        taskStore.save(task, false);

        // This is used to send events from a mock
        List<Event> events = List.of(
                TaskArtifactUpdateEvent.builder()
                        .taskId(task.id())
                        .contextId(task.contextId())
                        .artifact(Artifact.builder()
                                .artifactId("11")
                                .parts(new TextPart("text"))
                                .build())
                        .build(),
                TaskStatusUpdateEvent.builder()
                        .taskId(task.id())
                        .contextId(task.contextId())
                        .status(new org.a2aproject.sdk.spec.TaskStatus(org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING))
                        .build());

        StreamRecorder<StreamResponse> streamRecorder;
        try (MockedConstruction<EventConsumer> mocked = Mockito.mockConstruction(
                EventConsumer.class,
                (mock, context) -> {
                    Mockito.doReturn(ZeroPublisher.fromIterable(events.stream().map(AbstractA2ARequestHandlerTest::wrapEvent).toList())).when(mock).consumeAll();
                })) {
            streamRecorder = sendStreamingMessageRequest(handler);
        }
        Assertions.assertNull(streamRecorder.getError());
        List<StreamResponse> result = streamRecorder.getValues();
        // Per A2A spec 3.1.2 the stream begins with the Task (as this request updated it), then the events
        Assertions.assertEquals(3, result.size());
        StreamResponse initial = result.get(0);
        Assertions.assertTrue(initial.hasTask(), "The stream must begin with the Task");
        assertEquals(task.id(), initial.getTask().getId());
        assertEquals(task.contextId(), initial.getTask().getContextId());
        assertEquals(0, initial.getTask().getArtifactsCount());
        StreamResponse first = result.get(1);
        Assertions.assertTrue(first.hasArtifactUpdate());
        org.a2aproject.sdk.grpc.TaskArtifactUpdateEvent taskArtifactUpdateEvent = first.getArtifactUpdate();
        assertEquals(task.id(), taskArtifactUpdateEvent.getTaskId());
        assertEquals(task.contextId(), taskArtifactUpdateEvent.getContextId());
        assertEquals("11", taskArtifactUpdateEvent.getArtifact().getArtifactId());
        assertEquals("text", taskArtifactUpdateEvent.getArtifact().getParts(0).getText());
        StreamResponse second = result.get(2);
        Assertions.assertTrue(second.hasStatusUpdate());
        org.a2aproject.sdk.grpc.TaskStatusUpdateEvent taskStatusUpdateEvent = second.getStatusUpdate();
        assertEquals(task.id(), taskStatusUpdateEvent.getTaskId());
        assertEquals(task.contextId(), taskStatusUpdateEvent.getContextId());
        assertEquals(TaskState.TASK_STATE_WORKING, taskStatusUpdateEvent.getStatus().getState());
    }

    @Test
    public void testOnMessageStreamNewMessageSendPushNotificationSuccess() throws Exception {
        // Use synchronous executor for push notifications to ensure deterministic ordering
        // Without this, async push notifications can execute out of order, causing test flakiness
        mainEventBusProcessor.setPushNotificationExecutor(Runnable::run);

        try {
            GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
            List<Event> events = List.of(
                    AbstractA2ARequestHandlerTest.MINIMAL_TASK,
                    TaskArtifactUpdateEvent.builder()
                            .taskId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                            .contextId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.contextId())
                            .artifact(Artifact.builder()
                                    .artifactId("11")
                                    .parts(new TextPart("text"))
                                    .build())
                            .build(),
                    TaskStatusUpdateEvent.builder()
                            .taskId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                            .contextId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.contextId())
                            .status(new org.a2aproject.sdk.spec.TaskStatus(org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED))
                            .build());

            agentExecutorExecute = (context, agentEmitter) -> {
                // Hardcode the events to send here
                for (Event event : events) {
                    agentEmitter.emitEvent(event);
                }
            };

            StreamRecorder<TaskPushNotificationConfig> pushStreamRecorder = createTaskPushNotificationConfigRequest(
                    handler, AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), AbstractA2ARequestHandlerTest.MINIMAL_TASK.id());
            Assertions.assertNull(pushStreamRecorder.getError());

            List<StreamResponse> results = new ArrayList<>();
            List<Throwable> errors = new ArrayList<>();
            final CountDownLatch latch = new CountDownLatch(6);
            httpClient.latch = latch;
            StreamObserver<StreamResponse> streamObserver = new StreamObserver<>() {
                @Override
                public void onNext(StreamResponse streamResponse) {
                    results.add(streamResponse);
                    latch.countDown();
                }

                @Override
                public void onError(Throwable throwable) {
                    errors.add(throwable);
                }

                @Override
                public void onCompleted() {
                }
            };
            sendStreamingMessageRequest(handler, streamObserver);
            Assertions.assertTrue(latch.await(5, TimeUnit.SECONDS));
            Assertions.assertTrue(errors.isEmpty());
            Assertions.assertEquals(3, results.size());
            Assertions.assertEquals(3, httpClient.events.size());

            // Event 0: Task event
            Assertions.assertTrue(httpClient.events.get(0) instanceof org.a2aproject.sdk.spec.Task, "First event should be Task");
            org.a2aproject.sdk.spec.Task task1 = (org.a2aproject.sdk.spec.Task) httpClient.events.get(0);
            Assertions.assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), task1.id());
            Assertions.assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.contextId(), task1.contextId());
            Assertions.assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.status().state(), task1.status().state());
            Assertions.assertEquals(0, task1.artifacts() == null ? 0 : task1.artifacts().size());

            // Event 1: TaskArtifactUpdateEvent
            Assertions.assertTrue(httpClient.events.get(1) instanceof TaskArtifactUpdateEvent, "Second event should be TaskArtifactUpdateEvent");
            TaskArtifactUpdateEvent artifactUpdate = (TaskArtifactUpdateEvent) httpClient.events.get(1);
            Assertions.assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), artifactUpdate.taskId());
            Assertions.assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.contextId(), artifactUpdate.contextId());
            Assertions.assertEquals(1, artifactUpdate.artifact().parts().size());
            Assertions.assertEquals("text", ((TextPart) artifactUpdate.artifact().parts().get(0)).text());

            // Event 2: TaskStatusUpdateEvent
            Assertions.assertTrue(httpClient.events.get(2) instanceof TaskStatusUpdateEvent, "Third event should be TaskStatusUpdateEvent");
            TaskStatusUpdateEvent statusUpdate = (TaskStatusUpdateEvent) httpClient.events.get(2);
            Assertions.assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), statusUpdate.taskId());
            Assertions.assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.contextId(), statusUpdate.contextId());
            Assertions.assertEquals(org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED, statusUpdate.status().state());
        } finally {
            mainEventBusProcessor.setPushNotificationExecutor(null);
        }
    }

    @Test
    public void testOnSubscribeNoExistingTaskError() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        SubscribeToTaskRequest request = SubscribeToTaskRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<StreamResponse> streamRecorder = StreamRecorder.create();
        handler.subscribeToTask(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);
        assertGrpcError(streamRecorder, Status.Code.NOT_FOUND);
    }

    @Test
    public void testOnSubscribeExistingTaskSuccess() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        queueManager.createOrTap(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id());

        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.sendMessage(context.getMessage());
        };

        StreamRecorder<StreamResponse> streamRecorder = StreamRecorder.create();
        SubscribeToTaskRequest request = SubscribeToTaskRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        handler.subscribeToTask(request, streamRecorder);

        // We need to send some events in order for those to end up in the queue
        SendMessageRequest sendMessageRequest = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        StreamRecorder<StreamResponse> messageRecorder = StreamRecorder.create();
        handler.sendStreamingMessage(sendMessageRequest, messageRecorder);
        messageRecorder.awaitCompletion(5, TimeUnit.SECONDS);
        Assertions.assertNull(messageRecorder.getError());

        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);
        List<StreamResponse> result = streamRecorder.getValues();
        Assertions.assertNotNull(result);
        // Per A2A Protocol Spec 3.1.6, subscribe sends current Task as first event,
        // followed by the Message from the agent executor
        Assertions.assertEquals(2, result.size());

        // ENFORCE that first event is Task
        Assertions.assertTrue(result.get(0).hasTask(),
                "First event on subscribe MUST be Task (current state)");

        // Second event should be Message from agent executor
        StreamResponse response = result.get(1);
        Assertions.assertTrue(response.hasMessage(),
                "Expected Message after initial Task");
        assertEquals(GRPC_MESSAGE, response.getMessage());
        Assertions.assertNull(streamRecorder.getError());
    }

    @Test
    public void testOnSubscribeExistingTaskSuccessMocks() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        queueManager.createOrTap(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id());

        List<Event> events = List.of(
                TaskArtifactUpdateEvent.builder()
                        .taskId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                        .contextId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.contextId())
                        .artifact(Artifact.builder()
                                .artifactId("11")
                                .parts(new TextPart("text"))
                                .build())
                        .build(),
                TaskStatusUpdateEvent.builder()
                        .taskId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                        .contextId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.contextId())
                        .status(new org.a2aproject.sdk.spec.TaskStatus(org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING))
                        .build());

        StreamRecorder<StreamResponse> streamRecorder = StreamRecorder.create();
        SubscribeToTaskRequest request = SubscribeToTaskRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        try (MockedConstruction<EventConsumer> mocked = Mockito.mockConstruction(
                EventConsumer.class,
                (mock, context) -> {
                    Mockito.doReturn(ZeroPublisher.fromIterable(events.stream().map(AbstractA2ARequestHandlerTest::wrapEvent).toList())).when(mock).consumeAll();
                })) {
            handler.subscribeToTask(request, streamRecorder);
            streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);
        }
        List<StreamResponse> result = streamRecorder.getValues();
        // Per A2A Protocol Spec 3.1.6: First event must be initial Task snapshot
        // insertingProcessor prepends MINIMAL_TASK, then mock events follow
        Assertions.assertEquals(3, result.size());
        StreamResponse first = result.get(0);
        Assertions.assertTrue(first.hasTask(), "First event must be initial Task snapshot");
        assertEquals(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), first.getTask().getId());
        StreamResponse second = result.get(1);
        Assertions.assertTrue(second.hasArtifactUpdate());
        org.a2aproject.sdk.grpc.TaskArtifactUpdateEvent event = second.getArtifactUpdate();
        assertEquals("11", event.getArtifact().getArtifactId());
        assertEquals("text", (event.getArtifact().getParts(0)).getText());
        StreamResponse third = result.get(2);
        Assertions.assertTrue(third.hasStatusUpdate());
        assertEquals(TaskState.TASK_STATE_WORKING, third.getStatusUpdate().getStatus().getState());
    }

    @Test
    public void testStreamingNotSupportedError() throws Exception {
        AgentCard card = AbstractA2ARequestHandlerTest.createAgentCard(false, true);
        GrpcHandler handler = new TestGrpcHandler(card, requestHandler, internalExecutor);
        StreamRecorder<StreamResponse> streamRecorder = sendStreamingMessageRequest(handler);
        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testStreamingNotSupportedErrorOnSubscribeToTask() throws Exception {
        // This test does not exist in the Python implementation
        AgentCard card = AbstractA2ARequestHandlerTest.createAgentCard(false, true);
        GrpcHandler handler = new TestGrpcHandler(card, requestHandler, internalExecutor);
        SubscribeToTaskRequest request = SubscribeToTaskRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<StreamResponse> streamRecorder = StreamRecorder.create();
        handler.subscribeToTask(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);
        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testOnMessageStreamInternalError() throws Exception {
        DefaultRequestHandler mocked = Mockito.mock(DefaultRequestHandler.class);
        Mockito.doThrow(new InternalError("Internal Error")).when(mocked).onMessageSendStream(Mockito.any(MessageSendParams.class), Mockito.any(ServerCallContext.class));
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, mocked, internalExecutor);
        StreamRecorder<StreamResponse> streamRecorder = sendStreamingMessageRequest(handler);
        assertGrpcError(streamRecorder, Status.Code.INTERNAL);
    }

    @Test
    public void testOnMessageInternalErrorIsSanitized() throws Exception {
        // A non-A2AError exception must not leak its message to the client
        DefaultRequestHandler mocked = Mockito.mock(DefaultRequestHandler.class);
        Mockito.doThrow(new RuntimeException("sensitive detail: /var/lib/secret/config.db"))
                .when(mocked).onMessageSend(Mockito.any(MessageSendParams.class), Mockito.any(ServerCallContext.class));
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, mocked, internalExecutor);

        org.a2aproject.sdk.grpc.SendMessageRequest request = org.a2aproject.sdk.grpc.SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        StreamRecorder<org.a2aproject.sdk.grpc.SendMessageResponse> responseObserver = StreamRecorder.create();
        handler.sendMessage(request, responseObserver);
        responseObserver.awaitCompletion(5, TimeUnit.SECONDS);

        Assertions.assertNotNull(responseObserver.getError());
        Assertions.assertInstanceOf(StatusRuntimeException.class, responseObserver.getError());
        StatusRuntimeException sre = (StatusRuntimeException) responseObserver.getError();
        Assertions.assertEquals(Status.Code.INTERNAL, sre.getStatus().getCode());
        Assertions.assertEquals("Internal error", sre.getStatus().getDescription());
        Assertions.assertFalse(sre.getStatus().getDescription().contains("sensitive"),
                "Internal exception message must not be leaked to the client");
    }

    @Test
    public void testListPushNotificationConfig() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.emitEvent(context.getTask() != null ? context.getTask() : context.getMessage());
        };

        StreamRecorder<TaskPushNotificationConfig> pushRecorder = createTaskPushNotificationConfigRequest(handler, 
                AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(), AbstractA2ARequestHandlerTest.MINIMAL_TASK.id());
        Assertions.assertNull(pushRecorder.getError());

        ListTaskPushNotificationConfigsRequest request = ListTaskPushNotificationConfigsRequest.newBuilder()
                .setTaskId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<ListTaskPushNotificationConfigsResponse> streamRecorder = StreamRecorder.create();
        handler.listTaskPushNotificationConfigs(request, streamRecorder);
        Assertions.assertNull(streamRecorder.getError());
        List<ListTaskPushNotificationConfigsResponse> result = streamRecorder.getValues();
        Assertions.assertEquals(1, result.size());
        List<TaskPushNotificationConfig> configList = result.get(0).getConfigsList();
        Assertions.assertEquals(1, configList.size());
        Assertions.assertEquals(pushRecorder.getValues().get(0), configList.get(0));
    }

    @Test
    public void testListPushNotificationConfigNotSupported() throws Exception {
        AgentCard card = AbstractA2ARequestHandlerTest.createAgentCard(true, false);
        GrpcHandler handler = new TestGrpcHandler(card, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.emitEvent(context.getTask() != null ? context.getTask() : context.getMessage());
        };

        ListTaskPushNotificationConfigsRequest request = ListTaskPushNotificationConfigsRequest.newBuilder()
                .setTaskId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<ListTaskPushNotificationConfigsResponse> streamRecorder = StreamRecorder.create();
        handler.listTaskPushNotificationConfigs(request, streamRecorder);
        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testListPushNotificationConfigNoPushConfigStore() {
        DefaultRequestHandler requestHandler = DefaultRequestHandler.builder()
                .agentExecutor(executor).taskStore(taskStore).queueManager(queueManager)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor).eventConsumerExecutor(internalExecutor)
                .authorizationRequired(false)
                .build();
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.emitEvent(context.getTask() != null ? context.getTask() : context.getMessage());
        };

        ListTaskPushNotificationConfigsRequest request = ListTaskPushNotificationConfigsRequest.newBuilder()
                .setTaskId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<ListTaskPushNotificationConfigsResponse> streamRecorder = StreamRecorder.create();
        handler.listTaskPushNotificationConfigs(request, streamRecorder);
        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testListPushNotificationConfigTaskNotFound() {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.emitEvent(context.getTask() != null ? context.getTask() : context.getMessage());
        };

        ListTaskPushNotificationConfigsRequest request = ListTaskPushNotificationConfigsRequest.newBuilder()
                .setTaskId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<ListTaskPushNotificationConfigsResponse> streamRecorder = StreamRecorder.create();
        handler.listTaskPushNotificationConfigs(request, streamRecorder);
        assertGrpcError(streamRecorder, Status.Code.NOT_FOUND);
    }

    @Test
    public void testDeletePushNotificationConfig() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.emitEvent(context.getTask() != null ? context.getTask() : context.getMessage());
        };
        StreamRecorder<TaskPushNotificationConfig> pushRecorder = createTaskPushNotificationConfigRequest(handler, AbstractA2ARequestHandlerTest.MINIMAL_TASK.id(),
                AbstractA2ARequestHandlerTest.MINIMAL_TASK.id());
        Assertions.assertNull(pushRecorder.getError());

        DeleteTaskPushNotificationConfigRequest request = DeleteTaskPushNotificationConfigRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .setTaskId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<Empty> streamRecorder = StreamRecorder.create();
        handler.deleteTaskPushNotificationConfig(request, streamRecorder);
        Assertions.assertNull(streamRecorder.getError());
        Assertions.assertEquals(1, streamRecorder.getValues().size());
        assertEquals(Empty.getDefaultInstance(), streamRecorder.getValues().get(0));
    }

    @Test
    public void testDeletePushNotificationConfigNotSupported() throws Exception {
        AgentCard card = AbstractA2ARequestHandlerTest.createAgentCard(true, false);
        GrpcHandler handler = new TestGrpcHandler(card, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.emitEvent(context.getTask() != null ? context.getTask() : context.getMessage());
        };
        DeleteTaskPushNotificationConfigRequest request = DeleteTaskPushNotificationConfigRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .setTaskId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<Empty> streamRecorder = StreamRecorder.create();
        handler.deleteTaskPushNotificationConfig(request, streamRecorder);
        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testDeletePushNotificationConfigNoPushConfigStore() {
        DefaultRequestHandler requestHandler = DefaultRequestHandler.builder()
                .agentExecutor(executor).taskStore(taskStore).queueManager(queueManager)
                .mainEventBusProcessor(mainEventBusProcessor)
                .executor(internalExecutor).eventConsumerExecutor(internalExecutor)
                .authorizationRequired(false)
                .build();
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        DeleteTaskPushNotificationConfigRequest request = DeleteTaskPushNotificationConfigRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .setTaskId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<Empty> streamRecorder = StreamRecorder.create();
        handler.deleteTaskPushNotificationConfig(request, streamRecorder);
        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testExtendedAgentCardWithRouterKnownTenant() throws Exception {
        AgentCard cardWithExtCapability = AgentCard.builder(AbstractA2ARequestHandlerTest.CARD)
                .capabilities(AgentCapabilities.builder().extendedAgentCard(true).build()).build();
        AgentCard tenantCard = AgentCard.builder(cardWithExtCapability).name("acme-card").build();
        AgentCardRouter router = tenant -> "acme".equals(tenant) ? tenantCard : cardWithExtCapability;

        GrpcHandler handler = new TestGrpcHandler(cardWithExtCapability, requestHandler, internalExecutor) {
            @Override
            protected AgentCardRouter getAgentCardRouter() {
                return router;
            }
        };

        org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest request =
                org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest.newBuilder().setTenant("acme").build();
        StreamRecorder<org.a2aproject.sdk.grpc.AgentCard> recorder = StreamRecorder.create();
        handler.getExtendedAgentCard(request, recorder);

        Assertions.assertNull(recorder.getError());
        assertEquals(1, recorder.getValues().size());
        assertEquals("acme-card", recorder.getValues().get(0).getName());
    }

    @Test
    public void testExtendedAgentCardWithRouterReturnsNull() throws Exception {
        AgentCard cardWithExtCapability = AgentCard.builder(AbstractA2ARequestHandlerTest.CARD)
                .capabilities(AgentCapabilities.builder().extendedAgentCard(true).build()).build();
        AgentCardRouter router = new AgentCardRouter() {
            @Override
            public AgentCard resolveExtendedCard(String tenant) {
                return null;
            }

            @Override
            public AgentCard resolvePublicCard(String tenant) {
                return cardWithExtCapability;
            }
        };

        GrpcHandler handler = new TestGrpcHandler(cardWithExtCapability, requestHandler, internalExecutor) {
            @Override
            protected AgentCardRouter getAgentCardRouter() {
                return router;
            }
        };

        org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest request =
                org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest.newBuilder().setTenant("acme").build();
        StreamRecorder<org.a2aproject.sdk.grpc.AgentCard> recorder = StreamRecorder.create();
        handler.getExtendedAgentCard(request, recorder);

        assertGrpcError(recorder, Status.Code.FAILED_PRECONDITION);
    }

    @Test
    public void testSendMessageReturnsNotFoundForUnknownTenant() throws Exception {
        AgentCardRouter router = new AgentCardRouter() {
            @Override
            public AgentCard resolveExtendedCard(String tenant) {
                return null;
            }

            @Override
            public AgentCard resolvePublicCard(String tenant) {
                return "known".equals(tenant) ? AbstractA2ARequestHandlerTest.CARD : null;
            }
        };

        GrpcHandler handler = new TestGrpcHandler(null, requestHandler, internalExecutor) {
            @Override
            protected @org.jspecify.annotations.Nullable AgentCard getAgentCard() {
                return null;
            }

            @Override
            protected AgentCard getExtendedAgentCard() {
                return null;
            }

            @Override
            protected AgentCardRouter getAgentCardRouter() {
                return router;
            }
        };

        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .setTenant("unknown-tenant")
                .build();
        StreamRecorder<SendMessageResponse> recorder = StreamRecorder.create();
        handler.sendMessage(request, recorder);

        Assertions.assertNotNull(recorder.getError());
        Assertions.assertInstanceOf(StatusRuntimeException.class, recorder.getError());
        StatusRuntimeException sre = (StatusRuntimeException) recorder.getError();
        Assertions.assertEquals(Status.Code.NOT_FOUND, sre.getStatus().getCode());
    }

    @Test
    public void testExtendedAgentCardWithoutRouter() throws Exception {
        AgentCard cardWithExtCapability = AgentCard.builder(AbstractA2ARequestHandlerTest.CARD)
                .capabilities(AgentCapabilities.builder().extendedAgentCard(true).build()).build();

        GrpcHandler handler = new TestGrpcHandler(cardWithExtCapability, requestHandler, internalExecutor);

        org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest request =
                org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest.newBuilder().build();
        StreamRecorder<org.a2aproject.sdk.grpc.AgentCard> recorder = StreamRecorder.create();
        handler.getExtendedAgentCard(request, recorder);

        Assertions.assertNull(recorder.getError());
        assertEquals(1, recorder.getValues().size());
    }

    @Test
    public void testStreamingDoesNotBlockMainThread() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(AbstractA2ARequestHandlerTest.CARD, requestHandler, internalExecutor);
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);

        // Track if the main thread gets blocked during streaming
        AtomicBoolean eventReceived = new AtomicBoolean(false);
        CountDownLatch streamStarted = new CountDownLatch(1);
        GrpcHandler.setStreamingSubscribedRunnable(streamStarted::countDown);
        CountDownLatch eventProcessed = new CountDownLatch(1);
        agentExecutorExecute = (context, agentEmitter) -> {
            // Wait a bit to ensure the main thread continues
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            agentEmitter.sendMessage(context.getMessage());
        };

        // Start streaming with a custom StreamObserver
        List<StreamResponse> results = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        StreamObserver<StreamResponse> streamObserver = new StreamObserver<>() {
            @Override
            public void onNext(StreamResponse streamResponse) {
                results.add(streamResponse);
                eventReceived.set(true);
                eventProcessed.countDown();
            }

            @Override
            public void onError(Throwable throwable) {
                errors.add(throwable);
                eventProcessed.countDown();
            }

            @Override
            public void onCompleted() {
                eventProcessed.countDown();
            }
        };

        sendStreamingMessageRequest(handler, streamObserver);

        // The main thread should not be blocked - we should be able to continue immediately
        Assertions.assertTrue(streamStarted.await(100, TimeUnit.MILLISECONDS),
                "Streaming subscription should start quickly without blocking main thread");

        // This proves the main thread is not blocked - we can do other work
        // Simulate main thread doing other work
        Thread.sleep(50);

        // Wait for the actual event processing to complete
        Assertions.assertTrue(eventProcessed.await(2, TimeUnit.SECONDS),
                "Event should be processed within reasonable time");

        // Verify we received the event and no errors occurred
        Assertions.assertTrue(eventReceived.get(), "Should have received streaming event");
        Assertions.assertTrue(errors.isEmpty(), "Should not have any errors");
        Assertions.assertEquals(1, results.size(), "Should have received exactly one event");
    }

    @Test
    public void testExtensionSupportRequiredErrorOnSendMessage() throws Exception {
        // Create AgentCard with a required extension
        AgentCard cardWithExtension = AgentCard.builder()
                .name("test-card")
                .description("Test card with required extension")
                .supportedInterfaces(Collections.singletonList(new AgentInterface("GRPC", "http://localhost:9999")))
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder()
                        .streaming(true)
                        .pushNotifications(true)
                        .extensions(List.of(
                                AgentExtension.builder()
                                        .uri("https://example.com/test-extension")
                                        .required(true)
                                        .build()
                        ))
                        .build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .build();

        GrpcHandler handler = new TestGrpcHandler(cardWithExtension, requestHandler, internalExecutor);

        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        StreamRecorder<SendMessageResponse> streamRecorder = StreamRecorder.create();
        handler.sendMessage(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcError(streamRecorder, Status.Code.FAILED_PRECONDITION);
    }

    @Test
    public void testExtensionSupportRequiredErrorOnSendStreamingMessage() throws Exception {
        // Create AgentCard with a required extension
        AgentCard cardWithExtension = AgentCard.builder()
                .name("test-card")
                .description("Test card with required extension")
                .supportedInterfaces(Collections.singletonList(new AgentInterface("GRPC", "http://localhost:9999")))
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder()
                        .streaming(true)
                        .pushNotifications(true)
                        .extensions(List.of(
                                AgentExtension.builder()
                                        .uri("https://example.com/streaming-extension")
                                        .required(true)
                                        .build()
                        ))
                        .build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .build();

        GrpcHandler handler = new TestGrpcHandler(cardWithExtension, requestHandler, internalExecutor);

        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        StreamRecorder<StreamResponse> streamRecorder = StreamRecorder.create();
        handler.sendStreamingMessage(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcError(streamRecorder, Status.Code.FAILED_PRECONDITION);
    }

    @Test
    public void testRequiredExtensionProvidedSuccess() throws Exception {
        // Create AgentCard with a required extension
        AgentCard cardWithExtension = AgentCard.builder()
                .name("test-card")
                .description("Test card with required extension")
                .supportedInterfaces(Collections.singletonList(new AgentInterface("GRPC", "http://localhost:9999")))
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder()
                        .streaming(true)
                        .pushNotifications(true)
                        .extensions(List.of(
                                AgentExtension.builder()
                                        .uri("https://example.com/required-extension")
                                        .required(true)
                                        .build()
                        ))
                        .build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .build();

        // Create a TestGrpcHandler that provides the required extension in the context
        GrpcHandler handler = new TestGrpcHandler(cardWithExtension, requestHandler, internalExecutor) {
            @Override
            protected CallContextFactory getCallContextFactory() {
                return new CallContextFactory() {
                    @Override
                    public <V> ServerCallContext create(StreamObserver<V> streamObserver) {
                        Set<String> requestedExtensions = new HashSet<>();
                        requestedExtensions.add("https://example.com/required-extension");
                        return new ServerCallContext(
                                UnauthenticatedUser.INSTANCE,
                                Map.of("grpc_response_observer", streamObserver),
                                requestedExtensions,
                                "1.0"
                        );
                    }
                };
            }
        };
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);

        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.sendMessage(context.getMessage());
        };

        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        StreamRecorder<SendMessageResponse> streamRecorder = StreamRecorder.create();
        handler.sendMessage(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        // Should succeed without error
        Assertions.assertNull(streamRecorder.getError());
        Assertions.assertFalse(streamRecorder.getValues().isEmpty());
    }

    @Test
    public void testVersionNotSupportedErrorOnSendMessage() throws Exception {
        // Create AgentCard with protocol version 1.0
        AgentCard agentCard = AgentCard.builder()
                .name("test-card")
                .description("Test card with version 1.0")
                .supportedInterfaces(Collections.singletonList(new AgentInterface("GRPC", "http://localhost:9999")))
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder()
                        .streaming(true)
                        .pushNotifications(false)
                        .build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .build();

        // Create handler that provides unsupported minor version 1.1 in the context
        GrpcHandler handler = new TestGrpcHandler(agentCard, requestHandler, internalExecutor) {
            @Override
            protected CallContextFactory getCallContextFactory() {
                return new CallContextFactory() {
                    @Override
                    public <V> ServerCallContext create(StreamObserver<V> streamObserver) {
                        return new ServerCallContext(
                                UnauthenticatedUser.INSTANCE,
                                Map.of("grpc_response_observer", streamObserver),
                                new HashSet<>(),
                                "1.1" // Unsupported minor version
                        );
                    }
                };
            }
        };

        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        StreamRecorder<SendMessageResponse> streamRecorder = StreamRecorder.create();
        handler.sendMessage(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testVersionNotSupportedErrorOnSendStreamingMessage() throws Exception {
        // Create AgentCard with protocol version 1.0
        AgentCard agentCard = AgentCard.builder()
                .name("test-card")
                .description("Test card with version 1.0")
                .supportedInterfaces(Collections.singletonList(new AgentInterface("GRPC", "http://localhost:9999")))
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder()
                        .streaming(true)
                        .pushNotifications(false)
                        .build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .build();

        // Create handler that provides incompatible version 2.0 in the context
        GrpcHandler handler = new TestGrpcHandler(agentCard, requestHandler, internalExecutor) {
            @Override
            protected CallContextFactory getCallContextFactory() {
                return new CallContextFactory() {
                    @Override
                    public <V> ServerCallContext create(StreamObserver<V> streamObserver) {
                        return new ServerCallContext(
                                UnauthenticatedUser.INSTANCE,
                                Map.of("grpc_response_observer", streamObserver),
                                new HashSet<>(),
                                "2.0" // Incompatible version
                        );
                    }
                };
            }
        };

        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        StreamRecorder<StreamResponse> streamRecorder = StreamRecorder.create();
        handler.sendStreamingMessage(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testVersionNotSupportedErrorOnGetTask() throws Exception {
        // Regression test: getTask previously skipped A2A protocol version
        // and extension validation, unlike sendMessage/sendStreamingMessage.
        AgentCard agentCard = AgentCard.builder()
                .name("test-card")
                .description("Test card with version 1.0")
                .supportedInterfaces(Collections.singletonList(new AgentInterface("GRPC", "http://localhost:9999")))
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder()
                        .streaming(true)
                        .pushNotifications(false)
                        .build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .build();

        // Create handler that provides incompatible version 2.0 in the context
        GrpcHandler handler = new TestGrpcHandler(agentCard, requestHandler, internalExecutor) {
            @Override
            protected CallContextFactory getCallContextFactory() {
                return new CallContextFactory() {
                    @Override
                    public <V> ServerCallContext create(StreamObserver<V> streamObserver) {
                        return new ServerCallContext(
                                UnauthenticatedUser.INSTANCE,
                                Map.of("grpc_response_observer", streamObserver),
                                new HashSet<>(),
                                "2.0" // Incompatible version
                        );
                    }
                };
            }
        };

        GetTaskRequest request = GetTaskRequest.newBuilder()
                .setId(AbstractA2ARequestHandlerTest.MINIMAL_TASK.id())
                .build();
        StreamRecorder<Task> streamRecorder = StreamRecorder.create();
        handler.getTask(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcError(streamRecorder, Status.Code.UNIMPLEMENTED);
    }

    @Test
    public void testCompatibleVersionSuccess() throws Exception {
        // Create AgentCard with protocol version 1.0
        AgentCard agentCard = AgentCard.builder()
                .name("test-card")
                .description("Test card with version 1.0")
                .supportedInterfaces(Collections.singletonList(new AgentInterface("GRPC", "http://localhost:9999")))
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder()
                        .streaming(true)
                        .pushNotifications(false)
                        .build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .build();

        // Create handler that provides the advertised version 1.0 in the context
        GrpcHandler handler = new TestGrpcHandler(agentCard, requestHandler, internalExecutor) {
            @Override
            protected CallContextFactory getCallContextFactory() {
                return new CallContextFactory() {
                    @Override
                    public <V> ServerCallContext create(StreamObserver<V> streamObserver) {
                        return new ServerCallContext(
                                UnauthenticatedUser.INSTANCE,
                                Map.of("grpc_response_observer", streamObserver),
                                new HashSet<>(),
                                "1.0" // Exact supported version
                        );
                    }
                };
            }
        };
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);

        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.sendMessage(context.getMessage());
        };

        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        StreamRecorder<SendMessageResponse> streamRecorder = StreamRecorder.create();
        handler.sendMessage(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        // Should succeed without error
        Assertions.assertNull(streamRecorder.getError());
        Assertions.assertFalse(streamRecorder.getValues().isEmpty());
    }

    @Test
    public void testNoVersionDefaultsTo0_3_RejectedByV10OnlyServer() throws Exception {
        // Per spec Section 3.6.2: missing A2A-Version defaults to 0.3
        AgentCard agentCard = AgentCard.builder()
                .name("test-card")
                .description("Test card with version 1.0")
                .supportedInterfaces(Collections.singletonList(new AgentInterface("GRPC", "http://localhost:9999")))
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder()
                        .streaming(true)
                        .pushNotifications(false)
                        .build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .build();

        // Create handler that provides null version — defaults to 0.3, incompatible with v1.0-only
        GrpcHandler handler = new TestGrpcHandler(agentCard, requestHandler, internalExecutor) {
            @Override
            protected CallContextFactory getCallContextFactory() {
                return new CallContextFactory() {
                    @Override
                    public <V> ServerCallContext create(StreamObserver<V> streamObserver) {
                        return new ServerCallContext(
                                UnauthenticatedUser.INSTANCE,
                                Map.of("grpc_response_observer", streamObserver),
                                new HashSet<>(),
                                null
                        );
                    }
                };
            }
        };
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);

        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.sendMessage(context.getMessage());
        };

        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        StreamRecorder<SendMessageResponse> streamRecorder = StreamRecorder.create();
        handler.sendMessage(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        // Should fail with VersionNotSupportedError (0.3 is not supported by v1.0-only server)
        Assertions.assertNotNull(streamRecorder.getError());
        Assertions.assertInstanceOf(io.grpc.StatusRuntimeException.class, streamRecorder.getError());
    }

    private StreamRecorder<SendMessageResponse> sendMessageRequest(GrpcHandler handler) throws Exception {
        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        StreamRecorder<SendMessageResponse> streamRecorder = StreamRecorder.create();
        handler.sendMessage(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);
        return streamRecorder;
    }

    private StreamRecorder<TaskPushNotificationConfig> createTaskPushNotificationConfigRequest(GrpcHandler handler, String taskId, String id) throws Exception {
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        TaskPushNotificationConfig setRequest = TaskPushNotificationConfig.newBuilder()
                .setUrl("http://example.com")
                .setId("config456")
                .setTaskId(MINIMAL_TASK.id())
                .build();

        StreamRecorder<TaskPushNotificationConfig> streamRecorder = StreamRecorder.create();
        handler.createTaskPushNotificationConfig(setRequest, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);
        return streamRecorder;
    }

    private StreamRecorder<TaskPushNotificationConfig> getTaskPushNotificationConfigRequest(GrpcHandler handler, String taskId, String id) throws Exception {
        GetTaskPushNotificationConfigRequest request = GetTaskPushNotificationConfigRequest.newBuilder()
                .setTaskId(taskId)
                .setId(id)
                .build();
        StreamRecorder<TaskPushNotificationConfig> streamRecorder = StreamRecorder.create();
        handler.getTaskPushNotificationConfig(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);
        return streamRecorder;
    }

    private StreamRecorder<StreamResponse> sendStreamingMessageRequest(GrpcHandler handler) throws Exception {
        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        StreamRecorder<StreamResponse> streamRecorder = StreamRecorder.create();
        handler.sendStreamingMessage(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);
        return streamRecorder;
    }

    private void sendStreamingMessageRequest(GrpcHandler handler, StreamObserver<StreamResponse> streamObserver) throws Exception {
        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        handler.sendStreamingMessage(request, streamObserver);
    }

    private <V> void assertGrpcError(StreamRecorder<V> streamRecorder, Status.Code expectedStatusCode) {
        Assertions.assertNotNull(streamRecorder.getError());
        Assertions.assertInstanceOf(StatusRuntimeException.class, streamRecorder.getError());
        StatusRuntimeException sre = (StatusRuntimeException) streamRecorder.getError();
        Assertions.assertEquals(expectedStatusCode, sre.getStatus().getCode());
        Assertions.assertTrue(streamRecorder.getValues().isEmpty());

        // Verify ErrorInfo is present in status details
        com.google.rpc.Status rpcStatus = io.grpc.protobuf.StatusProto.fromThrowable(sre);
        Assertions.assertNotNull(rpcStatus, "rpc status should be present");
        Assertions.assertFalse(rpcStatus.getDetailsList().isEmpty(), "details should not be empty");
        try {
            com.google.rpc.ErrorInfo errorInfo = rpcStatus.getDetails(0).unpack(com.google.rpc.ErrorInfo.class);
            Assertions.assertEquals("a2a-protocol.org", errorInfo.getDomain());
            Assertions.assertFalse(errorInfo.getReason().isEmpty(), "reason should not be empty");
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            Assertions.fail("Failed to unpack ErrorInfo: " + e.getMessage());
        }
    }

    @Test
    public void testGetAgentCardReturnsNullFallsBackToExtendedCard() throws Exception {
        AgentCard extendedCard = AgentCard.builder(AbstractA2ARequestHandlerTest.CARD)
                .capabilities(AgentCapabilities.builder().streaming(true).pushNotifications(true).build()).build();
        GrpcHandler handler = new TestGrpcHandler(null, requestHandler, internalExecutor) {
            @Override
            protected AgentCard getExtendedAgentCard() {
                return extendedCard;
            }
        };
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.sendMessage(context.getMessage());
        };

        StreamRecorder<SendMessageResponse> streamRecorder = StreamRecorder.create();
        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        handler.sendMessage(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        Assertions.assertNull(streamRecorder.getError());
        Assertions.assertFalse(streamRecorder.getValues().isEmpty());
    }

    @Test
    public void testNoCardAtAllThrowsError() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(null, requestHandler, internalExecutor) {
            @Override
            protected AgentCard getExtendedAgentCard() {
                return null;
            }
        };
        taskStore.save(AbstractA2ARequestHandlerTest.MINIMAL_TASK, false);
        agentExecutorExecute = (context, agentEmitter) -> {
            agentEmitter.sendMessage(context.getMessage());
        };

        StreamRecorder<SendMessageResponse> streamRecorder = StreamRecorder.create();
        SendMessageRequest request = SendMessageRequest.newBuilder()
                .setMessage(GRPC_MESSAGE)
                .build();
        handler.sendMessage(request, streamRecorder);
        streamRecorder.awaitCompletion(5, TimeUnit.SECONDS);

        assertGrpcError(streamRecorder, Status.Code.INTERNAL);
    }

    @Test
    public void testListTasksNegativeTimestampReturnsInvalidArgument() {
        TestGrpcHandler handler = new TestGrpcHandler(CARD, requestHandler, internalExecutor);
        StreamRecorder<ListTasksResponse> responseObserver = StreamRecorder.create();

        // Negative timestamp should trigger validation error
        ListTasksRequest request = ListTasksRequest.newBuilder()
                .setStatusTimestampAfter(com.google.protobuf.Timestamp.newBuilder().setSeconds(-1L).build())
                .setTenant("")
                .build();

        handler.listTasks(request, responseObserver);

        // Should return error with INVALID_ARGUMENT status
        Assertions.assertTrue(responseObserver.getError() != null);
        StatusRuntimeException error = (StatusRuntimeException) responseObserver.getError();
        assertEquals(Status.INVALID_ARGUMENT.getCode(), error.getStatus().getCode());
    }

    @Test
    public void testListTasksEmptyResultIncludesAllFields() throws Exception {
        TestGrpcHandler handler = new TestGrpcHandler(CARD, requestHandler, internalExecutor);
        StreamRecorder<ListTasksResponse> responseObserver = StreamRecorder.create();

        // Query for a context that doesn't exist - should return empty result
        ListTasksRequest request = ListTasksRequest.newBuilder()
                .setContextId("nonexistent-context-id")
                .setTenant("")
                .build();

        handler.listTasks(request, responseObserver);

        // Should succeed with empty result
        Assertions.assertNull(responseObserver.getError());
        List<ListTasksResponse> responses = responseObserver.getValues();
        assertEquals(1, responses.size());

        ListTasksResponse response = responses.get(0);
        // Verify all fields are present (even if empty/default)
        Assertions.assertNotNull(response.getTasksList(), "tasks field should not be null");
        assertEquals(0, response.getTasksList().size(), "tasks should be empty list");
        assertEquals(0, response.getTotalSize(), "totalSize should be 0");
        assertEquals(0, response.getPageSize(), "pageSize should be 0");
        // nextPageToken will be empty string for empty results (protobuf default)
        Assertions.assertNotNull(response.getNextPageToken());
    }

    @Test
    public void testNormalOperationInvalidTenantMapsToInvalidParams() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        GrpcHandler handler = new TestGrpcHandler(CARD, customHandler, internalExecutor);
        StreamRecorder<Task> recorder = StreamRecorder.create();

        handler.getTask(GetTaskRequest.newBuilder().setId("task").setTenant("bad/tenant").build(), recorder);

        assertGrpcReason(recorder, Status.Code.INVALID_ARGUMENT, "INVALID_PARAMS");
        Mockito.verifyNoInteractions(customHandler);
    }

    @Test
    public void testInvalidTaskIdMapsToInvalidParams() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        GrpcHandler handler = new TestGrpcHandler(CARD, customHandler, internalExecutor);
        StreamRecorder<org.a2aproject.sdk.grpc.Task> recorder = StreamRecorder.create();

        handler.getTask(org.a2aproject.sdk.grpc.GetTaskRequest.newBuilder().setId("..").build(), recorder);

        assertGrpcReason(recorder, Status.Code.INVALID_ARGUMENT, "INVALID_PARAMS");
        Mockito.verifyNoInteractions(customHandler);
    }

    @Test
    public void testCapabilityOperationsInvalidTenantMapsToInvalidParams() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        GrpcHandler handler = new TestGrpcHandler(CARD, customHandler, internalExecutor);
        StreamRecorder<StreamResponse> streaming = StreamRecorder.create();
        StreamRecorder<Empty> push = StreamRecorder.create();

        handler.sendStreamingMessage(SendMessageRequest.newBuilder().setTenant("bad/tenant").build(), streaming);
        handler.deleteTaskPushNotificationConfig(DeleteTaskPushNotificationConfigRequest.newBuilder()
                .setTaskId("task").setId("config").setTenant("bad/tenant").build(), push);

        assertGrpcReason(streaming, Status.Code.INVALID_ARGUMENT, "INVALID_PARAMS");
        assertGrpcReason(push, Status.Code.INVALID_ARGUMENT, "INVALID_PARAMS");
        Mockito.verifyNoInteractions(customHandler);
    }

    @Test
    public void testCapabilityFailuresPrecedeInvalidVersion() throws Exception {
        AgentCard card = AgentCard.builder(CARD).capabilities(AgentCapabilities.builder().build()).build();
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        GrpcHandler handler = handlerWithVersion(card, customHandler, "2.0");
        StreamRecorder<StreamResponse> send = StreamRecorder.create();
        StreamRecorder<StreamResponse> subscribe = StreamRecorder.create();
        StreamRecorder<TaskPushNotificationConfig> create = StreamRecorder.create();
        StreamRecorder<TaskPushNotificationConfig> get = StreamRecorder.create();
        StreamRecorder<ListTaskPushNotificationConfigsResponse> list = StreamRecorder.create();
        StreamRecorder<Empty> delete = StreamRecorder.create();

        handler.sendStreamingMessage(SendMessageRequest.getDefaultInstance(), send);
        handler.subscribeToTask(SubscribeToTaskRequest.getDefaultInstance(), subscribe);
        handler.createTaskPushNotificationConfig(TaskPushNotificationConfig.getDefaultInstance(), create);
        handler.getTaskPushNotificationConfig(GetTaskPushNotificationConfigRequest.getDefaultInstance(), get);
        handler.listTaskPushNotificationConfigs(ListTaskPushNotificationConfigsRequest.getDefaultInstance(), list);
        handler.deleteTaskPushNotificationConfig(DeleteTaskPushNotificationConfigRequest.getDefaultInstance(), delete);

        assertGrpcReason(send, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        assertEquals("Streaming is not supported by the agent", Status.fromThrowable(send.getError()).getDescription());
        assertGrpcReason(subscribe, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
        for (StreamRecorder<?> recorder : List.of(create, get, list, delete)) {
            assertGrpcReason(recorder, Status.Code.UNIMPLEMENTED, "PUSH_NOTIFICATION_NOT_SUPPORTED");
        }
        Mockito.verifyNoInteractions(customHandler);
    }

    @Test
    public void testInvalidVersionWithEnabledCapabilitiesMapsToA2AError() throws Exception {
        AgentCard card = AgentCard.builder(CARD).capabilities(AgentCapabilities.builder()
                .streaming(true).pushNotifications(true).build()).build();
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        GrpcHandler handler = handlerWithVersion(card, customHandler, "2.0");
        StreamRecorder<Task> ordinary = StreamRecorder.create();
        StreamRecorder<StreamResponse> streaming = StreamRecorder.create();
        StreamRecorder<Empty> push = StreamRecorder.create();

        handler.getTask(GetTaskRequest.getDefaultInstance(), ordinary);
        handler.sendStreamingMessage(SendMessageRequest.getDefaultInstance(), streaming);
        handler.deleteTaskPushNotificationConfig(DeleteTaskPushNotificationConfigRequest.getDefaultInstance(), push);

        for (StreamRecorder<?> recorder : List.of(ordinary, streaming, push)) {
            assertGrpcReason(recorder, Status.Code.UNIMPLEMENTED, "VERSION_NOT_SUPPORTED");
        }
        Mockito.verifyNoInteractions(customHandler);
    }

    @Test
    public void testCanonicalTenantReachesRouterAndCustomHandler() throws Exception {
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        Mockito.when(customHandler.onGetTask(Mockito.any(), Mockito.any())).thenAnswer(invocation -> {
            org.a2aproject.sdk.spec.TaskQueryParams params = invocation.getArgument(0);
            ServerCallContext context = invocation.getArgument(1);
            assertEquals("acme", params.tenant());
            assertEquals("acme", context.getEffectiveAgentCard().tenant());
            Assertions.assertSame(CARD, context.getEffectiveAgentCard().card());
            return MINIMAL_TASK;
        });
        AgentCardRouter router = Mockito.mock(AgentCardRouter.class);
        Mockito.when(router.resolvePublicCard("acme")).thenReturn(CARD);
        GrpcHandler handler = new TestGrpcHandler(CARD, customHandler, internalExecutor) {
            @Override
            protected AgentCardRouter getAgentCardRouter() {
                return router;
            }
        };
        StreamRecorder<Task> recorder = StreamRecorder.create();

        handler.getTask(GetTaskRequest.newBuilder().setId("task").setTenant("/acme/").build(), recorder);

        Assertions.assertNull(recorder.getError());
        assertEquals(1, recorder.getValues().size());
        Mockito.verify(customHandler).onGetTask(Mockito.any(), Mockito.any());
        Mockito.verify(router).resolvePublicCard("acme");
        Mockito.verifyNoMoreInteractions(router);
    }

    @Test
    public void testStreamingAndPushUseOneResolvedCardAndCanonicalTenant() throws Exception {
        AgentCard card = AgentCard.builder(CARD).capabilities(AgentCapabilities.builder()
                .streaming(true).pushNotifications(true).build()).build();
        RequestHandler customHandler = Mockito.mock(RequestHandler.class);
        Mockito.when(customHandler.onMessageSendStream(Mockito.any(), Mockito.any())).thenAnswer(invocation -> {
            MessageSendParams params = invocation.getArgument(0);
            ServerCallContext context = invocation.getArgument(1);
            assertEquals("acme", params.tenant());
            assertEquals("acme", context.getEffectiveAgentCard().tenant());
            Assertions.assertSame(card, context.getEffectiveAgentCard().card());
            return ZeroPublisher.fromIterable(List.of());
        });
        Mockito.doAnswer(invocation -> {
            org.a2aproject.sdk.spec.DeleteTaskPushNotificationConfigParams params = invocation.getArgument(0);
            ServerCallContext context = invocation.getArgument(1);
            assertEquals("acme", params.tenant());
            Assertions.assertSame(card, context.getEffectiveAgentCard().card());
            return null;
        }).when(customHandler).onDeleteTaskPushNotificationConfig(Mockito.any(), Mockito.any());
        AgentCardRouter router = Mockito.mock(AgentCardRouter.class);
        Mockito.when(router.resolvePublicCard("acme")).thenReturn(card);
        GrpcHandler handler = new TestGrpcHandler(CARD, customHandler, internalExecutor) {
            @Override
            protected AgentCardRouter getAgentCardRouter() {
                return router;
            }
        };
        StreamRecorder<StreamResponse> streaming = StreamRecorder.create();
        StreamRecorder<Empty> push = StreamRecorder.create();

        handler.sendStreamingMessage(SendMessageRequest.newBuilder().setMessage(GRPC_MESSAGE)
                .setTenant("/acme/").build(), streaming);
        handler.deleteTaskPushNotificationConfig(DeleteTaskPushNotificationConfigRequest.newBuilder()
                .setTaskId("task").setId("config").setTenant("/acme/").build(), push);
        streaming.awaitCompletion(5, TimeUnit.SECONDS);

        Assertions.assertNull(streaming.getError());
        Assertions.assertNull(push.getError());
        assertEquals(1, push.getValues().size());
        Mockito.verify(customHandler).onMessageSendStream(Mockito.any(), Mockito.any());
        Mockito.verify(customHandler).onDeleteTaskPushNotificationConfig(Mockito.any(), Mockito.any());
        Mockito.verify(router, Mockito.times(2)).resolvePublicCard("acme");
        Mockito.verifyNoMoreInteractions(router);
    }

    @Test
    public void testTransportValidationUsesDeploymentTcclAndRestoresCallerTccl() {
        ClassLoader callerTccl = Thread.currentThread().getContextClassLoader();
        AtomicInteger validations = new AtomicInteger();
        ClassLoader deploymentCl = new ClassLoader(callerTccl) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                if (name.equals("META-INF/services/" + TransportMetadata.class.getName())) {
                    Assertions.assertSame(this, Thread.currentThread().getContextClassLoader());
                    validations.incrementAndGet();
                }
                return super.getResources(name);
            }
        };
        GrpcHandler handler = new TestGrpcHandler(CARD, requestHandler, internalExecutor) {
            @Override
            protected ClassLoader getDeploymentClassLoader() {
                return deploymentCl;
            }
        };
        StreamRecorder<Task> recorder = StreamRecorder.create();

        handler.getTask(GetTaskRequest.newBuilder().setId("missing").build(), recorder);

        assertGrpcError(recorder, Status.Code.NOT_FOUND);
        assertEquals(1, validations.get());
        Assertions.assertSame(callerTccl, Thread.currentThread().getContextClassLoader());
    }

    @Test
    public void testConcurrentRequestsWaitForTransportValidation() throws Exception {
        CountDownLatch validating = new CountDownLatch(1);
        CountDownLatch releaseValidation = new CountDownLatch(1);
        CountDownLatch secondResolving = new CountDownLatch(1);
        AtomicInteger resolutions = new AtomicInteger();
        AtomicInteger validations = new AtomicInteger();
        ClassLoader deploymentCl = new ClassLoader(Thread.currentThread().getContextClassLoader()) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                if (name.equals("META-INF/services/" + TransportMetadata.class.getName())) {
                    validations.incrementAndGet();
                    validating.countDown();
                    try {
                        if (!releaseValidation.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("Timed out waiting to release transport validation");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                }
                return super.getResources(name);
            }
        };
        GrpcHandler handler = new TestGrpcHandler(CARD, requestHandler, internalExecutor) {
            @Override
            protected AgentCard getAgentCard() {
                if (resolutions.incrementAndGet() == 2) {
                    secondResolving.countDown();
                }
                return CARD;
            }

            @Override
            protected ClassLoader getDeploymentClassLoader() {
                return deploymentCl;
            }
        };
        ExecutorService callers = Executors.newFixedThreadPool(2);
        StreamRecorder<Task> first = StreamRecorder.create();
        StreamRecorder<Task> second = StreamRecorder.create();
        GetTaskRequest request = GetTaskRequest.newBuilder().setId("missing").build();
        try {
            Future<?> firstCall = callers.submit(() -> handler.getTask(request, first));
            Assertions.assertTrue(validating.await(5, TimeUnit.SECONDS));
            Future<?> secondCall = callers.submit(() -> handler.getTask(request, second));
            Assertions.assertTrue(secondResolving.await(5, TimeUnit.SECONDS));
            Assertions.assertThrows(TimeoutException.class, () -> secondCall.get(200, TimeUnit.MILLISECONDS));
            releaseValidation.countDown();
            firstCall.get(5, TimeUnit.SECONDS);
            secondCall.get(5, TimeUnit.SECONDS);
            assertGrpcError(first, Status.Code.NOT_FOUND);
            assertGrpcError(second, Status.Code.NOT_FOUND);
            assertEquals(1, validations.get());
        } finally {
            releaseValidation.countDown();
            callers.shutdownNow();
        }
    }

    @Test
    public void testExtendedCardCapabilityFailurePrecedesInvalidVersion() throws Exception {
        AgentCard card = AgentCard.builder(CARD).capabilities(AgentCapabilities.builder().build()).build();
        GrpcHandler handler = handlerWithVersion(card, requestHandler, "2.0");
        StreamRecorder<org.a2aproject.sdk.grpc.AgentCard> recorder = StreamRecorder.create();

        handler.getExtendedAgentCard(org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest.getDefaultInstance(), recorder);

        assertGrpcReason(recorder, Status.Code.UNIMPLEMENTED, "UNSUPPORTED_OPERATION");
    }

    @Test
    public void testExtendedCardMissingAfterCapabilitySuccess() throws Exception {
        AgentCard card = AgentCard.builder(CARD).capabilities(AgentCapabilities.builder().extendedAgentCard(true).build()).build();
        GrpcHandler handler = new TestGrpcHandler(card, requestHandler, internalExecutor) {
            @Override
            protected AgentCard getExtendedAgentCard() {
                return null;
            }
        };
        StreamRecorder<org.a2aproject.sdk.grpc.AgentCard> recorder = StreamRecorder.create();

        handler.getExtendedAgentCard(org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest.getDefaultInstance(), recorder);

        assertGrpcReason(recorder, Status.Code.FAILED_PRECONDITION, "EXTENDED_AGENT_CARD_NOT_CONFIGURED");
    }

    @Test
    public void testExtendedCardInvalidVersionMapsToA2AError() throws Exception {
        AgentCard card = AgentCard.builder(CARD).capabilities(AgentCapabilities.builder().extendedAgentCard(true).build()).build();
        GrpcHandler handler = handlerWithVersion(card, requestHandler, "2.0");
        StreamRecorder<org.a2aproject.sdk.grpc.AgentCard> recorder = StreamRecorder.create();

        handler.getExtendedAgentCard(org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest.getDefaultInstance(), recorder);

        assertGrpcReason(recorder, Status.Code.UNIMPLEMENTED, "VERSION_NOT_SUPPORTED");
    }

    @Test
    public void testExtendedCardInvalidTenantRetainsInternalMapping() throws Exception {
        GrpcHandler handler = new TestGrpcHandler(CARD, requestHandler, internalExecutor);
        StreamRecorder<org.a2aproject.sdk.grpc.AgentCard> recorder = StreamRecorder.create();

        handler.getExtendedAgentCard(org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest.newBuilder()
                .setTenant("bad/tenant").build(), recorder);

        assertGrpcReason(recorder, Status.Code.INTERNAL, "INTERNAL");
    }

    private static void withVersion(@org.jspecify.annotations.Nullable String version, org.junit.jupiter.api.function.Executable call) throws Exception {
        io.grpc.Context grpcContext = io.grpc.Context.current()
                .withValue(org.a2aproject.sdk.transport.grpc.context.GrpcContextKeys.VERSION_HEADER_KEY, version);
        io.grpc.Context previous = grpcContext.attach();
        try {
            call.execute();
        } catch (Exception | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        } finally {
            grpcContext.detach(previous);
        }
    }

    private AgentCard selected11Card() {
        return AgentCard.builder(CARD)
                .supportedInterfaces(List.of(new AgentInterface("GRPC", "http://localhost:9999", null, "1.1")))
                .build();
    }

    private GrpcHandler handlerWithVersion(AgentCard card, RequestHandler customHandler,
            @org.jspecify.annotations.Nullable String version) {
        return handlerWithVersion(card, customHandler, version, internalExecutor, null);
    }

    /** As above, with the executor of the handler and an optional sink for the call context of each call. */
    private GrpcHandler handlerWithVersion(AgentCard card, RequestHandler customHandler,
            @org.jspecify.annotations.Nullable String version, java.util.concurrent.Executor executor,
            java.util.concurrent.atomic.AtomicReference<ServerCallContext> createdContext) {
        return new TestGrpcHandler(card, customHandler, executor) {
            @Override
            protected CallContextFactory getCallContextFactory() {
                return new CallContextFactory() {
                    @Override
                    public <V> ServerCallContext create(StreamObserver<V> observer) {
                        ServerCallContext context = new ServerCallContext(UnauthenticatedUser.INSTANCE,
                                Map.of("grpc_response_observer", observer), Set.of(), version);
                        if (createdContext != null) {
                            createdContext.set(context);
                        }
                        return context;
                    }
                };
            }
        };
    }

    private void assertGrpcReason(StreamRecorder<?> recorder, Status.Code code, String reason) throws Exception {
        assertGrpcError(recorder, code);
        com.google.rpc.Status status = io.grpc.protobuf.StatusProto.fromThrowable(recorder.getError());
        assertEquals(reason, status.getDetails(0).unpack(com.google.rpc.ErrorInfo.class).getReason());
    }

    private static class TestGrpcHandler extends GrpcHandler {

        private final AgentCard card;
        private final RequestHandler handler;
        private final java.util.concurrent.Executor executor;

        TestGrpcHandler(AgentCard card, RequestHandler handler, java.util.concurrent.Executor executor) {
            this.card = card;
            this.handler = handler;
            this.executor = executor;
        }

        @Override
        protected RequestHandler getRequestHandler() {
            return handler;
        }

        @Override
        protected AgentCard getAgentCard() {
            return card;
        }

        @Override
        protected AgentCard getExtendedAgentCard() {
            return card;
        }

        @Override
        protected CallContextFactory getCallContextFactory() {
            return new CallContextFactory() {
                @Override
                public <V> ServerCallContext create(StreamObserver<V> streamObserver) {
                    return new ServerCallContext(
                            UnauthenticatedUser.INSTANCE,
                            Map.of("grpc_response_observer", streamObserver),
                            new HashSet<>(),
                            "1.0"
                    );
                }
            };
        }

        @Override
        protected java.util.concurrent.Executor getExecutor() {
            return executor;
        }
    }

    private static final class FixtureGrpcHandler extends TestGrpcHandler {
        private final InterfaceRegistration registration;
        private final String endpoint;
        private final String contextFactoryVersion;

        FixtureGrpcHandler(AgentCard card, RequestHandler handler, InterfaceRegistration registration,
                String endpoint, String contextFactoryVersion) {
            super(card, handler, Runnable::run);
            this.registration = registration;
            this.endpoint = endpoint;
            this.contextFactoryVersion = contextFactoryVersion;
        }

        @Override
        protected boolean isLiveFixtureEnabled() {
            return true;
        }

        @Override
        protected String getLiveFixtureEndpoint() {
            return endpoint;
        }

        @Override
        protected InterfaceRegistration getLiveFixtureRegistration(@org.jspecify.annotations.Nullable String tenant) {
            return registration;
        }

        @Override
        protected AutoCloseable admitLiveFixtureCall() {
            return () -> { };
        }

        @Override
        protected void executeLiveFixtureControl(AutoCloseable admission, Runnable callback, Runnable skipped) {
            callback.run();
        }

        @Override
        protected CallContextFactory getCallContextFactory() {
            return new CallContextFactory() {
                @Override
                public <V> ServerCallContext create(StreamObserver<V> observer) {
                    return new ServerCallContext(UnauthenticatedUser.INSTANCE,
                            Map.of("grpc_response_observer", observer), Set.of(), contextFactoryVersion);
                }
            };
        }
    }
}
