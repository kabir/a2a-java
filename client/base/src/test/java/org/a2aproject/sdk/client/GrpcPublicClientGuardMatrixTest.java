package org.a2aproject.sdk.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import com.google.rpc.ErrorInfo;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.transport.grpc.GrpcManagedChannelOptions;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransport;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransportConfigBuilder;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.SendMessageRequest;
import org.a2aproject.sdk.grpc.SendMessageResponse;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.grpc.SubscribeToTaskRequest;
import org.a2aproject.sdk.grpc.utils.ProtoUtils.ToProto;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.TimelineEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * P3-T19 public {@link Client} matrix against the real {@link GrpcTransport} and a controlled gRPC peer; the gRPC
 * analogue of {@code JsonRpcPublicClientGuardMatrixTest}.
 * <p>
 * The peer is the only controlled component: every assertion crosses the public client API, the real transport and
 * the real protobuf decoding. Ingress is counted at the peer so automatic retry or rebase would be visible.
 */
@Timeout(60)
class GrpcPublicClientGuardMatrixTest {

    private static final String TASK = "task-p3";
    private static final String CTX = "ctx-p3";
    private static final Metadata.Key<String> VERSION_KEY = Metadata.Key.of("a2a-version",
            Metadata.ASCII_STRING_MARSHALLER);

    private enum Route {
        SEND_UNARY, SEND_STREAMING, SUBSCRIBE_NO_CURSOR;

        boolean streaming() {
            return this != SEND_UNARY;
        }
    }

