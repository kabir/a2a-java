package org.a2aproject.sdk.transport.rest.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.a2aproject.sdk.common.MediaType;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.server.AgentCardCacheMetadata;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.config.DefaultValuesConfigProvider;
import org.a2aproject.sdk.server.requesthandlers.LiveAcceptanceResult;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenParams;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenResult;
import org.a2aproject.sdk.server.requesthandlers.LiveRequestExchange;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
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

    private static RestHandler handler(RequestHandler requestHandler) {
        return new RestHandler(CARD, new AgentCardCacheMetadata(CARD, new DefaultValuesConfigProvider()),
                requestHandler, Runnable::run);
    }

    private static ServerCallContext selected11Context() {
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, Map.of("leg", "test"), Set.of(), "1.1");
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
