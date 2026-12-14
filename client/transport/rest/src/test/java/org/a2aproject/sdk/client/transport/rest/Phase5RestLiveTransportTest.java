package org.a2aproject.sdk.client.transport.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.util.JsonFormat;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.a2aproject.sdk.client.http.A2AHttpClient;
import org.a2aproject.sdk.client.http.A2AHttpClientFactory.ClientSelection;
import org.a2aproject.sdk.client.http.A2AHttpHeaders;
import org.a2aproject.sdk.client.http.A2AHttpResponse;
import org.a2aproject.sdk.client.http.ServerSentEvent;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportInput;
import org.a2aproject.sdk.client.transport.spi.TransportInputResult;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.grpc.utils.ProtoJsonUtils;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class Phase5RestLiveTransportTest {

    private static final AgentInterface INTERFACE = new AgentInterface(TransportProtocol.HTTP_JSON.asString(),
            "https://agent.example/a2a", null, "1.1");
    private static final AgentCard CARD = AgentCard.builder().name("Test Agent").description("Test Agent")
            .version("1.0").supportedInterfaces(List.of(INTERFACE))
            .capabilities(AgentCapabilities.builder().streaming(true).build())
            .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of()).build();

    @Test
    void openerUsesPinnedSendMessageEnvelopeTenantVersionAndCallContext() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder builder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = pendingDownlink(client, builder);
        AtomicReference<Consumer<ServerSentEvent>> receive = new AtomicReference<>();
        when(builder.postAsyncSSECallStatusAware(any(), any(), any())).thenAnswer(call -> {
            receive.set(call.getArgument(0));
            return downlink;
        });
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);
        ClientCallContext context = new ClientCallContext(Map.of("trace", "trace-live"),
                Map.of("Authorization", "Bearer live-test"));
        SendInputParams input = SendInputParams.builder().message(message("task-42", "context-42"))
                .tenant("tenant-a").build();

        TransportLiveSession session = transport.openLive(LiveOpenParams.sendInput(input),
                SpiCallOptions.defaults(), context);

        ArgumentCaptor<String> url = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(builder).url(url.capture());
        verify(builder).body(body.capture());
        verify(builder).addHeader("Content-Type", "application/a2a+json");
        verify(builder).addHeader("A2A-Version", "1.1");
        verify(builder).addHeader("Authorization", "Bearer live-test");
        assertEquals("https://agent.example:443/a2a/tenant-a/message:live", url.getValue());
        JsonObject request = JsonParser.parseString(body.getValue()).getAsJsonObject();
        assertTrue(request.has("sendMessage"));
        assertFalse(request.has("sendStreamingMessage"));
        assertEquals("tenant-a", request.get("tenant").getAsString());
        JsonObject sentMessage = request.getAsJsonObject("sendMessage").getAsJsonObject("message");
        assertEquals("task-42", sentMessage.get("taskId").getAsString());
        assertEquals("context-42", sentMessage.get("contextId").getAsString());
        assertEquals("1.1", transport.protocolVersion());
        assertEquals("1.1", INTERFACE.protocolVersion());
        assertFalse(transport.capabilities().contains(ClientFeature.LIVE));
        assertEquals("Bearer live-test", context.getHeaders().get("Authorization"));
        assertTrue(receive.get() != null);

        session.close();
        transport.close();
    }

    @Test
    void subscribeUsesPinnedTaskCursorAndTenantOnTheSameRestLivePath() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder builder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = pendingDownlink(client, builder);
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);

        TransportLiveSession session = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-sub", 17L, "tenant-b")),
                SpiCallOptions.defaults(), null);

        ArgumentCaptor<String> url = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(builder).url(url.capture());
        verify(builder).body(body.capture());
        verify(builder).addHeader("A2A-Version", "1.1");
        assertEquals("https://agent.example:443/a2a/tenant-b/message:live", url.getValue());
        JsonObject request = JsonParser.parseString(body.getValue()).getAsJsonObject();
        assertTrue(request.has("subscribe"));
        assertFalse(request.has("sendMessage"));
        assertEquals("tenant-b", request.get("tenant").getAsString());
        JsonObject subscription = request.getAsJsonObject("subscribe");
        assertEquals("task-sub", subscription.get("id").getAsString());
        assertEquals(17L, subscription.get("lastSeenGeneration").getAsLong());
        assertEquals("1.1", transport.protocolVersion());

        session.close();
        transport.close();
        verify(downlink).cancel();
    }

    @Test
    void closingBeforeResponseHeadersCancelsOnlyTheDownlinkAndEndsObservation() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder builder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = pendingDownlink(client, builder);
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);
        TransportLiveSession session = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-sub", null, null)),
                SpiCallOptions.defaults(), null);
        TransportObservation observation = session.observation();

        session.close();

        verify(downlink).cancel();
        assertEquals(TransportEnd.Kind.CANCELLED,
                observation.completion().toCompletableFuture().get().kind());
        transport.close();
    }

    @Test
    void lateShortCallResponseAfterCloseCannotReplaceIndeterminateInputResult() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder inputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncPostCall inputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CompletableFuture<Void> downlinkCompletion = new CompletableFuture<>();
        CompletableFuture<A2AHttpResponse> inputResponse = new CompletableFuture<>();
        when(client.createPost()).thenReturn(openerBuilder, inputBuilder);
        when(openerBuilder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(downlink);
        when(downlink.completion()).thenReturn(downlinkCompletion);
        when(inputBuilder.postAsyncResponse()).thenReturn(inputCall);
        when(inputCall.response()).thenReturn(inputResponse);
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);
        TransportLiveSession session = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-sub", null, null)),
                SpiCallOptions.defaults(), null);
        TransportInput input = session.submitInput(SendInputParams.builder()
                .message(message("task-sub", "context-sub")).build(), SpiCallOptions.defaults(), null);

        session.close();
        A2AHttpResponse lateSuccess = mock(A2AHttpResponse.class);
        when(lateSuccess.success()).thenReturn(true);
        inputResponse.complete(lateSuccess);
        TransportInputResult result = input.result().toCompletableFuture().get();

        assertEquals(TransportInputResult.Kind.INDETERMINATE, result.kind());
        assertEquals("task-sub", result.taskId());
        assertTrue(result.cause() instanceof CancellationException);
        verify(inputCall).cancel();
        transport.close();
    }

    @Test
    void halfCloseDrainsShortInputWithoutClosingTheDownlink() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder inputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncPostCall inputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CompletableFuture<Void> downlinkCompletion = new CompletableFuture<>();
        CompletableFuture<A2AHttpResponse> inputResponse = new CompletableFuture<>();
        when(client.createPost()).thenReturn(openerBuilder, inputBuilder);
        when(openerBuilder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(downlink);
        when(downlink.completion()).thenReturn(downlinkCompletion);
        when(inputBuilder.postAsyncResponse()).thenReturn(inputCall);
        when(inputCall.response()).thenReturn(inputResponse);
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);
        TransportLiveSession session = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-sub", null, null)),
                SpiCallOptions.defaults(), null);
        session.submitInput(SendInputParams.builder().message(message("task-sub", "context-sub")).build(),
                SpiCallOptions.defaults(), null);

        CompletionStage<Void> halfClose = session.halfCloseInput();
        assertFalse(halfClose.toCompletableFuture().isDone());
        verify(downlink, never()).cancel();
        A2AHttpResponse response = mock(A2AHttpResponse.class);
        when(response.success()).thenReturn(true);
        inputResponse.complete(response);
        halfClose.toCompletableFuture().get();

        verify(downlink, never()).cancel();
        assertFalse(session.observation().completion().toCompletableFuture().isDone());
        session.close();
        verify(downlink).cancel();
        transport.close();
    }

    @Test
    void halfCloseWaitsForAdmittedWriteBeforeItsResponseIsRegistered() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder inputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncPostCall inputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CountDownLatch writeStarted = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        CompletableFuture<A2AHttpResponse> inputResponse = new CompletableFuture<>();
        when(client.createPost()).thenReturn(openerBuilder, inputBuilder);
        when(openerBuilder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(downlink);
        when(downlink.completion()).thenReturn(new CompletableFuture<>());
        when(inputBuilder.postAsyncResponse()).thenAnswer(ignored -> {
            writeStarted.countDown();
            assertTrue(releaseWrite.await(5, TimeUnit.SECONDS));
            return inputCall;
        });
        when(inputCall.response()).thenReturn(inputResponse);
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);
        TransportLiveSession session = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-sub", null, null)),
                SpiCallOptions.defaults(), null);
        CompletableFuture<Void> submit = CompletableFuture.runAsync(() -> session.submitInput(
                SendInputParams.builder().message(message("task-sub", "context-sub")).build(),
                SpiCallOptions.defaults(), null));
        try {
            assertTrue(writeStarted.await(5, TimeUnit.SECONDS));
            CompletableFuture<Void> halfClose = session.halfCloseInput().toCompletableFuture();
            assertFalse(halfClose.isDone());
            releaseWrite.countDown();
            submit.get(5, TimeUnit.SECONDS);
            assertFalse(halfClose.isDone());
            A2AHttpResponse response = mock(A2AHttpResponse.class);
            when(response.success()).thenReturn(true);
            inputResponse.complete(response);
            halfClose.get(5, TimeUnit.SECONDS);
            verify(downlink, never()).cancel();
        } finally {
            releaseWrite.countDown();
            session.close();
            transport.close();
        }
    }

    @Test
    void downlinkCompletionClosesSessionAndSettlesPendingShortInput() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder inputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncPostCall inputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CompletableFuture<Void> downlinkCompletion = new CompletableFuture<>();
        when(client.createPost()).thenReturn(openerBuilder, inputBuilder);
        when(openerBuilder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(downlink);
        when(downlink.completion()).thenReturn(downlinkCompletion);
        when(inputBuilder.postAsyncResponse()).thenReturn(inputCall);
        when(inputCall.response()).thenReturn(new CompletableFuture<>());
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);
        TransportLiveSession session = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-sub", null, null)),
                SpiCallOptions.defaults(), null);
        TransportInput pending = session.submitInput(SendInputParams.builder()
                .message(message("task-sub", "context-sub")).build(), SpiCallOptions.defaults(), null);

        downlinkCompletion.complete(null);

        assertTrue(pending.currentResult() != null,
                "downlink completion must settle any input whose short-call result is still pending");
        assertEquals(TransportInputResult.Kind.INDETERMINATE, pending.currentResult().kind());
        verify(inputCall).cancel();
        transport.close();
    }

    @Test
    void cancellationFailuresDoNotInterruptCleanupOrOverwritePendingInputs() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder firstInputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder secondInputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder thirdInputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncPostCall firstInputCall = mock(A2AHttpClient.AsyncPostCall.class);
        A2AHttpClient.AsyncPostCall secondInputCall = mock(A2AHttpClient.AsyncPostCall.class);
        A2AHttpClient.AsyncPostCall thirdInputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CompletableFuture<Void> downlinkCompletion = new CompletableFuture<>();
        CompletableFuture<A2AHttpResponse> firstResponse = new CompletableFuture<>();
        CompletableFuture<A2AHttpResponse> secondResponse = new CompletableFuture<>();
        CompletableFuture<A2AHttpResponse> thirdResponse = new CompletableFuture<>();
        when(client.createPost()).thenReturn(openerBuilder, firstInputBuilder, secondInputBuilder, thirdInputBuilder);
        when(openerBuilder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(downlink);
        when(downlink.completion()).thenReturn(downlinkCompletion);
        when(firstInputBuilder.postAsyncResponse()).thenReturn(firstInputCall);
        when(secondInputBuilder.postAsyncResponse()).thenReturn(secondInputCall);
        when(thirdInputBuilder.postAsyncResponse()).thenReturn(thirdInputCall);
        when(firstInputCall.response()).thenReturn(firstResponse);
        when(secondInputCall.response()).thenReturn(secondResponse);
        when(thirdInputCall.response()).thenReturn(thirdResponse);
        IllegalStateException firstCancellationFailure = new IllegalStateException("first cancel failed");
        IllegalArgumentException secondCancellationFailure = new IllegalArgumentException("second cancel failed");
        UnsupportedOperationException thirdCancellationFailure = new UnsupportedOperationException("third cancel failed");
        doThrow(firstCancellationFailure).when(firstInputCall).cancel();
        doThrow(secondCancellationFailure).when(secondInputCall).cancel();
        doThrow(thirdCancellationFailure).when(thirdInputCall).cancel();
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);
        TransportLiveSession session = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-sub", null, null)),
                SpiCallOptions.defaults(), null);
        TransportInput firstInput = session.submitInput(input("message-1"), SpiCallOptions.defaults(), null);
        TransportInput secondInput = session.submitInput(input("message-2"), SpiCallOptions.defaults(), null);
        TransportInput thirdInput = session.submitInput(input("message-3"), SpiCallOptions.defaults(), null);

        downlinkCompletion.complete(null);
        assertThrows(RuntimeException.class, transport::close,
                "transport close reports cancellation failures after attempting stream cleanup");

        TransportInputResult firstResult = firstInput.currentResult();
        TransportInputResult secondResult = secondInput.currentResult();
        TransportInputResult thirdResult = thirdInput.currentResult();
        assertNotNull(firstResult, "first dispatched input must settle despite cancellation failures");
        assertNotNull(secondResult, "second dispatched input must settle despite cancellation failures");
        assertNotNull(thirdResult, "third dispatched input must settle despite cancellation failures");
        assertEquals(TransportInputResult.Kind.INDETERMINATE, firstResult.kind());
        assertEquals(TransportInputResult.Kind.INDETERMINATE, secondResult.kind());
        assertEquals(TransportInputResult.Kind.INDETERMINATE, thirdResult.kind());
        Throwable originalCloseCause = Objects.requireNonNull(firstResult.cause());
        assertTrue(originalCloseCause instanceof CancellationException,
                "cancellation failures must not replace the original close cause");
        assertSame(originalCloseCause, secondResult.cause());
        assertSame(originalCloseCause, thirdResult.cause());
        assertEquals(1, originalCloseCause.getSuppressed().length,
                "aggregate cancellation failures must be attached to the original close cause");
        Throwable aggregateCancellationFailure = originalCloseCause.getSuppressed()[0];
        assertEquals(2, aggregateCancellationFailure.getSuppressed().length);
        List<Throwable> reportedCancellationFailures = new ArrayList<>();
        reportedCancellationFailures.add(aggregateCancellationFailure);
        reportedCancellationFailures.addAll(List.of(aggregateCancellationFailure.getSuppressed()));
        assertTrue(reportedCancellationFailures.contains(firstCancellationFailure));
        assertTrue(reportedCancellationFailures.contains(secondCancellationFailure));
        assertTrue(reportedCancellationFailures.contains(thirdCancellationFailure));
        verify(firstInputCall, atLeastOnce()).cancel();
        verify(secondInputCall, atLeastOnce()).cancel();
        verify(thirdInputCall, atLeastOnce()).cancel();
        Field activeSessionsField = RestTransport.class.getDeclaredField("activeLiveSessions");
        activeSessionsField.setAccessible(true);
        assertTrue(((Set<?>) activeSessionsField.get(transport)).isEmpty(),
                "downlink termination must release transport ownership after cleanup");

        A2AHttpResponse lateSuccess = mock(A2AHttpResponse.class);
        when(lateSuccess.success()).thenReturn(true);
        firstResponse.complete(lateSuccess);
        assertSame(firstResult, firstInput.currentResult(), "late response must not replace terminal input result");
    }

    @Test
    void transportCloseContinuesAfterOneSessionsCancellationThrows() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class, withSettings().extraInterfaces(AutoCloseable.class));
        A2AHttpClient.PostBuilder firstOpenerBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder firstInputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder secondOpenerBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder secondInputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall firstDownlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncSSECall secondDownlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncPostCall firstInputCall = mock(A2AHttpClient.AsyncPostCall.class);
        A2AHttpClient.AsyncPostCall secondInputCall = mock(A2AHttpClient.AsyncPostCall.class);
        when(client.createPost()).thenReturn(firstOpenerBuilder, firstInputBuilder,
                secondOpenerBuilder, secondInputBuilder);
        when(firstOpenerBuilder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(firstDownlink);
        when(secondOpenerBuilder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(secondDownlink);
        when(firstDownlink.completion()).thenReturn(new CompletableFuture<>());
        when(secondDownlink.completion()).thenReturn(new CompletableFuture<>());
        when(firstInputBuilder.postAsyncResponse()).thenReturn(firstInputCall);
        when(secondInputBuilder.postAsyncResponse()).thenReturn(secondInputCall);
        when(firstInputCall.response()).thenReturn(new CompletableFuture<>());
        when(secondInputCall.response()).thenReturn(new CompletableFuture<>());
        RestTransport transport = new RestTransport(null, CARD, INTERFACE, null, false,
                () -> new ClientSelection(client, true));
        TransportLiveSession firstSession = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-first", null, null)),
                SpiCallOptions.defaults(), null);
        TransportInput firstInput = firstSession.submitInput(input("message-first"), SpiCallOptions.defaults(), null);
        TransportLiveSession secondSession = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-second", null, null)),
                SpiCallOptions.defaults(), null);
        TransportInput secondInput = secondSession.submitInput(input("message-second"), SpiCallOptions.defaults(), null);
        assertEquals(TransportInput.DispatchDecision.PERMITTED, firstInput.currentDispatchDecision());
        assertEquals(TransportInput.DispatchDecision.PERMITTED, secondInput.currentDispatchDecision());

        Field activeSessionsField = RestTransport.class.getDeclaredField("activeLiveSessions");
        activeSessionsField.setAccessible(true);
        Object firstVisitedSession = ((Set<?>) activeSessionsField.get(transport)).iterator().next();
        IllegalStateException cancellationFailure = new IllegalStateException("selected session cancel failed");
        if (firstVisitedSession == firstSession) {
            doThrow(cancellationFailure).when(firstInputCall).cancel();
        } else {
            assertSame(secondSession, firstVisitedSession);
            doThrow(cancellationFailure).when(secondInputCall).cancel();
        }

        RuntimeException closeFailure = assertThrows(RuntimeException.class, transport::close);

        assertEquals("Failed to cancel one or more REST live session calls", closeFailure.getMessage());
        assertTrue(closeFailure.getSuppressed().length > 0,
                "failures from later cleanup steps must be reported after continuing cleanup");
        assertNotNull(firstInput.currentResult(), "first dispatched input must settle during transport close");
        assertNotNull(secondInput.currentResult(), "second dispatched input must settle during transport close");
        assertTrue(firstSession.observation().completion().toCompletableFuture().isDone());
        assertTrue(secondSession.observation().completion().toCompletableFuture().isDone());
        assertEquals(TransportEnd.Kind.CANCELLED,
                firstSession.observation().completion().toCompletableFuture().get().kind());
        assertEquals(TransportEnd.Kind.CANCELLED,
                secondSession.observation().completion().toCompletableFuture().get().kind());
        assertTrue(((Set<?>) activeSessionsField.get(transport)).isEmpty(),
                "transport close must release ownership of both live sessions");
        Field activeObservationsField = RestTransport.class.getDeclaredField("activeObservations");
        activeObservationsField.setAccessible(true);
        assertTrue(((Set<?>) activeObservationsField.get(transport)).isEmpty(),
                "transport close must release ownership of both observations");
        verify((AutoCloseable) client).close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void transportCloseReportsEachDistinctFailureOnce() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);
        AtomicReference<RuntimeException> firstFailure = new AtomicReference<>();
        AtomicReference<RuntimeException> secondFailure = new AtomicReference<>();
        AtomicReference<RuntimeException> thirdFailure = new AtomicReference<>();
        AtomicReference<RuntimeException> fourthFailure = new AtomicReference<>();
        TransportObservation first = TransportObservation.create(SpiCallOptions.defaults(),
                () -> { throw Objects.requireNonNull(firstFailure.get()); });
        TransportObservation second = TransportObservation.create(SpiCallOptions.defaults(),
                () -> { throw Objects.requireNonNull(secondFailure.get()); });
        TransportObservation third = TransportObservation.create(SpiCallOptions.defaults(),
                () -> { throw Objects.requireNonNull(thirdFailure.get()); });
        TransportObservation fourth = TransportObservation.create(SpiCallOptions.defaults(),
                () -> { throw Objects.requireNonNull(fourthFailure.get()); });
        Map<TransportObservation, AtomicReference<RuntimeException>> failuresByObservation = Map.of(
                first, firstFailure, second, secondFailure, third, thirdFailure, fourth, fourthFailure);
        Field observationsField = RestTransport.class.getDeclaredField("activeObservations");
        observationsField.setAccessible(true);
        Set<TransportObservation> active = (Set<TransportObservation>) observationsField.get(transport);
        active.addAll(failuresByObservation.keySet());
        RuntimeException a = new IllegalStateException("A");
        RuntimeException b = new IllegalStateException("B");
        RuntimeException c = new IllegalStateException("C");
        List<RuntimeException> orderedFailures = List.of(a, b, b, c);
        int index = 0;
        for (TransportObservation observation : active) {
            failuresByObservation.get(observation).set(orderedFailures.get(index++));
        }
        assertEquals(4, index);

        RuntimeException thrown = assertThrows(RuntimeException.class, transport::close);

        assertSame(a, thrown);
        assertEquals(2, thrown.getSuppressed().length);
        assertSame(b, thrown.getSuppressed()[0]);
        assertSame(c, thrown.getSuppressed()[1]);
    }

    @Test
    void shortCallAcknowledgementCommitsItsOwnRequestLocally() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder inputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncPostCall inputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CompletableFuture<Void> downlinkCompletion = new CompletableFuture<>();
        CompletableFuture<A2AHttpResponse> inputResponse = new CompletableFuture<>();
        when(client.createPost()).thenReturn(openerBuilder, inputBuilder);
        when(openerBuilder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(downlink);
        when(downlink.completion()).thenReturn(downlinkCompletion);
        when(inputBuilder.postAsyncResponse()).thenReturn(inputCall);
        when(inputCall.response()).thenReturn(inputResponse);
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);
        TransportLiveSession session = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-sub", null, null)),
                SpiCallOptions.defaults(), null);
        TransportInput input = session.submitInput(input("message-ack"), SpiCallOptions.defaults(), null);

        inputResponse.complete(httpResponse(200, true, taskAckBody("task-sub", 4)));
        TransportInputResult result = input.result().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertEquals(TransportInputResult.Kind.COMMITTED, result.kind());
        assertEquals(TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT, result.evidence());
        assertEquals("task-sub", result.taskId());
        assertEquals("message-ack", result.protocolReference());
        assertTrue(result.afterDispatch());
        verify(downlink, never()).cancel();
        assertFalse(session.observation().completion().toCompletableFuture().isDone(),
                "an acknowledged short call must not end the downlink");
        session.close();
        transport.close();
    }

    @Test
    void shortCallAcknowledgementUsesTheMessagesOwnReference() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder inputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncPostCall inputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CompletableFuture<Void> downlinkCompletion = new CompletableFuture<>();
        CompletableFuture<A2AHttpResponse> inputResponse = new CompletableFuture<>();
        when(client.createPost()).thenReturn(openerBuilder, inputBuilder);
        when(openerBuilder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(downlink);
        when(downlink.completion()).thenReturn(downlinkCompletion);
        when(inputBuilder.postAsyncResponse()).thenReturn(inputCall);
        when(inputCall.response()).thenReturn(inputResponse);
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);
        TransportLiveSession session = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-sub", null, null)),
                SpiCallOptions.defaults(), null);
        Message message = Message.builder().role(Message.Role.ROLE_USER).taskId("task-sub")
                .contextId("context-sub").parts(List.of(new TextPart("hello"))).build();
        TransportInput input = session.submitInput(SendInputParams.builder().message(message).build(),
                SpiCallOptions.defaults(), null);

        inputResponse.complete(httpResponse(200, true, taskAckBody("task-sub", 5)));
        TransportInputResult result = input.result().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertEquals(TransportInputResult.Kind.COMMITTED, result.kind());
        assertEquals(message.messageId(), result.protocolReference(),
                "an input carrying a message ID is acknowledged under that caller-local reference");
        session.close();
        transport.close();
    }

    @Test
    void shortCallRejectionIsCallerLocalAndLeavesTheSessionUsable() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder firstInputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder secondInputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncPostCall firstInputCall = mock(A2AHttpClient.AsyncPostCall.class);
        A2AHttpClient.AsyncPostCall secondInputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CompletableFuture<Void> downlinkCompletion = new CompletableFuture<>();
        CompletableFuture<A2AHttpResponse> firstResponse = new CompletableFuture<>();
        CompletableFuture<A2AHttpResponse> secondResponse = new CompletableFuture<>();
        when(client.createPost()).thenReturn(openerBuilder, firstInputBuilder, secondInputBuilder);
        when(openerBuilder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(downlink);
        when(downlink.completion()).thenReturn(downlinkCompletion);
        when(firstInputBuilder.postAsyncResponse()).thenReturn(firstInputCall);
        when(secondInputBuilder.postAsyncResponse()).thenReturn(secondInputCall);
        when(firstInputCall.response()).thenReturn(firstResponse);
        when(secondInputCall.response()).thenReturn(secondResponse);
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);
        TransportLiveSession session = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-sub", null, null)),
                SpiCallOptions.defaults(), null);
        TransportInput rejected = session.submitInput(input("message-rejected"), SpiCallOptions.defaults(), null);
        TransportInput pending = session.submitInput(input("message-later"), SpiCallOptions.defaults(), null);

        firstResponse.complete(httpResponse(422, false,
                structuredErrorBody("INVALID_PARAMS", "Live input identity does not match the task")));
        TransportInputResult rejectedResult = rejected.result().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertEquals(TransportInputResult.Kind.REJECTED, rejectedResult.kind());
        assertEquals(TransportInputResult.Evidence.EXACT_REQUEST_REJECTION, rejectedResult.evidence());
        assertEquals("task-sub", rejectedResult.taskId());
        assertEquals("message-rejected", rejectedResult.protocolReference());
        assertTrue(rejectedResult.cause() instanceof A2AClientException);
        assertNull(pending.currentResult(), "a caller-local rejection must not settle another input");
        verify(downlink, never()).cancel();

        secondResponse.complete(httpResponse(200, true, taskAckBody("task-sub", 6)));
        TransportInputResult laterResult = pending.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportInputResult.Kind.COMMITTED, laterResult.kind(),
                "the session stays usable after a caller-local rejection");
        session.close();
        transport.close();
    }

    @Test
    void ambiguousShortCallErrorsStayIndeterminate() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder firstInputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder secondInputBuilder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncPostCall firstInputCall = mock(A2AHttpClient.AsyncPostCall.class);
        A2AHttpClient.AsyncPostCall secondInputCall = mock(A2AHttpClient.AsyncPostCall.class);
        when(client.createPost()).thenReturn(openerBuilder, firstInputBuilder, secondInputBuilder);
        when(openerBuilder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(downlink);
        when(downlink.completion()).thenReturn(new CompletableFuture<>());
        when(firstInputBuilder.postAsyncResponse()).thenReturn(firstInputCall);
        when(secondInputBuilder.postAsyncResponse()).thenReturn(secondInputCall);
        when(firstInputCall.response()).thenReturn(new CompletableFuture<>());
        when(secondInputCall.response()).thenReturn(new CompletableFuture<>());
        RestTransport transport = new RestTransport(client, CARD, INTERFACE, null);
        TransportLiveSession session = transport.openLive(
                LiveOpenParams.subscribe(new ObserveTaskParams("task-sub", null, null)),
                SpiCallOptions.defaults(), null);
        TransportInput internalErrored = session.submitInput(input("message-internal"),
                SpiCallOptions.defaults(), null);
        TransportInput unmapped = session.submitInput(input("message-unmapped"), SpiCallOptions.defaults(), null);

        CompletableFuture<A2AHttpResponse> firstResponse = (CompletableFuture<A2AHttpResponse>)
                firstInputCall.response();
        CompletableFuture<A2AHttpResponse> secondResponse = (CompletableFuture<A2AHttpResponse>)
                secondInputCall.response();
        firstResponse.complete(httpResponse(500, false, structuredErrorBody("INTERNAL", "Internal error")));
        secondResponse.complete(httpResponse(502, false, "{\"unexpected\":true}"));

        TransportInputResult internalResult = internalErrored.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        TransportInputResult unmappedResult = unmapped.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportInputResult.Kind.INDETERMINATE, internalResult.kind(),
                "INTERNAL may mask a post-commit unknown outcome and cannot prove noncommit");
        assertEquals("message-internal", internalResult.protocolReference());
        assertEquals(TransportInputResult.Kind.INDETERMINATE, unmappedResult.kind(),
                "an unmapped status cannot prove noncommit");
        session.close();
        transport.close();
    }

    private static A2AHttpResponse httpResponse(int status, boolean success, String body) {
        A2AHttpResponse response = mock(A2AHttpResponse.class);
        when(response.status()).thenReturn(status);
        when(response.success()).thenReturn(success);
        when(response.body()).thenReturn(body);
        when(response.headers()).thenReturn(A2AHttpHeaders.EMPTY);
        return response;
    }

    private static String taskAckBody(String taskId, long generation) throws Exception {
        Task task = Task.builder().id(taskId).contextId("context-sub")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(generation).build();
        return ProtoJsonUtils.toJson(JsonFormat.printer().alwaysPrintFieldsWithNoPresence(),
                ProtoUtils.ToProto.task(task));
    }

    private static String structuredErrorBody(String reason, String message) {
        return "{\"error\":{\"code\":422,\"message\":" + quotes(message)
                + ",\"status\":\"INVALID_ARGUMENT\",\"details\":[{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\","
                + "\"reason\":\"" + reason + "\",\"domain\":\"a2a-protocol.org\"}]}}";
    }

    private static String quotes(String value) {
        return "\"" + value + "\"";
    }

    private static A2AHttpClient.AsyncSSECall pendingDownlink(A2AHttpClient client,
            A2AHttpClient.PostBuilder builder) throws Exception {
        A2AHttpClient.AsyncSSECall call = mock(A2AHttpClient.AsyncSSECall.class);
        when(client.createPost()).thenReturn(builder);
        when(builder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(call);
        when(call.completion()).thenReturn(new CompletableFuture<>());
        return call;
    }

    private static Message message(String taskId, String contextId) {
        return Message.builder().role(Message.Role.ROLE_USER).messageId("message-live")
                .taskId(taskId).contextId(contextId).parts(List.of(new TextPart("hello"))).build();
    }

    private static SendInputParams input(String messageId) {
        return SendInputParams.builder().message(Message.builder().role(Message.Role.ROLE_USER)
                .messageId(messageId).taskId("task-sub").contextId("context-sub")
                .parts(List.of(new TextPart("hello"))).build()).build();
    }
}
