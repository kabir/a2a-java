package org.a2aproject.sdk.client;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportCall;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.TransportResult;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.StreamError;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.UpdateEvent;
import org.jspecify.annotations.Nullable;

/**
 * Internal {@link TaskObservation} over one ordinary 1.1 interaction: a decoded unary result, a decoded task read
 * (long-poll), a streaming input observation, a no-cursor subscription, or a cursor observation. Every frame or
 * result is reduced through {@link ClientTaskReducer} and the client's {@link GenerationReliability} before it is
 * exposed.
 * <p>
 * Upstream demand is one frame at a time and only while the local queue has room, so a slow subscriber is bounded
 * by the transport's own finite buffers. The terminal outcome is recorded exactly once across cancel, failure and
 * normal completion races. Cancelling detaches only the local read; it never requests task cancellation.
 */
final class OrdinaryInputObservation implements TaskObservation {

    private final ClientTaskReducer reducer;
    private final GenerationReliability reliability;
    private final Runnable detach;
    private final boolean readinessOwnedBySession;
    private final int maxQueuedUpdates;
    private final long maxQueuedBytes;
    private final Object lock = new Object();
    private final Queue<PendingUpdate> queue = new ArrayDeque<>();
    private final CompletableFuture<Void> ready;
    private final CompletableFuture<ObservationEnd> completion = new CompletableFuture<>();
    private final Flow.Publisher<ObservationUpdate> publisher = this::subscribeDownstream;

    private Flow.@Nullable Subscriber<? super ObservationUpdate> subscriber;
    private Flow.@Nullable Subscription upstream;
    private boolean subscribed;
    private boolean draining;
    private boolean terminalSignalled;
    private boolean wantMore;
    private long demand;
    private long queuedBytes;
    private @Nullable ObservationEnd end;
    private @Nullable Throwable terminalFailure;
    private @Nullable LiveLifecycle liveLifecycle;

    interface LiveLifecycle {
        void terminate(ObservationEnd.Kind kind, @Nullable Throwable cause);
        @Nullable ObservationUpdate frame(TransportFrame frame);
    }

    private OrdinaryInputObservation(ClientTaskReducer reducer, GenerationReliability reliability, Runnable detach) {
        this(reducer, reliability, detach, false, null, SpiCallOptions.DEFAULT_MAX_BUFFERED_FRAMES,
                Long.MAX_VALUE);
    }

    private OrdinaryInputObservation(ClientTaskReducer reducer, GenerationReliability reliability, Runnable detach,
            boolean readinessOwnedBySession, @Nullable CompletableFuture<Void> sharedReadiness) {
        this(reducer, reliability, detach, readinessOwnedBySession, sharedReadiness,
                SpiCallOptions.DEFAULT_MAX_BUFFERED_FRAMES, Long.MAX_VALUE);
    }

    private OrdinaryInputObservation(ClientTaskReducer reducer, GenerationReliability reliability, Runnable detach,
            boolean readinessOwnedBySession, @Nullable CompletableFuture<Void> sharedReadiness,
            int maxQueuedUpdates, long maxQueuedBytes) {
        this.reducer = reducer;
        this.reliability = reliability;
        this.detach = detach;
        this.readinessOwnedBySession = readinessOwnedBySession;
        this.maxQueuedUpdates = maxQueuedUpdates;
        this.maxQueuedBytes = maxQueuedBytes;
        this.ready = sharedReadiness == null ? new CompletableFuture<>() : sharedReadiness;
    }

    /** Observes a streaming transport observation, taking one frame at a time. */
    static OrdinaryInputObservation stream(TransportObservation source, ClientTaskReducer reducer,
            GenerationReliability reliability) {
        return stream(source, reducer, reliability, ignored -> { }, false);
    }

    /** Live request-local errors are handled by input correlation, separate from task reduction. */
    static OrdinaryInputObservation stream(TransportObservation source, ClientTaskReducer reducer,
            GenerationReliability reliability, Consumer<TransportFrame> frameConsumer, boolean keepStreamErrors) {
        return stream(source, reducer, reliability, frameConsumer, keepStreamErrors, source::cancel);
    }

