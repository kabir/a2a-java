package org.a2aproject.sdk.server.grpc.quarkus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.ForwardingServerCall;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.a2aproject.sdk.common.A2AHeaders;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.Artifact;
import org.a2aproject.sdk.grpc.Part;
import org.a2aproject.sdk.grpc.Role;
import org.a2aproject.sdk.grpc.SendMessageRequest;
import org.a2aproject.sdk.grpc.StreamRequest;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.grpc.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.grpc.TaskState;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.AgentCardResolver;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenParams;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenResult;
import org.a2aproject.sdk.server.requesthandlers.LiveRequestExchange;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.transport.grpc.context.GrpcContextKeys;
import org.a2aproject.sdk.transport.grpc.handler.CallContextFactory;
import org.a2aproject.sdk.transport.grpc.handler.GrpcHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(value = 2, unit = TimeUnit.MINUTES)
class Phase5GrpcLiveHandlerTest {

    private static final Metadata.Key<String> VERSION_HEADER = Metadata.Key.of(
            A2AHeaders.A2A_VERSION.toLowerCase(), Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> AUTH_HEADER = Metadata.Key.of(
            "authorization", Metadata.ASCII_STRING_MARSHALLER);

    private Server server;
    private ManagedChannel channel;
    private final List<FixtureHandler> fixtureHandlers = new ArrayList<>();

    @AfterEach
    void stopServer() throws Exception {
        fixtureHandlers.forEach(FixtureHandler::close);
        fixtureHandlers.clear();
        if (channel != null) {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
        if (server != null) {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void rawDuplexKeepsARejectedOpenerLocalAndDeliversTheOpeningTaskAndLaterTerminalOutput() throws Exception {
        ManualPublisher rejectedPublisher = new ManualPublisher();
        TestLiveExchange rejectedExchange = new TestLiveExchange(rejectedPublisher);
        ManualPublisher publisher = new ManualPublisher();
        TestLiveExchange exchange = new TestLiveExchange(publisher);
        RequestHandler requestHandler = requestHandler(List.of(rejectedExchange, exchange));
        ReadinessGate readiness = new ReadinessGate();
        FixtureHandler handler = startFixture(requestHandler, null, null, readiness);
        assertTrue(QuarkusGrpcHandler.class.isAnnotationPresent(io.quarkus.security.Authenticated.class),
                "the reference service remains protected by Quarkus authentication");

        ClientObserver response = new ClientObserver();
        StreamObserver<StreamRequest> input = openClient(response, true);
        assertTrue(response.headers.await(5, TimeUnit.SECONDS), "headers arrive before any stream frame");
        assertNull(response.frames.poll(100, TimeUnit.MILLISECONDS));

        input.onNext(StreamRequest.getDefaultInstance());
        StreamResponse malformed = response.takeFrame();
        assertTrue(malformed.hasError());
        assertEquals("INVALID_ARGUMENT", malformed.getError().getCode());
        verify(requestHandler, never()).onOpenLiveExchange(any());

        input.onNext(send("reject"));
        StreamResponse rejected = response.takeFrame();
        assertTrue(rejected.hasError());
        assertEquals("INVALID_ARGUMENT", rejected.getError().getCode());
        assertEquals(1, rejectedExchange.openAttempts.get());
        assertTrue(rejectedExchange.closed);
        assertFalse(exchange.isBound());

        input.onNext(send("accepted"));
        StreamResponse opening = response.takeFrame();
        assertTrue(opening.hasTask());
        assertEquals(1, opening.getTask().getGeneration());
        assertEquals("accepted", opening.getTask().getHistory(0).getMessageId());

        input.onCompleted();
        publisher.emit(messageUpdate("later", 2));
        StreamResponse later = response.takeFrame();
        assertTrue(later.hasMessageUpdate());
        assertEquals("later", later.getMessageUpdate().getMessage().getMessageId());

        readiness.setReady(false);
        publisher.emit(terminalTask(3));
        assertNull(response.frames.poll(250, TimeUnit.MILLISECONDS),
                "the terminal Task remains queued while the transport is not ready");
        assertEquals(1L, response.received.stream().filter(StreamResponse::hasTask).count());
        readiness.setReady(true);
        StreamResponse terminal = response.takeFrame();
        assertTrue(terminal.hasTask());
        assertEquals(org.a2aproject.sdk.grpc.TaskState.TASK_STATE_COMPLETED,
                terminal.getTask().getStatus().getState());
        assertTrue(response.completed.await(5, TimeUnit.SECONDS), "completion follows the terminal Task frame");
        assertEquals(2, response.received.stream().filter(StreamResponse::hasTask).count());
        assertEquals(1, exchange.openAttempts.get());
        verify(requestHandler, never()).onCancelTask(any(), any());
        assertEquals(1, handler.releasedAdmissions.get());
    }

    @Test
    void rejectedTenantAOpenerDoesNotPinTenantOrExchangeBeforeTenantBIsAccepted() throws Exception {
        TestLiveExchange rejected = new TestLiveExchange(new ManualPublisher());
        TestLiveExchange accepted = new TestLiveExchange(new ManualPublisher());
        RequestHandler requestHandler = requestHandler(List.of(rejected, accepted));
        InterfaceRegistration tenantA = fixtureRegistration("tenant-a");
        InterfaceRegistration tenantB = fixtureRegistration("tenant-b");
        FixtureHandler handler = startFixture(requestHandler, List.of(tenantA, tenantB));
        ClientObserver response = new ClientObserver();
        StreamObserver<StreamRequest> input = openClient(response, true);
        assertTrue(response.headers.await(5, TimeUnit.SECONDS));

        input.onNext(send("reject-a", "tenant-a", null, null));
        StreamResponse rejectedFrame = response.takeFrame();
        assertTrue(rejectedFrame.hasError());
        assertEquals(1, rejected.openAttempts.get(), rejectedFrame.getError().getMessage());
        assertTrue(rejected.closed);
        assertEquals(1, rejected.closeCount.get());
        assertEquals(0, accepted.openAttempts.get());

        input.onNext(send("accepted-b", "tenant-b", null, null));
        StreamResponse baseline = response.takeFrame();
        assertTrue(baseline.hasTask());
        String taskId = baseline.getTask().getId();
        String contextId = baseline.getTask().getContextId();

        input.onNext(send("wrong-tenant", "tenant-a", taskId, contextId));
        assertTrue(response.takeFrame().hasError());
        assertEquals(0, accepted.inputCount.get());

        input.onNext(send("later-b", "tenant-b", taskId, contextId));
        assertTrue(await(() -> accepted.inputCount.get() == 1), "the accepted tenant's later input reaches its exchange");
        assertEquals(1, accepted.inputCount.get());
        assertEquals("tenant-b", accepted.lastInputTenant.get());
        response.cancel("test complete");
        assertTrue(await(() -> handler.releasedAdmissions.get() == 1));
        assertEquals(1, accepted.closeCount.get());
        verify(requestHandler, org.mockito.Mockito.times(2)).onOpenLiveExchange(any());
    }

    @Test
    void boundBatchAndArtifactOnlyInputsReachTheExchangeAndArtifactErrorsHaveNoReference() throws Exception {
        TestLiveExchange exchange = new TestLiveExchange(new ManualPublisher());
        RequestHandler requestHandler = requestHandler(exchange);
        FixtureHandler handler = startFixture(requestHandler);
        ClientObserver response = new ClientObserver();
        StreamObserver<StreamRequest> input = openClient(response, true);
        assertTrue(response.headers.await(5, TimeUnit.SECONDS));

        input.onNext(send("bound-opener"));
        StreamResponse baseline = response.takeFrame();
        assertTrue(baseline.hasTask());

        input.onNext(sendWithArtifact("mixed-input", baseline.getTask().getId(),
                baseline.getTask().getContextId(), "mixed-artifact", 812));
        assertTrue(await(() -> exchange.inputCount.get() == 1));
        assertEquals("mixed-input", exchange.lastInput.get().message().messageId());
        assertEquals("mixed-artifact",
                exchange.lastInput.get().artifactUpdates().get(0).artifact().artifactId());

        input.onNext(artifactOnly(baseline.getTask().getId(),
                baseline.getTask().getContextId(), "artifact-only-id", 913));
        assertTrue(await(() -> exchange.inputCount.get() == 2));
        assertNull(exchange.lastInput.get().message());
        assertEquals("artifact-only-id",
                exchange.lastInput.get().artifactUpdates().get(0).artifact().artifactId());

        input.onNext(artifactOnly("other-task", baseline.getTask().getContextId(),
                "single-artifact-error", 1001));
        StreamResponse rejection = response.takeFrame();
        assertTrue(rejection.hasError());
        assertEquals("", rejection.getError().getReferenceId(),
                "a single artifact ID cannot identify a request-local error");
        assertEquals(2, exchange.inputCount.get());

        input.onNext(sendWithArtifact("mixed-input", baseline.getTask().getId(),
                baseline.getTask().getContextId(), "another-artifact", 2000));
        StreamResponse reused = response.takeFrame();
        assertTrue(reused.hasError());
        assertEquals("", reused.getError().getReferenceId(),
                "artifact-bearing request errors omit the message reference too");
        assertEquals(2, exchange.inputCount.get(), "mixed message IDs remain reserved on the exchange");

        input.onCompleted();
        response.cancel("test complete");
        assertTrue(await(() -> handler.releasedAdmissions.get() == 1));
    }

    @Test
    void uncheckedPublisherCallbackFailureClosesExchangeObservationAndCallResources() throws Exception {
        ManualPublisher publisher = new ManualPublisher(true);
        TestLiveExchange exchange = new TestLiveExchange(publisher);
        RequestHandler requestHandler = requestHandler(exchange);
        FixtureHandler handler = startFixture(requestHandler);
        ClientObserver response = new ClientObserver();
        StreamObserver<StreamRequest> input = openClient(response, true);
        assertTrue(response.headers.await(5, TimeUnit.SECONDS));

        input.onNext(send("throwing-publisher"));
        assertTrue(response.terminal.await(5, TimeUnit.SECONDS));
        assertEquals(Status.Code.INTERNAL, Status.fromThrowable(response.failure).getCode());
        assertTrue(exchange.closed);
        assertEquals(1, exchange.closeCount.get());
        assertTrue(publisher.cancelled);
        assertEquals(1, handler.releasedAdmissions.get());
        assertEquals(1, handler.releasedContextResources.get());
    }

    @Test
    void cancellationBeforeInvocationSkipsHandlerAndReturnsAdmission() throws Exception {
        CountDownLatch invocationHeld = new CountDownLatch(1);
        CountDownLatch allowInvocation = new CountDownLatch(1);
        RequestHandler requestHandler = requestHandler(new TestLiveExchange(new ManualPublisher()));
        FixtureHandler handler = startFixture(requestHandler, invocationHeld, allowInvocation, null);
        ClientObserver response = new ClientObserver();
        openClient(response, true);
        assertTrue(response.headers.await(5, TimeUnit.SECONDS));
        assertTrue(invocationHeld.await(5, TimeUnit.SECONDS));

        response.cancel("cancel before invocation");
        allowInvocation.countDown();

        assertTrue(await(() -> handler.releasedAdmissions.get() == 1));
        verify(requestHandler, never()).onOpenLiveExchange(any());
        verify(requestHandler, never()).onCancelTask(any(), any());
    }

    @Test
    void cancellationWhileOpenerReturnsClosesObservationWithoutCancellingTask() throws Exception {
        CountDownLatch openerEntered = new CountDownLatch(1);
        CountDownLatch allowOpenerReturn = new CountDownLatch(1);
        AtomicReference<ServerCallStreamObserver<StreamResponse>> serverResponse = new AtomicReference<>();
        ManualPublisher publisher = new ManualPublisher();
        TestLiveExchange exchange = new TestLiveExchange(publisher, openerEntered, allowOpenerReturn);
        RequestHandler requestHandler = requestHandler(exchange, serverResponse);
        FixtureHandler handler = startFixture(requestHandler);
        ClientObserver response = new ClientObserver();
        StreamObserver<StreamRequest> input = openClient(response, true);
        assertTrue(response.headers.await(5, TimeUnit.SECONDS));
        input.onNext(send("cancel-raced-open"));
        assertTrue(openerEntered.await(5, TimeUnit.SECONDS));

        response.cancel("cancel while opener returns");
        assertTrue(await(() -> serverResponse.get() != null && serverResponse.get().isCancelled()));
        allowOpenerReturn.countDown();

        assertTrue(exchange.closedLatch.await(5, TimeUnit.SECONDS));
        assertTrue(await(() -> handler.releasedAdmissions.get() == 1));
        assertEquals(0, publisher.subscriptions.get(), "a cancelled open does not attach its observation");
        assertFalse(exchange.isBound());
        verify(requestHandler, never()).onCancelTask(any(), any());
    }

    @Test
    void liveControlAdmissionIsBoundedAndLeavesAnOrdinaryExecutorAvailable() throws Exception {
        ReferenceLiveControlAdmission admission = new ReferenceLiveControlAdmission(1, 1);
        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        ExecutorService ordinaryExecutor = Executors.newSingleThreadExecutor();
        try (ReferenceLiveControlAdmission.CallPermit permit = admission.admitCall()) {
            permit.execute(() -> {
                workerEntered.countDown();
                await(releaseWorker);
            });
            assertTrue(workerEntered.await(5, TimeUnit.SECONDS));
            assertThrows(RejectedExecutionException.class, admission::admitCall);
            assertThrows(RejectedExecutionException.class, () -> permit.execute(() -> { }));

            CountDownLatch ordinaryProgress = new CountDownLatch(1);
            ordinaryExecutor.execute(ordinaryProgress::countDown);
            assertTrue(ordinaryProgress.await(5, TimeUnit.SECONDS));
        } finally {
            releaseWorker.countDown();
            ordinaryExecutor.shutdownNow();
            admission.close();
        }
        assertTrue(await(() -> admission.activeWorkCount() == 0));
        assertEquals(0, admission.activeCallCount());
    }

    @Test
    void retainedCursorAttachStaysSilentAndCursorlessAttachGetsItsBaseline() throws Exception {
        ManualPublisher cursorPublisher = new ManualPublisher();
        RequestHandler cursorHandler = requestHandler(new TestLiveExchange(cursorPublisher));
        startFixture(cursorHandler);
        ClientObserver retainedResponse = new ClientObserver();
        StreamObserver<StreamRequest> retainedInput = openClient(retainedResponse, true);
        assertTrue(retainedResponse.headers.await(5, TimeUnit.SECONDS));
        retainedInput.onNext(subscribe(1L));
        assertNull(retainedResponse.frames.poll(250, TimeUnit.MILLISECONDS),
                "a retained cursor at the idle head has headers and no baseline frame");
        retainedResponse.cancel("test complete");

        ManualPublisher baselinePublisher = new ManualPublisher();
        RequestHandler baselineHandler = requestHandler(new TestLiveExchange(baselinePublisher));
        stopServer();
        FixtureHandler handler = startFixture(baselineHandler);
        ClientObserver baselineResponse = new ClientObserver();
        StreamObserver<StreamRequest> baselineInput = openClient(baselineResponse, true);
        assertTrue(baselineResponse.headers.await(5, TimeUnit.SECONDS));
        baselineInput.onNext(subscribe(null));
        StreamResponse baseline = baselineResponse.takeFrame();
        assertTrue(baseline.hasTask());
        assertEquals(1, baseline.getTask().getGeneration());
        baselineResponse.cancel("test complete");
        assertTrue(await(() -> handler.releasedAdmissions.get() == 1));
    }

    @Test
    void openingMessagePlusArtifactsAndExistingTaskArtifactOnlyOpenersBindTheirExchanges() throws Exception {
        TestLiveExchange mixed = new TestLiveExchange(new ManualPublisher());
        TestLiveExchange artifactOnly = new TestLiveExchange(new ManualPublisher());
        TestLiveExchange rejecting = new TestLiveExchange(new ManualPublisher());
        RequestHandler requestHandler = requestHandler(List.of(mixed, artifactOnly, rejecting));
        startFixture(requestHandler);
        ClientObserver response = new ClientObserver();
        StreamObserver<StreamRequest> input = openClient(response, true);
        assertTrue(response.headers.await(5, TimeUnit.SECONDS));

        input.onNext(artifactOnly("", "", "taskless-artifact", 1001));
        StreamResponse taskless = response.takeFrame();
        assertTrue(taskless.hasError());
        assertEquals("INVALID_ARGUMENT", taskless.getError().getCode());
        assertEquals("", taskless.getError().getReferenceId(),
                "a taskless artifact-only opener has no unambiguous reference");
        assertEquals(0, mixed.openAttempts.get());

        input.onNext(sendWithArtifact("mixed-opener", "", "", "opener-artifact", 1002));
        StreamResponse opening = response.takeFrame();
        assertTrue(opening.hasTask());
        assertEquals("mixed-opener", opening.getTask().getHistory(0).getMessageId());
        assertEquals(1, mixed.openAttempts.get());
        org.a2aproject.sdk.spec.SendInputParams opened = mixed.lastOpener.get().input();
        assertEquals("mixed-opener", opened.message().messageId());
        assertEquals("opener-artifact", opened.artifactUpdates().get(0).artifact().artifactId());
        String taskId = opening.getTask().getId();
        String contextId = opening.getTask().getContextId();

        input.onNext(artifactOnly(taskId, contextId, "existing-artifact", 1003));
        assertTrue(await(() -> mixed.inputCount.get() == 1),
                "an artifact input on the already bound call is a subsequent uplink, not an opener");
        assertNull(response.frames.poll(250, TimeUnit.MILLISECONDS),
                "the subsequent artifact uplink publishes nothing on this scripted exchange");

        ClientObserver artifactResponse = new ClientObserver();
        StreamObserver<StreamRequest> artifactInput = openClient(artifactResponse, true);
        assertTrue(artifactResponse.headers.await(5, TimeUnit.SECONDS));
        artifactInput.onNext(artifactOnly(taskId, contextId, "existing-artifact", 1003));
        StreamResponse existingOpening = artifactResponse.takeFrame();
        assertTrue(existingOpening.hasTask());
        assertEquals(1, artifactOnly.openAttempts.get());
        org.a2aproject.sdk.spec.SendInputParams artifactOpener = artifactOnly.lastOpener.get().input();
        assertNull(artifactOpener.message());
        assertEquals("existing-artifact", artifactOpener.artifactUpdates().get(0).artifact().artifactId());
        assertEquals(taskId, artifactOpener.artifactUpdates().get(0).taskId());

        ClientObserver rejectedResponse = new ClientObserver();
        StreamObserver<StreamRequest> rejectedInput = openClient(rejectedResponse, true);
        assertTrue(rejectedResponse.headers.await(5, TimeUnit.SECONDS));
        rejectedInput.onNext(sendWithArtifact("reject-mixed", "", "", "reject-artifact", 1004));
        StreamResponse rejected = rejectedResponse.takeFrame();
        assertTrue(rejected.hasError());
        assertEquals("reject-mixed", rejected.getError().getReferenceId(),
                "an opening batch rejection is batch-local and carries its unique message reference");
        assertEquals(1, rejecting.openAttempts.get());
        assertTrue(rejecting.closed);
        response.cancel("test complete");
        artifactResponse.cancel("test complete");
        rejectedResponse.cancel("test complete");
    }

    @Test
    void rawIngressRejectsOpenerArtifactTaskIdentityConflictsBeforeAdmission() throws Exception {
        TestLiveExchange exchange = new TestLiveExchange(new ManualPublisher());
        startFixture(requestHandler(exchange));
        ClientObserver response = new ClientObserver();
        StreamObserver<StreamRequest> input = openClient(response, true);
        assertTrue(response.headers.await(5, TimeUnit.SECONDS));

        // A bootstrap (new-task) mixed opener whose artifact updates identify another task is rejected at
        // raw ingress: no other task is accepted by the opener, before authorization, admission or mutation.
        StreamRequest conflictingBootstrap = StreamRequest.newBuilder().setSendMessage(SendMessageRequest.newBuilder()
                .setMessage(org.a2aproject.sdk.grpc.Message.newBuilder().setMessageId("bootstrap-other-task")
                        .setRole(Role.ROLE_USER).addParts(Part.newBuilder().setText("bootstrap-other-task")))
                .addArtifactUpdates(artifactUpdate("task-9", "context-9", "conflicting-artifact", 1001)).build())
                .build();
        input.onNext(conflictingBootstrap);
        StreamResponse otherTask = response.takeFrame();
        assertTrue(otherTask.hasError());
        assertEquals("INVALID_ARGUMENT", otherTask.getError().getCode());
        assertEquals("bootstrap-other-task", otherTask.getError().getReferenceId(),
                "a request-local opening rejection carries its unique message reference");
        assertEquals(0, exchange.openAttempts.get(), "the conflicting opener never reaches admission");

        // An existing-task mixed opener whose artifact updates target a different task is rejected too.
        StreamRequest conflictingExisting = StreamRequest.newBuilder().setSendMessage(SendMessageRequest.newBuilder()
                .setMessage(org.a2aproject.sdk.grpc.Message.newBuilder().setMessageId("existing-other-task")
                        .setTaskId("task-8").setContextId("context-8").setRole(Role.ROLE_USER)
                        .addParts(Part.newBuilder().setText("existing-other-task")))
                .addArtifactUpdates(artifactUpdate("task-9", "context-9", "conflicting-artifact", 1002)).build())
                .build();
        input.onNext(conflictingExisting);
        StreamResponse mismatched = response.takeFrame();
        assertTrue(mismatched.hasError());
        assertEquals("INVALID_ARGUMENT", mismatched.getError().getCode());
        assertEquals(0, exchange.openAttempts.get(), "the mismatched opener never reaches admission");

        // Artifact-only openers must target one consistent nonblank existing task across all updates.
        input.onNext(StreamRequest.newBuilder().setSendMessage(SendMessageRequest.newBuilder()
                .addArtifactUpdates(artifactUpdate("task-9", "context-9", "consistent", 1003))
                .addArtifactUpdates(artifactUpdate("task-10", "context-9", "inconsistent", 1004))).build());
        StreamResponse inconsistent = response.takeFrame();
        assertTrue(inconsistent.hasError());
        assertEquals("INVALID_ARGUMENT", inconsistent.getError().getCode());
        assertEquals("", inconsistent.getError().getReferenceId(),
                "an uncorrelatable artifact-only opener carries no reference");
        assertEquals(0, exchange.openAttempts.get(), "the inconsistent opener never reaches admission");

        // Valid bootstrap input is preserved: blank provisional update IDs open a new task and the server
        // supplies its task ID. The rejections above were request-local, so the same call stays usable.
        input.onNext(sendWithArtifact("valid-bootstrap", "", "", "provisional", 1005));
        StreamResponse opening = response.takeFrame();
        assertTrue(opening.hasTask());
        assertEquals(1, exchange.openAttempts.get());
        org.a2aproject.sdk.spec.SendInputParams opener = exchange.lastOpener.get().input();
        assertEquals("valid-bootstrap", opener.message().messageId());
        String provisionalTaskId = opener.artifactUpdates().get(0).taskId();
        assertTrue(provisionalTaskId == null || provisionalTaskId.isBlank(),
                "the valid bootstrap opener keeps its blank provisional update IDs");
        assertEquals("valid-bootstrap", opening.getTask().getHistory(0).getMessageId());
        response.cancel("test complete");
    }

    @Test
    void silentRetainedCursorAttachAcceptsItsFirstUplinkWithoutUnrelatedOutput() throws Exception {
        TestLiveExchange exchange = new TestLiveExchange(new ManualPublisher());
        startFixture(requestHandler(exchange));
        ClientObserver response = new ClientObserver();
        StreamObserver<StreamRequest> input = openClient(response, true);
        assertTrue(response.headers.await(5, TimeUnit.SECONDS));
        input.onNext(subscribe(1L));
        assertTrue(await(exchange::isBound), "the retained-cursor subscribe binds the exchange");
        assertNull(response.frames.poll(250, TimeUnit.MILLISECONDS),
                "a retained cursor at the idle head has headers and no task-bearing frame");
        input.onNext(send("first-uplink", "", "task-1", "context-1"));
        assertTrue(await(() -> exchange.inputCount.get() == 1),
                "the bound exchange accepts the first uplink without a baseline or unrelated output");
        assertEquals("first-uplink", exchange.lastInput.get().message().messageId());
        assertNull(response.frames.poll(250, TimeUnit.MILLISECONDS),
                "no frame is emitted before or after the silent-attach first uplink");
        response.cancel("test complete");
    }

    @Test
    void authenticatedListenerRejectsMissingCredentialsBeforeLiveExchangeEntry() throws Exception {
        RequestHandler requestHandler = requestHandler(new TestLiveExchange(new ManualPublisher()));
        startFixture(requestHandler);
        ClientObserver response = new ClientObserver();
        StreamObserver<StreamRequest> input = openClient(response, false);
        assertTrue(response.terminal.await(5, TimeUnit.SECONDS));
        assertEquals(Status.Code.UNAUTHENTICATED, Status.fromThrowable(response.failure).getCode());
        verify(requestHandler, never()).onOpenLiveExchange(any());
        input.onCompleted();
    }

    private FixtureHandler startFixture(RequestHandler requestHandler) throws Exception {
        return startFixture(requestHandler, null, null, null);
    }

    private FixtureHandler startFixture(RequestHandler requestHandler, CountDownLatch invocationHeld,
            CountDownLatch allowInvocation, @org.jspecify.annotations.Nullable ReadinessGate readiness) throws Exception {
        return startFixture(requestHandler, List.of(fixtureRegistration(null)), invocationHeld, allowInvocation, readiness);
    }

    private FixtureHandler startFixture(RequestHandler requestHandler, List<InterfaceRegistration> registrations)
            throws Exception {
        return startFixture(requestHandler, registrations, null, null, null);
    }

    private FixtureHandler startFixture(RequestHandler requestHandler, List<InterfaceRegistration> registrations,
            @org.jspecify.annotations.Nullable CountDownLatch invocationHeld,
            @org.jspecify.annotations.Nullable CountDownLatch allowInvocation,
            @org.jspecify.annotations.Nullable ReadinessGate readiness) throws Exception {
        FixtureHandler handler = new FixtureHandler(requestHandler, registrations, invocationHeld, allowInvocation);
        fixtureHandlers.add(handler);
        server = ServerBuilder.forPort(0).addService(handler)
                .intercept(new EarlyHeadersInterceptor())
                .intercept(new AuthenticationInterceptor())
                .intercept(new VersionInterceptor())
                .intercept(new ReadinessInterceptor(readiness))
                .build().start();
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        return handler;
    }

    private static InterfaceRegistration fixtureRegistration(@org.jspecify.annotations.Nullable String tenant) {
        return new InterfaceRegistration(TransportProtocol.GRPC, "grpc://127.0.0.1", tenant,
                Set.of("1.1"), true, true);
    }

    private StreamObserver<StreamRequest> openClient(ClientObserver response, boolean authenticated) {
        Metadata headers = new Metadata();
        headers.put(VERSION_HEADER, "1.1");
        if (authenticated) {
            headers.put(AUTH_HEADER, "Bearer fixture");
        }
        A2AServiceGrpc.A2AServiceStub stub = A2AServiceGrpc.newStub(channel)
                .withInterceptors(io.grpc.stub.MetadataUtils.newAttachHeadersInterceptor(headers),
                        headersInterceptor(response));
        return stub.sendLiveMessage(response);
    }

    private static ClientInterceptor headersInterceptor(ClientObserver response) {
        return new ClientInterceptor() {
            @Override
            public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> method,
                    CallOptions callOptions, Channel next) {
                ClientCall<ReqT, RespT> call = next.newCall(method, callOptions);
                return new ForwardingClientCall.SimpleForwardingClientCall<>(call) {
                    @Override
                    public void start(Listener<RespT> listener, Metadata headers) {
                        super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                            @Override
                            public void onHeaders(Metadata responseHeaders) {
                                response.headers.countDown();
                                super.onHeaders(responseHeaders);
                            }
                        }, headers);
                    }
                };
            }
        };
    }

    private static RequestHandler requestHandler(TestLiveExchange exchange) {
        return requestHandler(exchange, null);
    }

    private static RequestHandler requestHandler(TestLiveExchange exchange,
            @org.jspecify.annotations.Nullable AtomicReference<ServerCallStreamObserver<StreamResponse>> responseReference) {
        RequestHandler handler = mock(RequestHandler.class, CALLS_REAL_METHODS);
        org.mockito.Mockito.doAnswer(invocation -> {
            if (responseReference != null) {
                ServerCallContext context = invocation.getArgument(0);
                Object observer = context.getState().get("grpc_response_observer");
                if (observer instanceof ServerCallStreamObserver<?> callObserver) {
                    @SuppressWarnings("unchecked")
                    ServerCallStreamObserver<StreamResponse> typedObserver =
                            (ServerCallStreamObserver<StreamResponse>) callObserver;
                    responseReference.set(typedObserver);
                }
            }
            return exchange;
        }).when(handler).onOpenLiveExchange(any());
        return handler;
    }

    private static RequestHandler requestHandler(List<TestLiveExchange> exchanges) {
        RequestHandler handler = mock(RequestHandler.class, CALLS_REAL_METHODS);
        AtomicInteger next = new AtomicInteger();
        org.mockito.Mockito.doAnswer(invocation -> exchanges.get(next.getAndIncrement()))
                .when(handler).onOpenLiveExchange(any());
        return handler;
    }

    private static StreamRequest send(String messageId) {
        return StreamRequest.newBuilder().setSendMessage(SendMessageRequest.newBuilder()
                .setMessage(org.a2aproject.sdk.grpc.Message.newBuilder().setMessageId(messageId)
                        .setRole(Role.ROLE_USER).addParts(Part.newBuilder().setText(messageId))))
                .build();
    }

    private static StreamRequest send(String messageId, String tenant,
            @org.jspecify.annotations.Nullable String taskId,
            @org.jspecify.annotations.Nullable String contextId) {
        var message = org.a2aproject.sdk.grpc.Message.newBuilder().setMessageId(messageId)
                .setRole(Role.ROLE_USER).addParts(Part.newBuilder().setText(messageId));
        if (taskId != null) {
            message.setTaskId(taskId);
        }
        if (contextId != null) {
            message.setContextId(contextId);
        }
        return StreamRequest.newBuilder().setTenant(tenant).setSendMessage(SendMessageRequest.newBuilder()
                .setTenant(tenant).setMessage(message)).build();
    }

    private static StreamRequest sendWithArtifact(String messageId, String taskId, String contextId,
            String artifactId, long generation) {
        var message = org.a2aproject.sdk.grpc.Message.newBuilder().setMessageId(messageId)
                .setTaskId(taskId).setContextId(contextId).setRole(Role.ROLE_USER)
                .addParts(Part.newBuilder().setText(messageId));
        return StreamRequest.newBuilder().setSendMessage(SendMessageRequest.newBuilder().setMessage(message)
                .addArtifactUpdates(artifactUpdate(taskId, contextId, artifactId, generation))).build();
    }

    private static StreamRequest artifactOnly(String taskId, String contextId, String artifactId, long generation) {
        return StreamRequest.newBuilder().setSendMessage(SendMessageRequest.newBuilder()
                .addArtifactUpdates(artifactUpdate(taskId, contextId, artifactId, generation))).build();
    }

    private static TaskArtifactUpdateEvent artifactUpdate(String taskId, String contextId,
            String artifactId, long generation) {
        return TaskArtifactUpdateEvent.newBuilder().setTaskId(taskId).setContextId(contextId)
                .setArtifact(Artifact.newBuilder().setArtifactId(artifactId).setRole(Role.ROLE_USER)
                        .addParts(Part.newBuilder().setText(artifactId)))
                .setGeneration(generation).setAppend(false).setLastChunk(true).build();
    }

    private static StreamRequest subscribe(Long cursor) {
        org.a2aproject.sdk.grpc.SubscribeToTaskRequest.Builder subscribe =
                org.a2aproject.sdk.grpc.SubscribeToTaskRequest.newBuilder().setId("task-1");
        if (cursor != null) {
            subscribe.setLastSeenGeneration(cursor);
        }
        return StreamRequest.newBuilder().setSubscribe(subscribe).build();
    }

    private static TaskMessageUpdateEvent messageUpdate(String messageId, long generation) {
        return new TaskMessageUpdateEvent("task-1", "context-1", domainMessage(messageId), null, generation);
    }

    private static Task terminalTask(long generation) {
        return Task.builder().id("task-1").contextId("context-1")
                .status(new TaskStatus(org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED, null, null))
                .history(List.of(domainMessage("accepted"))).generation(generation).build();
    }

    private static Message domainMessage(String messageId) {
        return new Message(Message.Role.ROLE_USER, List.of(new org.a2aproject.sdk.spec.TextPart(messageId)),
                messageId, "context-1", "task-1", null, null, null);
    }

    private static boolean await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    private static void await(@org.jspecify.annotations.Nullable CountDownLatch latch) {
        if (latch == null) {
            return;
        }
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class FixtureHandler extends GrpcHandler {
        private final RequestHandler requestHandler;
        private final List<InterfaceRegistration> registrations;
        private final AtomicInteger releasedAdmissions = new AtomicInteger();
        private final AtomicInteger releasedContextResources = new AtomicInteger();
        private final CountDownLatch invocationHeld;
        private final CountDownLatch allowInvocation;
        private final AtomicInteger invocationHolds = new AtomicInteger();
        private final ExecutorService controlWorker = Executors.newSingleThreadExecutor();
        private final AtomicReference<Context> grpcContext = new AtomicReference<>();

        private FixtureHandler(RequestHandler requestHandler, InterfaceRegistration registration) {
            this(requestHandler, registration, null, null);
        }

        private FixtureHandler(RequestHandler requestHandler, InterfaceRegistration registration,
                @org.jspecify.annotations.Nullable CountDownLatch invocationHeld,
                @org.jspecify.annotations.Nullable CountDownLatch allowInvocation) {
            this(requestHandler, List.of(registration), invocationHeld, allowInvocation);
        }

        private FixtureHandler(RequestHandler requestHandler, List<InterfaceRegistration> registrations,
                @org.jspecify.annotations.Nullable CountDownLatch invocationHeld,
                @org.jspecify.annotations.Nullable CountDownLatch allowInvocation) {
            this.requestHandler = requestHandler;
            this.registrations = List.copyOf(registrations);
            this.invocationHeld = invocationHeld;
            this.allowInvocation = allowInvocation;
        }

        @Override
        protected RequestHandler getRequestHandler() {
            return requestHandler;
        }

        @Override
        protected AgentCard getAgentCard() {
            return AgentCard.builder().name("fixture").description("fixture").version("1")
                    .supportedInterfaces(List.of())
                    .capabilities(AgentCapabilities.builder().streaming(true).userArtifacts(true).build())
                    .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text"))
                    .skills(List.of()).build();
        }

        @Override
        protected AgentCard getExtendedAgentCard() {
            return getAgentCard();
        }

        @Override
        protected CallContextFactory getCallContextFactory() {
            return new CallContextFactory() {
                @Override
                public <V> ServerCallContext create(StreamObserver<V> observer) {
                    return new ServerCallContext(UnauthenticatedUser.INSTANCE,
                            Map.of("grpc_response_observer", observer), Set.of(), "1.1");
                }
            };
        }

        @Override
        protected java.util.concurrent.Executor getExecutor() {
            return Runnable::run;
        }

        @Override
        protected boolean isLiveFixtureEnabled() {
            return true;
        }

        @Override
        protected String getLiveFixtureEndpoint() {
            return registrations.get(0).endpoint();
        }

        @Override
        protected InterfaceRegistration getLiveFixtureRegistration(String tenant) {
            return registrations.stream().filter(registration ->
                    Objects.equals(registration.tenant(), AgentCardResolver.normalizeTenantForResolution(tenant)))
                    .findFirst().orElse(null);
        }

        @Override
        protected AgentCard getLiveFixtureAgentCard(String tenant, InterfaceRegistration registration) {
            return AgentCard.builder(getAgentCard()).supportedInterfaces(registration.supportedInterfaces()).build();
        }

        @Override
        protected AutoCloseable admitLiveFixtureCall() {
            return () -> {
                releasedAdmissions.incrementAndGet();
                releasedContextResources.incrementAndGet();
            };
        }

        @Override
        protected void executeLiveFixtureControl(AutoCloseable admission, Runnable callback, Runnable skipped) {
            Context current = Context.current();
            Context captured = grpcContext.updateAndGet(existing -> existing == null ? current : existing);
            controlWorker.execute(() -> {
                Context previous = captured.attach();
                try {
                    if (invocationHeld != null && invocationHolds.getAndIncrement() == 0) {
                        invocationHeld.countDown();
                        await(allowInvocation);
                    }
                    callback.run();
                } finally {
                    captured.detach(previous);
                }
            });
        }

        private void close() {
            controlWorker.shutdownNow();
        }
    }

    private static final class TestLiveExchange implements LiveRequestExchange {
        private final ManualPublisher publisher;
        private final AtomicInteger openAttempts = new AtomicInteger();
        private final AtomicInteger closeCount = new AtomicInteger();
        private final AtomicInteger inputCount = new AtomicInteger();
        private final AtomicReference<String> lastInputTenant = new AtomicReference<>();
        private final AtomicReference<org.a2aproject.sdk.spec.SendInputParams> lastInput = new AtomicReference<>();
        private final AtomicReference<LiveOpenParams> lastOpener = new AtomicReference<>();
        private final CountDownLatch closedLatch = new CountDownLatch(1);
        private final @org.jspecify.annotations.Nullable CountDownLatch openerEntered;
        private final @org.jspecify.annotations.Nullable CountDownLatch allowOpenerReturn;
        private volatile boolean bound;
        private volatile boolean closed;

        private TestLiveExchange(ManualPublisher publisher) {
            this(publisher, null, null);
        }

        private TestLiveExchange(ManualPublisher publisher,
                @org.jspecify.annotations.Nullable CountDownLatch openerEntered,
                @org.jspecify.annotations.Nullable CountDownLatch allowOpenerReturn) {
            this.publisher = publisher;
            this.openerEntered = openerEntered;
            this.allowOpenerReturn = allowOpenerReturn;
        }

        @Override
        public LiveOpenResult open(LiveOpenParams opener) {
            openAttempts.incrementAndGet();
            lastOpener.set(opener);
            if (opener.input() != null && opener.input().message() != null
                    && opener.input().message().messageId().startsWith("reject")) {
                throw new InvalidParamsError("rejected opening message");
            }
            if (openerEntered != null) {
                openerEntered.countDown();
                await(allowOpenerReturn);
            }
            bound = true;
            if (opener.subscription() != null && opener.subscription().lastSeenGeneration() != null) {
                return new LiveOpenResult("task-1", null, 1, 0, 0);
            }
            String openingMessageId = opener.input() == null || opener.input().message() == null
                    ? "accepted" : opener.input().message().messageId();
            Task baseline = baselineTask(openingMessageId);
            publisher.emit(baseline);
            return new LiveOpenResult("task-1", baseline, 1, 1, 1);
        }

        @Override
        public org.a2aproject.sdk.server.requesthandlers.LiveAcceptanceResult submitInput(
                org.a2aproject.sdk.spec.SendInputParams input) {
            inputCount.incrementAndGet();
            lastInputTenant.set(input.tenant());
            lastInput.set(input);
            Task snapshot = baselineTask(input.message() == null ? "accepted" : input.message().messageId());
            return new org.a2aproject.sdk.server.requesthandlers.LiveAcceptanceResult(snapshot,
                    new LiveInput.BatchRange(2, 2));
        }

        @Override
        public Flow.Publisher<StreamingEventKind> observation() {
            return publisher;
        }

        @Override
        public boolean isBound() {
            return bound && !closed;
        }

        @Override
        public void close() {
            closed = true;
            closeCount.incrementAndGet();
            closedLatch.countDown();
            publisher.close();
        }

        private static Task baselineTask(String messageId) {
            return Task.builder().id("task-1").contextId("context-1")
                    .status(new TaskStatus(org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING, null, null))
                    .history(List.of(domainMessage(messageId))).generation(1).build();
        }
    }

    private static final class ManualPublisher implements Flow.Publisher<StreamingEventKind> {
        private final ArrayDeque<StreamingEventKind> pending = new ArrayDeque<>();
        private Flow.Subscriber<? super StreamingEventKind> subscriber;
        private long demand;
        private boolean cancelled;
        private final AtomicInteger subscriptions = new AtomicInteger();
        private final boolean throwOnRequest;

        private ManualPublisher() {
            this(false);
        }

        private ManualPublisher(boolean throwOnRequest) {
            this.throwOnRequest = throwOnRequest;
        }

        @Override
        public synchronized void subscribe(Flow.Subscriber<? super StreamingEventKind> subscriber) {
            subscriptions.incrementAndGet();
            this.subscriber = subscriber;
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long amount) {
                    if (throwOnRequest) {
                        throw new IllegalStateException("controlled observation demand failure");
                    }
                    synchronized (ManualPublisher.this) {
                        demand += amount;
                    }
                    drain();
                }

                @Override
                public void cancel() {
                    synchronized (ManualPublisher.this) {
                        cancelled = true;
                    }
                }
            });
        }

