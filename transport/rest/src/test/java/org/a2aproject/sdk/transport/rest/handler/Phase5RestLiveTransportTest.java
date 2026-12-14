package org.a2aproject.sdk.transport.rest.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CopyOnWriteArrayList;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.a2aproject.sdk.common.MediaType;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.server.AgentCardCacheMetadata;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveInputSession;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.config.DefaultValuesConfigProvider;
import org.a2aproject.sdk.server.events.EventQueueUtil;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.requesthandlers.LiveAcceptanceResult;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenParams;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenResult;
import org.a2aproject.sdk.server.requesthandlers.LiveRequestExchange;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskMutationPlanner;
import org.a2aproject.sdk.server.version.InterfaceExposurePolicy;
import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/** Controlled REST live request mapping and HTTP-leg lifecycle checks; no route exposure is enabled here. */
class Phase5RestLiveTransportTest {
    private static final String TENANT = "tenant-a";
    private static final String TASK_ID = "task-live-1";
    private static final String CONTEXT_ID = "context-live-1";
    private static final AgentCard CARD = AgentCard.builder().name("REST live test").description("REST live mapping")
            .version("1.0")
            .supportedInterfaces(List.of(new AgentInterface(TransportProtocol.HTTP_JSON.asString(),
                    "http://localhost:8080", TENANT, "1.1")))
            .capabilities(AgentCapabilities.builder().streaming(true).build())
            .defaultInputModes(List.of("text/plain")).defaultOutputModes(List.of("text/plain")).skills(List.of())
            .build();

