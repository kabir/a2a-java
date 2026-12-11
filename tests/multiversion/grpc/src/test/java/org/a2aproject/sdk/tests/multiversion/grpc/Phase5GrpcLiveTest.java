package org.a2aproject.sdk.tests.multiversion.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.inject.Inject;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.InputOutcome;
import org.a2aproject.sdk.client.LiveSession;
import org.a2aproject.sdk.client.LiveSessionOptions;
import org.a2aproject.sdk.client.ObservationEnd;
import org.a2aproject.sdk.client.ObservationUpdate;
import org.a2aproject.sdk.client.ViewSync;
import org.a2aproject.sdk.client.transport.grpc.GrpcManagedChannelOptions;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransport;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransportConfigBuilder;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.server.apps.common.AgentExecutorProducer;
import org.a2aproject.sdk.server.apps.common.Phase5LiveScenarios;
import org.a2aproject.sdk.server.config.A2AConfigProvider;
import org.a2aproject.sdk.server.grpc.quarkus.ReferenceLiveControlAdmission;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Public SDK subscribe and message-only live inputs against T06's private duplex fixture. */
@QuarkusTest
@TestProfile(Phase5GrpcLiveTestProfile.class)
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class Phase5GrpcLiveTest {
    private static final String BASIC_AUTH = "Basic dGVzdHVzZXI6dGVzdHBhc3M=";

    @Inject
    ReferenceLiveControlAdmission liveAdmission;

    @Inject
    TaskStore taskStore;

    @Inject
    A2AConfigProvider configProvider;

    @Test
    void retainedCursorIsReadyWithoutBaselineThenCursorlessAttachDeliversFreshInputOnce() throws Exception {
        assertTrue(taskStore instanceof InMemoryTaskStore,
                "the public duplex integration uses the reference in-memory task authority");
        assertEquals("true", configProvider.getOptionalValue("a2a.execution.live-cohort.enabled").orElse("missing"),
                "the T06 profile property must reach the SDK config provider");
        assertTrue(((InMemoryTaskStore) taskStore).liveCohortEnabled(),
                "the T06 profile must enable live-cohort claims on the in-memory authority");
        Phase5LiveScenarios.reset();
        Phase5GrpcLiveWireProbe.reset();
        Client client = Client.builder(card())
                .withTransport(GrpcTransport.class, new GrpcTransportConfigBuilder()
                        .managedChannel(GrpcManagedChannelOptions.builder().usePlaintext()
                                .authentication(Map.of("authorization", BASIC_AUTH)).build())
                        .enableLiveFixture())
                .clientConfig(new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true).build())
                .build();
        LiveSession opener = null;
        LiveSession retained = null;
        LiveSession baseline = null;
        Phase5GrpcLiveWireProbe.Trace retainedTrace = null;
        Phase5GrpcLiveWireProbe.Trace baselineTrace = null;
        try {
            SendInputParams openingInput = input("p5-live-opener", null, null);
            Phase5GrpcLiveWireProbe.Trace openerTrace = Phase5GrpcLiveWireProbe.expect(
                    org.a2aproject.sdk.server.requesthandlers.LiveOpenParams.input(openingInput), false, false);
            opener = client.openLive(LiveOpenParams.sendInput(openingInput), null,
                    LiveSessionOptions.builder().openingTimeout(Duration.ofSeconds(20))
                            .inputTimeout(Duration.ofSeconds(20)).build());
            opener.ready().toCompletableFuture().get(15, TimeUnit.SECONDS);
            InputOutcome openingOutcome = opener.openingInput().result().toCompletableFuture()
                    .get(20, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.COMMITTED, openingOutcome.kind());
            assertEquals(InputOutcome.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT, openingOutcome.evidence());
            assertTrue(Phase5LiveScenarios.await(AgentExecutorProducer.PHASE5_LIVE_READY::get,
                    Duration.ofSeconds(15)), "live executor did not take ownership of its task");
            assertNotNull(AgentExecutorProducer.PHASE5_LIVE_CONTEXT_VALUE.get(),
                    "the retained CDI request context must reach the live executor");
            assertTrue(openerTrace.awaitOpener(10, TimeUnit.SECONDS), "the message opener did not reach gRPC");
            assertEquals(1, openerTrace.openerFrames());
            assertEquals(0, openerTrace.subsequentFrames());

            var task = opener.observation().currentView().task();
            assertNotNull(task, "the opening Task must establish a baseline");
            ObserveTaskParams retainedParams = new ObserveTaskParams(task.id(), task.generation(), null);
            retainedTrace = Phase5GrpcLiveWireProbe.expect(
                    org.a2aproject.sdk.server.requesthandlers.LiveOpenParams.subscribe(retainedParams), false, false);
            retained = client.openLive(LiveOpenParams.subscribe(retainedParams), null,
                    LiveSessionOptions.builder().openingTimeout(Duration.ofSeconds(20))
                            .inputTimeout(Duration.ofMillis(400)).build());
            retained.ready().toCompletableFuture().get(15, TimeUnit.SECONDS);
            assertTrue(retainedTrace.awaitOpener(10, TimeUnit.SECONDS), "the retained Subscribe opener was not received");
            assertTrue(retainedTrace.awaitAttached(10, TimeUnit.SECONDS),
                    "the delegated exchange did not bind the retained cursor");
            assertEquals(task.id(), retainedTrace.attachedTaskId());
            assertEquals(ViewSync.NO_BASELINE, retained.observation().currentView().sync());
            String deniedId = "p5-live-denied-retained-input";
            var denied = retained.sendInput(input(deniedId, task.id(), task.contextId()), null);
            InputOutcome deniedOutcome = denied.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.NOT_SENT, deniedOutcome.kind());
            assertEquals(InputOutcome.Evidence.PRE_DISPATCH, deniedOutcome.evidence());
            assertTrue(deniedOutcome.cause() instanceof TimeoutException,
                    "the input queued behind NO_BASELINE must expire before dispatch");
            assertFalse(retained.observation().completion().toCompletableFuture().isDone(),
                    "the retained observation remains open while its input expires");
            retained.halfCloseInput().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertTrue(retainedTrace.awaitHalfClosed(10, TimeUnit.SECONDS),
                    "the server did not observe retained-session half-close");
            assertEquals(1, retainedTrace.openerFrames(), "the retained call must contain one Subscribe opener");
            assertEquals(0, retainedTrace.subsequentFrames(), "the expired input must write no later frame");
            assertFalse(retainedTrace.subsequentMessageIds().contains(deniedId));
            assertTrue(Phase5LiveScenarios.deliveredMessageIds().isEmpty(),
                    "the denied input must not reach the live executor");

            retained.close();
            retained = null;
            assertTrue(retainedTrace.awaitReleased(10, TimeUnit.SECONDS),
                    "closing the retained observation must release the server exchange");
            assertTrue(AgentExecutorProducer.PHASE5_LIVE_READY.get(),
                    "detaching the retained observation must leave the original executor alive");

            ObserveTaskParams baselineParams = new ObserveTaskParams(task.id(), null, null);
            baselineTrace = Phase5GrpcLiveWireProbe.expect(
                    org.a2aproject.sdk.server.requesthandlers.LiveOpenParams.subscribe(baselineParams), false, false);
            Phase5GrpcLiveWireProbe.Trace activeBaselineTrace = baselineTrace;
            long openingStart = System.nanoTime();
            LiveSession baselineSession = client.openLive(LiveOpenParams.subscribe(baselineParams), null,
                    LiveSessionOptions.builder().openingTimeout(Duration.ofSeconds(5)).build());
            baseline = baselineSession;
            baselineSession.ready().toCompletableFuture().get(15, TimeUnit.SECONDS);
            assertTrue(baselineTrace.awaitOpener(10, TimeUnit.SECONDS), "the cursorless Subscribe opener was not received");
            assertTrue(baselineTrace.awaitAttached(10, TimeUnit.SECONDS),
                    "the delegated exchange did not bind the cursorless Subscribe");
            assertEquals(task.id(), baselineTrace.attachedTaskId());
            assertTrue(Phase5LiveScenarios.await(() -> baselineViewReady(baselineSession), Duration.ofSeconds(10)),
                    "a cursorless reattach must supply an authoritative Task baseline");
            assertEquals(ViewSync.SYNCHRONIZED, baselineSession.observation().currentView().sync());

            long remaining = TimeUnit.SECONDS.toNanos(5) - (System.nanoTime() - openingStart);
            if (remaining > 0) {
                TimeUnit.NANOSECONDS.sleep(remaining + TimeUnit.MILLISECONDS.toNanos(100));
            }
            assertFalse(baselineSession.observation().completion().toCompletableFuture().isDone(),
                    "a bound session remains open after its opening budget");

            String freshId = "p5-live-fresh-input";
            CountDownLatch updateSeen = new CountDownLatch(1);
            AtomicInteger exactUpdates = new AtomicInteger();
            CopyOnWriteArrayList<TaskMessageUpdateEvent> observedUpdates = new CopyOnWriteArrayList<>();
            baselineSession.observation().updates().subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(ObservationUpdate update) {
                    if (update.event() instanceof TaskMessageUpdateEvent messageUpdate
                            && freshId.equals(messageUpdate.message().messageId())) {
                        observedUpdates.add(messageUpdate);
                        exactUpdates.incrementAndGet();
                        updateSeen.countDown();
                    }
                }

                @Override
                public void onError(Throwable failure) {
                    updateSeen.countDown();
                }

                @Override
                public void onComplete() {
                }
            });
            var input = baselineSession.sendInput(input(freshId, task.id(), task.contextId()), null);
            InputOutcome outcome = input.result().toCompletableFuture().get(20, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.COMMITTED, outcome.kind());
            assertEquals(InputOutcome.Evidence.EXACT_MESSAGE_UPDATE, outcome.evidence());
            assertTrue(updateSeen.await(10, TimeUnit.SECONDS), "the authoritative message update was not published");
            assertEquals(1, exactUpdates.get(), "the authoritative message update must be observed once");
            assertEquals(task.id(), observedUpdates.get(0).taskId());
            assertTrue(Phase5LiveScenarios.await(() -> Phase5LiveScenarios.deliveredMessageIds().size() == 1,
                    Duration.ofSeconds(15)), "the executor did not consume the fresh message");
            assertEquals(List.of(freshId), Phase5LiveScenarios.deliveredMessageIds());
            assertTrue(Phase5LiveScenarios.await(() -> activeBaselineTrace.subsequentFrames() == 1,
                    Duration.ofSeconds(10)), "exactly one fresh input frame must cross the gRPC boundary");
            baselineSession.halfCloseInput().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertTrue(baselineTrace.awaitHalfClosed(10, TimeUnit.SECONDS),
                    "the server did not observe cursorless-session half-close");
            baselineSession.close();
            baseline = null;
            assertTrue(baselineTrace.awaitReleased(10, TimeUnit.SECONDS),
                    "the cursorless server exchange did not release at cleanup");
            assertEquals(1, baselineTrace.openerFrames());
            assertEquals(1, baselineTrace.subsequentFrames());
            assertEquals(List.of(freshId), baselineTrace.subsequentMessageIds());
            assertEquals(1, observedUpdates.size());
            assertEquals(task.id(), observedUpdates.get(0).taskId());
            assertEquals(freshId, observedUpdates.get(0).message().messageId());
            assertEquals(List.of(freshId), Phase5LiveScenarios.deliveredMessageIds());
        } finally {
            if (baseline != null) {
                baseline.close();
            }
            if (retained != null) {
                retained.close();
            }
            if (opener != null) {
                opener.close();
            }
            client.close();
            Phase5LiveScenarios.await(() -> liveAdmission.activeCallCount() == 0, Duration.ofSeconds(10));
            Phase5LiveScenarios.quietReplies = false;
            Phase5GrpcLiveWireProbe.reset();
        }
    }

    @Test
    void earlyHeadersBeforeRejectedSubscribeKeepAnOpenerOnlyWireTrace() throws Exception {
        Phase5GrpcLiveWireProbe.reset();
        Client client = Client.builder(card())
                .withTransport(GrpcTransport.class, new GrpcTransportConfigBuilder()
                        .managedChannel(GrpcManagedChannelOptions.builder().usePlaintext()
                                .authentication(Map.of("authorization", BASIC_AUTH)).build())
                        .enableLiveFixture())
                .clientConfig(new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true).build())
                .build();
        String missingTaskId = "p5-live-missing-task";
        ObserveTaskParams openerParams = new ObserveTaskParams(missingTaskId, null, null);
        Phase5GrpcLiveWireProbe.Trace trace = Phase5GrpcLiveWireProbe.expect(
                org.a2aproject.sdk.server.requesthandlers.LiveOpenParams.subscribe(openerParams), true, true);
        LiveSession rejected = null;
        try {
            rejected = client.openLive(LiveOpenParams.subscribe(openerParams), null,
                    LiveSessionOptions.builder().openingTimeout(Duration.ofSeconds(15))
                            .inputTimeout(Duration.ofSeconds(10)).build());
            var pending = rejected.sendInput(input("p5-live-rejected-pending", missingTaskId, null), null);
            assertTrue(trace.awaitEarlyHeaders(10, TimeUnit.SECONDS), "the peer did not send early response headers");
            assertTrue(trace.awaitOpener(5, TimeUnit.SECONDS), "the rejected Subscribe opener was not observed");
            rejected.ready().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(0, trace.subsequentFrames());
            trace.releaseOpener();

            InputOutcome pendingOutcome = pending.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.NOT_SENT, pendingOutcome.kind());
            assertEquals(InputOutcome.Evidence.PRE_DISPATCH, pendingOutcome.evidence());
            ObservationEnd end = rejected.observation().completion().toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            assertEquals(ObservationEnd.Kind.FAILED, end.kind(),
                    "early headers may establish readiness, but the rejected opener must fail observation");
            rejected.close();
            rejected = null;
            assertTrue(trace.awaitReleased(10, TimeUnit.SECONDS), "the rejected call did not release on the server");
            assertEquals(1, trace.openerFrames());
            assertEquals(0, trace.subsequentFrames(), "the queued input must remain off wire after rejection");
            assertFalse(trace.subsequentMessageIds().contains("p5-live-rejected-pending"));
        } finally {
            trace.releaseOpener();
            if (rejected != null) {
                rejected.close();
            }
            client.close();
            Phase5GrpcLiveWireProbe.reset();
        }
    }

    private static boolean baselineViewReady(LiveSession session) {
        return session.observation().currentView().task() != null;
    }

    private static SendInputParams input(String id, String taskId, String contextId) {
        Message message = Message.builder().messageId(id).role(Message.Role.ROLE_USER).taskId(taskId)
                .contextId(contextId).parts(new TextPart(id)).build();
        return SendInputParams.from(new MessageSendParams(message, null, null));
    }

    private static AgentCard card() {
        return AgentCard.builder().name("P5 gRPC live fixture").description("Private process-local test endpoint")
                .version("test").supportedInterfaces(List.of(new AgentInterface(TransportProtocol.GRPC.asString(),
                        "localhost:8081", null, "1.1")))
                .capabilities(AgentCapabilities.builder().streaming(true).build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of()).build();
    }
}
