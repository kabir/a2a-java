package org.a2aproject.sdk.tests.multiversion.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.inject.Inject;

import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.GetTaskRequest;
import org.a2aproject.sdk.grpc.Message;
import org.a2aproject.sdk.grpc.Part;
import org.a2aproject.sdk.grpc.Role;
import org.a2aproject.sdk.grpc.SendMessageConfiguration;
import org.a2aproject.sdk.grpc.SendMessageRequest;
import org.a2aproject.sdk.grpc.Task;
import org.a2aproject.sdk.server.apps.common.Phase4ScenarioSupport;
import org.a2aproject.sdk.server.common.quarkus.ReferenceLongPollAdmission;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Authenticated gRPC cancellation must not destroy request-scoped beans before the admitted worker exits. */
@QuarkusTest
@TestProfile(Phase5GRPCAuthenticatedCancellationTest.AuthenticatedCancellationProfile.class)
class Phase5GRPCAuthenticatedCancellationTest {

    private static final Metadata.Key<String> VERSION = Metadata.Key.of("a2a-version", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    public static class AuthenticatedCancellationProfile
            extends Phase4GRPCAuthenticatedLongPollTest.AuthenticatedPhase4Profile {
        @Override
        protected List<String> extraAlternatives() {
            List<String> alternatives = new ArrayList<>(super.extraAlternatives());
            alternatives.add(Phase5GRPCBarrierTaskStore.class.getName());
            alternatives.add(Phase5GRPCHandoffBarrier.class.getName());
            return alternatives;
        }

        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("a2a.long-poll.max-waiters", "1");
            return overrides;
        }
    }

    @Inject
    RequestHandler requestHandler;

    @Inject
    ReferenceLongPollAdmission admission;

    @Inject
    Phase5GRPCBarrierTaskStore taskStore;

    private ManagedChannel channel;

    @BeforeEach
    void open() {
        channel = ManagedChannelBuilder.forTarget("localhost:8081").usePlaintext().build();
        RequestContextProbeDecorator.GET_TASK_CONTEXTS.clear();
        RequestContextProbeDecorator.GET_TASK_CONTEXT_ACTIVE.clear();
        RequestContextProbeDecorator.GET_TASK_AFTER.clear();
        Phase5GRPCBarrierTaskStore.resetProbe();
        Phase5GRPCBarrierTerminalDeliveryInterceptor.reset();
        Phase5GRPCHandoffBarrier.reset();
    }

    @AfterEach
    void close() throws InterruptedException {
        taskStore.releaseBlockedRead();
        Phase5GRPCBarrierTerminalDeliveryInterceptor.releaseSuccessfulClose();
        Phase5GRPCBarrierTerminalDeliveryInterceptor.releaseCancellationDelivery();
        Phase5GRPCHandoffBarrier.release();
        Phase5GRPCHandoffBarrier.reset();
        channel.shutdownNow();
        channel.awaitTermination(10, TimeUnit.SECONDS);
    }

