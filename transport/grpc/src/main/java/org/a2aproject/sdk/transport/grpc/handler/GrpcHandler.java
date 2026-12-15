package org.a2aproject.sdk.transport.grpc.handler;

import static org.a2aproject.sdk.grpc.utils.ProtoUtils.FromProto;
import static org.a2aproject.sdk.grpc.utils.ProtoUtils.ToProto;
import static org.a2aproject.sdk.server.AgentCardOperation.EXTENDED_CARD;
import static org.a2aproject.sdk.server.AgentCardOperation.PUSH_NOTIFICATIONS;
import static org.a2aproject.sdk.server.AgentCardOperation.STREAMING;
import static org.a2aproject.sdk.server.ServerCallContext.TRANSPORT_KEY;

import java.util.HashMap;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import jakarta.enterprise.inject.Vetoed;

import com.google.protobuf.Empty;
import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.a2aproject.sdk.common.A2AErrorMessages;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.grpc.mapper.StreamErrorMapper;
import org.a2aproject.sdk.grpc.mapper.StreamRequestMapper;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.AgentCardOperation;
import org.a2aproject.sdk.server.AgentCardRequestPolicy;
import org.a2aproject.sdk.server.AgentCardResolver;
import org.a2aproject.sdk.server.AgentCardTransportValidator;
import org.a2aproject.sdk.server.AgentCardValidator;
import org.a2aproject.sdk.server.CachingAgentCardTransportValidator;
import org.a2aproject.sdk.server.InputModeValidator;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.auth.User;
import org.a2aproject.sdk.server.extensions.A2AExtensions;
import org.a2aproject.sdk.server.multitenancy.AgentCardRouter;
import org.a2aproject.sdk.server.multitenancy.TenantNotFoundException;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenParams;
import org.a2aproject.sdk.server.requesthandlers.LiveRequestExchange;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenResult;
import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.server.version.InterfaceExposurePolicy;
import org.a2aproject.sdk.server.version.ServerVersionPolicy;
import org.a2aproject.sdk.server.version.VersionedOutputProjector;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.ContentTypeNotSupportedError;
import org.a2aproject.sdk.spec.DeleteTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.ExtendedAgentCardNotConfiguredError;
import org.a2aproject.sdk.spec.ExtensionSupportRequiredError;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.InvalidAgentResponseError;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.InvalidRequestError;
import org.a2aproject.sdk.spec.JSONParseError;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsResult;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.MethodNotFoundError;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.StreamError;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskNotCancelableError;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.spec.VersionNotSupportedError;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.a2aproject.sdk.spec.util.Utils;
import org.a2aproject.sdk.transport.grpc.context.GrpcContextKeys;
import org.jspecify.annotations.Nullable;

/**
 * gRPC transport handler for processing A2A protocol requests.
 *
 * <p>This abstract class implements the gRPC service interface for the A2A protocol,
 * handling both unary (blocking) and server streaming RPC calls. It translates gRPC
 * requests to A2A protocol operations, coordinates with the request handler and agent
 * executor, and manages error handling with appropriate gRPC status codes.
 *
 * <h2>Request Flow</h2>
 * <pre>
 * gRPC Request → GrpcHandler (this class)
 *     ↓
 * Protobuf → Domain conversion
 *     ↓
 * RequestHandler → AgentExecutor
 *     ↓
 * Domain → Protobuf conversion
 *     ↓
 * gRPC Response (unary or streaming)
 * </pre>
 *
 * <h2>Supported Operations</h2>
 *
 * <p><b>Unary RPC (blocking):</b>
 * <ul>
 *   <li>{@link #sendMessage} - Send message and wait for completion</li>
 *   <li>{@link #getTask} - Retrieve task by ID</li>
 *   <li>{@link #cancelTask} - Cancel task execution</li>
 *   <li>{@link #listTasks} - List tasks with filtering</li>
 *   <li>{@link #createTaskPushNotificationConfig} - Configure push notifications</li>
 *   <li>{@link #getTaskPushNotificationConfig} - Get push notification config</li>
 *   <li>{@link #listTaskPushNotificationConfigs} - List push notification configs</li>
 *   <li>{@link #deleteTaskPushNotificationConfig} - Delete push notification config</li>
 *   <li>{@link #getExtendedAgentCard} - Get extended agent capabilities</li>
 * </ul>
 *
 * <p><b>Server Streaming RPC:</b>
 * <ul>
 *   <li>{@link #sendStreamingMessage} - Send message with streaming response</li>
 *   <li>{@link #subscribeToTask} - Subscribe to task events</li>
 * </ul>
 *
 * <h2>Error Handling</h2>
 * <p>A2A errors are mapped to gRPC status codes:
 * <ul>
 *   <li>{@link org.a2aproject.sdk.spec.InvalidRequestError} → {@link Status#INVALID_ARGUMENT}</li>
 *   <li>{@link org.a2aproject.sdk.spec.MethodNotFoundError} → {@link Status#NOT_FOUND}</li>
 *   <li>{@link org.a2aproject.sdk.spec.TaskNotFoundError} → {@link Status#NOT_FOUND}</li>
 *   <li>{@link org.a2aproject.sdk.spec.InternalError} → {@link Status#INTERNAL}</li>
 *   <li>{@link org.a2aproject.sdk.spec.UnsupportedOperationError} → {@link Status#UNIMPLEMENTED}</li>
 *   <li>{@link SecurityException} → {@link Status#UNAUTHENTICATED} or {@link Status#PERMISSION_DENIED}</li>
 * </ul>
 *
 * <h2>Context Access</h2>
 * <p>The handler provides rich context information equivalent to Python's
 * {@code grpc.aio.ServicerContext}:
 * <ul>
 *   <li>{@link #getCurrentMetadata()} - Request metadata (headers)</li>
 *   <li>{@link #getCurrentMethodName()} - gRPC method name</li>
 *   <li>{@link #getCurrentPeerInfo()} - Client connection details</li>
 * </ul>
 *
 * <h2>Extension Points</h2>
 * <p>Subclasses must implement:
 * <ul>
 *   <li>{@link #getRequestHandler()} - Request handler instance</li>
 *   <li>{@link #getAgentCard()} - Public agent card</li>
 *   <li>{@link #getExtendedAgentCard()} - Extended agent card (nullable)</li>
 *   <li>{@link #getCallContextFactory()} - Custom context factory (nullable)</li>
 *   <li>{@link #getExecutor()} - Executor for async operations</li>
 * </ul>
 *
 * <h2>CDI Integration</h2>
 * <p>This class is marked with {@code @Vetoed} to prevent direct CDI management.
 * Subclasses should be CDI beans (e.g., {@code @GrpcService} in Quarkus) that
 * inject dependencies and provide them through the abstract methods.
 *
 * @see org.a2aproject.sdk.grpc.A2AServiceGrpc.A2AServiceImplBase
 * @see org.a2aproject.sdk.server.requesthandlers.RequestHandler
 * @see CallContextFactory
 * @see org.a2aproject.sdk.transport.grpc.context.GrpcContextKeys
 */
@Vetoed
public abstract class GrpcHandler extends A2AServiceGrpc.A2AServiceImplBase {

    // Hook so testing can wait until streaming subscriptions are established.
    // Without this we get intermittent failures
    private static volatile @Nullable Runnable streamingSubscribedRunnable;

    private final AgentCardTransportValidator transportValidator =
            new CachingAgentCardTransportValidator(this::validateTransportConfigurationWithCorrectClassLoader);

    private volatile @Nullable AgentCardRequestPolicy requestPolicy;
    private @Nullable AgentCardResolver agentCardResolver;

    private static final Logger LOGGER = Logger.getLogger(GrpcHandler.class.getName());

    /**
     * Constructs a new GrpcHandler.
     */
    public GrpcHandler() {

    }

    /**
     * Handles a unary (blocking) message send request.
     *
     * <p>This method processes a message send request, waits for the agent to complete
     * processing, and returns either a Task or Message in the response.
     *
     * <p><b>Protocol Flow:</b>
     * <ol>
     *   <li>Validate A2A protocol version and extensions</li>
     *   <li>Convert protobuf request to domain {@link MessageSendParams}</li>
     *   <li>Invoke {@link org.a2aproject.sdk.server.requesthandlers.RequestHandler#onMessageSend}</li>
     *   <li>Convert domain response to protobuf {@link org.a2aproject.sdk.grpc.SendMessageResponse}</li>
     *   <li>Send response and complete the RPC</li>
     * </ol>
     *
     * <p><b>Error Handling:</b>
     * <ul>
     *   <li>{@link A2AError} → mapped to appropriate gRPC status code</li>
     *   <li>{@link SecurityException} → {@code UNAUTHENTICATED} or {@code PERMISSION_DENIED}</li>
     *   <li>{@link Throwable} → {@code INTERNAL} error</li>
     * </ul>
     *
     * @param request the gRPC message send request
     * @param responseObserver the gRPC response stream observer
     */
    @Override
    public void sendMessage(org.a2aproject.sdk.grpc.SendMessageRequest request,
                           StreamObserver<org.a2aproject.sdk.grpc.SendMessageResponse> responseObserver) {
        try {
            String tenant = request.getTenant();
            ServerCallContext context = createCallContext(responseObserver, tenant);
            org.a2aproject.sdk.grpc.SendMessageRequest canonicalRequest =
                    request.toBuilder().setTenant(canonicalTenant(context)).build();
            EventKind taskOrMessage;
            if (context.getVersionPolicy().supportsPhase2Output()) {
                SendInputParams params = FromProto.sendInputParams(canonicalRequest);
                Message message = params.message();
                if (message != null) {
                    InputModeValidator.validate(message, Objects.requireNonNull(context.getEffectiveAgentCard()).card());
                }
                taskOrMessage = getRequestHandler().onSendInput(params, context);
            } else {
                if (context.getVersionPolicy() == ServerVersionPolicy.V1_0) {
                    rejectVersion10AdvancedInput(FromProto.sendInputParams(canonicalRequest));
                }
                MessageSendParams params = FromProto.messageSendParams(canonicalRequest);
                InputModeValidator.validate(params.message(), Objects.requireNonNull(context.getEffectiveAgentCard()).card());
                taskOrMessage = getRequestHandler().onMessageSend(params, context);
            }
            if (taskOrMessage instanceof Task task) {
                taskOrMessage = VersionedOutputProjector.projectTask(task, context.getVersionPolicy());
            }
            org.a2aproject.sdk.grpc.SendMessageResponse response = ToProto.taskOrMessage(taskOrMessage);
            responseObserver.onNext(response);
            responseObserver.onCompleted();
        } catch (TenantNotFoundException e) {
            handleTenantNotFound(responseObserver, e);
        } catch (A2AError e) {
            handleError(responseObserver, e);
        } catch (SecurityException e) {
            handleSecurityException(responseObserver, e);
        } catch (Throwable t) {
            handleInternalError(responseObserver, t);
        }
    }

