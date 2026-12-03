package org.a2aproject.sdk.client.transport.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.Server;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportCall;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.TransportResult;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.GetTaskRequest;
import org.a2aproject.sdk.grpc.SendMessageRequest;
import org.a2aproject.sdk.grpc.SendMessageResponse;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * P4-T08 C1-C4 (gRPC): the transport carries {@code current_generation} and an explicit webhook delivery version for
 * a selected 1.1 transport, and bounds a long-poll with the opening deadline it is given.
 */
@Timeout(30)
class GrpcLongPollTransportTest {

    // C1: current_generation on the wire

    @Test
    void getTaskDecodedAndTheLegacyReadSendCurrentGenerationIncludingZero() throws Exception {
        try (Peer peer = new Peer()) {
            GrpcTransport transport = transport(peer.card(), "1.1");

            TransportResult<Task> read = transport.getTaskDecoded(
                    new TaskQueryParams("task-1", null, null, 4L, null), null);
            transport.getTask(new TaskQueryParams("task-1", null, null, 0L, null), null);
            transport.getTaskDecoded(new TaskQueryParams("task-1"), null);

            assertEquals(5L, read.value().generation());
            assertTrue(peer.getRequests.get(0).hasCurrentGeneration());
            assertEquals(4L, peer.getRequests.get(0).getCurrentGeneration());
            assertTrue(peer.getRequests.get(1).hasCurrentGeneration(), "generation zero is a value, not an absent field");
            assertEquals(0L, peer.getRequests.get(1).getCurrentGeneration());
            assertFalse(peer.getRequests.get(2).hasCurrentGeneration());
            transport.close();
        }
    }

    @Test
    void getTaskAsyncSendsCurrentGenerationAndAnOmittedValueStaysOmitted() throws Exception {
        try (Peer peer = new Peer()) {
            GrpcTransport transport = transport(peer.card(), "1.1");

            transport.getTaskAsync(new TaskQueryParams("task-1", 2, null, 0L, 3), SpiCallOptions.defaults(), null)
                    .result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            transport.getTaskAsync(new TaskQueryParams("task-1"), SpiCallOptions.defaults(), null)
                    .result().toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertTrue(peer.getRequests.get(0).hasCurrentGeneration());
            assertEquals(0L, peer.getRequests.get(0).getCurrentGeneration());
            assertFalse(peer.getRequests.get(1).hasCurrentGeneration());
            transport.close();
        }
    }

    @Test
    void selectedOneZeroStillRejectsCurrentGenerationLocallyBeforeAnyRequest() throws Exception {
        try (Peer peer = new Peer()) {
            GrpcTransport transport = transport(peer.card(), "1.0");

            assertThrows(UnsupportedOperationException.class, () -> transport.getTask(
                    new TaskQueryParams("task-1", null, null, 4L, null), null));
            assertThrows(UnsupportedOperationException.class, () -> transport.getTaskDecoded(
                    new TaskQueryParams("task-1", null, null, 4L, null), null));
            assertThrows(UnsupportedOperationException.class, () -> transport.getTaskAsync(
                    new TaskQueryParams("task-1", null, null, 4L, null), SpiCallOptions.defaults(), null));
            assertEquals(0, peer.getRequests.size());
            transport.close();
        }
    }

    // C3: explicit delivery version on the wire (selected 1.1)

    @Test
    void anExplicitDeliveryVersionIsSentForCreateConfigAndRoundTripsFromTheAnswer() throws Exception {
        try (Peer peer = new Peer()) {
            GrpcTransport transport = transport(peer.card(), "1.1");

            TaskPushNotificationConfig created = transport.createTaskPushNotificationConfiguration(
                    new TaskPushNotificationConfig("cfg", "task-1", "https://example.com/hook", null, null, null,
                            "1.1"), null);

            assertEquals("1.1", peer.configRequests.get(0).getProtocolVersion());
            assertEquals("1.1", created.protocolVersion());
            transport.close();
        }
    }

    @Test
    void anExplicitDeliveryVersionInASendConfigurationIsSentForUnaryAndStreamingSend() throws Exception {
        try (Peer peer = new Peer()) {
            GrpcTransport transport = transport(peer.card(), "1.1");
            SendInputParams input = versionedInput();

            transport.sendInput(input, SpiCallOptions.defaults(), null).result().toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            TransportObservation streamed = transport.streamInput(input, SpiCallOptions.defaults(), null);
            streamed.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertEquals(1, peer.sendRequests.size());
            assertEquals(1, peer.streamRequests.size());
            for (SendMessageRequest sent : List.of(peer.sendRequests.get(0), peer.streamRequests.get(0))) {
                assertEquals("1.1", sent.getConfiguration().getTaskPushNotificationConfig().getProtocolVersion());
            }
            transport.close();
        }
    }

    @Test
    void selectedOneZeroRejectsInputLocallyBeforeAnyRequest() throws Exception {
        try (Peer peer = new Peer()) {
            GrpcTransport transport = transport(peer.card(), "1.0");

            assertThrows(UnsupportedOperationException.class,
                    () -> transport.sendInput(versionedInput(), SpiCallOptions.defaults(), null));
            assertThrows(UnsupportedOperationException.class,
                    () -> transport.streamInput(versionedInput(), SpiCallOptions.defaults(), null));
            assertEquals(0, peer.sendRequests.size() + peer.streamRequests.size());
            transport.close();
        }
    }

    // C4: the opening deadline bounds the long-poll