    @Test
    void authenticatedCancellationDuringInitialReadRetainsContextUntilWorkerExit() throws Exception {
        A2AServiceGrpc.A2AServiceBlockingStub owner = stub("testuser", "testpass");
        Task created = owner.sendMessage(SendMessageRequest.newBuilder()
                .setMessage(Message.newBuilder().setMessageId("p5-auth-" + UUID.randomUUID())
                        .setContextId("p5-auth-ctx-" + UUID.randomUUID()).setRole(Role.ROLE_USER)
                        .addParts(Part.newBuilder().setText("phase3:work")))
                .setConfiguration(SendMessageConfiguration.newBuilder().setReturnImmediately(true).build()).build())
                .getTask();
        assertFalse(created.getId().isEmpty());
        taskStore.blockNextSnapshot(created.getId());

        Metadata headers = authenticatedHeaders("testuser", "testpass");
        ClientCall<GetTaskRequest, Task> call = channel.newCall(A2AServiceGrpc.getGetTaskMethod(), CallOptions.DEFAULT);
        call.start(new ClientCall.Listener<>() { }, headers);
        call.request(1);
        call.sendMessage(GetTaskRequest.newBuilder().setId(created.getId())
                .setCurrentGeneration(created.getGeneration() + 1000).build());
        call.halfClose();

        try {
            assertTrue(taskStore.awaitBlockedRead(5, TimeUnit.SECONDS), "the initial authority read must block");
            assertEquals(1, admission.admittedCount(), "the shared lane permit is held during the read");
            assertEquals(0, Phase4ScenarioSupport.waitersOf(requestHandler), "the blocked first read precedes registration");
            assertFalse(RequestContextProbeDecorator.GET_TASK_CONTEXT_ACTIVE.isEmpty());
            int destructionsBeforeCancel = Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get();
            org.a2aproject.sdk.server.ServerCallContext context = RequestContextProbeDecorator.GET_TASK_CONTEXTS
                    .get(RequestContextProbeDecorator.GET_TASK_CONTEXTS.size() - 1);
            assertNotNull(context);

            call.cancel("client cancelled during blocked initial read", null);
            assertTrue(awaitCancellation(context, 5000), "the server-side call context must observe cancellation");
            assertTrue(Phase5GRPCBarrierTerminalDeliveryInterceptor.awaitTerminalDeliveries(1, 5, TimeUnit.SECONDS),
                    "terminal cancellation must finish delegated listener delivery before lifecycle assertions");
            assertEquals(destructionsBeforeCancel, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get(),
                    "request-scoped state stays alive while the first authority read is blocked");
            assertEquals(1, admission.admittedCount(), "cancellation does not release the permit before worker exit");
            assertEquals(0, Phase4ScenarioSupport.waitersOf(requestHandler),
                    "a cancelled initial read has no registered long-poll waiter");
            Phase5GRPCBarrierTaskStore.ReadContext before = Phase5GRPCBarrierTaskStore.beforeRead();
            assertNotNull(before);
            assertTrue(before.active(), "the Arc request context is active before the blocked authority read");
            assertEquals("testuser", before.principal(), "the actual authenticated principal is present before the read");
            assertEquals(0, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get(),
                    "the request-scoped marker has not been destroyed after terminal delivery");

            taskStore.releaseBlockedRead();
            assertTrue(taskStore.awaitReadExit(5, TimeUnit.SECONDS));
            assertTrue(awaitAdmission(0, 5000), "permit release follows worker exit");
            assertEquals(0, Phase4ScenarioSupport.waitersOf(requestHandler));
            assertTrue(taskStore.contextWasPreserved(), "the same request-scoped instance survives through read exit");
            Phase5GRPCBarrierTaskStore.ReadContext after = Phase5GRPCBarrierTaskStore.afterRead();
            assertNotNull(after);
            assertTrue(after.active(), "the Arc request context remains active after the blocked authority read");
            assertEquals(before.state(), after.state(), "the same Arc state spans the blocked read");
            assertEquals(before.marker(), after.marker(), "the same request-scoped marker spans the blocked read");
            assertEquals("testuser", after.principal(), "the authenticated principal survives through read exit");
            assertEquals(List.of("active:testuser"), RequestContextProbeDecorator.GET_TASK_AFTER,
                    "the request handler returns with the authenticated request context");
            assertTrue(awaitDestructions(destructionsBeforeCancel + 1, 5000),
                    "the request context is destroyed exactly once after worker exit");
            assertEquals(destructionsBeforeCancel + 1, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get());
        } finally {
            taskStore.releaseBlockedRead();
            call.cancel("cleanup", null);
        }
    }

