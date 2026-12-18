package org.a2aproject.sdk.client.transport.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportInput;
import org.a2aproject.sdk.client.transport.spi.TransportInputResult;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallInterceptor;
import org.a2aproject.sdk.client.transport.spi.interceptors.PayloadAndHeaders;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallInterceptor;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.StreamRequest;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.grpc.utils.ProtoUtils.FromProto;
import org.a2aproject.sdk.grpc.utils.ProtoUtils.ToProto;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(value = 20, unit = TimeUnit.SECONDS)
class GrpcLiveTransportTest {
    private static final String TASK_ID = "p5-live-task";
    private static final String CONTEXT_ID = "p5-live-context";
    private static final Metadata.Key<String> VERSION = Metadata.Key.of("a2a-version", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> TRACE = Metadata.Key.of("x-live-trace", Metadata.ASCII_STRING_MARSHALLER);

    @Test
    void subscribeUsesOneCallAndCallLocalEarlyHeadersWhileCursorPeerStaysSilent() throws Exception {
        try (ScriptedPeer peer = new ScriptedPeer(true, false)) {
            AtomicInteger intercepts = new AtomicInteger();
            ClientCallInterceptor interceptor = new ClientCallInterceptor() {
                @Override
                public PayloadAndHeaders intercept(String method, Object payload, Map<String, String> headers,
                        AgentCard card, ClientCallContext context, String tenant) {
                    intercepts.incrementAndGet();
                    assertEquals("SendLiveMessage", method);
                    Map<String, String> updated = new java.util.HashMap<>(headers);
                    updated.put("x-live-trace", "trace-one");
                    return new PayloadAndHeaders(payload, updated);
                }
            };
            GrpcTransport transport = peer.transport(List.of(interceptor));
            TransportLiveSession session = transport.openLive(
                    LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, 17L, null)),
                    SpiCallOptions.defaults(), null);
            try {
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(peer.subscribeFrame.await(5, TimeUnit.SECONDS), "subscribe opener reaches the peer");
                assertEquals(1, peer.requestFrames.get(), "the subscribe opener is the only outbound frame");
                assertEquals(0, peer.messageFrames.get(), "silent cursor attach writes no queued input frame");
                assertEquals(1, peer.liveCalls.get(), "the selected channel owns exactly one duplex call");
                assertEquals(1, intercepts.get(), "the opener interceptor runs once for this call");
                assertEquals(List.of("1.1"), peer.versions);
                assertEquals(List.of("trace-one"), peer.traces);
            } finally {
                session.close();
                transport.close();
            }
        }
    }

    @Test
    void earlyHeadersThenUnboundSubscribeRejectionFailsObservation() throws Exception {
        try (ScriptedPeer peer = new ScriptedPeer(true, false, false, false, true, false, true)) {
            GrpcTransport transport = peer.transport(List.of());
            TransportLiveSession session = transport.openLive(
                    LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, 17L, null)),
                    SpiCallOptions.defaults(), null);
            try {
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(peer.subscribeFrame.await(5, TimeUnit.SECONDS), "Subscribe opener reaches the peer");
                assertEquals(1, peer.requestFrames.get());
                TransportEnd end = session.observation().completion().toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                assertEquals(TransportEnd.Kind.FAILED, end.kind());
                assertNotNull(end.cause());
                assertEquals(1, peer.responseFrames.get());
            } finally {
                session.close();
                transport.close();
            }
        }
    }

    @Test
    void metadataConflictIsNotSentAndFollowingInputUsesTheSameCallAndExactUpdate() throws Exception {
        try (ScriptedPeer peer = new ScriptedPeer(false, true)) {
            AtomicInteger intercepts = new AtomicInteger();
            ClientCallInterceptor interceptor = new ClientCallInterceptor() {
                @Override
                public PayloadAndHeaders intercept(String method, Object payload, Map<String, String> headers,
                        AgentCard card, ClientCallContext context, String tenant) {
                    intercepts.incrementAndGet();
                    Map<String, String> updated = new java.util.HashMap<>(headers);
                    updated.put("x-live-trace", "frozen");
                    return new PayloadAndHeaders(payload, updated);
                }
            };
            GrpcTransport transport = peer.transport(List.of(interceptor));
            TransportLiveSession session = transport.openLive(
                    LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                    SpiCallOptions.defaults(), null);
            CountDownLatch taskBaseline = new CountDownLatch(1);
            AtomicReference<Throwable> streamFailure = new AtomicReference<>();
            session.observation().subscribe(new FrameSubscriber(taskBaseline, streamFailure));
            try {
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(taskBaseline.await(5, TimeUnit.SECONDS), "cursorless attach supplies its Task baseline; peer responses="
                        + peer.responseFrames.get() + ", stream failure=" + streamFailure.get());
                assertFalse(session.observation().completion().toCompletableFuture().isDone(),
                        "live response should remain open; close cause=" + ((GrpcLiveSession) session).closeCauseForDiagnostics());
                TransportInput rejected = TransportInput.prepare("conflict", recorder ->
                        recorder.record(TransportInput.DispatchDecision.PERMITTED, null));
                session.submitPreparedInput(input("conflict", TASK_ID), SpiCallOptions.defaults(),
                        new ClientCallContext(Map.of(), Map.of("x-live-trace", "changed")),
                        Duration.ofSeconds(2), rejected);
                assertEquals(TransportInputResult.Kind.NOT_SENT,
                        rejected.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
                assertEquals(0, peer.messageFrames.get(), "conflict is rejected before an outbound message frame");

                TransportInput accepted = TransportInput.prepare("accepted", recorder ->
                        recorder.record(TransportInput.DispatchDecision.PERMITTED, null));
                session.submitPreparedInput(input("accepted", TASK_ID), SpiCallOptions.defaults(),
                        new ClientCallContext(Map.of(), Map.of("X-LIVE-TRACE", "frozen")),
                        Duration.ofSeconds(2), accepted);
                TransportInputResult result = accepted.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(TransportInputResult.Kind.COMMITTED, result.kind());
                assertEquals(TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE, result.evidence());
                assertEquals("accepted", result.protocolReference());
                assertEquals(2, peer.requestFrames.get());
                assertEquals(1, peer.messageFrames.get());
                assertEquals(1, peer.liveCalls.get());
                assertEquals(1, intercepts.get());
            } finally {
                session.close();
                transport.close();
            }
        }
    }

    @Test
    void exactSameCallRejectionLeavesTheDuplexCallUsableForAnotherMessage() throws Exception {
        try (ScriptedPeer peer = new ScriptedPeer(false, true)) {
            GrpcTransport transport = peer.transport(List.of());
            TransportLiveSession session = transport.openLive(
                    LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                    SpiCallOptions.defaults(), null);
            CountDownLatch taskBaseline = new CountDownLatch(1);
            AtomicReference<Throwable> streamFailure = new AtomicReference<>();
            session.observation().subscribe(new FrameSubscriber(taskBaseline, streamFailure));
            try {
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(taskBaseline.await(5, TimeUnit.SECONDS), "peer responses=" + peer.responseFrames.get()
                        + ", stream failure=" + streamFailure.get());
                assertFalse(session.observation().completion().toCompletableFuture().isDone(),
                        "live response should remain open; close cause=" + ((GrpcLiveSession) session).closeCauseForDiagnostics());
                TransportInput rejected = prepared("reject-me");
                session.submitPreparedInput(input("reject-me", TASK_ID), SpiCallOptions.defaults(), null,
                        Duration.ofSeconds(2), rejected);
                TransportInputResult rejectedResult = rejected.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(TransportInputResult.Kind.REJECTED, rejectedResult.kind(),
                        "peer message frames=" + peer.messageFrames.get() + ", result cause=" + rejectedResult.cause()
                                + ", call close=" + ((GrpcLiveSession) session).closeCauseForDiagnostics());

                TransportInput accepted = prepared("then-accept");
                session.submitPreparedInput(input("then-accept", TASK_ID), SpiCallOptions.defaults(), null,
                        Duration.ofSeconds(2), accepted);
                assertEquals(TransportInputResult.Kind.COMMITTED,
                        accepted.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
                assertEquals(3, peer.requestFrames.get());
                assertEquals(2, peer.messageFrames.get());
                assertEquals(1, peer.liveCalls.get());
            } finally {
                session.close();
                transport.close();
            }
        }
    }

    @Test
    void newMessageOpenerReceivesItsTaskHistoryOnTheSameDuplexCall() throws Exception {
        try (ScriptedPeer peer = new ScriptedPeer(false, false, true, false, false, false)) {
            GrpcTransport transport = peer.transport(List.of());
            SendInputParams opening = input("new-task-opener", null);
            TransportLiveSession session = transport.openLive(LiveOpenParams.sendInput(opening),
                    SpiCallOptions.defaults(), null);
            CountDownLatch taskSeen = new CountDownLatch(1);
            AtomicReference<Throwable> streamFailure = new AtomicReference<>();
            FrameSubscriber subscriber = new FrameSubscriber(taskSeen, streamFailure);
            session.observation().subscribe(subscriber);
            try {
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(taskSeen.await(5, TimeUnit.SECONDS), "opening Task baseline not observed: " + streamFailure.get());
                TransportFrame taskFrame = subscriber.observedTask.get();
                assertNotNull(taskFrame);
                Task task = assertInstanceOf(Task.class, taskFrame.event());
                assertEquals(TASK_ID, task.id());
                assertEquals(List.of("new-task-opener"), task.history().stream().map(Message::messageId).toList());
                assertEquals(1, peer.liveCalls.get());
                assertEquals(1, peer.requestFrames.get());
                assertEquals(1, peer.messageFrames.get());
            } finally {
                session.close();
                transport.close();
            }
        }
    }

    @Test
    void dispatchPermitDenialWritesNoFrameAndAFollowingPermitStillWorks() throws Exception {
        try (ScriptedPeer peer = new ScriptedPeer(false, true)) {
            GrpcTransport transport = peer.transport(List.of());
            TransportLiveSession session = transport.openLive(
                    LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                    SpiCallOptions.defaults(), null);
            CountDownLatch taskBaseline = new CountDownLatch(1);
            AtomicReference<Throwable> streamFailure = new AtomicReference<>();
            session.observation().subscribe(new FrameSubscriber(taskBaseline, streamFailure));
            try {
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(taskBaseline.await(5, TimeUnit.SECONDS));
                CountDownLatch permitEntered = new CountDownLatch(1);
                CountDownLatch releasePermit = new CountDownLatch(1);
                TransportInput denied = TransportInput.prepare("tainted-input", recorder -> {
                    permitEntered.countDown();
                    try {
                        if (!releasePermit.await(5, TimeUnit.SECONDS)) {
                            recorder.record(TransportInput.DispatchDecision.DEADLINE_EXPIRED,
                                    new java.util.concurrent.TimeoutException("permit test timed out"));
                            return;
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        recorder.record(TransportInput.DispatchDecision.CANCELLED, interrupted);
                        return;
                    }
                    recorder.record(TransportInput.DispatchDecision.GENERATION_TAINTED,
                            new IllegalStateException("taint won before dispatch"));
                });
                CompletableFuture<Void> submitting = CompletableFuture.runAsync(() -> session.submitPreparedInput(
                        input("tainted-input", TASK_ID), SpiCallOptions.defaults(), null, Duration.ofSeconds(2), denied));
                assertTrue(permitEntered.await(5, TimeUnit.SECONDS), "the pre-write permit was not requested");
                assertEquals(0, peer.messageFrames.get(), "no input frame may precede a dispatch permit");
                releasePermit.countDown();
                submitting.get(5, TimeUnit.SECONDS);
                assertEquals(TransportInputResult.Kind.NOT_SENT,
                        denied.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
                assertEquals(0, peer.messageFrames.get(), "a denied permit writes no frame");

                TransportInput accepted = prepared("after-taint");
                session.submitPreparedInput(input("after-taint", TASK_ID), SpiCallOptions.defaults(), null,
                        Duration.ofSeconds(2), accepted);
                assertEquals(TransportInputResult.Kind.COMMITTED,
                        accepted.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
                assertEquals(1, peer.messageFrames.get());
                assertEquals(1, peer.liveCalls.get());
            } finally {
                session.close();
                transport.close();
            }
        }
    }

    @Test
    void missingAndDelayedErrorReferencesCannotStealAnotherInputOutcome() throws Exception {
        try (ScriptedPeer peer = new ScriptedPeer(false, true, false, false, false, true)) {
            GrpcTransport transport = peer.transport(List.of());
            TransportLiveSession session = transport.openLive(
                    LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                    SpiCallOptions.defaults(), null);
            CountDownLatch taskBaseline = new CountDownLatch(1);
            AtomicReference<Throwable> streamFailure = new AtomicReference<>();
            session.observation().subscribe(new FrameSubscriber(taskBaseline, streamFailure));
            AtomicReference<TransportInput> missingInput = new AtomicReference<>();
            try {
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(taskBaseline.await(5, TimeUnit.SECONDS));
                TransportInput missing = prepared("missing-reference");
                missingInput.set(missing);
                session.submitPreparedInput(input("missing-reference", TASK_ID), SpiCallOptions.defaults(), null,
                        Duration.ofSeconds(2), missing);
                assertTrue(peer.awaitResponses(2, Duration.ofSeconds(5)));
                assertFalse(missing.result().toCompletableFuture().isDone(),
                        "an unreferenced StreamError must remain unassigned");

                TransportInput delayed = prepared("delayed-old");
                session.submitPreparedInput(input("delayed-old", TASK_ID), SpiCallOptions.defaults(), null,
                        Duration.ofSeconds(2), delayed);
                TransportInput current = prepared("new-exact");
                session.submitPreparedInput(input("new-exact", TASK_ID), SpiCallOptions.defaults(), null,
                        Duration.ofSeconds(2), current);
                assertEquals(TransportInputResult.Kind.REJECTED,
                        delayed.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
                assertEquals(TransportInputResult.Kind.COMMITTED,
                        current.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
                assertFalse(missing.result().toCompletableFuture().isDone());
                assertEquals(4, peer.requestFrames.get());
                assertEquals(3, peer.messageFrames.get());
            } finally {
                session.close();
                transport.close();
            }
            assertEquals(TransportInputResult.Kind.INDETERMINATE,
                    java.util.Objects.requireNonNull(missingInput.get()).result().toCompletableFuture()
                            .get(5, TimeUnit.SECONDS).kind());
        }
    }

    @Test
    void acceptedInputWithoutReplyIsIndeterminateAndHalfCloseFollowsItsFrame() throws Exception {
        try (ScriptedPeer peer = new ScriptedPeer(false, true, false, true, true, false)) {
            GrpcTransport transport = peer.transport(List.of());
            TransportLiveSession session = transport.openLive(
                    LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                    SpiCallOptions.defaults(), null);
            CountDownLatch taskBaseline = new CountDownLatch(1);
            AtomicReference<Throwable> streamFailure = new AtomicReference<>();
            session.observation().subscribe(new FrameSubscriber(taskBaseline, streamFailure));
            TransportInput lost = prepared("lost-after-accept");
            try {
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(taskBaseline.await(5, TimeUnit.SECONDS));
                session.submitPreparedInput(input("lost-after-accept", TASK_ID), SpiCallOptions.defaults(), null,
                        Duration.ofSeconds(2), lost);
                assertTrue(peer.awaitMessageFrames(1, Duration.ofSeconds(5)), "peer did not accept the input frame");
                session.halfCloseInput().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(peer.halfClosed.await(5, TimeUnit.SECONDS));
                assertEquals(List.of("subscribe", "frame:lost-after-accept", "half-close"), peer.wireOrder);
                assertEquals(1, peer.messageFrames.get(), "the transport must not automatically resend a lost reply");
            } finally {
                session.close();
                transport.close();
            }
            assertEquals(TransportInputResult.Kind.INDETERMINATE,
                    lost.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
        }
    }

    @Test
    void artifactBearingWritesDoNotUseMessageOrArtifactReferencesForOutcomeCorrelation() throws Exception {
        try (ScriptedPeer peer = new ScriptedPeer(false, true)) {
            peer.withholdMessageId.set("shared-id");
            GrpcTransport transport = peer.transport(List.of());
            TransportLiveSession session = transport.openLive(
                    LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                    SpiCallOptions.defaults(), null);
            CountDownLatch baseline = new CountDownLatch(1);
            CountDownLatch errorSeen = new CountDownLatch(1);
            CountDownLatch updateSeen = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicReference<TransportFrame> errorFrame = new AtomicReference<>();
            session.observation().subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                @Override public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }
                @Override public void onNext(TransportFrame frame) {
                    if (frame.event() instanceof Task) baseline.countDown();
                    if (frame.streamError() != null) {
                        errorFrame.set(frame);
                        errorSeen.countDown();
                    }
                    if (frame.event() instanceof TaskMessageUpdateEvent event
                            && "shared-id".equals(event.message().messageId())) updateSeen.countDown();
                }
                @Override public void onError(Throwable throwable) { failure.set(throwable); }
                @Override public void onComplete() { }
            });
            try {
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(baseline.await(5, TimeUnit.SECONDS));
                TransportInput mixed = prepared("mixed-with-artifact");
                session.submitPreparedInput(inputWithArtifacts("mixed-with-artifact", true,
                        List.of(artifact("shared-id", "mixed-part", false, true, 700))),
                        SpiCallOptions.defaults(), null, Duration.ofSeconds(2), mixed);
                assertTrue(peer.awaitMessageFrames(1, Duration.ofSeconds(5)));
                assertEquals(1, peer.artifactFrames.get());
                assertFalse(mixed.result().toCompletableFuture().isDone(),
                        "the matching message event cannot settle the whole input batch");

                TransportInput artifactOnly = prepared("artifact-only");
                session.submitPreparedInput(inputWithArtifacts("unused", false, List.of(
                        artifact("shared-id", "chunk-one", true, false, 701),
                        artifact("shared-id", "chunk-two", true, true, 702))),
                        SpiCallOptions.defaults(), null, Duration.ofSeconds(2), artifactOnly);
                assertTrue(peer.awaitMessageFrames(2, Duration.ofSeconds(5)));
                assertEquals(3, peer.artifactFrames.get());
                assertFalse(artifactOnly.result().toCompletableFuture().isDone(),
                        "artifact IDs and matching chunks provide no request receipt");
                assertTrue(artifactOnly.complete(TransportInputResult.indeterminate(TASK_ID, "shared-id",
                        new java.util.concurrent.TimeoutException("artifact handle expired"))));

                TransportInput fresh = prepared("shared-id");
                session.submitPreparedInput(input("shared-id", TASK_ID), SpiCallOptions.defaults(),
                        null, Duration.ofSeconds(2), fresh);
                assertTrue(peer.withheldMessage.await(5, TimeUnit.SECONDS));
                peer.sendError("shared-id");
                assertTrue(errorSeen.await(5, TimeUnit.SECONDS));
                assertNotNull(errorFrame.get());
                assertEquals("shared-id", errorFrame.get().streamError().referenceId());
                assertTrue(errorFrame.get().streamErrorReferenceAmbiguous());
                assertFalse(fresh.result().toCompletableFuture().isDone(),
                        "the delayed artifact error cannot reject the colliding message");
                peer.sendWithheldMessageUpdate();
                assertTrue(updateSeen.await(5, TimeUnit.SECONDS));
                TransportInputResult exact = fresh.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(TransportInputResult.Kind.COMMITTED, exact.kind());
                assertEquals(TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE, exact.evidence());
                assertEquals(1, peer.liveCalls.get());
                assertEquals(4, peer.requestFrames.get(), "the Subscribe opener and three inputs each cross once");
                session.close();
                assertEquals(TransportInputResult.Kind.INDETERMINATE,
                        mixed.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
                assertEquals(TransportInputResult.Kind.INDETERMINATE,
                        artifactOnly.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
            } finally {
                session.close();
                transport.close();
            }
        }
    }

    @Test
    void openingShapesCrossToThePeerAndKeepOpenerIdentityUnderInterceptorRewrite() throws Exception {
        // A mixed new-task opening batch crosses with its message and provisional artifact updates and
        // receives its opening Task.
        try (ScriptedPeer peer = new ScriptedPeer(false, false, true, false, false, false)) {
            GrpcTransport transport = peer.transport(List.of());
            Message openingMessage = Message.builder().messageId("mixed-opener")
                    .role(Message.Role.ROLE_USER).parts(new TextPart("mixed-opener")).build();
            TaskArtifactUpdateEvent provisionalArtifact = TaskArtifactUpdateEvent.builder().taskId("")
                    .contextId("")
                    .artifact(Artifact.builder().artifactId("opener-artifact")
                            .parts(List.of(new TextPart("payload"))).role(Message.Role.ROLE_USER).build())
                    .append(false).lastChunk(true).generation(71).build();
            SendInputParams mixed = SendInputParams.builder().message(openingMessage)
                    .artifactUpdates(List.of(provisionalArtifact)).build();
            TransportLiveSession session = transport.openLive(LiveOpenParams.sendInput(mixed),
                    SpiCallOptions.defaults(), null);
            CountDownLatch taskSeen = new CountDownLatch(1);
            AtomicReference<Throwable> streamFailure = new AtomicReference<>();
            FrameSubscriber subscriber = new FrameSubscriber(taskSeen, streamFailure);
            session.observation().subscribe(subscriber);
            try {
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(taskSeen.await(5, TimeUnit.SECONDS),
                        "opening Task baseline not observed: " + streamFailure.get());
                Task task = assertInstanceOf(Task.class, subscriber.observedTask.get().event());
                assertEquals(List.of("mixed-opener"), task.history().stream().map(Message::messageId).toList());
                StreamRequest frame = peer.requests.poll(5, TimeUnit.SECONDS);
                assertNotNull(frame);
                assertTrue(frame.getSendMessage().hasMessage());
                assertEquals("mixed-opener", frame.getSendMessage().getMessage().getMessageId());
                assertEquals("opener-artifact",
                        frame.getSendMessage().getArtifactUpdates(0).getArtifact().getArtifactId());
                assertEquals(1, peer.liveCalls.get());
                assertEquals(1, peer.requestFrames.get());
            } finally {
                session.close();
                transport.close();
            }
        }
        // An artifact-only opener bound to an existing task crosses; its handle stays uncorrelated.
        try (ScriptedPeer peer = new ScriptedPeer(false, true)) {
            GrpcTransport transport = peer.transport(List.of());
            SendInputParams artifactOnly = SendInputParams.builder()
                    .artifactUpdates(List.of(artifact(TASK_ID, "artifact-only-opener", "payload", false, true, 72)))
                    .build();
            TransportLiveSession session = transport.openLive(LiveOpenParams.sendInput(artifactOnly),
                    SpiCallOptions.defaults(), null);
            try {
                session.observation().subscribe(new FrameSubscriber(new CountDownLatch(1), new AtomicReference<>()));
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(peer.awaitMessageFrames(1, Duration.ofSeconds(5)));
                StreamRequest frame = peer.requests.poll(5, TimeUnit.SECONDS);
                assertNotNull(frame);
                assertFalse(frame.getSendMessage().hasMessage());
                assertEquals("artifact-only-opener",
                        frame.getSendMessage().getArtifactUpdates(0).getArtifact().getArtifactId());
                assertFalse(session.openingInput().result().toCompletableFuture().isDone(),
                        "an artifact-only opener has no message reference to correlate");
            } finally {
                session.close();
                transport.close();
            }
        }
        // Interceptor rewrites that keep the opener identity are dispatched; identity-breaking rewrites are not.
        try (ScriptedPeer peer = new ScriptedPeer(false, true)) {
            ClientCallInterceptor addArtifact = new ClientCallInterceptor() {
                @Override
                public PayloadAndHeaders intercept(String method, Object payload, Map<String, String> headers,
                        AgentCard card, org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext context, String tenant) {
                    var stream = (StreamRequest) payload;
                    // T07b R3 correction: only blank provisional update IDs keep this bootstrap opener's
                    // identity; an artifact naming another task would change the opener's task target.
                    var provisional = TaskArtifactUpdateEvent.builder().taskId("").contextId("")
                            .artifact(Artifact.builder().artifactId("rewritten-opener-artifact")
                                    .parts(List.of(new TextPart("payload"))).role(Message.Role.ROLE_USER).build())
                            .append(false).lastChunk(true).generation(73).build();
                    var artifactProto = org.a2aproject.sdk.grpc.utils.ProtoUtils.ToProto
                            .taskArtifactUpdateEvent(provisional);
                    return new PayloadAndHeaders(stream.toBuilder().setSendMessage(
                            stream.getSendMessage().toBuilder().addArtifactUpdates(artifactProto).build()).build(),
                            headers);
                }
            };
            GrpcTransport transport = peer.transport(List.of(addArtifact));
            try {
                Message rewrittenOpener = Message.builder().messageId("rewritten-opener")
                        .role(Message.Role.ROLE_USER).parts(new TextPart("rewritten-opener")).build();
                TransportLiveSession session = transport.openLive(
                        LiveOpenParams.sendInput(SendInputParams.from(
                                new MessageSendParams(rewrittenOpener, null, null))),
                        SpiCallOptions.defaults(), null);
                session.observation().subscribe(new FrameSubscriber(new CountDownLatch(1), new AtomicReference<>()));
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                StreamRequest frame = peer.requests.poll(5, TimeUnit.SECONDS);
                assertNotNull(frame);
                assertEquals("rewritten-opener", frame.getSendMessage().getMessage().getMessageId());
                assertEquals("rewritten-opener-artifact",
                        frame.getSendMessage().getArtifactUpdates(0).getArtifact().getArtifactId());
                assertEquals(1, peer.liveCalls.get());
                session.close();
            } finally {
                transport.close();
            }
        }
        try (ScriptedPeer peer = new ScriptedPeer(false, true)) {
            ClientCallInterceptor breakIdentity = new ClientCallInterceptor() {
                @Override
                public PayloadAndHeaders intercept(String method, Object payload, Map<String, String> headers,
                        AgentCard card, org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext context, String tenant) {
                    var stream = (StreamRequest) payload;
                    return new PayloadAndHeaders(stream.toBuilder().setSendMessage(
                            stream.getSendMessage().toBuilder()
                                    .setMessage(stream.getSendMessage().getMessage().toBuilder()
                                            .setMessageId("other-identity").build()).build()).build(),
                            headers);
                }
            };
            GrpcTransport transport = peer.transport(List.of(breakIdentity));
            try {
                assertThrows(A2AClientException.class, () ->
                        transport.openLive(LiveOpenParams.sendInput(input("identity-opener", null)),
                                SpiCallOptions.defaults(), null));
                assertEquals(0, peer.liveCalls.get(),
                        "the post-interceptor opener gate rejects a rewritten message identity before call start");
            } finally {
                transport.close();
            }
        }
        try (ScriptedPeer peer = new ScriptedPeer(false, true)) {
            ClientCallInterceptor breakArtifactIdentity = new ClientCallInterceptor() {
                @Override
                public PayloadAndHeaders intercept(String method, Object payload, Map<String, String> headers,
                        AgentCard card, org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext context, String tenant) {
                    var stream = (StreamRequest) payload;
                    var rewritten = org.a2aproject.sdk.grpc.utils.ProtoUtils.ToProto.taskArtifactUpdateEvent(
                            artifact("other-task", "artifact-only-opener", "payload", false, true, 74));
                    return new PayloadAndHeaders(stream.toBuilder().setSendMessage(
                            stream.getSendMessage().toBuilder().clearArtifactUpdates()
                                    .addArtifactUpdates(rewritten).build()).build(), headers);
                }
            };
            GrpcTransport transport = peer.transport(List.of(breakArtifactIdentity));
            try {
                SendInputParams artifactOnly = SendInputParams.builder()
                        .artifactUpdates(List.of(artifact(TASK_ID, "artifact-only-opener", "payload", false, true, 75)))
                        .build();
                assertThrows(A2AClientException.class, () ->
                        transport.openLive(LiveOpenParams.sendInput(artifactOnly), SpiCallOptions.defaults(), null));
                assertEquals(0, peer.liveCalls.get(),
                        "the post-interceptor opener gate rejects a rewritten artifact-only task identity");
            } finally {
                transport.close();
            }
        }
    }

    @Test
    void openingMixedBatchRejectionCarriesItsMessageReference() throws Exception {
        try (ScriptedPeer peer = new ScriptedPeer(false, true)) {
            GrpcTransport transport = peer.transport(List.of());
            SendInputParams mixed = SendInputParams.builder().message(input("reject-me", TASK_ID).message())
                    .artifactUpdates(List.of(artifact(TASK_ID, "reject-artifact", "payload", false, true, 80)))
                    .build();
            TransportLiveSession session = transport.openLive(LiveOpenParams.sendInput(mixed),
                    SpiCallOptions.defaults(), null);
            try {
                session.observation().subscribe(new FrameSubscriber(new CountDownLatch(1), new AtomicReference<>()));
                session.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                TransportInputResult rejected = session.openingInput().result().toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                assertEquals(TransportInputResult.Kind.REJECTED, rejected.kind());
                assertEquals(TransportInputResult.Evidence.EXACT_REQUEST_REJECTION, rejected.evidence());
                assertEquals("reject-me", rejected.protocolReference());
                assertEquals(1, peer.liveCalls.get());
            } finally {
                session.close();
                transport.close();
            }
        }
    }

    @Test
    void openerArtifactTaskIdentityIsValidatedBeforeAndAfterInterceptors() throws Exception {
        // Pre-encode: a bootstrap (new-task) opener whose artifact updates identify another task is
        // refused locally before any RPC (T07b R3 correction).
        try (ScriptedPeer peer = new ScriptedPeer(false, true)) {
            GrpcTransport transport = peer.transport(List.of());
            try {
                Message bootstrap = Message.builder().messageId("bootstrap-opener")
                        .role(Message.Role.ROLE_USER).parts(new TextPart("bootstrap-opener")).build();
                SendInputParams conflicting = SendInputParams.builder().message(bootstrap)
                        .artifactUpdates(
                                List.of(artifact(TASK_ID, "other-task-artifact", "payload", false, true, 90)))
                        .build();
                A2AClientException rejected = assertThrows(A2AClientException.class, () -> transport.openLive(
                        LiveOpenParams.sendInput(conflicting), SpiCallOptions.defaults(), null));
                assertEquals("A new-task gRPC live opener must use blank provisional artifact update IDs",
                        rejected.getMessage());
                assertEquals(0, peer.liveCalls.get());
            } finally {
                transport.close();
            }
        }
        // Post-interceptor: an identity-preserving rewrite that points a bootstrap opener's artifact
        // updates at another task cannot dispatch.
        try (ScriptedPeer peer = new ScriptedPeer(false, true)) {
            ClientCallInterceptor targetOtherTask = new ClientCallInterceptor() {
                @Override
                public PayloadAndHeaders intercept(String method, Object payload, Map<String, String> headers,
                        AgentCard card, ClientCallContext context, String tenant) {
                    StreamRequest stream = (StreamRequest) payload;
                    var update = ToProto.taskArtifactUpdateEvent(
                            artifact("other-task", "other-task-artifact", "payload", false, true, 91));
                    return new PayloadAndHeaders(stream.toBuilder().setSendMessage(
                            stream.getSendMessage().toBuilder().addArtifactUpdates(update).build()).build(), headers);
                }
            };
            GrpcTransport transport = peer.transport(List.of(targetOtherTask));
            try {
                Message bootstrap = Message.builder().messageId("bootstrap-rewritten")
                        .role(Message.Role.ROLE_USER).parts(new TextPart("bootstrap-rewritten")).build();
                A2AClientException rejected = assertThrows(A2AClientException.class, () -> transport.openLive(
                        LiveOpenParams.sendInput(SendInputParams.from(new MessageSendParams(bootstrap, null, null))),
                        SpiCallOptions.defaults(), null));
                assertTrue(rejected.getMessage().contains(
                        "A new-task gRPC live opener must use blank provisional artifact update IDs"),
                        "the post-interceptor validation reports the conflicting task identity: "
                                + rejected.getMessage());
                assertEquals(0, peer.liveCalls.get(),
                        "the post-interceptor validation rejects the conflicting rewrite before call start");
            } finally {
                transport.close();
            }
        }
        // Post-interceptor: an artifact-only opener must keep one consistent nonblank task across all
        // updates; a rewrite adding a second task target fails locally as malformed.
        try (ScriptedPeer peer = new ScriptedPeer(false, true)) {
            ClientCallInterceptor addInconsistent = new ClientCallInterceptor() {
                @Override
                public PayloadAndHeaders intercept(String method, Object payload, Map<String, String> headers,
                        AgentCard card, ClientCallContext context, String tenant) {
                    StreamRequest stream = (StreamRequest) payload;
                    var update = ToProto.taskArtifactUpdateEvent(
                            artifact("other-task", "inconsistent-artifact", "payload", false, true, 92));
                    return new PayloadAndHeaders(stream.toBuilder().setSendMessage(
                            stream.getSendMessage().toBuilder().addArtifactUpdates(update).build()).build(), headers);
                }
            };
            GrpcTransport transport = peer.transport(List.of(addInconsistent));
            try {
                SendInputParams artifactOnly = SendInputParams.builder()
                        .artifactUpdates(
                                List.of(artifact(TASK_ID, "artifact-only-opener", "payload", false, true, 93)))
                        .build();
                assertThrows(A2AClientException.class, () -> transport.openLive(
                        LiveOpenParams.sendInput(artifactOnly), SpiCallOptions.defaults(), null));
                assertEquals(0, peer.liveCalls.get(),
                        "the post-interceptor validation rejects inconsistent artifact-only task targets");
            } finally {
                transport.close();
            }
        }
    }

    @Test
    void disabledFixtureCapabilityRejectsBeforeRpcCreation() throws Exception {
        try (ScriptedPeer peer = new ScriptedPeer(true, true)) {
            GrpcTransportConfig config = new GrpcTransportConfigBuilder()
                    .managedChannel(GrpcManagedChannelOptions.builder().usePlaintext().build()).build();
            GrpcTransport transport = new GrpcTransportProvider().create(config, peer.card(), peer.agentInterface());
            try {
                assertFalse(transport.capabilities().contains(org.a2aproject.sdk.client.transport.spi.ClientFeature.LIVE));
                assertThrows(UnsupportedOperationException.class, () -> transport.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                        SpiCallOptions.defaults(), null));
                assertEquals(0, peer.liveCalls.get());
            } finally {
                transport.close();
            }
        }
    }

    private static TransportInput prepared(String reference) {
        return TransportInput.prepare(reference,
                recorder -> recorder.record(TransportInput.DispatchDecision.PERMITTED, null));
    }

    private static SendInputParams input(String reference, String taskId) {
        Message message = Message.builder().messageId(reference).taskId(taskId).contextId(CONTEXT_ID)
                .role(Message.Role.ROLE_USER).parts(new TextPart(reference)).build();
        return SendInputParams.from(new MessageSendParams(message, null, null));
    }

    private static SendInputParams inputWithArtifacts(String id, boolean includeMessage,
            List<TaskArtifactUpdateEvent> updates) {
        return SendInputParams.builder().message(includeMessage ? input(id, TASK_ID).message() : null)
                .artifactUpdates(updates).build();
    }

    private static TaskArtifactUpdateEvent artifact(String id, String text, boolean append,
            boolean lastChunk, long generation) {
        return artifact(TASK_ID, id, text, append, lastChunk, generation);
    }

    private static TaskArtifactUpdateEvent artifact(@org.jspecify.annotations.Nullable String taskId,
            String id, String text, boolean append, boolean lastChunk, long generation) {
        return TaskArtifactUpdateEvent.builder().taskId(taskId).contextId(CONTEXT_ID)
                .artifact(Artifact.builder().artifactId(id).parts(List.of(new TextPart(text)))
                        .role(Message.Role.ROLE_USER).build())
                .append(append).lastChunk(lastChunk).generation(generation).build();
    }

    private static final class FrameSubscriber implements java.util.concurrent.Flow.Subscriber<TransportFrame> {
        private final CountDownLatch taskFrame;
        private final AtomicReference<Throwable> streamFailure;
        private final AtomicReference<TransportFrame> observedTask = new AtomicReference<>();

        private FrameSubscriber(CountDownLatch taskFrame, AtomicReference<Throwable> streamFailure) {
            this.taskFrame = taskFrame;
            this.streamFailure = streamFailure;
        }

        @Override
        public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(TransportFrame frame) {
            if (frame.event() instanceof Task) {
                observedTask.set(frame);
                taskFrame.countDown();
            }
        }

        @Override
        public void onError(Throwable failure) {
            streamFailure.set(failure);
            taskFrame.countDown();
        }

        @Override
        public void onComplete() {
        }
    }

    private static final class ScriptedPeer implements AutoCloseable {
        private final boolean earlyHeaders;
        private final boolean sendBaseline;
        private final boolean sendOpeningTask;
        private final boolean dropReplies;
        private final boolean holdResponseOpen;
        private final boolean delayedErrors;
        private final boolean rejectSubscribe;
        private final AtomicInteger liveCalls = new AtomicInteger();
        private final AtomicInteger requestFrames = new AtomicInteger();
        private final AtomicInteger messageFrames = new AtomicInteger();
        private final AtomicInteger responseFrames = new AtomicInteger();
        private final java.util.concurrent.atomic.AtomicLong generation = new java.util.concurrent.atomic.AtomicLong(1);
        private final AtomicInteger artifactFrames = new AtomicInteger();
        private final AtomicReference<String> delayedReference = new AtomicReference<>();
        private final AtomicReference<String> withholdMessageId = new AtomicReference<>();
        private final AtomicReference<StreamRequest> withheldRequest = new AtomicReference<>();
        private final AtomicReference<StreamObserver<StreamResponse>> responseStream = new AtomicReference<>();
        private final CountDownLatch withheldMessage = new CountDownLatch(1);
        private final CountDownLatch subscribeFrame = new CountDownLatch(1);
        private final CountDownLatch halfClosed = new CountDownLatch(1);
        private final List<String> versions = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<String> traces = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<String> wireOrder = java.util.Collections.synchronizedList(new ArrayList<>());
        private final java.util.concurrent.BlockingQueue<StreamRequest> requests = new LinkedBlockingQueue<>();
        private final Server server;

        private ScriptedPeer(boolean earlyHeaders, boolean sendBaseline) throws Exception {
            this(earlyHeaders, sendBaseline, false, false, false, false, false);
        }

        private ScriptedPeer(boolean earlyHeaders, boolean sendBaseline, boolean sendOpeningTask,
                boolean dropReplies, boolean holdResponseOpen, boolean delayedErrors) throws Exception {
            this(earlyHeaders, sendBaseline, sendOpeningTask, dropReplies, holdResponseOpen, delayedErrors, false);
        }

        private ScriptedPeer(boolean earlyHeaders, boolean sendBaseline, boolean sendOpeningTask,
                boolean dropReplies, boolean holdResponseOpen, boolean delayedErrors, boolean rejectSubscribe)
                throws Exception {
            this.earlyHeaders = earlyHeaders;
            this.sendBaseline = sendBaseline;
            this.sendOpeningTask = sendOpeningTask;
            this.dropReplies = dropReplies;
            this.holdResponseOpen = holdResponseOpen;
            this.delayedErrors = delayedErrors;
            this.rejectSubscribe = rejectSubscribe;
            server = NettyServerBuilder.forPort(0).directExecutor()
                    .addService(ServerInterceptors.intercept(new A2AServiceGrpc.A2AServiceImplBase() {
                        @Override
                        public StreamObserver<StreamRequest> sendLiveMessage(StreamObserver<StreamResponse> response) {
                            liveCalls.incrementAndGet();
                            responseStream.set(response);
                            return new StreamObserver<>() {
                                @Override
                                public void onNext(StreamRequest request) {
                                    requestFrames.incrementAndGet();
                                    requests.add(request);
                                    if (request.hasSubscribe()) {
                                        wireOrder.add("subscribe");
                                    }
                                    if (request.hasSubscribe() && rejectSubscribe) {
                                        subscribeFrame.countDown();
                                        sendResponse(response, error(null));
                                    } else if (request.hasSubscribe() && sendBaseline) {
                                        subscribeFrame.countDown();
                                        sendResponse(response, taskFrame());
                                    } else if (request.hasSubscribe()) {
                                        subscribeFrame.countDown();
                                    } else if (request.hasSendMessage()) {
                                        messageFrames.incrementAndGet();
                                        var send = request.getSendMessage();
                                        String id = send.hasMessage() ? send.getMessage().getMessageId()
                                                : send.getArtifactUpdatesCount() == 0 ? "empty-send"
                                                        : send.getArtifactUpdates(0).getArtifact().getArtifactId();
                                        wireOrder.add("frame:" + id);
                                        if (sendOpeningTask && send.hasMessage() && send.getMessage().getTaskId().isEmpty()) {
                                            sendResponse(response, taskFrame(send.getMessage()));
                                        } else if (send.hasMessage() && id.equals(withholdMessageId.get())) {
                                            withheldRequest.set(request);
                                            withheldMessage.countDown();
                                        } else if (send.hasMessage() && id.equals("reject-me")) {
                                            sendResponse(response, error(id));
                                        } else if (send.hasMessage() && delayedErrors && id.equals("missing-reference")) {
                                            sendResponse(response, error(null));
                                        } else if (send.hasMessage() && delayedErrors && id.equals("delayed-old")) {
                                            delayedReference.set(id);
                                        } else if (send.hasMessage() && delayedErrors && id.equals("new-exact")) {
                                            sendResponse(response, error(delayedReference.get()));
                                            sendResponse(response, update(request, generation.incrementAndGet()));
                                        } else if (dropReplies) {
                                            // The peer accepted the frame; reply loss leaves its outcome unknown.
                                        } else {
                                            if (send.hasMessage()) {
                                                sendResponse(response, update(request, generation.incrementAndGet()));
                                            }
                                            for (var artifact : send.getArtifactUpdatesList()) {
                                                artifactFrames.incrementAndGet();
                                                sendResponse(response, artifactUpdate(artifact,
                                                        generation.incrementAndGet()));
                                            }
                                        }
                                    }
                                }

                                @Override
                                public void onError(Throwable failure) {
                                }

                                @Override
                                public void onCompleted() {
                                    wireOrder.add("half-close");
                                    halfClosed.countDown();
                                    if (!holdResponseOpen) {
                                        response.onCompleted();
                                    }
                                }
                            };
                        }
                    }, new ServerInterceptor() {
                        @Override
                        public <ReqT, RespT> io.grpc.ServerCall.Listener<ReqT> interceptCall(
                                ServerCall<ReqT, RespT> call, Metadata headers,
                                ServerCallHandler<ReqT, RespT> next) {
                            Iterable<String> suppliedVersion = headers.getAll(VERSION);
                            if (suppliedVersion != null) {
                                suppliedVersion.forEach(versions::add);
                            }
                            Iterable<String> suppliedTrace = headers.getAll(TRACE);
                            if (suppliedTrace != null) {
                                suppliedTrace.forEach(traces::add);
                            }
                            if (earlyHeaders) {
                                call.sendHeaders(new Metadata());
                            }
                            return next.startCall(call, headers);
                        }
                    })).build().start();
        }

        private AgentInterface agentInterface() {
            return new AgentInterface("GRPC", endpoint(), null, "1.1");
        }

        private AgentCard card() {
            return AgentCard.builder().name("private live fixture").description("private live fixture")
                    .version("test").supportedInterfaces(List.of(agentInterface()))
                    .capabilities(AgentCapabilities.builder().streaming(true).build())
                    .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of()).build();
        }

        private GrpcTransport transport(List<ClientCallInterceptor> interceptors) throws Exception {
            GrpcTransportConfig config = new GrpcTransportConfigBuilder()
                    .managedChannel(GrpcManagedChannelOptions.builder().usePlaintext().build())
                    .addInterceptor(interceptors.isEmpty() ? null : interceptors.get(0))
                    .enableLiveFixture().build();
            return new GrpcTransportProvider().create(config, card(), agentInterface());
        }

        private String endpoint() {
            return "localhost:" + server.getPort();
        }

        private boolean awaitResponses(int expected, Duration timeout) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                if (responseFrames.get() >= expected) {
                    return true;
                }
                Thread.sleep(5);
            }
            return responseFrames.get() >= expected;
        }

        private boolean awaitMessageFrames(int expected, Duration timeout) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                if (messageFrames.get() >= expected) {
                    return true;
                }
                Thread.sleep(5);
            }
            return messageFrames.get() >= expected;
        }

        private void sendError(String reference) {
            sendResponse(responseStream.get(), error(reference));
        }

        private void sendWithheldMessageUpdate() {
            sendResponse(responseStream.get(), update(withheldRequest.get(), generation.incrementAndGet()));
        }

        private static StreamResponse update(StreamRequest request, long generation) {
            Message input = FromProto.message(request.getSendMessage().getMessage());
            return ToProto.streamResponse(new TaskMessageUpdateEvent(TASK_ID, CONTEXT_ID, input, null, generation));
        }

        private static StreamResponse artifactUpdate(
                org.a2aproject.sdk.grpc.TaskArtifactUpdateEvent supplied, long generation) {
            var artifact = FromProto.taskArtifactUpdateEvent(supplied);
            return ToProto.streamResponse(TaskArtifactUpdateEvent.builder(artifact).generation(generation).build());
        }

        private static StreamResponse error(@org.jspecify.annotations.Nullable String reference) {
            var error = org.a2aproject.sdk.grpc.StreamError.newBuilder().setTaskId(TASK_ID)
                    .setCode("INVALID_ARGUMENT").setMessage("retry");
            if (reference != null) {
                error.setReferenceId(reference);
            }
            return StreamResponse.newBuilder().setError(error).build();
        }

        private void sendResponse(StreamObserver<StreamResponse> observer, StreamResponse response) {
            responseFrames.incrementAndGet();
            observer.onNext(response);
        }

        private static StreamResponse taskFrame() {
            return StreamResponse.newBuilder().setTask(taskProtoBuilder().build()).build();
        }

        private static StreamResponse taskFrame(org.a2aproject.sdk.grpc.Message opener) {
            return StreamResponse.newBuilder().setTask(taskProtoBuilder().addHistory(opener).build()).build();
        }

        private static org.a2aproject.sdk.grpc.Task.Builder taskProtoBuilder() {
            return org.a2aproject.sdk.grpc.Task.newBuilder().setId(TASK_ID).setContextId(CONTEXT_ID)
                    .setGeneration(1)
                    .setStatus(org.a2aproject.sdk.grpc.TaskStatus.newBuilder()
                            .setState(org.a2aproject.sdk.grpc.TaskState.TASK_STATE_WORKING)
                            .setTimestamp(com.google.protobuf.Timestamp.newBuilder().setSeconds(1_796_922_000L)));
        }

        @Override
        public void close() throws Exception {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