    static OrdinaryInputObservation stream(TransportObservation source, ClientTaskReducer reducer,
            GenerationReliability reliability, Consumer<TransportFrame> frameConsumer, boolean keepStreamErrors,
            Runnable detach) {
        return stream(source, reducer, reliability, ignored -> { }, frameConsumer, keepStreamErrors, detach);
    }

    static OrdinaryInputObservation stream(TransportObservation source, ClientTaskReducer reducer,
            GenerationReliability reliability, Consumer<TransportFrame> beforeFrame,
            Consumer<TransportFrame> frameConsumer, boolean keepStreamErrors, Runnable detach) {
        return stream(source, reducer, reliability, beforeFrame, frameConsumer, keepStreamErrors, detach,
                source.ready());
    }

    static OrdinaryInputObservation stream(TransportObservation source, ClientTaskReducer reducer,
            GenerationReliability reliability, Consumer<TransportFrame> beforeFrame,
            Consumer<TransportFrame> frameConsumer, boolean keepStreamErrors, Runnable detach,
            CompletionStage<Void> publicReadiness) {
        OrdinaryInputObservation observation = new OrdinaryInputObservation(reducer, reliability, detach);
        publicReadiness.whenComplete((ignored, failure) -> {
            if (failure == null) {
                observation.ready.complete(null);
            } else {
                observation.ready.completeExceptionally(unwrap(failure));
            }
        });
        source.frames().subscribe(observation.new UpstreamSubscriber(source, beforeFrame, frameConsumer,
                keepStreamErrors));
        return observation;
    }

    static OrdinaryInputObservation live(ClientTaskReducer reducer, GenerationReliability reliability,
            CompletableFuture<Void> publicReadiness, LiveLifecycle lifecycle, int maxQueuedUpdates,
            long maxQueuedBytes) {
        OrdinaryInputObservation observation = new OrdinaryInputObservation(reducer, reliability, () -> { }, true,
                publicReadiness, maxQueuedUpdates, maxQueuedBytes);
        observation.liveLifecycle = lifecycle;
        return observation;
    }

    void startLive(TransportObservation source) {
        source.frames().subscribe(new UpstreamSubscriber(source, ignored -> { }, ignored -> { }, true));
    }

    static OrdinaryInputObservation stream(TransportObservation source, ClientTaskReducer reducer,
            GenerationReliability reliability, Consumer<TransportFrame> beforeFrame,
            Consumer<TransportFrame> frameConsumer, boolean keepStreamErrors, Runnable detach,
            CompletableFuture<Void> publicReadiness) {
        OrdinaryInputObservation observation = new OrdinaryInputObservation(reducer, reliability, detach, true,
                publicReadiness);
        source.frames().subscribe(observation.new UpstreamSubscriber(source, beforeFrame, frameConsumer,
                keepStreamErrors));
        return observation;
    }

    /** Observes one decoded unary result as a single update followed by completion. */
    static OrdinaryInputObservation unary(TransportCall<TransportResult<EventKind>> call,
            ClientTaskReducer reducer, GenerationReliability reliability) {
        return single(call, reducer, reliability, result -> {
            EventKind value = result.value();
            if (!(value instanceof StreamingEventKind event)) {
                throw new A2AClientException("Unsupported input response event: " + value.getClass().getName());
            }
            return new ObservationUpdate(event, reliability.reduceUnary(reducer, result));
        });
    }

    /**
     * Observes one decoded task read (a long-poll) as a single snapshot update followed by completion. The result
     * is reduced as an authoritative snapshot with the window limits that were requested; cancelling cancels the
     * owned call only.
     */
    static OrdinaryInputObservation read(TransportCall<TransportResult<Task>> call, String expectedTaskId,
            ClientTaskReducer reducer, GenerationReliability reliability, @Nullable Integer historyLimit,
            @Nullable Integer timelineLimit) {
        return single(call, reducer, reliability, result -> {
            Task task = result.value();
            if (!expectedTaskId.equals(task.id())) {
                throw new A2AClientException("Task read returned task " + task.id() + " instead of "
                        + expectedTaskId);
            }
            return new ObservationUpdate(task, reliability.reduceRead(reducer, result, historyLimit, timelineLimit));
        });
    }

