package org.a2aproject.sdk.client.transport.jsonrpc;

import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.a2aproject.sdk.client.http.A2AHttpClient;
import org.a2aproject.sdk.client.http.A2AHttpClientConfiguration;
import org.a2aproject.sdk.client.http.A2AHttpClientFactory.ClientSelection;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientRequestInterceptors;
import org.a2aproject.sdk.client.http.A2AHttpClientFactory;
import org.a2aproject.sdk.client.http.A2AHttpResponse;
import org.a2aproject.sdk.client.http.HttpStreamLifecycle;
import org.a2aproject.sdk.client.transport.jsonrpc.sse.SSEEventListener;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.ClientProtocolVersion;
import org.a2aproject.sdk.client.transport.spi.HttpTransportSecurity;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TaskDecodeEvidence;
import org.a2aproject.sdk.client.transport.spi.TransportCall;
import org.a2aproject.sdk.client.transport.spi.TransportInput;
import org.a2aproject.sdk.client.transport.spi.TransportInputResult;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.TransportResult;
import org.a2aproject.sdk.client.transport.spi.VersionedClientTransport;
import org.a2aproject.sdk.client.transport.spi.PostRedirectPolicy;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallInterceptor;
import org.a2aproject.sdk.client.transport.spi.interceptors.PayloadAndHeaders;
import org.a2aproject.sdk.common.A2AHeaders;
import org.a2aproject.sdk.grpc.utils.DecodedEvent;
import org.a2aproject.sdk.grpc.utils.DecodedTask;
import org.a2aproject.sdk.grpc.utils.DecodedTaskList;
import org.a2aproject.sdk.grpc.utils.JSONRPCUtils;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.grpc.utils.RequestTenant;
import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2AResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.CancelTaskResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.CreateTaskPushNotificationConfigResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.DeleteTaskPushNotificationConfigResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetExtendedAgentCardResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskPushNotificationConfigResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTaskPushNotificationConfigsResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageResponse;
import org.a2aproject.sdk.spec.A2AClientError;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.A2AClientHTTPError;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.DeleteTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.GetExtendedAgentCardParams;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsResult;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamRequest;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskGenerationMismatchError;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.a2aproject.sdk.spec.util.Utils;
import org.a2aproject.sdk.util.InterceptorPayloads;
import org.jspecify.annotations.Nullable;

import static org.a2aproject.sdk.spec.A2AMethods.CANCEL_TASK_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.DELETE_TASK_PUSH_NOTIFICATION_CONFIG_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.GET_EXTENDED_AGENT_CARD_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.GET_TASK_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.GET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.LIST_TASK_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.LIST_TASK_PUSH_NOTIFICATION_CONFIG_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SEND_LIVE_MESSAGE_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SEND_MESSAGE_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SEND_STREAMING_MESSAGE_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SUBSCRIBE_TO_TASK_METHOD;
import static org.a2aproject.sdk.util.Assert.checkNotNullParam;

public class JSONRPCTransport implements VersionedClientTransport, AutoCloseable {

    private final String protocolVersion;
    private final A2AHttpClient httpClient;
    private final HttpStreamLifecycle httpLifecycle;
    private final AgentInterface agentInterface;
    private final @Nullable List<ClientCallInterceptor> interceptors;
    private final @Nullable AgentCard agentCard;
    private final Set<TransportObservation> activeInputObservations = ConcurrentHashMap.newKeySet();
    private final Set<JsonRpcLiveSession> activeLiveSessions = ConcurrentHashMap.newKeySet();
    private final PostRedirectPolicy postRedirectPolicy;

    /** Creates a transport using protocol 1.1. Use the version overload to select 1.0. */
    public JSONRPCTransport(String agentUrl) {
        this(agentUrl, ClientProtocolVersion.DEFAULT);
    }

    public JSONRPCTransport(String agentUrl, String protocolVersion) {
        this(null, null, new AgentInterface("JSONRPC", agentUrl, null, ClientProtocolVersion.validate(protocolVersion)), null);
    }

    /** Selects an advertised JSON-RPC interface with protocol 1.1. */
    public JSONRPCTransport(AgentCard agentCard) {
        this(agentCard, ClientProtocolVersion.DEFAULT);
    }

    public JSONRPCTransport(AgentCard agentCard, String protocolVersion) {
        this(null, agentCard, ClientProtocolVersion.selectInterface(agentCard, "JSONRPC", protocolVersion), null);
    }

    public JSONRPCTransport(@Nullable A2AHttpClient httpClient, @Nullable AgentCard agentCard,
                            AgentInterface agentInterface, @Nullable List<ClientCallInterceptor> interceptors) {
        this(httpClient, agentCard, agentInterface, interceptors, false);
    }

    public JSONRPCTransport(@Nullable A2AHttpClient httpClient, @Nullable AgentCard agentCard,
                            AgentInterface agentInterface, @Nullable List<ClientCallInterceptor> interceptors,
                            boolean followRedirects) {
        this(httpClient, agentCard, agentInterface, interceptors, new PostRedirectPolicy(followRedirects),
                A2AHttpClientConfiguration.DEFAULT);
    }

    JSONRPCTransport(@Nullable A2AHttpClient httpClient, @Nullable AgentCard agentCard,
            AgentInterface agentInterface, @Nullable List<ClientCallInterceptor> interceptors,
            PostRedirectPolicy postRedirectPolicy, A2AHttpClientConfiguration configuration) {
        this.protocolVersion = ClientProtocolVersion.validate(agentInterface.protocolVersion());
        this.agentInterface = HttpTransportSecurity.normalizeJsonRpcEndpoint(agentInterface);
        var selected = httpClient == null ? A2AHttpClientFactory.createWithOwnership(configuration)
                : new ClientSelection(httpClient, false);
        this.httpClient = selected.client();
        this.httpLifecycle = new HttpStreamLifecycle(selected);
        this.agentCard = agentCard;
        this.interceptors = interceptors == null ? null : List.copyOf(interceptors);
        this.postRedirectPolicy = postRedirectPolicy.withInterceptors(this.interceptors);
    }

    @Override
    public String protocolVersion() {
        return protocolVersion;
    }

