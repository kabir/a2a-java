package org.a2aproject.sdk.transport.jsonrpc.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.gson.JsonParser;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.a2aproject.sdk.grpc.utils.JSONRPCUtils;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2AErrorResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.requesthandlers.LiveAcceptanceResult;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenParams;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenResult;
import org.a2aproject.sdk.server.requesthandlers.LiveRequestExchange;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.LiveInput.BatchRange;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/** JSON-RPC controlled live legs. No route or public live capability is enabled by these tests. */
class Phase5JsonRpcLiveTransportTest {
    private static final String TENANT = "tenant-a";
    private static final String TASK_ID = "task-jsonrpc-live";
    private static final String CONTEXT_ID = "context-jsonrpc-live";
    private static final AgentCard CARD =
            AgentCard.builder()
                    .name("JSON-RPC live test")
                    .description("JSON-RPC live mapping")
                    .version("1.0")
                    .supportedInterfaces(
                            List.of(
                                    new AgentInterface(
                                            TransportProtocol.JSONRPC.asString(),
                                            "http://localhost:8080",
                                            TENANT,
                                            "1.1")))
                    .capabilities(AgentCapabilities.builder().streaming(true).build())
                    .defaultInputModes(List.of("text/plain"))
                    .defaultOutputModes(List.of("text/plain"))
                    .skills(List.of())
                    .build();

