package org.a2aproject.sdk.client.transport.grpc;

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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.grpc.SubscribeToTaskRequest;
import org.a2aproject.sdk.grpc.utils.ProtoUtils.ToProto;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Controlled gRPC peer evidence for the no-cursor {@code observe} companion added in P3-T19, including peers a
 * correct server must never emulate (generation zero, equal consecutive generations). The peer is not a substitute for
 * the real server path; see {@code Phase3GrpcMutationTest}. The transport reports frames faithfully; the reducer and
 * the Client-owned reliability registry (client/base) are what judge and taint them.
 */
@Timeout(20)
class Phase3ClientGenerationTest {

    private final java.util.concurrent.atomic.AtomicInteger terminals = new java.util.concurrent.atomic.AtomicInteger();

    private static final Metadata.Key<String> VERSION_KEY = Metadata.Key.of("a2a-version",
            Metadata.ASCII_STRING_MARSHALLER);

    @Test
    void observeWithoutCursorSendsSubscribeToTaskAndDeliversKnownFramesOverOneStream() throws Exception {
        try (Peer peer = new Peer()) {
            peer.script = out -> {
                out.onNext(StreamResponse.newBuilder().setTask(task("task-observe", 1)).build());
                out.onNext(status("task-observe", 2));
                out.onCompleted();
            };
            GrpcTransport selected = transport(peer.card(), "1.1");
            List<TransportFrame> frames = new CopyOnWriteArrayList<>();
            TransportObservation observation = selected.observe(new ObserveTaskParams("task-observe", null, null),
                    SpiCallOptions.defaults(), null);
            assertTrue(collect(observation, frames).await(5, TimeUnit.SECONDS));

            assertEquals(TransportEnd.Kind.COMPLETED,
                    observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
            assertEquals(2, frames.size());
            assertInstanceOf(Task.class, frames.get(0).event());
            assertInstanceOf(TaskStatusUpdateEvent.class, frames.get(1).event());
            assertEquals(1, peer.requests.size(), "one observation is exactly one request");
            SubscribeToTaskRequest sent = peer.requests.get(0);
            assertEquals("task-observe", sent.getId());
            assertFalse(sent.hasLastSeenGeneration(), "A no-cursor observation must not send a generation cursor");
            assertEquals("tenant-default", sent.getTenant());
            assertEquals(List.of("1.1"), peer.versions);
            Thread.sleep(100);
            assertEquals(1, terminals.get(), "exactly one terminal signal per observation");
            selected.close();
        }
    }

    @Test
    void observeKeepsAnUnknownFrameAsSkippedEvidenceBetweenKnownFrames() throws Exception {
        try (Peer peer = new Peer()) {
            peer.script = out -> {
                out.onNext(StreamResponse.newBuilder().setTask(task("task-unknown", 1)).build());
                out.onNext(StreamResponse.newBuilder().setUnknownFields(UnknownFieldSet.newBuilder().addField(100,
                        UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.copyFromUtf8("future"))
                                .build()).build()).build());
                out.onNext(status("task-unknown", 2));
                out.onCompleted();
            };
            GrpcTransport selected = transport(peer.card(), "1.1");
            List<TransportFrame> frames = new CopyOnWriteArrayList<>();
            TransportObservation observation = selected.observe(new ObserveTaskParams("task-unknown", null, null),
                    SpiCallOptions.defaults(), null);
            assertTrue(collect(observation, frames).await(5, TimeUnit.SECONDS));

            assertEquals(3, frames.size());
            assertInstanceOf(Task.class, frames.get(0).event());
            assertTrue(frames.get(1).unknownSkipped());
            assertNull(frames.get(1).event(), "an unknown variant is skipped evidence, never a fabricated event");
            assertInstanceOf(TaskStatusUpdateEvent.class, frames.get(2).event());
            selected.close();
        }
    }

