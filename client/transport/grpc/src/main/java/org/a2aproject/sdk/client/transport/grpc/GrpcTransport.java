package org.a2aproject.sdk.client.transport.grpc;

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

import io.grpc.Channel;
import io.grpc.Metadata;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.ClientProtocolVersion;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TaskDecodeEvidence;
import org.a2aproject.sdk.client.transport.spi.TransportCall;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.TransportResult;
import org.a2aproject.sdk.client.transport.spi.VersionedClientTransport;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallInterceptor;
import org.a2aproject.sdk.client.transport.spi.interceptors.PayloadAndHeaders;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.A2AServiceGrpc.A2AServiceBlockingV2Stub;
import org.a2aproject.sdk.grpc.A2AServiceGrpc.A2AServiceStub;
import org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest;
import org.a2aproject.sdk.grpc.utils.DecodedEvent;
import org.a2aproject.sdk.grpc.utils.DecodedTask;
import org.a2aproject.sdk.grpc.utils.DecodedTaskList;
import org.a2aproject.sdk.grpc.utils.ProtoUtils.FromProto;
import org.a2aproject.sdk.grpc.utils.ProtoUtils.ToProto;
import org.a2aproject.sdk.grpc.utils.StreamDecodeResult;
import org.a2aproject.sdk.grpc.utils.StreamDecoder;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.DeleteTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.GetExtendedAgentCardParams;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsResult;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamRequest;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.a2aproject.sdk.spec.util.Utils;
import org.a2aproject.sdk.util.InterceptorPayloads;
import org.jspecify.annotations.Nullable;

public class GrpcTransport implements VersionedClientTransport {

    private final String protocolVersion;
    private final OwnedGrpcChannel ownedChannel;
    private final A2AServiceBlockingV2Stub blockingStub;
    private final A2AServiceStub asyncStub;
    private final @Nullable List<ClientCallInterceptor> interceptors;
    private final AgentCard agentCard;
    private final String agentTenant;
    private final Set<TransportObservation> activeObservations = ConcurrentHashMap.newKeySet();
    private final Set<GrpcLiveSession> activeLiveSessions = ConcurrentHashMap.newKeySet();
    private final boolean liveFixtureEnabled;

    /** Creates a transport using protocol 1.1. Use the version overload to select 1.0. */
    public GrpcTransport(Channel channel, AgentCard agentCard) {
        this(channel, agentCard, ClientProtocolVersion.DEFAULT);
    }

    public GrpcTransport(Channel channel, AgentCard agentCard, String protocolVersion) {
        this(channel, ClientProtocolVersion.selectInterface(agentCard, "GRPC", protocolVersion), agentCard, null);
    }

    public GrpcTransport(Channel channel, AgentCard agentCard, @Nullable String agentTenant, @Nullable List<ClientCallInterceptor> interceptors) {
        this(channel, agentCard, agentTenant, interceptors, ClientProtocolVersion.DEFAULT);
    }

    public GrpcTransport(Channel channel, AgentCard agentCard, @Nullable String agentTenant,
            @Nullable List<ClientCallInterceptor> interceptors, String protocolVersion) {
        this(channel, selectTenantInterface(agentCard, agentTenant, protocolVersion), agentCard, interceptors);
    }

    /** Creates a transport using the supplied descriptor without selecting another card interface. */
    public static GrpcTransport forInterface(Channel channel, AgentCard agentCard, AgentInterface agentInterface,
            @Nullable List<ClientCallInterceptor> interceptors) {
        return forInterface(channel, agentCard, agentInterface, interceptors, false);
    }

    static GrpcTransport forInterface(Channel channel, AgentCard agentCard, AgentInterface agentInterface,
            @Nullable List<ClientCallInterceptor> interceptors, boolean liveFixtureEnabled) {
        return new GrpcTransport(channel, agentInterface, agentCard, interceptors, liveFixtureEnabled);
    }

    /** Creates a dedicated SDK-owned channel using protocol 1.1. */
    public static GrpcTransport createManaged(GrpcManagedChannelOptions options, AgentCard agentCard) {
        return createManaged(options, agentCard, ClientProtocolVersion.DEFAULT);
    }

    /** Creates a dedicated SDK-owned channel for the exact selected card interface. */
    public static GrpcTransport createManaged(GrpcManagedChannelOptions options, AgentCard agentCard, String protocolVersion) {
        checkNotNullParam("options", options);
        AgentInterface selected = ClientProtocolVersion.selectInterface(agentCard, "GRPC", protocolVersion);
        Utils.validateTenant(selected.tenant());
        Channel channel = OwnedGrpcChannel.factory(options).apply(selected.url());
        return new GrpcTransport(channel, selected, agentCard, null);
    }

    private GrpcTransport(Channel channel, AgentInterface agentInterface, AgentCard agentCard,
            @Nullable List<ClientCallInterceptor> interceptors) {
        this(channel, agentInterface, agentCard, interceptors, false);
    }

    private GrpcTransport(Channel channel, AgentInterface agentInterface, AgentCard agentCard,
            @Nullable List<ClientCallInterceptor> interceptors, boolean liveFixtureEnabled) {
        this.protocolVersion = ClientProtocolVersion.validate(agentInterface.protocolVersion());
        checkNotNullParam("channel", channel);
        checkNotNullParam("agentCard", agentCard);
        Utils.validateTenant(agentInterface.tenant());
        this.ownedChannel = OwnedGrpcChannel.claim(channel, agentInterface.url(), protocolVersion);
        this.asyncStub = A2AServiceGrpc.newStub(ownedChannel).withOption(OwnedGrpcChannel.VERSION_OPTION, protocolVersion);
        this.blockingStub = A2AServiceGrpc.newBlockingV2Stub(ownedChannel).withOption(OwnedGrpcChannel.VERSION_OPTION, protocolVersion);
        this.agentCard = agentCard;
        this.interceptors = interceptors;
        this.liveFixtureEnabled = liveFixtureEnabled && ProtocolVersions.V1_1.equals(protocolVersion);
        Utils.validateTenant(agentInterface.tenant());
        this.agentTenant = normalizeTenant(agentInterface.tenant());
    }

