package org.a2aproject.sdk.tests.multiversion.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import io.grpc.Server;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.InputOutcome;
import org.a2aproject.sdk.client.LiveSession;
import org.a2aproject.sdk.client.LiveSessionOptions;
import org.a2aproject.sdk.client.ObservationUpdate;
import org.a2aproject.sdk.client.TaskObservation;
import org.a2aproject.sdk.client.ViewSync;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.transport.grpc.GrpcManagedChannelOptions;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransport;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransportConfigBuilder;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.StreamRequest;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.grpc.utils.ProtoUtils.FromProto;
import org.a2aproject.sdk.grpc.utils.ProtoUtils.ToProto;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Exercises T05 through the public client and a socket peer, with a gated adapter write. */
@Timeout(30)
class Phase5GrpcPublicEvidenceTest {
    private static final String TASK = "evidence-task";
    private static final String CONTEXT = "evidence-context";

    @Test
    void liveTaintWinsWhileDispatchIsParked() throws Exception {
        try (Peer peer = new Peer(); Client client = peer.client()) {
            LiveSession session = client.openLive(LiveOpenParams.subscribe(new ObserveTaskParams(TASK, null, null)), null);
            try {
                session.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(await(() -> session.observation().currentView().sync() == ViewSync.SYNCHRONIZED));
                Gate gate = Gate.park(client);
                var input = session.sendInput(input("live-taint", 1L), null);
                assertTrue(await(() -> gate.queued() == 1));
                peer.live.get().onNext(status(0));
                assertTrue(await(() -> session.observation().currentView().sync() == ViewSync.INCOMPLETE));
                gate.release();
                InputOutcome outcome = input.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.NOT_SENT, outcome.kind());
                assertEquals(InputOutcome.Evidence.PRE_DISPATCH, outcome.evidence());
                session.halfCloseInput().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(peer.eof.await(5, TimeUnit.SECONDS));
                assertEquals(0, peer.inputs.get());
            } finally {
                session.close();
            }
        }
    }

    @Test
    void ordinaryTaintSurvivesReconnectAndDeniesParkedGuard() throws Exception {
        try (Peer peer = new Peer(); Client client = peer.client()) {
            LiveSession session = client.openLive(LiveOpenParams.subscribe(new ObserveTaskParams(TASK, null, null)), null);
            try {
                session.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(await(() -> session.observation().currentView().sync() == ViewSync.SYNCHRONIZED));
                Gate gate = Gate.park(client);
                var input = session.sendInput(input("ordinary-taint", 1L), null);
                assertTrue(await(() -> gate.queued() == 1));
                TaskObservation ordinary = client.observeTask(new ObserveTaskParams(TASK, null, null), null);
                try {
                    ordinary.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                    assertTrue(await(() -> peer.ordinary.get() != null));
                    peer.ordinary.get().onNext(status(0));
                    assertTrue(await(() -> ordinary.currentView().sync() == ViewSync.INCOMPLETE));
                    gate.release();
                    InputOutcome outcome = input.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                    assertEquals(InputOutcome.Kind.NOT_SENT, outcome.kind());
                    assertEquals(InputOutcome.Evidence.PRE_DISPATCH, outcome.evidence());
                    session.halfCloseInput().toCompletableFuture().get(5, TimeUnit.SECONDS);
                    assertTrue(peer.eof.await(5, TimeUnit.SECONDS));
                    assertEquals(0, peer.inputs.get());
                } finally {
                    ordinary.close();
                }
            } finally {
                session.close();
            }
            LiveSession reconnected = client.openLive(LiveOpenParams.subscribe(new ObserveTaskParams(TASK, null, null)), null);
            try {
                reconnected.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.NOT_SENT, reconnected.sendInput(input("reconnect-guard", 1L), null)
                        .result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
                assertEquals(0, peer.inputs.get());
            } finally { reconnected.close(); }
        }
    }

    @Test
    void permitWinnerCommitsAndKnownReplayIdsCannotBeReused() throws Exception {
        try (Peer peer = new Peer(); Client client = peer.client()) {
            LiveSession session = client.openLive(LiveOpenParams.subscribe(new ObserveTaskParams(TASK, 1L, null)), null);
            try {
                session.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(await(() -> session.observation().currentView().sync() == ViewSync.SYNCHRONIZED));
                peer.live.get().onNext(update("prior", 2));
                assertTrue(await(() -> Long.valueOf(2).equals(session.observation().currentView().throughGeneration())));
                assertEquals(InputOutcome.Kind.NOT_SENT, session.sendInput(input("prior", null), null)
                        .result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
                assertEquals(InputOutcome.Kind.NOT_SENT, session.sendInput(input("prior", null), null)
                        .result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
                Gate gate = Gate.park(client);
                var fresh = session.sendInput(input("fresh", 2L), null);
                assertTrue(await(() -> gate.queued() == 1));
                gate.release();
                InputOutcome outcome = fresh.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.COMMITTED, outcome.kind());
                assertEquals(InputOutcome.Evidence.EXACT_MESSAGE_UPDATE, outcome.evidence());
                assertEquals(1, peer.inputs.get());
                peer.live.get().onNext(status(0));
                assertTrue(await(() -> session.observation().currentView().sync() == ViewSync.INCOMPLETE));
                assertEquals(InputOutcome.Kind.COMMITTED, fresh.result().toCompletableFuture().get().kind());
            } finally { session.close(); }
        }
    }

    @Test
    void truncatedOpeningHistoryAndUnrelatedSnapshotLeaveOpenerIndeterminate() throws Exception {
        try (Peer peer = new Peer(); Client client = peer.client()) {
            Message message = Message.builder().messageId("truncated-opener")
                    .role(Message.Role.ROLE_USER).parts(new TextPart("opener")).build();
            LiveSession session = client.openLive(LiveOpenParams.sendInput(SendInputParams.builder().message(message)
                    .configuration(MessageSendConfiguration.builder().historyLength(0).build()).build()), null,
                    LiveSessionOptions.builder().inputTimeout(Duration.ofSeconds(2)).build());
            try {
                session.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(await(() -> session.observation().currentView().task() != null));
                assertTrue(peer.openingRequest.get().getSendMessage().getConfiguration().hasHistoryLength());
                assertEquals(0, peer.openingRequest.get().getSendMessage().getConfiguration().getHistoryLength());
                assertFalse(session.openingInput().result().toCompletableFuture().isDone());
                peer.live.get().onNext(StreamResponse.newBuilder().setTask(Peer.task().getTask().toBuilder()
                        .setGeneration(2).addHistory(ToProto.message(input("unrelated", null).message()))).build());
                assertTrue(await(() -> Long.valueOf(2).equals(session.observation().currentView().throughGeneration())));
                InputOutcome outcome = session.openingInput().result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.INDETERMINATE, outcome.kind());
                assertEquals(1, peer.openers.get());
                assertEquals(0, peer.inputs.get());
            } finally { session.close(); }
        }
    }

    @Test
    void actualInputTimersRemoveRepeatedQueuedWritesBeforeEof() throws Exception {
        try (Peer peer = new Peer(); Client client = peer.client()) {
            LiveSession session = client.openLive(LiveOpenParams.subscribe(new ObserveTaskParams(TASK, null, null)), null,
                    LiveSessionOptions.builder().maxPendingInputs(1).inputTimeout(Duration.ofMillis(120)).build());
            try {
                session.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(await(() -> session.observation().currentView().sync() == ViewSync.SYNCHRONIZED));
                Gate gate = Gate.park(client);
                for (int i = 0; i < 15; i++) {
                    var pending = session.sendInput(input("expires-" + i, null), null);
                    assertTrue(await(() -> gate.queued() == 1));
                    InputOutcome outcome = pending.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                    assertEquals(InputOutcome.Kind.NOT_SENT, outcome.kind());
                    assertTrue(outcome.cause() instanceof java.util.concurrent.TimeoutException);
                    assertTrue(await(() -> gate.queued() == 0));
                }
                assertEquals(0, peer.inputs.get());
                var valid = session.sendInput(input("timer-winner", null), null);
                assertTrue(await(() -> gate.queued() == 1));
                gate.release();
                assertEquals(InputOutcome.Kind.COMMITTED, valid.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
                session.halfCloseInput().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(peer.eof.await(5, TimeUnit.SECONDS));
                assertEquals(1, peer.inputs.get());
            } finally { session.close(); }
        }
    }

    @Test
    void artifactBatchEvidenceRemainsIndeterminateAndDeadlineReturnsSinglePermit() throws Exception {
        try (Peer peer = new Peer(); Client client = peer.client()) {
            LiveSession session = client.openLive(LiveOpenParams.subscribe(new ObserveTaskParams(TASK, null, null)), null,
                    LiveSessionOptions.builder().maxPendingInputs(1).inputTimeout(Duration.ofMillis(350)).build());
            try {
                session.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(await(() -> session.observation().currentView().sync() == ViewSync.SYNCHRONIZED));

                SendInputParams mixed = SendInputParams.builder().message(message("mixed-uncertain"))
                        .artifactUpdates(List.of(artifact("socket-chain", "first", false, false, 700))).build();
                InputOutcome mixedOutcome = session.sendInput(mixed, null).result().toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.INDETERMINATE, mixedOutcome.kind(),
                        "the message event cannot establish whole-batch commitment");
                assertEquals(1, peer.inputs.get());
                assertEquals(List.of("mixed-uncertain"), peer.messageIds);

                SendInputParams chunks = SendInputParams.builder().artifactUpdates(List.of(
                        artifact("socket-chain", "chunk-one", true, false, 800),
                        artifact("socket-chain", "chunk-two", true, true, 801))).build();
                InputOutcome chunksOutcome = session.sendInput(chunks, null).result().toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.INDETERMINATE, chunksOutcome.kind());
                assertEquals(2, peer.inputs.get());
                assertEquals(List.of("mixed-uncertain"), peer.messageIds);

                InputOutcome fresh = session.sendInput(input("fresh-after-artifacts", null), null)
                        .result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.COMMITTED, fresh.kind(), "cause=" + fresh.cause()
                        + ", sync=" + session.observation().currentView().sync()
                        + ", generation=" + session.observation().currentView().throughGeneration()
                        + ", message IDs=" + peer.messageIds + ", response generation=" + peer.generation.get());
                assertEquals(InputOutcome.Evidence.EXACT_MESSAGE_UPDATE, fresh.evidence());
                assertEquals(3, peer.inputs.get());
                assertEquals(List.of("mixed-uncertain", "fresh-after-artifacts"), peer.messageIds);
                assertEquals(1, peer.messageIds.stream().filter("mixed-uncertain"::equals).count());
                assertEquals(3, peer.artifactIds.size());
            } finally {
                session.close();
            }
        }
    }

    @Test
    void delayedArtifactErrorCannotRejectCollidingMessageAfterArtifactHandleExpires() throws Exception {
        try (Peer peer = new Peer(); Client client = peer.client()) {
            peer.delayedArtifactCollisionId.set("shared");
            LiveSession session = client.openLive(LiveOpenParams.subscribe(new ObserveTaskParams(TASK, null, null)), null,
                    LiveSessionOptions.builder().maxPendingInputs(1).inputTimeout(Duration.ofSeconds(1)).build());
            List<ObservationUpdate> updates = new CopyOnWriteArrayList<>();
            session.observation().updates().subscribe(new Flow.Subscriber<>() {
                @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                @Override public void onNext(ObservationUpdate update) { updates.add(update); }
                @Override public void onError(Throwable failure) { }
                @Override public void onComplete() { }
            });
            try {
                session.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(await(() -> session.observation().currentView().sync() == ViewSync.SYNCHRONIZED));

                SendInputParams artifactInput = SendInputParams.builder()
                        .artifactUpdates(List.of(artifact("shared", "late artifact", false, true, 9001))).build();
                InputOutcome artifactOutcome = session.sendInput(artifactInput, null).result().toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.INDETERMINATE, artifactOutcome.kind());
                assertTrue(peer.sharedArtifactReceived.await(5, TimeUnit.SECONDS));

                var messageHandle = session.sendInput(input("shared", null), null);
                assertTrue(peer.sharedMessageReceived.await(5, TimeUnit.SECONDS));
                assertFalse(messageHandle.result().toCompletableFuture().isDone());

                peer.sendDelayedArtifactError();
                peer.sendErrorBarrier();
                assertTrue(await(() -> updates.stream().anyMatch(update ->
                        update.event() instanceof TaskArtifactUpdateEvent event
                                && "error-publication-barrier".equals(event.artifact().artifactId()))),
                        "the barrier is observed only after the preceding StreamError was processed");
                assertFalse(messageHandle.result().toCompletableFuture().isDone(),
                        "the delayed artifact error remains observable but cannot reject the message");

                peer.sendSharedMessageUpdate();
                InputOutcome messageOutcome = messageHandle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.COMMITTED, messageOutcome.kind());
                assertEquals(InputOutcome.Evidence.EXACT_MESSAGE_UPDATE, messageOutcome.evidence());
                assertEquals(2, peer.inputs.get());
                assertEquals(List.of("shared"), peer.artifactIds);
                assertEquals(List.of("shared"), peer.messageIds);
            } finally { session.close(); }
        }
    }

    @Test
    void delayedWhitespaceArtifactErrorLeavesMessageIndeterminateAndExchangeUsable() throws Exception {
        try (Peer peer = new Peer(); Client client = peer.client()) {
            peer.delayedArtifactCollisionId.set(" ");
            LiveSession session = client.openLive(LiveOpenParams.subscribe(new ObserveTaskParams(TASK, null, null)), null,
                    LiveSessionOptions.builder().maxPendingInputs(1).inputTimeout(Duration.ofSeconds(1)).build());
            List<ObservationUpdate> updates = new CopyOnWriteArrayList<>();
            session.observation().updates().subscribe(new Flow.Subscriber<>() {
                @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                @Override public void onNext(ObservationUpdate update) { updates.add(update); }
                @Override public void onError(Throwable failure) { }
                @Override public void onComplete() { }
            });
            try {
                session.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(await(() -> session.observation().currentView().sync() == ViewSync.SYNCHRONIZED));
                List<TransportFrame> streamErrors = captureTransportErrors(session);

                SendInputParams artifactInput = SendInputParams.builder()
                        .artifactUpdates(List.of(artifact(" ", "late whitespace artifact", false, true, 9001))).build();
                InputOutcome artifactOutcome = session.sendInput(artifactInput, null).result().toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.INDETERMINATE, artifactOutcome.kind());
                assertTrue(peer.sharedArtifactReceived.await(5, TimeUnit.SECONDS));

                var messageHandle = session.sendInput(input(" ", null), null);
                assertTrue(peer.sharedMessageReceived.await(5, TimeUnit.SECONDS));
                assertFalse(messageHandle.result().toCompletableFuture().isDone());

                peer.sendDelayedArtifactError();
                peer.sendErrorBarrier();
                assertTrue(await(() -> updates.stream().anyMatch(update ->
                        update.event() instanceof TaskArtifactUpdateEvent event
                                && "error-publication-barrier".equals(event.artifact().artifactId()))),
                        "the barrier is observed after the preceding StreamError was processed");
                assertTrue(streamErrors.stream().anyMatch(frame -> frame.streamError() != null
                        && " ".equals(frame.streamError().referenceId())
                        && frame.streamErrorReferenceAmbiguous()),
                        "the delayed whitespace-ID StreamError remains observable as ambiguous");
                assertFalse(messageHandle.result().toCompletableFuture().isDone(),
                        "the delayed whitespace-ID error remains observable without rejecting the message");

                InputOutcome messageOutcome = messageHandle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.INDETERMINATE, messageOutcome.kind());
                assertTrue(messageOutcome.cause() instanceof java.util.concurrent.TimeoutException);
                InputOutcome fresh = session.sendInput(input("fresh-after-whitespace", null), null).result()
                        .toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(InputOutcome.Kind.COMMITTED, fresh.kind());
                assertEquals(InputOutcome.Evidence.EXACT_MESSAGE_UPDATE, fresh.evidence());
                assertEquals(3, peer.inputs.get());
                assertEquals(List.of(" "), peer.artifactIds);
                assertEquals(List.of(" ", "fresh-after-whitespace"), peer.messageIds);
            } finally { session.close(); }
        }
    }

    @Test
    void unopenedPeerFailsPublicReadinessOnOpeningTimeout() throws Exception {
        try (Peer peer = new Peer(); Client client = peer.client()) {
            peer.silent.set(true);
            LiveSession session = client.openLive(LiveOpenParams.subscribe(new ObserveTaskParams(TASK, null, null)), null,
                    LiveSessionOptions.builder().openingTimeout(Duration.ofMillis(250)).build());
            try {
                assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> session.ready().toCompletableFuture().get(5, TimeUnit.SECONDS));
                assertEquals(0, peer.inputs.get());
            } finally { session.close(); }
        }
    }

    private static SendInputParams input(String id, Long generation) {
        return SendInputParams.builder().message(message(id))
                .configuration(generation == null ? null : MessageSendConfiguration.builder().ifGenerationMatch(generation).build())
                .build();
    }

    private static Message message(String id) {
        return Message.builder().messageId(id).taskId(TASK).contextId(CONTEXT)
                .role(Message.Role.ROLE_USER).parts(new TextPart(id)).build();
    }

    private static TaskArtifactUpdateEvent artifact(String id, String text, boolean append,
            boolean lastChunk, long generation) {
        return TaskArtifactUpdateEvent.builder().taskId(TASK).contextId(CONTEXT)
                .artifact(Artifact.builder().artifactId(id).parts(List.of(new TextPart(text)))
                        .role(Message.Role.ROLE_USER).build())
                .append(append).lastChunk(lastChunk).generation(generation).build();
    }

    private static StreamResponse status(long generation) {
        return ToProto.streamResponse(new TaskStatusUpdateEvent(TASK,
                new TaskStatus(TaskState.TASK_STATE_WORKING), CONTEXT, null, generation));
    }

    private static StreamResponse update(String id, long generation) {
        return ToProto.streamResponse(new TaskMessageUpdateEvent(TASK, CONTEXT, input(id, null).message(), null, generation));
    }

        private static StreamResponse artifactUpdate(
                org.a2aproject.sdk.grpc.TaskArtifactUpdateEvent supplied, long generation) {
            TaskArtifactUpdateEvent event = TaskArtifactUpdateEvent.builder(
                    FromProto.taskArtifactUpdateEvent(supplied)).generation(generation).build();
        return ToProto.streamResponse(event);
    }

    private static boolean await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < end) {
            Thread.sleep(5);
        }
        return condition.getAsBoolean();
    }

    private static Object field(Object object, String name) throws Exception {
        Field f = object.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(object);
    }

    @SuppressWarnings("unchecked")
    private static List<TransportFrame> captureTransportErrors(LiveSession session) throws Exception {
        Object transport = field(session, "transport");
        Object observation = field(transport, "observation");
        Field subscriberField = observation.getClass().getDeclaredField("subscriber");
        subscriberField.setAccessible(true);
        Flow.Subscriber<? super TransportFrame> delegate =
                (Flow.Subscriber<? super TransportFrame>) subscriberField.get(observation);
        List<TransportFrame> errors = new CopyOnWriteArrayList<>();
        subscriberField.set(observation, new Flow.Subscriber<TransportFrame>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { delegate.onSubscribe(subscription); }
            @Override public void onNext(TransportFrame frame) {
                if (frame.streamError() != null) { errors.add(frame); }
                delegate.onNext(frame);
            }
            @Override public void onError(Throwable failure) { delegate.onError(failure); }
            @Override public void onComplete() { delegate.onComplete(); }
        });
        return errors;
    }

    private static final class Gate {
        private final Object session;
        private final AtomicReference<ClientCallStreamObserver<StreamRequest>> ref;
        private final ClientCallStreamObserver<StreamRequest> original;

        @SuppressWarnings("unchecked")
        private Gate(Client client) throws Exception {
            Object selected = field(client, "clientTransport");
            Object transport = field(selected, "delegate");
            Set<?> sessions = (Set<?>) field(transport, "activeLiveSessions");
            session = sessions.iterator().next();
            ref = (AtomicReference<ClientCallStreamObserver<StreamRequest>>) field(session, "requestStream");
            original = ref.get();
            ref.set(new ClientCallStreamObserver<>() {
                @Override public boolean isReady() { return false; }
                @Override public void onNext(StreamRequest value) { original.onNext(value); }
                @Override public void onError(Throwable t) { original.onError(t); }
                @Override public void onCompleted() { original.onCompleted(); }
                @Override public void cancel(String message, Throwable cause) { original.cancel(message, cause); }
                @Override public void setOnReadyHandler(Runnable handler) { original.setOnReadyHandler(handler); }
                @Override public void disableAutoInboundFlowControl() { original.disableAutoInboundFlowControl(); }
                @Override public void request(int count) { original.request(count); }
                @Override public void setMessageCompression(boolean enabled) { original.setMessageCompression(enabled); }
            });
        }
        static Gate park(Client client) throws Exception { return new Gate(client); }
        int queued() {
            try { synchronized (field(session, "lock")) { return ((java.util.Collection<?>) field(session, "writes")).size(); } }
            catch (Exception failure) { throw new AssertionError(failure); }
        }
        void release() throws Exception {
            ref.set(original);
            Method drain = session.getClass().getDeclaredMethod("drainWrites");
            drain.setAccessible(true);
            drain.invoke(session);
        }
    }

    private static final class Peer implements AutoCloseable {
        private final AtomicReference<StreamObserver<StreamResponse>> live = new AtomicReference<>();
        private final AtomicReference<StreamObserver<StreamResponse>> ordinary = new AtomicReference<>();
        private final AtomicInteger inputs = new AtomicInteger();
        private final List<String> messageIds = new CopyOnWriteArrayList<>();
        private final List<String> artifactIds = new CopyOnWriteArrayList<>();
        private final AtomicLong generation = new AtomicLong(1);
        private final AtomicInteger openers = new AtomicInteger();
        private final AtomicReference<StreamRequest> openingRequest = new AtomicReference<>();
        private final AtomicBoolean silent = new AtomicBoolean();
        private final AtomicReference<String> delayedArtifactCollisionId = new AtomicReference<>();
        private final CountDownLatch sharedArtifactReceived = new CountDownLatch(1);
        private final CountDownLatch sharedMessageReceived = new CountDownLatch(1);
        private final CountDownLatch eof = new CountDownLatch(1);
        private final Server server;
        Peer() throws Exception {
            server = NettyServerBuilder.forPort(0).addService(new A2AServiceGrpc.A2AServiceImplBase() {
                @Override public void subscribeToTask(org.a2aproject.sdk.grpc.SubscribeToTaskRequest request,
                        StreamObserver<StreamResponse> response) {
                    ordinary.set(response);
                    response.onNext(task());
                }
                @Override public StreamObserver<StreamRequest> sendLiveMessage(StreamObserver<StreamResponse> response) {
                    live.set(response);
                    return new StreamObserver<>() {
                        private boolean first = true;
                        @Override public void onNext(StreamRequest request) {
                            if (first) {
                                first = false;
                                openers.incrementAndGet();
                                openingRequest.set(request);
                                if (!silent.get()) { response.onNext(task()); }
                            } else {
                                inputs.incrementAndGet();
                                var send = request.getSendMessage();
                                if (send.hasMessage()) {
                                    String id = send.getMessage().getMessageId();
                                    messageIds.add(id);
                                    if (id.equals(delayedArtifactCollisionId.get())) {
                                        sharedMessageReceived.countDown();
                                        return;
                                    }
                                    long nextGeneration = generation.incrementAndGet();
                                    if (id.equals("fresh")) {
                                        nextGeneration = generation.accumulateAndGet(3, Math::max);
                                    }
                                    response.onNext(update(id, nextGeneration));
                                }
                                for (var update : send.getArtifactUpdatesList()) {
                                    String id = update.getArtifact().getArtifactId();
                                    artifactIds.add(id);
                                    if (id.equals(delayedArtifactCollisionId.get())) {
                                        sharedArtifactReceived.countDown();
                                        continue;
                                    }
                                    response.onNext(artifactUpdate(update, generation.incrementAndGet()));
                                }
                            }
                        }
                        @Override public void onError(Throwable failure) { }
                        @Override public void onCompleted() { eof.countDown(); response.onCompleted(); }
                    };
                }
            }).build().start();
        }
        private static StreamResponse task() {
            return taskAtGeneration(1);
        }
        private static StreamResponse taskAtGeneration(long generation) {
            return StreamResponse.newBuilder().setTask(org.a2aproject.sdk.grpc.Task.newBuilder()
                    .setId(TASK).setContextId(CONTEXT).setGeneration(generation)
                    .setStatus(org.a2aproject.sdk.grpc.TaskStatus.newBuilder()
                            .setState(org.a2aproject.sdk.grpc.TaskState.TASK_STATE_WORKING))).build();
        }
        void sendDelayedArtifactError() {
            live.get().onNext(StreamResponse.newBuilder().setError(
                    org.a2aproject.sdk.grpc.StreamError.newBuilder().setTaskId(TASK)
                            .setCode("INVALID_ARGUMENT").setMessage("delayed artifact error")
                            .setReferenceId(delayedArtifactCollisionId.get())).build());
        }
        void sendErrorBarrier() {
            live.get().onNext(artifactUpdate(ToProto.taskArtifactUpdateEvent(artifact(
                    "error-publication-barrier", "barrier", false, true, 0)), generation.incrementAndGet()));
        }
        void sendSharedMessageUpdate() {
            live.get().onNext(update("shared", generation.incrementAndGet()));
        }
        Client client() {
            AgentInterface descriptor = new AgentInterface("GRPC", "localhost:" + server.getPort(), null, "1.1");
            AgentCard card = AgentCard.builder().name("socket").description("socket").version("test")
                    .supportedInterfaces(List.of(descriptor)).capabilities(
                            AgentCapabilities.builder().streaming(true).userArtifacts(true).build())
                    .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of()).build();
            return Client.builder(card).withTransport(GrpcTransport.class, new GrpcTransportConfigBuilder()
                    .managedChannel(GrpcManagedChannelOptions.builder().usePlaintext().build()).enableLiveFixture())
                    .clientConfig(new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true).build()).build();
        }
        @Override public void close() throws Exception { server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS); }
    }
}