    @Test
    void observeUsesTheRequestTenantWhenSupplied() throws Exception {
        try (Peer peer = new Peer()) {
            peer.script = StreamObserver::onCompleted;
            GrpcTransport selected = transport(peer.card(), "1.1");
            TransportObservation observation = selected.observe(new ObserveTaskParams("task-tenant", null, "tenant-a"),
                    SpiCallOptions.defaults(), null);
            assertTrue(collect(observation, new CopyOnWriteArrayList<>()).await(5, TimeUnit.SECONDS));

            assertEquals("tenant-a", peer.requests.get(0).getTenant());
            selected.close();
        }
    }

    @Test
    void invalidGenerationPeersAreReportedFaithfullyForTheReducerToTaint() throws Exception {
        // A correct server never sends generation zero or equal consecutive generations; the transport must not
        // normalise them away, because the Client-owned reliability registry needs to see them.
        try (Peer peer = new Peer()) {
            peer.script = out -> {
                out.onNext(StreamResponse.newBuilder().setTask(task("task-bad", 0)).build());
                out.onNext(ToProto.streamResponse(messageUpdate("task-bad", 2, "m2")));
                out.onNext(ToProto.streamResponse(messageUpdate("task-bad", 2, "m3")));
                out.onCompleted();
            };
            GrpcTransport selected = transport(peer.card(), "1.1");
            List<TransportFrame> frames = new CopyOnWriteArrayList<>();
            TransportObservation observation = selected.observe(new ObserveTaskParams("task-bad", null, null),
                    SpiCallOptions.defaults(), null);
            assertTrue(collect(observation, frames).await(5, TimeUnit.SECONDS));

            assertEquals(3, frames.size());
            assertEquals(0L, ((Task) frames.get(0).event()).generation());
            TaskMessageUpdateEvent first = assertInstanceOf(TaskMessageUpdateEvent.class, frames.get(1).event());
            TaskMessageUpdateEvent second = assertInstanceOf(TaskMessageUpdateEvent.class, frames.get(2).event());
            assertEquals(first.generation(), second.generation());
            selected.close();
        }
    }

    @Test
    void generationsAboveIntRangeAreReportedUnchanged() throws Exception {
        long big = 5_000_000_000L;
        try (Peer peer = new Peer()) {
            peer.script = out -> {
                out.onNext(StreamResponse.newBuilder().setTask(task("task-long", big)).build());
                out.onNext(status("task-long", big + 1));
                out.onNext(ToProto.streamResponse(messageUpdate("task-long", big + 2, "m-long")));
                out.onCompleted();
            };
            GrpcTransport selected = transport(peer.card(), "1.1");
            List<TransportFrame> frames = new CopyOnWriteArrayList<>();
            TransportObservation observation = selected.observe(new ObserveTaskParams("task-long", null, null),
                    SpiCallOptions.defaults(), null);
            assertTrue(collect(observation, frames).await(5, TimeUnit.SECONDS));

            assertEquals(3, frames.size());
            assertEquals(big, ((Task) frames.get(0).event()).generation());
            assertEquals(big + 1, ((TaskStatusUpdateEvent) frames.get(1).event()).generation());
            assertEquals(big + 2, ((TaskMessageUpdateEvent) frames.get(2).event()).generation());
            selected.close();
        }
    }

    @Test
    void streamErrorEnvelopeFailsTheObservationWithItsTypedError() throws Exception {
        try (Peer peer = new Peer()) {
            peer.script = out -> {
                ErrorInfo errorInfo = ErrorInfo.newBuilder().setReason("TASK_NOT_FOUND")
                        .setDomain("a2a-protocol.org").build();
                com.google.rpc.Status rpcStatus = com.google.rpc.Status.newBuilder()
                        .setCode(Status.Code.NOT_FOUND.value()).setMessage("Task not found")
                        .addDetails(Any.pack(errorInfo)).build();
                out.onError(StatusProto.toStatusRuntimeException(rpcStatus));
            };
            GrpcTransport selected = transport(peer.card(), "1.1");
            List<TransportFrame> frames = new CopyOnWriteArrayList<>();
            TransportObservation observation = selected.observe(new ObserveTaskParams("missing", null, null),
                    SpiCallOptions.defaults(), null);
            assertTrue(collect(observation, frames).await(5, TimeUnit.SECONDS));

            TransportEnd end = observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(TransportEnd.Kind.FAILED, end.kind());
            assertTrue(hasCause(end.cause(), TaskNotFoundError.class), () -> "typed error expected: " + end.cause());
            assertTrue(frames.isEmpty());
            Thread.sleep(100);
            assertEquals(1, terminals.get(), "exactly one terminal signal per observation");
            selected.close();
        }
    }