    /** Reduces the one result of a unary call into the single update of this observation. */
    @FunctionalInterface
    private interface SingleResultReducer<T> {
        ObservationUpdate reduce(TransportResult<T> result) throws A2AClientException;
    }

    private static <T> OrdinaryInputObservation single(TransportCall<TransportResult<T>> call,
            ClientTaskReducer reducer, GenerationReliability reliability, SingleResultReducer<T> singleResult) {
        OrdinaryInputObservation observation = new OrdinaryInputObservation(reducer, reliability, call::cancel);
        call.result().whenComplete((result, failure) -> {
            if (failure != null) {
                Throwable cause = unwrap(failure);
                observation.terminate(cause instanceof CancellationException
                        ? ObservationEnd.Kind.CANCELLED : ObservationEnd.Kind.FAILED, cause);
                return;
            }
            try {
                ObservationUpdate update = singleResult.reduce(result);
                observation.ready.complete(null);
                observation.enqueueSingle(update);
                observation.terminate(ObservationEnd.Kind.COMPLETED, null);
            } catch (Throwable decodeFailure) {
                observation.terminate(ObservationEnd.Kind.FAILED, decodeFailure);
            }
        });
        return observation;
    }

    @Override
    public Flow.Publisher<ObservationUpdate> updates() {
        return publisher;
    }

    @Override
    public CompletionStage<Void> ready() {
        return ready.minimalCompletionStage();
    }

    @Override
    public CompletionStage<ObservationEnd> completion() {
        return completion.minimalCompletionStage();
    }

    @Override
    public TaskView currentView() {
        return reducer.view();
    }

    @Override
    public void cancel() {
        terminate(ObservationEnd.Kind.CANCELLED, null, detach);
    }

    @Override
    public void close() {
        cancel();
    }

    /** Maps a reduced update to the established callback event shapes; view-only updates map to nothing. */
    static @Nullable ClientEvent toClientEvent(ObservationUpdate update) {
        StreamingEventKind event = update.event();
        if (event == null) {
            return null;
        }
        return toClientEvent(event, update.view());
    }

    static ClientEvent toClientEvent(StreamingEventKind event, TaskView view) {
        if (event instanceof Message message) {
            return new MessageEvent(message);
        } else if (event instanceof Task task) {
            return new TaskEvent(task);
        }
        UpdateEvent update = (UpdateEvent) event;
        Task task = view.task();
        return new TaskUpdateEvent(task != null ? task : skeleton(event), update);
    }

    private static Task skeleton(StreamingEventKind event) {
        String taskId;
        String contextId;
        if (event instanceof TaskStatusUpdateEvent status) {
            taskId = status.taskId();
            contextId = status.contextId();
        } else if (event instanceof TaskArtifactUpdateEvent artifact) {
            taskId = artifact.taskId();
            contextId = artifact.contextId();
        } else {
            TaskMessageUpdateEvent message = (TaskMessageUpdateEvent) event;
            taskId = message.taskId();
            contextId = message.contextId();
        }
        return Task.builder().id(taskId).contextId(contextId)
                .status(new TaskStatus(TaskState.TASK_STATE_UNSPECIFIED)).build();
    }

    private boolean terminate(ObservationEnd.Kind kind, @Nullable Throwable cause) {
        return terminate(kind, cause, () -> { });
    }

    private boolean terminate(ObservationEnd.Kind kind, @Nullable Throwable cause, Runnable beforeCompletion) {
        if (liveLifecycle != null) {
            liveLifecycle.terminate(kind, cause);
            return true;
        }
        ObservationEnd terminal = claimEnd(kind, cause);
        if (terminal == null) {
            return false;
        }
        if (!readinessOwnedBySession && !ready.isDone()) {
            ready.completeExceptionally(cause != null ? cause
                    : new CancellationException("Observation ended before it was ready"));
        }
        try {
            beforeCompletion.run();
        } finally {
            publishEnd(terminal);
        }
        return true;
    }

