package org.a2aproject.sdk.client.transport.rest;

import static org.a2aproject.sdk.spec.A2AMethods.CANCEL_TASK_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.DELETE_TASK_PUSH_NOTIFICATION_CONFIG_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.GET_EXTENDED_AGENT_CARD_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.GET_TASK_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.GET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.LIST_TASK_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.LIST_TASK_PUSH_NOTIFICATION_CONFIG_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SEND_MESSAGE_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SEND_STREAMING_MESSAGE_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SUBSCRIBE_TO_TASK_METHOD;
import static org.a2aproject.sdk.util.Assert.checkNotNullParam;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.JsonFormat;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.a2aproject.sdk.client.http.A2AHttpClient;
import org.a2aproject.sdk.client.http.A2AHttpClientConfiguration;
import org.a2aproject.sdk.client.http.A2AHttpClientFactory;
import org.a2aproject.sdk.client.http.A2AHttpClientFactory.ClientSelection;
import org.a2aproject.sdk.client.http.A2AHttpResponse;
import org.a2aproject.sdk.client.http.HttpEndpoint;
import org.a2aproject.sdk.common.A2AHeaders;

import org.a2aproject.sdk.client.http.HttpStreamLifecycle;
import org.a2aproject.sdk.client.transport.rest.sse.SSEEventListener;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.ClientProtocolVersion;
import org.a2aproject.sdk.client.transport.spi.HttpTransportSecurity;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TaskDecodeEvidence;
import org.a2aproject.sdk.client.transport.spi.TransportCall;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportInput;
import org.a2aproject.sdk.client.transport.spi.TransportInputResult;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.TransportResult;
import org.a2aproject.sdk.client.transport.spi.VersionedClientTransport;
import org.a2aproject.sdk.client.transport.spi.PostRedirectPolicy;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallInterceptor;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientRequestInterceptors;
import org.a2aproject.sdk.client.transport.spi.interceptors.PayloadAndHeaders;
import org.a2aproject.sdk.grpc.utils.DecodedEvent;
import org.a2aproject.sdk.grpc.utils.DecodedTask;
import org.a2aproject.sdk.grpc.utils.DecodedTaskList;
import org.a2aproject.sdk.grpc.utils.ProtoJsonUtils;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.grpc.utils.StreamDecoder;
import org.a2aproject.sdk.grpc.utils.RequestTenant;
import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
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
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.InvalidAgentResponseError;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsResult;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.a2aproject.sdk.spec.util.Utils;
import org.a2aproject.sdk.util.InterceptorPayloads;
import org.jspecify.annotations.Nullable;