    @Override
    public void getTask(org.a2aproject.sdk.grpc.GetTaskRequest request,
                       StreamObserver<org.a2aproject.sdk.grpc.Task> responseObserver) {
        try {
            String tenant = request.getTenant();
            ServerCallContext context = createCallContext(responseObserver, tenant);
            TaskQueryParams params = FromProto.taskQueryParams(
                    request.toBuilder().setTenant(canonicalTenant(context)).build());
            if (context.getEffectiveAgentCard() != null && params.id().isBlank()) {
                throw new InvalidParamsError("id is required");
            }
            rejectUnsupportedQuery(params, context);
            // The cancel handler must be set while the service method is still running, so it is armed here.
            Runnable disarmDisconnectWatch = watchUnaryDisconnect(responseObserver, context);
            if (params.currentGeneration() == null) {
                readTask(params, context, responseObserver, disarmDisconnectWatch);
            } else {
                // A long-poll blocks its thread for up to the maximum wait: it must not hold the caller's thread.
                try {
                    LongPollTask pollTask = new LongPollTask(
                            () -> readTask(params, context, responseObserver, disarmDisconnectWatch), failure -> {
                                disarmDisconnectWatch.run();
                                if (!(responseObserver instanceof ServerCallStreamObserver<?> callObserver)
                                        || !callObserver.isCancelled()) {
                                    handleInternalError(responseObserver, failure);
                                }
                            });
                    getLongPollExecutor().execute(pollTask);
                } catch (RejectedExecutionException e) {
                    disarmDisconnectWatch.run();
                    handleError(responseObserver, new InternalError("Internal error"));
                } catch (RuntimeException | Error e) {
                    disarmDisconnectWatch.run();
                    throw e;
                }
            }
        } catch (TenantNotFoundException e) {
            handleTenantNotFound(responseObserver, e);
        } catch (A2AError e) {
            handleError(responseObserver, e);
        } catch (SecurityException e) {
            handleSecurityException(responseObserver, e);
        } catch (Throwable t) {
            handleInternalError(responseObserver, t);
        }
    }

    private void readTask(TaskQueryParams params, ServerCallContext context,
                          StreamObserver<org.a2aproject.sdk.grpc.Task> responseObserver, Runnable disarmDisconnectWatch) {
        if (responseObserver instanceof ServerCallStreamObserver<?> callObserver && callObserver.isCancelled()) {
            // The client left while the read waited for a thread: nobody is waiting for the answer.
            disarmDisconnectWatch.run();
            return;
        }
        try {
            Task task;
            try {
                task = getRequestHandler().onGetTask(params, context);
            } finally {
                disarmDisconnectWatch.run();
            }
            if (task != null) {
                responseObserver.onNext(ToProto.task(VersionedOutputProjector.projectTask(task,
                        context.getVersionPolicy())));
                responseObserver.onCompleted();
            } else {
                handleError(responseObserver, new TaskNotFoundError());
            }
        } catch (A2AError e) {
            handleError(responseObserver, e);
        } catch (SecurityException e) {
            handleSecurityException(responseObserver, e);
        } catch (Throwable t) {
            handleInternalError(responseObserver, t);
        }
    }

    /**
     * Ends a waiting unary read when the client cancels the call. The reference server never cancels the gRPC
     * {@link Context} on a client disconnect but always signals it through the call observer, so the cancel handler is
     * registered on the observer. It fires at most once and only while the read is running; the returned runnable
     * disarms it. A cancel that arrived before registration is replayed, as for streams.
     */
    private static Runnable watchUnaryDisconnect(StreamObserver<?> responseObserver, ServerCallContext context) {
        AtomicBoolean armed = new AtomicBoolean(true);
        if (responseObserver instanceof ServerCallStreamObserver<?> callObserver) {
            Runnable onClientCancel = () -> {
                if (armed.getAndSet(false)) {
                    context.invokeEventConsumerCancelCallback();
                }
            };
            callObserver.setOnCancelHandler(onClientCancel);
            if (callObserver.isCancelled()) {
                onClientCancel.run();
            }
        }
        return () -> armed.set(false);
    }

    /** The executor on which a possibly long-waiting read runs; it defaults to {@link #getExecutor()}. */
    protected Executor getLongPollExecutor() {
        return getExecutor();
    }

    /** Runnable handoff that lets reference executors report failures installing/restoring worker context. */
    protected final class LongPollTask implements Runnable {
        private final Runnable invocation;
        private final Consumer<Throwable> contextFailure;

        private LongPollTask(Runnable invocation, Consumer<Throwable> contextFailure) {
            this.invocation = invocation;
            this.contextFailure = contextFailure;
        }

        @Override
        public void run() {
            invocation.run();
        }

        public void contextFailed(Throwable failure) {
            contextFailure.accept(failure);
        }
    }

    @Override
    public void listTasks(org.a2aproject.sdk.grpc.ListTasksRequest request,
                         StreamObserver<org.a2aproject.sdk.grpc.ListTasksResponse> responseObserver) {
        try {
            String tenant = request.getTenant();
            ServerCallContext context = createCallContext(responseObserver, tenant);
            org.a2aproject.sdk.spec.ListTasksParams params = FromProto.listTasksParams(
                    request.toBuilder().setTenant(canonicalTenant(context)).build());
            rejectLegacyTimeline(params.timelineLength(), context);
            ListTasksResult result = getRequestHandler().onListTasks(params, context);
            ListTasksResult projected = new ListTasksResult(result.tasks().stream()
                    .map(task -> VersionedOutputProjector.projectTask(task, context.getVersionPolicy())).toList(),
                    result.totalSize(), result.pageSize(), result.nextPageToken());
            responseObserver.onNext(ToProto.listTasksResult(projected));
            responseObserver.onCompleted();
        } catch (TenantNotFoundException e) {
            handleTenantNotFound(responseObserver, e);
        } catch (A2AError e) {
            handleError(responseObserver, e);
        } catch (SecurityException e) {
            handleSecurityException(responseObserver, e);
        } catch (Throwable t) {
            handleInternalError(responseObserver, t);
        }
    }

    @Override
    public void cancelTask(org.a2aproject.sdk.grpc.CancelTaskRequest request,
                          StreamObserver<org.a2aproject.sdk.grpc.Task> responseObserver) {
        try {
            String tenant = request.getTenant();
            ServerCallContext context = createCallContext(responseObserver, tenant);
            CancelTaskParams params = FromProto.cancelTaskParams(
                    request.toBuilder().setTenant(canonicalTenant(context)).build());
            Task task = getRequestHandler().onCancelTask(params, context);
            if (task != null) {
                responseObserver.onNext(ToProto.task(VersionedOutputProjector.projectTask(task,
                        context.getVersionPolicy())));
                responseObserver.onCompleted();
            } else {
                handleError(responseObserver, new TaskNotFoundError());
            }
        } catch (TenantNotFoundException e) {
            handleTenantNotFound(responseObserver, e);
        } catch (A2AError e) {
            handleError(responseObserver, e);
        } catch (SecurityException e) {
            handleSecurityException(responseObserver, e);
        } catch (Throwable t) {
            handleInternalError(responseObserver, t);
        }
    }

    @Override
    public void createTaskPushNotificationConfig(org.a2aproject.sdk.grpc.TaskPushNotificationConfig request,
                                               StreamObserver<org.a2aproject.sdk.grpc.TaskPushNotificationConfig> responseObserver) {
        try {
            String tenant = request.getTenant();
            ServerCallContext context = createCallContext(responseObserver, tenant, PUSH_NOTIFICATIONS);
            TaskPushNotificationConfig config = FromProto.createTaskPushNotificationConfig(
                    request.toBuilder().setTenant(canonicalTenant(context)).build());
            rejectDeliveryVersion(config, context);
            TaskPushNotificationConfig responseConfig = getRequestHandler().onCreateTaskPushNotificationConfig(config, context);
            responseObserver.onNext(ToProto.taskPushNotificationConfig(
                    VersionedOutputProjector.projectConfig(responseConfig, context.getVersionPolicy())));
            responseObserver.onCompleted();
        } catch (TenantNotFoundException e) {
            handleTenantNotFound(responseObserver, e);
        } catch (A2AError e) {
            handleError(responseObserver, e);
        } catch (SecurityException e) {
            handleSecurityException(responseObserver, e);
        } catch (Throwable t) {
            handleInternalError(responseObserver, t);
        }
    }

    @Override
    public void getTaskPushNotificationConfig(org.a2aproject.sdk.grpc.GetTaskPushNotificationConfigRequest request,
                                            StreamObserver<org.a2aproject.sdk.grpc.TaskPushNotificationConfig> responseObserver) {
        try {
            String tenant = request.getTenant();
            ServerCallContext context = createCallContext(responseObserver, tenant, PUSH_NOTIFICATIONS);
            GetTaskPushNotificationConfigParams params = FromProto.getTaskPushNotificationConfigParams(
                    request.toBuilder().setTenant(canonicalTenant(context)).build());
            TaskPushNotificationConfig config = getRequestHandler().onGetTaskPushNotificationConfig(params, context);
            responseObserver.onNext(ToProto.taskPushNotificationConfig(
                    VersionedOutputProjector.projectConfig(config, context.getVersionPolicy())));
            responseObserver.onCompleted();
        } catch (TenantNotFoundException e) {
            handleTenantNotFound(responseObserver, e);
        } catch (A2AError e) {
            handleError(responseObserver, e);
        } catch (SecurityException e) {
            handleSecurityException(responseObserver, e);
        } catch (Throwable t) {
            handleInternalError(responseObserver, t);
        }
    }

    @Override
    public void listTaskPushNotificationConfigs(org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsRequest request,
                                             StreamObserver<org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsResponse> responseObserver) {
        try {
            String tenant = request.getTenant();
            ServerCallContext context = createCallContext(responseObserver, tenant, PUSH_NOTIFICATIONS);
            ListTaskPushNotificationConfigsParams params = FromProto.listTaskPushNotificationConfigsParams(
                    request.toBuilder().setTenant(canonicalTenant(context)).build());
            ListTaskPushNotificationConfigsResult result = getRequestHandler().onListTaskPushNotificationConfigs(params, context);
            ListTaskPushNotificationConfigsResult projected = new ListTaskPushNotificationConfigsResult(
                    result.configs().stream().map(config -> VersionedOutputProjector.projectConfig(config,
                            context.getVersionPolicy())).toList(), result.nextPageToken());
            org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsResponse response =
                    ToProto.listTaskPushNotificationConfigsResponse(projected);
            responseObserver.onNext(response);
            responseObserver.onCompleted();
        } catch (TenantNotFoundException e) {
            handleTenantNotFound(responseObserver, e);
        } catch (A2AError e) {
            handleError(responseObserver, e);
        } catch (SecurityException e) {
            handleSecurityException(responseObserver, e);
        } catch (Throwable t) {
            handleInternalError(responseObserver, t);
        }
    }