    @Nullable ObservationEnd claimEnd(ObservationEnd.Kind kind, @Nullable Throwable cause) {
        ObservationEnd terminal;
        synchronized (lock) {
            if (end != null) {
                return null;
            }
            terminal = new ObservationEnd(kind, cause, reducer.view());
            end = terminal;
            terminalFailure = kind == ObservationEnd.Kind.FAILED || kind == ObservationEnd.Kind.DEADLINE ? cause : null;
            if (kind != ObservationEnd.Kind.COMPLETED) {
                queue.clear();
                queuedBytes = 0;
            }
        }
        return terminal;
    }

    void publishEnd(ObservationEnd terminal) {
        completion.complete(terminal);
        drain();
    }

    private void fail(Throwable failure) {
        if (terminate(ObservationEnd.Kind.FAILED, failure)) {
            detach.run();
        }
    }

    private void enqueue(ObservationUpdate update, long bytes) {
        boolean overflow;
        synchronized (lock) {
            if (end != null) {
                return;
            }
            overflow = queue.size() >= maxQueuedUpdates || bytes > maxQueuedBytes - queuedBytes;
            if (!overflow) {
                queue.add(new PendingUpdate(update, bytes));
                queuedBytes += bytes;
            }
        }
        if (overflow) {
            fail(new A2AClientException("Observation receive buffer limit exceeded"));
            return;
        }
        drain();
    }

    private record PendingUpdate(ObservationUpdate update, long bytes) { }

    /** A unary response is one already-decoded object, not a live receive-buffer entry. */
    private void enqueueSingle(ObservationUpdate update) {
        synchronized (lock) {
            if (end != null) {
                return;
            }
            queue.add(new PendingUpdate(update, 0));
        }
        drain();
    }

    private void requestMoreIfRoom() {
        Flow.Subscription source;
        synchronized (lock) {
            source = upstream;
            if (source == null || !wantMore || end != null || queue.size() >= maxQueuedUpdates
                    || queuedBytes >= maxQueuedBytes) {
                return;
            }
            wantMore = false;
        }
        source.request(1);
    }

