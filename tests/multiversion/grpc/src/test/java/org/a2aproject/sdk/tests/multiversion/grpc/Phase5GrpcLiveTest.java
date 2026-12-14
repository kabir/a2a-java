package org.a2aproject.sdk.tests.multiversion.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
import org.a2aproject.sdk.server.PublicAgentCard;
import org.a2aproject.sdk.server.tasks.AtomicTaskStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.InMemoryWebhookDispatchGate;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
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
    @PublicAgentCard
    AgentCard publicAgentCard;

    @Inject
    TaskStore taskStore;

    @Inject
    InMemoryWebhookDispatchGate webhookDispatchGate;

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
        AgentCard privateFixtureCard = Phase5GrpcFixtureCards.resolve(publicAgentCard,
                ((InMemoryTaskStore) taskStore).liveCohortEnabled());
        assertTrue(privateFixtureCard.capabilities().userArtifacts(),
                "user artifact input is advertised by the effective private fixture card");
        assertTrue(privateFixtureCard.supportedInterfaces().stream()
                .anyMatch(descriptor -> "grpc://p5-live-private".equals(descriptor.url())),
                "the user artifact capability is attached to the private fixture tuple");
        assertFalse(publicAgentCard.capabilities().userArtifacts(),
                "ordinary public discovery keeps userArtifacts disabled");
        assertFalse(publicAgentCard.supportedInterfaces().stream()
                .anyMatch(descriptor -> "grpc://p5-live-private".equals(descriptor.url())),
                "ordinary public discovery does not expose the private fixture tuple");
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

    @Test
    void laterMixedAndArtifactBatchesCommitInOrderButPublicHandlesStayIndeterminate() throws Exception {
        assertTrue(taskStore instanceof InMemoryTaskStore);
        Phase5LiveScenarios.reset();
        Phase5GrpcLiveWireProbe.reset();
        Client client = liveClient();
        LiveSession session = null;
        try {
            SendInputParams opening = input("t07a-batch-opener", null, null);
            Phase5GrpcLiveWireProbe.Trace openerTrace = Phase5GrpcLiveWireProbe.expect(
                    org.a2aproject.sdk.server.requesthandlers.LiveOpenParams.input(opening), false, false);
            session = client.openLive(LiveOpenParams.sendInput(opening), null,
                    LiveSessionOptions.builder().maxPendingInputs(1).inputTimeout(Duration.ofSeconds(2))
                            .openingTimeout(Duration.ofSeconds(15)).build());
            session.ready().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.COMMITTED,
                    session.openingInput().result().toCompletableFuture().get(10, TimeUnit.SECONDS).kind());
            assertTrue(Phase5LiveScenarios.await(AgentExecutorProducer.PHASE5_LIVE_READY::get,
                    Duration.ofSeconds(10)));
            Task baseline = session.observation().currentView().task();
            assertNotNull(baseline);
            List<org.a2aproject.sdk.spec.StreamingEventKind> events = new CopyOnWriteArrayList<>();
            CountDownLatch artifactEvents = new CountDownLatch(3);
            session.observation().updates().subscribe(new Flow.Subscriber<>() {
                @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                @Override public void onNext(ObservationUpdate update) {
                    if (update.event() instanceof org.a2aproject.sdk.spec.TaskMessageUpdateEvent
                            || update.event() instanceof TaskArtifactUpdateEvent) {
                        events.add(update.event());
                        if (update.event() instanceof TaskArtifactUpdateEvent) artifactEvents.countDown();
                    }
                }
                @Override public void onError(Throwable failure) { }
                @Override public void onComplete() { }
            });

            TaskArtifactUpdateEvent createArtifact = artifactUpdate(baseline, "t07a-chain", "initial", false, true, 771);
            SendInputParams mixed = SendInputParams.builder().message(message("t07a-mixed", baseline))
                    .artifactUpdates(List.of(createArtifact))
                    .configuration(MessageSendConfiguration.builder().ifGenerationMatch(baseline.generation()).build())
                    .build();
            InputOutcome mixedOutcome = session.sendInput(mixed, null).result().toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.INDETERMINATE, mixedOutcome.kind());
            assertTrue(Phase5LiveScenarios.await(() -> openerTrace.subsequentRequests().size() == 1,
                    Duration.ofSeconds(5)));
            Task afterMixed = ((AtomicTaskStore) taskStore).readSnapshot(baseline.id()).task();
            assertEquals(baseline.generation() + 2, afterMixed.generation(),
                    "wire request was " + openerTrace.subsequentRequests() + "; responses were "
                            + openerTrace.responses());
            assertEquals("t07a-mixed", afterMixed.history().get(afterMixed.history().size() - 1).messageId());
            Artifact created = artifact(afterMixed, "t07a-chain");
            assertEquals(baseline.generation() + 2, created.endGeneration());
            assertTrue(Phase5LiveScenarios.await(() -> Phase5LiveScenarios.deliveredInputs().size() == 1,
                    Duration.ofSeconds(10)));
            var deliveredMixed = Phase5LiveScenarios.deliveredInputs().get(0).input();
            assertEquals("t07a-mixed", deliveredMixed.message().messageId());
            assertEquals(baseline.generation() + 2, deliveredMixed.artifactUpdates().get(0).generation());

            SendInputParams artifactOnly = SendInputParams.builder()
                    .artifactUpdates(List.of(
                            artifactUpdate(baseline, "t07a-chain", "chunk-one", true, false, 881),
                            artifactUpdate(baseline, "t07a-chain", "chunk-two", true, true, 882)))
                    .configuration(MessageSendConfiguration.builder().ifGenerationMatch(afterMixed.generation()).build())
                    .build();
            InputOutcome artifactOutcome = session.sendInput(artifactOnly, null).result().toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.INDETERMINATE, artifactOutcome.kind());
            assertTrue(artifactEvents.await(5, TimeUnit.SECONDS));
            Task afterChunks = ((AtomicTaskStore) taskStore).readSnapshot(baseline.id()).task();
            assertEquals(afterMixed.generation() + 2, afterChunks.generation());
            Artifact appended = artifact(afterChunks, "t07a-chain");
            assertEquals(List.of("initial", "chunk-one", "chunk-two"),
                    appended.parts().stream().map(part -> ((TextPart) part).text()).toList());
            assertEquals(created.startGeneration(), appended.startGeneration());
            assertEquals(afterChunks.generation(), appended.endGeneration());
            assertTrue(Phase5LiveScenarios.await(() -> events.size() == 4, Duration.ofSeconds(5)));
            assertEquals(List.of(TaskMessageUpdateEvent.class, TaskArtifactUpdateEvent.class,
                            TaskArtifactUpdateEvent.class, TaskArtifactUpdateEvent.class),
                    events.stream().map(Object::getClass).toList());
            assertEquals(List.of(baseline.generation() + 1, baseline.generation() + 2,
                            afterMixed.generation() + 1, afterMixed.generation() + 2),
                    events.stream().map(event -> event instanceof TaskMessageUpdateEvent messageEvent
                                    ? messageEvent.generation()
                                    : ((TaskArtifactUpdateEvent) event).generation())
                            .toList(),
                    "the duplex stream emits the message first, then list-ordered artifact mutations");
            List<TaskArtifactUpdateEvent> deliveredChunks =
                    Phase5LiveScenarios.deliveredInputs().get(1).input().artifactUpdates();
            assertEquals(List.of(afterMixed.generation() + 1, afterMixed.generation() + 2),
                    deliveredChunks.stream().map(TaskArtifactUpdateEvent::generation).toList());
            assertEquals(List.of(false, true),
                    deliveredChunks.stream().map(TaskArtifactUpdateEvent::lastChunk).toList());
            assertTrue(events.stream().filter(TaskArtifactUpdateEvent.class::isInstance)
                    .map(TaskArtifactUpdateEvent.class::cast)
                    .anyMatch(event -> Boolean.TRUE.equals(event.lastChunk())));
            assertEquals(1, Phase5LiveScenarios.EXECUTIONS.get(),
                    "subsequent inputs are consumed by the existing executor invocation");

            InputOutcome fresh = session.sendInput(input("t07a-capacity-reused", baseline.id(),
                    baseline.contextId()), null).result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.COMMITTED, fresh.kind());
            assertEquals(InputOutcome.Evidence.EXACT_MESSAGE_UPDATE, fresh.evidence());
            assertTrue(Phase5LiveScenarios.await(() -> Phase5LiveScenarios.deliveredInputs().size() == 3,
                    Duration.ofSeconds(10)));
        } finally {
            if (session != null) session.close();
            client.close();
            Phase5LiveScenarios.await(() -> liveAdmission.activeCallCount() == 0, Duration.ofSeconds(10));
            Phase5GrpcLiveWireProbe.reset();
        }
    }

    @Test
    void guardedBoundCallsCommitOnlyOneBatchAndInvalidTailHasNoEffects() throws Exception {
        assertTrue(taskStore instanceof InMemoryTaskStore);
        Phase5LiveScenarios.reset();
        Phase5GrpcLiveWireProbe.reset();
        Client client = liveClient();
        LiveSession owner = null;
        LiveSession left = null;
        LiveSession right = null;
        Phase5GrpcLiveWireProbe.Trace ownerTrace;
        Phase5GrpcLiveWireProbe.Trace leftTrace;
        Phase5GrpcLiveWireProbe.Trace rightTrace;
        try {
            var ownerOpener = org.a2aproject.sdk.server.requesthandlers.LiveOpenParams
                    .input(input("t07a-guard-opener", null, null));
            ownerTrace = Phase5GrpcLiveWireProbe.expect(ownerOpener, false, false);
            owner = openLiveTask(client, "t07a-guard-opener");
            Task initial = owner.observation().currentView().task();
            assertNotNull(initial);

            SendInputParams seed = SendInputParams.builder()
                    .message(Message.builder(message("phase5:seed-agent-artifact", initial))
                            .messageId("t07a-seed-agent-artifact").build())
                    .artifactUpdates(List.of(artifactUpdate(initial, "t07a-user-owned", "initial user artifact",
                            false, true, 970)))
                    .build();
            assertEquals(InputOutcome.Kind.INDETERMINATE,
                    owner.sendInput(seed, null).result().toCompletableFuture().get(10, TimeUnit.SECONDS).kind());
            assertTrue(Phase5LiveScenarios.await(() -> {
                Task current = ((AtomicTaskStore) taskStore).readSnapshot(initial.id()).task();
                return artifactCount(current, "t07a-agent-owned") == 1;
            }, Duration.ofSeconds(10)), "the live executor seeded an agent-created artifact");
            Task baseline = ((AtomicTaskStore) taskStore).readSnapshot(initial.id()).task();
            assertEquals(Message.Role.ROLE_AGENT, artifact(baseline, "t07a-agent-owned").role());

            var leftParams = new ObserveTaskParams(baseline.id(), null, null);
            var rightParams = new ObserveTaskParams(baseline.id(), null, null);
            leftTrace = Phase5GrpcLiveWireProbe.expect(
                    org.a2aproject.sdk.server.requesthandlers.LiveOpenParams.subscribe(leftParams), false, false);
            rightTrace = Phase5GrpcLiveWireProbe.expect(
                    org.a2aproject.sdk.server.requesthandlers.LiveOpenParams.subscribe(rightParams), false, false);
            left = client.openLive(LiveOpenParams.subscribe(leftParams), null,
                    LiveSessionOptions.builder().maxPendingInputs(1).inputTimeout(Duration.ofSeconds(2)).build());
            right = client.openLive(LiveOpenParams.subscribe(rightParams), null,
                    LiveSessionOptions.builder().maxPendingInputs(1).inputTimeout(Duration.ofSeconds(2)).build());
            left.ready().toCompletableFuture().get(10, TimeUnit.SECONDS);
            right.ready().toCompletableFuture().get(10, TimeUnit.SECONDS);
            LiveSession leftSession = left;
            LiveSession rightSession = right;
            assertTrue(Phase5LiveScenarios.await(() -> leftSession.observation().currentView().task() != null
                    && rightSession.observation().currentView().task() != null, Duration.ofSeconds(10)));

            TaskArtifactUpdateEvent identicalAppend = artifactUpdate(baseline, "t07a-user-owned", "identical append",
                    true, false, 5001);
            ExecutorService appendSubmitters = Executors.newFixedThreadPool(2);
            InputOutcome appendLeft;
            InputOutcome appendRight;
            try {
                CountDownLatch startTogether = new CountDownLatch(1);
                var leftFuture = appendSubmitters.submit(() -> {
                    startTogether.await();
                    return leftSession.sendInput(SendInputParams.builder()
                            .artifactUpdates(List.of(identicalAppend)).build(), null);
                });
                var rightFuture = appendSubmitters.submit(() -> {
                    startTogether.await();
                    return rightSession.sendInput(SendInputParams.builder()
                            .artifactUpdates(List.of(identicalAppend)).build(), null);
                });
                startTogether.countDown();
                appendLeft = leftFuture.get(5, TimeUnit.SECONDS).result().toCompletableFuture()
                        .get(10, TimeUnit.SECONDS);
                appendRight = rightFuture.get(5, TimeUnit.SECONDS).result().toCompletableFuture()
                        .get(10, TimeUnit.SECONDS);
            } finally {
                appendSubmitters.shutdownNow();
            }
            assertEquals(InputOutcome.Kind.INDETERMINATE, appendLeft.kind());
            assertEquals(InputOutcome.Kind.INDETERMINATE, appendRight.kind());
            assertInstanceOf(TimeoutException.class, appendLeft.cause());
            assertInstanceOf(TimeoutException.class, appendRight.cause());
            assertTrue(Phase5LiveScenarios.await(() -> Phase5LiveScenarios.deliveredInputs().size() == 3,
                    Duration.ofSeconds(10)));
            List<org.a2aproject.sdk.server.tasks.LiveInput> appendDeliveries =
                    Phase5LiveScenarios.deliveredInputs().stream()
                            .filter(delivery -> delivery.input().message() == null
                                    && delivery.input().artifactUpdates().stream().anyMatch(update ->
                                            "t07a-user-owned".equals(update.artifact().artifactId())
                                                    && update.artifact().parts().stream().anyMatch(part ->
                                                            part instanceof TextPart text
                                                                    && "identical append".equals(text.text()))))
                            .toList();
            assertEquals(2, appendDeliveries.size());
            assertTrue(appendDeliveries.stream().allMatch(delivery ->
                    delivery.batchRange().firstGeneration() == delivery.batchRange().lastGeneration()));
            assertNotEquals(appendDeliveries.get(0).batchRange().firstGeneration(),
                    appendDeliveries.get(1).batchRange().firstGeneration(),
                    "identical appends receive separate authoritative generations");
            Task afterAppends = ((AtomicTaskStore) taskStore).readSnapshot(baseline.id()).task();
            assertEquals(baseline.generation() + 2, afterAppends.generation());
            assertEquals(List.of("initial user artifact", "identical append", "identical append"),
                    artifact(afterAppends, "t07a-user-owned").parts().stream()
                            .map(part -> ((TextPart) part).text()).toList());
            assertTrue(Phase5LiveScenarios.await(() -> leftTrace.subsequentRequests().size() >= 1
                    && rightTrace.subsequentRequests().size() >= 1, Duration.ofSeconds(5)));
            assertEquals(2, java.util.stream.Stream.concat(leftTrace.subsequentRequests().stream(),
                    rightTrace.subsequentRequests().stream())
                    .filter(request -> request.getSendMessage().getArtifactUpdatesList().stream()
                            .anyMatch(update -> update.getArtifact().getArtifactId().equals("t07a-user-owned")
                                    && update.getGeneration() == 0))
                    .count(), "the public mapper deliberately clears caller supplied generations");

            Task guardBaseline = afterAppends;
            InputOutcome leftOutcome;
            InputOutcome rightOutcome;
            SendInputParams leftBatch = SendInputParams.builder()
                    .message(message("t07a-guard-message", guardBaseline))
                    .artifactUpdates(List.of(artifactUpdate(guardBaseline, "t07a-guard-artifact", "left", false, true, 990)))
                    .configuration(MessageSendConfiguration.builder().ifGenerationMatch(guardBaseline.generation()).build())
                    .build();
            SendInputParams rightBatch = SendInputParams.builder()
                    .artifactUpdates(List.of(artifactUpdate(guardBaseline, "t07a-other-artifact", "right", false, true, 991)))
                    .configuration(MessageSendConfiguration.builder().ifGenerationMatch(guardBaseline.generation()).build())
                    .build();
            ExecutorService submitters = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch startTogether = new CountDownLatch(1);
                var leftFuture = submitters.submit(() -> {
                    startTogether.await();
                    return leftSession.sendInput(leftBatch, null);
                });
                var rightFuture = submitters.submit(() -> {
                    startTogether.await();
                    return rightSession.sendInput(rightBatch, null);
                });
                startTogether.countDown();
                var leftHandle = leftFuture.get(5, TimeUnit.SECONDS);
                var rightHandle = rightFuture.get(5, TimeUnit.SECONDS);
                leftOutcome = leftHandle.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
                rightOutcome = rightHandle.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            } finally {
                submitters.shutdownNow();
            }
            assertEquals(InputOutcome.Kind.INDETERMINATE, leftOutcome.kind());
            assertEquals(InputOutcome.Kind.INDETERMINATE, rightOutcome.kind());
            assertInstanceOf(TimeoutException.class, leftOutcome.cause());
            assertInstanceOf(TimeoutException.class, rightOutcome.cause());

            assertTrue(Phase5LiveScenarios.await(() -> leftTrace.subsequentRequests().size() >= 2
                    && rightTrace.subsequentRequests().size() >= 2, Duration.ofSeconds(5)));
            List<org.a2aproject.sdk.grpc.StreamRequest> guardedRequests = java.util.stream.Stream.concat(
                    leftTrace.subsequentRequests().stream(), rightTrace.subsequentRequests().stream())
                    .filter(request -> (request.getSendMessage().hasMessage()
                            && request.getSendMessage().getMessage().getMessageId().equals("t07a-guard-message"))
                            || request.getSendMessage().getArtifactUpdatesList().stream().anyMatch(update ->
                                    update.getArtifact().getArtifactId().equals("t07a-other-artifact")))
                    .toList();
            assertEquals(2, guardedRequests.size(), "both exact guarded requests are present on the wire");
            assertTrue(guardedRequests.stream().anyMatch(request -> request.getSendMessage().hasMessage()
                    && request.getSendMessage().getMessage().getMessageId().equals("t07a-guard-message")
                    && request.getSendMessage().getArtifactUpdatesList().stream().anyMatch(update ->
                            update.getArtifact().getArtifactId().equals("t07a-guard-artifact"))),
                    "the winning candidate request includes its message and artifact");
            assertTrue(guardedRequests.stream().anyMatch(request -> !request.getSendMessage().hasMessage()
                    && request.getSendMessage().getArtifactUpdatesList().stream().anyMatch(update ->
                            update.getArtifact().getArtifactId().equals("t07a-other-artifact"))),
                    "the competing request is the exact artifact-only batch");
            assertTrue(guardedRequests.stream().allMatch(request -> request.getSendMessage()
                    .getArtifactUpdates(0).getGeneration() == 0),
                    "the public mapper clears artifact generations before dispatch");
            assertTrue(guardedRequests.stream().allMatch(request -> request.getSendMessage().getConfiguration()
                    .hasIfGenerationMatch()
                    && request.getSendMessage().getConfiguration().getIfGenerationMatch()
                            == guardBaseline.generation()));
            List<org.a2aproject.sdk.grpc.StreamResponse> guardedResponses = java.util.stream.Stream.concat(
                    leftTrace.responses().stream(), rightTrace.responses().stream()).toList();
            List<org.a2aproject.sdk.grpc.StreamError> aborted = guardedResponses.stream()
                    .filter(org.a2aproject.sdk.grpc.StreamResponse::hasError)
                    .map(org.a2aproject.sdk.grpc.StreamResponse::getError)
                    .filter(error -> error.getCode().equals("ABORTED"))
                    .toList();
            assertEquals(1, aborted.size(), "the losing guard is delivered as one ABORTED frame");
            assertTrue(aborted.get(0).getReferenceId().isEmpty(),
                    "the artifact-bearing loser has no unambiguous message reference");

            Task committed = ((AtomicTaskStore) taskStore).readSnapshot(guardBaseline.id()).task();
            boolean leftWon = committed.history().stream().anyMatch(item -> item.messageId().equals("t07a-guard-message"));
            assertEquals(leftWon ? guardBaseline.generation() + 2 : guardBaseline.generation() + 1,
                    committed.generation());
            assertEquals(leftWon ? 1 : 0, artifactCount(committed, "t07a-guard-artifact"));
            assertEquals(leftWon ? 0 : 1, artifactCount(committed, "t07a-other-artifact"));
            if (!leftWon) {
                assertFalse(committed.history().stream().anyMatch(item -> item.messageId().equals("t07a-guard-message")),
                        "the losing message-plus-artifact batch leaves no message mutation");
            }
            assertTrue(Phase5LiveScenarios.await(() -> Phase5LiveScenarios.deliveredInputs().size() == 4,
                    Duration.ofSeconds(10)));
            assertEquals(4, Phase5LiveScenarios.deliveredInputs().size(),
                    "the mailbox receives exactly the winning canonical batch");
            var winningDelivery = Phase5LiveScenarios.deliveredInputs().get(3);
            assertEquals(leftWon ? "t07a-guard-message" : null, winningDelivery.input().message() == null
                    ? null : winningDelivery.input().message().messageId());
            assertEquals(leftWon ? "t07a-guard-artifact" : "t07a-other-artifact",
                    winningDelivery.input().artifactUpdates().get(0).artifact().artifactId());
            assertEquals(guardBaseline.generation() + 1, winningDelivery.batchRange().firstGeneration());
            assertEquals(committed.generation(), winningDelivery.batchRange().lastGeneration());

            List<ObservationUpdate> ownerEvents = new CopyOnWriteArrayList<>();
            owner.observation().updates().subscribe(new Flow.Subscriber<>() {
                @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                @Override public void onNext(ObservationUpdate update) { ownerEvents.add(update); }
                @Override public void onError(Throwable failure) { }
                @Override public void onComplete() { }
            });
            int beforeInvalidEvents = ownerEvents.size();
            long beforeInvalidGeneration = committed.generation();
            assertTrue(Phase5LiveScenarios.await(() -> webhookDispatchGate.readLane(guardBaseline.id())
                    .map(lane -> lane.nextGeneration() == beforeInvalidGeneration + 1
                            && lane.holderToken() == null).orElse(false), Duration.ofSeconds(10)));
            var webhookLaneBeforeInvalid = webhookDispatchGate.readLane(guardBaseline.id()).orElseThrow();
            SendInputParams invalidTail = SendInputParams.builder().message(message("t07a-invalid-message", committed))
                    .artifactUpdates(List.of(
                            artifactUpdate(committed, "t07a-valid-first", "valid", false, false, 1200),
                            TaskArtifactUpdateEvent.builder().taskId(committed.id()).contextId(committed.contextId())
                                    .artifact(Artifact.builder().artifactId("t07a-agent-owned")
                                            .parts(List.of(new TextPart("invalid append")))
                                            .role(Message.Role.ROLE_USER).build())
                                    .append(true).lastChunk(true).generation(1201).build()))
                    .configuration(MessageSendConfiguration.builder().ifGenerationMatch(beforeInvalidGeneration).build())
                    .build();
            InputOutcome invalid = owner.sendInput(invalidTail, null).result().toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.INDETERMINATE, invalid.kind());
            assertTrue(Phase5LiveScenarios.await(() -> ownerTrace.subsequentRequests().stream()
                    .anyMatch(request -> request.getSendMessage().hasMessage()
                            && request.getSendMessage().getMessage().getMessageId().equals("t07a-invalid-message")),
                    Duration.ofSeconds(5)));
            var invalidRequest = ownerTrace.subsequentRequests().stream()
                    .filter(request -> request.getSendMessage().hasMessage()
                            && request.getSendMessage().getMessage().getMessageId().equals("t07a-invalid-message"))
                    .findFirst().orElseThrow();
            assertEquals("t07a-agent-owned", invalidRequest.getSendMessage().getArtifactUpdates(1)
                    .getArtifact().getArtifactId());
            assertEquals(org.a2aproject.sdk.grpc.Role.ROLE_USER, invalidRequest.getSendMessage()
                    .getArtifactUpdates(1).getArtifact().getRole());
            assertTrue(invalidRequest.getSendMessage().getArtifactUpdates(1).getAppend());
            assertTrue(Phase5LiveScenarios.await(() -> ownerTrace.responses().stream()
                    .anyMatch(response -> response.hasError()
                            && response.getError().getCode().equals("INVALID_ARGUMENT")), Duration.ofSeconds(5)));
            var invalidErrors = ownerTrace.responses().stream().filter(response -> response.hasError())
                    .map(org.a2aproject.sdk.grpc.StreamResponse::getError)
                    .filter(error -> error.getCode().equals("INVALID_ARGUMENT")).toList();
            assertEquals(1, invalidErrors.size());
            assertTrue(invalidErrors.get(0).getReferenceId().isEmpty());

            InputOutcome fresh = owner.sendInput(input("t07a-after-invalid", guardBaseline.id(), guardBaseline.contextId()), null)
                    .result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.COMMITTED, fresh.kind());
            assertEquals(InputOutcome.Evidence.EXACT_MESSAGE_UPDATE, fresh.evidence());
            assertTrue(Phase5LiveScenarios.await(() -> Phase5LiveScenarios.deliveredInputs().size() == 5,
                    Duration.ofSeconds(10)), "the following message commits through the mailbox barrier");
            Task afterBarrier = ((AtomicTaskStore) taskStore).readSnapshot(guardBaseline.id()).task();
            assertEquals(beforeInvalidGeneration + 1, afterBarrier.generation(),
                    "only the barrier message advances authority after the rejected batch");
            assertTrue(afterBarrier.history().stream().anyMatch(item -> item.messageId().equals("t07a-after-invalid")));
            assertFalse(afterBarrier.history().stream().anyMatch(item -> item.messageId().equals("t07a-invalid-message")));
            assertEquals(0, artifactCount(afterBarrier, "t07a-valid-first"));
            assertTrue(Phase5LiveScenarios.await(() -> ownerEvents.size() == beforeInvalidEvents + 1,
                    Duration.ofSeconds(5)));
            assertEquals(beforeInvalidEvents + 1, ownerEvents.size(),
                    "the publication barrier is the only post-rejection observation event");
            assertTrue(ownerEvents.get(ownerEvents.size() - 1).event() instanceof TaskMessageUpdateEvent event
                    && event.message().messageId().equals("t07a-after-invalid"));
            assertEquals(5, Phase5LiveScenarios.deliveredInputs().size(),
                    "the rejected batch has no mailbox delivery; only the barrier follows the winning batch");
            assertFalse(Phase5LiveScenarios.deliveredInputs().stream().anyMatch(delivery ->
                    (delivery.input().message() != null
                            && delivery.input().message().messageId().equals("t07a-invalid-message"))
                            || delivery.input().artifactUpdates().stream().anyMatch(update ->
                                    update.artifact().artifactId().equals("t07a-valid-first"))));
            assertTrue(Phase5LiveScenarios.await(() -> webhookDispatchGate.readLane(guardBaseline.id())
                    .map(lane -> lane.nextGeneration() == afterBarrier.generation() + 1
                            && lane.holderToken() == null).orElse(false), Duration.ofSeconds(10)));
            var webhookLaneAfterBarrier = webhookDispatchGate.readLane(guardBaseline.id()).orElseThrow();
            assertEquals(webhookLaneBeforeInvalid.nextGeneration() + 1,
                    webhookLaneAfterBarrier.nextGeneration(),
                    "the rejection contributes no webhook range before the committed barrier");
            assertEquals(webhookLaneBeforeInvalid.losses(), webhookLaneAfterBarrier.losses());
        } finally {
            if (left != null) left.close();
            if (right != null) right.close();
            if (owner != null) owner.close();
            client.close();
            Phase5LiveScenarios.await(() -> liveAdmission.activeCallCount() == 0, Duration.ofSeconds(10));
            Phase5GrpcLiveWireProbe.reset();
        }
    }

    @Test
    void artifactOnlyOpenersBindTheirOwnTraceWithoutAMessageReference() throws Exception {
        assertTrue(taskStore instanceof InMemoryTaskStore);
        Phase5LiveScenarios.reset();
        Phase5GrpcLiveWireProbe.reset();
        Client client = liveClient();
        LiveSession owner = null;
        LiveSession artifacts = null;
        try {
            owner = openLiveTask(client, "t07b-r6-owner-opener");
            LiveSession ownerSession = owner;
            Task baseline = ownerSession.observation().currentView().task();
            assertNotNull(baseline, "the owner opener must establish the target task");

            // T07b R6 regression: an artifact-only opener carries no message, so the probe must key it
            // by the task its updates target instead of dereferencing the missing message or sharing
            // one empty bucket with every other artifact-only opener.
            SendInputParams openingArtifacts = SendInputParams.builder()
                    .artifactUpdates(List.of(
                            artifactUpdate(baseline, "t07b-r6-artifact", "opener chunk", false, true, 881)))
                    .build();
            Phase5GrpcLiveWireProbe.Trace artifactTrace = Phase5GrpcLiveWireProbe.expect(
                    org.a2aproject.sdk.server.requesthandlers.LiveOpenParams.input(openingArtifacts), false, false);
            artifacts = client.openLive(LiveOpenParams.sendInput(openingArtifacts), null,
                    LiveSessionOptions.builder().maxPendingInputs(2).inputTimeout(Duration.ofSeconds(2))
                            .openingTimeout(Duration.ofSeconds(15)).build());
            artifacts.ready().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertTrue(artifactTrace.awaitOpener(10, TimeUnit.SECONDS),
                    "the artifact-only opener was not claimed by its own wire trace; responses were "
                            + artifactTrace.responses());
            assertTrue(artifactTrace.awaitAttached(10, TimeUnit.SECONDS),
                    "the artifact-only opener did not bind the existing task; responses were "
                            + artifactTrace.responses());
            assertEquals(baseline.id(), artifactTrace.attachedTaskId());
            assertEquals(1, artifactTrace.openerFrames());
            assertEquals(0, artifactTrace.subsequentFrames());
            assertFalse(artifacts.openingInput().result().toCompletableFuture().isDone(),
                    "an artifact-only opener has no message reference to correlate");

            // An artifact-only subsequent batch crosses the wire without contributing a message-id entry.
            Task afterOpen = ((AtomicTaskStore) taskStore).readSnapshot(baseline.id()).task();
            SendInputParams followUp = SendInputParams.builder()
                    .artifactUpdates(List.of(
                            artifactUpdate(afterOpen, "t07b-r6-artifact", "second chunk", true, true, 882)))
                    .build();
            InputOutcome followUpOutcome = artifacts.sendInput(followUp, null).result().toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.INDETERMINATE, followUpOutcome.kind());
            assertTrue(Phase5LiveScenarios.await(() -> artifactTrace.subsequentFrames() == 1, Duration.ofSeconds(10)),
                    "the artifact-only follow-up frame did not cross the gRPC boundary");
            assertTrue(artifactTrace.subsequentMessageIds().isEmpty(),
                    "an artifact-only batch must not record an empty message ID");
            assertTrue(artifactTrace.subsequentRequests().stream().allMatch(
                    request -> !request.getSendMessage().hasMessage()),
                    "the wire frames of an artifact-only exchange carry no proto message");

            artifacts.close();
            artifacts = null;
            assertTrue(artifactTrace.awaitReleased(10, TimeUnit.SECONDS),
                    "closing the artifact-only exchange must release the server exchange");
        } finally {
            if (artifacts != null) {
                artifacts.close();
            }
            if (owner != null) {
                owner.close();
            }
            client.close();
            Phase5LiveScenarios.await(() -> liveAdmission.activeCallCount() == 0, Duration.ofSeconds(10));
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

    private Client liveClient() throws ReflectiveOperationException {
        return Client.builder(card())
                .withTransport(GrpcTransport.class, new GrpcTransportConfigBuilder()
                        .managedChannel(GrpcManagedChannelOptions.builder().usePlaintext()
                                .authentication(Map.of("authorization", BASIC_AUTH)).build())
                        .enableLiveFixture())
                .clientConfig(new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true).build())
                .build();
    }

    private LiveSession openLiveTask(Client client, String messageId) throws Exception {
        LiveSession session = client.openLive(LiveOpenParams.sendInput(input(messageId, null, null)), null,
                LiveSessionOptions.builder().maxPendingInputs(1).inputTimeout(Duration.ofSeconds(2))
                        .openingTimeout(Duration.ofSeconds(15)).build());
        session.ready().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertEquals(InputOutcome.Kind.COMMITTED,
                session.openingInput().result().toCompletableFuture().get(10, TimeUnit.SECONDS).kind());
        assertTrue(Phase5LiveScenarios.await(AgentExecutorProducer.PHASE5_LIVE_READY::get,
                Duration.ofSeconds(10)));
        return session;
    }

    private LiveSession subscribe(Client client, String taskId) throws Exception {
        LiveSession session = client.openLive(LiveOpenParams.subscribe(new ObserveTaskParams(taskId, null, null)), null,
                LiveSessionOptions.builder().maxPendingInputs(1).inputTimeout(Duration.ofSeconds(2)).build());
        session.ready().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertTrue(Phase5LiveScenarios.await(() -> session.observation().currentView().task() != null,
                Duration.ofSeconds(10)), "the bound Subscribe exchange did not deliver its Task baseline");
        return session;
    }

    private static Message message(String id, Task task) {
        return Message.builder().messageId(id).taskId(task.id()).contextId(task.contextId())
                .role(Message.Role.ROLE_USER).parts(new TextPart(id)).build();
    }

    private static TaskArtifactUpdateEvent artifactUpdate(Task task, String id, String text,
            boolean append, boolean lastChunk, long generation) {
        return TaskArtifactUpdateEvent.builder().taskId(task.id()).contextId(task.contextId())
                .artifact(Artifact.builder().artifactId(id).parts(List.of(new TextPart(text)))
                        .role(Message.Role.ROLE_USER).build())
                .append(append).lastChunk(lastChunk).generation(generation).build();
    }

    private static Artifact artifact(Task task, String id) {
        return task.artifacts().stream().filter(value -> value.artifactId().equals(id)).findFirst().orElseThrow();
    }

    private static int artifactCount(Task task, String id) {
        return (int) task.artifacts().stream().filter(value -> value.artifactId().equals(id)).count();
    }

    private AgentCard card() throws ReflectiveOperationException {
        AgentCard privateCard = Phase5GrpcFixtureCards.resolve(publicAgentCard,
                ((InMemoryTaskStore) taskStore).liveCohortEnabled());
        return AgentCard.builder(privateCard).supportedInterfaces(List.of(new AgentInterface(
                TransportProtocol.GRPC.asString(), "localhost:8081", null, "1.1"))).build();
    }
}