    @Test
    void aPollThatTheServerAnswersInsideTheDeadlineReturnsTheTask() throws Exception {
        try (Peer peer = new Peer()) {
            peer.replyDelayMillis = 250;
            GrpcTransport transport = transport(peer.card(), "1.1");

            TransportResult<Task> answered = transport.getTaskAsync(
                    new TaskQueryParams("task-1", null, null, 4L, null), deadline(Duration.ofSeconds(5)), null)
                    .result().toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertEquals(5L, answered.value().generation());
            transport.close();
        }
    }

    @Test
    void aPollThatOutlivesItsDeadlineFailsWithATypedErrorAndTheServerSeesTheCancel() throws Exception {
        try (Peer peer = new Peer()) {
            peer.replyDelayMillis = 3_000;
            GrpcTransport transport = transport(peer.card(), "1.1");
            long started = System.nanoTime();

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> transport.getTaskAsync(new TaskQueryParams("task-1", null, null, 4L, null),
                            deadline(Duration.ofMillis(300)), null).result().toCompletableFuture()
                            .get(10, TimeUnit.SECONDS));

            assertInstanceOf(A2AClientException.class, failure.getCause());
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 2_500,
                    "the local deadline must end the call before the peer answers");
            assertTrue(peer.cancelled.await(5, TimeUnit.SECONDS),
                    "expiry must cancel the RPC so the server sees the client go away");
            transport.close();
        }
    }

    @Test
    void aCancelledPollReleasesTheCallWithoutAnotherRequest() throws Exception {
        try (Peer peer = new Peer()) {
            peer.replyDelayMillis = 3_000;
            GrpcTransport transport = transport(peer.card(), "1.1");

            TransportCall<TransportResult<Task>> call = transport.getTaskAsync(
                    new TaskQueryParams("task-1", null, null, 4L, null), SpiCallOptions.longPoll(), null);
            assertTrue(peer.received.await(5, TimeUnit.SECONDS), "the poll must reach the server before it is cancelled");
            call.cancel();

            assertTrue(peer.cancelled.await(5, TimeUnit.SECONDS), "cancelling must propagate to the peer");
            assertThrows(ExecutionException.class, () -> call.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
            assertEquals(1, peer.getRequests.size());
            transport.close();
        }
    }

    private static SpiCallOptions deadline(Duration after) {
        return new SpiCallOptions(Instant.now().plus(after), SpiCallOptions.DEFAULT_MAX_BUFFERED_FRAMES,
                SpiCallOptions.DEFAULT_MAX_BUFFERED_BYTES);
    }

    private static SendInputParams versionedInput() {
        TaskPushNotificationConfig versioned = new TaskPushNotificationConfig(null, null, "https://example.com/hook",
                null, null, null, "1.1");
        Message message = Message.builder().messageId("m-1").taskId("task-1").role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart("hello"))).build();
        return SendInputParams.builder().message(message)
                .configuration(MessageSendConfiguration.builder().taskPushNotificationConfig(versioned).build())
                .build();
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

    private static final class Peer implements AutoCloseable {
        private final List<GetTaskRequest> getRequests = new CopyOnWriteArrayList<>();
        private final List<SendMessageRequest> sendRequests = new CopyOnWriteArrayList<>();
        private final List<SendMessageRequest> streamRequests = new CopyOnWriteArrayList<>();
        private final List<org.a2aproject.sdk.grpc.TaskPushNotificationConfig> configRequests =
                new CopyOnWriteArrayList<>();
        private final CountDownLatch received = new CountDownLatch(1);
        private final CountDownLatch cancelled = new CountDownLatch(1);
        private volatile long replyDelayMillis;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final Server server;

        Peer() throws Exception {
            server = NettyServerBuilder.forPort(0).executor(executor).addService(
                    new A2AServiceGrpc.A2AServiceImplBase() {
                        @Override
                        public void getTask(GetTaskRequest request,
                                StreamObserver<org.a2aproject.sdk.grpc.Task> out) {
                            getRequests.add(request);
                            ServerCallStreamObserver<org.a2aproject.sdk.grpc.Task> call =
                                    (ServerCallStreamObserver<org.a2aproject.sdk.grpc.Task>) out;
                            call.setOnCancelHandler(cancelled::countDown);
                            received.countDown();
                            long delay = replyDelayMillis;
                            if (delay > 0) {
                                try {
                                    Thread.sleep(delay);
                                } catch (InterruptedException interrupted) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            if (!call.isCancelled()) {
                                out.onNext(task(request.getId(), 5));
                                out.onCompleted();
                            }
                        }

                        @Override
                        public void sendMessage(SendMessageRequest request, StreamObserver<SendMessageResponse> out) {
                            sendRequests.add(request);
                            out.onNext(SendMessageResponse.newBuilder().setTask(task("task-1", 2)).build());
                            out.onCompleted();
                        }

                        @Override
                        public void sendStreamingMessage(SendMessageRequest request,
                                StreamObserver<StreamResponse> out) {
                            streamRequests.add(request);
                            out.onCompleted();
                        }

                        @Override
                        public void createTaskPushNotificationConfig(
                                org.a2aproject.sdk.grpc.TaskPushNotificationConfig request,
                                StreamObserver<org.a2aproject.sdk.grpc.TaskPushNotificationConfig> out) {
                            configRequests.add(request);
                            out.onNext(request);
                            out.onCompleted();
                        }
                    }).build().start();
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
            executor.shutdownNow();
        }
    }
}
