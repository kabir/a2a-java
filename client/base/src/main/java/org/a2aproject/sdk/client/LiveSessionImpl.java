package org.a2aproject.sdk.client;

import java.io.Writer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportInput;
import org.a2aproject.sdk.client.transport.spi.TransportInput.DecisionRecorder;
import org.a2aproject.sdk.client.transport.spi.TransportInput.DispatchDecision;
import org.a2aproject.sdk.client.transport.spi.TransportInput.TerminalSnapshot;
import org.a2aproject.sdk.client.transport.spi.TransportInputResult;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamError;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TimelineEntry;
import org.jspecify.annotations.Nullable;

/** Generic client-side lifecycle and evidence policy shared by all live bindings. */
final class LiveSessionImpl implements LiveSession {
    private static final LiveSessionOptions DEFAULT_OPTIONS = LiveSessionOptions.defaults();
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "a2a-live-session-deadline");
        thread.setDaemon(true);
        return thread;
    });
    private final Object lock = new Object();
    private final TransportLiveSession transport;
    private final GenerationReliability reliability;
    private final AgentCard agentCard;
    private final String protocolVersion;
    private final LiveSessionOptions options;
    private final ScheduledExecutorService timer;
    private final ReadinessNotifier.Reservation readinessReservation;
    private final ReadinessNotifier halfCloseNotifier;
    private final ExchangeClose exchangeClose;
    private final Runnable beforeOpeningOutcomePublication;
    private final Runnable afterReadinessClaimBeforePublish;
    private final Runnable afterCloseClaimBeforeCleanup;
    private final ClientTaskReducer reducer = new ClientTaskReducer();
    private final CompletableFuture<Void> ready = new CompletableFuture<>();
    private final CompletableFuture<Void> halfClose = new CompletableFuture<>();
    private final CompletionStage<Void> halfCloseView = halfClose.minimalCompletionStage();
    private final Map<String, InputState> active = new HashMap<>();
    private final Map<String, InputState> activeReferences = new HashMap<>();
    private final Set<String> retainedReferences = new HashSet<>();
    private final Set<String> observedReferences = new HashSet<>();
    private final Map<String, Candidate> candidates = new HashMap<>();
    private final ArrayDeque<InputState> queued = new ArrayDeque<>();
    private final OrdinaryInputObservation observation;
    private @Nullable ScheduledFuture<?> openingDeadline;
    private @Nullable InputHandle openingInput;
    private @Nullable InputState openingInputState;
    private @Nullable String expectedTaskId;
    private @Nullable String expectedContextId;
    private @Nullable String boundTaskId;
    private @Nullable String boundContextId;
    private ReadinessDecision readinessDecision = ReadinessDecision.PENDING;
    private @Nullable Throwable readinessFailure;
    private boolean readinessPublicationStarted;
    private boolean transportReady;
    private boolean closed;
    private boolean bindingClosed;
    private boolean openingPublicationPending;
    private boolean inputClosed;
    private boolean halfCloseStarted;
    private boolean halfCloseClaimed;
    private ReadinessNotifier.@Nullable Reservation halfCloseReservation;
    private @Nullable ClientCallContext halfCloseContext;
    private final Set<InputState> uplink = new HashSet<>();
    private @Nullable Consumer<LiveSessionImpl> ownerRemoval;
    private final ThreadLocal<List<Runnable>> framePublications = new ThreadLocal<>();
    private boolean referenceTrackingExhausted;
    private long pendingBytes;
    private long frameSequence;
    private final ThreadLocal<Long> currentFrameSequence = new ThreadLocal<>();
    private final ThreadLocal<Boolean> frameAfterOpeningDispatch = new ThreadLocal<>();
    private final ThreadLocal<Boolean> frameOpeningErrorAfterDispatch = new ThreadLocal<>();
    private final ThreadLocal<Boolean> frameMessageReferenceIsNew = new ThreadLocal<>();
    private final ThreadLocal<Boolean> frameOpeningReferenceWasObserved = new ThreadLocal<>();

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion)
            throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, DEFAULT_OPTIONS.inputTimeout(),
                DEFAULT_OPTIONS.openingTimeout());
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, ReadinessNotifier.Reservation readinessReservation)
            throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, DEFAULT_OPTIONS.inputTimeout(),
                DEFAULT_OPTIONS.openingTimeout(), TIMER, () -> { }, () -> { }, () -> { }, readinessReservation,
                new ExchangeClose(transport));
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, ReadinessNotifier.Reservation readinessReservation,
            ExchangeClose exchangeClose) throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, DEFAULT_OPTIONS.inputTimeout(),
                DEFAULT_OPTIONS.openingTimeout(), TIMER, () -> { }, () -> { }, () -> { }, readinessReservation,
                exchangeClose);
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, @Nullable ScheduledExecutorService timer,
            Runnable beforeOpeningOutcomePublication, ReadinessNotifier.Reservation readinessReservation,
            ExchangeClose exchangeClose) throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, DEFAULT_OPTIONS.inputTimeout(),
                DEFAULT_OPTIONS.openingTimeout(), timer == null ? TIMER : timer,
                beforeOpeningOutcomePublication, () -> { }, () -> { }, readinessReservation, exchangeClose);
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, @Nullable ScheduledExecutorService timer,
            Runnable beforeOpeningOutcomePublication, ReadinessNotifier.Reservation readinessReservation,
            ExchangeClose exchangeClose, ReadinessNotifier halfCloseNotifier) throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, DEFAULT_OPTIONS.inputTimeout(),
                DEFAULT_OPTIONS.openingTimeout(), timer == null ? TIMER : timer,
                beforeOpeningOutcomePublication, () -> { }, () -> { }, readinessReservation, exchangeClose,
                halfCloseNotifier);
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, ScheduledExecutorService timer,
            ReadinessNotifier.Reservation readinessReservation, ExchangeClose exchangeClose)
            throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, DEFAULT_OPTIONS.inputTimeout(),
                DEFAULT_OPTIONS.openingTimeout(), timer, () -> { }, () -> { }, () -> { }, readinessReservation,
                exchangeClose);
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, Duration inputTimeout, Duration openingTimeout)
            throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, inputTimeout, openingTimeout, TIMER);
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, Duration inputTimeout, Duration openingTimeout,
            ScheduledExecutorService timer) throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, inputTimeout, openingTimeout, timer,
                () -> { }, () -> { });
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, Duration inputTimeout, Duration openingTimeout,
            ScheduledExecutorService timer, Runnable beforeOpeningOutcomePublication) throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, inputTimeout, openingTimeout, timer,
                beforeOpeningOutcomePublication, () -> { });
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, Duration inputTimeout, Duration openingTimeout,
            ScheduledExecutorService timer, Runnable beforeOpeningOutcomePublication,
            Runnable afterReadinessClaimBeforePublish) throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, inputTimeout, openingTimeout, timer,
                beforeOpeningOutcomePublication, afterReadinessClaimBeforePublish, () -> { }, testReservation());
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, Duration inputTimeout, Duration openingTimeout,
            ScheduledExecutorService timer, Runnable beforeOpeningOutcomePublication,
            Runnable afterReadinessClaimBeforePublish, ReadinessNotifier.Reservation readinessReservation)
            throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, inputTimeout, openingTimeout, timer,
                beforeOpeningOutcomePublication, afterReadinessClaimBeforePublish, () -> { }, readinessReservation);
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, Duration inputTimeout, Duration openingTimeout,
            ScheduledExecutorService timer, Runnable beforeOpeningOutcomePublication,
            Runnable afterReadinessClaimBeforePublish, Runnable afterCloseClaimBeforeCleanup,
            ReadinessNotifier.Reservation readinessReservation)
            throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, inputTimeout, openingTimeout, timer,
                beforeOpeningOutcomePublication, afterReadinessClaimBeforePublish, afterCloseClaimBeforeCleanup,
                readinessReservation, new ExchangeClose(transport));
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, Duration inputTimeout, Duration openingTimeout,
            ScheduledExecutorService timer, Runnable beforeOpeningOutcomePublication,
            Runnable afterReadinessClaimBeforePublish, Runnable afterCloseClaimBeforeCleanup,
            ReadinessNotifier.Reservation readinessReservation, ExchangeClose exchangeClose)
            throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion, inputTimeout, openingTimeout, timer,
                beforeOpeningOutcomePublication, afterReadinessClaimBeforePublish, afterCloseClaimBeforeCleanup,
                readinessReservation, exchangeClose, new ReadinessNotifier(16));
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, Duration inputTimeout, Duration openingTimeout,
            ScheduledExecutorService timer, Runnable beforeOpeningOutcomePublication,
            Runnable afterReadinessClaimBeforePublish, Runnable afterCloseClaimBeforeCleanup,
            ReadinessNotifier.Reservation readinessReservation, ExchangeClose exchangeClose,
            ReadinessNotifier halfCloseNotifier) throws A2AClientException {
        this(transport, params, reliability, agentCard, protocolVersion,
                optionsWithTimeouts(inputTimeout, openingTimeout), reserveOpeningInput(params,
                        optionsWithTimeouts(inputTimeout, openingTimeout)),
                timer, beforeOpeningOutcomePublication, afterReadinessClaimBeforePublish,
                afterCloseClaimBeforeCleanup, readinessReservation, exchangeClose, halfCloseNotifier);
    }

    LiveSessionImpl(TransportLiveSession transport, LiveOpenParams params, GenerationReliability reliability,
            AgentCard agentCard, String protocolVersion, LiveSessionOptions options,
            OpeningInputReservation openingReservation, @Nullable ScheduledExecutorService timer,
            Runnable beforeOpeningOutcomePublication, Runnable afterReadinessClaimBeforePublish,
            Runnable afterCloseClaimBeforeCleanup, ReadinessNotifier.Reservation readinessReservation,
            ExchangeClose exchangeClose, ReadinessNotifier halfCloseNotifier) throws A2AClientException {
        this.transport = transport;
        this.timer = timer == null ? TIMER : timer;
        this.readinessReservation = readinessReservation;
        this.halfCloseNotifier = halfCloseNotifier;
        this.exchangeClose = exchangeClose;
        this.beforeOpeningOutcomePublication = beforeOpeningOutcomePublication;
        this.afterReadinessClaimBeforePublish = afterReadinessClaimBeforePublish;
        this.afterCloseClaimBeforeCleanup = afterCloseClaimBeforeCleanup;
        this.reliability = reliability;
        this.agentCard = agentCard;
        this.protocolVersion = protocolVersion;
        this.options = options;
        seedIdentity(params);
        observation = OrdinaryInputObservation.live(reducer, reliability, ready,
                new OrdinaryInputObservation.LiveLifecycle() {
                    @Override
                    public void terminate(ObservationEnd.Kind kind, @Nullable Throwable cause) {
                        endSession(kind, cause);
                    }

                    @Override
                    public @Nullable ObservationUpdate frame(TransportFrame frame) {
                        return processFrame(frame);
                    }
                }, options.maxBufferedFrames(), options.maxBufferedBytes());
        long delayMillis = Math.max(1, options.openingTimeout().toMillis());
        ScheduledFuture<?> scheduledOpeningDeadline =
                this.timer.schedule(this::expireReadiness, delayMillis, TimeUnit.MILLISECONDS);
        installOpeningDeadline(scheduledOpeningDeadline);
        try {
            if (params.input() != null) {
                TransportInput initial = transport.openingInput();
                if (initial == null) {
                    throw new A2AClientException("Live transport did not expose its opening input handle");
                }
                openingInput = registerOpeningInput(params.input(), initial, openingReservation);
            }

            TransportObservation source = transport.observation();
            observation.startLive(source);
            source.ready().whenComplete((ignored, failure) -> {
                if (failure != null) {
                    failOpening(unwrap(failure));
                } else {
                    synchronized (lock) {
                        transportReady = true;
                    }
                    completeReadyIfKnownIdentity();
                }
            });
            source.completion().whenComplete((end, failure) -> {
                if (failure != null) {
                    finish(TransportEnd.failed(unwrap(failure)));
                } else if (end != null && end.kind() != TransportEnd.Kind.COMPLETED) {
                    finish(end);
                }
            });
        } catch (RuntimeException | Error initializationFailure) {
            List<InputState> partiallyInitialized;
            synchronized (lock) {
                closed = true;
                inputClosed = true;
                partiallyInitialized = new ArrayList<>(active.values());
                for (InputState state : partiallyInitialized) {
                    state.finished = true;
                    releasePendingBytesLocked(state);
                    if (state.deadline != null) {
                        state.deadline.cancel(false);
                    }
                }
                active.clear();
                activeReferences.clear();
                queued.clear();
                uplink.clear();
                pendingBytes = 0;
            }
            cancelOpeningDeadline();
            for (InputState state : partiallyInitialized) {
                state.transportInput.cancel();
            }
            openingReservation.release();
            readinessReservation.abort();
            throw initializationFailure;
        }
    }

    private static ReadinessNotifier.Reservation testReservation() {
        try {
            return new ReadinessNotifier(16).reserve();
        } catch (A2AClientException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static final class ExchangeClose {
        private final TransportLiveSession transport;
        private final AtomicBoolean closed = new AtomicBoolean();

        ExchangeClose(TransportLiveSession transport) {
            this.transport = transport;
        }

        void close() {
            if (closed.compareAndSet(false, true)) {
                transport.close();
            }
        }
    }

    @Override
    public TaskObservation observation() {
        return observation;
    }

    @Override
    public @Nullable InputHandle openingInput() {
        return openingInput;
    }

    @Override
    public CompletionStage<Void> ready() {
        return ready.minimalCompletionStage();
    }

    @Override
    public InputHandle sendInput(SendInputParams params, @Nullable ClientCallContext context) {
        String id = UUID.randomUUID().toString();
        InputHandle handle = new InputHandle(id, () -> cancelById(id));
        final @Nullable ClientCallContext capturedContext;
        try {
            capturedContext = transport.captureCallContext(context);
        } catch (RuntimeException captureFailure) {
            handle.complete(outcome(InputOutcome.Kind.NOT_SENT, InputOutcome.Evidence.PRE_DISPATCH,
                    boundTaskId, null, captureFailure));
            return handle;
        }
        final InputState state;
        Throwable localFailure = null;
        synchronized (lock) {
            if (closed || inputClosed) {
                localFailure = new A2AClientException("Live input admission is closed");
                state = null;
            } else if (params == null) {
                localFailure = new IllegalArgumentException("params must not be null");
                state = null;
            } else {
                String reference = messageId(params);
                long bytes = sizeOf(params, options.maxInputBytes());
                if (referenceTrackingExhausted) {
                    localFailure = new A2AClientException("Live message reference retention limit exceeded");
                    state = null;
                } else if (reference != null && retainedReferences.contains(reference)) {
                    localFailure = new A2AClientException("Live message reference was already used or observed: " + reference);
                    state = null;
                } else if (reference != null && retainedReferences.size() >= options.maxTrackedReferences()) {
                    referenceTrackingExhausted = true;
                    inputClosed = true;
                    localFailure = new A2AClientException("Live message reference retention limit exceeded");
                    state = null;
                } else if (bytes > options.maxInputBytes() || active.size() >= options.maxPendingInputs()
                        || bytes > options.maxPendingBytes() - pendingBytes) {
                    localFailure = new A2AClientException("Live input pending limit exceeded");
                    state = null;
                } else if (boundTaskId != null && !matchesBoundTask(params, boundTaskId)) {
                    localFailure = new A2AClientException("Live input targets a different task than this session");
                    state = null;
                } else {
                    try {
                        ClientInputPolicy.validateSend(protocolVersion, params, agentCard, reliability);
                    } catch (A2AClientException invalid) {
                        localFailure = invalid;
                    }
                    if (localFailure != null) {
                        state = null;
                    } else {
                        state = new InputState(handle, params, reference, bytes, capturedContext,
                                options.inputTimeout(), null);
                        observeResult(state);
                        active.put(id, state);
                        if (reference != null) {
                            retainReferenceLocked(reference);
                            activeReferences.put(reference, state);
                        }
                        pendingBytes += bytes;
                        state.pendingBytesReserved = true;
                        state.queued = true;
                        queued.add(state);
                        uplink.add(state);
                        observeDispatch(state);
                        state.deadline = timer.schedule(() -> expire(state),
                                Math.max(1, options.inputTimeout().toMillis()), TimeUnit.MILLISECONDS);
                    }
                }
            }
        }
        if (localFailure != null) {
            handle.complete(outcome(InputOutcome.Kind.NOT_SENT, InputOutcome.Evidence.PRE_DISPATCH,
                    boundTaskId, null, localFailure));
        } else {
            flushQueued();
        }
        return handle;
    }

    @Override
    public CompletionStage<Void> halfCloseInput() {
        synchronized (lock) {
            if (halfCloseReservation != null) {
                return halfCloseView;
            }
            if (closed) {
                return CompletableFuture.failedFuture(new A2AClientException("Live session is closed"));
            }
        }
        final @Nullable ClientCallContext capturedContext;
        try {
            capturedContext = transport.captureCallContext(null);
        } catch (RuntimeException captureFailure) {
            synchronized (lock) {
                if (halfCloseReservation != null) {
                    return halfCloseView;
                }
            }
            return CompletableFuture.failedFuture(captureFailure);
        }
        synchronized (lock) {
            if (halfCloseReservation != null) {
                return halfCloseView;
            }
            if (closed) {
                return CompletableFuture.failedFuture(new A2AClientException("Live session is closed"));
            }
            try {
                halfCloseReservation = halfCloseNotifier.reserve();
            } catch (A2AClientException failure) {
                return CompletableFuture.failedFuture(failure);
            }
            inputClosed = true;
            halfCloseContext = capturedContext;
        }
        flushQueued();
        tryHalfClose();
        return halfCloseView;
    }

    @Override
    public void close() {
        endSession(ObservationEnd.Kind.CANCELLED, null);
    }

    private @Nullable ObservationUpdate processFrame(TransportFrame frame) {
        List<Runnable> publications = new ArrayList<>();
        @Nullable ObservationUpdate update;
        try {
            synchronized (lock) {
                if (closed) {
                    return null;
                }
                framePublications.set(publications);
                try {
                    beforeFrame(frame);
                    TaskView view = frame.streamError() == null ? reliability.reduceFrame(reducer, frame) : null;
                    afterFrame(frame);
                    update = view == null ? null : new ObservationUpdate(frame.event(), view);
                } finally {
                    framePublications.remove();
                }
            }
        } finally {
            publications.forEach(Runnable::run);
        }
        return update;
    }

    private boolean deferFramePublication(Runnable action) {
        List<Runnable> publications = framePublications.get();
        if (publications == null) {
            return false;
        }
        publications.add(action);
        return true;
    }

    private void seedIdentity(LiveOpenParams params) {
        ObserveTaskParams subscription = params.subscription();
        if (subscription != null) {
            expectedTaskId = subscription.id();
            reducer.expectIdentity(subscription.id(), null);
            return;
        }
        SendInputParams input = params.input();
        if (input == null) {
            return;
        }
        Message message = input.message();
        if (message != null && message.taskId() != null && !message.taskId().isBlank()) {
            expectIdentity(message.taskId(), message.contextId());
        } else if (message == null && !input.artifactUpdates().isEmpty()) {
            TaskArtifactUpdateEvent artifact = input.artifactUpdates().get(0);
            expectIdentity(artifact.taskId(), artifact.contextId());
        }
    }

    private void expectIdentity(String taskId, @Nullable String contextId) {
        expectedTaskId = taskId;
        expectedContextId = contextId;
        reducer.expectIdentity(taskId, contextId);
    }

    private void validateIdentity(String taskId, @Nullable String contextId) {
        synchronized (lock) {
            if (expectedTaskId != null && !expectedTaskId.equals(taskId)) {
                throw new IllegalArgumentException("Live server binding conflicts with requested task");
            }
            if (expectedContextId != null && contextId != null && !expectedContextId.equals(contextId)) {
                throw new IllegalArgumentException("Live server binding conflicts with requested context");
            }
            if (boundTaskId != null && !boundTaskId.equals(taskId)) {
                throw new IllegalArgumentException("Live opener identity changed task");
            }
            if (boundContextId != null && contextId != null && !boundContextId.equals(contextId)) {
                throw new IllegalArgumentException("Live opener identity changed context");
            }
        }
    }

    /** Publish binding only after the current frame has passed reduction and reliability updates. */
    private boolean bindIdentity(String taskId, @Nullable String contextId) {
        synchronized (lock) {
            if (closed || bindingClosed) {
                return false;
            }
            validateIdentity(taskId, contextId);
            boundTaskId = taskId;
            if (contextId != null) {
                boundContextId = contextId;
            }
            reducer.expectIdentity(taskId, contextId);
        }
        completeReadyIfKnownIdentity();
        return true;
    }

    void beforeFrame(TransportFrame frame) {
        long sequence;
        boolean afterOpeningDispatch = false;
        boolean openingErrorAfterDispatch = false;
        boolean openingReferenceWasObserved = false;
        boolean messageReferenceIsNew = false;
        synchronized (lock) {
            sequence = ++frameSequence;
            InputState opener = openingInputState;
            if (frame.event() instanceof Task && opener != null && opener.reference != null) {
                openingReferenceWasObserved = observedReferences.contains(opener.reference);
            }
            messageReferenceIsNew = recordFrameReferencesLocked(frame.event());
            if (openingInput != null) {
                if (opener != null && opener.transportInput.wasDispatched()) {
                    openingErrorAfterDispatch = true;
                    if (boundTaskId == null) {
                        if (opener.dispatchSequence < 0) {
                            opener.dispatchSequence = sequence - 1;
                        }
                        afterOpeningDispatch = true;
                    }
                }
            }
        }
        currentFrameSequence.set(sequence);
        frameAfterOpeningDispatch.set(afterOpeningDispatch);
        frameOpeningErrorAfterDispatch.set(openingErrorAfterDispatch);
        frameMessageReferenceIsNew.set(messageReferenceIsNew);
        frameOpeningReferenceWasObserved.set(openingReferenceWasObserved);
        String taskId = taskIdOf(frame.event());
        String contextId = contextIdOf(frame.event());
        if (taskId != null) {
            validateIdentity(taskId, contextId);
        }
        StreamError error = frame.streamError();
        if (error != null && error.taskId() != null) {
            validateIdentity(error.taskId(), null);
        }
    }

    void afterFrame(TransportFrame frame) {
        long sequence = currentFrameSequence.get() == null ? -1 : currentFrameSequence.get();
        boolean afterOpeningDispatch = Boolean.TRUE.equals(frameAfterOpeningDispatch.get());
        boolean openingErrorAfterDispatch = Boolean.TRUE.equals(frameOpeningErrorAfterDispatch.get());
        boolean messageReferenceIsNew = Boolean.TRUE.equals(frameMessageReferenceIsNew.get());
        boolean openingReferenceWasObserved = Boolean.TRUE.equals(frameOpeningReferenceWasObserved.get());
        currentFrameSequence.remove();
        frameAfterOpeningDispatch.remove();
        frameOpeningErrorAfterDispatch.remove();
        frameMessageReferenceIsNew.remove();
        frameOpeningReferenceWasObserved.remove();
        StreamError error = frame.streamError();
        if (error != null) {
            if (!frame.streamErrorReferenceAmbiguous()) {
                correlateStreamError(error, sequence, openingErrorAfterDispatch);
            }
            return;
        }
        String frameTaskId = taskIdOf(frame.event());
        @Nullable InputState reconciled = null;
        @Nullable InputOutcome reconciledOutcome = null;
        @Nullable OpeningSettlement openingSettlement = null;
        synchronized (lock) {
            if (frame.event() instanceof Task task) {
                openingSettlement = openingTaskProofLocked(task, afterOpeningDispatch,
                        openingReferenceWasObserved);
            } else if (frame.event() instanceof TaskMessageUpdateEvent update
                    && update.message().messageId() != null) {
                String reference = update.message().messageId();
                InputState state = activeReferences.get(reference);
                if (messageReferenceIsNew && state != null && !state.finished && !state.opening
                        && state.transportInput.wasDispatched()
                        && sequence > state.dispatchSequence && sameTask(state, update.taskId())
                        && !reliability.isTainted(update.taskId()) && update.generation() > 0
                        && reducerAcceptedMessageUpdate(update)) {
                    candidates.putIfAbsent(candidateKey(update.taskId(), reference),
                            new Candidate(sequence, update.generation()));
                    reconciled = state;
                    reconciledOutcome = classifyRecordedLocked(state, state.transportInput.snapshot());
                }
            }
        }
        if (openingSettlement != null) {
            publishSettlement(openingSettlement.state, openingSettlement.outcome);
            if (openingSettlement.outcome.kind() == InputOutcome.Kind.REJECTED
                    || openingSettlement.outcome.kind() == InputOutcome.Kind.NOT_SENT) {
                return;
            }
        }
        if (frameTaskId != null && mayBindFromFrame(frame.event(), afterOpeningDispatch)) {
            bindIdentity(frameTaskId, contextIdOf(frame.event()));
        }
        if (reconciled != null && reconciledOutcome != null) {
            publishSettlement(reconciled, reconciledOutcome);
        }
        completeReadyIfKnownIdentity();
    }

    private boolean mayBindFromFrame(@Nullable StreamingEventKind event, boolean afterOpeningDispatch) {
        synchronized (lock) {
            if (closed || bindingClosed) {
                return false;
            }
            if (openingInput == null || boundTaskId != null) {
                return true;
            }
            return event instanceof Task && afterOpeningDispatch;
        }
    }

    private void correlateStreamError(StreamError error, long sequence, boolean openingErrorAfterDispatch) {
        String reference = error.referenceId();
        if (reference == null) {
            return;
        }
        InputState state;
        @Nullable InputOutcome classified;
        synchronized (lock) {
            state = activeReferences.get(reference);
            if (state == null || state.finished || !messageOnly(state) || !state.transportInput.wasDispatched()
                    || (state.opening && !openingErrorAfterDispatch)
                    || sequence <= state.dispatchSequence
                    || (error.taskId() != null && state.taskId != null && !error.taskId().equals(state.taskId))
                    || (error.taskId() != null && state.taskId == null && !state.opening)) {
                return;
            }
            Throwable cause = new A2AClientException("Live input rejected (" + error.code() + "): "
                    + (error.message() == null ? "" : error.message()));
            TransportInputResult rejection = new TransportInputResult(TransportInputResult.Kind.REJECTED,
                    TransportInputResult.Evidence.EXACT_REQUEST_REJECTION, state.taskId, reference, true, false, cause);
            state.transportInput.complete(rejection);
            InputOutcome recorded = classifyRecordedLocked(state, state.transportInput.snapshot());
            if (recorded != null) {
                classified = recorded;
            } else {
                InputOutcome rejected = outcome(InputOutcome.Kind.REJECTED,
                        InputOutcome.Evidence.EXACT_REQUEST_REJECTION, state.taskId, reference, cause);
                classified = claimSettlementLocked(state, rejected) ? rejected : null;
            }
        }
        if (classified != null) {
            publishSettlement(state, classified);
        }
    }

    private void completeReadyIfKnownIdentity() {
        if (deferFramePublication(this::completeReadyIfKnownIdentity)) {
            return;
        }
        synchronized (lock) {
            claimReadinessSuccessLocked();
        }
        publishReadinessDecision();
        boolean mayFlush;
        synchronized (lock) {
            mayFlush = transportReady && boundTaskId != null && !closed && !bindingClosed
                    && !openingPublicationPending && readinessDecision == ReadinessDecision.READY
                    && readinessPublicationStarted;
        }
        if (mayFlush) {
            flushQueued();
        }
    }

    private boolean claimReadinessSuccessLocked() {
        if (readinessDecision != ReadinessDecision.PENDING || !transportReady
                || (boundTaskId == null && expectedTaskId == null) || closed || bindingClosed) {
            return false;
        }
        readinessDecision = ReadinessDecision.READY;
        return true;
    }

    private void claimReadinessFailureLocked(Throwable failure) {
        if (readinessDecision == ReadinessDecision.PENDING) {
            readinessDecision = ReadinessDecision.FAILED;
            readinessFailure = failure;
        }
    }

    /** Installs the timer handle unless timeout/termination already won before schedule returned it. */
    private void installOpeningDeadline(ScheduledFuture<?> deadline) {
        boolean cancel;
        synchronized (lock) {
            cancel = closed || readinessDecision != ReadinessDecision.PENDING;
            if (!cancel) {
                openingDeadline = deadline;
            }
        }
        if (cancel) {
            deadline.cancel(false);
        }
    }

    /** Atomically detaches the stored timer handle so cleanup and readiness publication may race safely. */
    private void cancelOpeningDeadline() {
        @Nullable ScheduledFuture<?> deadline;
        synchronized (lock) {
            deadline = openingDeadline;
            openingDeadline = null;
        }
        if (deadline != null) {
            deadline.cancel(false);
        }
    }

    private void publishReadinessDecision() {
        ReadinessDecision decision;
        @Nullable Throwable failure;
        Runnable notification;
        synchronized (lock) {
            if (readinessDecision == ReadinessDecision.PENDING || readinessPublicationStarted
                    || (readinessDecision == ReadinessDecision.READY && openingPublicationPending)) {
                return;
            }
            decision = readinessDecision;
            failure = readinessFailure;
            notification = () -> {
                if (decision == ReadinessDecision.READY) {
                    afterReadinessClaimBeforePublish.run();
                }
                boolean completed = decision == ReadinessDecision.READY
                        ? ready.complete(null)
                        : ready.completeExceptionally(failure == null
                                ? new A2AClientException("Live session readiness failed") : failure);
                if (completed) {
                    cancelOpeningDeadline();
                }
            };
            readinessReservation.commit(notification);
            readinessPublicationStarted = true;
        }
    }

    private void failOpening(Throwable failure) {
        endSession(ObservationEnd.Kind.FAILED, failure);
    }

    /** The deadline may close the exchange only if it wins the pending readiness decision. */
    private void expireReadiness() {
        A2AClientException failure = new A2AClientException("Live session readiness deadline exceeded");
        Termination termination;
        synchronized (lock) {
            if (closed || readinessDecision != ReadinessDecision.PENDING) {
                return;
            }
            termination = claimTerminationLocked(ObservationEnd.Kind.FAILED, failure);
        }
        finishTermination(termination);
    }

    private void flushQueued() {
        while (true) {
            InputState state;
            @Nullable Throwable invalid = null;
            synchronized (lock) {
                if (!transportReady || boundTaskId == null || closed || bindingClosed
                        || openingPublicationPending || readinessDecision != ReadinessDecision.READY
                        || !readinessPublicationStarted || queued.isEmpty()) {
                    break;
                }
                state = queued.removeFirst();
                state.queued = false;
                state.taskId = boundTaskId;
                if (!matchesBoundTask(state.params, boundTaskId)) {
                    invalid = new A2AClientException("Queued live input targets a different task than this session");
                } else {
                    state.handoff = true;
                }
            }
            if (invalid != null) {
                terminate(state, DispatchDecision.TASK_MISMATCH, invalid, false);
            } else {
                dispatch(state);
            }
        }
        tryHalfClose();
    }

    private void dispatch(InputState state) {
        try {
            if (state.transportInput.currentResult() == null) {
                long remainingNanos = Math.max(0, state.deadlineNanos - System.nanoTime());
                transport.submitPreparedInput(state.params, options.inputCallOptions(remainingNanos), state.context,
                        Duration.ofNanos(remainingNanos), state.transportInput);
            }
        } catch (RuntimeException dispatchFailure) {
            terminate(state, DispatchDecision.INVALID, dispatchFailure, true);
        } finally {
            synchronized (lock) {
                state.handoff = false;
                retireUplinkLocked(state);
            }
            tryHalfClose();
        }
    }

    private void observeDispatch(InputState state) {
        state.transportInput.whenDispatchRecorded(ignored -> {
            synchronized (lock) {
                retireUplinkLocked(state);
                if (!closed && halfCloseReservation != null) {
                    halfCloseReservation.signal(() -> {
                        try {
                            tryHalfClose();
                        } catch (Throwable failure) {
                            synchronized (lock) {
                                claimHalfCloseLocked(failure);
                            }
                        }
                    });
                }
            }
        });
    }

    private void acquireDispatchPermit(InputState state, DecisionRecorder recorder) {
        synchronized (lock) {
            if (closed) {
                recorder.record(DispatchDecision.SESSION_CLOSED,
                        new A2AClientException("Live session closed before input write"));
                return;
            }
            if (bindingClosed) {
                recorder.record(DispatchDecision.SESSION_CLOSED,
                        new A2AClientException("Live opener was rejected before input write"));
                return;
            }
            if (openingPublicationPending || readinessDecision != ReadinessDecision.READY
                    || !readinessPublicationStarted) {
                recorder.record(DispatchDecision.SESSION_CLOSED,
                        new A2AClientException("Live opening outcome is not published before input write"));
                return;
            }
            String taskId = boundTaskId;
            if (taskId == null || !matchesBoundTask(state.params, taskId)) {
                recorder.record(DispatchDecision.TASK_MISMATCH,
                        new A2AClientException("Live input task identity is not bound or does not match"));
                return;
            }
            if (state.reference != null
                    && (referenceTrackingExhausted || observedReferences.contains(state.reference))) {
                recorder.record(DispatchDecision.INVALID,
                        new A2AClientException("Live message reference is no longer safe to dispatch"));
                return;
            }
            state.taskId = taskId;
            reliability.whileTaskLocked(taskId, () -> {
                if (System.nanoTime() >= state.deadlineNanos) {
                    return recorder.record(DispatchDecision.DEADLINE_EXPIRED,
                            new TimeoutException("Live input deadline exceeded"));
                }
                try {
                    ClientInputPolicy.validateSend(protocolVersion, state.params, agentCard, reliability, taskId);
                } catch (A2AClientException failure) {
                    DispatchDecision denial = reliability.isTainted(taskId)
                            ? DispatchDecision.GENERATION_TAINTED : DispatchDecision.INVALID;
                    return recorder.record(denial, failure);
                }
                if (recorder.record(DispatchDecision.PERMITTED, null)) {
                    state.dispatchSequence = frameSequence;
                    return true;
                }
                return false;
            });
        }
    }

    private void observeResult(InputState state) {
        state.transportInput.whenResultRecorded(snapshot -> {
            InputOutcome classified;
            synchronized (lock) {
                classified = state.finished ? null : classifyRecordedLocked(state, snapshot);
            }
            if (classified != null) {
                if (state.opening) {
                    beforeOpeningOutcomePublication.run();
                }
                publishSettlement(state, classified);
            }
        });
    }

    /**
     * Classifies and claims usable evidence under the session lock. Ambiguous evidence leaves the handle open.
     *
     * <p>T07b draft choice: the opening Task settles a message-bearing opener (message-only or with artifact
     * updates) as COMMITTED/EXACT_REQUEST_ACKNOWLEDGEMENT. The message proof is RC-defined; extending the
     * acknowledgement to the whole opening batch rests on this server's accepted batch-final opening
     * baseline and the post-RC dev-1.1 opening-application prose, and is not claimed as RC conformance.
     * Subsequent mixed batches keep the accepted T07a bounded-INDETERMINATE policy.
     */
    private @Nullable InputOutcome classifyRecordedLocked(InputState state, TerminalSnapshot snapshot) {
        TransportInputResult result = snapshot.result();
        if (result == null) {
            return null;
        }
        boolean dispatched = snapshot.dispatchDecision() == DispatchDecision.PERMITTED;
        InputOutcome classified;
        if (result.kind() == TransportInputResult.Kind.INDETERMINATE) {
            return null;
        } else if (result.kind() == TransportInputResult.Kind.NOT_SENT) {
            if (dispatched || result.evidence() != TransportInputResult.Evidence.PRE_DISPATCH) {
                return null;
            }
            classified = unresolvedOutcome(state, false, result.cause());
        } else {
            if (!dispatched || !result.afterDispatch() || result.replayed()
                    || !matchesReference(state, result.protocolReference())) {
                return null;
            }
            String taskId = result.taskId();
            boolean openingRejection = state.opening && result.kind() == TransportInputResult.Kind.REJECTED;
            if (openingRejection) {
                if (taskId != null && !openingRejectionTaskMatches(state, taskId, null)) {
                    return null;
                }
            } else if (state.opening && taskId != null
                    && result.kind() == TransportInputResult.Kind.COMMITTED
                    && result.evidence() == TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT) {
                try {
                    validateIdentity(taskId, null);
                } catch (IllegalArgumentException conflictingIdentity) {
                    return null;
                }
                state.taskId = taskId;
                if (!closed) {
                    boundTaskId = taskId;
                    reducer.expectIdentity(taskId, boundContextId);
                }
            } else if (!sameTask(state, taskId)) {
                return null;
            }

            if (result.kind() == TransportInputResult.Kind.REJECTED) {
                classified = outcome(InputOutcome.Kind.REJECTED, InputOutcome.Evidence.EXACT_REQUEST_REJECTION,
                        taskId != null ? taskId : state.taskId, result.protocolReference(), result.cause());
            } else if (result.evidence() == TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE) {
                String reference = state.reference;
                if (reference == null || taskId == null || !messageOnly(state)) {
                    return null;
                }
                InputOutcome committed = outcome(InputOutcome.Kind.COMMITTED,
                        InputOutcome.Evidence.EXACT_MESSAGE_UPDATE, taskId, result.protocolReference(), null);
                boolean claimed = reliability.whileTaskLocked(taskId, () -> {
                    Candidate candidate = candidates.get(candidateKey(taskId, reference));
                    return candidate != null && candidate.sequence() > state.dispatchSequence
                            && !reliability.isTainted(taskId) && claimSettlementLocked(state, committed);
                });
                return claimed ? committed : null;
            } else {
                classified = outcome(InputOutcome.Kind.COMMITTED, InputOutcome.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT,
                        taskId, result.protocolReference(), null);
            }
        }
        return claimSettlementLocked(state, classified) ? classified : null;
    }

    private boolean openingRejectionTaskMatches(InputState state, String suppliedTaskId,
            @Nullable String frameTaskId) {
        return (state.taskId == null || state.taskId.equals(suppliedTaskId))
                && (expectedTaskId == null || expectedTaskId.equals(suppliedTaskId))
                && (boundTaskId == null || boundTaskId.equals(suppliedTaskId))
                && (frameTaskId == null || frameTaskId.equals(suppliedTaskId));
    }

    private boolean messageOnly(InputState state) {
        return state.params.message() != null && state.params.artifactUpdates().isEmpty();
    }

    private boolean recordFrameReferencesLocked(@Nullable StreamingEventKind event) {
        if (event instanceof Task task) {
            int inspected = 0;
            Message currentStatusMessage = task.status().message();
            if (currentStatusMessage != null) {
                if (inspected++ >= options.maxTrackedReferences()) {
                    exhaustReferenceTrackingLocked();
                    return false;
                }
                if (currentStatusMessage.messageId() != null) {
                    recordObservedReferenceLocked(currentStatusMessage.messageId());
                }
            }
            List<Message> history = task.history();
            if (history != null) {
                for (Message message : history) {
                    if (inspected++ >= options.maxTrackedReferences()) {
                        exhaustReferenceTrackingLocked();
                        return false;
                    }
                    if (message.messageId() != null) {
                        recordObservedReferenceLocked(message.messageId());
                    }
                }
            }
            List<TimelineEntry> timeline = task.timeline();
            if (timeline != null) {
                for (TimelineEntry entry : timeline) {
                    if (inspected++ >= options.maxTrackedReferences()) {
                        exhaustReferenceTrackingLocked();
                        return false;
                    }
                    Message timelineMessage = null;
                    if (entry.entry() instanceof TimelineEntry.MessageValue message) {
                        timelineMessage = message.message();
                    } else if (entry.entry() instanceof TimelineEntry.StatusValue status) {
                        timelineMessage = status.status().message();
                    }
                    if (timelineMessage != null && timelineMessage.messageId() != null) {
                        recordObservedReferenceLocked(timelineMessage.messageId());
                    }
                }
            }
        } else if (event instanceof TaskMessageUpdateEvent update) {
            return update.message().messageId() != null
                    && recordObservedReferenceLocked(update.message().messageId());
        } else if (event instanceof TaskStatusUpdateEvent status) {
            Message message = status.status().message();
            if (message != null && message.messageId() != null) {
                recordObservedReferenceLocked(message.messageId());
            }
        } else if (event instanceof Message message && message.messageId() != null) {
            recordObservedReferenceLocked(message.messageId());
        }
        return false;
    }

    private void exhaustReferenceTrackingLocked() {
        referenceTrackingExhausted = true;
        inputClosed = true;
    }

    private boolean reducerAcceptedMessageUpdate(TaskMessageUpdateEvent update) {
        return reducer.appliedMessageUpdate(update);
    }

    private boolean recordObservedReferenceLocked(String reference) {
        if (observedReferences.contains(reference)) {
            return false;
        }
        if (!retainedReferences.contains(reference)
                && retainedReferences.size() >= options.maxTrackedReferences()) {
            referenceTrackingExhausted = true;
            inputClosed = true;
            return false;
        }
        observedReferences.add(reference);
        retainReferenceLocked(reference);
        return true;
    }

    private void retainReferenceLocked(String reference) {
        if (!retainedReferences.add(reference)) {
            return;
        }
        if (retainedReferences.size() >= options.maxTrackedReferences()) {
            referenceTrackingExhausted = true;
            inputClosed = true;
        }
    }

    /**
     * Proves a dispatched message-bearing opener from an opening Task: its history must contain the opener's
     * uniquely identified message exactly once, unreplayed and untainted.
     *
     * <p>T07b draft choice: the proof covers a message-bearing opener with artifact updates too. The message
     * proof is RC-defined; treating the batch-final opening Task as the whole opening batch's
     * EXACT_REQUEST_ACKNOWLEDGEMENT rests on this server's accepted batch-final opening baseline and the
     * post-RC dev-1.1 opening-application prose, and is not claimed as RC conformance. Artifact-only openers
     * have no message reference and stay bounded INDETERMINATE.
     */
    private @Nullable OpeningSettlement openingTaskProofLocked(Task task, boolean afterOpeningDispatch,
            boolean referenceWasObserved) {
        InputState opener = openingInputState;
        if (opener == null) {
            return null;
        }
        if (opener.claimedOutcome != null) {
            return new OpeningSettlement(opener, opener.claimedOutcome);
        }
        if (!afterOpeningDispatch || openingInput == null || active.get(openingInput.localId()) != opener
                || opener.finished || opener.params.message() == null || opener.reference == null
                || !opener.transportInput.wasDispatched() || !sameTaskOrUnbound(opener, task.id())) {
            return null;
        }
        TerminalSnapshot snapshot = opener.transportInput.snapshot();
        OpeningSettlement rejected = exactOpeningRejectionLocked(opener, task, snapshot);
        if (rejected != null) {
            return rejected;
        }

        List<Message> history = task.history();
        if (history == null || referenceWasObserved || reliability.isTainted(task.id())) {
            return null;
        }
        if (history.size() > options.maxTrackedReferences()) {
            referenceTrackingExhausted = true;
            inputClosed = true;
            return null;
        }
        int matchingMessages = 0;
        for (Message message : history) {
            if (opener.reference.equals(message.messageId())) {
                matchingMessages++;
            }
        }
        if (matchingMessages != 1) {
            return null;
        }
        opener.transportInput.complete(TransportInputResult.committed(task.id(), opener.reference,
                TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT));
        TerminalSnapshot recordedSnapshot = opener.transportInput.snapshot();
        rejected = exactOpeningRejectionLocked(opener, task, recordedSnapshot);
        if (rejected != null) {
            return rejected;
        }
        InputOutcome recorded = classifyRecordedLocked(opener, recordedSnapshot);
        if (recorded != null) {
            return new OpeningSettlement(opener, recorded);
        }
        opener.taskId = task.id();
        boundTaskId = task.id();
        boundContextId = task.contextId();
        reducer.expectIdentity(task.id(), task.contextId());
        InputOutcome committed = outcome(InputOutcome.Kind.COMMITTED,
                InputOutcome.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT, task.id(), opener.reference, null);
        if (!claimSettlementLocked(opener, committed)) {
            return null;
        }
        return new OpeningSettlement(opener, committed);
    }

    private @Nullable OpeningSettlement exactOpeningRejectionLocked(InputState opener, Task task,
            TerminalSnapshot snapshot) {
        TransportInputResult result = snapshot.result();
        if (result == null || result.kind() != TransportInputResult.Kind.REJECTED
                || snapshot.dispatchDecision() != DispatchDecision.PERMITTED || !result.afterDispatch()
                || result.replayed() || !matchesReference(opener, result.protocolReference())
                || (result.taskId() != null
                        && !openingRejectionTaskMatches(opener, result.taskId(), task.id()))) {
            return null;
        }
        InputOutcome rejected = classifyRecordedLocked(opener, snapshot);
        return rejected != null && rejected.kind() == InputOutcome.Kind.REJECTED
                ? new OpeningSettlement(opener, rejected) : null;
    }

    private boolean sameTaskOrUnbound(InputState state, String taskId) {
        return state.taskId == null || state.taskId.equals(taskId);
    }

    private InputOutcome unresolvedOutcome(InputState state, boolean dispatched, @Nullable Throwable cause) {
        return outcome(dispatched ? InputOutcome.Kind.INDETERMINATE : InputOutcome.Kind.NOT_SENT,
                dispatched ? InputOutcome.Evidence.NONE : InputOutcome.Evidence.PRE_DISPATCH,
                state.taskId, state.reference, cause);
    }

    private boolean matchesReference(InputState state, @Nullable String reference) {
        String expected = state.reference != null ? state.reference : state.handle.localId();
        return expected.equals(reference);
    }

    private boolean sameTask(InputState state, @Nullable String taskId) {
        return state.taskId != null && state.taskId.equals(taskId);
    }

    private void cancelById(String id) {
        InputState state;
        synchronized (lock) {
            state = active.get(id);
        }
        if (state != null) {
            terminate(state, DispatchDecision.CANCELLED, new CancellationException("Input cancelled"), true);
        }
    }

    private void expire(InputState state) {
        terminate(state, DispatchDecision.DEADLINE_EXPIRED, new TimeoutException("Live input deadline exceeded"), true);
    }

    private void terminate(InputState state, DispatchDecision denial, Throwable cause, boolean cancelPeer) {
        InputOutcome classified;
        synchronized (lock) {
            if (state.finished) {
                return;
            }
            TerminalSnapshot snapshot = state.transportInput.seal(denial, cause);
            state.individuallyCancelled = denial == DispatchDecision.CANCELLED
                    && snapshot.result() != null && snapshot.result().cause() == cause;
            InputOutcome recorded = classifyRecordedLocked(state, snapshot);
            classified = recorded != null ? recorded
                    : unresolvedOutcome(state, snapshot.dispatchDecision() == DispatchDecision.PERMITTED, cause);
            if (recorded == null) {
                claimSettlementLocked(state, classified);
            }
        }
        if (cancelPeer) {
            state.transportInput.cancel();
        }
        publishSettlement(state, classified);
    }

    private boolean claimSettlementLocked(InputState state, InputOutcome outcome) {
        if (state.finished) {
            return false;
        }
        state.finished = true;
        state.claimedOutcome = outcome;
        if (state.opening) {
            if (outcome.kind() == InputOutcome.Kind.COMMITTED) {
                openingPublicationPending = true;
                claimReadinessSuccessLocked();
            } else if (!state.individuallyCancelled && (outcome.kind() == InputOutcome.Kind.REJECTED
                    || outcome.kind() == InputOutcome.Kind.NOT_SENT)) {
                bindingClosed = true;
                inputClosed = true;
                Throwable failure = outcome.cause() != null ? outcome.cause()
                        : new A2AClientException("Live opener did not dispatch or was rejected");
                claimReadinessFailureLocked(failure);
            }
        }
        active.remove(state.handle.localId());
        if (state.reference != null) {
            activeReferences.remove(state.reference, state);
            if (state.taskId != null) {
                candidates.remove(candidateKey(state.taskId, state.reference));
            }
        }
        if (state.queued) {
            queued.remove(state);
            state.queued = false;
        }
        retireUplinkLocked(state);
        releasePendingBytesLocked(state);
        if (state.deadline != null) {
            state.deadline.cancel(false);
        }
        return true;
    }

    private void publishSettlement(InputState state, InputOutcome outcome) {
        if (deferFramePublication(() -> publishSettlement(state, outcome))) {
            return;
        }
        state.handle.complete(outcome);
        if (state.opening && !state.individuallyCancelled && (outcome.kind() == InputOutcome.Kind.REJECTED
                || outcome.kind() == InputOutcome.Kind.NOT_SENT)) {
            Throwable cause = outcome.cause() != null ? outcome.cause()
                    : new A2AClientException("Live opener did not dispatch or was rejected");
            failOpening(cause);
        }
        if (state.opening && outcome.kind() == InputOutcome.Kind.COMMITTED) {
            synchronized (lock) {
                if (state.claimedOutcome == outcome) {
                    openingPublicationPending = false;
                }
            }
            completeReadyIfKnownIdentity();
        }
        tryHalfClose();
    }

    private void finish(TransportEnd end) {
        ObservationEnd.Kind kind = switch (end.kind()) {
            case COMPLETED -> ObservationEnd.Kind.COMPLETED;
            case CANCELLED -> ObservationEnd.Kind.CANCELLED;
            case DEADLINE -> ObservationEnd.Kind.DEADLINE;
            case FAILED -> ObservationEnd.Kind.FAILED;
        };
        endSession(kind, end.cause());
    }

    private void endSession(ObservationEnd.Kind kind, @Nullable Throwable cause) {
        Termination termination = claimTermination(kind, cause);
        if (termination != null) {
            finishTermination(termination);
        }
    }

    @Nullable Termination claimTermination(ObservationEnd.Kind kind, @Nullable Throwable cause) {
        synchronized (lock) {
            return closed ? null : claimTerminationLocked(kind, cause);
        }
    }

    private Termination claimTerminationLocked(ObservationEnd.Kind kind, @Nullable Throwable cause) {
        closed = true;
        inputClosed = true;
        Throwable failure = cause != null ? cause : new A2AClientException("Live observation ended: " + kind);
        claimReadinessFailureLocked(kind == ObservationEnd.Kind.CANCELLED && cause == null
                ? new A2AClientException("Live session closed before ready") : failure);
        claimHalfCloseLocked(failure);
        List<InputState> settled = new ArrayList<>();
        for (InputState state : new ArrayList<>(active.values())) {
            TerminalSnapshot snapshot = state.transportInput.seal(DispatchDecision.SESSION_CLOSED, failure);
            InputOutcome classified = classifyRecordedLocked(state, snapshot);
            if (classified == null) {
                classified = unresolvedOutcome(state, snapshot.dispatchDecision() == DispatchDecision.PERMITTED,
                        failure);
                claimSettlementLocked(state, classified);
            }
            settled.add(state);
        }
        uplink.clear();
        ObservationEnd end = observation.claimEnd(kind, cause);
        return new Termination(settled, end);
    }

    private void finishTermination(Termination termination) {
        afterCloseClaimBeforeCleanup.run();
        try {
            termination.detach();
        } finally {
            termination.publish();
        }
    }

    boolean setOwnerRemoval(Consumer<LiveSessionImpl> removal) {
        synchronized (lock) {
            if (closed) {
                return false;
            }
            ownerRemoval = removal;
            return true;
        }
    }

    void detachExchange() {
        exchangeClose.close();
    }

    final class Termination {
        private final List<InputState> settled;
        private final @Nullable ObservationEnd end;

        private Termination(List<InputState> settled, @Nullable ObservationEnd end) {
            this.settled = settled;
            this.end = end;
        }

        void detach() {
            cancelOpeningDeadline();
            for (InputState state : settled) {
                state.transportInput.cancel();
            }
            exchangeClose.close();
        }

        void publish() {
            Consumer<LiveSessionImpl> removal;
            synchronized (lock) {
                removal = ownerRemoval;
            }
            if (removal != null) {
                removal.accept(LiveSessionImpl.this);
            }
            publishReadinessDecision();
            for (InputState state : settled) {
                InputOutcome outcome = state.claimedOutcome;
                if (outcome != null) {
                    publishSettlement(state, outcome);
                }
            }
            if (end != null) {
                observation.publishEnd(end);
            }
        }

        void publishIndependentNotifications() {
            publishReadinessDecision();
        }

        void publishInputOutcomes() {
            // InputHandle exposes asynchronous result views; publish every claimed result before
            // parent close invokes any session's inline observation completion callbacks.
            for (InputState state : settled) {
                InputOutcome outcome = state.claimedOutcome;
                if (outcome != null) {
                    state.handle.complete(outcome);
                }
            }
        }
    }

    private void retireUplinkLocked(InputState state) {
        if (!state.queued && !state.handoff
                && state.transportInput.currentDispatchDecision() != DispatchDecision.PENDING) {
            uplink.remove(state);
        }
    }

    private boolean uplinkDrainedLocked() {
        uplink.removeIf(state -> !state.queued && !state.handoff
                && state.transportInput.currentDispatchDecision() != DispatchDecision.PENDING);
        return uplink.isEmpty();
    }

    private void tryHalfClose() {
        @Nullable ClientCallContext capturedContext;
        synchronized (lock) {
            if (!inputClosed || readinessDecision != ReadinessDecision.READY || !readinessPublicationStarted
                    || halfCloseReservation == null || halfCloseStarted || !uplinkDrainedLocked() || closed || bindingClosed
                    || openingPublicationPending) {
                return;
            }
            halfCloseStarted = true;
            capturedContext = halfCloseContext;
        }
        try {
            transport.halfCloseInput(capturedContext, halfCloseView).whenComplete((ignored, failure) -> {
                synchronized (lock) {
                    claimHalfCloseLocked(failure == null ? null : unwrap(failure));
                }
            });
        } catch (RuntimeException failure) {
            synchronized (lock) {
                claimHalfCloseLocked(failure);
            }
        }
    }

    private void claimHalfCloseLocked(@Nullable Throwable failure) {
        if (halfCloseClaimed || halfCloseReservation == null) {
            return;
        }
        halfCloseClaimed = true;
        halfCloseReservation.commit(() -> {
            if (failure == null) {
                halfClose.complete(null);
            } else {
                halfClose.completeExceptionally(failure);
            }
        });
    }

    private InputHandle registerOpeningInput(SendInputParams params, TransportInput transportInput,
            OpeningInputReservation reservation) {
        String id = transportInput.localId();
        InputHandle handle = new InputHandle(id, () -> cancelById(id));
        String reference = messageId(params);
        InputState state;
        boolean closedBeforeRegistration;
        synchronized (lock) {
            openingInput = handle;
            closedBeforeRegistration = closed;
            if (closedBeforeRegistration) {
                reservation.release();
                state = new InputState(handle, params, reference, 0, null, options.inputTimeout(), transportInput);
                state.taskId = expectedTaskId;
                Throwable cause = readinessFailure != null ? readinessFailure
                        : new A2AClientException("Live session closed before its opening input was registered");
                TransportInput.TerminalSnapshot snapshot = transportInput.seal(DispatchDecision.SESSION_CLOSED, cause);
                InputOutcome recorded = classifyRecordedLocked(state, snapshot);
                if (recorded == null) {
                    InputOutcome unresolved = unresolvedOutcome(state,
                            snapshot.dispatchDecision() == DispatchDecision.PERMITTED, cause);
                    claimSettlementLocked(state, unresolved);
                }
            } else {
                long bytes = reservation.transfer();
                state = new InputState(handle, params, reference, bytes, null, options.inputTimeout(),
                        transportInput);
                if (active.size() >= options.maxPendingInputs() || bytes > options.maxPendingBytes() - pendingBytes
                        || (reference != null && retainedReferences.size() >= options.maxTrackedReferences())) {
                    throw new IllegalArgumentException("Live opener exceeds configured session limits");
                }
                active.put(id, state);
                pendingBytes += bytes;
                state.pendingBytesReserved = true;
                uplink.add(state);
                openingInputState = state;
                if (reference != null) {
                    retainReferenceLocked(reference);
                    activeReferences.put(reference, state);
                }
                state.taskId = expectedTaskId;
                state.deadline = timer.schedule(() -> expire(state),
                        Math.max(1, options.inputTimeout().toMillis()), TimeUnit.MILLISECONDS);
            }
        }
        if (closedBeforeRegistration) {
            beforeOpeningOutcomePublication.run();
            transportInput.cancel();
            InputOutcome outcome = state.claimedOutcome;
            if (outcome != null) {
                publishSettlement(state, outcome);
            }
            return handle;
        }
        observeResult(state);
        observeDispatch(state);
        return handle;
    }

    private static InputOutcome outcome(InputOutcome.Kind kind, InputOutcome.Evidence evidence,
            @Nullable String taskId, @Nullable String reference, @Nullable Throwable cause) {
        return new InputOutcome(kind, evidence, taskId, reference, cause);
    }

    private static @Nullable String messageId(SendInputParams params) {
        Message message = params.message();
        return message == null ? null : message.messageId();
    }

    static OpeningInputReservation reserveOpeningInput(LiveOpenParams params, LiveSessionOptions options)
            throws A2AClientException {
        SendInputParams input = params.input();
        if (input == null) {
            return new OpeningInputReservation(0);
        }
        long bytes = sizeOf(input, options.maxInputBytes());
        if (bytes > options.maxInputBytes() || bytes > options.maxPendingBytes()) {
            throw new A2AClientException("Live opener exceeds configured session input limits");
        }
        return new OpeningInputReservation(bytes);
    }

    static long sizeOf(SendInputParams params, long maximumBytes) {
        if (params == null) {
            return maximumBytes == Long.MAX_VALUE ? Long.MAX_VALUE : maximumBytes + 1;
        }
        BoundedByteCounter counter = new BoundedByteCounter(maximumBytes);
        try {
            JsonUtil.OBJECT_MAPPER.toJson(params, counter);
        } catch (RuntimeException serializationFailure) {
            return maximumBytes == Long.MAX_VALUE ? Long.MAX_VALUE : maximumBytes + 1;
        }
        return Math.max(1, counter.size());
    }

    private static LiveSessionOptions optionsWithTimeouts(Duration inputTimeout, Duration openingTimeout) {
        return LiveSessionOptions.builder().inputTimeout(inputTimeout).openingTimeout(openingTimeout).build();
    }

    private void releasePendingBytesLocked(InputState state) {
        if (state.pendingBytesReserved) {
            state.pendingBytesReserved = false;
            pendingBytes -= state.bytes;
        }
    }

    static final class OpeningInputReservation {
        private final long bytes;
        private boolean transferred;
        private boolean released;

        private OpeningInputReservation(long bytes) {
            this.bytes = bytes;
        }

        synchronized long transfer() {
            if (transferred || released) {
                throw new IllegalStateException("Opening input reservation is no longer available");
            }
            transferred = true;
            return bytes;
        }

        synchronized void release() {
            if (!transferred && !released) {
                released = true;
            }
        }
    }

    /** Counts the JSON projection without retaining a second serialized copy of a pending input. */
    private static final class BoundedByteCounter extends Writer {
        private final long limit;
        private long bytes;
        private boolean pendingHighSurrogate;

        private BoundedByteCounter(long limit) {
            this.limit = limit;
        }

        @Override
        public void write(char[] buffer, int offset, int length) {
            for (int index = offset; index < offset + length; index++) {
                addCharacter(buffer[index]);
            }
        }

        @Override
        public void write(String value, int offset, int length) {
            for (int index = offset; index < offset + length; index++) {
                addCharacter(value.charAt(index));
            }
        }

        @Override
        public void write(int value) {
            addCharacter((char) value);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }

        private long size() {
            if (!pendingHighSurrogate) {
                return bytes;
            }
            long completedCharacterBytes = bytes > Long.MAX_VALUE - 3 ? Long.MAX_VALUE : bytes + 3;
            return Math.min(limit + 1, completedCharacterBytes);
        }

        private void addCharacter(char value) {
            if (bytes > limit) {
                return;
            }
            if (pendingHighSurrogate) {
                pendingHighSurrogate = false;
                if (Character.isLowSurrogate(value)) {
                    add(4);
                    return;
                }
                add(3);
            }
            if (value <= 0x7f) {
                add(1);
            } else if (value <= 0x7ff) {
                add(2);
            } else if (Character.isHighSurrogate(value)) {
                pendingHighSurrogate = true;
            } else {
                add(3);
            }
        }

        private void add(int amount) {
            bytes = bytes > limit - amount ? limit + 1 : bytes + amount;
        }
    }

    private static boolean matchesBoundTask(SendInputParams params, String taskId) {
        if (params.message() != null && nonBlank(params.message().taskId())
                && !taskId.equals(params.message().taskId())) {
            return false;
        }
        for (TaskArtifactUpdateEvent update : params.artifactUpdates()) {
            if (nonBlank(update.taskId()) && !taskId.equals(update.taskId())) {
                return false;
            }
        }
        return true;
    }

    private static @Nullable String taskIdOf(@Nullable StreamingEventKind event) {
        if (event instanceof Task task) {
            return task.id();
        } else if (event instanceof TaskMessageUpdateEvent message) {
            return message.taskId();
        } else if (event instanceof TaskStatusUpdateEvent status) {
            return status.taskId();
        } else if (event instanceof TaskArtifactUpdateEvent artifact) {
            return artifact.taskId();
        }
        return null;
    }

    private static @Nullable String contextIdOf(@Nullable StreamingEventKind event) {
        if (event instanceof Task task) {
            return task.contextId();
        } else if (event instanceof TaskMessageUpdateEvent message) {
            return message.contextId();
        } else if (event instanceof TaskStatusUpdateEvent status) {
            return status.contextId();
        } else if (event instanceof TaskArtifactUpdateEvent artifact) {
            return artifact.contextId();
        }
        return null;
    }

    private static boolean nonBlank(@Nullable String value) {
        return value != null && !value.isBlank();
    }

    private static String candidateKey(String taskId, String reference) {
        return taskId + '\u0000' + reference;
    }

    private static Throwable unwrap(Throwable failure) {
        return failure instanceof java.util.concurrent.CompletionException && failure.getCause() != null
                ? failure.getCause() : failure;
    }

    private final class InputState {
        private final InputHandle handle;
        private final SendInputParams params;
        private final @Nullable String reference;
        private final long bytes;
        private final @Nullable ClientCallContext context;
        private final long deadlineNanos;
        private final TransportInput transportInput;
        private @Nullable ScheduledFuture<?> deadline;
        private @Nullable String taskId;
        private @Nullable InputOutcome claimedOutcome;
        private boolean queued;
        private boolean handoff;
        private boolean individuallyCancelled;
        private final boolean opening;
        private boolean pendingBytesReserved;
        private long dispatchSequence = -1;
        private boolean finished;

        private InputState(InputHandle handle, SendInputParams params, @Nullable String reference, long bytes,
                @Nullable ClientCallContext context, Duration timeout, @Nullable TransportInput opener) {
            this.handle = handle;
            this.params = params;
            this.reference = reference;
            this.bytes = bytes;
            this.context = context;
            this.deadlineNanos = System.nanoTime() + timeout.toNanos();
            this.opening = opener != null;
            this.transportInput = opener != null ? opener
                    : TransportInput.prepare(handle.localId(), recorder -> acquireDispatchPermit(this, recorder));
            this.transportInput.setAuthoritativeOutcome(handle.result()
                    .thenApply(outcome -> outcome.kind() == InputOutcome.Kind.COMMITTED));
        }
    }

    private record Candidate(long sequence, long generation) { }

    private enum ReadinessDecision {
        PENDING,
        READY,
        FAILED
    }

    private final class OpeningSettlement {
        private final InputState state;
        private final InputOutcome outcome;

        private OpeningSettlement(InputState state, InputOutcome outcome) {
            this.state = state;
            this.outcome = outcome;
        }
    }
}
