package org.a2aproject.sdk.client.transport.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientStreamTracer;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerStreamTracer;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.GetTaskPushNotificationConfigRequest;
import org.a2aproject.sdk.grpc.SendMessageRequest;
import org.a2aproject.sdk.grpc.StreamRequest;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.grpc.utils.ProtoUtils.ToProto;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportInput;
import org.a2aproject.sdk.client.transport.spi.TransportInputResult;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallInterceptor;
import org.a2aproject.sdk.client.transport.spi.interceptors.PayloadAndHeaders;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** SDK-owned channels validate authentication metadata before server ingress. */
@Timeout(10)
class GrpcChannelMetadataTest {
    private static final Metadata.Key<String> VERSION = Metadata.Key.of("a2a-version", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> AUTHORIZATION = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> TRACE = Metadata.Key.of("x-live-trace", Metadata.ASCII_STRING_MARSHALLER);
    private static final String AUTH_VALUE = "Basic live-fixture-auth";
    private static final Message MESSAGE = Message.builder().messageId("channel-metadata-message")
            .role(Message.Role.ROLE_USER).parts(new TextPart("test")).build();
    private static final AgentCard CARD = AgentCard.builder().name("test").description("test").version("1")
            .supportedInterfaces(List.of(new AgentInterface("GRPC", "localhost", null, "1.0"),
                    new AgentInterface("GRPC", "localhost", null, "1.1")))
            .capabilities(AgentCapabilities.builder().streaming(true).pushNotifications(true).build())
            .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of()).build();

