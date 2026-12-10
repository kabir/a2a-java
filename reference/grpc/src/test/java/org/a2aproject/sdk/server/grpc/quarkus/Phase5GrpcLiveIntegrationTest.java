package org.a2aproject.sdk.server.grpc.quarkus;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.inject.Inject;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.a2aproject.sdk.common.A2AHeaders;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.AgentCard;
import org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest;
import org.a2aproject.sdk.grpc.Part;
import org.a2aproject.sdk.grpc.Role;
import org.a2aproject.sdk.grpc.SendMessageRequest;
import org.a2aproject.sdk.grpc.StreamRequest;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.apps.common.AgentExecutorProducer;
import org.a2aproject.sdk.server.tasks.AtomicTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@QuarkusTest
@TestProfile(Phase5GrpcLiveTestProfile.class)
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class Phase5GrpcLiveIntegrationTest {

    private static final String PRIVATE_ENDPOINT = "grpc://p5-live-private";
    private static final Metadata.Key<String> AUTHORIZATION = Metadata.Key.of(
            "authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> VERSION = Metadata.Key.of(
            A2AHeaders.A2A_VERSION.toLowerCase(), Metadata.ASCII_STRING_MARSHALLER);

    private ManagedChannel channel;

    @Inject
    TaskStore taskStore;

    @Inject
    AgentExecutor agentExecutor;

    @Inject
    ReferenceLiveControlAdmission liveAdmission;

    @AfterEach
    void closeChannel() throws Exception {
        if (channel != null) {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
        AgentExecutorProducer.PHASE5_LIVE_CONTEXT_VALUE.set(null);
        AgentExecutorProducer.PHASE5_LIVE_READY.set(false);
    }

    @Test
    void quarkusRegistrationUsesPrivateDuplexCardAndRealT02ExchangeWithAuthorizationAndContextLease()
            throws Exception {
        assertTrue(taskStore instanceof AtomicTaskStore, "the actual reference task store supports atomic T02 setup");
        assertTrue(agentExecutor instanceof LiveAgentExecutor,
                "the actual CDI executor exposes live execution to T02");
        channel = ManagedChannelBuilder.forAddress("localhost", 8081).usePlaintext().build();
        Metadata credentials = new Metadata();
        credentials.put(AUTHORIZATION, "Basic dGVzdHVzZXI6dGVzdHBhc3M=");
        credentials.put(VERSION, "1.0");
        A2AServiceGrpc.A2AServiceBlockingStub authenticated = A2AServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(credentials));
        AgentCard extended = authenticated.getExtendedAgentCard(GetExtendedAgentCardRequest.getDefaultInstance());
        assertFalse(extended.getSupportedInterfacesList().stream()
                .anyMatch(descriptor -> PRIVATE_ENDPOINT.equals(descriptor.getUrl())));

        Metadata liveHeaders = new Metadata();
        liveHeaders.put(AUTHORIZATION, "Basic dGVzdHVzZXI6dGVzdHBhc3M=");
        liveHeaders.put(VERSION, "1.1");
        ClientObserver observer = new ClientObserver();
        StreamObserver<StreamRequest> input = A2AServiceGrpc.newStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(liveHeaders))
                .sendLiveMessage(observer);
        assertTrue(await(() -> GrpcRequestContextLeaseInterceptor.activeLeaseCount() > 0),
                "the real gRPC call owns a retained Quarkus request context");

        input.onNext(send("p5-open", null, null));
        StreamResponse opening = observer.nextTask();
        assertTrue(opening.hasTask(), "the T02 opener returns the authoritative task baseline");
        String taskId = opening.getTask().getId();
        String contextId = opening.getTask().getContextId();
        assertTrue(await(() -> AgentExecutorProducer.PHASE5_LIVE_CONTEXT_VALUE.get() != null),
                "the LiveAgentExecutor can access the retained request-scoped bean");
        assertTrue(await(AgentExecutorProducer.PHASE5_LIVE_READY::get),
                "the T02 live executor has accepted its lease before later input");

        input.onNext(send("p5-later", taskId, contextId));
        assertTrue(await(() -> taskStore.get(taskId) != null && taskStore.get(taskId).history().stream()
                .anyMatch(message -> "p5-later".equals(message.messageId()))),
                "the later duplex frame is committed through the real T02 exchange");

        observer.cancel("integration complete");
        assertTrue(await(() -> GrpcRequestContextLeaseInterceptor.activeLeaseCount() == 0),
                "cancellation releases the Quarkus request-context lease (active leases: "
                        + GrpcRequestContextLeaseInterceptor.activeLeaseCount() + ", calls: "
                        + liveAdmission.activeCallCount() + ", control work: " + liveAdmission.activeWorkCount() + ")");
    }

    private static StreamRequest send(String messageId, String taskId, String contextId) {
        var message = org.a2aproject.sdk.grpc.Message.newBuilder().setMessageId(messageId).setRole(Role.ROLE_USER)
                .addParts(Part.newBuilder().setText(messageId));
        if (taskId != null) {
            message.setTaskId(taskId);
        }
        if (contextId != null) {
            message.setContextId(contextId);
        }
        return StreamRequest.newBuilder().setSendMessage(SendMessageRequest.newBuilder().setMessage(message)).build();
    }

    private static boolean await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    private static final class ClientObserver implements ClientResponseObserver<StreamRequest, StreamResponse> {
        private final BlockingQueue<StreamResponse> frames = new LinkedBlockingQueue<>();
        private final AtomicReference<ClientCallStreamObserver<StreamRequest>> call = new AtomicReference<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        @Override
        public void beforeStart(ClientCallStreamObserver<StreamRequest> requestStream) {
            call.set(requestStream);
        }

        @Override
        public void onNext(StreamResponse value) {
            frames.add(value);
        }

        @Override
        public void onError(Throwable failure) {
            this.failure.set(failure);
        }

        @Override
        public void onCompleted() {
        }

        private StreamResponse nextTask() throws InterruptedException {
            return nextFrame(StreamResponse::hasTask);
        }

        private StreamResponse nextFrame(java.util.function.Predicate<StreamResponse> predicate)
                throws InterruptedException {
            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (System.nanoTime() < deadline) {
                if (failure.get() != null) {
                    throw new AssertionError("Live integration call failed", failure.get());
                }
                StreamResponse frame = frames.poll(100, TimeUnit.MILLISECONDS);
                if (frame != null) {
                    if (frame.hasError()) {
                        throw new AssertionError("Live integration stream rejected a frame: "
                                + frame.getError().getCode() + " " + frame.getError().getMessage());
                    }
                    if (predicate.test(frame)) {
                        return frame;
                    }
                }
            }
            if (failure.get() != null) {
                throw new AssertionError("Live integration call failed", failure.get());
            }
            throw new AssertionError("Expected live response frame was not received");
        }

        private void cancel(String reason) {
            ClientCallStreamObserver<StreamRequest> selected = call.get();
            if (selected != null) {
                selected.cancel(reason, null);
            }
        }
    }

}