    private void subscribeDownstream(Flow.Subscriber<? super ObservationUpdate> next) {
        boolean reject;
        synchronized (lock) {
            reject = subscribed;
            if (!reject) {
                subscribed = true;
                subscriber = next;
            }
        }
        if (reject) {
            next.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long n) {
                }

                @Override
                public void cancel() {
                }
            });
            next.onError(new IllegalStateException("TaskObservation supports one subscriber"));
            return;
        }
        next.onSubscribe(new DownstreamSubscription());
        drain();
    }

    private void drain() {
        synchronized (lock) {
            if (draining || subscriber == null) {
                return;
            }
            draining = true;
        }
        while (true) {
            Flow.Subscriber<? super ObservationUpdate> target;
            @Nullable ObservationUpdate update = null;
            boolean complete = false;
            @Nullable Throwable failure = null;
            synchronized (lock) {
                target = subscriber;
                if (target == null) {
                    draining = false;
                    return;
                }
                if (demand > 0 && !queue.isEmpty()) {
                    PendingUpdate pending = queue.remove();
                    update = pending.update();
                    queuedBytes -= pending.bytes();
                    demand--;
                } else if (queue.isEmpty() && end != null && !terminalSignalled) {
                    terminalSignalled = true;
                    failure = terminalFailure;
                    complete = failure == null;
                } else {
                    draining = false;
                    return;
                }
            }
            try {
                if (update != null) {
                    requestMoreIfRoom();
                    target.onNext(update);
                } else {
                    synchronized (lock) {
                        subscriber = null;
                        draining = false;
                    }
                    if (complete) {
                        target.onComplete();
                    } else {
                        target.onError(failure != null ? failure : new IllegalStateException("Observation failed"));
                    }
                    return;
                }
            } catch (RuntimeException subscriberFailure) {
                synchronized (lock) {
                    subscriber = null;
                    draining = false;
                }
                fail(subscriberFailure);
                return;
            }
        }
    }

    private static Throwable unwrap(Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }

    private final class DownstreamSubscription implements Flow.Subscription {
        private boolean cancelled;

        @Override
        public void request(long n) {
            if (n <= 0) {
                fail(new IllegalArgumentException("Flow demand must be positive"));
                return;
            }
            synchronized (lock) {
                if (cancelled) {
                    return;
                }
                demand = demand > Long.MAX_VALUE - n ? Long.MAX_VALUE : demand + n;
            }
            drain();
        }

        @Override
        public void cancel() {
            synchronized (lock) {
                if (cancelled) {
                    return;
                }
                cancelled = true;
                subscriber = null;
            }
            OrdinaryInputObservation.this.cancel();
        }
    }

    private final class UpstreamSubscriber implements Flow.Subscriber<TransportFrame> {
        private final TransportObservation source;
        private final Consumer<TransportFrame> beforeFrame;
        private final Consumer<TransportFrame> frameConsumer;
        private final boolean keepStreamErrors;

        private UpstreamSubscriber(TransportObservation source, Consumer<TransportFrame> beforeFrame,
                Consumer<TransportFrame> frameConsumer, boolean keepStreamErrors) {
            this.source = source;
            this.beforeFrame = beforeFrame;
            this.frameConsumer = frameConsumer;
            this.keepStreamErrors = keepStreamErrors;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            synchronized (lock) {
                upstream = subscription;
                wantMore = true;
            }
            requestMoreIfRoom();
        }

        @Override
        public void onNext(TransportFrame frame) {
            if (liveLifecycle != null) {
                try {
                    ObservationUpdate update = liveLifecycle.frame(frame);
                    if (update != null) {
                        enqueue(update, Math.max(1, frame.encodedSizeBytes()));
                    }
                } catch (Throwable failure) {
                    fail(failure);
                    return;
                }
                synchronized (lock) {
                    wantMore = true;
                }
                requestMoreIfRoom();
                return;
            }
            if (frame.streamError() != null) {
                StreamError rejection = frame.streamError();
                try {
                    beforeFrame.accept(frame);
                    frameConsumer.accept(frame);
                } catch (Throwable correlationFailure) {
                    fail(correlationFailure);
                    return;
                }
                if (keepStreamErrors) {
                    synchronized (lock) {
                        wantMore = true;
                    }
                    requestMoreIfRoom();
                } else {
                    fail(new A2AClientException("Input stream rejected (" + rejection.code() + "): "
                            + (rejection.message() == null ? "" : rejection.message())));
                }
                return;
            }
            try {
                beforeFrame.accept(frame);
                TaskView view = reliability.reduceFrame(reducer, frame);
                frameConsumer.accept(frame);
                enqueue(new ObservationUpdate(frame.event(), view), Math.max(1, frame.encodedSizeBytes()));
            } catch (Throwable reduceFailure) {
                fail(reduceFailure);
                return;
            }
            synchronized (lock) {
                wantMore = true;
            }
            requestMoreIfRoom();
        }

        @Override
        public void onError(Throwable failure) {
            finishFromSource(failure);
        }

        @Override
        public void onComplete() {
            finishFromSource(null);
        }

        private void finishFromSource(@Nullable Throwable signalled) {
            source.completion().whenComplete((sourceEnd, failure) -> {
                if (failure != null) {
                    terminate(ObservationEnd.Kind.FAILED, unwrap(failure));
                } else if (sourceEnd == null) {
                    terminate(ObservationEnd.Kind.FAILED, signalled != null ? signalled
                            : new A2AClientException("Input stream completed without a terminal result"));
                } else {
                    switch (sourceEnd.kind()) {
                        case COMPLETED -> terminate(ObservationEnd.Kind.COMPLETED, null);
                        case CANCELLED -> terminate(ObservationEnd.Kind.CANCELLED, null);
                        case DEADLINE -> terminate(ObservationEnd.Kind.DEADLINE, causeOf(sourceEnd.cause(), signalled,
                                "Observation deadline exceeded"));
                        case FAILED -> terminate(ObservationEnd.Kind.FAILED, causeOf(sourceEnd.cause(), signalled,
                                "Observation failed"));
                    }
                }
            });
        }

        private Throwable causeOf(@Nullable Throwable cause, @Nullable Throwable signalled, String fallback) {
            return cause != null ? cause : signalled != null ? signalled : new A2AClientException(fallback);
        }
    }
}
