package org.a2aproject.sdk.client.transport.grpc;

import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.MetadataUtils;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportInput;
import org.a2aproject.sdk.client.transport.spi.TransportInputResult;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.grpc.A2AServiceGrpc.A2AServiceStub;
import org.a2aproject.sdk.grpc.StreamRequest;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.grpc.utils.ProtoUtils.ToProto;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamError;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.jspecify.annotations.Nullable;

/** One generated gRPC duplex call for the opt-in process-local 1.1 live fixture. */
final class GrpcLiveSession implements TransportLiveSession {
    private static final int MAX_DISPATCHED_ARTIFACT_REFERENCES = 4096;

    private final Object lock = new Object();
    private final A2AServiceStub baseStub;
    private final StreamRequest opener;
    private final String tenant;
    private final Map<String, String> wireHeaders;
    private final Metadata metadata;
    private final SpiCallOptions options;
    private final TransportObservation observation;
    private final @Nullable TransportInput openingInput;
    private final AtomicBoolean subscriptionBoundEvidence = new AtomicBoolean();
    private final AtomicReference<@Nullable ClientCallStreamObserver<StreamRequest>> requestStream =
            new AtomicReference<>();
    private final AtomicBoolean cancellationRequested = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile @Nullable Throwable closeCause;
    private final AtomicLong responseSequence = new AtomicLong();
    private final AtomicLong observedGeneration = new AtomicLong();
    private final Deque<PendingWrite> writes = new ArrayDeque<>();
    private final Set<PendingWrite> activeWrites = ConcurrentHashMap.newKeySet();
    private final Map<String, PendingWrite> byReference = new ConcurrentHashMap<>();
    private final Set<String> dispatchedArtifactReferences = new HashSet<>();
    private final CompletableFuture<Void> halfCloseResult = new CompletableFuture<>();
    private boolean inputClosed;
    private boolean draining;
    private boolean halfCloseSent;
    private boolean artifactReferenceTrackingOverflowed;

    GrpcLiveSession(A2AServiceStub stub, StreamRequest opener, SpiCallOptions options, String tenant,
            Map<String, String> headers, Map<String, String> authenticationHeaders,
            Set<TransportObservation> activeObservations, Set<GrpcLiveSession> activeSessions) {
        this.baseStub = Objects.requireNonNull(stub, "stub");
        this.opener = Objects.requireNonNull(opener, "opener");
        this.options = Objects.requireNonNull(options, "options");
        this.tenant = Objects.requireNonNull(tenant, "tenant");
        this.wireHeaders = freezeHeaders(headers, authenticationHeaders);
        this.metadata = grpcMetadata(headers, authenticationHeaders);
        this.observation = TransportObservation.create(options, this::cancelRpc);
        this.openingInput = opener.hasSendMessage()
                ? TransportInput.create(UUID.randomUUID().toString(), this::close)
                : null;
        if (openingInput != null) {
            String openingReference = openerReference();
            PendingWrite openingWrite = new PendingWrite(openingInput, opener, inputTaskIdFromOpener(),
                    openingReference, true, true);
            writes.add(openingWrite);
            if (openingReference != null) {
                byReference.put(openingReference, openingWrite);
            }
        } else {
            writes.add(new PendingWrite(null, opener, opener.getSubscribe().getId(), null, true, false));
        }
        activeObservations.add(observation);
        observation.completion().whenComplete((end, failure) -> {
            activeObservations.remove(observation);
            Throwable cause = failure != null ? failure : end == null ? null : end.cause();
            closeWithCause(cause == null ? new java.util.concurrent.CancellationException("gRPC live call ended") : cause);
        });
        activeSessions.add(this);
        this.activeSessions = activeSessions;
    }

    private final Set<GrpcLiveSession> activeSessions;

