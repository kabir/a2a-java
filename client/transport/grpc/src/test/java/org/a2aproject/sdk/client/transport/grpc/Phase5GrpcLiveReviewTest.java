package org.a2aproject.sdk.client.transport.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportInput;
import org.a2aproject.sdk.client.transport.spi.TransportInputResult;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.StreamRequest;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.grpc.utils.ProtoUtils.ToProto;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(12)
class Phase5GrpcLiveReviewTest {
    @Test
    void openingDeadlineDoesNotEndAnAlreadyReadyCall() throws Exception {
        CountDownLatch inputSeen = new CountDownLatch(1);
        Server server = NettyServerBuilder.forPort(0).addService(new A2AServiceGrpc.A2AServiceImplBase() {
            @Override
            public StreamObserver<StreamRequest> sendLiveMessage(StreamObserver<StreamResponse> response) {
                return new StreamObserver<>() {
                    @Override
                    public void onNext(StreamRequest frame) {
                        if (frame.hasSubscribe()) {
                            response.onNext(StreamResponse.newBuilder()
                                    .setTask(org.a2aproject.sdk.grpc.Task.newBuilder()
                                            .setId("task").setContextId("context").setGeneration(1)
                                            .setStatus(org.a2aproject.sdk.grpc.TaskStatus.newBuilder()
                                                    .setState(org.a2aproject.sdk.grpc.TaskState.TASK_STATE_WORKING)))
                                    .build());
                        } else {
                            inputSeen.countDown();
                        }
                    }

                    @Override
                    public void onError(Throwable failure) {
                    }

                    @Override
                    public void onCompleted() {
                    }
                };
            }
        }).build().start();
        AgentInterface descriptor = new AgentInterface("GRPC", "localhost:" + server.getPort(), null, "1.1");
        AgentCard card = AgentCard.builder().name("review").description("review").version("test")
                .supportedInterfaces(List.of(descriptor))
                .capabilities(AgentCapabilities.builder().streaming(true).build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of()).build();
        var config = new GrpcTransportConfigBuilder()
                .managedChannel(GrpcManagedChannelOptions.builder().usePlaintext().build())
                .enableLiveFixture().build();
        GrpcTransport transport = new GrpcTransportProvider().create(config, card, descriptor);
        try {
            Instant openingDeadline = Instant.now().plusSeconds(2);
            TransportLiveSession session = transport.openLive(
                    LiveOpenParams.subscribe(new ObserveTaskParams("task", null, null)),
                    new SpiCallOptions(openingDeadline, 10, 1024 * 1024), null);
            try {
                session.observation().ready().toCompletableFuture().get(2, TimeUnit.SECONDS);
                Thread.sleep(Math.max(1, Duration.between(Instant.now(), openingDeadline).toMillis() + 400));
                assertFalse(session.observation().completion().toCompletableFuture().isDone(),
                        "an already-open duplex observation must survive its opening deadline");
                session.submitInput(input(), SpiCallOptions.defaults(), null);
                assertTrue(inputSeen.await(2, TimeUnit.SECONDS));
            } finally {
                session.close();
            }
        } finally {
            transport.close();
            server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void settledPreparedInputIsRemovedWhileTheCallStaysUnwritable() throws Exception {
        AtomicBoolean ready = new AtomicBoolean();
        AtomicInteger sent = new AtomicInteger();
        AtomicBoolean eof = new AtomicBoolean();
        AtomicReference<ClientCall.Listener<?>> listenerRef = new AtomicReference<>();
        Channel channel = new Channel() {
            @Override
            public String authority() {
                return "test";
            }

            @Override
            public <ReqT, RespT> ClientCall<ReqT, RespT> newCall(MethodDescriptor<ReqT, RespT> method,
                    CallOptions options) {
                return new ClientCall<>() {
                    @Override
                    public void start(Listener<RespT> listener, Metadata headers) {
                        listenerRef.set(listener);
                        listener.onHeaders(new Metadata());
                    }

                    @Override
                    public void request(int count) {
                    }

                    @Override
                    public void cancel(String reason, Throwable cause) {
                    }

                    @Override
                    public void halfClose() {
                        eof.set(true);
                    }

                    @Override
                    public void sendMessage(ReqT request) {
                        sent.incrementAndGet();
                    }

                    @Override
                    public boolean isReady() {
                        return sent.get() == 0 || ready.get();
                    }
                };
            }
        };
        var opener = ToProto.streamRequest(new org.a2aproject.sdk.spec.StreamRequest("",
                new org.a2aproject.sdk.spec.StreamRequest.Subscribe(new ObserveTaskParams("task", null, null))));
        var session = new GrpcLiveSession(A2AServiceGrpc.newStub(channel), opener, SpiCallOptions.defaults(),
                "", Map.of(), Map.of(), ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet());
        try {
            session.start();
            var activeField = GrpcLiveSession.class.getDeclaredField("activeWrites");
            var writesField = GrpcLiveSession.class.getDeclaredField("writes");
            activeField.setAccessible(true);
            writesField.setAccessible(true);
            var active = (Collection<?>) activeField.get(session);
            for (int i = 0; i < 50; i++) {
                var input = TransportInput.prepare("review-" + i,
                        recorder -> recorder.record(TransportInput.DispatchDecision.PERMITTED, null));
                session.submitPreparedInput(input(), SpiCallOptions.defaults(), null, Duration.ofSeconds(2), input);
                if (i % 2 == 0) {
                    input.cancel();
                } else {
                    input.seal(TransportInput.DispatchDecision.DEADLINE_EXPIRED, new TimeoutException());
                }
                assertEquals(TransportInputResult.Kind.NOT_SENT,
                        input.result().toCompletableFuture().get(2, TimeUnit.SECONDS).kind());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!active.isEmpty() && System.nanoTime() < deadline) {
                    Thread.sleep(5);
                }
                assertTrue(active.isEmpty());
                assertTrue(((Collection<?>) writesField.get(session)).isEmpty());
            }
            assertEquals(1, sent.get(), "denied inputs emit no frames");
            var admitted = TransportInput.prepare("valid",
                    recorder -> recorder.record(TransportInput.DispatchDecision.PERMITTED, null));
            session.submitPreparedInput(input(), SpiCallOptions.defaults(), null, Duration.ofSeconds(2), admitted);
            var halfClose = session.halfCloseInput();
            assertFalse(eof.get());
            ready.set(true);
            listenerRef.get().onReady();
            halfClose.toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertEquals(2, sent.get(), "one admitted frame follows the opener");
            assertTrue(eof.get());
        } finally {
            session.close();
        }
    }

    private static SendInputParams input() {
        var message = Message.builder().messageId("review-input").taskId("task").contextId("context")
                .role(Message.Role.ROLE_USER).parts(new TextPart("review")).build();
        return SendInputParams.from(new MessageSendParams(message, null, null));
    }
}