    /** Gated transport seam for controlled 1.1 JSON-RPC live legs; LIVE is not advertised yet. */
    @Override
    public TransportLiveSession openLive(
            LiveOpenParams params, SpiCallOptions options, @Nullable ClientCallContext context) {
        checkNotNullParam("params", params);
        checkNotNullParam("options", options);
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Live sessions require protocol version 1.1");
        }
        JsonRpcLiveSession session = new JsonRpcLiveSession(params, options);
        activeLiveSessions.add(session);
        session.start(context);
        return session;
    }

    @Override
    public Set<ClientFeature> capabilities() {
        if (ProtocolVersions.V1_1.equals(protocolVersion)) {
            return Set.of(ClientFeature.ORDINARY, ClientFeature.GUARDED_INPUT,
                    ClientFeature.ARTIFACT_INPUT, ClientFeature.UNKNOWN_VARIANT_SKIP);
        }
        return Set.of(ClientFeature.ORDINARY);
    }

    @Override
    public EventKind sendMessage(MessageSendParams request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(SEND_MESSAGE_METHOD, ProtoUtils.ToProto.sendMessageRequest(request),
                request.tenant(), agentCard, context);

        try {
            String httpResponseBody = sendPostRequest(requestUrl(request.tenant()), payloadAndHeaders, SEND_MESSAGE_METHOD);
            SendMessageResponse response = unmarshalResponse(httpResponseBody, SEND_MESSAGE_METHOD);
            return response.getResult();
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException | JsonProcessingException e) {
            throw new A2AClientException("Failed to send message: " + e, e);
        }
    }

    @Override
    public void sendMessageStreaming(MessageSendParams request, Consumer<StreamingEventKind> eventConsumer,
                                     @Nullable Consumer<Throwable> errorConsumer, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        checkNotNullParam("eventConsumer", eventConsumer);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(SEND_STREAMING_MESSAGE_METHOD,
                ProtoUtils.ToProto.sendMessageRequest(request), request.tenant(), agentCard, context);

        final AtomicReference<CompletableFuture<Void>> ref = new AtomicReference<>();
        String requestId = UUID.randomUUID().toString();
        SSEEventListener sseEventListener = new SSEEventListener(eventConsumer, errorConsumer, requestId);

        try {
            A2AHttpClient.PostBuilder builder = createPostBuilder(
                    requestUrl(request.tenant()), payloadAndHeaders, SEND_STREAMING_MESSAGE_METHOD, false, requestId);
            CompletableFuture<Void> streamFuture = builder.postAsyncSSE(
                    event -> sseEventListener.onMessage(event, ref.get()),
                    throwable -> sseEventListener.onError(throwable, ref.get()),
                    () -> {
                        // Signal normal stream completion to error handler (null error means success)
                        sseEventListener.onComplete();
                    });
            ref.set(streamFuture);
            sseEventListener.bindFuture(streamFuture);
            httpLifecycle.track(streamFuture, () -> sseEventListener.closeStream(streamFuture));
        } catch (IOException e) {
            throw new A2AClientException("Failed to send streaming message request: " + e, e);
        } catch (InterruptedException e) {
            throw new A2AClientException("Send streaming message request timed out: " + e, e);
        } catch (JsonProcessingException e) {
            throw new A2AClientException("Failed to process JSON for streaming message request: " + e, e);
        }
    }

    @Override
    public Task getTask(TaskQueryParams request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(GET_TASK_METHOD, ProtoUtils.ToProto.getTaskRequest(request),
                request.tenant(), agentCard, context);

        try {
            String httpResponseBody = sendPostRequest(requestUrl(request.tenant()), payloadAndHeaders, GET_TASK_METHOD);
            GetTaskResponse response = unmarshalResponse(httpResponseBody, GET_TASK_METHOD);
            return response.getResult();
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException | JsonProcessingException e) {
            throw new A2AClientException("Failed to get task: " + e, e);
        }
    }

    @Override
    public TransportCall<TransportResult<Task>> getTaskAsync(TaskQueryParams request, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        checkNotNullParam("options", options);
        requireDecodedOneOneRead();
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Decoded asynchronous task reads require protocol version 1.1");
        }
        AtomicReference<A2AHttpClient.AsyncPostCall> requestFuture = new AtomicReference<>();
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        TransportCall<TransportResult<Task>> call = TransportCall.create(() -> {
            cancellationRequested.set(true);
            A2AHttpClient.AsyncPostCall future = requestFuture.get();
            if (future != null) future.cancel();
        });
        try {
            PayloadAndHeaders payloadAndHeaders = applyInterceptors(GET_TASK_METHOD,
                    ProtoUtils.ToProto.getTaskRequest(request), request.tenant(), agentCard, context);
            String requestId = UUID.randomUUID().toString();
            A2AHttpClient.AsyncPostCall future = createPostBuilder(requestUrl(request.tenant()), payloadAndHeaders,
                    GET_TASK_METHOD, postRedirectPolicy.allows(payloadAndHeaders), requestId).postAsyncResponse();
            requestFuture.set(future);
            if (cancellationRequested.get()) future.cancel();
            // The options' opening deadline bounds the whole read, a long-poll included (see SpiCallOptions.longPoll).
            future.response().orTimeout(millisUntil(options.openingDeadline()), TimeUnit.MILLISECONDS)
                    .whenComplete((response, failure) -> {
                if (failure != null) {
                    Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                            ? failure.getCause() : failure;
                    if (cause instanceof TimeoutException) {
                        future.cancel();
                        call.fail(new A2AClientException("Task read exceeded its deadline", cause));
                        return;
                    }
                    call.fail(cause instanceof A2AClientException ? cause
                            : new A2AClientException("Failed to get decoded task: " + cause, cause));
                } else if (response == null) {
                    call.fail(new A2AClientException("Failed to get decoded task: empty response"));
                } else if (!response.success()) {
                    int status = response.status();
                    String message = "Request failed with HTTP " + status;
                    call.fail(new A2AClientException(message,
                            new A2AClientHTTPError(status, message, response.body(), response.headers().toMap())));
                } else {
                    try {
                        DecodedTask decoded = JSONRPCUtils.decodeTaskResponse(response.body(), protocolVersion, requestId);
                        call.complete(new TransportResult<>(decoded.task(), List.of(evidence(decoded))));
                    } catch (JsonProcessingException | RuntimeException decodeFailure) {
                        call.fail(new A2AClientException(
                                "Failed to decode async task response: " + decodeFailure, decodeFailure));
                    }
                }
            });
        } catch (JsonProcessingException | IOException | InterruptedException failure) {
            call.fail(new A2AClientException("Failed to start async task request: " + failure, failure));
        } catch (RuntimeException failure) {
            call.fail(new A2AClientException("Failed to start async task request: " + failure, failure));
        }
        return call;
    }

    @Override
    public TransportCall<TransportResult<EventKind>> sendInput(SendInputParams request, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        checkNotNullParam("options", options);
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Decoded unary send requires protocol version 1.1");
        }
        AtomicReference<A2AHttpClient.AsyncPostCall> requestFuture = new AtomicReference<>();
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        TransportCall<TransportResult<EventKind>> call = TransportCall.create(() -> {
            cancellationRequested.set(true);
            A2AHttpClient.AsyncPostCall future = requestFuture.get();
            if (future != null) future.cancel();
        });
        try {
            PayloadAndHeaders payloadAndHeaders = applyInterceptors(SEND_MESSAGE_METHOD,
                    ProtoUtils.ToProto.sendInputRequest(request), request.tenant(), agentCard, context);
            String requestId = UUID.randomUUID().toString();
            A2AHttpClient.AsyncPostCall future = createPostBuilder(requestUrl(request.tenant()), payloadAndHeaders,
                    SEND_MESSAGE_METHOD, postRedirectPolicy.allows(payloadAndHeaders), requestId).postAsyncResponse();
            requestFuture.set(future);
            if (cancellationRequested.get()) future.cancel();
            future.response().whenComplete((response, failure) -> {
                if (failure != null) {
                    Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                            ? failure.getCause() : failure;
                    call.fail(cause instanceof A2AClientException ? cause
                            : new A2AClientException("Failed to send input: " + cause, cause));
                } else if (response == null) {
                    call.fail(new A2AClientException("Failed to send input: empty response"));
                } else if (!response.success()) {
                    int status = response.status();
                    String message = "Request failed with HTTP " + status;
                    call.fail(new A2AClientException(message,
                            new A2AClientHTTPError(status, message, response.body(), response.headers().toMap())));
                } else {
                    try {
                        DecodedEvent decoded = JSONRPCUtils.decodeSendResponse(response.body(), protocolVersion,
                                requestId);
                        List<TaskDecodeEvidence> evidence = decoded.task() == null ? List.of()
                                : List.of(evidence(decoded.task()));
                        call.complete(new TransportResult<>(decoded.value(), evidence));
                    } catch (TaskGenerationMismatchError mismatch) {
                        call.fail(mismatch);
                    } catch (JsonProcessingException | RuntimeException decodeFailure) {
                        call.fail(new A2AClientException(
                                "Failed to decode unary send response: " + decodeFailure, decodeFailure));
                    }
                }
            });
        } catch (JsonProcessingException | IOException | InterruptedException failure) {
            call.fail(new A2AClientException("Failed to start unary send request: " + failure, failure));
        } catch (RuntimeException failure) {
            call.fail(new A2AClientException("Failed to start unary send request: " + failure, failure));
        }
        return call;
    }

    @Override
    public TransportObservation streamInput(SendInputParams request, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        checkNotNullParam("options", options);
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Streaming input requires protocol version 1.1");
        }
        return startObservation(SEND_STREAMING_MESSAGE_METHOD, () -> ProtoUtils.ToProto.sendInputRequest(request),
                request.tenant(), options, context, "streaming input");
    }

    /**
     * Starts task observation as a decoded observation for protocol version 1.1, forwarding an optional cursor.
     */
    @Override
    public TransportObservation observe(ObserveTaskParams request, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        checkNotNullParam("options", options);
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Task observation requires protocol version 1.1");
        }
        return startObservation(SUBSCRIBE_TO_TASK_METHOD, () -> ProtoUtils.ToProto.subscribeToTaskRequest(request),
                request.tenant(), options, context, "task observation");
    }

    private interface PayloadSupplier {
        Object get() throws JsonProcessingException;
    }

    private TransportObservation startObservation(String method, PayloadSupplier payload, @Nullable String tenant,
            SpiCallOptions options, @Nullable ClientCallContext context, String description) {
        AtomicReference<A2AHttpClient.AsyncSSECall> requestCall = new AtomicReference<>();
        AtomicReference<TransportObservation> observationReference = new AtomicReference<>();
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        TransportObservation observation = TransportObservation.create(options, () -> {
            cancellationRequested.set(true);
            A2AHttpClient.AsyncSSECall call = requestCall.get();
            if (call != null) {
                call.cancel();
            }
            TransportObservation current = observationReference.get();
            if (current != null) {
                activeInputObservations.remove(current);
            }
        });
        observationReference.set(observation);
        activeInputObservations.add(observation);

        try {
            PayloadAndHeaders payloadAndHeaders = applyInterceptors(method, (Message) payload.get(), tenant, agentCard, context);
            String requestId = UUID.randomUUID().toString();
            SSEEventListener listener = new SSEEventListener(protocolVersion, requestId, observation);
            CompletableFuture<Void> cancellableFuture = new CompletableFuture<>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    A2AHttpClient.AsyncSSECall call = requestCall.get();
                    if (call != null) {
                        call.cancel();
                    }
                    return super.cancel(mayInterruptIfRunning);
                }
            };
            A2AHttpClient.AsyncSSECall call = createPostBuilder(requestUrl(tenant), payloadAndHeaders,
                    method, false, requestId).postAsyncSSECallStatusAware(
                            event -> listener.onMessage(event, cancellableFuture),
                            failure -> listener.onError(failure, cancellableFuture),
                            listener::onComplete);
            requestCall.set(call);
            if (cancellationRequested.get() || observation.completion().toCompletableFuture().isDone()) {
                call.cancel();
            }
            call.completion().whenComplete((ignored, failure) -> {
                activeInputObservations.remove(observation);
                if (failure != null) {
                    Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                            ? failure.getCause() : failure;
                    listener.onError(cause, cancellableFuture);
                } else {
                    listener.onComplete();
                }
            });
        } catch (IOException | InterruptedException | JsonProcessingException | RuntimeException failure) {
            activeInputObservations.remove(observation);
            observation.fail(new A2AClientException("Failed to start " + description + ": " + failure, failure));
        }
        return observation;
    }

    @Override
    public TransportResult<Task> getTaskDecoded(TaskQueryParams request, @Nullable ClientCallContext context)
            throws A2AClientException {
        checkNotNullParam("request", request);
        requireDecodedOneOneRead();
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Decoded task reads require protocol version 1.1");
        }
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(GET_TASK_METHOD, ProtoUtils.ToProto.getTaskRequest(request),
                request.tenant(), agentCard, context);
        try {
            String requestId = UUID.randomUUID().toString();
            String body = sendPostRequest(requestUrl(request.tenant()), payloadAndHeaders, GET_TASK_METHOD, requestId);
            DecodedTask decoded = JSONRPCUtils.decodeTaskResponse(body, protocolVersion, requestId);
            return new TransportResult<>(decoded.task(), List.of(evidence(decoded)));
        } catch (A2AClientException failure) {
            throw failure;
        } catch (IOException | InterruptedException | JsonProcessingException failure) {
            throw new A2AClientException("Failed to get decoded task: " + failure, failure);
        } catch (RuntimeException failure) {
            throw new A2AClientException("Failed to decode task response: " + failure, failure);
        }
    }

    @Override
    public TransportResult<ListTasksResult> listTasksDecoded(ListTasksParams request,
            @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        requireDecodedOneOneRead();
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Decoded task reads require protocol version 1.1");
        }
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(LIST_TASK_METHOD, ProtoUtils.ToProto.listTasksParams(request),
                request.tenant(), agentCard, context);
        try {
            String requestId = UUID.randomUUID().toString();
            String body = sendPostRequest(requestUrl(request.tenant()), payloadAndHeaders, LIST_TASK_METHOD, requestId);
            DecodedTaskList decoded = JSONRPCUtils.decodeListTasksResponse(body, protocolVersion, requestId);
            List<TaskDecodeEvidence> evidence = decoded.tasks().stream().map(JSONRPCTransport::evidence).toList();
            return new TransportResult<>(decoded.value(), evidence);
        } catch (A2AClientException failure) {
            throw failure;
        } catch (IOException | InterruptedException | JsonProcessingException failure) {
            throw new A2AClientException("Failed to list decoded tasks: " + failure, failure);
        } catch (RuntimeException failure) {
            throw new A2AClientException("Failed to decode task list response: " + failure, failure);
        }
    }

    private void requireDecodedOneOneRead() {
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Decoded task reads require protocol version 1.1");
        }
    }

    private static TaskDecodeEvidence evidence(DecodedTask decoded) {
        return new TaskDecodeEvidence(decoded.task().id(), decoded.notes().skippedTimelineGenerations(),
                decoded.notes().unknownSkipped());
    }

    @Override
    public Task cancelTask(CancelTaskParams request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(CANCEL_TASK_METHOD, ProtoUtils.ToProto.cancelTaskRequest(request),
                request.tenant(), agentCard, context);

        try {
            String httpResponseBody = sendPostRequest(requestUrl(request.tenant()), payloadAndHeaders, CANCEL_TASK_METHOD);
            CancelTaskResponse response = unmarshalResponse(httpResponseBody, CANCEL_TASK_METHOD);
            return response.getResult();
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException | JsonProcessingException e) {
            throw new A2AClientException("Failed to cancel task: " + e, e);
        }
    }

    @Override
    public ListTasksResult listTasks(ListTasksParams request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(LIST_TASK_METHOD, ProtoUtils.ToProto.listTasksParams(request),
                request.tenant(), agentCard, context);
        try {
            String httpResponseBody = sendPostRequest(requestUrl(request.tenant()), payloadAndHeaders, LIST_TASK_METHOD);
            ListTasksResponse response = unmarshalResponse(httpResponseBody, LIST_TASK_METHOD);
            return response.getResult();
        } catch (IOException | InterruptedException | JsonProcessingException e) {
            throw new A2AClientException("Failed to list tasks: " + e, e);
        }
    }

    @Override
    public TaskPushNotificationConfig createTaskPushNotificationConfiguration(TaskPushNotificationConfig request,
                                                                              @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(SET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD,
                ProtoUtils.ToProto.createTaskPushNotificationConfigRequest(request), request.tenant(), agentCard, context);

        try {
            String httpResponseBody = sendPostRequest(requestUrl(request.tenant()), payloadAndHeaders, SET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD);
            CreateTaskPushNotificationConfigResponse response = unmarshalResponse(httpResponseBody, SET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD);
            return response.getResult();
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException | JsonProcessingException e) {
            throw new A2AClientException("Failed to set task push notification config: " + e, e);
        }
    }

    @Override
    public TaskPushNotificationConfig getTaskPushNotificationConfiguration(GetTaskPushNotificationConfigParams request,
                                                                           @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(GET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD,
                ProtoUtils.ToProto.getTaskPushNotificationConfigRequest(request), request.tenant(), agentCard, context);

        try {
            String httpResponseBody = sendPostRequest(requestUrl(request.tenant()), payloadAndHeaders, GET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD);
            GetTaskPushNotificationConfigResponse response = unmarshalResponse(httpResponseBody, GET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD);
            return response.getResult();
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException | JsonProcessingException e) {
            throw new A2AClientException("Failed to get task push notification config: " + e, e);
        }
    }

    @Override
    public ListTaskPushNotificationConfigsResult listTaskPushNotificationConfigurations(
            ListTaskPushNotificationConfigsParams request,
            @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(LIST_TASK_PUSH_NOTIFICATION_CONFIG_METHOD,
                ProtoUtils.ToProto.listTaskPushNotificationConfigsRequest(request), request.tenant(), agentCard, context);

        try {
            String httpResponseBody = sendPostRequest(requestUrl(request.tenant()), payloadAndHeaders, LIST_TASK_PUSH_NOTIFICATION_CONFIG_METHOD);
            ListTaskPushNotificationConfigsResponse response = unmarshalResponse(httpResponseBody, LIST_TASK_PUSH_NOTIFICATION_CONFIG_METHOD);
            return response.getResult();
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException | JsonProcessingException e) {
            throw new A2AClientException("Failed to list task push notification configs: " + e, e);
        }
    }

    @Override
    public void deleteTaskPushNotificationConfigurations(DeleteTaskPushNotificationConfigParams request,
                                                         @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(DELETE_TASK_PUSH_NOTIFICATION_CONFIG_METHOD,
                ProtoUtils.ToProto.deleteTaskPushNotificationConfigRequest(request), request.tenant(), agentCard, context);

        try {
            String httpResponseBody = sendPostRequest(requestUrl(request.tenant()), payloadAndHeaders, DELETE_TASK_PUSH_NOTIFICATION_CONFIG_METHOD);
            DeleteTaskPushNotificationConfigResponse response = unmarshalResponse(httpResponseBody, DELETE_TASK_PUSH_NOTIFICATION_CONFIG_METHOD);
            // Response validated (no error), but no result to return
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException | JsonProcessingException e) {
            throw new A2AClientException("Failed to delete task push notification configs: " + e, e);
        }
    }

    @Override
    public void subscribeToTask(TaskIdParams request, Consumer<StreamingEventKind> eventConsumer,
                            Consumer<Throwable> errorConsumer, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        checkNotNullParam("eventConsumer", eventConsumer);
        checkNotNullParam("errorConsumer", errorConsumer);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(SUBSCRIBE_TO_TASK_METHOD, ProtoUtils.ToProto.subscribeToTaskRequest(request), request.tenant(), agentCard, context);

        AtomicReference<CompletableFuture<Void>> ref = new AtomicReference<>();
        String requestId = UUID.randomUUID().toString();
        SSEEventListener sseEventListener = new SSEEventListener(eventConsumer, errorConsumer, requestId);

        try {
            A2AHttpClient.PostBuilder builder = createPostBuilder(
                    requestUrl(request.tenant()), payloadAndHeaders, SUBSCRIBE_TO_TASK_METHOD, false, requestId);
            CompletableFuture<Void> streamFuture = builder.postAsyncSSE(
                    event -> sseEventListener.onMessage(event, ref.get()),
                    throwable -> sseEventListener.onError(throwable, ref.get()),
                    () -> {
                        // Signal normal stream completion to error handler (null error means success)
                        sseEventListener.onComplete();
                    });
            ref.set(streamFuture);
            sseEventListener.bindFuture(streamFuture);
            httpLifecycle.track(streamFuture, () -> sseEventListener.closeStream(streamFuture));
        } catch (IOException e) {
            throw new A2AClientException("Failed to send task resubscription request: " + e, e);
        } catch (InterruptedException e) {
            throw new A2AClientException("Task resubscription request timed out: " + e, e);
        } catch (JsonProcessingException e) {
            throw new A2AClientException("Failed to process JSON for task resubscription request: " + e, e);
        }
    }

    @Override
    public AgentCard getExtendedAgentCard(GetExtendedAgentCardParams params, @Nullable ClientCallContext context) throws A2AClientException {
        try {
            PayloadAndHeaders payloadAndHeaders = applyInterceptors(GET_EXTENDED_AGENT_CARD_METHOD,
                    ProtoUtils.ToProto.extendedAgentCard(params), params.tenant(), agentCard, context);

            try {
                String httpResponseBody = sendPostRequest(requestUrl(params.tenant()), payloadAndHeaders, GET_EXTENDED_AGENT_CARD_METHOD);
                GetExtendedAgentCardResponse response = unmarshalResponse(httpResponseBody, GET_EXTENDED_AGENT_CARD_METHOD);
                return response.getResult();
            } catch (IOException | InterruptedException | JsonProcessingException e) {
                throw new A2AClientException("Failed to get authenticated extended agent card: " + e, e);
            }
        } catch(A2AClientError e){
            throw new A2AClientException("Failed to get agent card: " + e, e);
        }
    }

    private final class JsonRpcLiveSession implements TransportLiveSession {
        private final LiveOpenParams openParams;
        private final TransportObservation observation;
        private final AtomicReference<A2AHttpClient.AsyncSSECall> downlink =
                new AtomicReference<>();
        private final Set<A2AHttpClient.AsyncPostCall> inputCalls = ConcurrentHashMap.newKeySet();
        private final Set<CompletableFuture<A2AHttpResponse>> inputResponses =
                ConcurrentHashMap.newKeySet();
        private final Set<CompletableFuture<Void>> halfCloseDrains =
                ConcurrentHashMap.newKeySet();
        private final Set<CompletableFuture<Void>> admittedWrites = ConcurrentHashMap.newKeySet();
        private final Set<TransportInput> inputs = ConcurrentHashMap.newKeySet();
        private final Map<TransportInput, String> inputTaskIds = new ConcurrentHashMap<>();
        private final Object inputLock = new Object();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean inputClosed = new AtomicBoolean();
        private final AtomicBoolean downlinkCancelled = new AtomicBoolean();
        private @Nullable TransportInput openingInput;

        private JsonRpcLiveSession(LiveOpenParams openParams, SpiCallOptions options) {
            this.openParams = openParams;
            this.observation = TransportObservation.create(options, this::cancelDownlink);
            if (openParams.input() != null) {
                this.openingInput =
                        TransportInput.create(UUID.randomUUID().toString(), this::close);
                inputs.add(openingInput);
            }
            observation
                    .completion()
                    .whenComplete(
                            (end, failure) -> {
                                Throwable cause =
                                        failure != null
                                                ? failure
                                                : end == null ? null : end.cause();
                                closeWithCause(
                                        cause == null
                                                ? new java.util.concurrent.CancellationException(
                                                        "JSON-RPC live downlink ended")
                                                : cause);
                            });
        }

        private void start(@Nullable ClientCallContext context) {
            try {
                @Nullable String tenant;
                StreamRequest request;
                if (openParams.input() != null) {
                    tenant = openParams.input().tenant();
                    request = new StreamRequest(tenant, new StreamRequest.Send(openParams.input()));
                } else {
                    ObserveTaskParams subscription =
                            Objects.requireNonNull(openParams.subscription(), "subscription");
                    tenant = subscription.tenant();
                    request = new StreamRequest(tenant, new StreamRequest.Subscribe(subscription));
                }
                PayloadAndHeaders payload =
                        applyInterceptors(
                                SEND_LIVE_MESSAGE_METHOD,
                                ProtoUtils.ToProto.streamRequest(request),
                                tenant,
                                agentCard,
                                context);
                String requestId = UUID.randomUUID().toString();
                SSEEventListener listener =
                        new SSEEventListener(protocolVersion, requestId, observation);
                A2AHttpClient.PostBuilder builder =
                        createPostBuilder(
                                requestUrl(tenant),
                                payload,
                                SEND_LIVE_MESSAGE_METHOD,
                                false,
                                requestId);
                if (openingInput != null && !openingInput.markDispatched()) {
                    observation.fail(
                            new IllegalStateException(
                                    "JSON-RPC live opener was cancelled before dispatch"));
                    return;
                }
                A2AHttpClient.AsyncSSECall call =
                        builder.postAsyncSSECallStatusAware(
                                event -> listener.onMessage(event, null),
                                failure -> listener.onError(failure, null),
                                listener::onComplete);
                downlink.set(call);
                if (closed.get() || observation.completion().toCompletableFuture().isDone()) {
                    cancelDownlink();
                }
                httpLifecycle.track(call.completion(), this::close);
                call.completion()
                        .whenComplete(
                                (ignored, failure) -> {
                                    if (failure != null) {
                                        listener.onError(
                                                failure instanceof CompletionException
                                                                && failure.getCause() != null
                                                        ? failure.getCause()
                                                        : failure,
                                                null);
                                    } else {
                                        listener.onComplete();
                                    }
                                });
            } catch (IOException
                    | InterruptedException
                    | JsonProcessingException
                    | RuntimeException failure) {
                if (openingInput != null) {
                    openingInput.fail(
                            new A2AClientException(
                                    "Failed to prepare JSON-RPC live opener: " + failure,
                                    failure));
                }
                observation.fail(
                        new A2AClientException(
                                "Failed to start JSON-RPC live downlink: " + failure, failure));
            }
        }

        @Override
        public TransportObservation observation() {
            return observation;
        }

        @Override
        public @Nullable TransportInput openingInput() {
            return openingInput;
        }

        @Override
        public TransportInput submitInput(
                SendInputParams params,
                SpiCallOptions options,
                @Nullable ClientCallContext context) {
            AtomicReference<A2AHttpClient.AsyncPostCall> call = new AtomicReference<>();
            TransportInput input =
                    TransportInput.create(
                            UUID.randomUUID().toString(),
                            () -> {
                                A2AHttpClient.AsyncPostCall current = call.get();
                                if (current != null) current.cancel();
                            },
                            this::dispatchDecision);
            startInput(params, options, context, input, call);
            return input;
        }

        @Override
        public TransportInput submitInput(
                SendInputParams params,
                SpiCallOptions options,
                @Nullable ClientCallContext context,
                Duration remainingAdmissionDeadline,
                TransportInput.DispatchPermit dispatchPermit) {
            AtomicReference<A2AHttpClient.AsyncPostCall> call = new AtomicReference<>();
            TransportInput input =
                    TransportInput.create(
                            UUID.randomUUID().toString(),
                            () -> {
                                A2AHttpClient.AsyncPostCall current = call.get();
                                if (current != null) current.cancel();
                            },
                            dispatchPermit);
            if (remainingAdmissionDeadline.isNegative() || remainingAdmissionDeadline.isZero()) {
                input.seal(
                        TransportInput.DispatchDecision.DEADLINE_EXPIRED,
                        new TimeoutException("Live input admission deadline expired"));
            } else {
                startInput(params, options, context, input, call);
            }
            return input;
        }

        @Override
        public void submitPreparedInput(
                SendInputParams params,
                SpiCallOptions options,
                @Nullable ClientCallContext context,
                Duration remainingAdmissionDeadline,
                TransportInput input) {
            if (remainingAdmissionDeadline.isNegative() || remainingAdmissionDeadline.isZero()) {
                input.seal(
                        TransportInput.DispatchDecision.DEADLINE_EXPIRED,
                        new TimeoutException("Live input admission deadline expired"));
                return;
            }
            startInput(params, options, context, input, new AtomicReference<>());
        }

        private void startInput(
                SendInputParams params,
                SpiCallOptions options,
                @Nullable ClientCallContext context,
                TransportInput input,
                AtomicReference<A2AHttpClient.AsyncPostCall> callReference) {
            Objects.requireNonNull(params, "params");
            Objects.requireNonNull(options, "options");
            String taskId = liveInputTaskId(params);
            inputs.add(input);
            if (taskId != null) inputTaskIds.put(input, taskId);
            input.result()
                    .whenComplete(
                            (ignored, failure) -> {
                                inputs.remove(input);
                                inputTaskIds.remove(input);
                            });
            CompletableFuture<Void> write = new CompletableFuture<>();
            synchronized (inputLock) {
                if (closed.get() || inputClosed.get()) {
                    input.seal(
                            TransportInput.DispatchDecision.SESSION_CLOSED,
                            new IllegalStateException("JSON-RPC live input leg is closed"));
                    return;
                }
                admittedWrites.add(write);
            }

            A2AHttpClient.PostBuilder builder;
            String requestId = UUID.randomUUID().toString();
            try {
                StreamRequest request =
                        new StreamRequest(params.tenant(), new StreamRequest.Send(params));
                PayloadAndHeaders payload =
                        applyInterceptors(
                                SEND_LIVE_MESSAGE_METHOD,
                                ProtoUtils.ToProto.streamRequest(request),
                                params.tenant(),
                                agentCard,
                                context);
                builder =
                        createPostBuilder(
                                requestUrl(params.tenant()),
                                payload,
                                SEND_LIVE_MESSAGE_METHOD,
                                postRedirectPolicy.allows(payload),
                                requestId);
            } catch (JsonProcessingException | RuntimeException failure) {
                input.fail(
                        new A2AClientException(
                                "Failed to prepare JSON-RPC live input: " + failure, failure));
                finishWrite(write);
                return;
            }

            if (!input.markDispatched()) {
                finishWrite(write);
                return;
            }
            try {
                A2AHttpClient.AsyncPostCall call = builder.postAsyncResponse();
                callReference.set(call);
                inputCalls.add(call);
                if (closed.get()) call.cancel();
                CompletableFuture<A2AHttpResponse> response = call.response();
                inputResponses.add(response);
                httpLifecycle.track(response.handle((ignored, failure) -> null), call::cancel);
                finishWrite(write);
                response.whenComplete(
                        (httpResponse, failure) -> {
                            inputResponses.remove(response);
                            inputCalls.remove(call);
                            if (!closed.get() && input.currentResult() == null) {
                                Throwable cause =
                                        failure == null
                                                ? httpResponse == null
                                                        ? new IllegalStateException(
                                                                "Empty JSON-RPC live input"
                                                                        + " response")
                                                        : httpResponse.success()
                                                                ? validateLiveAck(
                                                                        httpResponse.body(),
                                                                        requestId)
                                                                : liveInputHttpFailure(
                                                                        httpResponse, requestId)
                                                : failure instanceof CompletionException
                                                                && failure.getCause() != null
                                                        ? failure.getCause()
                                                        : failure;
                                input.complete(
                                        TransportInputResult.indeterminate(taskId, null, cause));
                            }
                        });
            } catch (IOException | InterruptedException | RuntimeException failure) {
                input.complete(
                        TransportInputResult.indeterminate(
                                taskId,
                                null,
                                new A2AClientException(
                                        "Failed to start JSON-RPC live input: " + failure,
                                        failure)));
                finishWrite(write);
            }
        }

        private @Nullable Throwable validateLiveAck(String body, String requestId) {
            try {
                JsonRpcCorrelation.validate(body, requestId);
                return null;
            } catch (A2AClientException failure) {
                return failure;
            }
        }

        private Throwable liveInputHttpFailure(A2AHttpResponse response, String requestId) {
            try {
                JsonRpcCorrelation.validateIfErrorEnvelope(response.body(), requestId);
            } catch (A2AClientException mismatch) {
                return mismatch;
            }
            int status = response.status();
            return new A2AClientHTTPError(
                    status,
                    "Request failed with HTTP " + status,
                    response.body(),
                    response.headers().toMap());
        }

        private void finishWrite(CompletableFuture<Void> write) {
            admittedWrites.remove(write);
            write.complete(null);
        }

        private TransportInput.DispatchDecision dispatchDecision() {
            return closed.get()
                    ? TransportInput.DispatchDecision.SESSION_CLOSED
                    : TransportInput.DispatchDecision.PERMITTED;
        }

        private void cancelDownlink() {
            A2AHttpClient.AsyncSSECall call = downlink.get();
            if (call != null && downlinkCancelled.compareAndSet(false, true)) call.cancel();
        }

        @Override
        public CompletableFuture<Void> halfCloseInput() {
            CompletableFuture<?>[] writes;
            synchronized (inputLock) {
                inputClosed.set(true);
                writes = admittedWrites.toArray(CompletableFuture[]::new);
            }
            CompletableFuture<Void> drain =
                    CompletableFuture.allOf(writes)
                    .thenCompose(
                            ignored -> {
                                CompletableFuture<?>[] responses =
                                        inputResponses.toArray(CompletableFuture[]::new);
                                return CompletableFuture.allOf(responses);
                            });
            halfCloseDrains.add(drain);
            drain.whenComplete((ignored, failure) -> halfCloseDrains.remove(drain));
            if (closed.get()) drain.complete(null);
            return drain;
        }

        @Override
        public void close() {
            closeWithCause(
                    new java.util.concurrent.CancellationException("JSON-RPC live session closed"));
        }

        private void closeWithCause(Throwable cause) {
            synchronized (inputLock) {
                if (!closed.compareAndSet(false, true)) return;
                inputClosed.set(true);
            }
            Throwable failure = null;
            try {
                observation.cancel();
            } catch (RuntimeException | Error cancellationFailure) {
                failure = accumulateCleanupFailure(failure, cancellationFailure);
            }
            try {
                cancelDownlink();
            } catch (RuntimeException | Error cancellationFailure) {
                failure = accumulateCleanupFailure(failure, cancellationFailure);
            }
            for (A2AHttpClient.AsyncPostCall call : inputCalls) {
                try {
                    call.cancel();
                } catch (RuntimeException | Error cancellationFailure) {
                    failure = accumulateCleanupFailure(failure, cancellationFailure);
                }
            }
            for (CompletableFuture<Void> write : admittedWrites) finishWrite(write);
            for (TransportInput input : inputs) {
                if (input.currentResult() == null) {
                    input.complete(
                            TransportInputResult.indeterminate(
                                    input == openingInput
                                            ? openingTaskId()
                                            : inputTaskIds.get(input),
                                    null,
                                    cause));
                }
            }
            inputCalls.clear();
            inputResponses.clear();
            for (CompletableFuture<Void> drain : halfCloseDrains) {
                drain.complete(null);
            }
            halfCloseDrains.clear();
            inputs.clear();
            inputTaskIds.clear();
            activeLiveSessions.remove(this);
            if (failure != null) {
                if (cause != failure) cause.addSuppressed(failure);
                if (failure instanceof Error error) throw error;
                throw new IllegalStateException(
                        "Failed to cancel one or more JSON-RPC live calls", failure);
            }
        }

        private @Nullable String openingTaskId() {
            if (openParams.input() != null) return liveInputTaskId(openParams.input());
            return Objects.requireNonNull(openParams.subscription(), "subscription").id();
        }

        private Throwable accumulateCleanupFailure(@Nullable Throwable aggregate, Throwable next) {
            if (aggregate == null) return next;
            if (aggregate != next) {
                for (Throwable suppressed : aggregate.getSuppressed()) {
                    if (suppressed == next) return aggregate;
                }
                aggregate.addSuppressed(next);
            }
            return aggregate;
        }
    }

    private static @Nullable String liveInputTaskId(SendInputParams input) {
        if (input.message() != null && input.message().taskId() != null)
            return input.message().taskId();
        return input.artifactUpdates().isEmpty() ? null : input.artifactUpdates().get(0).taskId();
    }

    private static Throwable accumulateCleanupFailure(
            @Nullable Throwable aggregate, Throwable next) {
        if (aggregate == null) return next;
        if (aggregate != next) {
            for (Throwable suppressed : aggregate.getSuppressed()) {
                if (suppressed == next) return aggregate;
            }
            aggregate.addSuppressed(next);
        }
        return aggregate;
    }

    /**
     * Closes active streams, reporting normal completion to their terminal handlers before
     * cancelling the HTTP requests. This preserves the JSON-RPC shutdown behavior; REST
     * transports instead report cancellation to their handlers.
     */
    @Override
    public void close() {
        Throwable failure = null;
        for (JsonRpcLiveSession session : activeLiveSessions) {
            try {
                session.close();
            } catch (RuntimeException | Error closeFailure) {
                failure = accumulateCleanupFailure(failure, closeFailure);
            }
        }
        for (TransportObservation observation : activeInputObservations) {
            try {
                observation.cancel();
            } catch (RuntimeException | Error closeFailure) {
                failure = accumulateCleanupFailure(failure, closeFailure);
            }
        }
        try {
            httpLifecycle.close();
        } catch (RuntimeException | Error closeFailure) {
            failure = accumulateCleanupFailure(failure, closeFailure);
        }
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof RuntimeException runtimeFailure) {
            throw runtimeFailure;
        }
        if (failure != null) {
            throw new IllegalStateException(
                    "Failed to close JSON-RPC transport resources", failure);
        }
    }

    private PayloadAndHeaders applyInterceptors(String methodName, Message payload, @Nullable String requestTenant,
            @Nullable AgentCard agentCard, @Nullable ClientCallContext context) {
        return ClientRequestInterceptors.apply(ClientRequestInterceptors.Request.builder(methodName, payload.toBuilder(),
                RequestTenant::setOnBuilder, RequestTenant::canonicalizeUnchanged)
                .interceptors(interceptors).destination(agentInterface.url()).requestTenant(requestTenant)
                .defaultTenant(agentInterface.tenant()).headers(getHttpHeaders(context)).agentCard(agentCard)
                .context(context).build()).payloadAndHeaders();
    }

    private String sendPostRequest(String url, PayloadAndHeaders payloadAndHeaders, String method) throws IOException, InterruptedException, JsonProcessingException {
        return sendPostRequest(url, payloadAndHeaders, method, UUID.randomUUID().toString());
    }

    private String sendPostRequest(String url, PayloadAndHeaders payloadAndHeaders, String method, String requestId)
            throws IOException, InterruptedException, JsonProcessingException {
        A2AHttpClient.PostBuilder builder = createPostBuilder(url, payloadAndHeaders, method,
                postRedirectPolicy.allows(payloadAndHeaders), requestId);
        A2AHttpResponse response = builder.post();
        if (!response.success()) {
            JsonRpcCorrelation.validateIfErrorEnvelope(response.body(), requestId);
            int status = response.status();
            String message = "Request failed with HTTP " + status;
            throw postRedirectPolicy.explain(new A2AClientException(message,
                    new A2AClientHTTPError(status, message, response.body(), response.headers().toMap())), status, payloadAndHeaders);
        }
        JsonRpcCorrelation.validate(response.body(), requestId);
        return response.body();
    }

    private A2AHttpClient.PostBuilder createPostBuilder(
            String url, PayloadAndHeaders payloadAndHeaders, String method, boolean followRedirects, String requestId)
            throws JsonProcessingException {
        A2AHttpClient.PostBuilder postBuilder = httpClient.createPost()
                .url(url)
                .addHeader("Content-Type", "application/json")
                .followRedirects(followRedirects)
                .body(JSONRPCUtils.toJsonRPCRequest(requestId, method, InterceptorPayloads.cast(payloadAndHeaders.getPayload(), MessageOrBuilder.class)));

        for (Map.Entry<String, String> entry : payloadAndHeaders.getHeaders().entrySet()) {
            postBuilder.addHeader(entry.getKey(), entry.getValue());
        }

        return postBuilder;
    }

    /**
     * Unmarshals a JSON-RPC response string into a type-safe response object.
     * <p>
     * This method parses the JSON-RPC response body and returns the appropriate
     * response type based on the method parameter. If the response contains an error,
     * an A2AClientException is thrown.
     *
     * @param <T> the expected response type, must extend JSONRPCResponse
     * @param response the JSON-RPC response body as a string
     * @param method the method name used to determine the response type
     * @return the parsed response object of type T
     * @throws A2AClientException if the response contains an error or parsing fails
     * @throws JsonProcessingException if the JSON cannot be processed
     */
    @SuppressWarnings("unchecked")
    private <T extends A2AResponse<?>> T unmarshalResponse(String response, String method)
            throws A2AClientException, JsonProcessingException {
        A2AResponse<?> value = JSONRPCUtils.parseResponseBody(response, method);
        A2AError error = value.getError();
        if (error != null) {
            throw new A2AClientException(error.getMessage() + (!error.getDetails().isEmpty() ? ": " + error.getDetails() : ""), error);
        }
        // Safe cast: JSONRPCUtils.parseResponseBody returns the correct concrete type based on method
        return (T) value;
    }

    /** Milliseconds until the deadline, at least one; a deadline too far away to count never expires. */
    private static long millisUntil(Instant deadline) {
        try {
            return Math.max(1, Duration.between(Instant.now(), deadline).toMillis());
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    private String requestUrl(@Nullable String requestTenant) {
        if (ProtocolVersions.V1_0.equals(protocolVersion)
                && (agentInterface.tenant() == null || agentInterface.tenant().isBlank())) {
            return agentInterface.url();
        }
        return Utils.buildBaseUrl(agentInterface.url(), requestTenant);
    }

    private Map<String, String> getHttpHeaders(@Nullable ClientCallContext context) {
        return context != null ? context.getHeaders() : Map.of();
    }
}