    private static AgentInterface selectTenantInterface(AgentCard card, @Nullable String tenant, String protocolVersion) {
        ClientProtocolVersion.validate(protocolVersion);
        Utils.validateTenant(tenant);
        String selectedTenant = normalizeTenant(tenant);
        return card.supportedInterfaces().stream()
                .filter(iface -> "GRPC".equals(iface.protocolBinding()) && protocolVersion.equals(iface.protocolVersion())
                        && selectedTenant.equals(normalizeTenant(iface.tenant())))
                .findFirst().orElseThrow(() -> new A2AClientException(
                        "No compatible GRPC interface for protocol version " + protocolVersion + " and tenant " + selectedTenant));
    }

    private static String normalizeTenant(@Nullable String tenant) {
        return tenant == null || tenant.isBlank() ? "" : tenant;
    }

    @Override
    public String protocolVersion() {
        return protocolVersion;
    }

    @Override
    public Set<ClientFeature> capabilities() {
        if (ProtocolVersions.V1_1.equals(protocolVersion)) {
            return liveFixtureEnabled
                    ? Set.of(ClientFeature.ORDINARY, ClientFeature.GUARDED_INPUT, ClientFeature.ARTIFACT_INPUT,
                            ClientFeature.UNKNOWN_VARIANT_SKIP, ClientFeature.LIVE)
                    : Set.of(ClientFeature.ORDINARY, ClientFeature.GUARDED_INPUT, ClientFeature.ARTIFACT_INPUT,
                            ClientFeature.UNKNOWN_VARIANT_SKIP);
        }
        return Set.of(ClientFeature.ORDINARY);
    }

    /**
     * Resolves the tenant to use, preferring the request tenant over the agent default.
     *
     * @param requestTenant the tenant from the request, may be null or blank
     * @return the tenant to use (request tenant if provided, otherwise agent default)
     */
    private String resolveTenant(@Nullable String requestTenant) {
        return (requestTenant == null || requestTenant.isBlank()) ? agentTenant : requestTenant;
    }

    @Override
    public TransportLiveSession openLive(LiveOpenParams params, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        checkNotNullParam("params", params);
        checkNotNullParam("options", options);
        if (!liveFixtureEnabled || !ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("gRPC live sessions require the opt-in 1.1 fixture mode");
        }
        // T07b: openers may carry a message plus artifact updates, or target an existing task with
        // artifact updates only. A taskless artifact-only opener is refused before any RPC, and the
        // opener's artifact task identity is validated before dispatch (T07b R3 correction).
        if (params.input() != null) {
            SendInputParams opening = params.input();
            if (opening.message() == null && opening.artifactUpdates().isEmpty()) {
                throw new A2AClientException("A live gRPC opener requires a message or artifact updates");
            }
            String identityError = liveOpenerIdentityError(opening);
            if (identityError != null) {
                throw new A2AClientException(identityError);
            }
        }
        String tenant = params.input() != null ? resolveTenant(params.input().tenant())
                : resolveTenant(Objects.requireNonNull(params.subscription()).tenant());
        StreamRequest request = params.input() != null
                ? new StreamRequest(tenant, new StreamRequest.Send(withTenant(params.input(), tenant)))
                : new StreamRequest(tenant, new StreamRequest.Subscribe(
                        new ObserveTaskParams(Objects.requireNonNull(params.subscription()).id(),
                                params.subscription().lastSeenGeneration(), tenant)));
        org.a2aproject.sdk.grpc.StreamRequest encoded = ToProto.streamRequest(request);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors("SendLiveMessage", encoded, agentCard, context);
        org.a2aproject.sdk.grpc.StreamRequest effective = interceptedPayload(payloadAndHeaders, encoded);
        // Decode the interceptor result before opening the call so malformed known payloads fail locally.
        StreamRequest decoded;
        try {
            decoded = FromProto.streamRequest(effective);
        } catch (IllegalArgumentException | InvalidParamsError malformed) {
            throw new A2AClientException(
                    "gRPC live opener interceptor produced a malformed payload: " + malformed.getMessage());
        }
        // T07b R3 correction: post-interceptor opener validation. The interceptor result must keep one
        // task identity: no other task may be accepted by the opener after a rewrite.
        if (params.input() != null && decoded.payload() instanceof StreamRequest.Send send) {
            String identityError = liveOpenerIdentityError(send.sendMessage());
            if (identityError != null) {
                throw new A2AClientException(
                        "gRPC live opener interceptor produced an invalid artifact task identity: " + identityError);
            }
        }
        if (!effective.getTenant().equals(tenant)
                || (params.input() != null && (!effective.hasSendMessage() || effective.hasSubscribe()))
                || (params.subscription() != null && (!effective.hasSubscribe() || effective.hasSendMessage()))
                || !tenant.equals(normalizeTenant(decoded.tenant()))
                || (decoded.payload() instanceof StreamRequest.Send send
                        && (!tenant.equals(normalizeTenant(send.sendMessage().tenant()))
                                || (send.sendMessage().message() == null
                                        && send.sendMessage().artifactUpdates().isEmpty())))
                || (decoded.payload() instanceof StreamRequest.Subscribe subscribe
                        && !tenant.equals(normalizeTenant(subscribe.subscribe().tenant())))
                || (params.input() != null && !sameLiveOpenerIdentity(encoded, effective))
                || (params.subscription() != null && !sameSubscriptionIdentity(encoded, effective))) {
            throw new A2AClientException("gRPC live opener interceptor produced an incompatible payload");
        }
        Map<String, String> headers = ClientProtocolVersion.normalizeHeaders(payloadAndHeaders.getHeaders(),
                protocolVersion);
        GrpcLiveSession session = new GrpcLiveSession(asyncStub, effective, options, tenant, headers,
                ownedChannel.authenticationHeaders(), activeObservations, activeLiveSessions);
        activeLiveSessions.add(session);
        session.start();
        return session;
    }

    private static SendInputParams withTenant(SendInputParams params, String tenant) {
        return new SendInputParams(params.message(), params.artifactUpdates(), params.configuration(), params.metadata(),
                tenant);
    }