    @Test
    void sendMessageOpenerUsesPinnedRestEnvelopeAndClosesTheDownlinkConsumer() throws Exception {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        RestHandler handler = handler(requestHandler);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(TASK_ID), 1, 1, 1));
        when(exchange.observation()).thenReturn(completeWithTask(task(TASK_ID)));
        ServerCallContext context = selected11Context();

        RestHandler.HTTPRestResponse response = handler.dispatchLiveLeg(context, TENANT, sendRequestJson(), exchange);
        assertInstanceOf(RestHandler.HTTPRestStreamingResponse.class, response, response.getBody());
        ArgumentCaptor<LiveOpenParams> opener = ArgumentCaptor.forClass(LiveOpenParams.class);
        verify(exchange).open(opener.capture());
        var send = opener.getValue().input();
        assertEquals(TENANT, send.tenant());
        assertEquals(TASK_ID, send.message().taskId());
        assertEquals(CONTEXT_ID, send.message().contextId());
        assertEquals("message-live-1", send.message().messageId());
        assertEquals(TENANT, ProtoUtils.FromProto.streamRequest(
                ProtoUtils.ToProto.streamRequest(new org.a2aproject.sdk.spec.StreamRequest(send.tenant(),
                        new org.a2aproject.sdk.spec.StreamRequest.Send(send)))).tenant());
        verify(requestHandler).authorizeTaskAccess(TASK_ID, context, TaskOperation.MESSAGE_SEND_STREAM);

        CountDownLatch finished = new CountDownLatch(1);
        ((RestHandler.HTTPRestStreamingResponse) response).getPublisher().subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(String item) { }
            @Override public void onError(Throwable throwable) { finished.countDown(); }
            @Override public void onComplete() { finished.countDown(); }
        });
        assertTrue(finished.await(5, TimeUnit.SECONDS));
        verify(exchange).close();
    }

    @Test
    void subscribeOpenerPreservesTaskCursorTenantAndExactVersion() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        RestHandler handler = handler(requestHandler);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(TASK_ID), 8, 0, 0));
        when(exchange.observation()).thenReturn(completeWithTask(task(TASK_ID)));
        ServerCallContext context = selected11Context();
        String body = """
                {"tenant":"tenant-a","subscribe":{"id":"task-live-1","lastSeenGeneration":"7","tenant":"tenant-a"}}
                """;

        RestHandler.HTTPRestResponse response = handler.dispatchLiveLeg(context, TENANT, body, exchange);

        assertInstanceOf(RestHandler.HTTPRestStreamingResponse.class, response, response.getBody());
        ArgumentCaptor<LiveOpenParams> opener = ArgumentCaptor.forClass(LiveOpenParams.class);
        verify(exchange).open(opener.capture());
        assertEquals(TASK_ID, opener.getValue().subscription().id());
        assertEquals(7L, opener.getValue().subscription().lastSeenGeneration());
        assertEquals(TENANT, opener.getValue().subscription().tenant());
        verify(requestHandler).authorizeTaskAccess(TASK_ID, context, TaskOperation.SUBSCRIBE_TO_TASK);

        RestHandler.HTTPRestResponse wrongVersion = handler.dispatchLiveLeg(
                new ServerCallContext(UnauthenticatedUser.INSTANCE, Map.of(), Set.of(), "1.0"), TENANT, body,
                Mockito.mock(LiveRequestExchange.class));
        assertEquals(400, wrongVersion.getStatusCode());
    }

    @Test
    void deniedOpenerAuthorizationDoesNotReachTheExchange() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        RestHandler handler = handler(requestHandler);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false);
        ServerCallContext context = selected11Context();
        doThrow(new TaskNotFoundError()).when(requestHandler)
                .authorizeTaskAccess(TASK_ID, context, TaskOperation.SUBSCRIBE_TO_TASK);

        RestHandler.HTTPRestResponse response = handler.dispatchLiveLeg(context, TENANT,
                subscribeRequestJson(), exchange);

        assertEquals(404, response.getStatusCode());
        verify(exchange, never()).open(any());
    }

    @Test
    void boundInputReauthorizesOnItsOwnHttpLegAndReturnsOnlyTaskAcknowledgement() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        RestHandler handler = handler(requestHandler);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(true);
        when(exchange.submitInput(any())).thenReturn(new LiveAcceptanceResult(task(TASK_ID),
                new org.a2aproject.sdk.server.tasks.LiveInput.BatchRange(2, 2)));
        ServerCallContext context = selected11Context();

        RestHandler.HTTPRestResponse response = handler.dispatchLiveLeg(context, TENANT, sendRequestJson(), exchange);

        assertEquals(200, response.getStatusCode());
        assertEquals(MediaType.APPLICATION_A2A_JSON, response.getContentType());
        assertTrue(response.getBody().contains(TASK_ID), response.getBody());
        ArgumentCaptor<org.a2aproject.sdk.spec.SendInputParams> input = ArgumentCaptor.forClass(
                org.a2aproject.sdk.spec.SendInputParams.class);
        verify(exchange).submitInput(input.capture());
        assertEquals(TENANT, input.getValue().tenant());
        assertEquals(TASK_ID, input.getValue().message().taskId());
        assertEquals(CONTEXT_ID, input.getValue().message().contextId());
        verify(requestHandler).authorizeTaskAccess(TASK_ID, context, TaskOperation.MESSAGE_SEND_STREAM);
        verify(exchange, never()).close();
    }

    @Test
    void revokedAuthorizationBetweenOpeningAndInputDoesNotReachTheBoundExchange() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        RestHandler handler = handler(requestHandler);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false, true);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(TASK_ID), 1, 0, 0));
        when(exchange.observation()).thenReturn(completeWithTask(task(TASK_ID)));
        ServerCallContext context = selected11Context();
        org.mockito.Mockito.doNothing().doThrow(new TaskNotFoundError()).when(requestHandler)
                .authorizeTaskAccess(TASK_ID, context, TaskOperation.MESSAGE_SEND_STREAM);

        RestHandler.HTTPRestResponse opened = handler.dispatchLiveLeg(context, TENANT, sendRequestJson(), exchange);
        assertInstanceOf(RestHandler.HTTPRestStreamingResponse.class, opened, opened.getBody());
        RestHandler.HTTPRestResponse response = handler.dispatchLiveLeg(context, TENANT,
                sendRequestJson(), exchange);

        assertEquals(404, response.getStatusCode());
        verify(requestHandler, times(2)).authorizeTaskAccess(TASK_ID, context, TaskOperation.MESSAGE_SEND_STREAM);
        verify(exchange).open(any());
        verify(exchange, never()).submitInput(any());
        verify(exchange, never()).close();
    }

    @Test
    void failedTaskIdentityValidationLeavesTheBoundExchangeOpenForTheDownlink() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        RestHandler handler = handler(requestHandler);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(true);
        when(exchange.submitInput(any())).thenThrow(new InvalidParamsError("task mismatch"));

        RestHandler.HTTPRestResponse response = handler.dispatchLiveLeg(selected11Context(), TENANT,
                sendRequestJson(), exchange);

        assertEquals(422, response.getStatusCode());
        verify(exchange).submitInput(any());
        verify(exchange, never()).close();
    }

    @Test
    void directDispatchRemainsDisabledWhenTheRequestHandlerDoesNotProvideLiveExchanges() throws Exception {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        when(requestHandler.onOpenLiveExchange(any())).thenThrow(new org.a2aproject.sdk.spec.UnsupportedOperationError());

        RestHandler.HTTPRestResponse response = handler(requestHandler)
                .dispatchLiveOpener(selected11Context(), TENANT, sendRequestJson());

        assertEquals(400, response.getStatusCode());
        assertTrue(response.getBody().contains("UNSUPPORTED_OPERATION"));
        verify(requestHandler).onOpenLiveExchange(any());
    }

    @Test
    void directOpenerRejectsTopLevelTenantBeforeAllocatingAnExchange() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        RestHandler handler = handler(requestHandler);
        String mismatchedTenant = """
                {"tenant":"tenant-b","subscribe":{"id":"task-live-1","tenant":"tenant-a"}}
                """;

        RestHandler.HTTPRestResponse response = handler.dispatchLiveOpener(selected11Context(), TENANT,
                mismatchedTenant);

        assertEquals(422, response.getStatusCode());
        verify(requestHandler, never()).onOpenLiveExchange(any());
    }

    @Test
    void failedObservationSetupClosesTheOpenedExchange() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        RestHandler handler = handler(requestHandler);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(TASK_ID), 1, 0, 0));
        when(exchange.observation()).thenThrow(new IllegalStateException("publisher setup failed"));

        RestHandler.HTTPRestResponse response = handler.dispatchLiveLeg(selected11Context(), TENANT,
                subscribeRequestJson(), exchange);

        assertEquals(500, response.getStatusCode());
        verify(exchange).close();
    }

    @Test
    void completedDownlinkClosesItsExchangeOnce() throws Exception {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        RestHandler handler = handler(requestHandler);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(TASK_ID), 1, 0, 0));
        AtomicInteger subscriptions = new AtomicInteger();
        when(exchange.observation()).thenAnswer(ignored -> {
            subscriptions.incrementAndGet();
            return completeWithTask(task(TASK_ID));
        });

        RestHandler.HTTPRestResponse response = handler.dispatchLiveLeg(selected11Context(), TENANT,
                subscribeRequestJson(), exchange);
        CountDownLatch finished = new CountDownLatch(1);
        ((RestHandler.HTTPRestStreamingResponse) response).getPublisher().subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(1); }
            @Override public void onNext(String item) { }
            @Override public void onError(Throwable throwable) { finished.countDown(); }
            @Override public void onComplete() { finished.countDown(); }
        });
        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertEquals(1, subscriptions.get());
        verify(exchange).close();
    }

    @Test
    void cancellingTheSseConsumerDetachesAndClosesTheExchange() throws Exception {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        RestHandler handler = handler(requestHandler);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(TASK_ID), 1, 0, 0));
        when(exchange.observation()).thenReturn(subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            @Override public void request(long count) { }
            @Override public void cancel() { }
        }));
        RestHandler.HTTPRestResponse response = handler.dispatchLiveLeg(selected11Context(), TENANT,
                subscribeRequestJson(), exchange);
        CountDownLatch subscribed = new CountDownLatch(1);
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        ((RestHandler.HTTPRestStreamingResponse) response).getPublisher().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription value) {
                subscription.set(value);
                subscribed.countDown();
            }
            @Override public void onNext(String item) { }
            @Override public void onError(Throwable throwable) { }
            @Override public void onComplete() { }
        });

        assertTrue(subscribed.await(5, TimeUnit.SECONDS));
        subscription.get().cancel();
        verify(exchange, times(1)).close();
    }

    @Test
    void sseWriterFailureCancelsItsConsumerAndClosesTheExchange() throws InterruptedException {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        RestHandler handler = handler(requestHandler);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(TASK_ID), 1, 0, 0));
        AtomicInteger cancellations = new AtomicInteger();
        when(exchange.observation()).thenReturn(subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            @Override
            public void request(long count) {
                subscriber.onNext(task(TASK_ID));
            }

            @Override
            public void cancel() {
                cancellations.incrementAndGet();
            }
        }));
        RestHandler.HTTPRestResponse response = handler.dispatchLiveLeg(selected11Context(), TENANT,
                subscribeRequestJson(), exchange);
        CountDownLatch writerFailed = new CountDownLatch(1);

        ((RestHandler.HTTPRestStreamingResponse) response).getPublisher()
                .subscribe(new Flow.Subscriber<>() {
                    @Override public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(1);
                    }
                    @Override public void onNext(String item) {
                        writerFailed.countDown();
                        throw new IllegalStateException("SSE writer failed");
                    }
                    @Override public void onError(Throwable throwable) { }
                    @Override public void onComplete() { }
                });

        assertTrue(writerFailed.await(5, TimeUnit.SECONDS));
        assertEquals(1, cancellations.get());
        verify(exchange, times(1)).close();
    }

    @Test
    void concurrentSameTaskObserversEachReceiveEventsOnceAndTerminateTogether() throws Exception {
        try (LiveFixture fixture = new LiveFixture()) {
            ServerCallContext context = selected11Context();
            LiveRequestExchange openerExchange = fixture.requestHandler.onOpenLiveExchange(context);
            RestHandler.HTTPRestResponse opened = fixture.restHandler.dispatchLiveLeg(context, TENANT,
                    newTaskSendJson("message-open"), openerExchange);
            assertInstanceOf(RestHandler.HTTPRestStreamingResponse.class, opened, opened.getBody());
            SseCollector firstObserver = new SseCollector();
            ((RestHandler.HTTPRestStreamingResponse) opened).getPublisher().subscribe(firstObserver);
            awaitEventCount(firstObserver, 1);
            String taskId = taskIdOf(firstObserver.events.get(0));

            LiveRequestExchange secondExchange = fixture.requestHandler.onOpenLiveExchange(context);
            RestHandler.HTTPRestResponse subscribed = fixture.restHandler.dispatchLiveLeg(context, TENANT,
                    subscribeRequestJson(taskId), secondExchange);
            assertInstanceOf(RestHandler.HTTPRestStreamingResponse.class, subscribed, subscribed.getBody());
            SseCollector secondObserver = new SseCollector();
            ((RestHandler.HTTPRestStreamingResponse) subscribed).getPublisher().subscribe(secondObserver);
            awaitEventCount(secondObserver, 1);

            publishStatus(fixture.processor, taskId, CONTEXT_ID, TaskState.TASK_STATE_WORKING);
            awaitEventCount(firstObserver, 2);
            awaitEventCount(secondObserver, 2);
            long workingGeneration = generationOf(firstObserver.latest());

            RestHandler.HTTPRestResponse acknowledged = fixture.restHandler.dispatchLiveLeg(context, TENANT,
                    sendRequestJson(taskId, "message-second"), openerExchange);
            assertEquals(200, acknowledged.getStatusCode(), acknowledged.getBody());
            assertTrue(acknowledged.getBody().contains(taskId), acknowledged.getBody());
            awaitGenerationAbove(firstObserver, workingGeneration);
            awaitGenerationAbove(secondObserver, workingGeneration);

            publishStatus(fixture.processor, taskId, CONTEXT_ID, TaskState.TASK_STATE_COMPLETED);
            assertTrue(firstObserver.completed.await(5, TimeUnit.SECONDS),
                    "the first observer's SSE downlink must end at the terminal task event");
            assertTrue(secondObserver.completed.await(5, TimeUnit.SECONDS),
                    "the second observer's SSE downlink must end at the terminal task event");

            assertEquals(firstObserver.events.size(), secondObserver.events.size(),
                    "both same-task observers must receive the same number of events");
            assertEquals(generationsOf(firstObserver.events), generationsOf(secondObserver.events),
                    "both observers must see each task generation exactly once in the same order");
            assertEquals(firstObserver.events.stream().distinct().count(), firstObserver.events.size(),
                    "no task event may be delivered twice");
            assertTrue(firstObserver.latest().contains("COMPLETED"), firstObserver.latest());
            awaitExchangeClosed(openerExchange);
            awaitExchangeClosed(secondExchange);
        }
    }

    @Test
    void rejectedShortInputReachesOnlyItsCallWhileConcurrentObserversContinue() throws Exception {
        try (LiveFixture fixture = new LiveFixture()) {
            ServerCallContext context = selected11Context();
            LiveRequestExchange openerExchange = fixture.requestHandler.onOpenLiveExchange(context);
            RestHandler.HTTPRestResponse opened = fixture.restHandler.dispatchLiveLeg(context, TENANT,
                    newTaskSendJson("message-open"), openerExchange);
            SseCollector firstObserver = new SseCollector();
            ((RestHandler.HTTPRestStreamingResponse) opened).getPublisher().subscribe(firstObserver);
            awaitEventCount(firstObserver, 1);
            String taskId = taskIdOf(firstObserver.events.get(0));

            LiveRequestExchange secondExchange = fixture.requestHandler.onOpenLiveExchange(context);
            RestHandler.HTTPRestResponse subscribed = fixture.restHandler.dispatchLiveLeg(context, TENANT,
                    subscribeRequestJson(taskId), secondExchange);
            SseCollector secondObserver = new SseCollector();
            ((RestHandler.HTTPRestStreamingResponse) subscribed).getPublisher().subscribe(secondObserver);
            awaitEventCount(secondObserver, 1);

            String mismatchedContext = sendRequestJson(taskId, "message-mismatch")
                    .replace(CONTEXT_ID, "context-wrong");
            RestHandler.HTTPRestResponse rejected = fixture.restHandler.dispatchLiveLeg(context, TENANT,
                    mismatchedContext, openerExchange);
            assertEquals(422, rejected.getStatusCode(), rejected.getBody());
            assertTrue(rejected.getBody().contains("INVALID_PARAMS"), rejected.getBody());
            assertTrue(openerExchange.isBound(), "a caller-local rejection must leave its exchange open");
            assertFalse(secondObserver.completed.getCount() == 0, "the other observer must be unaffected");

            publishStatus(fixture.processor, taskId, CONTEXT_ID, TaskState.TASK_STATE_WORKING);
            awaitEventCount(firstObserver, 2);
            awaitEventCount(secondObserver, 2);

            RestHandler.HTTPRestResponse acknowledged = fixture.restHandler.dispatchLiveLeg(context, TENANT,
                    sendRequestJson(taskId, "message-after-rejection"), openerExchange);
            assertEquals(200, acknowledged.getStatusCode(), acknowledged.getBody());
            assertTrue(openerExchange.isBound());
            assertTrue(secondExchange.isBound());
        }
    }

    @Test
    void directDispatchRejectsDiscoverableRegistrationsBeforeExchangeAllocation() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        RestHandler handler = handler(requestHandler);
        ServerCallContext legacyContext = selected11Context();
        legacyContext.attachInterfaceRegistration(new InterfaceRegistration(TransportProtocol.HTTP_JSON,
                "http://localhost:8080", TENANT, Set.of("1.0"), false));

        RestHandler.HTTPRestResponse legacyResponse = handler.dispatchLiveOpener(legacyContext, TENANT,
                sendRequestJson());

        assertEquals(400, legacyResponse.getStatusCode());
        assertTrue(legacyResponse.getBody().contains("UNSUPPORTED_OPERATION"), legacyResponse.getBody());

        ServerCallContext experimentalContext = selected11Context();
        experimentalContext.attachInterfaceRegistration(new InterfaceRegistration(TransportProtocol.HTTP_JSON,
                "http://localhost:8080", TENANT, Set.of("1.1"), true));

        RestHandler.HTTPRestResponse experimentalResponse = handler.dispatchLiveOpener(experimentalContext, TENANT,
                sendRequestJson());

        assertEquals(400, experimentalResponse.getStatusCode());
        verify(requestHandler, never()).onOpenLiveExchange(any());
    }

    @Test
    void liveDispatchAcceptsOnlyOptedInPrivateFixtureRegistrations() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(TASK_ID), 1, 0, 0));
        when(exchange.observation()).thenReturn(completeWithTask(task(TASK_ID)));
        when(requestHandler.onOpenLiveExchange(any())).thenReturn(exchange);
        RestHandler handler = handler(requestHandler);
        ServerCallContext context = selected11Context();
        context.attachInterfaceRegistration(new InterfaceRegistration(TransportProtocol.HTTP_JSON,
                "http://localhost:8080", TENANT, Set.of("1.1"), true, true));

        RestHandler.HTTPRestResponse response = handler.dispatchLiveOpener(context, TENANT, subscribeRequestJson());

        assertInstanceOf(RestHandler.HTTPRestStreamingResponse.class, response, response.getBody());
        verify(requestHandler).onOpenLiveExchange(any());
        verify(exchange).open(any());
    }

    @Test
    void discoveryHidesPrivateFixtureLiveTuplesAndRejectsDiscoverableStreamingOnes() {
        InterfaceRegistration fixture = new InterfaceRegistration(TransportProtocol.HTTP_JSON,
                "http://localhost:8080", TENANT, Set.of("1.1"), true, true);

        AgentCard filtered = InterfaceExposurePolicy.filterCard(CARD, TransportProtocol.HTTP_JSON, fixture,
                "http://localhost:8080", TENANT);

        assertTrue(filtered.supportedInterfaces().stream()
                .noneMatch(descriptor -> "1.1".equals(descriptor.protocolVersion())),
                "the private fixture live tuple never appears on a discovery card");

        AgentCard mixed = AgentCard.builder(CARD).supportedInterfaces(List.of(
                new AgentInterface(TransportProtocol.JSONRPC.asString(), "http://localhost:9090", null, "0.3"),
                CARD.supportedInterfaces().get(0))).build();
        AgentCard filteredMixed = InterfaceExposurePolicy.filterCard(mixed, TransportProtocol.HTTP_JSON, fixture,
                "http://localhost:8080", TENANT);
        assertEquals(1, filteredMixed.supportedInterfaces().size());
        assertEquals(TransportProtocol.JSONRPC.asString(), filteredMixed.supportedInterfaces().get(0).protocolBinding(),
                "descriptors of other bindings stay discoverable");

        InterfaceRegistration discoverable = new InterfaceRegistration(TransportProtocol.HTTP_JSON,
                "http://localhost:8080", TENANT, Set.of("1.1"), true);
        assertThrows(IllegalStateException.class, () -> InterfaceExposurePolicy.validateStreamingTuple(CARD,
                discoverable, "http://localhost:8080", TENANT));
        assertThrows(IllegalStateException.class, () -> InterfaceExposurePolicy.filterCard(CARD,
                TransportProtocol.HTTP_JSON, discoverable, "http://localhost:8080", TENANT));
    }

    static final class LiveFixture implements AutoCloseable {
        final InMemoryTaskStore store = new InMemoryTaskStore(true);
        final MainEventBus bus = new MainEventBus();
        final InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        final MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP,
                queues);
        final ExecutorService pool = Executors.newCachedThreadPool();
        final DefaultRequestHandler requestHandler;
        final RestHandler restHandler;

        LiveFixture() {
            requestHandler = DefaultRequestHandler.builder()
                    .agentExecutor(new LiveAgentExecutor() {
                        @Override
                        public void execute(RequestContext context, AgentEmitter emitter) {
                            throw new AssertionError("live tasks must use the live entry point");
                        }

                        @Override
                        public void executeLive(RequestContext context, AgentEmitter emitter, LiveInputSession session) {
                            session.markReady();
                            try {
                                // Keep the live owner ready: the session accepts input while this loop reads.
                                while (!session.read().toCompletableFuture()
                                        .get(30, TimeUnit.SECONDS).isEmpty()) {
                                    // committed inputs drain through the read; the owner stays ready
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } catch (java.util.concurrent.ExecutionException
                                    | java.util.concurrent.TimeoutException e) {
                                // the live session ended; the owner exits
                            }
                        }
                    }).taskStore(store).queueManager(queues)
                    .pushConfigStore(new InMemoryPushNotificationConfigStore())
                    .mainEventBusProcessor(processor).executor(pool).eventConsumerExecutor(pool)
                    .authorizationRequired(false).build();
            restHandler = new RestHandler(CARD, new AgentCardCacheMetadata(CARD, new DefaultValuesConfigProvider()),
                    requestHandler, pool);
            EventQueueUtil.start(processor);
        }

        @Override
        public void close() {
            EventQueueUtil.stop(processor);
            pool.shutdownNow();
        }
    }

    private static final class SseCollector implements Flow.Subscriber<String> {
        final List<String> events = new CopyOnWriteArrayList<>();
        final CountDownLatch completed = new CountDownLatch(1);

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(String item) {
            events.add(item);
        }

        @Override
        public void onError(Throwable throwable) {
            completed.countDown();
        }

        @Override
        public void onComplete() {
            completed.countDown();
        }

        String latest() {
            return events.get(events.size() - 1);
        }
    }

    private static void awaitExchangeClosed(LiveRequestExchange exchange) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (exchange.isBound() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(exchange.isBound(), "the completed downlink must close its exchange");
    }

    private static void awaitEventCount(SseCollector collector, int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (collector.events.size() < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(collector.events.size() >= count,
                "expected at least " + count + " events but saw " + collector.events);
    }

    private static void awaitGenerationAbove(SseCollector collector, long generation) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (generationOf(collector.latest()) <= generation && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(generationOf(collector.latest()) > generation,
                "expected an event above generation " + generation + " but saw " + collector.events);
    }

    private static List<Long> generationsOf(List<String> events) {
        List<Long> generations = new ArrayList<>();
        for (String event : events) {
            generations.add(generationOf(event));
        }
        return generations;
    }

    private static long generationOf(String event) {
        JsonObject container = eventContainer(event);
        JsonElement generation = container.get("generation");
        if (generation != null) {
            return generation.getAsLong();
        }
        JsonElement nestedTask = container.getAsJsonObject("task");
        assertNotNull(nestedTask, "no generation in " + event);
        return nestedTask.getAsJsonObject().get("generation").getAsLong();
    }

    private static String taskIdOf(String event) {
        JsonObject container = eventContainer(event);
        JsonElement id = container.get("id");
        if (id != null) {
            return id.getAsString();
        }
        JsonElement taskId = container.get("taskId");
        if (taskId != null) {
            return taskId.getAsString();
        }
        JsonElement nestedTask = container.getAsJsonObject("task");
        assertNotNull(nestedTask, "no task id in " + event);
        return nestedTask.getAsJsonObject().get("id").getAsString();
    }

    private static JsonObject eventContainer(String event) {
        JsonObject root = JsonParser.parseString(event).getAsJsonObject();
        for (String key : List.of("task", "statusUpdate", "messageUpdate", "artifactUpdate")) {
            JsonObject container = root.getAsJsonObject(key);
            if (container != null) {
                return container;
            }
        }
        return root;
    }

    private static CommittedMutation publishStatus(MainEventBusProcessor processor, String taskId, String contextId,
            TaskState state) {
        return processor.commitAndPublish(taskId, current -> TaskMutationPlanner.planStatus(current,
                TaskStatusUpdateEvent.builder().taskId(taskId).contextId(contextId)
                        .status(new TaskStatus(state)).build()));
    }

    private static RestHandler handler(RequestHandler requestHandler) {
        return new RestHandler(CARD, new AgentCardCacheMetadata(CARD, new DefaultValuesConfigProvider()),
                requestHandler, Runnable::run);
    }

    private static ServerCallContext selected11Context() {
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, Map.of("leg", "test"), Set.of(), "1.1");
    }

    private static String newTaskSendJson(String messageId) {
        return """
                {"tenant":"tenant-a","sendMessage":{"tenant":"tenant-a","message":{"contextId":"context-live-1","messageId":"%s","role":"ROLE_USER","parts":[{"text":"hello"}]}}}
                """.formatted(messageId);
    }

    private static String subscribeRequestJson(String taskId) {
        return """
                {"tenant":"tenant-a","subscribe":{"id":"%s","tenant":"tenant-a"}}
                """.formatted(taskId);
    }

    private static String sendRequestJson(String taskId, String messageId) {
        return """
                {"tenant":"tenant-a","sendMessage":{"tenant":"tenant-a","message":{"taskId":"%s","contextId":"context-live-1","messageId":"%s","role":"ROLE_USER","parts":[{"text":"hello"}]}}}
                """.formatted(taskId, messageId);
    }

    private static String sendRequestJson() {
        return """
                {"tenant":"tenant-a","sendMessage":{"tenant":"tenant-a","message":{"taskId":"task-live-1","contextId":"context-live-1","messageId":"message-live-1","role":"ROLE_USER","parts":[{"text":"hello"}]}}}
                """;
    }

    private static String subscribeRequestJson() {
        return """
                {"tenant":"tenant-a","subscribe":{"id":"task-live-1","tenant":"tenant-a"}}
                """;
    }

    private static Task task(String id) {
        return Task.builder().id(id).contextId(CONTEXT_ID)
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(3).build();
    }

    private static Flow.Publisher<StreamingEventKind> completeWithTask(Task task) {
        return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private boolean sent;
            private boolean cancelled;

            @Override
            public void request(long count) {
                if (cancelled || sent || count <= 0) {
                    return;
                }
                sent = true;
                subscriber.onNext(task);
                if (!cancelled) {
                    subscriber.onComplete();
                }
            }

            @Override
            public void cancel() {
                cancelled = true;
            }
        });
    }
}