    @Test
    void openerAndShortInputKeepIndependentJsonRpcIdsAndMapTenantTaskContext() throws Exception {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        JSONRPCHandler handler = new JSONRPCHandler(CARD, requestHandler, Runnable::run);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false, true);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(), 1, 1, 1));
        when(exchange.observation()).thenReturn(completeWithTask(task()));
        ServerCallContext context = selected11Context();
        when(exchange.submitInput(any(), Mockito.eq(context)))
                .thenReturn(new LiveAcceptanceResult(task(), new BatchRange(2, 2)));

        JSONRPCHandler.LiveLegResponse opened =
                handler.dispatchLiveLeg(
                        context, TENANT, sendEnvelope("open-A", "message-A"), exchange);
        assertNotNull(opened.downlink());
        AtomicReference<SendStreamingMessageResponse> event = new AtomicReference<>();
        CountDownLatch completed = new CountDownLatch(1);
        opened.downlink()
                .subscribe(
                        new Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(Flow.Subscription subscription) {
                                subscription.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(SendStreamingMessageResponse item) {
                                event.set(item);
                            }

                            @Override
                            public void onError(Throwable throwable) {
                                completed.countDown();
                            }

                            @Override
                            public void onComplete() {
                                completed.countDown();
                            }
                        });
        assertTrue(completed.await(5, TimeUnit.SECONDS));
        assertEquals("open-A", event.get().getId());

        JSONRPCHandler.LiveLegResponse shortCall =
                handler.dispatchLiveLeg(
                        context, TENANT, sendEnvelope("short-B", "message-B"), exchange);
        SendMessageResponse ack = assertInstanceOf(SendMessageResponse.class, shortCall.response());
        assertEquals("short-B", ack.getId());
        ArgumentCaptor<LiveOpenParams> opener = ArgumentCaptor.forClass(LiveOpenParams.class);
        verify(exchange).open(opener.capture());
        SendInputParams openedInput = opener.getValue().input();
        assertEquals(TENANT, openedInput.tenant());
        assertEquals(TASK_ID, openedInput.message().taskId());
        assertEquals(CONTEXT_ID, openedInput.message().contextId());
        assertEquals("message-A", openedInput.message().messageId());
        ArgumentCaptor<SendInputParams> input = ArgumentCaptor.forClass(SendInputParams.class);
        ArgumentCaptor<ServerCallContext> shortContext = ArgumentCaptor.forClass(ServerCallContext.class);
        verify(exchange).submitInput(input.capture(), shortContext.capture());
        assertEquals(TENANT, input.getValue().tenant());
        assertEquals(TASK_ID, input.getValue().message().taskId());
        assertEquals(CONTEXT_ID, input.getValue().message().contextId());
        assertEquals("message-B", input.getValue().message().messageId());
        assertTrue(shortContext.getValue() == context, "the short call's authenticated context must reach the exchange");
        verify(exchange, never()).submitInput(Mockito.any(SendInputParams.class));
        verify(requestHandler, Mockito.times(2))
                .authorizeTaskAccess(TASK_ID, context, TaskOperation.MESSAGE_SEND_STREAM);
        verify(exchange).close();
    }

    @Test
    void subscribeMapsCursorAndAuthorizesEachOpenerWithItsCallContext() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        JSONRPCHandler handler = new JSONRPCHandler(CARD, requestHandler, Runnable::run);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(), 8, 0, 0));
        when(exchange.observation()).thenReturn(completeWithTask(task()));
        ServerCallContext context = selected11Context();
        String body =
                """
                {"jsonrpc":"2.0","id":"subscribe-ID","method":"SendLiveMessage","params":
                  {"tenant":"tenant-a","subscribe":{"id":"task-jsonrpc-live","lastSeenGeneration":"7","tenant":"tenant-a"}}}
                """;

        JSONRPCHandler.LiveLegResponse response =
                handler.dispatchLiveLeg(context, TENANT, body, exchange);

        assertNotNull(response.downlink());
        ArgumentCaptor<LiveOpenParams> opener = ArgumentCaptor.forClass(LiveOpenParams.class);
        verify(exchange).open(opener.capture());
        ObserveTaskParams subscription = opener.getValue().subscription();
        assertEquals(TASK_ID, subscription.id());
        assertEquals(7L, subscription.lastSeenGeneration());
        assertEquals(TENANT, subscription.tenant());
        verify(requestHandler)
                .authorizeTaskAccess(TASK_ID, context, TaskOperation.SUBSCRIBE_TO_TASK);
    }

    @Test
    void authorizationRevokedBetweenOpenerAndShortLegStopsBeforeExchangeMutation() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        JSONRPCHandler handler = new JSONRPCHandler(CARD, requestHandler, Runnable::run);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false, true);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(), 1, 1, 1));
        when(exchange.observation()).thenReturn(completeWithTask(task()));
        ServerCallContext context = selected11Context();
        doNothing()
                .doThrow(new TaskNotFoundError())
                .when(requestHandler)
                .authorizeTaskAccess(TASK_ID, context, TaskOperation.MESSAGE_SEND_STREAM);

        handler.dispatchLiveLeg(context, TENANT, sendEnvelope("open-ID", "message-A"), exchange);
        JSONRPCHandler.LiveLegResponse result =
                handler.dispatchLiveLeg(
                        context, TENANT, sendEnvelope("short-ID", "message-B"), exchange);

        A2AErrorResponse error = assertInstanceOf(A2AErrorResponse.class, result.response());
        assertEquals("short-ID", error.getId());
        verify(exchange).open(any());
        verify(exchange, never()).submitInput(any(), any());
        verify(exchange, never()).close();
    }

    @Test
    void writeDeniedByBoundExchangeKeepsTheShortCallJsonRpcId() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        JSONRPCHandler handler = new JSONRPCHandler(CARD, requestHandler, Runnable::run);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(true);
        ServerCallContext context = selected11Context();
        Mockito.doThrow(new TaskNotFoundError())
                .when(exchange)
                .submitInput(any(), Mockito.eq(context));

        JSONRPCHandler.LiveLegResponse result =
                handler.dispatchLiveLeg(
                        context, TENANT, sendEnvelope("short-write-denied", "message-denied"), exchange);

        A2AErrorResponse error = assertInstanceOf(A2AErrorResponse.class, result.response());
        assertEquals("short-write-denied", error.getId());
        verify(requestHandler).authorizeTaskAccess(TASK_ID, context, TaskOperation.MESSAGE_SEND_STREAM);
        verify(exchange).submitInput(any(), Mockito.eq(context));
        verify(exchange, never()).submitInput(any());
    }

    @Test
    void malformedAndUnknownPayloadsKeepTheirOwnIdAndDoNotOpenOrSubmit() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        JSONRPCHandler handler = new JSONRPCHandler(CARD, requestHandler, Runnable::run);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false);

        JSONRPCHandler.LiveLegResponse malformed =
                handler.dispatchLiveLeg(
                        selected11Context(),
                        TENANT,
                        """
                        {"jsonrpc":"2.0","id":"bad-payload","method":"SendLiveMessage","params":{"tenant":"tenant-a","unknownPayload":{}}}
                        """,
                        exchange);
        A2AErrorResponse error = assertInstanceOf(A2AErrorResponse.class, malformed.response());
        assertEquals("bad-payload", error.getId());
        verify(exchange, never()).open(any());
        verify(exchange, never()).submitInput(any());

        JSONRPCHandler.LiveLegResponse wrongTenant =
                handler.dispatchLiveLeg(
                        selected11Context(),
                        TENANT,
                        """
                        {"jsonrpc":"2.0","id":"tenant-mismatch","method":"SendLiveMessage","params":{"tenant":"tenant-b","subscribe":{"id":"task-jsonrpc-live"}}}
                        """,
                        exchange);
        assertEquals(
                "tenant-mismatch",
                assertInstanceOf(A2AErrorResponse.class, wrongTenant.response()).getId());
        verify(exchange, never()).open(any());
    }

    @Test
    void selected11LiveRequestsRejectMalformedJsonAndBooleanIdsBeforeDispatch() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        JSONRPCHandler handler = new JSONRPCHandler(CARD, requestHandler, Runnable::run);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        List<String> invalidRequests =
                List.of(
                        "{\"jsonrpc\":\"2.0\",id:'bad',\"method\":\"SendLiveMessage\",\"params\":{}}",
                        "{\"jsonrpc\":\"2.0\",\"id\":true,\"method\":\"SendLiveMessage\",\"params\":{}}\n");

        for (String body : invalidRequests) {
            JSONRPCHandler.LiveLegResponse response =
                    handler.dispatchLiveLeg(selected11Context(), TENANT, body, exchange);
            assertInstanceOf(A2AErrorResponse.class, response.response());
        }

        verify(exchange, never()).open(any());
        verify(exchange, never()).submitInput(any());
    }

    @Test
    void selected11NumericEnvelopeIdIsLosslessOnErrorResponse() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        ServerCallContext context = selected11Context();
        Mockito.doThrow(new TaskNotFoundError())
                .when(requestHandler)
                .authorizeTaskAccess(
                        TASK_ID, context, TaskOperation.SUBSCRIBE_TO_TASK);
        JSONRPCHandler handler = new JSONRPCHandler(CARD, requestHandler, Runnable::run);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        String body =
                """
                {"jsonrpc":"2.0","id":4294967297,"method":"SendLiveMessage","params":{"tenant":"tenant-a","subscribe":{"tenant":"tenant-a","id":"task-jsonrpc-live"}}}
                """;

        JSONRPCHandler.LiveLegResponse response =
                handler.dispatchLiveLeg(context, TENANT, body, exchange);

        A2AErrorResponse error = assertInstanceOf(A2AErrorResponse.class, response.response());
        assertEquals("4294967297", ((Number) error.getId()).toString());
        String encoded = JSONRPCUtils.toJsonRPCErrorResponse(error.getId(), error.getError());
        assertEquals(
                "4294967297",
                JsonParser.parseString(encoded)
                        .getAsJsonObject()
                        .get("id")
                        .getAsBigDecimal()
                        .toPlainString());
        verify(exchange, never()).open(any());
        verify(exchange, never()).submitInput(any());
    }

    @Test
    void cancelledDownlinkAndConsumerFailureCloseTheSuppliedExchange() throws Exception {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        JSONRPCHandler handler = new JSONRPCHandler(CARD, requestHandler, Runnable::run);
        LiveRequestExchange cancelledExchange = Mockito.mock(LiveRequestExchange.class);
        when(cancelledExchange.isBound()).thenReturn(false);
        when(cancelledExchange.open(any()))
                .thenReturn(new LiveOpenResult(TASK_ID, task(), 1, 0, 0));
        when(cancelledExchange.observation()).thenReturn(pendingPublisher());
        JSONRPCHandler.LiveLegResponse response =
                handler.dispatchLiveLeg(
                        selected11Context(),
                        TENANT,
                        subscribeEnvelope("cancel-ID"),
                        cancelledExchange);
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        response.downlink()
                .subscribe(
                        new Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(Flow.Subscription value) {
                                subscription.set(value);
                                value.request(1);
                            }

                            @Override
                            public void onNext(SendStreamingMessageResponse item) {}

                            @Override
                            public void onError(Throwable throwable) {}

                            @Override
                            public void onComplete() {}
                        });
        subscription.get().cancel();
        verify(cancelledExchange).close();

        LiveRequestExchange failedExchange = Mockito.mock(LiveRequestExchange.class);
        when(failedExchange.isBound()).thenReturn(false);
        when(failedExchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(), 1, 0, 0));
        when(failedExchange.observation()).thenReturn(completeWithTask(task()));
        JSONRPCHandler.LiveLegResponse failed =
                handler.dispatchLiveLeg(
                        selected11Context(),
                        TENANT,
                        subscribeEnvelope("writer-ID"),
                        failedExchange);
        failed.downlink()
                .subscribe(
                        new Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(Flow.Subscription value) {
                                value.request(1);
                            }

                            @Override
                            public void onNext(SendStreamingMessageResponse item) {
                                throw new IllegalStateException("writer failed");
                            }

                            @Override
                            public void onError(Throwable throwable) {}

                            @Override
                            public void onComplete() {}
                        });
        verify(failedExchange).close();
    }

    @Test
    void throwingPublisherSubscriptionBecomesTerminalErrorAndClosesExchangeOnce()
            throws InterruptedException {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        JSONRPCHandler handler = new JSONRPCHandler(CARD, requestHandler, Runnable::run);
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(), 1, 0, 0));
        when(exchange.observation())
                .thenReturn(
                        subscriber -> {
                            throw new IllegalStateException("publisher subscribe failed");
                        });
        JSONRPCHandler.LiveLegResponse response =
                handler.dispatchLiveLeg(
                        selected11Context(), TENANT, subscribeEnvelope("subscribe-failure"), exchange);
        AtomicReference<SendStreamingMessageResponse> terminal = new AtomicReference<>();
        CountDownLatch completed = new CountDownLatch(1);

        response.downlink()
                .subscribe(
                        new Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(Flow.Subscription subscription) {
                                subscription.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(SendStreamingMessageResponse item) {
                                terminal.set(item);
                            }

                            @Override
                            public void onError(Throwable throwable) {
                                completed.countDown();
                            }

                            @Override
                            public void onComplete() {
                                completed.countDown();
                            }
                        });

        assertTrue(completed.await(5, TimeUnit.SECONDS));
        assertNotNull(terminal.get());
        assertNotNull(terminal.get().getError());
        Mockito.verify(exchange, Mockito.times(1)).close();
    }

    @Test
    void sameTaskObserversKeepSeparateExchangesDownlinksAndTheirOwnCallIds()
            throws Exception {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        JSONRPCHandler handler = new JSONRPCHandler(CARD, requestHandler, Runnable::run);
        LiveRequestExchange firstExchange = Mockito.mock(LiveRequestExchange.class);
        LiveRequestExchange secondExchange = Mockito.mock(LiveRequestExchange.class);
        when(firstExchange.isBound()).thenReturn(false, true);
        when(secondExchange.isBound()).thenReturn(false, true);
        when(firstExchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(), 3, 0, 0));
        when(secondExchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(), 3, 0, 0));
        when(firstExchange.observation()).thenReturn(completeWithTask(task()));
        when(secondExchange.observation()).thenReturn(completeWithTask(task()));
        ServerCallContext context = selected11Context();
        when(secondExchange.submitInput(any(), Mockito.eq(context)))
                .thenReturn(new LiveAcceptanceResult(task(), new BatchRange(2, 2)));

        JSONRPCHandler.LiveLegResponse firstOpened =
                handler.dispatchLiveLeg(
                        context, TENANT, subscribeEnvelope("observer-first"), firstExchange);
        JSONRPCHandler.LiveLegResponse secondOpened =
                handler.dispatchLiveLeg(
                        context, TENANT, subscribeEnvelope("observer-second"), secondExchange);
        String firstId = collectedSingleEventId(firstOpened, "observer-first");
        String secondId = collectedSingleEventId(secondOpened, "observer-second");

        JSONRPCHandler.LiveLegResponse shortCall =
                handler.dispatchLiveLeg(
                        context, TENANT, sendEnvelope("second-short", "message-B"), secondExchange);
        assertEquals(
                "second-short",
                assertInstanceOf(SendMessageResponse.class, shortCall.response()).getId());

        assertEquals("observer-first", firstId);
        assertEquals("observer-second", secondId);
        verify(firstExchange).open(any());
        verify(secondExchange).open(any());
        verify(firstExchange, never()).submitInput(any(), any());
        verify(secondExchange).submitInput(any(), Mockito.eq(context));
        verify(requestHandler, Mockito.times(2))
                .authorizeTaskAccess(TASK_ID, context, TaskOperation.SUBSCRIBE_TO_TASK);
        verify(requestHandler).authorizeTaskAccess(TASK_ID, context, TaskOperation.MESSAGE_SEND_STREAM);
        verify(firstExchange).close();
        verify(secondExchange).close();
    }

    private static String collectedSingleEventId(
            JSONRPCHandler.LiveLegResponse opened, String expectedId) throws Exception {
        assertNotNull(opened.downlink());
        AtomicReference<SendStreamingMessageResponse> event = new AtomicReference<>();
        CountDownLatch completed = new CountDownLatch(1);
        opened.downlink()
                .subscribe(
                        new Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(Flow.Subscription subscription) {
                                subscription.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(SendStreamingMessageResponse item) {
                                event.set(item);
                            }

                            @Override
                            public void onError(Throwable throwable) {
                                completed.countDown();
                            }

                            @Override
                            public void onComplete() {
                                completed.countDown();
                            }
                        });
        assertTrue(completed.await(5, TimeUnit.SECONDS));
        assertNotNull(event.get());
        assertEquals(expectedId, event.get().getId());
        return String.valueOf(event.get().getId());
    }

    @Test
    void boundSubscribeExchangeContinuesOpenerObservationAfterAShortInput()
            throws Exception {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        JSONRPCHandler handler = new JSONRPCHandler(CARD, requestHandler, Runnable::run);
        ManualEventPublisher events = new ManualEventPublisher();
        LiveRequestExchange exchange = Mockito.mock(LiveRequestExchange.class);
        when(exchange.isBound()).thenReturn(false, true);
        when(exchange.open(any())).thenReturn(new LiveOpenResult(TASK_ID, task(), 1, 0, 0));
        when(exchange.observation()).thenReturn(events.publisher());
        ServerCallContext context = selected11Context();
        when(exchange.submitInput(any(), Mockito.eq(context)))
                .thenReturn(new LiveAcceptanceResult(task(), new BatchRange(2, 2)));

        JSONRPCHandler.LiveLegResponse opened =
                handler.dispatchLiveLeg(
                        context, TENANT, subscribeEnvelope("observe-open"), exchange);
        List<SendStreamingMessageResponse> received = new java.util.concurrent.CopyOnWriteArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);
        opened.downlink()
                .subscribe(
                        new Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(Flow.Subscription subscription) {
                                subscription.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(SendStreamingMessageResponse item) {
                                received.add(item);
                            }

                            @Override
                            public void onError(Throwable throwable) {
                                completed.countDown();
                            }

                            @Override
                            public void onComplete() {
                                completed.countDown();
                            }
                        });
        events.emit(task());

        JSONRPCHandler.LiveLegResponse shortCall =
                handler.dispatchLiveLeg(
                        context, TENANT, sendEnvelope("observe-short", "message-B"), exchange);
        SendMessageResponse ack = assertInstanceOf(SendMessageResponse.class, shortCall.response());
        assertEquals("observe-short", ack.getId());
        assertEquals(1, received.size());

        events.emit(task());
        events.complete();
        assertTrue(completed.await(5, TimeUnit.SECONDS));
        assertEquals(2, received.size());
        assertEquals("observe-open", received.get(0).getId());
        assertEquals("observe-open", received.get(1).getId());
        verify(exchange).submitInput(any(), Mockito.eq(context));
        verify(exchange).close();
    }

    @Test
    void selected10DirectLiveDispatchIsRejectedWithItsOwnIdBeforeAnyExchangeOpen() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        JSONRPCHandler handler = new JSONRPCHandler(CARD, requestHandler, Runnable::run);
        ServerCallContext legacyContext =
                new ServerCallContext(UnauthenticatedUser.INSTANCE, Map.of(), Set.of(), "1.0");

        JSONRPCHandler.LiveLegResponse response =
                handler.dispatchLiveOpener(legacyContext, TENANT, subscribeEnvelope("legacy-1.0"));

        A2AErrorResponse error = assertInstanceOf(A2AErrorResponse.class, response.response());
        assertEquals("legacy-1.0", error.getId());
        assertEquals(-32004, error.getError().getCode());
        verify(requestHandler, never()).onOpenLiveExchange(any());
        verify(requestHandler, never()).authorizeTaskAccess(any(), any(), any());
    }

    @Test
    void directDispatchRemainsDisabledWhenRequestHandlerHasNoLiveImplementation() {
        RequestHandler requestHandler = Mockito.mock(RequestHandler.class);
        when(requestHandler.onOpenLiveExchange(any())).thenThrow(new UnsupportedOperationError());

        JSONRPCHandler.LiveLegResponse response =
                new JSONRPCHandler(CARD, requestHandler, Runnable::run)
                        .dispatchLiveOpener(
                                selected11Context(), TENANT, subscribeEnvelope("disabled-ID"));

        A2AErrorResponse error = assertInstanceOf(A2AErrorResponse.class, response.response());
        assertEquals("disabled-ID", error.getId());
        assertEquals(-32004, error.getError().getCode());
        verify(requestHandler).onOpenLiveExchange(any());
    }

    private static ServerCallContext selected11Context() {
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, Map.of(), Set.of(), "1.1");
    }

    private static String sendEnvelope(String id, String messageId) {
        return """
        {"jsonrpc":"2.0","id":"%s","method":"SendLiveMessage","params":{"tenant":"tenant-a","sendMessage":{"tenant":"tenant-a","message":{"taskId":"task-jsonrpc-live","contextId":"context-jsonrpc-live","messageId":"%s","role":"ROLE_USER","parts":[{"text":"hello"}]}}}}
        """
                .formatted(id, messageId);
    }

    private static String subscribeEnvelope(String id) {
        return """
        {"jsonrpc":"2.0","id":"%s","method":"SendLiveMessage","params":{"tenant":"tenant-a","subscribe":{"tenant":"tenant-a","id":"task-jsonrpc-live"}}}
        """
                .formatted(id);
    }

    private static Task task() {
        return Task.builder()
                .id(TASK_ID)
                .contextId(CONTEXT_ID)
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .build();
    }

    private static Flow.Publisher<StreamingEventKind> completeWithTask(Task task) {
        return subscriber ->
                subscriber.onSubscribe(
                        new Flow.Subscription() {
                            private boolean sent;

                            @Override
                            public void request(long count) {
                                if (!sent) {
                                    sent = true;
                                    subscriber.onNext(task);
                                    subscriber.onComplete();
                                }
                            }

                            @Override
                            public void cancel() {}
                        });
    }

    private static Flow.Publisher<StreamingEventKind> pendingPublisher() {
        return subscriber ->
                subscriber.onSubscribe(
                        new Flow.Subscription() {
                            @Override
                            public void request(long count) {}

                            @Override
                            public void cancel() {}
                        });
    }

    /** Emits events only when the test signals them, so the downlink stays under test control. */
    private static final class ManualEventPublisher {
        private final List<java.util.function.Consumer<Flow.Subscriber<? super StreamingEventKind>>> pending =
                new java.util.ArrayList<>();
        private Flow.@Nullable Subscriber<? super StreamingEventKind> subscriber;

        Flow.Publisher<StreamingEventKind> publisher() {
            return downstream ->
                    downstream.onSubscribe(
                            new Flow.Subscription() {
                                @Override
                                public void request(long count) {
                                    // Demand is unlimited for this fixture; never drain
                                    // reentrantly from inside request(), which would recurse
                                    // through the tube's per-item request(1) loop.
                                    subscriber = downstream;
                                }

                                @Override
                                public void cancel() {}
                            });
        }

        void emit(StreamingEventKind event) {
            pending.add(s -> s.onNext(event));
            drain();
        }

        void complete() {
            pending.add(Flow.Subscriber::onComplete);
            drain();
        }

        private void drain() {
            Flow.Subscriber<? super StreamingEventKind> current = subscriber;
            if (current == null) {
                return;
            }
            synchronized (pending) {
                for (java.util.function.Consumer<Flow.Subscriber<? super StreamingEventKind>> action : pending) {
                    action.accept(current);
                }
                pending.clear();
            }
        }
    }
}