    /**
     * Handles a server streaming message send request.
     *
     * <p>This method processes a message send request with streaming response, where
     * the agent can emit multiple events (artifacts, status updates, messages) as the
     * task progresses.
     *
     * <p><b>Protocol Flow:</b>
     * <ol>
     *   <li>Verify streaming capability is enabled in agent card</li>
     *   <li>Validate A2A protocol version and extensions</li>
     *   <li>Convert protobuf request to domain {@link MessageSendParams}</li>
     *   <li>Invoke {@link org.a2aproject.sdk.server.requesthandlers.RequestHandler#onMessageSendStream}</li>
     *   <li>Subscribe to event publisher and stream responses</li>
     *   <li>Convert each domain event to protobuf {@link org.a2aproject.sdk.grpc.StreamResponse}</li>
     *   <li>Complete RPC when final event received or error occurs</li>
     * </ol>
     *
     * <p><b>Streaming Characteristics:</b>
     * <ul>
     *   <li>Server streaming RPC - server sends multiple responses</li>
     *   <li>Backpressure handled through reactive streams subscription</li>
     *   <li>Client disconnect detection via gRPC context cancellation</li>
     *   <li>Automatic cleanup when stream completes or errors</li>
     * </ul>
     *
     * <p><b>Error Handling:</b>
     * <ul>
     *   <li>Streaming not enabled → {@link org.a2aproject.sdk.spec.UnsupportedOperationError}</li>
     *   <li>Other {@link A2AError} → mapped to appropriate gRPC status code</li>
     *   <li>{@link SecurityException} → {@code UNAUTHENTICATED} or {@code PERMISSION_DENIED}</li>
     *   <li>{@link Throwable} → {@code INTERNAL} error</li>
     * </ul>
     *
     * @param request the gRPC message send request
     * @param responseObserver the gRPC response stream observer
     */
    @Override
    public void sendStreamingMessage(org.a2aproject.sdk.grpc.SendMessageRequest request,
                                     StreamObserver<org.a2aproject.sdk.grpc.StreamResponse> responseObserver) {
        try {
            String tenant = request.getTenant();
            ServerCallContext context = createCallContext(responseObserver, tenant, STREAMING);
            installForkedContextWrapper(context);
            org.a2aproject.sdk.grpc.SendMessageRequest canonicalRequest =
                    request.toBuilder().setTenant(canonicalTenant(context)).build();
            Flow.Publisher<StreamingEventKind> publisher;
            if (context.getVersionPolicy().supportsPhase2Output()) {
                SendInputParams params = FromProto.sendInputParams(canonicalRequest);
                Message message = params.message();
                if (message != null) {
                    InputModeValidator.validate(message, Objects.requireNonNull(context.getEffectiveAgentCard()).card());
                }
                String taskId = params.message() != null ? params.message().taskId() : params.artifactUpdates().get(0).taskId();
                getRequestHandler().authorizeTaskAccess(taskId, context, TaskOperation.MESSAGE_SEND_STREAM);
                publisher = getRequestHandler().onSendInputStream(params, context);
            } else {
                if (context.getVersionPolicy() == ServerVersionPolicy.V1_0) {
                    rejectVersion10AdvancedInput(FromProto.sendInputParams(canonicalRequest));
                }
                MessageSendParams params = FromProto.messageSendParams(canonicalRequest);
                InputModeValidator.validate(params.message(), Objects.requireNonNull(context.getEffectiveAgentCard()).card());
                publisher = getRequestHandler().onMessageSendStream(params, context);
            }
            convertToStreamResponse(VersionedOutputProjector.projectStream(publisher, context.getVersionPolicy()),
                    responseObserver, context);
        } catch (TenantNotFoundException e) {
            handleTenantNotFound(responseObserver, e);
        } catch (A2AError e) {
            handleError(responseObserver, e);
        } catch (SecurityException e) {
            handleSecurityException(responseObserver, e);
        } catch (Throwable t) {
            handleInternalError(responseObserver, t);
        }
    }

    @Override
    public StreamObserver<org.a2aproject.sdk.grpc.StreamRequest> sendLiveMessage(
            StreamObserver<org.a2aproject.sdk.grpc.StreamResponse> responseObserver) {
        if (!isLiveFixtureEnabled()) {
            responseObserver.onError(Status.UNIMPLEMENTED
                    .withDescription("The live gRPC fixture is not enabled")
                    .asRuntimeException());
            return new StreamObserver<>() {
                @Override
                public void onNext(org.a2aproject.sdk.grpc.StreamRequest value) {
                }

                @Override
                public void onError(Throwable throwable) {
                }

                @Override
                public void onCompleted() {
                }
            };
        }
        if (!(responseObserver instanceof ServerCallStreamObserver<?>)) {
            responseObserver.onError(Status.FAILED_PRECONDITION
                    .withDescription("Live gRPC requires a server call observer")
                    .asRuntimeException());
            return new StreamObserver<>() {
                @Override
                public void onNext(org.a2aproject.sdk.grpc.StreamRequest value) {
                }

                @Override
                public void onError(Throwable throwable) {
                }

                @Override
                public void onCompleted() {
                }
            };
        }
        @SuppressWarnings("unchecked")
        ServerCallStreamObserver<StreamResponse> callObserver =
                (ServerCallStreamObserver<StreamResponse>) responseObserver;
        String ingressVersion = getVersionFromContext();
        if (ingressVersion == null || !ProtocolVersions.V1_1.equals(ingressVersion.trim())) {
            responseObserver.onError(Status.UNIMPLEMENTED
                    .withDescription("The live gRPC fixture requires explicit A2A-Version 1.1 metadata")
                    .asRuntimeException());
            return new StreamObserver<>() {
                @Override
                public void onNext(org.a2aproject.sdk.grpc.StreamRequest value) {
                }

                @Override
                public void onError(Throwable throwable) {
                }

                @Override
                public void onCompleted() {
                }
            };
        }

        LiveGrpcCall liveCall = new LiveGrpcCall(callObserver);
        callObserver.setOnCancelHandler(liveCall::cancel);
        callObserver.setOnReadyHandler(liveCall::ready);
        callObserver.disableAutoInboundFlowControl();
        AutoCloseable admission;
        try {
            admission = admitLiveFixtureCall();
            if (admission == null) {
                throw new RejectedExecutionException("Live gRPC call capacity is unavailable");
            }
        } catch (RejectedExecutionException e) {
            responseObserver.onError(Status.RESOURCE_EXHAUSTED
                    .withDescription("Live gRPC call capacity is full")
                    .asRuntimeException());
            return new StreamObserver<>() {
                @Override
                public void onNext(org.a2aproject.sdk.grpc.StreamRequest value) {
                }

                @Override
                public void onError(Throwable throwable) {
                }

                @Override
                public void onCompleted() {
                }
            };
        } catch (RuntimeException e) {
            if (!callObserver.isCancelled()) {
                responseObserver.onError(Status.INTERNAL
                        .withDescription("Could not retain live gRPC request context")
                        .asRuntimeException());
            }
            return new StreamObserver<>() {
                @Override
                public void onNext(org.a2aproject.sdk.grpc.StreamRequest value) {
                }

                @Override
                public void onError(Throwable throwable) {
                }

                @Override
                public void onCompleted() {
                }
            };
        }
        liveCall.admitted(admission);
        return liveCall;
    }

    @Override
    public void subscribeToTask(org.a2aproject.sdk.grpc.SubscribeToTaskRequest request,
                                 StreamObserver<org.a2aproject.sdk.grpc.StreamResponse> responseObserver) {
        try {
            String tenant = request.getTenant();
            ServerCallContext context = createCallContext(responseObserver, tenant, STREAMING);
            installForkedContextWrapper(context);
            org.a2aproject.sdk.grpc.SubscribeToTaskRequest canonicalRequest =
                    request.toBuilder().setTenant(canonicalTenant(context)).build();
            Flow.Publisher<StreamingEventKind> publisher;
            if (context.getVersionPolicy().supportsPhase2Output()) {
                ObserveTaskParams params = FromProto.observeTaskParams(canonicalRequest);
                if (params.lastSeenGeneration() != null && params.lastSeenGeneration() < 0) {
                    throw new InvalidParamsError("lastSeenGeneration must be non-negative");
                }
                getRequestHandler().authorizeTaskAccess(params.id(), context, TaskOperation.SUBSCRIBE_TO_TASK);
                publisher = getRequestHandler().onObserveTask(params, context);
            } else {
                if (context.getVersionPolicy() == ServerVersionPolicy.V1_0
                        && canonicalRequest.hasLastSeenGeneration()) {
                    throw new UnsupportedOperationError();
                }
                TaskIdParams params = FromProto.taskIdParams(canonicalRequest);
                publisher = getRequestHandler().onSubscribeToTask(params, context);
            }
            convertToStreamResponse(VersionedOutputProjector.projectStream(publisher, context.getVersionPolicy()),
                    responseObserver, context);
        } catch (TenantNotFoundException e) {
            handleTenantNotFound(responseObserver, e);
        } catch (A2AError e) {
            handleError(responseObserver, e);
        } catch (SecurityException e) {
            handleSecurityException(responseObserver, e);
        } catch (Throwable t) {
            handleInternalError(responseObserver, t);
        }
    }