    @Test
    void successfulCompletionKeepsTheRequestStateUntilTheAdmittedWorkerUnwinds() throws Exception {
        A2AServiceGrpc.A2AServiceBlockingStub owner = stub("testuser", "testpass");
        Task created = createTask(owner);
        taskStore.observeNextSnapshot(created.getId());
        Phase5GRPCBarrierTerminalDeliveryInterceptor.blockSuccessfulClose();

        CountDownLatch clientClosed = new CountDownLatch(1);
        AtomicReference<Status> clientStatus = new AtomicReference<>();
        ClientCall<GetTaskRequest, Task> call = channel.newCall(A2AServiceGrpc.getGetTaskMethod(), CallOptions.DEFAULT);
        call.start(new ClientCall.Listener<>() {
            @Override
            public void onClose(Status status, Metadata trailers) {
                clientStatus.set(status);
                clientClosed.countDown();
            }
        }, authenticatedHeaders("testuser", "testpass"));
        call.request(1);
        call.sendMessage(GetTaskRequest.newBuilder().setId(created.getId())
                .setCurrentGeneration(Math.max(0, created.getGeneration() - 1)).build());
        call.halfClose();

        try {
            assertTrue(Phase5GRPCBarrierTerminalDeliveryInterceptor.awaitSuccessfulCloseEntered(5, TimeUnit.SECONDS),
                    "the successful response close reaches the tail barrier");
            assertTrue(Phase5GRPCBarrierTerminalDeliveryInterceptor.awaitTerminalDeliveries(1, 5, TimeUnit.SECONDS),
                    "the delegated normal terminal callback is delivered while close is held");
            assertTrue(clientClosed.await(5, TimeUnit.SECONDS), "the client observes the successful response close");
            assertEquals(Status.Code.OK, clientStatus.get().getCode(), "the wire response completed successfully");
            assertEquals(1, admission.admittedCount(), "the poll permit remains held at the worker tail");
            assertEquals(0, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get(),
                    "normal terminal delivery does not destroy the request state while the worker is held");

            Phase5GRPCBarrierTerminalDeliveryInterceptor.releaseSuccessfulClose();
            assertTrue(clientClosed.await(5, TimeUnit.SECONDS));
            assertTrue(awaitAdmission(0, 5000), "successful completion releases the poll permit after worker exit");
            assertTrue(awaitDestructions(1, 5000), "normal completion destroys its request context exactly once");
            assertEquals(1, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get());
            assertTrue(taskStore.contextWasPreserved());
            Phase5GRPCBarrierTaskStore.ReadContext before = Phase5GRPCBarrierTaskStore.beforeRead();
            Phase5GRPCBarrierTaskStore.ReadContext after = Phase5GRPCBarrierTaskStore.afterRead();
            assertNotNull(before);
            assertNotNull(after);
            assertEquals(before.state(), after.state());
            assertEquals(before.marker(), after.marker());
            assertEquals("testuser", after.principal());
        } finally {
            Phase5GRPCBarrierTerminalDeliveryInterceptor.releaseSuccessfulClose();
            call.cancel("cleanup", null);
        }
    }

    @Test
    void cancellationBeforeHalfCloseDoesNotStartTheSdkInvocation() throws Exception {
        A2AServiceGrpc.A2AServiceBlockingStub owner = stub("testuser", "testpass");
        Task created = createTask(owner);
        int destructionsBeforeCall = Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get();
        taskStore.blockNextSnapshot(created.getId());

        ClientCall<GetTaskRequest, Task> call = channel.newCall(A2AServiceGrpc.getGetTaskMethod(), CallOptions.DEFAULT);
        call.start(new ClientCall.Listener<>() { }, authenticatedHeaders("testuser", "testpass"));
        call.request(1);
        call.sendMessage(GetTaskRequest.newBuilder().setId(created.getId())
                .setCurrentGeneration(created.getGeneration()).build());
        assertTrue(Phase5GRPCBarrierTerminalDeliveryInterceptor.awaitCallStarted(5, TimeUnit.SECONDS),
                "the test waits until the server has constructed the owned request state");
        call.cancel("cancel before half-close dispatch", null);

        assertTrue(Phase5GRPCBarrierTerminalDeliveryInterceptor.awaitTerminalDeliveries(1, 5, TimeUnit.SECONDS),
                "the cancellation is delivered through the service listener");
        assertFalse(taskStore.awaitBlockedRead(100, TimeUnit.MILLISECONDS),
                "a terminal call never submits an authority read");
        assertEquals(0, admission.admittedCount(), "cancellation before dispatch consumes no lane permit");
        assertEquals(List.of(), RequestContextProbeDecorator.GET_TASK_CONTEXTS,
                "the SDK request handler is not invoked after the call terminates");
        assertTrue(awaitDestructions(destructionsBeforeCall + 1, 5000), "the call-owned request context is destroyed exactly once");
        assertEquals(destructionsBeforeCall + 1, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get());
    }