        private synchronized void emit(StreamingEventKind event) {
            pending.addLast(event);
            drain();
        }

        private void drain() {
            while (true) {
                StreamingEventKind next;
                Flow.Subscriber<? super StreamingEventKind> target;
                synchronized (this) {
                    if (cancelled || subscriber == null || demand == 0 || pending.isEmpty()) {
                        return;
                    }
                    demand--;
                    next = pending.removeFirst();
                    target = subscriber;
                }
                target.onNext(next);
            }
        }

        private synchronized void close() {
            cancelled = true;
        }
    }

    private static final class ClientObserver implements ClientResponseObserver<StreamRequest, StreamResponse> {
        private final CountDownLatch headers = new CountDownLatch(1);
        private final CountDownLatch completed = new CountDownLatch(1);
        private final CountDownLatch terminal = new CountDownLatch(1);
        private final BlockingQueue<StreamResponse> frames = new LinkedBlockingQueue<>();
        private final List<StreamResponse> received = new CopyOnWriteArrayList<>();
        private volatile ClientCallStreamObserver<StreamRequest> call;
        private volatile Throwable failure;

        @Override
        public void beforeStart(ClientCallStreamObserver<StreamRequest> requestStream) {
            call = requestStream;
            requestStream.disableAutoRequestWithInitial(1);
        }

        @Override
        public void onNext(StreamResponse value) {
            received.add(value);
            frames.add(value);
        }

        @Override
        public void onError(Throwable failure) {
            this.failure = failure;
            terminal.countDown();
        }

        @Override
        public void onCompleted() {
            completed.countDown();
            terminal.countDown();
        }

        private StreamResponse takeFrame() throws InterruptedException {
            StreamResponse frame = frames.poll(5, TimeUnit.SECONDS);
            assertTrue(frame != null, "expected a live response frame; call failure was " + failure);
            if (call != null) {
                call.request(1);
            }
            return frame;
        }

        private void cancel(String message) {
            ClientCallStreamObserver<StreamRequest> current = call;
            assertTrue(current != null);
            current.cancel(message, null);
        }
    }

    private static final class VersionInterceptor implements ServerInterceptor {
        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            String version = headers.get(VERSION_HEADER);
            Context context = Context.current().withValue(GrpcContextKeys.VERSION_HEADER_KEY, version);
            return Contexts.interceptCall(context, call, headers, next);
        }
    }

    private static final class AuthenticationInterceptor implements ServerInterceptor {
        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            if (!"Bearer fixture".equals(headers.get(AUTH_HEADER))) {
                call.close(Status.UNAUTHENTICATED, new Metadata());
                return new ServerCall.Listener<>() { };
            }
            return next.startCall(call, headers);
        }
    }

    private static final class EarlyHeadersInterceptor implements ServerInterceptor {
        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            if (!A2AServiceGrpc.getSendLiveMessageMethod().getFullMethodName()
                    .equals(call.getMethodDescriptor().getFullMethodName())) {
                return next.startCall(call, headers);
            }
            call.sendHeaders(new Metadata());
            ServerCall<ReqT, RespT> wrapped = new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
                @Override
                public void sendHeaders(Metadata responseHeaders) {
                    // The fixture already sent this call's headers before the first frame.
                }
            };
            return next.startCall(wrapped, headers);
        }
    }

    private static final class ReadinessGate {
        private final java.util.concurrent.atomic.AtomicBoolean ready =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        private final AtomicReference<@org.jspecify.annotations.Nullable Runnable> onReady = new AtomicReference<>();

        private void setReady(boolean ready) {
            this.ready.set(ready);
            if (ready) {
                Runnable callback = onReady.get();
                if (callback != null) {
                    callback.run();
                }
            }
        }
    }

    private static final class ReadinessInterceptor implements ServerInterceptor {
        private final @org.jspecify.annotations.Nullable ReadinessGate readiness;

        private ReadinessInterceptor(@org.jspecify.annotations.Nullable ReadinessGate readiness) {
            this.readiness = readiness;
        }

        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            if (readiness == null || !A2AServiceGrpc.getSendLiveMessageMethod().getFullMethodName()
                    .equals(call.getMethodDescriptor().getFullMethodName())) {
                return next.startCall(call, headers);
            }
            ServerCall<ReqT, RespT> wrapped = new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
                @Override
                public boolean isReady() {
                    return readiness.ready.get();
                }
            };
            ServerCall.Listener<ReqT> listener = next.startCall(wrapped, headers);
            readiness.onReady.set(listener::onReady);
            return listener;
        }
    }

}