    private static boolean sameLiveMessageIdentity(org.a2aproject.sdk.grpc.StreamRequest expected,
            org.a2aproject.sdk.grpc.StreamRequest actual) {
        if (!expected.hasSendMessage() || !actual.hasSendMessage()
                || !expected.getSendMessage().hasMessage() || !actual.getSendMessage().hasMessage()) {
            return false;
        }
        org.a2aproject.sdk.grpc.Message expectedMessage = expected.getSendMessage().getMessage();
        org.a2aproject.sdk.grpc.Message actualMessage = actual.getSendMessage().getMessage();
        return expectedMessage.getMessageId().equals(actualMessage.getMessageId())
                && expectedMessage.getTaskId().equals(actualMessage.getTaskId())
                && expectedMessage.getContextId().equals(actualMessage.getContextId());
    }

    /**
     * Returns null when a live opener's artifact task identity is valid, or the reason it is not.
     * Artifact-only openers must target one consistent nonblank existing task across all updates; a mixed
     * opener's artifact updates must match its message's task identity; only a bootstrap (new-task) opener
     * may carry blank provisional update IDs, which the server replaces with its own task ID (T07b R3
     * correction: no other task is accepted by the opener, before dispatch and again post-interceptor).
     */
    private static @Nullable String liveOpenerIdentityError(SendInputParams opening) {
        if (opening.message() == null) {
            String taskId = null;
            for (TaskArtifactUpdateEvent update : opening.artifactUpdates()) {
                if (update.taskId() == null || update.taskId().isBlank()) {
                    return "An artifact-only gRPC live opener must target one consistent existing task";
                }
                if (taskId == null) {
                    taskId = update.taskId();
                } else if (!taskId.equals(update.taskId())) {
                    return "An artifact-only gRPC live opener must target one consistent existing task";
                }
            }
            return null;
        }
        String messageTaskId = opening.message().taskId();
        if (messageTaskId == null || messageTaskId.isBlank()) {
            for (TaskArtifactUpdateEvent update : opening.artifactUpdates()) {
                if ((update.taskId() != null && !update.taskId().isBlank())
                        || (update.contextId() != null && !update.contextId().isBlank())) {
                    return "A new-task gRPC live opener must use blank provisional artifact update IDs";
                }
            }
            return null;
        }
        for (TaskArtifactUpdateEvent update : opening.artifactUpdates()) {
            if (update.taskId() == null || !messageTaskId.equals(update.taskId())) {
                return "Live opener artifact updates must match the opener's task";
            }
        }
        return null;
    }