    @Test
    void cancellationAfterAcceptedSdkHandoffStopsBeforeGetTaskRuns() throws Exception {
        Task created = createTask(stub("testuser", "testpass"));
        int destructionsBeforeCall = Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get();
        taskStore.blockNextSnapshot(created.getId());
        Phase5GRPCHandoffBarrier.arm(org.a2aproject.sdk.server.grpc.quarkus.GrpcWorkerHandoffObserver.Handoff.SDK_HANDLER);
        Phase5GRPCBarrierTerminalDeliveryInterceptor.blockCancellationDelivery();
        ClientCall<GetTaskRequest, Task> call = channel.newCall(A2AServiceGrpc.getGetTaskMethod(), CallOptions.DEFAULT);
        call.start(new ClientCall.Listener<>() { }, authenticatedHeaders("testuser", "testpass"));
        call.request(1);
        call.sendMessage(GetTaskRequest.newBuilder().setId(created.getId())
                .setCurrentGeneration(created.getGeneration()).build());
        call.halfClose();
        try {
            assertTrue(Phase5GRPCHandoffBarrier.awaitEntered(5, TimeUnit.SECONDS),
                    "the SDK callback is held after its executor accepted the handoff");
            assertEquals(0, admission.admittedCount());
            call.cancel("cancel while the accepted SDK handoff is held", null);
            assertTrue(Phase5GRPCBarrierTerminalDeliveryInterceptor.awaitCancellationDeliveryEntered(5, TimeUnit.SECONDS),
                    "terminal replay reaches the inside-replay barrier");
            Phase5GRPCHandoffBarrier.release();
            assertTrue(Phase5GRPCHandoffBarrier.awaitSkippedSdkWorkerExit(5, TimeUnit.SECONDS),
                    "the worker rejects invocation and releases its lease while terminal replay is still held");
            assertNull(Phase5GRPCBarrierTaskStore.beforeRead(), "the cancelled SDK handoff read no authority");
            assertEquals(0, admission.admittedCount());
            assertEquals(List.of(), RequestContextProbeDecorator.GET_TASK_CONTEXTS);
            assertEquals(destructionsBeforeCall, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get(),
                    "the request lease remains owned while terminal replay is held");
            Phase5GRPCBarrierTerminalDeliveryInterceptor.releaseCancellationDelivery();
            assertTrue(Phase5GRPCBarrierTerminalDeliveryInterceptor.awaitTerminalDeliveries(1, 5, TimeUnit.SECONDS));
            assertTrue(awaitDestructions(destructionsBeforeCall + 1, 5000));
            assertEquals(destructionsBeforeCall + 1, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get());
        } finally {
            Phase5GRPCHandoffBarrier.release();
            Phase5GRPCBarrierTerminalDeliveryInterceptor.releaseCancellationDelivery();
            call.cancel("cleanup", null);
        }
    }

    @Test
    void cancellationAfterAcceptedPollHandoffStopsBeforeAuthorityRead() throws Exception {
        Task created = createTask(stub("testuser", "testpass"));
        int destructionsBeforeCall = Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get();
        taskStore.blockNextSnapshot(created.getId());
        Phase5GRPCHandoffBarrier.arm(org.a2aproject.sdk.server.grpc.quarkus.GrpcWorkerHandoffObserver.Handoff.LONG_POLL);
        Phase5GRPCBarrierTerminalDeliveryInterceptor.blockCancellationDelivery();
        ClientCall<GetTaskRequest, Task> call = channel.newCall(A2AServiceGrpc.getGetTaskMethod(), CallOptions.DEFAULT);
        call.start(new ClientCall.Listener<>() { }, authenticatedHeaders("testuser", "testpass"));
        call.request(1);
        call.sendMessage(GetTaskRequest.newBuilder().setId(created.getId())
                .setCurrentGeneration(created.getGeneration()).build());
        call.halfClose();
        try {
            assertTrue(Phase5GRPCHandoffBarrier.awaitEntered(5, TimeUnit.SECONDS),
                    "the poll callback is held after its admission handoff was accepted");
            assertEquals(1, admission.admittedCount());
            call.cancel("cancel while the accepted poll handoff is held", null);
            assertTrue(Phase5GRPCBarrierTerminalDeliveryInterceptor.awaitCancellationDeliveryEntered(5, TimeUnit.SECONDS),
                    "terminal replay reaches the inside-replay barrier");
            Phase5GRPCHandoffBarrier.release();
            assertFalse(taskStore.awaitBlockedRead(300, TimeUnit.MILLISECONDS),
                    "cancellation wins before the held poll worker reads authority");
            assertTrue(awaitAdmission(0, 5000));
            assertEquals(destructionsBeforeCall, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get(),
                    "the request lease remains owned while terminal replay is held");
            Phase5GRPCBarrierTerminalDeliveryInterceptor.releaseCancellationDelivery();
            assertTrue(Phase5GRPCBarrierTerminalDeliveryInterceptor.awaitTerminalDeliveries(1, 5, TimeUnit.SECONDS));
            assertTrue(awaitDestructions(destructionsBeforeCall + 1, 5000));
            assertEquals(destructionsBeforeCall + 1, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get());
        } finally {
            Phase5GRPCHandoffBarrier.release();
            Phase5GRPCBarrierTerminalDeliveryInterceptor.releaseCancellationDelivery();
            call.cancel("cleanup", null);
        }
    }