    @Test
    void cancellingAHeldOpenObservationClosesItWithoutAnotherRequest() throws Exception {
        try (Peer peer = new Peer()) {
            peer.script = out -> {
                ((ServerCallStreamObserver<StreamResponse>) out).setOnCancelHandler(peer.cancelled::countDown);
                peer.opened.countDown();
            };
            GrpcTransport selected = transport(peer.card(), "1.1");
            TransportObservation observation = selected.observe(new ObserveTaskParams("task-held", null, null),
                    SpiCallOptions.defaults(), null);
            collect(observation, new CopyOnWriteArrayList<>());
            assertTrue(peer.opened.await(5, TimeUnit.SECONDS), "the peer must have opened the stream");

            observation.cancel();

            TransportEnd end = observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(TransportEnd.Kind.CANCELLED, end.kind());
            assertTrue(peer.cancelled.await(5, TimeUnit.SECONDS), "cancelling must propagate to the peer");
            assertEquals(1, peer.requests.size(), "cancellation must not resend or open a second stream");
            selected.close();
        }
    }

    @Test
    void closingTheOwningTransportCancelsAHeldObservation() throws Exception {
        try (Peer peer = new Peer()) {
            peer.script = out -> {
                ((ServerCallStreamObserver<StreamResponse>) out).setOnCancelHandler(peer.cancelled::countDown);
                peer.opened.countDown();
            };
            GrpcTransport selected = transport(peer.card(), "1.1");
            TransportObservation observation = selected.observe(new ObserveTaskParams("task-close", null, null),
                    SpiCallOptions.defaults(), null);
            collect(observation, new CopyOnWriteArrayList<>());
            assertTrue(peer.opened.await(5, TimeUnit.SECONDS));

            selected.close();

            assertEquals(TransportEnd.Kind.CANCELLED,
                    observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
            assertTrue(peer.cancelled.await(5, TimeUnit.SECONDS));
            assertEquals(1, peer.requests.size());
        }
    }

    @Test
    void observeWithCursorSendsTheCursorIncludingZero() throws Exception {
        try (Peer peer = new Peer()) {
            peer.script = StreamObserver::onCompleted;
            GrpcTransport selected = transport(peer.card(), "1.1");
            for (long cursor : new long[] {4L, 0L}) {
                TransportObservation observation = selected.observe(new ObserveTaskParams("task-cursor", cursor, null),
                        SpiCallOptions.defaults(), null);
                assertTrue(collect(observation, new CopyOnWriteArrayList<>()).await(5, TimeUnit.SECONDS));
            }
            assertEquals(2, peer.requests.size());
            assertTrue(peer.requests.get(0).hasLastSeenGeneration());
            assertEquals(4L, peer.requests.get(0).getLastSeenGeneration());
            assertTrue(peer.requests.get(1).hasLastSeenGeneration(), "a cursor of 0 is a cursor, not an absent field");
            assertEquals(0L, peer.requests.get(1).getLastSeenGeneration());
            selected.close();
        }
    }

    @Test
    void selectedOneZeroObserveIsUnsupportedBeforeAnyRequest() throws Exception {
        try (Peer peer = new Peer()) {
            GrpcTransport selected = transport(peer.card(), "1.0");
            assertThrows(UnsupportedOperationException.class, () -> selected.observe(
                    new ObserveTaskParams("task-legacy", null, null), SpiCallOptions.defaults(), null));
            assertEquals(0, peer.requests.size());
            selected.close();
        }
    }

    private static boolean hasCause(Throwable failure, Class<? extends Throwable> type) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private CountDownLatch collect(TransportObservation observation, List<TransportFrame> frames) {
        CountDownLatch completed = new CountDownLatch(1);
        observation.frames().subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(TransportFrame frame) { frames.add(frame); }
            @Override public void onError(Throwable failure) { terminals.incrementAndGet(); completed.countDown(); }
            @Override public void onComplete() { terminals.incrementAndGet(); completed.countDown(); }
        });
        return completed;
    }

    private static GrpcTransport transport(AgentCard card, String protocolVersion) {
        GrpcTransportConfig config = new GrpcTransportConfigBuilder().managedChannel(
                GrpcManagedChannelOptions.builder().usePlaintext().build()).build();
        AgentInterface selected = card.supportedInterfaces().stream()
                .filter(agentInterface -> protocolVersion.equals(agentInterface.protocolVersion()))
                .findFirst().orElseThrow();
        return new GrpcTransportProvider().create(config, card, selected);
    }

    private static org.a2aproject.sdk.grpc.Task task(String id, long generation) {
        return org.a2aproject.sdk.grpc.Task.newBuilder().setId(id).setContextId("context-" + id)
                .setStatus(org.a2aproject.sdk.grpc.TaskStatus.newBuilder()
                        .setState(org.a2aproject.sdk.grpc.TaskState.TASK_STATE_WORKING))
                .setGeneration(generation).build();
    }

    private static StreamResponse status(String taskId, long generation) {
        return StreamResponse.newBuilder().setStatusUpdate(
                org.a2aproject.sdk.grpc.TaskStatusUpdateEvent.newBuilder().setTaskId(taskId)
                        .setContextId("context-" + taskId).setGeneration(generation)
                        .setStatus(org.a2aproject.sdk.grpc.TaskStatus.newBuilder()
                                .setState(org.a2aproject.sdk.grpc.TaskState.TASK_STATE_WORKING)))
                .build();
    }

    private static TaskMessageUpdateEvent messageUpdate(String taskId, long generation, String messageId) {
        Message message = Message.builder().messageId(messageId).taskId(taskId).contextId("context-" + taskId)
                .role(Message.Role.ROLE_AGENT).parts(List.of(new TextPart("payload-" + messageId))).build();
        return new TaskMessageUpdateEvent(taskId, "context-" + taskId, message, null, generation);
    }

    private static final class Peer implements AutoCloseable {
        private final List<SubscribeToTaskRequest> requests = new CopyOnWriteArrayList<>();
        private final List<String> versions = new CopyOnWriteArrayList<>();
        private final CountDownLatch opened = new CountDownLatch(1);
        private final CountDownLatch cancelled = new CountDownLatch(1);
        private volatile Consumer<StreamObserver<StreamResponse>> script = StreamObserver::onCompleted;
        private final Server server;

        Peer() throws Exception {
            server = NettyServerBuilder.forPort(0).directExecutor().addService(ServerInterceptors.intercept(
                    new A2AServiceGrpc.A2AServiceImplBase() {
                        @Override
                        public void subscribeToTask(SubscribeToTaskRequest request,
                                StreamObserver<StreamResponse> responseObserver) {
                            requests.add(request);
                            script.accept(responseObserver);
                        }
                    }, new ServerInterceptor() {
                        @Override
                        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                                Metadata headers, ServerCallHandler<ReqT, RespT> next) {
                            versions.add(headers.get(VERSION_KEY));
                            return next.startCall(call, headers);
                        }
                    })).build().start();
        }

        AgentCard card() {
            String endpoint = "http://localhost:" + server.getPort();
            return AgentCard.builder().name("grpc-peer").description("controlled gRPC peer").version("1")
                    .supportedInterfaces(List.of(new AgentInterface("GRPC", endpoint, "tenant-default", "1.0"),
                            new AgentInterface("GRPC", endpoint, "tenant-default", "1.1")))
                    .capabilities(AgentCapabilities.builder().streaming(true).userArtifacts(true).build())
                    .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of()).build();
        }

        @Override
        public void close() throws Exception {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