    void start() {
        try {
            EventStreamObserver decoder = new EventStreamObserver(ProtocolVersions.V1_1, observation,
                    cancellationRequested, this::recordEvidenceBeforePublication);
            ClientResponseObserver<StreamRequest, StreamResponse> responseObserver = new ClientResponseObserver<>() {
                @Override
                public void beforeStart(ClientCallStreamObserver<StreamRequest> request) {
                    requestStream.set(request);
                    decoder.beforeStart(cast(request));
                    request.setOnReadyHandler(GrpcLiveSession.this::drainWrites);
                    if (cancellationRequested.get()) {
                        request.cancel("gRPC live session cancelled", null);
                    }
                }

                @Override
                public void onNext(StreamResponse value) {
                    decoder.onNext(value);
                    if (opener.hasSubscribe() && value.hasError() && !subscriptionBoundEvidence.get()) {
                        observation.fail(new A2AClientException(
                                "gRPC Subscribe opener was rejected before task binding"));
                    }
                }

                @Override
                public void onError(Throwable failure) {
                    decoder.onError(failure);
                    closeWithCause(failure);
                }

                @Override
                public void onCompleted() {
                    decoder.onCompleted();
                    closeWithCause(new java.util.concurrent.CancellationException("gRPC live response completed"));
                }
            };
            ClientInterceptor headersReady = new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> method,
                        io.grpc.CallOptions callOptions, Channel next) {
                    return new ForwardingClientCall.SimpleForwardingClientCall<>(next.newCall(method, callOptions)) {
                        @Override
                        public void start(Listener<RespT> listener, Metadata headers) {
                            super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                                @Override
                                public void onHeaders(Metadata responseHeaders) {
                                    observation.markReady();
                                    super.onHeaders(responseHeaders);
                                }
                            }, headers);
                        }
                    };
                }
            };
            @SuppressWarnings("unchecked")
            ClientCallStreamObserver<StreamRequest> outbound = (ClientCallStreamObserver<StreamRequest>)
                    (ClientCallStreamObserver<?>) baseStub
                            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata), headersReady)
                            .sendLiveMessage(responseObserver);
            requestStream.compareAndSet(null, outbound);
            drainWrites();
        } catch (RuntimeException | Error failure) {
            if (openingInput != null && openingInput.currentResult() == null) {
                if (!openingInput.wasDispatched()) {
                    openingInput.seal(TransportInput.DispatchDecision.INVALID, failure);
                } else {
                    openingInput.complete(TransportInputResult.indeterminate(null, null, failure));
                }
            }
            observation.fail(new A2AClientException("Failed to start gRPC live call: " + failure, failure));
        }
    }

    @SuppressWarnings("unchecked")
    private static ClientCallStreamObserver<Object> cast(ClientCallStreamObserver<StreamRequest> observer) {
        return (ClientCallStreamObserver<Object>) (ClientCallStreamObserver<?>) observer;
    }

    @Override
    public TransportObservation observation() {
        return observation;
    }

    @Override
    public @Nullable ClientCallContext captureCallContext(@Nullable ClientCallContext context) {
        if (context == null) {
            return null;
        }
        validateCompatibleHeaders(context.getHeaders());
        Map<String, Object> state = Collections.unmodifiableMap(new HashMap<>(context.getState()));
        Map<String, String> headers = Collections.unmodifiableMap(new HashMap<>(context.getHeaders()));
        return new ClientCallContext(state, headers);
    }

    @Override
    public @Nullable TransportInput openingInput() {
        return openingInput;
    }

    @Override
    public TransportInput submitInput(SendInputParams params, SpiCallOptions callOptions,
            @Nullable ClientCallContext context) {
        AtomicReference<PendingWrite> holder = new AtomicReference<>();
        TransportInput input = TransportInput.create(UUID.randomUUID().toString(), () -> cancelInput(holder.get()),
                this::dispatchDecision);
        submit(params, callOptions, context, Duration.between(Instant.now(), callOptions.openingDeadline()), input,
                holder);
        return input;
    }

    @Override
    public TransportInput submitInput(SendInputParams params, SpiCallOptions callOptions,
            @Nullable ClientCallContext context, Duration remainingAdmissionDeadline,
            TransportInput.DispatchPermit dispatchPermit) {
        AtomicReference<PendingWrite> holder = new AtomicReference<>();
        TransportInput input = TransportInput.create(UUID.randomUUID().toString(), () -> cancelInput(holder.get()),
                dispatchPermit);
        submit(params, callOptions, context, remainingAdmissionDeadline, input, holder);
        return input;
    }

    @Override
    public void submitPreparedInput(SendInputParams params, SpiCallOptions callOptions,
            @Nullable ClientCallContext context, Duration remainingAdmissionDeadline, TransportInput input) {
        AtomicReference<PendingWrite> holder = new AtomicReference<>();
        input.onCancel(() -> cancelInput(holder.get()));
        submit(params, callOptions, context, remainingAdmissionDeadline, input, holder);
    }

    private void submit(SendInputParams params, SpiCallOptions callOptions, @Nullable ClientCallContext context,
            Duration remainingAdmissionDeadline, TransportInput input, AtomicReference<PendingWrite> holder) {
        final PendingWrite pending;
        try {
            Objects.requireNonNull(params, "params");
            Objects.requireNonNull(callOptions, "callOptions");
            if (params.message() == null && params.artifactUpdates().isEmpty()) {
                throw new A2AClientException("A live input must contain a message or artifact update");
            }
            if (params.tenant() != null && !params.tenant().isBlank() && !tenant.equals(params.tenant())) {
                throw new A2AClientException("Live input tenant conflicts with the frozen gRPC call tenant");
            }
            if (context != null) {
                validateCompatibleHeaders(context.getHeaders());
            }
            if (remainingAdmissionDeadline.isNegative() || remainingAdmissionDeadline.isZero()) {
                throw new TimeoutException("Live input admission deadline expired");
            }
            StreamRequest request = ToProto.streamRequest(new org.a2aproject.sdk.spec.StreamRequest(tenant,
                    new org.a2aproject.sdk.spec.StreamRequest.Send(params)));
            String reference = params.message() == null ? null : params.message().messageId();
            boolean messageOnly = params.message() != null && params.artifactUpdates().isEmpty();
            pending = new PendingWrite(input, request, inputTaskId(params), reference, false, messageOnly);
            holder.set(pending);
        } catch (RuntimeException | TimeoutException failure) {
            input.seal(failure instanceof TimeoutException ? TransportInput.DispatchDecision.DEADLINE_EXPIRED
                    : TransportInput.DispatchDecision.INVALID, failure);
            return;
        }
        synchronized (lock) {
            if (input.currentResult() != null) {
                return;
            }
            if (closed.get() || inputClosed) {
                input.seal(TransportInput.DispatchDecision.SESSION_CLOSED,
                        new A2AClientException("gRPC live input leg is closed"));
                return;
            }
            activeWrites.add(pending);
            if (pending.messageOnly && pending.reference != null) {
                byReference.putIfAbsent(pending.reference, pending);
            }
            writes.add(pending);
        }
        input.whenResultRecorded(ignored -> retire(pending));
        drainWrites();
    }

    private void validateCompatibleHeaders(Map<String, String> supplied) {
        Map<String, String> frozen = lowerCase(wireHeaders);
        for (Map.Entry<String, String> entry : supplied.entrySet()) {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            String value = entry.getValue();
            if (value == null) {
                continue;
            }
            if (!frozen.containsKey(name) || !Objects.equals(frozen.get(name), value)) {
                throw new A2AClientException("Live input context conflicts with the frozen gRPC call metadata");
            }
        }
    }

    private static Map<String, String> freezeHeaders(Map<String, String> headers,
            Map<String, String> authenticationHeaders) {
        Map<String, String> frozen = new LinkedHashMap<>();
        mergeHeaders(frozen, headers);
        mergeHeaders(frozen, authenticationHeaders);
        Map<String, String> normalized = new LinkedHashMap<>();
        frozen.forEach((name, value) -> normalized.put(name, value));
        normalized.put("A2A-Version", ProtocolVersions.V1_1);
        return Collections.unmodifiableMap(normalized);
    }

    private static Metadata grpcMetadata(Map<String, String> headers, Map<String, String> authenticationHeaders) {
        Map<String, String> auth = lowerCase(authenticationHeaders);
        Metadata metadata = new Metadata();
        lowerCase(headers).forEach((name, value) -> {
            if (!auth.containsKey(name) && value != null) {
                metadata.put(Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER), value);
            }
        });
        return metadata;
    }

    private static void mergeHeaders(Map<String, String> destination, Map<String, String> source) {
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            String prior = destination.putIfAbsent(name, entry.getValue());
            if (prior != null && !Objects.equals(prior, entry.getValue())) {
                throw new A2AClientException("Conflicting gRPC metadata values for " + name);
            }
        }
    }

    private static Map<String, String> lowerCase(Map<String, String> headers) {
        Map<String, String> result = new LinkedHashMap<>();
        headers.forEach((name, value) -> {
            String key = name.toLowerCase(Locale.ROOT);
            String prior = result.putIfAbsent(key, value);
            if (prior != null && !Objects.equals(prior, value)) {
                throw new A2AClientException("Conflicting gRPC metadata values for " + key);
            }
        });
        return result;
    }

    private static @Nullable String inputTaskId(SendInputParams params) {
        if (params.message() != null) {
            return params.message().taskId();
        }
        return params.artifactUpdates().isEmpty() ? null : params.artifactUpdates().get(0).taskId();
    }

    private TransportFrame recordEvidenceBeforePublication(TransportFrame frame) {
        long sequence = responseSequence.incrementAndGet();
        if (opener.hasSubscribe() && matchesSubscriptionTaskEvidence(frame.event())) {
            subscriptionBoundEvidence.set(true);
        }
        long frameGeneration = generationOf(frame.event());
        if (frame.event() instanceof TaskMessageUpdateEvent update) {
            String reference = update.message().messageId();
            PendingWrite pending = reference == null ? null : byReference.get(reference);
            if (pending != null && !pending.opening && pending.input != null && pending.input.wasDispatched()
                    && sequence > pending.dispatchSequence
                    && (pending.taskId == null || pending.taskId.equals(update.taskId()))
                    && update.generation() > pending.generationWatermark) {
                pending.input.complete(TransportInputResult.committed(update.taskId(), reference,
                        TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE));
            }
        } else if (frame.streamError() != null) {
            StreamError error = frame.streamError();
            String reference = error.referenceId();
            boolean ambiguousReference = false;
            if (reference != null) {
                synchronized (lock) {
                    ambiguousReference = artifactReferenceTrackingOverflowed
                            || dispatchedArtifactReferences.contains(reference);
                }
                if (!ambiguousReference) {
                    PendingWrite pending = byReference.get(reference);
                    if (pending != null && pending.input != null && pending.input.wasDispatched()
                            && sequence > pending.dispatchSequence
                            && (error.taskId() == null || pending.taskId == null
                                    || error.taskId().equals(pending.taskId))) {
                        String taskId = error.taskId() != null ? error.taskId() : pending.taskId;
                        if (taskId != null) {
                            pending.input.complete(TransportInputResult.rejected(taskId,
                                    Objects.requireNonNull(reference),
                                    new A2AClientException("Live input rejected (" + error.code() + ")")));
                        }
                    }
                }
            }
            if (ambiguousReference) {
                frame = new TransportFrame(null, false, List.of(), error, frame.encodedSizeBytes(), true);
            }
        }
        if (frameGeneration > 0) {
            observedGeneration.accumulateAndGet(frameGeneration, Math::max);
        }
        return frame;
    }

    private void recordDispatchedArtifactReferences(StreamRequest request) {
        if (!request.hasSendMessage()) {
            return;
        }
        synchronized (lock) {
            for (var update : request.getSendMessage().getArtifactUpdatesList()) {
                String reference = update.getArtifact().getArtifactId();
                if (reference.isEmpty() || dispatchedArtifactReferences.contains(reference)) {
                    continue;
                }
                if (dispatchedArtifactReferences.size() == MAX_DISPATCHED_ARTIFACT_REFERENCES) {
                    // Fail closed for every referenced error from now on: old and untracked IDs are ambiguous.
                    artifactReferenceTrackingOverflowed = true;
                    return;
                }
                dispatchedArtifactReferences.add(reference);
            }
        }
    }

    private boolean matchesSubscriptionTaskEvidence(@Nullable StreamingEventKind event) {
        if (!opener.hasSubscribe() || event == null) {
            return false;
        }
        String expectedTaskId = opener.getSubscribe().getId();
        if (event instanceof Task task) {
            return expectedTaskId.equals(task.id());
        }
        if (event instanceof Message message) {
            return expectedTaskId.equals(message.taskId());
        }
        if (event instanceof TaskMessageUpdateEvent update) {
            return expectedTaskId.equals(update.taskId());
        }
        if (event instanceof TaskStatusUpdateEvent update) {
            return expectedTaskId.equals(update.taskId());
        }
        if (event instanceof TaskArtifactUpdateEvent update) {
            return expectedTaskId.equals(update.taskId());
        }
        return false;
    }

    private static long generationOf(@Nullable StreamingEventKind event) {
        if (event instanceof org.a2aproject.sdk.spec.Task task) {
            return task.generation();
        }
        if (event instanceof TaskMessageUpdateEvent update) {
            return update.generation();
        }
        if (event instanceof org.a2aproject.sdk.spec.TaskStatusUpdateEvent status) {
            return status.generation();
        }
        if (event instanceof org.a2aproject.sdk.spec.TaskArtifactUpdateEvent artifact) {
            return artifact.generation();
        }
        return 0;
    }

    private void drainWrites() {
        synchronized (lock) {
            if (draining || closed.get()) {
                return;
            }
            draining = true;
        }
        try {
            while (true) {
                @Nullable ClientCallStreamObserver<StreamRequest> stream = requestStream.get();
                PendingWrite pending;
                boolean halfClose;
                synchronized (lock) {
                    if (closed.get() || stream == null) {
                        return;
                    }
                    pending = writes.poll();
                    halfClose = pending == null && inputClosed && !halfCloseSent;
                    if (pending == null && !halfClose) {
                        return;
                    }
                    if (pending != null && !stream.isReady()) {
                        writes.addFirst(pending);
                        return;
                    }
                    if (halfClose) {
                        halfCloseSent = true;
                    }
                }
                if (pending == null) {
                    stream.onCompleted();
                    halfCloseResult.complete(null);
                    return;
                }
                pending.dispatchSequence = responseSequence.get();
                pending.generationWatermark = observedGeneration.get();
                if (pending.input != null && !pending.input.markDispatched()) {
                    retire(pending);
                    continue;
                }
                try {
                    recordDispatchedArtifactReferences(pending.request);
                    stream.onNext(pending.request);
                } catch (RuntimeException | Error failure) {
                    if (pending.input != null) {
                        pending.input.complete(TransportInputResult.indeterminate(pending.taskId,
                                pending.reference, failure));
                    }
                    closeWithCause(failure);
                    return;
                }
            }
        } finally {
            synchronized (lock) {
                draining = false;
            }
            boolean again;
            synchronized (lock) {
                @Nullable ClientCallStreamObserver<StreamRequest> stream = requestStream.get();
                again = !closed.get() && stream != null
                        && ((writes.isEmpty() && inputClosed && !halfCloseSent)
                                || (!writes.isEmpty() && stream.isReady()));
            }
            if (again) {
                drainWrites();
            }
        }
    }

    private TransportInput.DispatchDecision dispatchDecision() {
        synchronized (lock) {
            return closed.get() || inputClosed ? TransportInput.DispatchDecision.SESSION_CLOSED
                    : TransportInput.DispatchDecision.PERMITTED;
        }
    }

    @Override
    public CompletionStage<Void> halfCloseInput() {
        synchronized (lock) {
            inputClosed = true;
        }
        drainWrites();
        return halfCloseResult.minimalCompletionStage();
    }

    @Override
    public void close() {
        closeWithCause(new java.util.concurrent.CancellationException("gRPC live session closed"));
    }

    private void cancelInput(@Nullable PendingWrite pending) {
        if (pending != null) {
            retire(pending);
        }
    }

    private void cancelRpc() {
        cancellationRequested.set(true);
        @Nullable ClientCallStreamObserver<StreamRequest> stream = requestStream.get();
        if (stream != null) {
            stream.cancel("gRPC live session cancelled", null);
        }
    }

    private void closeWithCause(Throwable cause) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        closeCause = cause;
        List<PendingWrite> pendingWrites;
        synchronized (lock) {
            inputClosed = true;
            pendingWrites = new ArrayList<>(activeWrites);
            writes.clear();
        }
        cancelRpc();
        for (PendingWrite pending : pendingWrites) {
            if (pending.input != null && pending.input.currentResult() == null) {
                if (pending.input.wasDispatched()) {
                    pending.input.complete(TransportInputResult.indeterminate(pending.taskId, pending.reference, cause));
                } else {
                    pending.input.seal(TransportInput.DispatchDecision.SESSION_CLOSED, cause);
                }
            }
        }
        if (!halfCloseResult.isDone()) {
            halfCloseResult.completeExceptionally(cause);
        }
        if (openingInput != null && openingInput.currentResult() == null) {
            if (openingInput.wasDispatched()) {
                openingInput.complete(TransportInputResult.indeterminate(inputTaskIdFromOpener(),
                        openerReference(), cause));
            } else {
                openingInput.seal(TransportInput.DispatchDecision.SESSION_CLOSED, cause);
            }
        }
        activeSessions.remove(this);
    }

    @Nullable Throwable closeCauseForDiagnostics() {
        return closeCause;
    }

    /** The opener's message reference when it carries one; artifact-only openers have no correlation token. */
    private @Nullable String openerReference() {
        if (!opener.hasSendMessage()) {
            return null;
        }
        String id = opener.getSendMessage().getMessage().getMessageId();
        return id.isEmpty() ? null : id;
    }

    private @Nullable String inputTaskIdFromOpener() {
        if (!opener.hasSendMessage()) {
            return null;
        }
        if (opener.getSendMessage().hasMessage() && !opener.getSendMessage().getMessage().getTaskId().isEmpty()) {
            return opener.getSendMessage().getMessage().getTaskId();
        }
        for (var update : opener.getSendMessage().getArtifactUpdatesList()) {
            if (!update.getTaskId().isEmpty()) {
                return update.getTaskId();
            }
        }
        return null;
    }

    private void retire(PendingWrite pending) {
        boolean removed;
        synchronized (lock) {
            removed = writes.remove(pending);
            activeWrites.remove(pending);
            if (pending.messageOnly && pending.reference != null) {
                byReference.remove(pending.reference, pending);
            }
        }
        if (removed) {
            drainWrites();
        }
    }

    private static final class PendingWrite {
        private final @Nullable TransportInput input;
        private final StreamRequest request;
        private final @Nullable String taskId;
        private final @Nullable String reference;
        private final boolean messageOnly;
        private long dispatchSequence = -1;
        private long generationWatermark;
        private final boolean opening;

        private PendingWrite(@Nullable TransportInput input, StreamRequest request, @Nullable String taskId,
                @Nullable String reference, boolean opening, boolean messageOnly) {
            this.input = input;
            this.request = request;
            this.taskId = taskId;
            this.reference = reference;
            this.opening = opening;
            this.messageOnly = messageOnly;
        }
    }
}