    @Test
    void sdkHandoffContextFailureCompletesConnectedCallOnceAndReleasesRequestOwnership() throws Exception {
        Task created = createTask(stub("testuser", "testpass"));
        int destructionsBeforeCall = Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get();
        taskStore.blockNextSnapshot(created.getId());
        Phase5GRPCHandoffBarrier.failNext(
                org.a2aproject.sdk.server.grpc.quarkus.GrpcWorkerHandoffObserver.Handoff.SDK_HANDLER);
        CountDownLatch closed = new CountDownLatch(1);
        AtomicInteger terminalResponses = new AtomicInteger();
        AtomicReference<Status> status = new AtomicReference<>();
        ClientCall<GetTaskRequest, Task> call = channel.newCall(A2AServiceGrpc.getGetTaskMethod(), CallOptions.DEFAULT);
        call.start(new ClientCall.Listener<>() {
            @Override
            public void onClose(Status result, Metadata trailers) {
                status.set(result);
                terminalResponses.incrementAndGet();
                closed.countDown();
            }
        }, authenticatedHeaders("testuser", "testpass"));
        call.request(1);
        call.sendMessage(GetTaskRequest.newBuilder().setId(created.getId())
                .setCurrentGeneration(created.getGeneration()).build());
        call.halfClose();

        assertTrue(closed.await(5, TimeUnit.SECONDS), "a connected caller receives the handoff failure");
        assertEquals(Status.Code.INTERNAL, status.get().getCode());
        assertTrue(awaitAdmission(0, 5000));
        assertTrue(awaitDestructions(destructionsBeforeCall + 1, 5000));
        assertFalse(taskStore.awaitBlockedRead(100, TimeUnit.MILLISECONDS));
        assertEquals(1, terminalResponses.get(), "the call has one terminal response");
        assertEquals(destructionsBeforeCall + 1, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get(),
                "the Arc request state is released once");
    }

    @Test
    void pollHandoffContextFailureCompletesConnectedCallOnceAndReleasesPermit() throws Exception {
        Task created = createTask(stub("testuser", "testpass"));
        int destructionsBeforeCall = Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get();
        taskStore.blockNextSnapshot(created.getId());
        Phase5GRPCHandoffBarrier.failNext(
                org.a2aproject.sdk.server.grpc.quarkus.GrpcWorkerHandoffObserver.Handoff.LONG_POLL);
        CountDownLatch closed = new CountDownLatch(1);
        AtomicInteger terminalResponses = new AtomicInteger();
        AtomicReference<Status> status = new AtomicReference<>();
        ClientCall<GetTaskRequest, Task> call = channel.newCall(A2AServiceGrpc.getGetTaskMethod(), CallOptions.DEFAULT);
        call.start(new ClientCall.Listener<>() {
            @Override
            public void onClose(Status result, Metadata trailers) {
                status.set(result);
                terminalResponses.incrementAndGet();
                closed.countDown();
            }
        }, authenticatedHeaders("testuser", "testpass"));
        call.request(1);
        call.sendMessage(GetTaskRequest.newBuilder().setId(created.getId())
                .setCurrentGeneration(created.getGeneration()).build());
        call.halfClose();

        assertTrue(closed.await(5, TimeUnit.SECONDS), "a connected caller receives the poll handoff failure");
        assertEquals(Status.Code.INTERNAL, status.get().getCode());
        assertTrue(awaitAdmission(0, 5000));
        assertTrue(awaitDestructions(destructionsBeforeCall + 1, 5000));
        assertFalse(taskStore.awaitBlockedRead(100, TimeUnit.MILLISECONDS));
        assertEquals(1, terminalResponses.get(), "the call has one terminal response");
        assertEquals(destructionsBeforeCall + 1, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get(),
                "the Arc request state is released once");
    }