    /**
     * The opener interceptor may not break the identity the client dispatches under: a message-bearing
     * opener keeps its message identity (artifacts may be added or adjusted), and an artifact-only opener
     * keeps its ordered task/artifact identity.
     */
    private static boolean sameLiveOpenerIdentity(org.a2aproject.sdk.grpc.StreamRequest expected,
            org.a2aproject.sdk.grpc.StreamRequest actual) {
        if (!expected.hasSendMessage() || !actual.hasSendMessage()) {
            return false;
        }
        if (expected.getSendMessage().hasMessage() || actual.getSendMessage().hasMessage()) {
            return sameLiveMessageIdentity(expected, actual);
        }
        org.a2aproject.sdk.grpc.SendMessageRequest expectedSend = expected.getSendMessage();
        org.a2aproject.sdk.grpc.SendMessageRequest actualSend = actual.getSendMessage();
        if (expectedSend.getArtifactUpdatesCount() == 0
                || expectedSend.getArtifactUpdatesCount() != actualSend.getArtifactUpdatesCount()) {
            return false;
        }
        for (int index = 0; index < expectedSend.getArtifactUpdatesCount(); index++) {
            if (!expectedSend.getArtifactUpdates(index).getTaskId()
                    .equals(actualSend.getArtifactUpdates(index).getTaskId())
                    || !expectedSend.getArtifactUpdates(index).getArtifact().getArtifactId()
                            .equals(actualSend.getArtifactUpdates(index).getArtifact().getArtifactId())) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameSubscriptionIdentity(org.a2aproject.sdk.grpc.StreamRequest expected,
            org.a2aproject.sdk.grpc.StreamRequest actual) {
        return expected.hasSubscribe() && actual.hasSubscribe()
                && expected.getSubscribe().getId().equals(actual.getSubscribe().getId())
                && expected.getSubscribe().hasLastSeenGeneration() == actual.getSubscribe().hasLastSeenGeneration()
                && expected.getSubscribe().getLastSeenGeneration() == actual.getSubscribe().getLastSeenGeneration();
    }

    @Override
    public TransportCall<TransportResult<EventKind>> sendInput(SendInputParams request,
            SpiCallOptions options, @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        checkNotNullParam("options", options);
        requireOneOneInput("sendInput");

        org.a2aproject.sdk.grpc.SendMessageRequest grpcRequest = ToProto.sendInputRequest(request).toBuilder()
                .setTenant(resolveTenant(request.tenant())).build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(SEND_MESSAGE_METHOD, grpcRequest, agentCard, context);
        AtomicReference<ClientCallStreamObserver<Object>> responseStream = new AtomicReference<>();
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        TransportCall<TransportResult<EventKind>> call = TransportCall.create(() -> {
            cancellationRequested.set(true);
            ClientCallStreamObserver<Object> current = responseStream.get();
            if (current != null) {
                current.cancel("A2A input call cancelled", null);
            }
        });
        AtomicBoolean receivedResponse = new AtomicBoolean();
        ClientResponseObserver<Object, org.a2aproject.sdk.grpc.SendMessageResponse> observer =
                new ClientResponseObserver<>() {
                    @Override
                    public void beforeStart(ClientCallStreamObserver<Object> requestStream) {
                        responseStream.set(requestStream);
                        if (cancellationRequested.get()) {
                            requestStream.cancel("A2A input call cancelled", null);
                        }
                    }

                    @Override
                    public void onNext(org.a2aproject.sdk.grpc.SendMessageResponse response) {
                        if (!receivedResponse.compareAndSet(false, true)) {
                            call.fail(new A2AClientException("gRPC SendMessage returned multiple responses"));
                            return;
                        }
                        try {
                            DecodedEvent decoded = StreamDecoder.decodeSendResponse(response, protocolVersion);
                            List<TaskDecodeEvidence> evidence = decoded.task() == null ? List.of()
                                    : List.of(evidence(decoded.task()));
                            call.complete(new TransportResult<>(decoded.value(), evidence));
                        } catch (RuntimeException failure) {
                            call.fail(new A2AClientException("Failed to decode gRPC send response: " + failure,
                                    failure));
                        }
                    }

                    @Override
                    public void onError(Throwable failure) {
                        call.fail(GrpcErrorMapper.mapGrpcError(failure, "Failed to send input: "));
                    }

                    @Override
                    public void onCompleted() {
                        if (!receivedResponse.get()) {
                            call.fail(new A2AClientException("gRPC SendMessage completed without a response"));
                        }
                    }
                };
        try {
            createAsyncStubWithMetadata(context, payloadAndHeaders).sendMessage(grpcRequest, observer);
        } catch (RuntimeException failure) {
            call.fail(GrpcErrorMapper.mapGrpcError(failure, "Failed to start send input: "));
        }
        return call;
    }

    @Override
    public TransportObservation streamInput(SendInputParams request, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        checkNotNullParam("options", options);
        requireOneOneInput("streamInput");
        org.a2aproject.sdk.grpc.SendMessageRequest grpcRequest = ToProto.sendInputRequest(request).toBuilder()
                .setTenant(resolveTenant(request.tenant())).build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(SEND_STREAMING_MESSAGE_METHOD, grpcRequest,
                agentCard, context);
        return startObservation(options, "Failed to send streaming input: ", observer ->
                createAsyncStubWithMetadata(context, payloadAndHeaders).sendStreamingMessage(grpcRequest, observer));
    }

    /**
     * Starts the ordinary subscription as a decoded observation. A cursor, including zero, is sent as
     * {@code last_seen_generation}; a selected 1.0 transport keeps its callback-only subscription.
     */
    @Override
    public TransportObservation observe(ObserveTaskParams request, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        checkNotNullParam("options", options);
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Task observation requires protocol version 1.1");
        }
        org.a2aproject.sdk.grpc.SubscribeToTaskRequest grpcRequest = ToProto.subscribeToTaskRequest(request)
                .toBuilder().setTenant(resolveTenant(request.tenant())).build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(SUBSCRIBE_TO_TASK_METHOD, grpcRequest, agentCard,
                context);
        return startObservation(options, "Failed to observe task: ", observer ->
                createAsyncStubWithMetadata(context, payloadAndHeaders).subscribeToTask(grpcRequest, observer));
    }

    @Override
    public TransportResult<Task> getTaskDecoded(TaskQueryParams request, @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        requireOneOneDecodedRead();
        requireSupportedTaskQuery(request);
        org.a2aproject.sdk.grpc.GetTaskRequest grpcRequest = ToProto.getTaskRequest(request).toBuilder()
                .setTenant(resolveTenant(request.tenant())).build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(GET_TASK_METHOD, grpcRequest, agentCard, context);
        try {
            org.a2aproject.sdk.grpc.Task response = createBlockingStubWithMetadata(context, payloadAndHeaders)
                    .getTask(grpcRequest);
            DecodedTask decoded = StreamDecoder.decodeTask(response, protocolVersion);
            return new TransportResult<>(decoded.task(), List.of(evidence(decoded)));
        } catch (StatusRuntimeException | StatusException failure) {
            throw GrpcErrorMapper.mapGrpcError(failure, "Failed to get decoded task: ");
        } catch (RuntimeException failure) {
            throw new A2AClientException("Failed to decode gRPC task response: " + failure, failure);
        }
    }

    @Override
    public TransportCall<TransportResult<Task>> getTaskAsync(TaskQueryParams request, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        checkNotNullParam("options", options);
        requireOneOneDecodedRead();
        requireSupportedTaskQuery(request);
        org.a2aproject.sdk.grpc.GetTaskRequest grpcRequest = ToProto.getTaskRequest(request).toBuilder()
                .setTenant(resolveTenant(request.tenant())).build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(GET_TASK_METHOD, grpcRequest, agentCard, context);
        AtomicReference<ClientCallStreamObserver<Object>> responseStream = new AtomicReference<>();
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        TransportCall<TransportResult<Task>> call = TransportCall.create(() -> {
            cancellationRequested.set(true);
            ClientCallStreamObserver<Object> current = responseStream.get();
            if (current != null) {
                current.cancel("A2A task read cancelled", null);
            }
        });
        AtomicBoolean receivedResponse = new AtomicBoolean();
        ClientResponseObserver<Object, org.a2aproject.sdk.grpc.Task> observer = new ClientResponseObserver<>() {
            @Override
            public void beforeStart(ClientCallStreamObserver<Object> requestStream) {
                responseStream.set(requestStream);
                if (cancellationRequested.get()) {
                    requestStream.cancel("A2A task read cancelled", null);
                }
            }

            @Override
            public void onNext(org.a2aproject.sdk.grpc.Task response) {
                if (!receivedResponse.compareAndSet(false, true)) {
                    call.fail(new A2AClientException("gRPC GetTask returned multiple responses"));
                    return;
                }
                try {
                    DecodedTask decoded = StreamDecoder.decodeTask(response, protocolVersion);
                    call.complete(new TransportResult<>(decoded.task(), List.of(evidence(decoded))));
                } catch (RuntimeException failure) {
                    call.fail(new A2AClientException("Failed to decode async gRPC task response: " + failure,
                            failure));
                }
            }

            @Override
            public void onError(Throwable failure) {
                if (failure instanceof StatusRuntimeException status
                        && status.getStatus().getCode() == io.grpc.Status.Code.DEADLINE_EXCEEDED) {
                    call.fail(new A2AClientException("Task read exceeded its deadline", failure));
                    return;
                }
                call.fail(GrpcErrorMapper.mapGrpcError(failure, "Failed to get task asynchronously: "));
            }

            @Override
            public void onCompleted() {
                if (!receivedResponse.get()) {
                    call.fail(new A2AClientException("gRPC GetTask completed without a response"));
                }
            }
        };
        try {
            // The options' opening deadline bounds the whole read, a long-poll included (see SpiCallOptions.longPoll);
            // gRPC cancels the call when it expires.
            createAsyncStubWithMetadata(context, payloadAndHeaders)
                    .withDeadlineAfter(millisUntil(options.openingDeadline()), TimeUnit.MILLISECONDS)
                    .getTask(grpcRequest, observer);
        } catch (RuntimeException failure) {
            call.fail(GrpcErrorMapper.mapGrpcError(failure, "Failed to start async get task: "));
        }
        return call;
    }

    @Override
    public TransportResult<ListTasksResult> listTasksDecoded(ListTasksParams request,
            @Nullable ClientCallContext context) {
        checkNotNullParam("request", request);
        requireOneOneDecodedRead();
        requireSupportedListQuery(request);
        org.a2aproject.sdk.grpc.ListTasksRequest grpcRequest = ToProto.listTasksParams(request).toBuilder()
                .setTenant(resolveTenant(request.tenant())).build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(LIST_TASK_METHOD, grpcRequest, agentCard, context);
        try {
            org.a2aproject.sdk.grpc.ListTasksResponse response = createBlockingStubWithMetadata(context,
                    payloadAndHeaders).listTasks(grpcRequest);
            DecodedTaskList decoded = StreamDecoder.decodeTaskList(response, protocolVersion);
            List<TaskDecodeEvidence> evidence = decoded.tasks().stream().map(GrpcTransport::evidence).toList();
            return new TransportResult<>(decoded.value(), evidence);
        } catch (StatusRuntimeException | StatusException failure) {
            throw GrpcErrorMapper.mapGrpcError(failure, "Failed to list decoded tasks: ");
        } catch (RuntimeException failure) {
            throw new A2AClientException("Failed to decode gRPC task list response: " + failure, failure);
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

    private void requireOneOneInput(String operation) {
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException(operation + " requires protocol version 1.1");
        }
    }

    private void requireOneOneDecodedRead() {
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new UnsupportedOperationException("Decoded task reads require protocol version 1.1");
        }
    }

    private void requireSupportedTaskQuery(TaskQueryParams request) {
        if (!ProtocolVersions.V1_1.equals(protocolVersion) && request.currentGeneration() != null) {
            throw new UnsupportedOperationException("The currentGeneration query requires protocol version 1.1");
        }
        if (ProtocolVersions.V1_0.equals(protocolVersion) && request.timelineLength() != null) {
            throw new UnsupportedOperationException("Timeline limits require protocol version 1.1");
        }
    }

    private void requireSupportedListQuery(ListTasksParams request) {
        if (ProtocolVersions.V1_0.equals(protocolVersion) && request.timelineLength() != null) {
            throw new UnsupportedOperationException("Timeline limits require protocol version 1.1");
        }
    }

    private static TaskDecodeEvidence evidence(DecodedTask decoded) {
        return new TaskDecodeEvidence(decoded.task().id(), decoded.notes().skippedTimelineGenerations(),
                decoded.notes().unknownSkipped());
    }

    private TransportObservation startObservation(SpiCallOptions options, String errorPrefix,
            Consumer<StreamObserver<org.a2aproject.sdk.grpc.StreamResponse>> start) {
        AtomicReference<TransportObservation> observationReference = new AtomicReference<>();
        AtomicReference<EventStreamObserver> observerReference = new AtomicReference<>();
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        TransportObservation observation = TransportObservation.create(options, () -> {
            cancellationRequested.set(true);
            EventStreamObserver observer = observerReference.get();
            if (observer != null) {
                observer.cancel();
            }
            TransportObservation current = observationReference.get();
            if (current != null) {
                activeObservations.remove(current);
            }
        });
        observationReference.set(observation);
        EventStreamObserver observer = new EventStreamObserver(protocolVersion, observation, cancellationRequested);
        observerReference.set(observer);
        activeObservations.add(observation);
        observation.completion().whenComplete((ignored, failure) -> activeObservations.remove(observation));
        if (cancellationRequested.get() || observation.completion().toCompletableFuture().isDone()) {
            observer.cancel();
            return observation;
        }
        try {
            start.accept(observer);
        } catch (RuntimeException failure) {
            observation.fail(GrpcErrorMapper.mapGrpcError(failure, errorPrefix));
        }
        return observation;
    }

    private void bridgeObservation(TransportObservation observation, Consumer<StreamingEventKind> eventConsumer,
            Consumer<Throwable> errorConsumer) {
        AtomicBoolean terminal = new AtomicBoolean();
        observation.frames().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(TransportFrame frame) {
                if (frame.streamError() != null) {
                    if (terminal.compareAndSet(false, true)) {
                        errorConsumer.accept(new A2AClientException("gRPC stream rejected ("
                                + frame.streamError().code() + "): " + frame.streamError().message()));
                        observation.cancel();
                    }
                } else if (frame.event() != null && !terminal.get()) {
                    try {
                        eventConsumer.accept(frame.event());
                    } catch (RuntimeException failure) {
                        if (terminal.compareAndSet(false, true)) {
                            errorConsumer.accept(failure);
                            observation.cancel();
                        }
                    }
                }
            }

            @Override
            public void onError(Throwable failure) {
                if (terminal.compareAndSet(false, true)) {
                    errorConsumer.accept(failure);
                }
            }

            @Override
            public void onComplete() {
                observation.completion().whenComplete((end, failure) -> {
                    if (!terminal.compareAndSet(false, true)) {
                        return;
                    }
                    if (failure != null) {
                        errorConsumer.accept(failure);
                    } else if (end != null && end.kind() == TransportEnd.Kind.COMPLETED) {
                        errorConsumer.accept(null);
                    } else if (end != null && end.cause() != null) {
                        errorConsumer.accept(end.cause());
                    } else if (end != null && end.kind() == TransportEnd.Kind.CANCELLED) {
                        errorConsumer.accept(new CancellationException("gRPC stream cancelled"));
                    }
                });
            }
        });
    }

    @Override
    public EventKind sendMessage(MessageSendParams request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        MessageSendParams tenantRequest = createRequestWithTenant(request);

        org.a2aproject.sdk.grpc.SendMessageRequest sendMessageRequest = createGrpcSendMessageRequest(tenantRequest, context);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(SEND_MESSAGE_METHOD, sendMessageRequest,
                agentCard, context);

        try {
            A2AServiceBlockingV2Stub stubWithMetadata = createBlockingStubWithMetadata(context, payloadAndHeaders);
            org.a2aproject.sdk.grpc.SendMessageResponse response = stubWithMetadata.sendMessage(interceptedPayload(payloadAndHeaders, sendMessageRequest));
            if (response.hasMessage()) {
                return FromProto.message(response.getMessage());
            } else if (response.hasTask()) {
                if (ProtocolVersions.V1_1.equals(protocolVersion)) {
                    try {
                        return StreamDecoder.decodeSendResponse(response, protocolVersion).value();
                    } catch (IllegalArgumentException failure) {
                        throw new A2AClientException("Malformed gRPC send response task: " + failure, failure);
                    }
                }
                return FromProto.task(response.getTask());
            } else {
                throw new A2AClientException("Server response did not contain a message or task");
            }
        } catch (StatusRuntimeException | StatusException e) {
            throw GrpcErrorMapper.mapGrpcError(e, "Failed to send message: ");
        }
    }

    @Override
    public void sendMessageStreaming(MessageSendParams request, Consumer<StreamingEventKind> eventConsumer,
            Consumer<Throwable> errorConsumer, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        checkNotNullParam("eventConsumer", eventConsumer);
        MessageSendParams tenantRequest = createRequestWithTenant(request);

        org.a2aproject.sdk.grpc.SendMessageRequest grpcRequest = createGrpcSendMessageRequest(tenantRequest, context);
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(SEND_STREAMING_MESSAGE_METHOD,
                grpcRequest, agentCard, context);
        if (ProtocolVersions.V1_1.equals(protocolVersion)) {
            var effective = interceptedPayload(payloadAndHeaders, grpcRequest);
            TransportObservation observation = startObservation(SpiCallOptions.defaults(),
                    "Failed to send streaming message: ", observer ->
                            createAsyncStubWithMetadata(context, payloadAndHeaders)
                                    .sendStreamingMessage(effective, observer));
            bridgeObservation(observation, eventConsumer, errorConsumer);
            return;
        }
        StreamObserver<org.a2aproject.sdk.grpc.StreamResponse> streamObserver = new EventStreamObserver(eventConsumer, errorConsumer);

        try {
            A2AServiceStub stubWithMetadata = createAsyncStubWithMetadata(context, payloadAndHeaders);
            stubWithMetadata.sendStreamingMessage(interceptedPayload(payloadAndHeaders, grpcRequest), streamObserver);
        } catch (StatusRuntimeException e) {
            throw GrpcErrorMapper.mapGrpcError(e, "Failed to send streaming message request: ");
        }
    }

    @Override
    public Task getTask(TaskQueryParams request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        requireSupportedTaskQuery(request);
        org.a2aproject.sdk.grpc.GetTaskRequest getTaskRequest = ToProto.getTaskRequest(request).toBuilder()
                .setTenant(resolveTenant(request.tenant())).build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(GET_TASK_METHOD, getTaskRequest,
                agentCard, context);

        try {
            A2AServiceBlockingV2Stub stubWithMetadata = createBlockingStubWithMetadata(context, payloadAndHeaders);
            org.a2aproject.sdk.grpc.Task response = stubWithMetadata.getTask(interceptedPayload(payloadAndHeaders, getTaskRequest));
            if (ProtocolVersions.V1_1.equals(protocolVersion)) {
                try {
                    return StreamDecoder.decodeTask(response, protocolVersion).task();
                } catch (IllegalArgumentException failure) {
                    throw new A2AClientException("Malformed gRPC task response: " + failure, failure);
                }
            }
            return FromProto.task(response);
        } catch (StatusRuntimeException | StatusException e) {
            throw GrpcErrorMapper.mapGrpcError(e, "Failed to get task: ");
        }
    }

    @Override
    public Task cancelTask(CancelTaskParams request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);

        org.a2aproject.sdk.grpc.CancelTaskRequest cancelTaskRequest = org.a2aproject.sdk.grpc.CancelTaskRequest.newBuilder()
                .setId(request.id())
                .setTenant(resolveTenant(request.tenant()))
                .build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(CANCEL_TASK_METHOD, cancelTaskRequest, agentCard, context);

        try {
            A2AServiceBlockingV2Stub stubWithMetadata = createBlockingStubWithMetadata(context, payloadAndHeaders);
            return FromProto.task(stubWithMetadata.cancelTask(interceptedPayload(payloadAndHeaders, cancelTaskRequest)));
        } catch (StatusRuntimeException | StatusException e) {
            throw GrpcErrorMapper.mapGrpcError(e, "Failed to cancel task: ");
        }
    }

    @Override
    public ListTasksResult listTasks(ListTasksParams request, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        requireSupportedListQuery(request);
        org.a2aproject.sdk.grpc.ListTasksRequest listTasksRequest = ToProto.listTasksParams(request).toBuilder()
                .setTenant(resolveTenant(request.tenant())).build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(LIST_TASK_METHOD, listTasksRequest, agentCard, context);

        try {
            A2AServiceBlockingV2Stub stubWithMetadata = createBlockingStubWithMetadata(context, payloadAndHeaders);
            org.a2aproject.sdk.grpc.ListTasksResponse grpcResponse = stubWithMetadata.listTasks(interceptedPayload(payloadAndHeaders, listTasksRequest));

            if (ProtocolVersions.V1_1.equals(protocolVersion)) {
                return StreamDecoder.decodeTaskList(grpcResponse, protocolVersion).value();
            }
            return new ListTasksResult(grpcResponse.getTasksList().stream().map(FromProto::task).toList(),
                    grpcResponse.getTotalSize(), grpcResponse.getTasksCount(),
                    grpcResponse.getNextPageToken().isEmpty() ? null : grpcResponse.getNextPageToken());
        } catch (StatusRuntimeException | StatusException e) {
            throw GrpcErrorMapper.mapGrpcError(e, "Failed to list tasks: ");
        }
    }

    @Override
    public TaskPushNotificationConfig createTaskPushNotificationConfiguration(TaskPushNotificationConfig request,
            @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);

        org.a2aproject.sdk.grpc.TaskPushNotificationConfig grpcRequest = ToProto.taskPushNotificationConfig(request)
                .toBuilder()
                .setTenant(resolveTenant(request.tenant()))
                .build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(SET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD, grpcRequest, agentCard, context);

        try {
            A2AServiceBlockingV2Stub stubWithMetadata = createBlockingStubWithMetadata(context, payloadAndHeaders);
            return FromProto.taskPushNotificationConfig(stubWithMetadata.createTaskPushNotificationConfig(interceptedPayload(payloadAndHeaders, grpcRequest)));
        } catch (StatusRuntimeException | StatusException e) {
            throw GrpcErrorMapper.mapGrpcError(e, "Failed to create task push notification config: ");
        }
    }

    @Override
    public TaskPushNotificationConfig getTaskPushNotificationConfiguration(GetTaskPushNotificationConfigParams request,
            @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        checkNotNullParam("taskId", request.taskId());
        String configId = request.id();

        org.a2aproject.sdk.grpc.GetTaskPushNotificationConfigRequest grpcRequest = org.a2aproject.sdk.grpc.GetTaskPushNotificationConfigRequest.newBuilder()
                .setTaskId(request.taskId())
                .setTenant(resolveTenant(request.tenant()))
                .setId(configId == null ? "" : configId)
                .build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(GET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD, grpcRequest, agentCard, context);

        try {
            A2AServiceBlockingV2Stub stubWithMetadata = createBlockingStubWithMetadata(context, payloadAndHeaders);
            return FromProto.taskPushNotificationConfig(stubWithMetadata.getTaskPushNotificationConfig(interceptedPayload(payloadAndHeaders, grpcRequest)));
        } catch (StatusRuntimeException | StatusException e) {
            throw GrpcErrorMapper.mapGrpcError(e, "Failed to get task push notification config: ");
        }
    }

    @Override
    public ListTaskPushNotificationConfigsResult listTaskPushNotificationConfigurations(
            ListTaskPushNotificationConfigsParams request,
            @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);

        org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsRequest grpcRequest = org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsRequest.newBuilder()
                .setTaskId(request.id())
                .setTenant(resolveTenant(request.tenant()))
                .setPageSize(request.pageSize())
                .setPageToken(request.pageToken())
                .build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(LIST_TASK_PUSH_NOTIFICATION_CONFIG_METHOD,
                grpcRequest, agentCard, context);

        try {
            A2AServiceBlockingV2Stub stubWithMetadata = createBlockingStubWithMetadata(context, payloadAndHeaders);
            org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsResponse grpcResponse = stubWithMetadata.listTaskPushNotificationConfigs(interceptedPayload(payloadAndHeaders, grpcRequest));
            return FromProto.listTaskPushNotificationConfigsResult(grpcResponse);
        } catch (StatusRuntimeException | StatusException e) {
            throw GrpcErrorMapper.mapGrpcError(e, "Failed to list task push notification configs: ");
        }
    }

    @Override
    public void deleteTaskPushNotificationConfigurations(DeleteTaskPushNotificationConfigParams request,
            @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);

        org.a2aproject.sdk.grpc.DeleteTaskPushNotificationConfigRequest grpcRequest = org.a2aproject.sdk.grpc.DeleteTaskPushNotificationConfigRequest.newBuilder()
                .setTaskId(request.taskId())
                .setId(request.id())
                .setTenant(resolveTenant(request.tenant()))
                .build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(DELETE_TASK_PUSH_NOTIFICATION_CONFIG_METHOD, grpcRequest, agentCard, context);

        try {
            A2AServiceBlockingV2Stub stubWithMetadata = createBlockingStubWithMetadata(context, payloadAndHeaders);
            stubWithMetadata.deleteTaskPushNotificationConfig(interceptedPayload(payloadAndHeaders, grpcRequest));
        } catch (StatusRuntimeException | StatusException e) {
            throw GrpcErrorMapper.mapGrpcError(e, "Failed to delete task push notification config: ");
        }
    }

    @Override
    public void subscribeToTask(TaskIdParams request, Consumer<StreamingEventKind> eventConsumer,
            Consumer<Throwable> errorConsumer, @Nullable ClientCallContext context) throws A2AClientException {
        checkNotNullParam("request", request);
        checkNotNullParam("eventConsumer", eventConsumer);

        org.a2aproject.sdk.grpc.SubscribeToTaskRequest grpcRequest = org.a2aproject.sdk.grpc.SubscribeToTaskRequest.newBuilder()
                .setTenant(resolveTenant(request.tenant()))
                .setId(request.id())
                .build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(SUBSCRIBE_TO_TASK_METHOD, grpcRequest, agentCard, context);

        if (ProtocolVersions.V1_1.equals(protocolVersion)) {
            var effective = interceptedPayload(payloadAndHeaders, grpcRequest);
            TransportObservation observation = startObservation(SpiCallOptions.defaults(),
                    "Failed to subscribe to task: ", observer ->
                            createAsyncStubWithMetadata(context, payloadAndHeaders)
                                    .subscribeToTask(effective, observer));
            bridgeObservation(observation, eventConsumer, errorConsumer);
            return;
        }

        StreamObserver<org.a2aproject.sdk.grpc.StreamResponse> streamObserver = new EventStreamObserver(eventConsumer, errorConsumer);

        try {
            A2AServiceStub stubWithMetadata = createAsyncStubWithMetadata(context, payloadAndHeaders);
            stubWithMetadata.subscribeToTask(interceptedPayload(payloadAndHeaders, grpcRequest), streamObserver);
        } catch (StatusRuntimeException e) {
            throw GrpcErrorMapper.mapGrpcError(e, "Failed to subscribe to task: ");
        }
    }

    /**
     * Ensure tenant is set, using agent default if not provided in request
     *
     * @param request the initial request.
     * @return the updated request with the tenant set.
     */
    private MessageSendParams createRequestWithTenant(MessageSendParams request) {
        return MessageSendParams.builder()
                .configuration(request.configuration())
                .message(request.message())
                .metadata(request.metadata())
                .tenant(resolveTenant(request.tenant()))
                .build();
    }

    @Override
    public AgentCard getExtendedAgentCard(GetExtendedAgentCardParams params, @Nullable ClientCallContext context) throws A2AClientException {
        GetExtendedAgentCardRequest request = GetExtendedAgentCardRequest.newBuilder()
                .setTenant(resolveTenant(params.tenant()))
                .build();
        PayloadAndHeaders payloadAndHeaders = applyInterceptors(GET_EXTENDED_AGENT_CARD_METHOD, request, agentCard, context);

        try {
            A2AServiceBlockingV2Stub stubWithMetadata = createBlockingStubWithMetadata(context, payloadAndHeaders);
            org.a2aproject.sdk.grpc.AgentCard response = stubWithMetadata.getExtendedAgentCard(interceptedPayload(payloadAndHeaders, request));

            return FromProto.agentCard(response);
        } catch (StatusRuntimeException | StatusException e) {
            throw GrpcErrorMapper.mapGrpcError(e, "Failed to get extended agent card: ");
        }
    }

    @Override
    public void close() {
        @Nullable RuntimeException closeFailure = null;
        for (GrpcLiveSession session : activeLiveSessions) {
            try {
                session.close();
            } catch (RuntimeException failure) {
                if (closeFailure == null) {
                    closeFailure = failure;
                } else if (closeFailure != failure) {
                    closeFailure.addSuppressed(failure);
                }
            }
        }
        for (TransportObservation observation : activeObservations) {
            try {
                observation.cancel();
            } catch (RuntimeException failure) {
                if (closeFailure == null) {
                    closeFailure = failure;
                } else if (closeFailure != failure) {
                    closeFailure.addSuppressed(failure);
                }
            }
        }
        try {
            ownedChannel.close();
        } catch (RuntimeException failure) {
            if (closeFailure == null) {
                closeFailure = failure;
            } else if (closeFailure != failure) {
                closeFailure.addSuppressed(failure);
            }
        }
        if (closeFailure != null) {
            throw closeFailure;
        }
    }

    private org.a2aproject.sdk.grpc.SendMessageRequest createGrpcSendMessageRequest(MessageSendParams messageSendParams, @Nullable ClientCallContext context) {
        return ToProto.sendMessageRequest(messageSendParams);
    }

    /**
     * Creates gRPC metadata from ClientCallContext headers.
     * Extracts headers like a2a-extensions and sets them as gRPC metadata.
     * The headers are lower-cased (compared to the HTTP headers).
     * @param context the client call context containing headers, may be null
     * @param payloadAndHeaders the payload and headers wrapper, may be null
     * @return the gRPC metadata
     */
    private Metadata createGrpcMetadata(@Nullable ClientCallContext context, @Nullable PayloadAndHeaders payloadAndHeaders) {
        Map<String, String> headers = payloadAndHeaders == null
                ? ClientProtocolVersion.normalizeHeaders(context == null ? Map.of() : context.getHeaders(), protocolVersion)
                : ClientProtocolVersion.normalizeHeaders(payloadAndHeaders.getHeaders(), protocolVersion);
        Metadata metadata = new Metadata();
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (header.getValue() != null) {
                metadata.put(Metadata.Key.of(header.getKey().toLowerCase(Locale.ROOT), Metadata.ASCII_STRING_MARSHALLER), header.getValue());
            }
        }
        return metadata;
    }

    /**
     * Creates a blocking stub with metadata attached from the ClientCallContext.
     *
     * @param context the client call context
     * @param payloadAndHeaders the payloadAndHeaders after applying any interceptors
     * @return blocking stub with metadata interceptor
     */
    private A2AServiceBlockingV2Stub createBlockingStubWithMetadata(@Nullable ClientCallContext context,
            PayloadAndHeaders payloadAndHeaders) {
        Metadata metadata = createGrpcMetadata(context, payloadAndHeaders);
        return blockingStub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata));
    }

    /**
     * Creates an async stub with metadata attached from the ClientCallContext.
     *
     * @param context the client call context
     * @param payloadAndHeaders the payloadAndHeaders after applying any interceptors
     * @return async stub with metadata interceptor
     */
    private A2AServiceStub createAsyncStubWithMetadata(@Nullable ClientCallContext context,
            PayloadAndHeaders payloadAndHeaders) {
        Metadata metadata = createGrpcMetadata(context, payloadAndHeaders);
        return asyncStub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata));
    }

    @SuppressWarnings("unchecked")
    private static <T> T interceptedPayload(PayloadAndHeaders payloadAndHeaders, T original) {
        Object payload = payloadAndHeaders.getPayload();
        if (payload instanceof com.google.protobuf.Message.Builder builder) {
            payload = builder.build();
        }
        return (T) InterceptorPayloads.cast(payload, original.getClass());
    }

    private PayloadAndHeaders applyInterceptors(String methodName, Object payload,
            AgentCard agentCard, @Nullable ClientCallContext clientCallContext) {
        PayloadAndHeaders payloadAndHeaders = new PayloadAndHeaders(payload,
                ClientProtocolVersion.normalizeHeaders(clientCallContext != null ? clientCallContext.getHeaders() : Map.of(), protocolVersion));
        if (interceptors != null && !interceptors.isEmpty()) {
            for (ClientCallInterceptor interceptor : interceptors) {
                payloadAndHeaders = interceptor.intercept(methodName, payloadAndHeaders.getPayload(),
                        payloadAndHeaders.getHeaders(), agentCard, clientCallContext);
                payloadAndHeaders = new PayloadAndHeaders(payloadAndHeaders.getPayload(),
                        ClientProtocolVersion.normalizeHeaders(payloadAndHeaders.getHeaders(), protocolVersion));
            }
        }
        return payloadAndHeaders;
    }

}