    private enum Cause {
        ZERO, EQUAL
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void zeroAndEqualGenerationsFromEveryEntryPointDisableGuardedInputBeforeIo(Route route) throws Exception {
        for (Cause cause : Cause.values()) {
            try (Peer peer = new Peer()) {
                peer.unary = unary(task(cause == Cause.ZERO ? 0 : 3));
                peer.stream = out -> taintFrames(cause).forEach(out::onNext);
                Client client = client(peer, "1.1", route.streaming());
                List<ClientEvent> events = new CopyOnWriteArrayList<>();
                int repeat = !route.streaming() && cause == Cause.EQUAL ? 2 : 1;
                for (int i = 0; i < repeat; i++) {
                    runEntry(client, route, events);
                }
                int before = peer.requests.size();
                assertTrue(before >= 1, route + "/" + cause + " must have reached the peer");

                // the guard is refused through every public input API, each time before any I/O
                SendInputParams guarded = guarded(1L);
                A2AClientException rejected = assertThrows(A2AClientException.class,
                        () -> client.sendInput(guarded, List.of(), null, null));
                assertTrue(rejected.getMessage().contains("not reliable"), rejected.getMessage());
                A2AClientException observed = assertThrows(A2AClientException.class,
                        () -> client.sendInputObserved(guarded, null));
                assertTrue(observed.getMessage().contains("not reliable"), observed.getMessage());
                MessageSendParams legacy = MessageSendParams.builder().message(guarded.message())
                        .configuration(guarded.configuration()).build();
                A2AClientException viaSendMessage = assertThrows(A2AClientException.class,
                        () -> client.sendMessage(legacy, List.of(), error -> { }, null));
                assertTrue(viaSendMessage.getMessage().contains("not reliable"), viaSendMessage.getMessage());
                assertEquals(before, peer.requests.size(), route + "/" + cause + ": guard must stop before I/O");

                // The guard is never dropped or rewritten: unguarded input is still allowed and counts as one request.
                client.sendInput(SendInputParams.builder().message(userMessage("unguarded")).build(), List.of(),
                        error -> { }, null);
                assertTrue(peer.awaitRequests(before + 1), route + "/" + cause + ": unguarded input must be sent");
                client.close();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void strictlyIncreasingGenerationsKeepTheGuardUsable(Route route) throws Exception {
        try (Peer peer = new Peer()) {
            peer.unary = unary(task(3));
            peer.stream = out -> {
                out.onNext(frame(task(1)));
                out.onNext(frame(statusUpdate(2)));
                out.onNext(frame(new TaskMessageUpdateEvent(TASK, CTX, agentMessage("inc"), null, 3)));
                out.onCompleted();
            };
            Client client = client(peer, "1.1", route.streaming());
            runEntry(client, route, new CopyOnWriteArrayList<>());
            int before = peer.requests.size();

            client.sendInput(guarded(3L), List.of(), error -> { }, null);

            assertTrue(peer.awaitRequests(before + 1));
            SendMessageRequest sent = assertInstanceOf(SendMessageRequest.class, peer.requests.get(before));
            assertEquals(3L, sent.getConfiguration().getIfGenerationMatch());
            client.close();
        }
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void generationsAboveIntRangeAreReducedAndGuardedUnchanged(Route route) throws Exception {
        long big = 5_000_000_000L;
        long latest = route.streaming() ? big + 1 : big;
        try (Peer peer = new Peer()) {
            peer.unary = unary(task(big));
            peer.stream = out -> {
                out.onNext(frame(task(big)));
                out.onNext(frame(statusUpdate(big + 1)));
                out.onCompleted();
            };
            Client client = client(peer, "1.1", route.streaming());
            List<ClientEvent> events = new CopyOnWriteArrayList<>();
            runEntry(client, route, events);
            assertEquals(latest, lastTask(events).generation());
            int before = peer.requests.size();

            client.sendInput(guarded(latest), List.of(), error -> { }, null);

            assertTrue(peer.awaitRequests(before + 1));
            SendMessageRequest sent = assertInstanceOf(SendMessageRequest.class, peer.requests.get(before));
            assertEquals(latest, sent.getConfiguration().getIfGenerationMatch());
            client.close();
        }
    }

    @ParameterizedTest
    @EnumSource(value = Route.class, names = {"SEND_STREAMING", "SUBSCRIBE_NO_CURSOR"})
    void streamingSendAndNoCursorObserveReduceTheSameStampsTimelineAndMessageCounts(Route route) throws Exception {
        try (Peer peer = new Peer()) {
            peer.stream = out -> {
                out.onNext(frame(task(1)));
                out.onNext(frame(new TaskMessageUpdateEvent(TASK, CTX, agentMessage("m1"), null, 2)));
                // metadata-only status: no message, so the message occurrence count must stay 1
                out.onNext(frame(new TaskStatusUpdateEvent(TASK, new TaskStatus(TaskState.TASK_STATE_WORKING), CTX,
                        Map.of("k", "v"), 3)));
                out.onNext(frame(new TaskMessageUpdateEvent(TASK, CTX, agentMessage("m2"), null, 4)));
                out.onCompleted();
            };
            Client client = client(peer, "1.1", true);
            List<ClientEvent> events = new CopyOnWriteArrayList<>();
            AtomicReference<Throwable> failure = new AtomicReference<>();

            runEntry(client, route, events, failure);

            assertNull(failure.get());
            Task last = lastTask(events);
            assertEquals(4, last.generation());
            assertEquals(List.of(2L, 3L, 4L), last.timeline().stream().map(TimelineEntry::generation).toList());
            assertEquals(List.of("m1", "m2"), last.history().stream().map(Message::messageId).toList());
            assertEquals(1, peer.requests.size(), "exactly one ingress, no automatic retry or rebase");
            if (route == Route.SUBSCRIBE_NO_CURSOR) {
                SubscribeToTaskRequest request = assertInstanceOf(SubscribeToTaskRequest.class,
                        peer.requests.get(0));
                assertFalse(request.hasLastSeenGeneration());
                assertEquals(TASK, request.getId());
                assertEquals("1.1", peer.versions.get(0));
            }
            client.close();
        }
    }

    @Test
    void ordinarySubscribeToTaskUsesObserveSoAnUnknownVariantKeepsTheViewFromAdvancing() throws Exception {
        // Through the ordinary subscribeToTask entry point only: with the observe companion the unknown frame is
        // skipped evidence and the later update is not folded into the task; the callback fallback would drop the
        // unknown frame silently and advance the task to generation 2.
        try (Peer peer = new Peer()) {
            peer.stream = out -> {
                out.onNext(frame(task(1)));
                out.onNext(futureStreamVariant());
                out.onNext(frame(statusUpdate(2)));
                out.onCompleted();
            };
            Client client = client(peer, "1.1", true);
            List<ClientEvent> events = new CopyOnWriteArrayList<>();

            runEntry(client, Route.SUBSCRIBE_NO_CURSOR, events);

            assertEquals(2, events.size(), String.valueOf(events));
            assertEquals(1L, lastTask(events).generation(), "uncertain: the update must not advance the task");
            assertEquals(1, peer.requests.size());
            assertInstanceOf(SubscribeToTaskRequest.class, peer.requests.get(0));
            client.close();
        }
    }

    @Test
    void unknownStreamVariantRetainsUncertaintyAndCancellationDetachesOnlyTheObserver() throws Exception {
        try (Peer peer = new Peer()) {
            peer.stream = out -> {
                out.onNext(frame(task(1)));
                out.onNext(futureStreamVariant());
                out.onNext(frame(new TaskMessageUpdateEvent(TASK, CTX, agentMessage("m3"), null, 3)));
                out.onCompleted();
            };
            Client client = client(peer, "1.1", true);
            TaskObservation observation = client.sendInputObserved(
                    SendInputParams.builder().message(userMessage("observed")).build(), null);
            ObservationEnd end = observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertEquals(ObservationEnd.Kind.COMPLETED, end.kind());
            TaskView view = end.finalView();
            assertEquals(ViewSync.INCOMPLETE, view.sync(), "unknown variant must keep the view uncertain: " + view);
            assertEquals(1L, view.throughGeneration(),
                    "the safely interpreted generation must not pass the unknown frame: " + view);
            assertEquals(1, peer.requests.size());

            observation.cancel();
            assertEquals(ObservationEnd.Kind.COMPLETED, observation.completion().toCompletableFuture().get().kind(),
                    "cancel after the outcome never changes it");
            assertEquals(1, peer.requests.size(), "cancelling never sends a task cancel");
            client.close();
        }
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void malformedKnownPayloadsFailThroughEveryPublicEntryPoint(Route route) throws Exception {
        // A known timeline value whose message payload is unusable (an empty message): the one defect.
        org.a2aproject.sdk.grpc.Task malformed = ToProto.task(task(2)).toBuilder().addTimeline(
                org.a2aproject.sdk.grpc.TimelineEntry.newBuilder().setGeneration(2)
                        .setMessage(org.a2aproject.sdk.grpc.Message.getDefaultInstance())).build();
        try (Peer peer = new Peer()) {
            peer.unary = out -> {
                out.onNext(SendMessageResponse.newBuilder().setTask(malformed).build());
                out.onCompleted();
            };
            peer.stream = out -> {
                out.onNext(StreamResponse.newBuilder().setTask(ToProto.task(task(1))).build());
                out.onNext(StreamResponse.newBuilder().setTask(malformed).build());
                out.onCompleted();
            };
            Client client = client(peer, "1.1", route.streaming());
            AtomicReference<Throwable> failure = new AtomicReference<>();
            runEntry(client, route, new CopyOnWriteArrayList<>(), failure);
            assertTrue(failure.get() != null, route + ": malformed known payload must fail");
            assertEquals(1, peer.requests.size());
            client.close();
        }
        // control: the same shape without the unusable entry is accepted, so the failure above is that entry's
        try (Peer peer = new Peer()) {
            peer.unary = unary(task(2));
            peer.stream = out -> {
                out.onNext(frame(task(1)));
                out.onNext(frame(statusUpdate(2)));
                out.onCompleted();
            };
            Client client = client(peer, "1.1", route.streaming());
            AtomicReference<Throwable> failure = new AtomicReference<>();
            runEntry(client, route, new CopyOnWriteArrayList<>(), failure);
            assertNull(failure.get(), route + ": the well-formed control must succeed");
            client.close();
        }
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void errorEnvelopesStayTypedThroughEveryPublicEntryPoint(Route route) throws Exception {
        try (Peer peer = new Peer()) {
            peer.unary = out -> out.onError(notFound());
            peer.stream = out -> out.onError(notFound());
            Client client = client(peer, "1.1", route.streaming());
            AtomicReference<Throwable> failure = new AtomicReference<>();
            runEntry(client, route, new CopyOnWriteArrayList<>(), failure);
            Throwable cause = failure.get();
            assertTrue(cause != null, route + ": an error status must fail the call");
            assertTrue(chainContains(cause, TaskNotFoundError.class),
                    route + ": error status must stay typed: " + chain(cause));
            assertEquals(1, peer.requests.size());
            client.close();
        }
    }

    @Test
    void unknownTimelineVariantInASnapshotKeepsTheViewUncertainAndNeverFabricatesAGap() throws Exception {
        org.a2aproject.sdk.grpc.Task snapshot = ToProto.task(task(3)).toBuilder()
                .addTimeline(org.a2aproject.sdk.grpc.TimelineEntry.newBuilder().setGeneration(2)
                        .setUnknownFields(UnknownFieldSet.newBuilder().addField(100,
                                UnknownFieldSet.Field.newBuilder()
                                        .addLengthDelimited(ByteString.copyFromUtf8("future")).build()).build()))
                .addTimeline(org.a2aproject.sdk.grpc.TimelineEntry.newBuilder().setGeneration(3)
                        .setMessage(ToProto.message(agentMessage("m-known"))))
                .build();
        try (Peer peer = new Peer()) {
            peer.stream = out -> {
                out.onNext(frame(task(1)));
                out.onNext(StreamResponse.newBuilder().setTask(snapshot).build());
                out.onCompleted();
            };
            Client client = client(peer, "1.1", true);
            TaskObservation observation = client.sendInputObserved(
                    SendInputParams.builder().message(userMessage("observed")).build(), null);
            ObservationEnd end = observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertEquals(ObservationEnd.Kind.COMPLETED, end.kind());
            TaskView view = end.finalView();
            assertEquals(ViewSync.INCOMPLETE, view.sync(),
                    "an uninterpreted timeline entry keeps the view uncertain: " + view);
            assertTrue(view.timeline().flags().contains(HistoryCoverage.Flag.UNKNOWN_SKIPPED), String.valueOf(view));
            assertFalse(view.timeline().flags().contains(HistoryCoverage.Flag.NOT_ASSERTED),
                    "the skipped entry's generation is known, so no gap is fabricated: " + view);
            assertEquals(1, peer.requests.size());
            client.close();
        }
    }

    @Test
    void cancellingALiveUncertainStreamDetachesOnlyTheObserverAndSendsNoTaskCancel() throws Exception {
        try (Peer peer = new Peer()) {
            peer.stream = out -> {
                ((ServerCallStreamObserver<StreamResponse>) out).setOnCancelHandler(peer.cancelled::countDown);
                out.onNext(frame(task(1)));
                out.onNext(futureStreamVariant());
            };
            Client client = client(peer, "1.1", true);
            TaskObservation observation = client.sendInputObserved(
                    SendInputParams.builder().message(userMessage("live")).build(), null);
            for (int i = 0; i < 100 && observation.currentView().sync() != ViewSync.INCOMPLETE; i++) {
                Thread.sleep(50);
            }
            assertEquals(ViewSync.INCOMPLETE, observation.currentView().sync(), "the unknown frame arrived live");
            assertFalse(observation.completion().toCompletableFuture().isDone(), "the stream is still open");

            observation.cancel();

            ObservationEnd end = observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(ObservationEnd.Kind.CANCELLED, end.kind());
            assertEquals(ViewSync.INCOMPLETE, end.finalView().sync(), "cancellation keeps the retained uncertainty");
            assertEquals(1L, end.finalView().throughGeneration());
            assertTrue(peer.cancelled.await(5, TimeUnit.SECONDS), "cancelling detaches the peer's stream");
            Thread.sleep(300);
            assertEquals(1, peer.requests.size(), "cancelling the observer never sends a task cancel or any request");
            assertInstanceOf(SendMessageRequest.class, peer.requests.get(0));
            client.close();
        }
    }

    @Test
    void selected10AdvancedInputsAreRejectedLocallyAndObserveStaysUnavailable() throws Exception {
        try (Peer peer = new Peer()) {
            peer.unary = unary(task(1));
            Client client = client(peer, "1.0", false);
            assertThrows(A2AClientException.class, () -> client.sendInput(guarded(1L), List.of(), null, null));
            assertThrows(A2AClientException.class, () -> client.sendInput(SendInputParams.builder()
                    .message(userMessage("timeline"))
                    .configuration(MessageSendConfiguration.builder().timelineLength(2).build()).build(),
                    List.of(), null, null));
            assertThrows(A2AClientException.class, () -> client.sendInputObserved(
                    SendInputParams.builder().message(userMessage("observed")).build(), null));
            assertEquals(0, peer.requests.size(), "selected-1.0 advanced input never reaches the peer");
            client.close();
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private static void runEntry(Client client, Route route, List<ClientEvent> events) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        runEntry(client, route, events, failure);
        if (failure.get() instanceof A2AClientException synchronous) {
            throw synchronous;
        }
    }

    private static void runEntry(Client client, Route route, List<ClientEvent> events,
            AtomicReference<Throwable> failure) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        List<java.util.function.BiConsumer<ClientEvent, AgentCard>> consumers =
                List.of((event, card) -> events.add(event));
        Consumer<Throwable> errors = error -> {
            if (error != null && !(error instanceof java.util.concurrent.CancellationException)) {
                failure.compareAndSet(null, error);
            }
            done.countDown();
        };
        try {
            if (route == Route.SUBSCRIBE_NO_CURSOR) {
                client.subscribeToTask(new TaskIdParams(TASK), consumers, errors, null);
            } else {
                client.sendMessage(userMessage("send"), consumers, errors, null);
            }
        } catch (A2AClientException synchronous) {
            // a unary send reports its decode or server error by throwing instead of through the error callback
            failure.compareAndSet(null, synchronous);
            return;
        }
        // A finite reply ends the stream cleanly without an error callback: wait for quiescence.
        awaitQuiescent(events, done);
    }

    private static void awaitQuiescent(List<ClientEvent> events, CountDownLatch done) throws InterruptedException {
        done.await(1, TimeUnit.SECONDS);
        int size;
        do {
            size = events.size();
            Thread.sleep(100);
        } while (size != events.size());
    }

    private static Task lastTask(List<ClientEvent> events) {
        Task last = null;
        for (ClientEvent event : events) {
            if (event instanceof TaskEvent taskEvent) {
                last = taskEvent.getTask();
            } else if (event instanceof TaskUpdateEvent update) {
                last = update.getTask();
            }
        }
        assertTrue(last != null, "a task view must have been delivered: " + events);
        return last;
    }

    private static SendInputParams guarded(long generation) {
        return SendInputParams.builder().message(Message.builder().messageId("guarded-" + generation)
                        .taskId(TASK).contextId(CTX).role(Message.Role.ROLE_USER).parts(List.of(new TextPart("go")))
                        .build())
                .configuration(MessageSendConfiguration.builder().ifGenerationMatch(generation).build()).build();
    }

    private static Message userMessage(String id) {
        return Message.builder().messageId(id).taskId(TASK).contextId(CTX).role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart(id))).build();
    }

    private static Message agentMessage(String id) {
        return Message.builder().messageId(id).taskId(TASK).contextId(CTX).role(Message.Role.ROLE_AGENT)
                .parts(List.of(new TextPart(id))).build();
    }

    private static Task task(long generation) {
        return new Task(TASK, CTX, new TaskStatus(TaskState.TASK_STATE_WORKING), List.<Artifact>of(),
                List.<Message>of(), Map.of(), generation, List.<TimelineEntry>of());
    }

    private static TaskStatusUpdateEvent statusUpdate(long generation) {
        return new TaskStatusUpdateEvent(TASK, new TaskStatus(TaskState.TASK_STATE_WORKING), CTX, null, generation);
    }

    private static StreamResponse frame(StreamingEventKind event) {
        return ToProto.streamResponse(event);
    }

    private static Consumer<StreamObserver<SendMessageResponse>> unary(Task task) {
        return out -> {
            out.onNext(SendMessageResponse.newBuilder().setTask(ToProto.task(task)).build());
            out.onCompleted();
        };
    }

    private static List<StreamResponse> taintFrames(Cause cause) {
        if (cause == Cause.ZERO) {
            return List.of(frame(task(0)));
        }
        return List.of(frame(task(3)), frame(statusUpdate(4)), frame(statusUpdate(4)));
    }

    private static StreamResponse futureStreamVariant() {
        return StreamResponse.newBuilder().setUnknownFields(UnknownFieldSet.newBuilder().addField(100,
                UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.copyFromUtf8("future")).build())
                .build()).build();
    }

    private static io.grpc.StatusRuntimeException notFound() {
        ErrorInfo errorInfo = ErrorInfo.newBuilder().setReason("TASK_NOT_FOUND").setDomain("a2a-protocol.org")
                .build();
        return StatusProto.toStatusRuntimeException(com.google.rpc.Status.newBuilder()
                .setCode(Status.Code.NOT_FOUND.value()).setMessage("task not found")
                .addDetails(Any.pack(errorInfo)).build());
    }

    private static String chain(Throwable failure) {
        StringBuilder text = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            text.append(cause.getClass().getSimpleName()).append(':').append(cause.getMessage()).append(" <- ");
        }
        return text.toString();
    }

    private static boolean chainContains(Throwable failure, Class<? extends Throwable> type) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private static Client client(Peer peer, String version, boolean streaming) throws Exception {
        String endpoint = "http://localhost:" + peer.server.getPort();
        AgentCard card = AgentCard.builder().name("test").description("test").version("1")
                .supportedInterfaces(List.of(new AgentInterface("GRPC", endpoint, null, version)))
                .capabilities(AgentCapabilities.builder().streaming(true).userArtifacts(true).build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of()).build();
        return Client.builder(card)
                .clientConfig(new ClientConfig.Builder().setProtocolVersion(version).setStreaming(streaming).build())
                .withTransport(GrpcTransport.class, new GrpcTransportConfigBuilder()
                        .managedChannel(GrpcManagedChannelOptions.builder().usePlaintext().build()).build())
                .build();
    }

    private static final class Peer implements AutoCloseable {
        final List<Object> requests = new CopyOnWriteArrayList<>();
        final List<String> versions = new CopyOnWriteArrayList<>();
        final CountDownLatch cancelled = new CountDownLatch(1);
        volatile Consumer<StreamObserver<SendMessageResponse>> unary = StreamObserver::onCompleted;
        volatile Consumer<StreamObserver<StreamResponse>> stream = StreamObserver::onCompleted;
        final Server server;

        Peer() throws Exception {
            server = NettyServerBuilder.forPort(0).directExecutor().addService(ServerInterceptors.intercept(
                    new A2AServiceGrpc.A2AServiceImplBase() {
                        @Override
                        public void sendMessage(SendMessageRequest request,
                                StreamObserver<SendMessageResponse> responseObserver) {
                            requests.add(request);
                            unary.accept(responseObserver);
                        }

                        @Override
                        public void sendStreamingMessage(SendMessageRequest request,
                                StreamObserver<StreamResponse> responseObserver) {
                            requests.add(request);
                            stream.accept(responseObserver);
                        }

                        @Override
                        public void subscribeToTask(SubscribeToTaskRequest request,
                                StreamObserver<StreamResponse> responseObserver) {
                            requests.add(request);
                            stream.accept(responseObserver);
                        }
                    }, new ServerInterceptor() {
                        @Override
                        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                                Metadata headers, ServerCallHandler<ReqT, RespT> next) {
                            versions.add(String.valueOf(headers.get(VERSION_KEY)));
                            return next.startCall(call, headers);
                        }
                    })).build().start();
        }

        boolean awaitRequests(int count) throws InterruptedException {
            for (int i = 0; i < 100 && requests.size() < count; i++) {
                Thread.sleep(50);
            }
            return requests.size() >= count;
        }

        @Override
        public void close() throws Exception {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