    @Test
    void liveFixtureFreezesMetadataRejectsContextConflictAndKeepsChannelUsable() throws Exception {
        try (Fixture fixture = fixture()) {
            AgentCard card = fixture.card();
            AgentInterface unsupported = card.supportedInterfaces().get(0);
            GrpcTransport disabled = GrpcTransport.forInterface(fixture.channel(), card, unsupported, null, true);
            try {
                assertThrows(UnsupportedOperationException.class, () -> disabled.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams("metadata-task", null, null)),
                        SpiCallOptions.defaults(), null));
                assertEquals(0, fixture.liveCalls().get(), "unsupported selection must fail before RPC startup");
            } finally {
                disabled.close();
            }
        }

        try (Fixture fixture = fixture("1.1")) {
            AgentCard card = fixture.card();
            AgentInterface selected = card.supportedInterfaces().get(1);
            AtomicInteger interceptorPasses = new AtomicInteger();
            ClientCallInterceptor interceptor = new ClientCallInterceptor() {
                @Override
                public PayloadAndHeaders intercept(String method, Object payload, Map<String, String> headers,
                        AgentCard agentCard, ClientCallContext context, String tenant) {
                    if (!"SendLiveMessage".equals(method)) {
                        return new PayloadAndHeaders(payload, headers);
                    }
                    interceptorPasses.incrementAndGet();
                    Map<String, String> updated = new java.util.HashMap<>(headers);
                    updated.put("x-live-trace", "trace-frozen");
                    return new PayloadAndHeaders(payload, updated);
                }
            };
            GrpcTransport transport = GrpcTransport.forInterface(fixture.channel(), card, selected,
                    List.of(interceptor), true);
            TransportLiveSession live = transport.openLive(
                    LiveOpenParams.subscribe(new ObserveTaskParams("metadata-task", 7L, "tenant-live")),
                    SpiCallOptions.defaults(), null);
            try {
                live.observation().ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(fixture.liveRequestSeen().await(5, TimeUnit.SECONDS));
                StreamRequest opener = fixture.liveRequest().get();
                assertNotNull(opener);
                assertEquals("tenant-live", opener.getTenant());
                assertEquals("tenant-live", opener.getSubscribe().getTenant());
                assertEquals(List.of("1.1"), fixture.versions().get());
                assertEquals(AUTH_VALUE, fixture.authorization().get());
                assertEquals("trace-frozen", fixture.trace().get());
                assertEquals(1, interceptorPasses.get(), "the opener interceptors run once for the call");

                Message later = Message.builder(MESSAGE).messageId("live-context-input")
                        .taskId("metadata-task").contextId("metadata-context").build();
                TransportInput conflict = live.submitInput(SendInputParams.from(new MessageSendParams(later, null, null)),
                        SpiCallOptions.defaults(), new ClientCallContext(Map.of(), Map.of("x-unpinned-wire", "conflict")));
                TransportInputResult rejected = conflict.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(TransportInputResult.Kind.NOT_SENT, rejected.kind());
                assertEquals(1, fixture.liveFrames().get(), "a conflicting input writes no frame");

                TransportInput accepted = live.submitInput(SendInputParams.from(new MessageSendParams(later, null, null)),
                        SpiCallOptions.defaults(), null);
                assertTrue(fixture.liveInputSeen().await(5, TimeUnit.SECONDS), "the valid input reaches the same call");
                assertEquals(2, fixture.liveFrames().get());
                assertEquals(1, interceptorPasses.get(), "subsequent inputs use the frozen call context");
                live.close();
                assertEquals(TransportInputResult.Kind.INDETERMINATE,
                        accepted.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
            } finally {
                live.close();
            }

            // A session owns only its call; cleanup leaves the transport channel available to ordinary RPCs.
            transport.getTaskPushNotificationConfiguration(new GetTaskPushNotificationConfigParams("task"), null);
            assertEquals(2, fixture.ingress().get());
            assertEquals(1, fixture.liveCalls().get());
        }
    }

    @Test
    void liveOpenerInterceptorMayAddArtifactsWhileKeepingMessageIdentity() throws Exception {
        try (Fixture fixture = fixture("1.1")) {
            AgentCard card = fixture.card();
            AtomicInteger intercepts = new AtomicInteger();
            ClientCallInterceptor appendArtifact = new ClientCallInterceptor() {
                @Override
                public PayloadAndHeaders intercept(String method, Object payload, Map<String, String> headers,
                        AgentCard agentCard, ClientCallContext context, String tenant) {
                    intercepts.incrementAndGet();
                    StreamRequest request = (StreamRequest) payload;
                    var update = org.a2aproject.sdk.grpc.TaskArtifactUpdateEvent.newBuilder()
                            .setTaskId("metadata-task").setContextId("metadata-context")
                            .setArtifact(org.a2aproject.sdk.grpc.Artifact.newBuilder().setArtifactId("artifact")
                                    .addParts(org.a2aproject.sdk.grpc.Part.newBuilder().setText("test")));
                    return new PayloadAndHeaders(request.toBuilder()
                            .setSendMessage(request.getSendMessage().toBuilder().addArtifactUpdates(update)).build(), headers);
                }
            };
            GrpcTransport transport = GrpcTransport.forInterface(fixture.channel(), card,
                    card.supportedInterfaces().get(1), List.of(appendArtifact), true);
            try {
                Message opener = Message.builder(MESSAGE).taskId("metadata-task").contextId("metadata-context").build();
                TransportLiveSession session = transport.openLive(
                        LiveOpenParams.sendInput(SendInputParams.from(new MessageSendParams(opener, null, null))),
                        SpiCallOptions.defaults(), null);
                try {
                    assertTrue(fixture.liveInputSeen().await(5, TimeUnit.SECONDS),
                            "the rewritten mixed opening batch reaches the peer");
                    StreamRequest request = fixture.liveRequest().get();
                    assertEquals("metadata-task", request.getSendMessage().getMessage().getTaskId());
                    assertEquals(1, request.getSendMessage().getArtifactUpdatesCount(),
                            "a mixed opening batch is a supported opener shape and reaches the peer");
                    assertEquals(1, intercepts.get());
                } finally {
                    session.close();
                }
            } finally {
                transport.close();
            }
        }
    }

    @Test
    void conflictingAuthenticationVersionRejectsUnaryBeforeServerIngress() throws Exception {
        for (String selected : List.of("1.0", "1.1")) {
            try (Fixture fixture = fixture(selected.equals("1.0") ? "1.1" : "1.0")) {
                GrpcTransport transport = new GrpcTransport(fixture.channel(), fixture.card(), selected);
                assertThrows(A2AClientException.class, () -> transport.getTaskPushNotificationConfiguration(new GetTaskPushNotificationConfigParams("task"), null));
                assertEquals(0, fixture.ingress().get());
                assertEquals(0, fixture.streams().get());
            }
        }
    }

    @Test
    void identicalAuthenticationVersionsNormalizeBeforeUnaryServerIngress() throws Exception {
        for (String selected : List.of("1.0", "1.1")) {
            try (Fixture fixture = fixture(selected, selected)) {
                new GrpcTransport(fixture.channel(), fixture.card(), selected)
                        .getTaskPushNotificationConfiguration(new GetTaskPushNotificationConfigParams("task"), null);
                assertEquals(1, fixture.ingress().get());
                assertEquals(1, fixture.streams().get());
                assertEquals(List.of(selected), fixture.versions().get());
            }
        }
    }

    @Test
    void conflictingAuthenticationVersionRejectsStreamingBeforeServerIngress() throws Exception {
        for (String selected : List.of("1.0", "1.1")) {
            try (Fixture fixture = fixture(selected.equals("1.0") ? "1.1" : "1.0")) {
                CountDownLatch result = new CountDownLatch(1);
                AtomicReference<Throwable> failure = new AtomicReference<>();
                AtomicInteger events = new AtomicInteger();
                GrpcTransport transport = new GrpcTransport(fixture.channel(), fixture.card(), selected);
                try {
                    transport.sendMessageStreaming(
                            new MessageSendParams(MESSAGE, null, null), event -> {
                                events.incrementAndGet();
                                result.countDown();
                            }, error -> {
                                failure.set(error);
                                result.countDown();
                            }, null);
                } catch (A2AClientException error) {
                    failure.set(error);
                    result.countDown();
                }
                assertTrue(result.await(5, TimeUnit.SECONDS));
                assertNotNull(failure.get());
                assertEquals(0, events.get());
                assertEquals(0, fixture.ingress().get());
                assertEquals(0, fixture.streams().get());
            }
        }
    }

    @Test
    void identicalAuthenticationVersionsNormalizeBeforeStreamingServerIngress() throws Exception {
        for (String selected : List.of("1.0", "1.1")) {
            try (Fixture fixture = fixture(selected, selected)) {
                CountDownLatch result = new CountDownLatch(1);
                AtomicReference<Throwable> failure = new AtomicReference<>();
                new GrpcTransport(fixture.channel(), fixture.card(), selected).sendMessageStreaming(
                        new MessageSendParams(MESSAGE, null, null), event -> result.countDown(), error -> {
                            failure.set(error);
                            result.countDown();
                        }, null);
                assertTrue(result.await(5, TimeUnit.SECONDS));
                assertNull(failure.get());
                assertEquals(1, fixture.ingress().get());
                assertEquals(1, fixture.streams().get());
                assertEquals(List.of(selected), fixture.versions().get());
            }
        }
    }

    @Test
    void opaqueLateTracerChannelIsRejectedAtAdmissionBeforeServerIngress() throws Exception {
        ClientInterceptor lateTracer = new ClientInterceptor() {
            @Override
            public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> method,
                    CallOptions options, Channel next) {
                return next.newCall(method, options.withStreamTracerFactory(new ClientStreamTracer.Factory() {
                    @Override
                    public ClientStreamTracer newClientStreamTracer(ClientStreamTracer.StreamInfo info, Metadata headers) {
                        headers.put(VERSION, "1.0");
                        return new ClientStreamTracer() { };
                    }
                }));
            }
        };
        try (Fixture fixture = fixture()) {
            ManagedChannel opaque = NettyChannelBuilder.forTarget(fixture.endpoint()).usePlaintext()
                    .intercept(lateTracer).build();
            try {
                A2AClientException error = assertThrows(A2AClientException.class,
                        () -> new GrpcTransport(opaque, fixture.card(), "1.1"));
                assertTrue(error.getMessage().contains("Opaque gRPC channels"), error.getMessage());
            } finally {
                opaque.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
            assertEquals(0, fixture.streams().get());
            assertEquals(0, fixture.ingress().get());
        }
    }

    private static Fixture fixture(String... injectedVersions) throws Exception {
        Map<String, String> authentication = new java.util.HashMap<>();
        authentication.put("authorization", AUTH_VALUE);
        switch (injectedVersions.length) {
            case 0 -> { }
            case 1 -> authentication.put("a2a-version", injectedVersions[0]);
            case 2 -> {
                authentication.put("a2a-version", injectedVersions[0]);
                authentication.put("A2A-Version", injectedVersions[1]);
            }
            default -> throw new IllegalArgumentException("At most two case variants are required");
        }
        AtomicInteger ingress = new AtomicInteger();
        AtomicInteger streams = new AtomicInteger();
        AtomicReference<List<String>> versions = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> trace = new AtomicReference<>();
        AtomicReference<StreamRequest> liveRequest = new AtomicReference<>();
        AtomicInteger liveCalls = new AtomicInteger();
        AtomicInteger liveFrames = new AtomicInteger();
        CountDownLatch liveRequestSeen = new CountDownLatch(1);
        CountDownLatch liveInputSeen = new CountDownLatch(1);
        Server server = NettyServerBuilder.forPort(0).directExecutor()
                .addStreamTracerFactory(new ServerStreamTracer.Factory() {
                    @Override
                    public ServerStreamTracer newServerStreamTracer(String method, Metadata headers) {
                        streams.incrementAndGet();
                        return new ServerStreamTracer() { };
                    }
                })
                .addService(ServerInterceptors.intercept(new A2AServiceGrpc.A2AServiceImplBase() {
                    @Override
                    public void getTaskPushNotificationConfig(GetTaskPushNotificationConfigRequest request,
                            StreamObserver<org.a2aproject.sdk.grpc.TaskPushNotificationConfig> response) {
                        response.onNext(org.a2aproject.sdk.grpc.TaskPushNotificationConfig.newBuilder()
                                .setTaskId(request.getTaskId()).setId("config").setUrl("https://callback.test").build());
                        response.onCompleted();
                    }

                    @Override
                    public void sendStreamingMessage(SendMessageRequest request, StreamObserver<StreamResponse> response) {
                        response.onNext(StreamResponse.newBuilder().setMessage(ToProto.message(MESSAGE)).build());
                        response.onCompleted();
                    }

                    @Override
                    public StreamObserver<StreamRequest> sendLiveMessage(StreamObserver<StreamResponse> response) {
                        liveCalls.incrementAndGet();
                        return new StreamObserver<>() {
                            @Override
                            public void onNext(StreamRequest request) {
                                liveFrames.incrementAndGet();
                                liveRequest.set(request);
                                liveRequestSeen.countDown();
                                if (request.hasSendMessage()) {
                                    liveInputSeen.countDown();
                                }
                            }

                            @Override
                            public void onError(Throwable failure) {
                            }

                            @Override
                            public void onCompleted() {
                                response.onCompleted();
                            }
                        };
                    }
                }, new ServerInterceptor() {
                    @Override
                    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                            Metadata headers, ServerCallHandler<ReqT, RespT> next) {
                        ingress.incrementAndGet();
                        List<String> captured = new ArrayList<>();
                        Iterable<String> received = headers.getAll(VERSION);
                        if (received != null) {
                            received.forEach(captured::add);
                        }
                        versions.set(List.copyOf(captured));
                        Iterable<String> auth = headers.getAll(AUTHORIZATION);
                        if (auth != null) {
                            auth.forEach(authorization::set);
                        }
                        Iterable<String> traces = headers.getAll(TRACE);
                        if (traces != null) {
                            traces.forEach(trace::set);
                        }
                        if (A2AServiceGrpc.getSendLiveMessageMethod().getFullMethodName()
                                .equals(call.getMethodDescriptor().getFullMethodName())) {
                            call.sendHeaders(new Metadata());
                        }
                        return next.startCall(call, headers);
                    }
                })).build().start();
        OwnedGrpcChannel channel = (OwnedGrpcChannel) new GrpcTransportConfigBuilder().managedChannel(
                GrpcManagedChannelOptions.builder().usePlaintext().authentication(authentication).build())
                .build().getChannelFactory().orElseThrow().apply("localhost:" + server.getPort());
        return new Fixture(server, channel, ingress, streams, versions, authorization, trace, liveRequest,
                liveCalls, liveFrames, liveRequestSeen, liveInputSeen);
    }

    private record Fixture(Server server, OwnedGrpcChannel channel, AtomicInteger ingress, AtomicInteger streams,
            AtomicReference<List<String>> versions, AtomicReference<String> authorization, AtomicReference<String> trace,
            AtomicReference<StreamRequest> liveRequest, AtomicInteger liveCalls, AtomicInteger liveFrames,
            CountDownLatch liveRequestSeen, CountDownLatch liveInputSeen) implements AutoCloseable {
        String endpoint() {
            return "localhost:" + server.getPort();
        }

        AgentCard card() {
            return AgentCard.builder(CARD).supportedInterfaces(List.of(
                    new AgentInterface("GRPC", endpoint(), null, "1.0"),
                    new AgentInterface("GRPC", endpoint(), null, "1.1"))).build();
        }

        @Override
        public void close() throws InterruptedException {
            channel.close();
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