    /**
     * Converts a reactive stream of domain events to gRPC streaming responses.
     *
     * <p>This method subscribes to the event publisher and converts each domain event
     * to a protobuf {@link StreamResponse}, handling backpressure through the reactive
     * streams subscription and detecting client disconnections.
     *
     * <p><b>Backpressure Handling:</b>
     * <ol>
     *   <li>Request 1 event from upstream</li>
     *   <li>Send event to gRPC response observer</li>
     *   <li>Wait for send completion</li>
     *   <li>Request next event (backpressure)</li>
     * </ol>
     *
     * <p><b>Disconnect Detection:</b>
     * <p>When the gRPC client disconnects:
     * <ol>
     *   <li>gRPC Context cancellation listener fires</li>
     *   <li>Invokes {@link ServerCallContext#invokeEventConsumerCancelCallback()}</li>
     *   <li>Cancels upstream subscription</li>
     *   <li>Stops event polling</li>
     * </ol>
     *
     * <p><b>Final Event Detection:</b>
     * <p>The stream completes automatically when a final task status is received:
     * <ul>
     *   <li>{@code TASK_STATE_COMPLETED}</li>
     *   <li>{@code TASK_STATE_CANCELED}</li>
     *   <li>{@code TASK_STATE_FAILED}</li>
     *   <li>{@code TASK_STATE_REJECTED}</li>
     * </ul>
     *
     * @param publisher the reactive publisher of streaming events
     * @param responseObserver the gRPC response stream observer
     * @param context the server call context for disconnect detection
     */
    private void convertToStreamResponse(Flow.Publisher<StreamingEventKind> publisher,
                                         StreamObserver<org.a2aproject.sdk.grpc.StreamResponse> responseObserver,
                                         ServerCallContext context) {
        // Some servers (the Quarkus reference server) never cancel the gRPC Context on a client disconnect, but always
        // signal it through the call observer. The handler must be registered while the service method is still
        // running, i.e. before the asynchronous subscription below, so the upstream is bound lazily.
        AtomicBoolean clientCancelled = new AtomicBoolean();
        AtomicReference<Flow.Subscription> upstream = new AtomicReference<>();
        if (responseObserver instanceof ServerCallStreamObserver<?> callObserver) {
            Runnable onClientCancel = () -> {
                clientCancelled.set(true);
                context.invokeEventConsumerCancelCallback();
                Flow.Subscription current = upstream.get();
                if (current != null) {
                    current.cancel();
                }
            };
            callObserver.setOnCancelHandler(onClientCancel);
            // A cancel that arrived while the service method was still running (the reference server offloads it to
            // a worker) is never replayed to a handler registered afterwards.
            if (callObserver.isCancelled()) {
                onClientCancel.run();
            }
        }
        CompletableFuture.runAsync(() -> {
            publisher.subscribe(new Flow.Subscriber<StreamingEventKind>() {
                private  Flow.@Nullable Subscription subscription;
                private final AtomicBoolean completed = new AtomicBoolean(false);

                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    this.subscription = subscription;
                    upstream.set(subscription);
                    if (clientCancelled.get()) {
                        subscription.cancel();
                        return;
                    }
                    if (this.subscription != null) {
                        this.subscription.request(1);
                    }

                    // Detect gRPC client disconnect and call EventConsumer.cancel() directly
                    // This stops the polling loop without relying on subscription cancellation propagation
                    Context grpcContext = Context.current();
                    grpcContext.addListener(new Context.CancellationListener() {
                        @Override
                        public void cancelled(Context ctx) {
                            LOGGER.fine(() -> "gRPC call cancelled by client, calling EventConsumer.cancel() to stop polling loop");
                            context.invokeEventConsumerCancelCallback();
                            subscription.cancel();
                        }
                    }, getExecutor());

                    // Notify tests that we are subscribed
                    Runnable runnable = streamingSubscribedRunnable;
                    if (runnable != null) {
                        runnable.run();
                    }
                }

                @Override
                public void onNext(StreamingEventKind event) {
                    StreamResponse response = ToProto.streamResponse(event);
                    responseObserver.onNext(response);
                    if (response.hasStatusUpdate()) {
                        org.a2aproject.sdk.grpc.TaskState state = response.getStatusUpdate().getStatus().getState();
                        boolean isFinal = state == org.a2aproject.sdk.grpc.TaskState.TASK_STATE_CANCELED
                                || state == org.a2aproject.sdk.grpc.TaskState.TASK_STATE_COMPLETED
                                || state == org.a2aproject.sdk.grpc.TaskState.TASK_STATE_FAILED
                                || state == org.a2aproject.sdk.grpc.TaskState.TASK_STATE_REJECTED;
                        if (isFinal) {
                            // Cancel subscription to prevent onComplete() from being called after we close the stream
                            if (this.subscription != null) {
                                subscription.cancel();
                            }
                            completeStream();
                        } else {
                            if (this.subscription != null) {
                                subscription.request(1);
                            }
                        }
                    } else {
                        if (this.subscription != null) {
                            this.subscription.request(1);
                        }
                    }
                }

                @Override
                public void onError(Throwable throwable) {
                    // Cancel upstream to stop EventConsumer when error occurs
                    if (this.subscription != null) {
                        subscription.cancel();
                     }
                    if (throwable instanceof A2AError jsonrpcError) {
                        handleError(responseObserver, jsonrpcError, context.getVersionPolicy());
                    } else {
                        handleInternalError(responseObserver, throwable);
                    }
                    // handleError/handleInternalError already terminate the call: mark it so completeStream is a no-op.
                    completed.set(true);
                }

                @Override
                public void onComplete() {
                    completeStream();
                }

                private void completeStream() {
                    // Atomically check and set - only the first caller will proceed
                    if (completed.compareAndSet(false, true)) {
                        responseObserver.onCompleted();
                    }
                }
            });
        }, getExecutor());
    }

    @Override
    public void getExtendedAgentCard(org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest request,
                           StreamObserver<org.a2aproject.sdk.grpc.AgentCard> responseObserver) {
        try {
            String tenant = request.getTenant();
            Utils.validateTenant(tenant);
            ServerCallContext context = createCallContext(responseObserver, tenant, EXTENDED_CARD);
            AgentCardResolver resolver = getAgentCardResolver();
            String normalizedTenant = Objects.requireNonNull(context.getEffectiveAgentCard()).tenant();
            AgentCard extendedAgentCard = resolver.resolveExtendedDiscoveryCard(normalizedTenant);
            if (extendedAgentCard != null) {
                responseObserver.onNext(ToProto.agentCard(extendedAgentCard));
                responseObserver.onCompleted();
            } else {
                handleError(responseObserver, new ExtendedAgentCardNotConfiguredError(null, "Extended agent card not configured", null));
            }
        } catch (TenantNotFoundException e) {
            handleTenantNotFound(responseObserver, e);
        } catch (A2AError e) {
            handleError(responseObserver, e);
        } catch (Throwable t) {
            handleInternalError(responseObserver, t);
        }
    }

    @Override
    public void deleteTaskPushNotificationConfig(org.a2aproject.sdk.grpc.DeleteTaskPushNotificationConfigRequest request,
                                               StreamObserver<Empty> responseObserver) {
        try {
            String tenant = request.getTenant();
            ServerCallContext context = createCallContext(responseObserver, tenant, PUSH_NOTIFICATIONS);
            DeleteTaskPushNotificationConfigParams params = FromProto.deleteTaskPushNotificationConfigParams(
                    request.toBuilder().setTenant(canonicalTenant(context)).build());
            getRequestHandler().onDeleteTaskPushNotificationConfig(params, context);
            responseObserver.onNext(Empty.getDefaultInstance());
            responseObserver.onCompleted();
        } catch (TenantNotFoundException e) {
            handleTenantNotFound(responseObserver, e);
        } catch (A2AError e) {
            handleError(responseObserver, e);
        } catch (SecurityException e) {
            handleSecurityException(responseObserver, e);
        } catch (Throwable t) {
            handleInternalError(responseObserver, t);
        }
    }

    /**
     * Creates a {@link ServerCallContext} from the current gRPC request context.
     *
     * <p>This method extracts authentication, metadata, and A2A protocol information
     * from the gRPC context and packages them into a context object for use by the
     * request handler and agent executor.
     *
     * <p><b>Default Context Creation:</b>
     * <p>If no {@link CallContextFactory} is provided, creates a context with:
     * <ul>
     *   <li>User authentication (defaults to {@link UnauthenticatedUser})</li>
     *   <li>Transport protocol ({@link TransportProtocol#GRPC})</li>
     *   <li>gRPC response observer for streaming</li>
     *   <li>gRPC context and metadata (equivalent to Python's ServicerContext)</li>
     *   <li>HTTP headers extracted from metadata</li>
     *   <li>gRPC method name</li>
     *   <li>Peer information (client connection details)</li>
     *   <li>A2A protocol version from {@code A2A-Version} header (via context)</li>
     *   <li>Required extensions from {@code A2A-Extensions} header (via context)</li>
     * </ul>
     *
     * <p><b>Custom Context Creation:</b>
     * <p>If a {@link CallContextFactory} bean is present, delegates to
     * {@link CallContextFactory#create(StreamObserver)} for custom context creation.
     *
     * <p><b>Context Information:</b>
     * <p>The gRPC context information is populated by server interceptors (typically
     * {@code A2AExtensionsInterceptor}) that capture request metadata before service
     * methods are invoked.
     *
     * @param <V> the response type for the gRPC method
     * @param responseObserver the gRPC response stream observer
     * @return the server call context
     * @see CallContextFactory
     * @see org.a2aproject.sdk.transport.grpc.context.GrpcContextKeys
     */
    private static void rejectVersion10AdvancedInput(SendInputParams params) throws UnsupportedOperationError {
        if (!params.artifactUpdates().isEmpty() || hasAdvancedConfiguration(params)) {
            throw new UnsupportedOperationError();
        }
    }

    private static boolean hasAdvancedConfiguration(SendInputParams params) {
        return params.configuration() != null
                && (params.configuration().ifGenerationMatch() != null
                        || params.configuration().timelineLength() != null
                        || params.configuration().taskPushNotificationConfig() != null
                                && params.configuration().taskPushNotificationConfig().protocolVersion() != null);
    }

    private static void rejectLegacyTimeline(@Nullable Integer timelineLength, ServerCallContext context)
            throws UnsupportedOperationError {
        if (timelineLength != null && context.getVersionPolicy() != ServerVersionPolicy.V1_1) {
            throw new UnsupportedOperationError();
        }
    }

    private static void rejectUnsupportedQuery(TaskQueryParams params, ServerCallContext context) throws A2AError {
        rejectLegacyTimeline(params.timelineLength(), context);
        if (params.currentGeneration() != null && params.currentGeneration() < 0) {
            throw new InvalidParamsError("currentGeneration must be non-negative");
        }
        if (params.currentGeneration() != null && context.getVersionPolicy() != ServerVersionPolicy.V1_1) {
            throw new UnsupportedOperationError();
        }
    }

    private static void rejectDeliveryVersion(TaskPushNotificationConfig config, ServerCallContext context)
            throws UnsupportedOperationError {
        if (config.protocolVersion() != null && context.getVersionPolicy() != ServerVersionPolicy.V1_1) {
            throw new UnsupportedOperationError();
        }
    }

    private <V> ServerCallContext createRawCallContext(StreamObserver<V> responseObserver) {
        CallContextFactory factory = getCallContextFactory();
        ServerCallContext context;
        if (factory == null) {
            // Default implementation when no custom CallContextFactory is provided
            // This handles both CDI injection scenarios and test scenarios where callContextFactory is null
            User user = UnauthenticatedUser.INSTANCE;
            Map<String, Object> state = new HashMap<>();
            state.put(TRANSPORT_KEY, TransportProtocol.GRPC);

            // Enhanced gRPC context access - equivalent to Python's grpc.aio.ServicerContext
            // The A2AExtensionsInterceptor captures ServerCall + Metadata and stores them in gRPC Context
            // This provides proper equivalence to Python's ServicerContext for metadata access
            // Note: StreamObserver is still stored for response handling
            state.put("grpc_response_observer", responseObserver);
            
            // Add rich gRPC context information if available (set by interceptor)
            // This provides equivalent functionality to Python's grpc.aio.ServicerContext
            try {
                Context currentContext = Context.current();
                if (currentContext != null) {
                    state.put("grpc_context", currentContext);
                    
                    // Add specific context information for easy access
                    io.grpc.Metadata grpcMetadata = GrpcContextKeys.METADATA_KEY.get(currentContext);
                    if (grpcMetadata != null) {
                        state.put("grpc_metadata", grpcMetadata);
                        Map<String, String> headers = new HashMap<>();
                        for (String key : grpcMetadata.keys()) {
                            headers.put(key, grpcMetadata.get(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER)));
                        }
                        state.put("headers", headers);
                    }
                    String methodName = GrpcContextKeys.GRPC_METHOD_NAME_KEY.get(currentContext);
                    if (methodName != null) {
                        state.put("grpc_method_name", methodName);
                    }
                    
                    String peerInfo = GrpcContextKeys.PEER_INFO_KEY.get(currentContext);
                    if (peerInfo != null) {
                        state.put("grpc_peer_info", peerInfo);
                    }
                }
            } catch (Exception e) {
                // Context not available - continue without it
                LOGGER.fine(() -> "Error getting data from current context" + e);
            }
            
            // Extract requested protocol version from gRPC context (set by interceptor)
            // Missing metadata retains the protocol default 0.3, regardless of service name.
            String requestedVersion = getVersionFromContext();

            // Extract requested extensions from gRPC context (set by interceptor)
            Set<String> requestedExtensions = new HashSet<>();
            String extensionsHeader = getExtensionsFromContext();
            if (extensionsHeader != null) {
                requestedExtensions = A2AExtensions.getRequestedExtensions(List.of(extensionsHeader));
            }

            context = new ServerCallContext(user, state, requestedExtensions, requestedVersion);
        } else {
            // TODO: CallContextFactory interface expects ServerCall + Metadata, but we only have StreamObserver
            // This is another manifestation of the architectural limitation mentioned above
            context = factory.create(responseObserver); // Fall back to basic create() method for now
        }

        return context;
    }

    private <V> ServerCallContext createCallContext(StreamObserver<V> responseObserver, @Nullable String tenant) {
        ServerCallContext context = createRegisteredCallContext(responseObserver, tenant);
        getRequestPolicy().preflight(
                tenant, context, transportValidator, AgentCardOperation.none());
        return context;
    }

    private <V> ServerCallContext createCallContext(StreamObserver<V> responseObserver, @Nullable String tenant,
            AgentCardOperation operation) {
        AgentCardRequestPolicy policy = getRequestPolicy();
        InterfaceRegistration registration = getInterfaceRegistration(tenant);
        ServerCallContext context = registration == null ? null
                : createRegisteredCallContext(responseObserver, tenant, registration);
        AgentCard card = policy.resolveAndValidateCapability(tenant, transportValidator, operation);
        if (context == null) {
            context = createRawCallContext(responseObserver);
        }
        policy.validateContextAndAttach(card, tenant, context);
        return context;
    }

    /** Optional explicit registration for this configured gRPC server endpoint. */
    protected @Nullable InterfaceRegistration getInterfaceRegistration(@Nullable String tenant) {
        return null;
    }

    /** The generated live RPC is disabled unless a reference fixture explicitly opts in. */
    protected boolean isLiveFixtureEnabled() {
        return false;
    }

    /** Configured address of the opted-in live listener. */
    protected String getLiveFixtureEndpoint() {
        return "";
    }

    /** Fixture-scoped registration lookup. */
    protected @Nullable InterfaceRegistration getLiveFixtureRegistration(@Nullable String tenant) {
        return null;
    }

    /** Effective card used only by the private duplex fixture route. */
    protected @Nullable AgentCard getLiveFixtureAgentCard(@Nullable String tenant,
            InterfaceRegistration registration) {
        return null;
    }

    /** Acquires the active-call slot before any live callback is handed to a worker. */
    protected @Nullable AutoCloseable admitLiveFixtureCall() {
        return null;
    }

    /** Runs one serialized live callback with the request's propagated contexts. */
    protected void executeLiveFixtureControl(AutoCloseable admission, Runnable callback, Runnable skipped) {
        throw new UnsupportedOperationException("Live fixture control lane is not installed");
    }

    protected void releaseLiveFixtureCall(AutoCloseable admission) {
        try {
            admission.close();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Could not release live fixture admission", e);
        }
    }

    private <V> ServerCallContext createLiveFixtureCallContext(StreamObserver<V> responseObserver,
            @Nullable String tenant, InterfaceRegistration registration) {
        String ingressVersion = getVersionFromContext();
        if (ingressVersion == null || !ProtocolVersions.V1_1.equals(ingressVersion.trim())) {
            throw new VersionNotSupportedError(null,
                    "The live gRPC fixture requires explicit A2A-Version 1.1 metadata", null);
        }
        String normalizedTenant = AgentCardResolver.normalizeTenantForResolution(tenant);
        String endpoint = getLiveFixtureEndpoint();
        if (!InterfaceExposurePolicy.matches(registration,
                new org.a2aproject.sdk.spec.AgentInterface(registration.binding().asString(), endpoint,
                        normalizedTenant, ProtocolVersions.V1_1), endpoint, normalizedTenant, ProtocolVersions.V1_1)
                || registration.binding() != TransportProtocol.GRPC
                || !registration.versions().contains(ProtocolVersions.V1_1)) {
            throw new VersionNotSupportedError(null,
                    "No exact live gRPC fixture registration for (GRPC, " + endpoint + ", "
                            + normalizedTenant + ", 1.1)", null);
        }
        ServerCallContext context = createRegisteredCallContext(responseObserver, normalizedTenant, registration);
        AgentCard card = getLiveFixtureAgentCard(normalizedTenant, registration);
        if (card == null) {
            throw new VersionNotSupportedError(null, "No private live gRPC fixture card is configured", null);
        }
        getRequestPolicy().validateContextAndAttach(card, normalizedTenant, context);
        if (!STREAMING.capability().test(card)) {
            throw STREAMING.capabilityFailure().get();
        }
        return context;
    }

    private <V> ServerCallContext createRegisteredCallContext(StreamObserver<V> responseObserver,
            @Nullable String tenant) {
        return createRegisteredCallContext(responseObserver, tenant, getInterfaceRegistration(tenant));
    }

    private <V> ServerCallContext createRegisteredCallContext(StreamObserver<V> responseObserver,
            @Nullable String tenant, @Nullable InterfaceRegistration registration) {
        ServerCallContext context = createRawCallContext(responseObserver);
        if (registration != null) {
            if (registration.binding() != TransportProtocol.GRPC
                    || !Objects.equals(registration.tenant(), AgentCardResolver.normalizeTenantForResolution(tenant))) {
                throw new VersionNotSupportedError(null, "No provisioned interface for this gRPC binding and tenant", null);
            }
            String inboundVersion = ServerVersionPolicy.resolveVersion(getVersionFromContext());
            if (!inboundVersion.equals(ServerVersionPolicy.resolveVersion(context.getRequestedProtocolVersion()))) {
                throw new InvalidParamsError("Call context cannot override the requested protocol version");
            }
            ServerVersionPolicy selected = registration.select(inboundVersion);
            if (selected == ServerVersionPolicy.V0_3) {
                throw new VersionNotSupportedError(null,
                        "The shared lf.a2a.v1 service cannot provide the separate a2a.v1 0.3 contract", null);
            }
            context.getState().put(TRANSPORT_KEY, TransportProtocol.GRPC);
            context.attachInterfaceRegistration(registration);
        }
        return context;
    }

    private static String canonicalTenant(ServerCallContext context) {
        String tenant = Objects.requireNonNull(context.getEffectiveAgentCard()).tenant();
        return tenant == null ? "" : tenant;
    }

    /**
     * Forks the current gRPC context and installs it as an execution wrapper on the
     * server call context. This isolates agent outbound calls from the inbound call's
     * cancellation signal.
     */
    private void installForkedContextWrapper(ServerCallContext context) {
        Context forked = Context.current().fork();
        context.getState().put(ServerCallContext.EXECUTION_WRAPPER_KEY,
                (java.util.function.UnaryOperator<Runnable>) (runnable -> () -> {
                    Context prev = forked.attach();
                    try {
                        runnable.run();
                    } finally {
                        forked.detach(prev);
                    }
                }));
    }

    /**
     * Handles A2A protocol errors by mapping them to appropriate gRPC status codes.
     *
     * <p>This method converts domain-specific A2A errors to gRPC status codes with
     * descriptive error messages, allowing clients to understand and handle errors
     * appropriately.
     *
     * <p><b>Error Mappings:</b>
     * <ul>
     *   <li>{@link InvalidRequestError} → {@code INVALID_ARGUMENT}</li>
     *   <li>{@link MethodNotFoundError} → {@code NOT_FOUND}</li>
     *   <li>{@link InvalidParamsError} → {@code INVALID_ARGUMENT}</li>
     *   <li>{@link InternalError} → {@code INTERNAL}</li>
     *   <li>{@link TaskNotFoundError} → {@code NOT_FOUND}</li>
     *   <li>{@link TaskNotCancelableError} → {@code FAILED_PRECONDITION}</li>
     *   <li>{@link PushNotificationNotSupportedError} → {@code UNIMPLEMENTED}</li>
     *   <li>{@link UnsupportedOperationError} → {@code UNIMPLEMENTED}</li>
     *   <li>{@link JSONParseError} → {@code INTERNAL}</li>
     *   <li>{@link ContentTypeNotSupportedError} → {@code INVALID_ARGUMENT}</li>
     *   <li>{@link InvalidAgentResponseError} → {@code INTERNAL}</li>
     *   <li>{@link ExtendedAgentCardNotConfiguredError} → {@code FAILED_PRECONDITION}</li>
     *   <li>{@link ExtensionSupportRequiredError} → {@code FAILED_PRECONDITION}</li>
     *   <li>{@link VersionNotSupportedError} → {@code UNIMPLEMENTED}</li>
     *   <li>Unknown errors → {@code UNKNOWN}</li>
     * </ul>
     *
     * @param <V> the response type for the gRPC method
     * @param responseObserver the gRPC response stream observer
     * @param error the A2A protocol error
     */
    private <V> void handleError(StreamObserver<V> responseObserver, A2AError error) {
        handleError(responseObserver, error, ServerVersionPolicy.forRequest(getVersionFromContext()));
    }

    private <V> void handleError(StreamObserver<V> responseObserver, A2AError error, ServerVersionPolicy policy) {
        A2AErrorCodes errorCode = A2AErrorCodes.fromCode(error.getCode());
        String grpcStatusName = policy.grpcStatus(error.getCode());
        String reason = errorCode != null ? errorCode.name() : "UNKNOWN";
        int grpcCode = Status.Code.valueOf(grpcStatusName).value();

        com.google.rpc.ErrorInfo.Builder errorInfoBuilder = com.google.rpc.ErrorInfo.newBuilder()
                .setReason(reason)
                .setDomain("a2a-protocol.org");
        if (!error.getDetails().isEmpty()) {
            error.getDetails().forEach((k, v) ->
                    errorInfoBuilder.putMetadata(k, v instanceof String s ? s : JsonUtil.OBJECT_MAPPER.toJson(v)));
        }

        com.google.rpc.Status rpcStatus = com.google.rpc.Status.newBuilder()
                .setCode(grpcCode)
                .setMessage(error.getMessage() != null ? error.getMessage() : "")
                .addDetails(com.google.protobuf.Any.pack(errorInfoBuilder.build()))
                .build();

        responseObserver.onError(StatusProto.toStatusRuntimeException(rpcStatus));
    }

    /**
     * Handles security-related exceptions by mapping them to gRPC authentication/authorization errors.
     *
     * <p>This method attempts to detect the type of security exception based on the exception
     * class name and maps it to the appropriate gRPC status code.
     *
     * <p><b>Error Detection:</b>
     * <ul>
     *   <li>Unauthorized/Unauthenticated/Authentication exceptions → {@code UNAUTHENTICATED}</li>
     *   <li>Forbidden/AccessDenied/Authorization exceptions → {@code PERMISSION_DENIED}</li>
     *   <li>Other SecurityException → {@code PERMISSION_DENIED} (default)</li>
     * </ul>
     *
     * @param <V> the response type for the gRPC method
     * @param responseObserver the gRPC response stream observer
     * @param e the security exception
     */
    private <V> void handleSecurityException(StreamObserver<V> responseObserver, SecurityException e) {
        Status status;
        String description;

        String exceptionClassName = e.getClass().getName();

        // Attempt to detect common authentication and authorization related exceptions
        if (exceptionClassName.contains("Unauthorized") ||
            exceptionClassName.contains("Unauthenticated") ||
            exceptionClassName.contains("Authentication")) {
            status = Status.UNAUTHENTICATED;
            description = A2AErrorMessages.AUTHENTICATION_FAILED;
        } else if (exceptionClassName.contains("Forbidden") ||
                 exceptionClassName.contains("AccessDenied") ||
                 exceptionClassName.contains("Authorization")) {
            status = Status.PERMISSION_DENIED;
            description = A2AErrorMessages.AUTHORIZATION_FAILED;
        } else {
            // If the security exception type cannot be detected, default to PERMISSION_DENIED
            status = Status.PERMISSION_DENIED;
            description = "Authorization failed: " + (e.getMessage() != null ? e.getMessage() : "Access denied");
        }

        responseObserver.onError(status.withDescription(description).asRuntimeException());
    }

    private <V> void handleInternalError(StreamObserver<V> responseObserver, Throwable t) {
        // Log the full exception server-side but send only a generic message to the client:
        // leaking internal exception messages can expose file paths, library
        // names, and other implementation details that aid server fingerprinting (CWE-209).
        LOGGER.log(Level.SEVERE, "Internal error while processing gRPC request", t);
        handleError(responseObserver, new InternalError("Internal error"));
    }


    /** Creates a resolver using this handler's overridable card sources and router. */
    protected AgentCardResolver createAgentCardResolver() {
        return AgentCardResolver.of(this::getAgentCard, this::getExtendedAgentCard, getAgentCardRouter());
    }

    private AgentCardRequestPolicy getRequestPolicy() {
        AgentCardRequestPolicy policy = requestPolicy;
        if (policy == null) {
            synchronized (this) {
                policy = requestPolicy;
                if (policy == null) {
                    agentCardResolver = createAgentCardResolver();
                    policy = new AgentCardRequestPolicy(agentCardResolver);
                    requestPolicy = policy;
                }
            }
        }
        return policy;
    }

    private AgentCardResolver getAgentCardResolver() {
        getRequestPolicy();
        return Objects.requireNonNull(agentCardResolver);
    }

    private <V> void handleTenantNotFound(StreamObserver<V> responseObserver, TenantNotFoundException e) {
        responseObserver.onError(Status.NOT_FOUND.withDescription(e.getResponseMessage()).asRuntimeException());
    }

    private void validateTransportConfigurationWithCorrectClassLoader(AgentCard agentCard) {
        ClassLoader originalTccl = Thread.currentThread().getContextClassLoader();
        ClassLoader deploymentCl = getDeploymentClassLoader();
        boolean switchCl = deploymentCl != null && deploymentCl != originalTccl;

        try {
            if (switchCl) {
                // Set TCCL to the classloader that loaded this class, which should have access
                // to the deployment classpath containing META-INF/services files
                Thread.currentThread().setContextClassLoader(deploymentCl);
            }
            AgentCardValidator.validateTransportConfiguration(agentCard);
        } finally {
            if (switchCl) {
                Thread.currentThread().setContextClassLoader(originalTccl);
            }
        }
    }

    /**
     * Returns the deployment classloader for this handler.
     *
     * <p>Used for transport configuration validation with proper classloader context.
     *
     * @return the deployment classloader
     */
    protected ClassLoader getDeploymentClassLoader() {
        return this.getClass().getClassLoader();
    }

    /**
     * Sets a callback to be invoked when streaming subscription starts.
     *
     * <p>This is a testing hook used to synchronize test execution with streaming setup.
     * In production, this remains null.
     *
     * @param runnable the callback to invoke on subscription
     */
    public static void setStreamingSubscribedRunnable(Runnable runnable) {
        streamingSubscribedRunnable = runnable;
    }

    /**
     * Returns the request handler instance for processing A2A protocol requests.
     *
     * @return the request handler
     */
    protected abstract RequestHandler getRequestHandler();

    /**
     * Returns the public agent card defining the agent's capabilities and metadata,
     * or {@code null} if no public agent card is configured.
     *
     * @return the agent card, or {@code null} if not configured
     */
    protected abstract @Nullable AgentCard getAgentCard();

    /**
     * Returns the extended agent card with additional capabilities, or null if not configured.
     *
     * @return the extended agent card, or null if not available
     */
    protected abstract AgentCard getExtendedAgentCard();

    /**
     * Returns the custom call context factory, or null to use default context creation.
     *
     * @return the call context factory, or null for default behavior
     */
    protected abstract CallContextFactory getCallContextFactory();

    /**
     * Returns the executor for running async operations (streaming subscriptions, etc.).
     *
     * @return the executor
     */
    protected abstract Executor getExecutor();

    /**
     * Returns the optional agent card router for tenant-based resolution, or {@code null}.
     * Subclasses may override to provide a router implementation.
     *
     * @return the agent card router, or {@code null} if multitenancy is not configured
     */
    protected @Nullable AgentCardRouter getAgentCardRouter() {
        return null;
    }

    /**
     * Attempts to extract the A2A-Version header from the current gRPC context.
     * This will only work if a server interceptor has been configured to capture
     * the metadata and store it in the context.
     *
     * @return the version header value, or null if not available
     */
    private @Nullable String getVersionFromContext() {
        try {
            return GrpcContextKeys.VERSION_HEADER_KEY.get();
        } catch (Exception e) {
            // Context not available or key not set
            return null;
        }
    }

    /**
     * Attempts to extract the A2A-Extensions header from the current gRPC context.
     * This will only work if a server interceptor has been configured to capture
     * the metadata and store it in the context.
     *
     * @return the extensions header value, or null if not available
     */
    private @Nullable String getExtensionsFromContext() {
        try {
            return GrpcContextKeys.EXTENSIONS_HEADER_KEY.get();
        } catch (Exception e) {
            // Context not available or key not set
            return null;
        }
    }

    /**
     * Utility methods for accessing gRPC context information.
     * These provide equivalent functionality to Python's grpc.aio.ServicerContext methods.
     */
    
    /**
     * Generic helper method to safely access gRPC context values.
     * 
     * @param key the context key to retrieve
     * @return the context value, or null if not available
     */
    private static @Nullable <T> T getFromContext(Context.Key<T> key) {
        try {
            return key.get();
        } catch (Exception e) {
            // Context not available or key not set
            return null;
        }
    }
    
    /**
     * Gets the complete gRPC metadata from the current context.
     * Equivalent to Python's context.invocation_metadata.
     * 
     * @return the gRPC Metadata object, or null if not available
     */
    protected static io.grpc.@Nullable Metadata getCurrentMetadata() {
        return getFromContext(GrpcContextKeys.METADATA_KEY);
    }
    
    /**
     * Gets the current gRPC method name.
     * Equivalent to Python's context.method().
     * 
     * @return the method name, or null if not available
     */
    protected static @Nullable String getCurrentMethodName() {
        return getFromContext(GrpcContextKeys.GRPC_METHOD_NAME_KEY);
    }
    
    /**
     * Gets the peer information for the current gRPC call.
     * Equivalent to Python's context.peer().
     * 
     * @return the peer information, or null if not available
     */
    protected static @Nullable String getCurrentPeerInfo() {
        return getFromContext(GrpcContextKeys.PEER_INFO_KEY);
    }

    private final class LiveGrpcCall implements StreamObserver<org.a2aproject.sdk.grpc.StreamRequest> {
        private static final int MAX_QUEUED_CALLBACKS = 8;
        private static final int MAX_PENDING_OUTPUTS = 8;
        private static final int MAX_PENDING_OUTPUT_BYTES = 4 * 1024 * 1024;
        private static final int RESERVED_OUTPUT_BYTES = 1024 * 1024;
        private static final int MAX_REFERENCES = 256;

        private final Object lock = new Object();
        private final ServerCallStreamObserver<StreamResponse> response;
        private final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
        private final ArrayDeque<StreamResponse> output = new ArrayDeque<>();
        private final HashSet<String> usedReferences = new HashSet<>();

        private @Nullable AutoCloseable admission;
        private @Nullable InterfaceRegistration registration;
        private @Nullable ServerCallContext callContext;
        private @Nullable LiveRequestExchange exchange;
        private Flow.@Nullable Subscription observation;
        private @Nullable String effectiveTenant;
        private @Nullable String boundTaskId;
        private @Nullable String boundContextId;
        private int outputBytes;
        private int reservedOutputCount;
        private int reservedOutputBytes;
        private boolean drainScheduled;
        private boolean inputCreditOutstanding;
        private boolean observationDemandOutstanding;
        private boolean halfClosed;
        private boolean observationCompleted;
        private boolean terminalOutputQueued;
        private boolean cancelled;
        private boolean closed;

        private LiveGrpcCall(ServerCallStreamObserver<StreamResponse> response) {
            this.response = response;
        }

        private void admitted(AutoCloseable permit) {
            synchronized (lock) {
                if (closed || cancelled) {
                    releaseLiveFixtureCall(permit);
                    return;
                }
                admission = permit;
            }
            signal(this::startInput);
        }

        @Override
        public void onNext(org.a2aproject.sdk.grpc.StreamRequest frame) {
            signal(() -> processFrame(frame));
        }

        @Override
        public void onError(Throwable failure) {
            cancel();
        }

        @Override
        public void onCompleted() {
            signal(() -> {
                halfClosed = true;
                inputCreditOutstanding = false;
            });
        }

        private void ready() {
            signal(() -> { });
        }

        private void cancel() {
            synchronized (lock) {
                cancelled = true;
                if (closed) {
                    return;
                }
            }
            signal(this::cleanup);
        }

        private void signal(Runnable callback) {
            boolean schedule = false;
            boolean full;
            synchronized (lock) {
                if (closed) {
                    return;
                }
                full = callbacks.size() >= MAX_QUEUED_CALLBACKS;
                if (!full) {
                    callbacks.addLast(callback);
                    if (admission != null && !drainScheduled) {
                        drainScheduled = true;
                        schedule = true;
                    }
                }
            }
            if (full) {
                failTransport(Status.RESOURCE_EXHAUSTED.withDescription("Live gRPC control queue is full"));
            } else if (schedule) {
                scheduleDrain();
            }
        }

        private void scheduleDrain() {
            AutoCloseable permit;
            synchronized (lock) {
                permit = admission;
            }
            if (permit == null) {
                return;
            }
            try {
                executeLiveFixtureControl(permit, this::drain, this::cleanup);
            } catch (RejectedExecutionException e) {
                failTransport(Status.RESOURCE_EXHAUSTED.withDescription("Live gRPC control capacity is full"));
            } catch (RuntimeException | Error failure) {
                LOGGER.log(Level.SEVERE, "Could not hand off live gRPC control work", failure);
                failTransport(Status.INTERNAL.withDescription("Could not hand off live gRPC control work"));
            }
        }

        private void drain() {
            try {
                while (true) {
                    Runnable callback;
                    synchronized (lock) {
                        if (closed || cancelled) {
                            callback = this::cleanup;
                        } else {
                            callback = callbacks.pollFirst();
                        }
                    }
                    if (callback != null) {
                        callback.run();
                        if (closed) {
                            return;
                        }
                        continue;
                    }

                    flushOutput();
                    if (closed) {
                        return;
                    }
                    requestObservationItem();
                    grantInputCredit();
                    if (finishIfReady()) {
                        return;
                    }

                    synchronized (lock) {
                        if (closed) {
                            return;
                        }
                        if (callbacks.isEmpty()) {
                            drainScheduled = false;
                            return;
                        }
                    }
                }
            } catch (RuntimeException | Error failure) {
                LOGGER.log(Level.SEVERE, "Unchecked callback failed in live gRPC drain", failure);
                failTransport(Status.INTERNAL.withDescription("Live gRPC callback failed"));
            } finally {
                synchronized (lock) {
                    if (closed) {
                        drainScheduled = false;
                    }
                }
            }
        }

        private void startInput() {
            if (!cancelled && admission != null) {
                grantInputCredit();
            }
        }

        private void processFrame(org.a2aproject.sdk.grpc.StreamRequest frame) {
            if (!inputCreditOutstanding || halfClosed) {
                failTransport(Status.INVALID_ARGUMENT.withDescription("Unexpected live gRPC input frame"));
                return;
            }
            inputCreditOutstanding = false;
            reservedOutputCount = Math.max(0, reservedOutputCount - 1);
            reservedOutputBytes = Math.max(0, reservedOutputBytes - RESERVED_OUTPUT_BYTES);
            String reference = unambiguousReference(frame);
            try {
                org.a2aproject.sdk.spec.StreamRequest request = StreamRequestMapper.INSTANCE.fromProto(frame);
                String frameTenant = AgentCardResolver.normalizeTenantForResolution(request.tenant());
                if (request.payload() instanceof org.a2aproject.sdk.spec.StreamRequest.Subscribe subscribe) {
                    processSubscribe(frameTenant, subscribe.subscribe());
                } else if (request.payload() instanceof org.a2aproject.sdk.spec.StreamRequest.Send send) {
                    processSend(frameTenant, send.sendMessage());
                } else {
                    reject(new InvalidParamsError("Unknown live stream request payload"), reference, null);
                }
            } catch (A2AError error) {
                reject(error, reference, null);
            } catch (IllegalArgumentException error) {
                reject(new InvalidParamsError("Malformed live stream request: " + error.getMessage()), reference, null);
            } catch (RuntimeException | Error failure) {
                failTransport(Status.INTERNAL.withDescription("Live gRPC request processing failed"));
            }
        }

        private void processSubscribe(@Nullable String frameTenant, ObserveTaskParams params) {
            if (exchange != null && exchange.isBound()) {
                reject(new InvalidParamsError("Subscribe is only valid as the first live stream request"), null, null);
                return;
            }
            requireTenant(frameTenant, params.tenant());
            InterfaceRegistration selected = requireFixtureRegistration(frameTenant);
            ServerCallContext context = createLiveFixtureCallContext(response, frameTenant, selected);
            getRequestHandler().authorizeTaskAccess(params.id(), context, TaskOperation.SUBSCRIBE_TO_TASK);
            openAttempt(context, selected, frameTenant, LiveOpenParams.subscribe(params));
        }

        private void processSend(@Nullable String frameTenant, SendInputParams input) {
            requireTenant(frameTenant, input.tenant());
            Message message = input.message();
            if (exchange != null && exchange.isBound()) {
                validateBoundInput(frameTenant, input, message);
                if (message != null) {
                    InputModeValidator.validate(message,
                            Objects.requireNonNull(Objects.requireNonNull(callContext).getEffectiveAgentCard()).card());
                }
                getRequestHandler().authorizeTaskAccess(boundTaskId, Objects.requireNonNull(callContext),
                        TaskOperation.MESSAGE_SEND_STREAM);
                if (message != null) {
                    reserveReference(message.messageId());
                }
                exchange.submitInput(input);
                return;
            }

            // T07b: an opener may carry a message plus artifact updates, or target an existing task with
            // artifact updates only. A new task still requires an opening message (enforced again in the
            // handler seam), and a taskless artifact-only opener is rejected before exchange allocation.
            if (message == null && input.artifactUpdates().isEmpty()) {
                throw new InvalidParamsError("A live gRPC opener must carry a message, artifact updates, or a subscribe");
            }
            String openerTaskId = message == null ? artifactOnlyTaskId(input) : message.taskId();
            // T07b R3 correction: the opener must accept exactly one task identity. Artifact-only openers
            // target one consistent nonblank existing task across all updates; a mixed opener's artifact
            // updates must match its message's task identity; only a bootstrap (new-task) opener may carry
            // blank provisional update IDs, which the server replaces with its own task ID. Checked at raw
            // ingress before authorization, admission or mutation so no other task is accepted by the opener.
            if (message == null) {
                if (openerTaskId == null) {
                    throw new InvalidParamsError(
                            "An artifact-only live gRPC opener must target one consistent existing task");
                }
            } else if (openerTaskId == null || openerTaskId.isBlank()) {
                for (TaskArtifactUpdateEvent update : input.artifactUpdates()) {
                    if ((update.taskId() != null && !update.taskId().isBlank())
                            || (update.contextId() != null && !update.contextId().isBlank())) {
                        throw new InvalidParamsError(
                                "A new-task live gRPC opener must use blank provisional artifact update IDs");
                    }
                }
            } else {
                for (TaskArtifactUpdateEvent update : input.artifactUpdates()) {
                    if (update.taskId() == null || !openerTaskId.equals(update.taskId())) {
                        throw new InvalidParamsError(
                                "Live opener artifact updates must match the opener's task");
                    }
                }
            }
            InterfaceRegistration selected = requireFixtureRegistration(frameTenant);
            ServerCallContext context = createLiveFixtureCallContext(response, frameTenant, selected);
            if (message != null) {
                InputModeValidator.validate(message, Objects.requireNonNull(context.getEffectiveAgentCard()).card());
            }
            getRequestHandler().authorizeTaskAccess(openerTaskId, context, TaskOperation.MESSAGE_SEND_STREAM);
            String reference = message == null ? null : reserveReference(message.messageId());
            try {
                openAttempt(context, selected, frameTenant, LiveOpenParams.input(input));
            } catch (RuntimeException | Error failure) {
                releaseReference(reference);
                throw failure;
            }
        }

        private void openAttempt(ServerCallContext context, InterfaceRegistration selected,
                @Nullable String frameTenant, LiveOpenParams opener) {
            LiveRequestExchange attempted = getRequestHandler().onOpenLiveExchange(context);
            LiveOpenResult result;
            try {
                result = attempted.open(opener);
                if (!attempted.isBound()) {
                    throw new IllegalStateException("Live exchange returned an opening result without binding");
                }
            } catch (RuntimeException | Error failure) {
                closeAttempt(attempted);
                throw failure;
            }
            bind(result, attempted, selected, context, frameTenant);
        }

        private void closeAttempt(LiveRequestExchange attempted) {
            try {
                attempted.close();
            } catch (RuntimeException | Error failure) {
                LOGGER.log(Level.WARNING, "Could not release rejected live gRPC opener", failure);
            }
        }

        private void validateBoundInput(@Nullable String frameTenant, SendInputParams input,
                @Nullable Message message) {
            InterfaceRegistration selected = requireFixtureRegistration(frameTenant);
            if (!selected.equals(registration)
                    || !Objects.equals(effectiveTenant, AgentCardResolver.normalizeTenantForResolution(frameTenant))) {
                throw new VersionNotSupportedError(null, "Live frame tenant no longer matches its fixture registration", null);
            }
            if (message != null && message.taskId() != null && !message.taskId().isBlank()
                    && !message.taskId().equals(boundTaskId)) {
                throw new InvalidParamsError("Live message task ID does not match the bound task");
            }
            if (message != null && message.contextId() != null && !message.contextId().isBlank()
                    && boundContextId != null && !message.contextId().equals(boundContextId)) {
                throw new InvalidParamsError("Live message context ID does not match the bound task");
            }
            for (var update : input.artifactUpdates()) {
                if (update.taskId() != null && !update.taskId().isBlank()
                        && !update.taskId().equals(boundTaskId)) {
                    throw new InvalidParamsError("Live artifact task ID does not match the bound task");
                }
                if (update.contextId() != null && !update.contextId().isBlank()
                        && boundContextId != null && !update.contextId().equals(boundContextId)) {
                    throw new InvalidParamsError("Live artifact context ID does not match the bound task");
                }
            }
        }

        private void bind(LiveOpenResult result, LiveRequestExchange openedExchange,
                InterfaceRegistration selected, ServerCallContext context, @Nullable String frameTenant) {
            if (cancelled) {
                closeAttempt(openedExchange);
                cleanup();
                return;
            }
            registration = selected;
            callContext = context;
            effectiveTenant = AgentCardResolver.normalizeTenantForResolution(frameTenant);
            exchange = openedExchange;
            boundTaskId = result.taskId();
            if (result.baseline() != null) {
                boundContextId = result.baseline().contextId();
            }
            subscribeToObservation(openedExchange);
        }

        private void subscribeToObservation(LiveRequestExchange openedExchange) {
            openedExchange.observation().subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    signal(() -> {
                        if (closed || cancelled) {
                            subscription.cancel();
                            return;
                        }
                        if (observation != null) {
                            subscription.cancel();
                            failTransport(Status.INTERNAL.withDescription("Live observation subscribed more than once"));
                            return;
                        }
                    observation = subscription;
                        requestObservationItem();
                    });
                }

                @Override
                public void onNext(StreamingEventKind item) {
                    signal(() -> observationItem(item));
                }

                @Override
                public void onError(Throwable failure) {
                    signal(() -> failTransport(Status.INTERNAL.withDescription("Live task observation failed")));
                }

                @Override
                public void onComplete() {
                    signal(() -> {
                        observationCompleted = true;
                        observationDemandOutstanding = false;
                    });
                }
            });
        }

        private void observationItem(StreamingEventKind item) {
            observationDemandOutstanding = false;
            StreamResponse responseFrame = ToProto.streamResponse(item);
            if (!queueOutput(responseFrame, true)) {
                failTransport(Status.RESOURCE_EXHAUSTED.withDescription("Live gRPC output capacity is full"));
                return;
            }
            if (isTerminal(responseFrame)) {
                terminalOutputQueued = true;
                if (observation != null) {
                    observation.cancel();
                }
            }
        }

        private void requestObservationItem() {
            if (observation == null || observationDemandOutstanding || observationCompleted
                    || terminalOutputQueued || closed || cancelled) {
                return;
            }
            if (!hasOutputCapacity(1, RESERVED_OUTPUT_BYTES)) {
                return;
            }
            observationDemandOutstanding = true;
            reservedOutputCount++;
            reservedOutputBytes += RESERVED_OUTPUT_BYTES;
            observation.request(1);
        }

        private void grantInputCredit() {
            if (inputCreditOutstanding || halfClosed || closed || cancelled || !hasOutputCapacity(1, RESERVED_OUTPUT_BYTES)) {
                return;
            }
            inputCreditOutstanding = true;
            reservedOutputCount++;
            reservedOutputBytes += RESERVED_OUTPUT_BYTES;
            response.request(1);
        }

        private boolean queueOutput(StreamResponse frame, boolean consumesReservation) {
            int bytes = frame.getSerializedSize();
            if (consumesReservation) {
                reservedOutputCount = Math.max(0, reservedOutputCount - 1);
                reservedOutputBytes = Math.max(0, reservedOutputBytes - RESERVED_OUTPUT_BYTES);
            }
            if (bytes > RESERVED_OUTPUT_BYTES || !hasOutputCapacity(1, bytes)) {
                return false;
            }
            output.addLast(frame);
            outputBytes += bytes;
            return true;
        }

        private boolean hasOutputCapacity(int frames, int bytes) {
            return output.size() + reservedOutputCount + frames <= MAX_PENDING_OUTPUTS
                    && outputBytes + reservedOutputBytes + bytes <= MAX_PENDING_OUTPUT_BYTES;
        }

        private void flushOutput() {
            while (!closed && response.isReady() && !output.isEmpty()) {
                StreamResponse frame = output.removeFirst();
                outputBytes -= frame.getSerializedSize();
                response.onNext(frame);
                if (terminalOutputQueued && output.isEmpty()) {
                    completeNormally();
                    return;
                }
            }
        }

        private boolean finishIfReady() {
            if (closed || !output.isEmpty()) {
                return closed;
            }
            if (terminalOutputQueued || observationCompleted
                    || (halfClosed && (exchange == null || !exchange.isBound()))) {
                completeNormally();
                return true;
            }
            return false;
        }

        /**
         * The single task an artifact-only opener targets, or null unless every update carries the same
         * nonblank existing task ID. T07b R3 correction: raw ingress accepts one consistent target only.
         */
        private static @Nullable String artifactOnlyTaskId(SendInputParams input) {
            String taskId = null;
            for (TaskArtifactUpdateEvent update : input.artifactUpdates()) {
                if (update.taskId() == null || update.taskId().isBlank()) {
                    return null;
                }
                if (taskId == null) {
                    taskId = update.taskId();
                } else if (!taskId.equals(update.taskId())) {
                    return null;
                }
            }
            return taskId;
        }

        private void reject(A2AError error, @Nullable String reference, @Nullable String taskId) {
            A2AErrorCodes errorCode = A2AErrorCodes.fromCode(error.getCode());
            String code = errorCode == null ? "UNKNOWN" : errorCode.grpcStatus();
            StreamError streamError = new StreamError(taskId, code, error.getMessage(), reference, error.getDetails());
            StreamResponse frame = StreamResponse.newBuilder()
                    .setError(StreamErrorMapper.INSTANCE.toProto(streamError))
                    .build();
            if (!queueOutput(frame, false)) {
                failTransport(Status.RESOURCE_EXHAUSTED.withDescription("Live gRPC rejection output capacity is full"));
            }
        }

        private @Nullable String reserveReference(@Nullable String reference) {
            if (reference == null || reference.isBlank()) {
                return null;
            }
            if (usedReferences.contains(reference)) {
                throw new InvalidParamsError("Live message ID was already used on this exchange");
            }
            if (usedReferences.size() >= MAX_REFERENCES) {
                throw new InvalidParamsError("Live exchange message ID budget is exhausted");
            }
            usedReferences.add(reference);
            return reference;
        }

        private void releaseReference(@Nullable String reference) {
            if (reference != null) {
                usedReferences.remove(reference);
            }
        }

        private InterfaceRegistration requireFixtureRegistration(@Nullable String tenant) {
            InterfaceRegistration selected = getLiveFixtureRegistration(tenant);
            if (selected == null || !selected.versions().contains(ProtocolVersions.V1_1)
                    || !selected.binding().equals(TransportProtocol.GRPC)
                    || !selected.endpoint().equals(getLiveFixtureEndpoint())
                    || !Objects.equals(selected.tenant(), AgentCardResolver.normalizeTenantForResolution(tenant))) {
                throw new VersionNotSupportedError(null,
                        "No exact live gRPC fixture registration for (GRPC, " + getLiveFixtureEndpoint() + ", "
                                + AgentCardResolver.normalizeTenantForResolution(tenant) + ", 1.1)", null);
            }
            return selected;
        }

        private void requireTenant(@Nullable String frameTenant, @Nullable String nestedTenant) {
            String normalizedFrame = AgentCardResolver.normalizeTenantForResolution(frameTenant);
            String normalizedNested = AgentCardResolver.normalizeTenantForResolution(nestedTenant);
            if (nestedTenant != null && !Objects.equals(normalizedFrame, normalizedNested)) {
                throw new InvalidParamsError("Live request tenant fields do not match");
            }
            if (registration != null && !Objects.equals(registration.tenant(), normalizedFrame)) {
                throw new VersionNotSupportedError(null, "Live frame tenant does not match its fixture registration", null);
            }
        }

        /**
         * Returns the reference a request-local rejection may carry. Message-only sends keep their unique
         * message reference. T07b draft: an opening batch that also carries artifacts is still uniquely
         * identified by its message reference, and a rejected opening request is batch-local noncommit, so
         * the opening rejection carries it too. Subsequent mixed batches keep the accepted T07a
         * reference-less policy because a message update proves only the message of a later batch.
         */
        private @Nullable String unambiguousReference(org.a2aproject.sdk.grpc.StreamRequest frame) {
            if (!frame.hasSendMessage()) {
                return null;
            }
            org.a2aproject.sdk.grpc.SendMessageRequest send = frame.getSendMessage();
            if (!send.hasMessage()) {
                return null;
            }
            String id = send.getMessage().getMessageId();
            if (id.isBlank()) {
                return null;
            }
            if (send.getArtifactUpdatesCount() == 0) {
                return id;
            }
            boolean opening = exchange == null || !exchange.isBound();
            return opening ? id : null;
        }

        private static boolean isTerminal(StreamResponse frame) {
            if (frame.hasStatusUpdate()) {
                return isFinal(frame.getStatusUpdate().getStatus().getState());
            }
            return frame.hasTask() && frame.getTask().hasStatus()
                    && isFinal(frame.getTask().getStatus().getState());
        }

        private static boolean isFinal(org.a2aproject.sdk.grpc.TaskState state) {
            return state == org.a2aproject.sdk.grpc.TaskState.TASK_STATE_CANCELED
                    || state == org.a2aproject.sdk.grpc.TaskState.TASK_STATE_COMPLETED
                    || state == org.a2aproject.sdk.grpc.TaskState.TASK_STATE_FAILED
                    || state == org.a2aproject.sdk.grpc.TaskState.TASK_STATE_REJECTED;
        }

        private void completeNormally() {
            if (!beginCleanup()) {
                return;
            }
            try {
                if (!cancelled) {
                    response.onCompleted();
                }
            } catch (RuntimeException | Error failure) {
                LOGGER.log(Level.WARNING, "Live gRPC completion callback failed", failure);
            } finally {
                releaseResources();
            }
        }

        private void failTransport(Status status) {
            if (!beginCleanup()) {
                return;
            }
            try {
                if (!cancelled) {
                    response.onError(status.asRuntimeException());
                }
            } catch (RuntimeException | Error failure) {
                LOGGER.log(Level.WARNING, "Live gRPC error callback failed", failure);
            } finally {
                releaseResources();
            }
        }

        private void cleanup() {
            if (beginCleanup()) {
                releaseResources();
            }
        }

        private boolean beginCleanup() {
            synchronized (lock) {
                if (closed) {
                    return false;
                }
                closed = true;
                callbacks.clear();
                output.clear();
                outputBytes = 0;
                reservedOutputCount = 0;
                reservedOutputBytes = 0;
                return true;
            }
        }

        private void releaseResources() {
            Flow.Subscription selectedObservation = observation;
            observation = null;
            if (selectedObservation != null) {
                try {
                    selectedObservation.cancel();
                } catch (RuntimeException | Error failure) {
                    LOGGER.log(Level.WARNING, "Could not cancel live gRPC observation", failure);
                }
            }
            LiveRequestExchange selectedExchange = exchange;
            exchange = null;
            if (selectedExchange != null) {
                try {
                    selectedExchange.close();
                } catch (RuntimeException | Error failure) {
                    LOGGER.log(Level.WARNING, "Could not close live gRPC exchange", failure);
                }
            }
            AutoCloseable callAdmission = admission;
            admission = null;
            if (callAdmission != null) {
                releaseLiveFixtureCall(callAdmission);
            }
        }
    }
}