    @Test
    void rejectedAdmissionReleasesItsContextAfterErrorDelivery() throws Exception {
        A2AServiceGrpc.A2AServiceBlockingStub owner = stub("testuser", "testpass");
        Task created = createTask(owner);
        taskStore.blockNextSnapshot(created.getId());

        ClientCall<GetTaskRequest, Task> heldCall = startLongPoll(owner, created);
        try {
            assertTrue(taskStore.awaitBlockedRead(5, TimeUnit.SECONDS));
            assertEquals(1, admission.admittedCount());

            StatusRuntimeException rejected = org.junit.jupiter.api.Assertions.assertThrows(StatusRuntimeException.class,
                    () -> owner.getTask(GetTaskRequest.newBuilder().setId(created.getId())
                            .setCurrentGeneration(created.getGeneration()).build()));
            assertEquals(Status.Code.INTERNAL, rejected.getStatus().getCode());
            assertTrue(Phase5GRPCBarrierTerminalDeliveryInterceptor.awaitTerminalDeliveries(1, 5, TimeUnit.SECONDS),
                    "the rejected request's error terminal is delivered");
            assertEquals(1, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get(),
                    "the rejected submission releases its own context exactly once");
            assertEquals(1, admission.admittedCount(), "the failed submission does not release the first call's permit");

            heldCall.cancel("release first poll", null);
            assertTrue(Phase5GRPCBarrierTerminalDeliveryInterceptor.awaitTerminalDeliveries(2, 5, TimeUnit.SECONDS));
            taskStore.releaseBlockedRead();
            assertTrue(taskStore.awaitReadExit(5, TimeUnit.SECONDS));
            assertTrue(awaitAdmission(0, 5000));
            assertTrue(awaitDestructions(2, 5000));
            assertEquals(2, Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get(),
                    "both request contexts are destroyed once after their respective terminal/worker conditions");
        } finally {
            heldCall.cancel("cleanup", null);
            taskStore.releaseBlockedRead();
        }
    }

    private Task createTask(A2AServiceGrpc.A2AServiceBlockingStub owner) {
        Task created = owner.sendMessage(SendMessageRequest.newBuilder()
                .setMessage(Message.newBuilder().setMessageId("p5-auth-" + UUID.randomUUID())
                        .setContextId("p5-auth-ctx-" + UUID.randomUUID()).setRole(Role.ROLE_USER)
                        .addParts(Part.newBuilder().setText("phase3:work")))
                .setConfiguration(SendMessageConfiguration.newBuilder().setReturnImmediately(true).build()).build())
                .getTask();
        assertFalse(created.getId().isEmpty());
        return created;
    }

    private ClientCall<GetTaskRequest, Task> startLongPoll(A2AServiceGrpc.A2AServiceBlockingStub owner, Task created) {
        ClientCall<GetTaskRequest, Task> call = channel.newCall(A2AServiceGrpc.getGetTaskMethod(), CallOptions.DEFAULT);
        call.start(new ClientCall.Listener<>() { }, authenticatedHeaders("testuser", "testpass"));
        call.request(1);
        call.sendMessage(GetTaskRequest.newBuilder().setId(created.getId())
                .setCurrentGeneration(created.getGeneration()).build());
        call.halfClose();
        return call;
    }

    private boolean awaitCancellation(org.a2aproject.sdk.server.ServerCallContext context, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!context.isEventConsumerCancelled() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        return context.isEventConsumerCancelled();
    }

    private boolean awaitAdmission(int expected, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (admission.admittedCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        return admission.admittedCount() == expected;
    }

    private boolean awaitDestructions(int expected, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get() != expected && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        return Phase5GRPCBarrierTaskStore.DESTRUCTIONS.get() == expected;
    }

    private A2AServiceGrpc.A2AServiceBlockingStub stub(String user, String password) {
        return A2AServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(authenticatedHeaders(user, password)));
    }

    private static Metadata authenticatedHeaders(String user, String password) {
        Metadata headers = new Metadata();
        headers.put(VERSION, "1.1");
        headers.put(AUTHORIZATION, "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)));
        return headers;
    }
}