public class RestTransport implements VersionedClientTransport, AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(RestTransport.class.getName());
    private final String protocolVersion;
    private final A2AHttpClient httpClient;
    private final AgentInterface agentInterface;
    private @Nullable final List<ClientCallInterceptor> interceptors;
    private final AgentCard agentCard;
    private final Set<TransportObservation> activeObservations = ConcurrentHashMap.newKeySet();
    private final Set<RestLiveSession> activeLiveSessions = ConcurrentHashMap.newKeySet();
    private final PostRedirectPolicy postRedirectPolicy;
    private final String credentialDestination;

    private final HttpStreamLifecycle streams;

    /** Selects an advertised REST interface with protocol 1.1. */
    public RestTransport(AgentCard agentCard) {
        this(agentCard, ClientProtocolVersion.DEFAULT);
    }

    public RestTransport(AgentCard agentCard, String protocolVersion) {
        this(null, agentCard, ClientProtocolVersion.selectInterface(agentCard, "HTTP+JSON", protocolVersion), null);
    }

    public RestTransport(@Nullable A2AHttpClient httpClient, AgentCard agentCard,
            AgentInterface agentInterface, @Nullable List<ClientCallInterceptor> interceptors) {
        this(httpClient, agentCard, agentInterface, interceptors, false);
    }

    public RestTransport(@Nullable A2AHttpClient httpClient, AgentCard agentCard,
            AgentInterface agentInterface, @Nullable List<ClientCallInterceptor> interceptors,
            boolean followRedirects) {
        this(httpClient, agentCard, agentInterface, interceptors, followRedirects,
                () -> A2AHttpClientFactory.createWithOwnership(A2AHttpClientConfiguration.DEFAULT));
    }

    RestTransport(@Nullable A2AHttpClient httpClient, AgentCard agentCard, AgentInterface agentInterface,
            @Nullable List<ClientCallInterceptor> interceptors, boolean followRedirects,
            Supplier<ClientSelection> defaultClientFactory) {
        this(httpClient, agentCard, agentInterface, interceptors, new PostRedirectPolicy(followRedirects),
                defaultClientFactory);
    }

    RestTransport(@Nullable A2AHttpClient httpClient, AgentCard agentCard, AgentInterface agentInterface,
            @Nullable List<ClientCallInterceptor> interceptors, PostRedirectPolicy postRedirectPolicy,
            Supplier<ClientSelection> defaultClientFactory) {
        this.protocolVersion = ClientProtocolVersion.validate(agentInterface.protocolVersion());
        this.agentInterface = agentInterface;
        this.credentialDestination = HttpEndpoint.normalizeRest(this.agentInterface.url());
        ClientSelection selected = httpClient == null ? defaultClientFactory.get() : new ClientSelection(httpClient, false);
        this.httpClient = selected.client();
        this.streams = new HttpStreamLifecycle(selected);
        this.agentCard = agentCard;
        this.interceptors = interceptors == null ? null : List.copyOf(interceptors);
        this.postRedirectPolicy = postRedirectPolicy.withInterceptors(this.interceptors);
    }

    @Override
    public String protocolVersion() {
        return protocolVersion;
    }

    @Override
    public TransportLiveSession openLive(LiveOpenParams params, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        checkNotNullParam("params", params);
        checkNotNullParam("options", options);
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Live sessions require protocol version 1.1");
        }
        RestLiveSession session = new RestLiveSession(params, options);
        activeLiveSessions.add(session);
        session.start(context);
        return session;
    }

    @Override
    public Set<ClientFeature> capabilities() {
        if (ProtocolVersions.V1_1.equals(protocolVersion)) {
            return Set.of(ClientFeature.ORDINARY, ClientFeature.GUARDED_INPUT, ClientFeature.ARTIFACT_INPUT,
                    ClientFeature.UNKNOWN_VARIANT_SKIP);
        }
        return Set.of(ClientFeature.ORDINARY);
    }

    @Override
    public EventKind sendMessage(MessageSendParams messageSendParams, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("messageSendParams", messageSendParams);
        org.a2aproject.sdk.grpc.SendMessageRequest.Builder builder =
                org.a2aproject.sdk.grpc.SendMessageRequest.newBuilder(ProtoUtils.ToProto.sendMessageRequest(messageSendParams));
        PreparedRequest call = prepareRequest(messageSendParams.tenant(), SEND_MESSAGE_METHOD, builder, context);
        PayloadAndHeaders payloadAndHeaders = call.payloadAndHeaders();
        try {
            InterceptorPayloads.cast(payloadAndHeaders.getPayload(), org.a2aproject.sdk.grpc.SendMessageRequestOrBuilder.class);
            String httpResponseBody = sendPostRequest(call.baseUrl() + "/message:send", payloadAndHeaders);
            org.a2aproject.sdk.grpc.SendMessageResponse.Builder responseBuilder = org.a2aproject.sdk.grpc.SendMessageResponse.newBuilder();
            ProtoJsonUtils.mergeIgnoringUnknownFields(httpResponseBody, responseBuilder);
            if (responseBuilder.hasMessage()) {
                return ProtoUtils.FromProto.message(responseBuilder.getMessage());
            }
            if (responseBuilder.hasTask()) {
                return ProtoUtils.FromProto.task(responseBuilder.getTask());
            }
            throw new A2AClientException("Failed to send message, wrong response:" + httpResponseBody);
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException | JsonProcessingException e) {
            throw new A2AClientException("Failed to send message: " + e, e);
        }
    }

    @Override
    public TransportCall<TransportResult<EventKind>> sendInput(SendInputParams request,
            SpiCallOptions options, @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        checkNotNullParam("options", options);
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Decoded unary send requires protocol version 1.1");
        }

        AtomicReference<A2AHttpClient.AsyncPostCall> requestCall = new AtomicReference<>();
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        TransportCall<TransportResult<EventKind>> call = TransportCall.create(() -> {
            cancellationRequested.set(true);
            A2AHttpClient.AsyncPostCall current = requestCall.get();
            if (current != null) {
                current.cancel();
            }
        });
        try {
            PayloadAndHeaders payloadAndHeaders = applyInterceptors(SEND_MESSAGE_METHOD,
                    ProtoUtils.ToProto.sendInputRequest(request), agentCard, context);
            String url = Utils.buildBaseUrl(agentInterface.url(), request.tenant()) + "/message:send";
            A2AHttpClient.AsyncPostCall current = createPostBuilder(url, payloadAndHeaders, false)
                    .postAsyncResponse();
            requestCall.set(current);
            if (cancellationRequested.get()) {
                current.cancel();
            }
            current.response().whenComplete((response, failure) -> {
                if (failure != null) {
                    Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                            ? failure.getCause() : failure;
                    call.fail(cause instanceof A2AClientException ? cause
                            : new A2AClientException("Failed to send input: " + cause, cause));
                } else if (response == null) {
                    call.fail(new A2AClientException("Failed to send input: empty response"));
                } else if (!response.success()) {
                    call.fail(RestErrorMapper.mapRestError(response));
                } else {
                    try {
                        DecodedEvent decoded = StreamDecoder.decodeSendResponseJson(response.body(), protocolVersion);
                        List<TaskDecodeEvidence> evidence = decoded.task() == null ? List.of()
                                : List.of(evidence(decoded.task()));
                        call.complete(new TransportResult<>(decoded.value(), evidence));
                    } catch (RuntimeException decodeFailure) {
                        call.fail(new A2AClientException(
                                "Failed to decode unary send response: " + decodeFailure, decodeFailure));
                    }
                }
            });
        } catch (IOException | InterruptedException | JsonProcessingException failure) {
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
                activeObservations.remove(current);
            }
        });
        observationReference.set(observation);
        activeObservations.add(observation);

        try {
            PayloadAndHeaders payloadAndHeaders = applyInterceptors(SEND_STREAMING_MESSAGE_METHOD,
                    ProtoUtils.ToProto.sendInputRequest(request), agentCard, context);
            SSEEventListener listener = new SSEEventListener(protocolVersion, observation);
            CompletableFuture<Void> cancellableFuture = cancellableSseFuture(requestCall);
            A2AHttpClient.AsyncSSECall call = createPostBuilder(
                    Utils.buildBaseUrl(agentInterface.url(), request.tenant()) + "/message:stream", payloadAndHeaders, false)
                    .postAsyncSSECallStatusAware(event -> listener.onMessage(event, cancellableFuture),
                            failure -> listener.onError(mapSseFailure(failure), cancellableFuture), listener::onComplete);
            requestCall.set(call);
            if (cancellationRequested.get() || observation.completion().toCompletableFuture().isDone()) {
                call.cancel();
            }
            call.completion().whenComplete((ignored, failure) -> {
                activeObservations.remove(observation);
                if (failure != null) {
                    listener.onError(mapSseFailure(failure), cancellableFuture);
                } else {
                    listener.onComplete();
                }
            });
        } catch (IOException | InterruptedException | JsonProcessingException | RuntimeException failure) {
            activeObservations.remove(observation);
            observation.fail(new A2AClientException("Failed to start streaming input: " + failure, failure));
        }
        return observation;
    }

    /**
     * Starts the ordinary subscription as a decoded observation. A cursor, including zero, is sent as the
     * {@code lastSeenGeneration} query parameter; a selected 1.0 transport keeps its callback-only subscription.
     */
    @Override
    public TransportObservation observe(ObserveTaskParams request, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        checkNotNullParam("options", options);
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Task observation requires protocol version 1.1");
        }
        TaskIdParams subscription = new TaskIdParams(request.id(), request.tenant());
        PayloadAndHeaders payloadAndHeaders;
        try {
            payloadAndHeaders = applyInterceptors(SUBSCRIBE_TO_TASK_METHOD,
                    ProtoUtils.ToProto.subscribeToTaskRequest(request), agentCard, context);
        } catch (RuntimeException failure) {
            TransportObservation failed = TransportObservation.create(options, () -> { });
            failed.fail(new A2AClientException("Failed to start task observation: " + failure, failure));
            return failed;
        }
        return startSubscription(subscription, request.lastSeenGeneration(), payloadAndHeaders, options);
    }

    private static CompletableFuture<Void> cancellableSseFuture(
            AtomicReference<A2AHttpClient.AsyncSSECall> requestCall) {
        return new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                A2AHttpClient.AsyncSSECall call = requestCall.get();
                if (call != null) {
                    call.cancel();
                }
                return super.cancel(mayInterruptIfRunning);
            }
        };
    }

    private static Throwable mapSseFailure(Throwable failure) {
        Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                ? failure.getCause() : failure;
        if (cause.getCause() instanceof A2AClientHTTPError httpError && httpError.getResponseBody() != null) {
            return RestErrorMapper.mapRestError(httpError.getResponseBody(), httpError.getCode(),
                    httpError.getResponseHeaders());
        }
        return cause;
    }

    @Override
    public void sendMessageStreaming(MessageSendParams messageSendParams, Consumer<StreamingEventKind> eventConsumer, Consumer<Throwable> errorConsumer, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", messageSendParams);
        checkNotNullParam("eventConsumer", eventConsumer);
        checkNotNullParam("messageSendParams", messageSendParams);
        org.a2aproject.sdk.grpc.SendMessageRequest.Builder builder =
                org.a2aproject.sdk.grpc.SendMessageRequest.newBuilder(ProtoUtils.ToProto.sendMessageRequest(messageSendParams));
        PreparedRequest call = prepareRequest(messageSendParams.tenant(), SEND_STREAMING_MESSAGE_METHOD, builder, context);
        PayloadAndHeaders payloadAndHeaders = call.payloadAndHeaders();
        AtomicReference<CompletableFuture<Void>> ref = new AtomicReference<>();
        SSEEventListener sseEventListener = new SSEEventListener(eventConsumer, errorConsumer);
        try {
            InterceptorPayloads.cast(payloadAndHeaders.getPayload(), org.a2aproject.sdk.grpc.SendMessageRequestOrBuilder.class);
            A2AHttpClient.PostBuilder postBuilder = createPostBuilder(call.baseUrl() + "/message:stream", payloadAndHeaders, false);
            CompletableFuture<Void> streamFuture = streams.track(postBuilder.postAsyncSSE(
                    event -> sseEventListener.onMessage(event, ref.get()),
                    throwable -> sseEventListener.onError(throwable, ref.get()),
                    () -> {
                        // Signal normal stream completion to error handler (null error means success)
                        sseEventListener.onComplete();
                    }), sseEventListener::onCancel);
            if (streamFuture != null) {
                ref.set(streamFuture);
            }
        } catch (IOException e) {
            throw new A2AClientException("Failed to send streaming message request: " + e, e);
        } catch (InterruptedException e) {
            throw new A2AClientException("Send streaming message request timed out: " + e, e);
        } catch (JsonProcessingException e) {
            throw new A2AClientException("Failed to process JSON for streaming message request: " + e, e);
        }
    }

    @Override
    public Task getTask(TaskQueryParams taskQueryParams, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("taskQueryParams", taskQueryParams);
        org.a2aproject.sdk.grpc.GetTaskRequest.Builder builder = org.a2aproject.sdk.grpc.GetTaskRequest.newBuilder();
        builder.setId(taskQueryParams.id());
        if (taskQueryParams.historyLength() != null) {
            builder.setHistoryLength(taskQueryParams.historyLength());
        }
        PreparedRequest call = prepareRequest(taskQueryParams.tenant(), GET_TASK_METHOD, builder, context);
        String baseUrl = call.baseUrl();
        PayloadAndHeaders payloadAndHeaders = call.payloadAndHeaders();
        try {
            org.a2aproject.sdk.grpc.GetTaskRequestOrBuilder effective = InterceptorPayloads.cast(payloadAndHeaders.getPayload(),
                    org.a2aproject.sdk.grpc.GetTaskRequestOrBuilder.class);
            StringBuilder url = new StringBuilder(baseUrl).append("/tasks/").append(pathSegment("taskId", effective.getId()));
            if (effective.hasHistoryLength()) {
                url.append("?historyLength=").append(effective.getHistoryLength());
            }
            A2AHttpClient.GetBuilder getBuilder = httpClient.createGet().url(url.toString());
            addStandardHeaders(getBuilder, payloadAndHeaders);
            A2AHttpResponse response = getBuilder.get();
            if (!response.success()) {
                throw RestErrorMapper.mapRestError(response);
            }
            String httpResponseBody = response.body();
            org.a2aproject.sdk.grpc.Task.Builder responseBuilder = org.a2aproject.sdk.grpc.Task.newBuilder();
            ProtoJsonUtils.mergeIgnoringUnknownFields(httpResponseBody, responseBuilder);
            return ProtoUtils.FromProto.task(responseBuilder);
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException e) {
            throw new A2AClientException("Failed to get task: " + e, e);
        }
    }

    @Override
    public TransportResult<Task> getTaskDecoded(TaskQueryParams request, @Nullable ClientCallContext context)
            throws A2AClientException {
        checkNotNullParam("request", request);
        requireDecodedOneOneRead();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(GET_TASK_METHOD,
                ProtoUtils.ToProto.getTaskRequest(request), agentCard, context);
        try {
            A2AHttpClient.GetBuilder getBuilder = httpClient.createGet().url(buildDecodedGetTaskUrl(request));
            addStandardHeaders(getBuilder, payloadAndHeaders);
            A2AHttpResponse response = getBuilder.get();
            if (!response.success()) {
                throw RestErrorMapper.mapRestError(response);
            }
            DecodedTask decoded = StreamDecoder.decodeTaskJson(response.body(), protocolVersion);
            return new TransportResult<>(decoded.task(), List.of(evidence(decoded)));
        } catch (A2AClientException failure) {
            throw failure;
        } catch (IOException | InterruptedException failure) {
            throw new A2AClientException("Failed to get decoded task: " + failure, failure);
        } catch (RuntimeException failure) {
            throw new A2AClientException("Failed to decode task response: " + failure, failure);
        }
    }

    @Override
    public TransportCall<TransportResult<Task>> getTaskAsync(TaskQueryParams request, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        checkNotNullParam("options", options);
        requireDecodedOneOneRead();

        AtomicReference<A2AHttpClient.AsyncGetCall> requestCall = new AtomicReference<>();
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        TransportCall<TransportResult<Task>> call = TransportCall.create(() -> {
            cancellationRequested.set(true);
            A2AHttpClient.AsyncGetCall current = requestCall.get();
            if (current != null) {
                current.cancel();
            }
        });
        try {
            PayloadAndHeaders payloadAndHeaders = applyInterceptors(GET_TASK_METHOD,
                    ProtoUtils.ToProto.getTaskRequest(request), agentCard, context);
            A2AHttpClient.GetBuilder getBuilder = httpClient.createGet().url(buildDecodedGetTaskUrl(request));
            addStandardHeaders(getBuilder, payloadAndHeaders);
            A2AHttpClient.AsyncGetCall current = getBuilder.getAsyncResponse();
            requestCall.set(current);
            if (cancellationRequested.get()) {
                current.cancel();
            }
            // The options' opening deadline bounds the whole read, a long-poll included (see SpiCallOptions.longPoll).
            current.response().orTimeout(millisUntil(options.openingDeadline()), TimeUnit.MILLISECONDS)
                    .whenComplete((response, failure) -> {
                if (failure != null) {
                    Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                            ? failure.getCause() : failure;
                    if (cause instanceof TimeoutException) {
                        current.cancel();
                        call.fail(new A2AClientException("Task read exceeded its deadline", cause));
                        return;
                    }
                    call.fail(new A2AClientException("Failed to get decoded task: " + cause, cause));
                } else if (response == null) {
                    call.fail(new A2AClientException("Failed to get decoded task: empty response"));
                } else if (!response.success()) {
                    call.fail(RestErrorMapper.mapRestError(response));
                } else {
                    try {
                        DecodedTask decoded = StreamDecoder.decodeTaskJson(response.body(), protocolVersion);
                        call.complete(new TransportResult<>(decoded.task(), List.of(evidence(decoded))));
                    } catch (RuntimeException decodeFailure) {
                        call.fail(new A2AClientException(
                                "Failed to decode async task response: " + decodeFailure, decodeFailure));
                    }
                }
            });
        } catch (IOException | InterruptedException failure) {
            call.fail(new A2AClientException("Failed to start async task request: " + failure, failure));
        } catch (RuntimeException failure) {
            call.fail(new A2AClientException("Failed to start async task request: " + failure, failure));
        }
        return call;
    }

    @Override
    public Task cancelTask(CancelTaskParams taskIdParams, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("taskIdParams", taskIdParams);
        org.a2aproject.sdk.grpc.CancelTaskRequest.Builder builder =
                org.a2aproject.sdk.grpc.CancelTaskRequest.newBuilder(ProtoUtils.ToProto.cancelTaskRequest(taskIdParams));
        PreparedRequest call = prepareRequest(taskIdParams.tenant(), CANCEL_TASK_METHOD, builder, context);
        String baseUrl = call.baseUrl();
        PayloadAndHeaders payloadAndHeaders = call.payloadAndHeaders();
        try {
            org.a2aproject.sdk.grpc.CancelTaskRequestOrBuilder effective = InterceptorPayloads.cast(payloadAndHeaders.getPayload(),
                    org.a2aproject.sdk.grpc.CancelTaskRequestOrBuilder.class);
            String url = baseUrl + "/tasks/" + pathSegment("taskId", effective.getId()) + ":cancel";
            String httpResponseBody = sendPostRequest(url, payloadAndHeaders);
            org.a2aproject.sdk.grpc.Task.Builder responseBuilder = org.a2aproject.sdk.grpc.Task.newBuilder();
            ProtoJsonUtils.mergeIgnoringUnknownFields(httpResponseBody, responseBuilder);
            return ProtoUtils.FromProto.task(responseBuilder);
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException | JsonProcessingException e) {
            throw new A2AClientException("Failed to cancel task: " + e, e);
        }
    }

    @Override
    public ListTasksResult listTasks(ListTasksParams request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        org.a2aproject.sdk.grpc.ListTasksRequest.Builder builder = org.a2aproject.sdk.grpc.ListTasksRequest.newBuilder();
        if (request.contextId() != null) {
            builder.setContextId(request.contextId());
        }
        if (request.status() != null) {
            builder.setStatus(ProtoUtils.ToProto.taskState(request.status()));
        }
        if (request.pageSize() != null) {
            builder.setPageSize(request.pageSize());
        }
        if (request.pageToken() != null) {
            builder.setPageToken(request.pageToken());
        }
        if (request.historyLength() != null) {
            builder.setHistoryLength(request.historyLength());
        }
        if (request.tenant() != null) {
            builder.setTenant(request.tenant());
        }
        if (request.includeArtifacts() != null) {
            builder.setIncludeArtifacts(request.includeArtifacts());
        }
        if (request.statusTimestampAfter() != null) {
            builder.setStatusTimestampAfter(Timestamp.newBuilder()
                    .setSeconds(request.statusTimestampAfter().getEpochSecond())
                    .setNanos(request.statusTimestampAfter().getNano())
                    .build());
        }
        PreparedRequest call = prepareRequest(request.tenant(), LIST_TASK_METHOD, builder, context);
        PayloadAndHeaders payloadAndHeaders = call.payloadAndHeaders();
        try {
            // Build query string
            org.a2aproject.sdk.grpc.ListTasksRequestOrBuilder effective = InterceptorPayloads.cast(payloadAndHeaders.getPayload(),
                    org.a2aproject.sdk.grpc.ListTasksRequestOrBuilder.class);
            StringBuilder urlBuilder = new StringBuilder(call.baseUrl());
            urlBuilder.append("/tasks");
            String queryParams = buildListTasksQueryString(effective, request, false);
            if (!queryParams.isEmpty()) {
                urlBuilder.append("?").append(queryParams);
            }

            A2AHttpClient.GetBuilder getBuilder = httpClient.createGet().url(urlBuilder.toString());
            addStandardHeaders(getBuilder, payloadAndHeaders);
            A2AHttpResponse response = getBuilder.get();
            if (!response.success()) {
                throw RestErrorMapper.mapRestError(response);
            }
            String httpResponseBody = response.body();
            org.a2aproject.sdk.grpc.ListTasksResponse.Builder responseBuilder = org.a2aproject.sdk.grpc.ListTasksResponse.newBuilder();
            ProtoJsonUtils.mergeIgnoringUnknownFields(httpResponseBody, responseBuilder);

            return new ListTasksResult(
                    responseBuilder.getTasksList().stream()
                            .map(ProtoUtils.FromProto::task)
                            .toList(),
                    responseBuilder.getTotalSize(),
                    responseBuilder.getTasksCount(),
                    responseBuilder.getNextPageToken().isEmpty() ? null : responseBuilder.getNextPageToken()
            );
        } catch (IOException | InterruptedException e) {
            throw new A2AClientException("Failed to list tasks: " + e, e);
        }
    }

    @Override
    public TransportResult<ListTasksResult> listTasksDecoded(ListTasksParams request,
            @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        requireDecodedOneOneRead();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(LIST_TASK_METHOD,
                ProtoUtils.ToProto.listTasksParams(request), agentCard, context);
        try {
            var effective = InterceptorPayloads.cast(payloadAndHeaders.getPayload(), org.a2aproject.sdk.grpc.ListTasksRequestOrBuilder.class);
            StringBuilder urlBuilder = new StringBuilder(Utils.buildBaseUrl(agentInterface.url(), effective.getTenant()));
            urlBuilder.append("/tasks");
            String queryParams = buildListTasksQueryString(effective, request, true);
            if (!queryParams.isEmpty()) {
                urlBuilder.append("?").append(queryParams);
            }
            A2AHttpClient.GetBuilder getBuilder = httpClient.createGet().url(urlBuilder.toString());
            addStandardHeaders(getBuilder, payloadAndHeaders);
            A2AHttpResponse response = getBuilder.get();
            if (!response.success()) {
                throw RestErrorMapper.mapRestError(response);
            }
            DecodedTaskList decoded = StreamDecoder.decodeTaskListJson(response.body(), protocolVersion);
            List<TaskDecodeEvidence> evidence = decoded.tasks().stream().map(RestTransport::evidence).toList();
            return new TransportResult<>(decoded.value(), evidence);
        } catch (A2AClientException failure) {
            throw failure;
        } catch (IOException | InterruptedException failure) {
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

    /** Milliseconds until the deadline, at least one; a deadline too far away to count never expires. */
    private static long millisUntil(Instant deadline) {
        try {
            return Math.max(1, Duration.between(Instant.now(), deadline).toMillis());
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    private String buildDecodedGetTaskUrl(TaskQueryParams request) {
        StringBuilder url = new StringBuilder(Utils.buildBaseUrl(agentInterface.url(), request.tenant()));
        url.append(String.format("/tasks/%1s", request.id()));
        java.util.List<String> queryParts = new java.util.ArrayList<>();
        if (request.historyLength() != null) {
            queryParts.add("historyLength=" + request.historyLength());
        }
        if (request.timelineLength() != null) {
            queryParts.add("timelineLength=" + request.timelineLength());
        }
        if (request.currentGeneration() != null) {
            queryParts.add("currentGeneration=" + request.currentGeneration());
        }
        if (!queryParts.isEmpty()) {
            url.append("?").append(String.join("&", queryParts));
        }
        return url.toString();
    }

    private static TaskDecodeEvidence evidence(DecodedTask decoded) {
        return new TaskDecodeEvidence(decoded.task().id(), decoded.notes().skippedTimelineGenerations(),
                decoded.notes().unknownSkipped());
    }

    
    private String buildListTasksQueryString(org.a2aproject.sdk.grpc.ListTasksRequestOrBuilder request, ListTasksParams original, boolean includeTimelineLength) {
        java.util.List<String> queryParts = new java.util.ArrayList<>();
        if (!request.getContextId().isEmpty() || "".equals(original.contextId())) {
            queryParts.add("contextId=" + URLEncoder.encode(request.getContextId(), StandardCharsets.UTF_8));
        }
        // Proto3 does not distinguish an explicitly set default status from a cleared status.
        if (request.getStatus() != org.a2aproject.sdk.grpc.TaskState.TASK_STATE_UNSPECIFIED
                || original.status() == org.a2aproject.sdk.spec.TaskState.TASK_STATE_UNSPECIFIED) {
            queryParts.add("status=" + URLEncoder.encode(request.getStatus().toString(), StandardCharsets.UTF_8));
        }
        addPagination(queryParts, request.hasPageSize() ? request.getPageSize() : null, request.getPageToken());
        if (request.hasHistoryLength()) {
            queryParts.add("historyLength=" + request.getHistoryLength());
        }
        if (includeTimelineLength && request.hasTimelineLength()) {
            queryParts.add("timelineLength=" + request.getTimelineLength());
        }
        if (request.hasStatusTimestampAfter()) {
            Timestamp timestamp = request.getStatusTimestampAfter();
            Instant instant = Instant.ofEpochSecond(timestamp.getSeconds(), timestamp.getNanos());
            queryParts.add("statusTimestampAfter=" + URLEncoder.encode(instant.toString(), StandardCharsets.UTF_8));
        }
        if (request.hasIncludeArtifacts()) {
            queryParts.add("includeArtifacts=" + request.getIncludeArtifacts());
        }
        return String.join("&", queryParts);
    }

    private String buildListPushNotificationConfigsQueryString(org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsRequestOrBuilder request) {
        List<String> queryParts = new ArrayList<>();
        addPagination(queryParts, request.getPageSize() > 0 ? request.getPageSize() : null, request.getPageToken());
        return String.join("&", queryParts);
    }

    // Protobuf getters return an empty string for an unset page token, never null.
    private static String pathSegment(String field, String value) {
        try {
            return HttpEndpoint.pathSegment(field, value);
        } catch (IllegalArgumentException e) {
            String message = e.getMessage() != null ? e.getMessage() : "Invalid resource identifier";
            throw new A2AClientException(message, new InvalidParamsError(message));
        }
    }

    private static void addPagination(List<String> queryParts, @Nullable Integer pageSize, String pageToken) {
        if (pageSize != null) {
            queryParts.add("pageSize=" + pageSize);
        }
        if (!pageToken.isEmpty()) {
            queryParts.add("pageToken=" + URLEncoder.encode(pageToken, StandardCharsets.UTF_8));
        }
    }

    @Override
    public TaskPushNotificationConfig createTaskPushNotificationConfiguration(TaskPushNotificationConfig request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        org.a2aproject.sdk.grpc.TaskPushNotificationConfig.Builder builder
                = ProtoUtils.ToProto.taskPushNotificationConfig(request).toBuilder();
        PreparedRequest call = prepareRequest(request.tenant(), SET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD, builder, context);
        PayloadAndHeaders payloadAndHeaders = call.payloadAndHeaders();
        try {
            org.a2aproject.sdk.grpc.TaskPushNotificationConfigOrBuilder effective = InterceptorPayloads.cast(payloadAndHeaders.getPayload(),
                    org.a2aproject.sdk.grpc.TaskPushNotificationConfigOrBuilder.class);
            StringBuilder url = new StringBuilder(call.baseUrl()).append("/tasks/").append(pathSegment("taskId", effective.getTaskId())).append("/pushNotificationConfigs");
            String httpResponseBody = sendPostRequest(url.toString(), payloadAndHeaders);
            org.a2aproject.sdk.grpc.TaskPushNotificationConfig.Builder responseBuilder = org.a2aproject.sdk.grpc.TaskPushNotificationConfig.newBuilder();
            ProtoJsonUtils.mergeIgnoringUnknownFields(httpResponseBody, responseBuilder);
            return ProtoUtils.FromProto.taskPushNotificationConfig(responseBuilder);
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException | JsonProcessingException e) {
            throw new A2AClientException("Failed to set task push notification config: " + e, e);
        }
    }

    @Override
    public TaskPushNotificationConfig getTaskPushNotificationConfiguration(GetTaskPushNotificationConfigParams request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        org.a2aproject.sdk.grpc.GetTaskPushNotificationConfigRequest.Builder builder
                = org.a2aproject.sdk.grpc.GetTaskPushNotificationConfigRequest.newBuilder();
        builder.setTaskId(request.taskId());
        String configId = request.id();
        if (configId != null && !configId.isEmpty()) {
            builder.setId(configId);
        }
        PreparedRequest call = prepareRequest(request.tenant(), GET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD, builder, context);
        try {
            org.a2aproject.sdk.grpc.GetTaskPushNotificationConfigRequestOrBuilder effective = InterceptorPayloads.cast(call.payloadAndHeaders().getPayload(),
                     org.a2aproject.sdk.grpc.GetTaskPushNotificationConfigRequestOrBuilder.class);
            StringBuilder url = new StringBuilder(call.baseUrl()).append("/tasks/").append(pathSegment("taskId", effective.getTaskId())).append("/pushNotificationConfigs/");
            if (!effective.getId().isEmpty()) {
                url.append(pathSegment("pushNotificationConfigId", effective.getId()));
            }
            A2AHttpClient.GetBuilder getBuilder = httpClient.createGet().url(url.toString());
            addStandardHeaders(getBuilder, call.payloadAndHeaders());
            A2AHttpResponse response = getBuilder.get();
            if (!response.success()) {
                throw RestErrorMapper.mapRestError(response);
            }
            String httpResponseBody = response.body();
            org.a2aproject.sdk.grpc.TaskPushNotificationConfig.Builder responseBuilder = org.a2aproject.sdk.grpc.TaskPushNotificationConfig.newBuilder();
            ProtoJsonUtils.mergeIgnoringUnknownFields(httpResponseBody, responseBuilder);
            return ProtoUtils.FromProto.taskPushNotificationConfig(responseBuilder);
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException e) {
            throw new A2AClientException("Failed to get push notifications: " + e, e);
        }
    }

    @Override
    public ListTaskPushNotificationConfigsResult listTaskPushNotificationConfigurations(ListTaskPushNotificationConfigsParams request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsRequest.Builder builder
                = org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsRequest.newBuilder();
        builder.setTaskId(request.id());
        if (request.tenant() != null) {
            builder.setTenant(request.tenant());
        }
        if (request.pageSize() > 0) {
            builder.setPageSize(request.pageSize());
        }
        if (request.pageToken() != null && !request.pageToken().isEmpty()) {
            builder.setPageToken(request.pageToken());
        }
        PreparedRequest call = prepareRequest(request.tenant(), LIST_TASK_PUSH_NOTIFICATION_CONFIG_METHOD, builder, context);
        String baseUrl = call.baseUrl();
        PayloadAndHeaders payloadAndHeaders = call.payloadAndHeaders();
        try {
            org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsRequestOrBuilder effective = InterceptorPayloads.cast(payloadAndHeaders.getPayload(),
                    org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsRequestOrBuilder.class);
            StringBuilder urlBuilder = new StringBuilder(baseUrl).append("/tasks/")
                    .append(pathSegment("taskId", effective.getTaskId())).append("/pushNotificationConfigs");
            String queryString = buildListPushNotificationConfigsQueryString(effective);
            if (!queryString.isEmpty()) {
                urlBuilder.append("?").append(queryString);
            }
            A2AHttpClient.GetBuilder getBuilder = httpClient.createGet().url(urlBuilder.toString());
            addStandardHeaders(getBuilder, payloadAndHeaders);
            A2AHttpResponse response = getBuilder.get();
            if (!response.success()) {
                throw RestErrorMapper.mapRestError(response);
            }
            String httpResponseBody = response.body();
            org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsResponse.Builder responseBuilder =  org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsResponse.newBuilder();
            ProtoJsonUtils.mergeIgnoringUnknownFields(httpResponseBody, responseBuilder);
            return ProtoUtils.FromProto.listTaskPushNotificationConfigsResult(responseBuilder);
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException e) {
            throw new A2AClientException("Failed to list push notifications: " + e, e);
        }
    }

    @Override
    public void deleteTaskPushNotificationConfigurations(DeleteTaskPushNotificationConfigParams request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        org.a2aproject.sdk.grpc.DeleteTaskPushNotificationConfigRequest.Builder builder = org.a2aproject.sdk.grpc.DeleteTaskPushNotificationConfigRequest.newBuilder()
                .setTaskId(request.taskId()).setId(request.id());
        PreparedRequest call = prepareRequest(request.tenant(), DELETE_TASK_PUSH_NOTIFICATION_CONFIG_METHOD, builder, context);
        String baseUrl = call.baseUrl();
        PayloadAndHeaders payloadAndHeaders = call.payloadAndHeaders();
        try {
            org.a2aproject.sdk.grpc.DeleteTaskPushNotificationConfigRequestOrBuilder effective = InterceptorPayloads.cast(payloadAndHeaders.getPayload(),
                    org.a2aproject.sdk.grpc.DeleteTaskPushNotificationConfigRequestOrBuilder.class);
            StringBuilder url = new StringBuilder(baseUrl).append("/tasks/").append(pathSegment("taskId", effective.getTaskId()))
                   .append("/pushNotificationConfigs/").append(pathSegment("pushNotificationConfigId", effective.getId()));
            A2AHttpClient.DeleteBuilder deleteBuilder = httpClient.createDelete().url(url.toString());
            addStandardHeaders(deleteBuilder, payloadAndHeaders);
            A2AHttpResponse response = deleteBuilder.delete();
            if (!response.success()) {
                throw RestErrorMapper.mapRestError(response);
            }
        } catch (A2AClientException e) {
            throw e;
        } catch (IOException | InterruptedException e) {
            throw new A2AClientException("Failed to delete push notification config: " + e, e);
        }
    }

    @Override
    public void subscribeToTask(TaskIdParams request, Consumer<StreamingEventKind> eventConsumer,
            Consumer<Throwable> errorConsumer, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        if (ProtocolVersions.V1_1.equals(protocolVersion)) {
            subscribeToTaskOneOne(request, eventConsumer, errorConsumer, context);
            return;
        }
        org.a2aproject.sdk.grpc.SubscribeToTaskRequest.Builder builder = org.a2aproject.sdk.grpc.SubscribeToTaskRequest.newBuilder();
        builder.setId(request.id());
        PreparedRequest call = prepareRequest(request.tenant(), SUBSCRIBE_TO_TASK_METHOD, builder, context);
        PayloadAndHeaders payloadAndHeaders = call.payloadAndHeaders();
        AtomicReference<CompletableFuture<Void>> ref = new AtomicReference<>();
        SSEEventListener sseEventListener = new SSEEventListener(eventConsumer, errorConsumer);
        try {
            org.a2aproject.sdk.grpc.SubscribeToTaskRequestOrBuilder effective = InterceptorPayloads.cast(payloadAndHeaders.getPayload(),
                    org.a2aproject.sdk.grpc.SubscribeToTaskRequestOrBuilder.class);
            String url = call.baseUrl() + "/tasks/" + pathSegment("taskId", effective.getId()) + ":subscribe";
            A2AHttpClient.PostBuilder postBuilder = createPostBuilder(url, payloadAndHeaders, false);
            CompletableFuture<Void> streamFuture = streams.track(postBuilder.postAsyncSSE(
                    event -> sseEventListener.onMessage(event, ref.get()),
                    throwable -> sseEventListener.onError(throwable, ref.get()),
                    () -> {
                        // Signal normal stream completion to error handler (null error means success)
                        sseEventListener.onComplete();
                    }), sseEventListener::onCancel);
            if (streamFuture != null) {
                ref.set(streamFuture);
            }
        } catch (IOException e) {
            throw new A2AClientException("Failed to send streaming message request: " + e, e);
        } catch (InterruptedException e) {
            throw new A2AClientException("Send streaming message request timed out: " + e, e);
        } catch (JsonProcessingException e) {
            throw new A2AClientException("Failed to process JSON for streaming message request: " + e, e);
        }
    }

    private void subscribeToTaskOneOne(TaskIdParams request, Consumer<StreamingEventKind> eventConsumer,
            Consumer<Throwable> errorConsumer, @Nullable ClientCallContext context) throws A2AClientException {
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(SUBSCRIBE_TO_TASK_METHOD,
                ProtoUtils.ToProto.subscribeToTaskRequest(request), agentCard, context);
        TransportObservation observation = startSubscription(request, null, payloadAndHeaders, SpiCallOptions.defaults());
        observation.frames().subscribe(new Flow.Subscriber<>() {
            private Flow.@Nullable Subscription subscription;
            private final AtomicBoolean terminalCallbackDelivered = new AtomicBoolean();

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                this.subscription = subscription;
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(TransportFrame frame) {
                if (frame.event() != null) {
                    eventConsumer.accept(frame.event());
                } else if (frame.streamError() != null
                        && terminalCallbackDelivered.compareAndSet(false, true)) {
                    String message = frame.streamError().message() == null
                            ? "Task subscription rejected" : frame.streamError().message();
                    errorConsumer.accept(new A2AClientException(message));
                    if (subscription != null) {
                        subscription.cancel();
                    }
                }
            }

            @Override
            public void onError(Throwable failure) {
                if (terminalCallbackDelivered.compareAndSet(false, true)) {
                    errorConsumer.accept(failure);
                }
            }

            @Override
            public void onComplete() {
                if (observation.completion().toCompletableFuture().join().kind() == TransportEnd.Kind.COMPLETED
                        && terminalCallbackDelivered.compareAndSet(false, true)) {
                    errorConsumer.accept(null);
                }
            }
        });
    }

    /** Opens the 1.1 GET subscription stream shared by the callback API and the decoded observation. */
    private TransportObservation startSubscription(TaskIdParams request, @Nullable Long lastSeenGeneration,
            PayloadAndHeaders payloadAndHeaders, SpiCallOptions options) {
        String url = Utils.buildBaseUrl(agentInterface.url(), request.tenant()) + "/tasks/" + request.id() + ":subscribe"
                + (lastSeenGeneration != null ? "?lastSeenGeneration=" + lastSeenGeneration : "");
        AtomicReference<A2AHttpClient.AsyncSSECall> requestCall = new AtomicReference<>();
        AtomicReference<TransportObservation> observationReference = new AtomicReference<>();
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        TransportObservation observation = TransportObservation.create(options, () -> {
            cancellationRequested.set(true);
            A2AHttpClient.AsyncSSECall current = requestCall.get();
            if (current != null) {
                current.cancel();
            }
            TransportObservation active = observationReference.get();
            if (active != null) {
                activeObservations.remove(active);
            }
        });
        observationReference.set(observation);
        activeObservations.add(observation);

        try {
            SSEEventListener listener = new SSEEventListener(protocolVersion, observation);
            CompletableFuture<Void> cancellableFuture = cancellableSseFuture(requestCall);
            A2AHttpClient.GetBuilder getBuilder = httpClient.createGet().url(url);
            addStandardHeaders(getBuilder, payloadAndHeaders);
            A2AHttpClient.AsyncSSECall call = getBuilder.getAsyncSSECallStatusAware(
                    event -> listener.onMessage(event, cancellableFuture),
                    failure -> listener.onError(mapSseFailure(failure), cancellableFuture), listener::onComplete);
            requestCall.set(call);
            if (cancellationRequested.get() || observation.completion().toCompletableFuture().isDone()) {
                call.cancel();
            }
            call.completion().whenComplete((ignored, failure) -> {
                activeObservations.remove(observation);
                if (failure != null) {
                    listener.onError(mapSseFailure(failure), cancellableFuture);
                } else {
                    listener.onComplete();
                }
            });
        } catch (IOException | InterruptedException | RuntimeException failure) {
            activeObservations.remove(observation);
            observation.fail(new A2AClientException("Failed to subscribe to task: " + failure, failure));
        }
        return observation;
    }

    @Override
    public AgentCard getExtendedAgentCard(GetExtendedAgentCardParams params, @Nullable ClientCallContext context) throws A2AClientException {
        try {
            org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest.Builder builder =
                    org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest.newBuilder();
            if (params.tenant() != null) {
                builder.setTenant(params.tenant());
            }
            PreparedRequest call = prepareRequest(params.tenant(), GET_EXTENDED_AGENT_CARD_METHOD, builder, context);
            InterceptorPayloads.cast(call.payloadAndHeaders().getPayload(),
                    org.a2aproject.sdk.grpc.GetExtendedAgentCardRequestOrBuilder.class);
            A2AHttpClient.GetBuilder getBuilder = httpClient.createGet().url(call.baseUrl() + "/extendedAgentCard");
            addStandardHeaders(getBuilder, call.payloadAndHeaders());
            A2AHttpResponse response = getBuilder.get();
            if (!response.success()) {
                throw RestErrorMapper.mapRestError(response);
            }
            String httpResponseBody = response.body();
            return JsonUtil.fromJson(httpResponseBody, AgentCard.class);
        } catch (IOException | InterruptedException | JsonProcessingException e) {
            throw new A2AClientException("Failed to get authenticated extended agent card: " + e, e);
        } catch (A2AClientError e) {
            throw new A2AClientException("Failed to get agent card: " + e, e);
        }
    }

    private final class RestLiveSession implements TransportLiveSession {
        private final LiveOpenParams openParams;
        private final TransportObservation observation;
        private final AtomicReference<A2AHttpClient.AsyncSSECall> downlink = new AtomicReference<>();
        private final Set<A2AHttpClient.AsyncPostCall> inputCalls = ConcurrentHashMap.newKeySet();
        private final Set<CompletableFuture<A2AHttpResponse>> inputResponses = ConcurrentHashMap.newKeySet();
        private final Set<CompletableFuture<Void>> admittedInputWrites = ConcurrentHashMap.newKeySet();
        private final Set<TransportInput> inputs = ConcurrentHashMap.newKeySet();
        private final Map<TransportInput, String> inputTaskIds = new ConcurrentHashMap<>();
        private final Object inputLifecycleLock = new Object();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean inputClosed = new AtomicBoolean();
        private final AtomicBoolean downlinkCancelled = new AtomicBoolean();
        private @Nullable TransportInput openingInput;

        private RestLiveSession(LiveOpenParams openParams, SpiCallOptions options) {
            this.openParams = openParams;
            this.observation = TransportObservation.create(options, this::cancelDownlink);
            if (openParams.input() != null) {
                this.openingInput = TransportInput.create(UUID.randomUUID().toString(), this::close);
                inputs.add(openingInput);
            }
            activeObservations.add(observation);
            observation.completion().whenComplete((end, failure) -> {
                activeObservations.remove(observation);
                Throwable cause = failure != null ? failure : end == null ? null : end.cause();
                closeWithCause(cause == null
                        ? new java.util.concurrent.CancellationException("REST live downlink ended") : cause);
            });
        }

        private void start(@Nullable ClientCallContext context) {
            try {
                org.a2aproject.sdk.spec.StreamRequest request;
                @Nullable String tenant;
                if (openParams.input() != null) {
                    tenant = openParams.input().tenant();
                    request = new org.a2aproject.sdk.spec.StreamRequest(tenant,
                            new org.a2aproject.sdk.spec.StreamRequest.Send(openParams.input()));
                } else {
                    org.a2aproject.sdk.spec.ObserveTaskParams subscription =
                            Objects.requireNonNull(openParams.subscription(), "subscription");
                    tenant = subscription.tenant();
                    request = new org.a2aproject.sdk.spec.StreamRequest(tenant,
                            new org.a2aproject.sdk.spec.StreamRequest.Subscribe(subscription));
                }
                PayloadAndHeaders payload = applyInterceptors("SendLiveMessage",
                        ProtoUtils.ToProto.streamRequest(request), agentCard, context);
                String url = Utils.buildBaseUrl(agentInterface.url(), tenant) + "/message:live";
                A2AHttpClient.PostBuilder builder = createLivePostBuilder(url, payload);
                SSEEventListener listener = new SSEEventListener(protocolVersion, observation);
                CompletableFuture<Void> cancellable = new CompletableFuture<>() {
                    @Override
                    public boolean cancel(boolean mayInterruptIfRunning) {
                        cancelDownlink();
                        return super.cancel(mayInterruptIfRunning);
                    }
                };
                if (openingInput != null && !openingInput.markDispatched()) {
                    observation.fail(new IllegalStateException("REST live opener was cancelled before dispatch"));
                    return;
                }
                A2AHttpClient.AsyncSSECall call = builder.postAsyncSSECallStatusAware(
                        event -> listener.onMessage(event, cancellable),
                        failure -> listener.onError(mapSseFailure(failure), cancellable), listener::onComplete);
                downlink.set(call);
                if (closed.get() || observation.completion().toCompletableFuture().isDone()) {
                    cancelDownlink();
                }
                streams.track(call.completion(), () -> {
                    observation.cancel();
                    cancelDownlink();
                });
                call.completion().whenComplete((ignored, failure) -> {
                    if (failure != null) {
                        listener.onError(mapSseFailure(failure), cancellable);
                    } else {
                        listener.onComplete();
                    }
                });
            } catch (IOException | InterruptedException | JsonProcessingException | RuntimeException failure) {
                observation.fail(new A2AClientException("Failed to start REST live downlink: " + failure, failure));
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
        public TransportInput submitInput(SendInputParams params, SpiCallOptions options,
                @Nullable ClientCallContext context) {
            AtomicReference<A2AHttpClient.AsyncPostCall> call = new AtomicReference<>();
            TransportInput input = TransportInput.create(UUID.randomUUID().toString(), () -> {
                A2AHttpClient.AsyncPostCall current = call.get();
                if (current != null) {
                    current.cancel();
                }
            }, this::dispatchDecision);
            startInput(params, options, context, input, false, call);
            return input;
        }

        @Override
        public TransportInput submitInput(SendInputParams params, SpiCallOptions options,
                @Nullable ClientCallContext context, Duration remainingAdmissionDeadline,
                TransportInput.DispatchPermit dispatchPermit) {
            AtomicReference<A2AHttpClient.AsyncPostCall> call = new AtomicReference<>();
            TransportInput input = TransportInput.create(UUID.randomUUID().toString(), () -> {
                A2AHttpClient.AsyncPostCall current = call.get();
                if (current != null) {
                    current.cancel();
                }
            }, dispatchPermit);
            if (remainingAdmissionDeadline.isNegative() || remainingAdmissionDeadline.isZero()) {
                input.seal(TransportInput.DispatchDecision.DEADLINE_EXPIRED,
                        new TimeoutException("Live input admission deadline expired"));
            } else {
                startInput(params, options, context, input, false, call);
            }
            return input;
        }

        @Override
        public void submitPreparedInput(SendInputParams params, SpiCallOptions options,
                @Nullable ClientCallContext context, Duration remainingAdmissionDeadline, TransportInput input) {
            startInput(params, options, context, input, true, new AtomicReference<>());
        }

        private void startInput(SendInputParams params, SpiCallOptions options,
                @Nullable ClientCallContext context, TransportInput input, boolean prepared,
                AtomicReference<A2AHttpClient.AsyncPostCall> callReference) {
            Objects.requireNonNull(params, "params");
            Objects.requireNonNull(options, "options");
            String taskId = inputTaskId(params);
            inputs.add(input);
            if (taskId != null) {
                inputTaskIds.put(input, taskId);
            }
            CompletableFuture<Void> inputWrite = new CompletableFuture<>();
            boolean admitted;
            synchronized (inputLifecycleLock) {
                admitted = !closed.get() && !inputClosed.get();
                if (admitted) {
                    admittedInputWrites.add(inputWrite);
                }
            }
            if (!admitted) {
                input.seal(TransportInput.DispatchDecision.SESSION_CLOSED,
                        new IllegalStateException("REST live input leg is closed"));
                return;
            }
            A2AHttpClient.PostBuilder builder;
            try {
                org.a2aproject.sdk.spec.StreamRequest request = new org.a2aproject.sdk.spec.StreamRequest(
                        params.tenant(), new org.a2aproject.sdk.spec.StreamRequest.Send(params));
                PayloadAndHeaders payload = applyInterceptors("SendLiveMessage",
                        ProtoUtils.ToProto.streamRequest(request), agentCard, context);
                builder = createLivePostBuilder(Utils.buildBaseUrl(agentInterface.url(), params.tenant())
                        + "/message:live", payload);
            } catch (IOException | JsonProcessingException | RuntimeException failure) {
                input.fail(new A2AClientException("Failed to prepare REST live input: " + failure, failure));
                finishInputWrite(inputWrite);
                return;
            }

            if (prepared) {
                input.onCancel(() -> {
                    A2AHttpClient.AsyncPostCall current = callReference.get();
                    if (current != null) {
                        current.cancel();
                    }
                });
            }
            if (!input.markDispatched()) {
                finishInputWrite(inputWrite);
                return;
            }
            try {
                A2AHttpClient.AsyncPostCall call = builder.postAsyncResponse();
                callReference.set(call);
                inputCalls.add(call);
                if (closed.get()) {
                    call.cancel();
                }
                CompletableFuture<A2AHttpResponse> response = call.response();
                inputResponses.add(response);
                streams.track(response.handle((ignored, failure) -> null), call::cancel);
                response.whenComplete((httpResponse, failure) -> {
                    inputResponses.remove(response);
                    inputCalls.remove(call);
                    if (!closed.get() && input.currentResult() == null) {
                        input.complete(classifyShortCallResponse(params, input, taskId, httpResponse, failure));
                    }
                    finishInputWrite(inputWrite);
                });
            } catch (IOException | InterruptedException | RuntimeException failure) {
                input.complete(TransportInputResult.indeterminate(taskId, null,
                        new A2AClientException("Failed to start REST live input: " + failure, failure)));
                finishInputWrite(inputWrite);
            }
        }

        private void finishInputWrite(CompletableFuture<Void> inputWrite) {
            admittedInputWrites.remove(inputWrite);
            inputWrite.complete(null);
        }

        private TransportInput.DispatchDecision dispatchDecision() {
            return closed.get() || inputClosed.get() ? TransportInput.DispatchDecision.SESSION_CLOSED
                    : TransportInput.DispatchDecision.PERMITTED;
        }

        /**
         * Classifies one short-call response against its own request. The resolved HTTP call's response is
         * caller-local: a 2xx body carrying the mapped Task is that call's own whole-request commit
         * acknowledgement, and a definitive structured rejection proves that call's noncommit. Transport loss,
         * unmapped statuses, unparseable bodies, INTERNAL and agent-response errors stay INDETERMINATE because
         * they cannot exclude a post-commit outcome. This is a dev-1.1-informed draft choice under the pinned RC:
         * the controlled server returns the committed Task only after the whole batch commits, and G5-H
         * cross-exchange association is not claimed here.
         */
        private static TransportInputResult classifyShortCallResponse(SendInputParams params, TransportInput input,
                @Nullable String localTaskId, @Nullable A2AHttpResponse httpResponse, @Nullable Throwable failure) {
            String reference = shortCallReference(params, input);
            if (failure != null) {
                return TransportInputResult.indeterminate(localTaskId, reference,
                        failure instanceof CompletionException && failure.getCause() != null ? failure.getCause()
                                : failure);
            }
            if (httpResponse == null) {
                return TransportInputResult.indeterminate(localTaskId, reference,
                        new IllegalStateException("Empty REST live input response"));
            }
            if (httpResponse.success()) {
                Task acknowledged = parseAcknowledgedTask(httpResponse.body());
                if (acknowledged == null || acknowledged.id() == null || acknowledged.id().isBlank()) {
                    return TransportInputResult.indeterminate(localTaskId, reference,
                            new A2AClientException("REST live input response carried no mapped Task acknowledgement"));
                }
                return TransportInputResult.committed(acknowledged.id(), reference,
                        TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT);
            }
            A2AClientException mapped = RestErrorMapper.mapRestError(httpResponse);
            Throwable cause = mapped.getCause() != null ? mapped.getCause() : mapped;
            if (localTaskId != null && isDefinitiveRejection(cause)) {
                return TransportInputResult.rejected(localTaskId, reference, mapped);
            }
            return TransportInputResult.indeterminate(localTaskId, reference, mapped);
        }

        /** The caller-local reference of one short call: its message ID, else the input's local ID. */
        private static String shortCallReference(SendInputParams params, TransportInput input) {
            org.a2aproject.sdk.spec.Message message = params.message();
            return message != null && message.messageId() != null ? message.messageId() : input.localId();
        }

        /**
         * Definitive request-local noncommit evidence. INTERNAL may mask an unknown post-commit storage outcome on
         * the live short leg, and INVALID_AGENT_RESPONSE concerns output validation, so neither can prove noncommit.
         */
        private static boolean isDefinitiveRejection(Throwable cause) {
            return cause instanceof A2AError error && !(cause instanceof InternalError)
                    && !(cause instanceof InvalidAgentResponseError);
        }

        private static @Nullable Task parseAcknowledgedTask(@Nullable String body) {
            if (body == null || body.isBlank()) {
                return null;
            }
            try {
                org.a2aproject.sdk.grpc.Task.Builder builder = org.a2aproject.sdk.grpc.Task.newBuilder();
                ProtoJsonUtils.mergeIgnoringUnknownFields(body, builder);
                return ProtoUtils.FromProto.task(builder);
            } catch (RuntimeException | InvalidProtocolBufferException failure) {
                return null;
            }
        }

        private @Nullable String openingTaskId() {
            if (openParams.input() == null) {
                return Objects.requireNonNull(openParams.subscription(), "subscription").id();
            }
            return inputTaskId(openParams.input());
        }

        private void cancelDownlink() {
            A2AHttpClient.AsyncSSECall call = downlink.get();
            if (call != null && downlinkCancelled.compareAndSet(false, true)) {
                call.cancel();
            }
        }

        @Override
        public CompletableFuture<Void> halfCloseInput() {
            CompletableFuture<?>[] admittedWrites;
            synchronized (inputLifecycleLock) {
                inputClosed.set(true);
                admittedWrites = admittedInputWrites.toArray(CompletableFuture[]::new);
            }
            return CompletableFuture.allOf(admittedWrites).thenCompose(ignored -> {
                CompletableFuture<?>[] pendingResponses = inputResponses.toArray(CompletableFuture[]::new);
                return CompletableFuture.allOf(pendingResponses);
            });
        }

        @Override
        public void close() {
            closeWithCause(new java.util.concurrent.CancellationException("REST live session closed"));
        }

        private void closeWithCause(Throwable cause) {
            synchronized (inputLifecycleLock) {
                if (!closed.compareAndSet(false, true)) {
                    return;
                }
                inputClosed.set(true);
            }
            @Nullable Throwable cancellationFailures = null;
            try {
                observation.cancel();
            } catch (RuntimeException | Error failure) {
                cancellationFailures = accumulateCancellationFailure(cancellationFailures, failure);
            }
            try {
                cancelDownlink();
            } catch (RuntimeException | Error failure) {
                cancellationFailures = accumulateCancellationFailure(cancellationFailures, failure);
            }
            for (A2AHttpClient.AsyncPostCall call : inputCalls) {
                try {
                    call.cancel();
                } catch (RuntimeException | Error failure) {
                    cancellationFailures = accumulateCancellationFailure(cancellationFailures, failure);
                }
            }
            for (CompletableFuture<Void> inputWrite : admittedInputWrites) {
                finishInputWrite(inputWrite);
            }
            for (TransportInput input : inputs) {
                if (input.currentResult() == null) {
                    input.complete(TransportInputResult.indeterminate(
                            input == openingInput ? openingTaskId() : inputTaskIds.get(input), null,
                            cause));
                }
            }
            activeLiveSessions.remove(this);
            activeObservations.remove(observation);
            if (cancellationFailures != null) {
                if (cause != cancellationFailures) {
                    cause.addSuppressed(cancellationFailures);
                }
                LOGGER.log(Level.WARNING, "REST live session cleanup encountered cancellation failures",
                        cancellationFailures);
                if (cancellationFailures instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException("Failed to cancel one or more REST live session calls",
                        cancellationFailures);
            }
        }

        private @Nullable Throwable accumulateCancellationFailure(@Nullable Throwable aggregate,
                Throwable failure) {
            if (aggregate == null) {
                return failure;
            }
            if (aggregate != failure) {
                aggregate.addSuppressed(failure);
            }
            return aggregate;
        }
    }

    private A2AHttpClient.PostBuilder createLivePostBuilder(String url, PayloadAndHeaders payloadAndHeaders)
            throws InvalidProtocolBufferException, JsonProcessingException {
        String json = ProtoJsonUtils.toJson(JsonFormat.printer(), InterceptorPayloads.cast(
                payloadAndHeaders.getPayload(), MessageOrBuilder.class));
        A2AHttpClient.PostBuilder builder = httpClient.createPost().url(url)
                .addHeader("Content-Type", "application/a2a+json")
                .followRedirects(false).body(json);
        addStandardHeaders(builder, payloadAndHeaders);
        return builder;
    }

    private static @Nullable String inputTaskId(SendInputParams input) {
        if (input.message() != null && input.message().taskId() != null) {
            return input.message().taskId();
        }
        return input.artifactUpdates().get(0).taskId();
    }

    /**
     * Cancels active streams and releases the HTTP client created by this transport, if closeable.
     * Each interrupted stream receives a cancellation error through its terminal callback.
     * Subsequent close calls have no effect.
     */
    @Override
    public void close() {
        @Nullable Throwable cleanupFailure = null;
        for (RestLiveSession session : activeLiveSessions) {
            try {
                session.close();
            } catch (RuntimeException | Error failure) {
                cleanupFailure = accumulateCleanupFailure(cleanupFailure, failure);
            }
        }
        for (TransportObservation observation : activeObservations) {
            try {
                observation.cancel();
            } catch (RuntimeException | Error failure) {
                cleanupFailure = accumulateCleanupFailure(cleanupFailure, failure);
            }
        }
        try {
            streams.close();
        } catch (RuntimeException | Error failure) {
            cleanupFailure = accumulateCleanupFailure(cleanupFailure, failure);
        }
        if (cleanupFailure instanceof Error error) {
            throw error;
        }
        if (cleanupFailure != null) {
            throw (RuntimeException) cleanupFailure;
        }
    }

    private static @Nullable Throwable accumulateCleanupFailure(@Nullable Throwable aggregate, Throwable failure) {
        if (aggregate == null) {
            return failure;
        }
        if (aggregate != failure) {
            for (Throwable suppressed : aggregate.getSuppressed()) {
                if (suppressed == failure) {
                    return aggregate;
                }
            }
            aggregate.addSuppressed(failure);
        }
        return aggregate;
    }

    private PayloadAndHeaders applyInterceptors(String methodName, MessageOrBuilder payload,
            AgentCard agentCard, @Nullable ClientCallContext clientCallContext) {
        PayloadAndHeaders payloadAndHeaders = new PayloadAndHeaders(payload, ClientProtocolVersion.normalizeHeaders(getHttpHeaders(clientCallContext), protocolVersion));
        if (interceptors != null && !interceptors.isEmpty()) {
            for (ClientCallInterceptor interceptor : interceptors) {
                payloadAndHeaders = interceptor.intercept(credentialDestination, methodName,
                        payloadAndHeaders.getPayload(), payloadAndHeaders.getHeaders(), agentCard, clientCallContext,
                        agentInterface.tenant());
                payloadAndHeaders = new PayloadAndHeaders(payloadAndHeaders.getPayload(),
                        ClientProtocolVersion.normalizeHeaders(payloadAndHeaders.getHeaders(), protocolVersion));
            }
        }
        return payloadAndHeaders;
    }

    private record PreparedRequest(String baseUrl, PayloadAndHeaders payloadAndHeaders) {
    }

    private PreparedRequest prepareRequest(@Nullable String requestTenant, String methodName, Message.Builder payload,
            @Nullable ClientCallContext context) {
        ClientRequestInterceptors.RoutedRequest call = ClientRequestInterceptors.apply(
                ClientRequestInterceptors.Request.builder(methodName, payload,
                        RequestTenant::setOnBuilder, RequestTenant::canonicalizeUnchanged)
                        .interceptors(interceptors).destination(credentialDestination).requestTenant(requestTenant)
                        .defaultTenant(agentInterface.tenant()).headers(getHttpHeaders(context)).agentCard(agentCard)
                        .context(context).build());
        String tenant = call.tenant();
        String defaultTenant = Utils.canonicalizeTenant(agentInterface.tenant());
        String baseEndpoint = credentialDestination;
        boolean strippedDefaultTenant = defaultTenant != null
                && java.net.URI.create(baseEndpoint).getRawPath().endsWith("/" + defaultTenant);
        if (defaultTenant != null && strippedDefaultTenant) {
            // normalizeRest rejects queries and fragments, so the raw path ends the URL.
            baseEndpoint = baseEndpoint.substring(0, baseEndpoint.length() - defaultTenant.length() - 1);
        }
        String tenantPath = tenant == null ? "" : "/" + tenant;
        String baseUrl = !strippedDefaultTenant && baseEndpoint.endsWith(tenantPath) ? baseEndpoint : baseEndpoint + tenantPath;
        return new PreparedRequest(baseUrl, call.payloadAndHeaders());
    }

    private String sendPostRequest(String url, PayloadAndHeaders payloadAndHeaders) throws IOException, InterruptedException, JsonProcessingException {
        MessageOrBuilder payload = InterceptorPayloads.cast(payloadAndHeaders.getPayload(), MessageOrBuilder.class);
        String body = ProtoJsonUtils.toJson(JsonFormat.printer(), payload);
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(body);
        }
        A2AHttpClient.PostBuilder builder = buildPost(url, payloadAndHeaders, body, postRedirectPolicy.allows(payloadAndHeaders));
        A2AHttpResponse response = builder.post();
        if (!response.success()) {
            if (LOGGER.isLoggable(Level.FINE)) {
                LOGGER.fine("Error on POST processing " + body);
            }
            throw postRedirectPolicy.explain(RestErrorMapper.mapRestError(response), response.status(), payloadAndHeaders);
        }
        return response.body();
    }

    private A2AHttpClient.PostBuilder createPostBuilder(
            String url, PayloadAndHeaders payloadAndHeaders, boolean followRedirects)
            throws JsonProcessingException, InvalidProtocolBufferException {
        String body = ProtoJsonUtils.toJson(JsonFormat.printer(), InterceptorPayloads.cast(payloadAndHeaders.getPayload(), MessageOrBuilder.class));
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.fine(body);
        }
        return buildPost(url, payloadAndHeaders, body, followRedirects);
    }

    private A2AHttpClient.PostBuilder buildPost(
            String url, PayloadAndHeaders payloadAndHeaders, String body, boolean followRedirects)
            throws JsonProcessingException {
        A2AHttpClient.PostBuilder postBuilder = httpClient.createPost()
                .url(url)
                .addHeader("Content-Type", "application/json")
                .followRedirects(followRedirects)
                .body(body);

        for (Map.Entry<String, String> entry : payloadAndHeaders.getHeaders().entrySet()) {
            postBuilder.addHeader(entry.getKey(), entry.getValue());
        }
        return postBuilder;
    }

    private static <T extends A2AHttpClient.Builder<T>> void addStandardHeaders(T builder, PayloadAndHeaders payloadAndHeaders) {
        builder.addHeader(A2AHeaders.A2A_VERSION, AgentInterface.CURRENT_PROTOCOL_VERSION);
        for (Map.Entry<String, String> entry : payloadAndHeaders.getHeaders().entrySet()) {
            builder.addHeader(entry.getKey(), entry.getValue());
        }
    }

    private Map<String, String> getHttpHeaders(@Nullable ClientCallContext context) {
        return context != null ? context.getHeaders() : Map.of();
    }
}
