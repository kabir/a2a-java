package org.a2aproject.sdk.client.transport.jsonrpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.a2aproject.sdk.client.http.A2AHttpClient;
import org.a2aproject.sdk.client.http.A2AHttpHeaders;
import org.a2aproject.sdk.client.http.A2AHttpResponse;
import org.a2aproject.sdk.client.http.ServerSentEvent;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportEnd;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportInput;
import org.a2aproject.sdk.client.transport.spi.TransportInputResult;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.A2AClientHTTPError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Controlled JSON-RPC live call and HTTP lifecycle tests; the transport does not advertise LIVE. */
class Phase5JsonRpcLiveTransportTest {
    private static final String TASK_ID = "task-jsonrpc-live";
    private static final AgentInterface INTERFACE =
            new AgentInterface(
                    TransportProtocol.JSONRPC.asString(), "https://agent.example/a2a", null, "1.1");
    private static final AgentCard CARD =
            AgentCard.builder()
                    .name("JSON-RPC live test")
                    .description("JSON-RPC live mapping")
                    .version("1.0")
                    .supportedInterfaces(List.of(INTERFACE))
                    .capabilities(AgentCapabilities.builder().streaming(true).build())
                    .defaultInputModes(List.of("text/plain"))
                    .defaultOutputModes(List.of("text/plain"))
                    .skills(List.of())
                    .build();

    @Test
    void openerAndShortCallUseIndependentIdsPinnedMethodVersionTenantAndContexts()
            throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder inputBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = pendingDownlink(client, openerBuilder);
        A2AHttpClient.AsyncPostCall inputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CompletableFuture<A2AHttpResponse> response = new CompletableFuture<>();
        when(client.createPost()).thenReturn(openerBuilder, inputBuilder);
        when(inputBuilder.postAsyncResponse()).thenReturn(inputCall);
        when(inputCall.response()).thenReturn(response);
        JSONRPCTransport transport = transport(client);
        ClientCallContext openerContext =
                new ClientCallContext(Map.of(), Map.of("Authorization", "Bearer opener"));
        ClientCallContext inputContext =
                new ClientCallContext(Map.of(), Map.of("Authorization", "Bearer input"));
        TransportLiveSession session =
                transport.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, 9L, "tenant-a")),
                        SpiCallOptions.defaults(),
                        openerContext);

        ArgumentCaptor<String> openerBody = ArgumentCaptor.forClass(String.class);
        verify(openerBuilder).body(openerBody.capture());
        JsonObject opener = JsonParser.parseString(openerBody.getValue()).getAsJsonObject();
        String openerId = opener.get("id").getAsString();
        assertEquals("SendLiveMessage", opener.get("method").getAsString());
        assertEquals("tenant-a", opener.getAsJsonObject("params").get("tenant").getAsString());
        assertEquals(
                TASK_ID,
                opener.getAsJsonObject("params")
                        .getAsJsonObject("subscribe")
                        .get("id")
                        .getAsString());
        assertEquals(
                9L,
                opener.getAsJsonObject("params")
                        .getAsJsonObject("subscribe")
                        .get("lastSeenGeneration")
                        .getAsLong());
        verify(openerBuilder).addHeader("A2A-Version", "1.1");
        verify(openerBuilder).addHeader("Authorization", "Bearer opener");
        assertFalse(transport.capabilities().contains(ClientFeature.LIVE));

        TransportInput input =
                session.submitInput(
                        input(TASK_ID, "context-input", "message-input"),
                        SpiCallOptions.defaults(),
                        inputContext);
        ArgumentCaptor<String> inputBody = ArgumentCaptor.forClass(String.class);
        verify(inputBuilder).body(inputBody.capture());
        JsonObject shortRequest = JsonParser.parseString(inputBody.getValue()).getAsJsonObject();
        String shortId = shortRequest.get("id").getAsString();
        assertTrue(!openerId.equals(shortId));
        assertEquals("SendLiveMessage", shortRequest.get("method").getAsString());
        JsonObject params = shortRequest.getAsJsonObject("params");
        assertEquals("tenant-a", params.get("tenant").getAsString());
        assertEquals(
                TASK_ID,
                params.getAsJsonObject("sendMessage")
                        .getAsJsonObject("message")
                        .get("taskId")
                        .getAsString());
        assertEquals(
                "context-input",
                params.getAsJsonObject("sendMessage")
                        .getAsJsonObject("message")
                        .get("contextId")
                        .getAsString());
        verify(inputBuilder).addHeader("A2A-Version", "1.1");
        verify(inputBuilder).addHeader("Authorization", "Bearer input");

        whenSuccess(
                response,
                """
                {"jsonrpc":"2.0","id":"%s","result":{"task":{"id":"%s"}}}
                """
                        .formatted(shortId, TASK_ID));
        TransportInputResult result = input.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportInputResult.Kind.INDETERMINATE, result.kind());
        session.close();
        transport.close();
    }

    @Test
    void openerCancellationBeforeHeadersEndsObservationAndCancelsOnlyItsHttpCall()
            throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder builder = mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = pendingDownlink(client, builder);
        JSONRPCTransport transport = transport(client);
        TransportLiveSession session =
                transport.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                        SpiCallOptions.defaults(),
                        null);
        TransportObservation observation = session.observation();

        session.close();

        verify(downlink).cancel();
        assertEquals(
                TransportEnd.Kind.CANCELLED,
                observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
        transport.close();
    }

    @Test
    void openerPreparationFailureIsNotSentAndTerminatesObservation() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        when(client.createPost()).thenThrow(new IllegalStateException("builder unavailable"));
        JSONRPCTransport transport = transport(client);

        TransportLiveSession session =
                transport.openLive(
                        LiveOpenParams.sendInput(input(TASK_ID, "ctx", "opening")),
                        SpiCallOptions.defaults(),
                        null);

        assertEquals(
                TransportInputResult.Kind.NOT_SENT,
                session.openingInput().result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
        assertTrue(
                session.observation()
                        .completion()
                        .toCompletableFuture()
                        .get(5, TimeUnit.SECONDS)
                        .cause()
                        != null);
        verify(client).createPost();
        transport.close();
    }

    @Test
    void lateShortResponseAfterCloseCannotReplaceIndeterminateInput() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder inputBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = pendingDownlink(client, openerBuilder);
        A2AHttpClient.AsyncPostCall inputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CompletableFuture<A2AHttpResponse> inputResponse = new CompletableFuture<>();
        when(client.createPost()).thenReturn(openerBuilder, inputBuilder);
        when(inputBuilder.postAsyncResponse()).thenReturn(inputCall);
        when(inputCall.response()).thenReturn(inputResponse);
        JSONRPCTransport transport = transport(client);
        TransportLiveSession session =
                transport.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                        SpiCallOptions.defaults(),
                        null);
        TransportInput input =
                session.submitInput(
                        input(TASK_ID, "context", "message"), SpiCallOptions.defaults(), null);

        session.close();
        A2AHttpResponse late = mock(A2AHttpResponse.class);
        when(late.success()).thenReturn(true);
        when(late.body())
                .thenReturn(
                        """
                        {"jsonrpc":"2.0","id":"late","result":{}}
                        """);
        inputResponse.complete(late);

        TransportInputResult result = input.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportInputResult.Kind.INDETERMINATE, result.kind());
        assertTrue(result.cause() instanceof CancellationException);
        verify(inputCall).cancel();
        verify(downlink).cancel();
        transport.close();
    }

    @Test
    void halfCloseWaitsForAdmittedWriteAndResponseWhileKeepingDownlinkOpen() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder inputBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = pendingDownlink(client, openerBuilder);
        A2AHttpClient.AsyncPostCall inputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CountDownLatch builderCreationStarted = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        CompletableFuture<A2AHttpResponse> inputResponse = new CompletableFuture<>();
        AtomicInteger createPostCalls = new AtomicInteger();
        when(client.createPost())
                .thenAnswer(
                        ignored -> {
                            if (createPostCalls.getAndIncrement() == 0) return openerBuilder;
                            builderCreationStarted.countDown();
                            assertTrue(releaseWrite.await(5, TimeUnit.SECONDS));
                            return inputBuilder;
                        });
        when(inputBuilder.postAsyncResponse()).thenReturn(inputCall);
        when(inputCall.response()).thenReturn(inputResponse);
        JSONRPCTransport transport = transport(client);
        TransportLiveSession session =
                transport.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                        SpiCallOptions.defaults(),
                        null);
        var submitted =
                CompletableFuture.supplyAsync(
                        () ->
                                session.submitInput(
                                        input(TASK_ID, "ctx", "message"),
                                        SpiCallOptions.defaults(),
                                        null));
        assertTrue(builderCreationStarted.await(5, TimeUnit.SECONDS));

        CompletableFuture<Void> halfClose = session.halfCloseInput().toCompletableFuture();
        assertFalse(halfClose.isDone());
        releaseWrite.countDown();
        TransportInput input = submitted.get(5, TimeUnit.SECONDS);
        assertFalse(halfClose.isDone());
        verify(downlink, never()).cancel();
        A2AHttpResponse success = mock(A2AHttpResponse.class);
        when(success.success()).thenReturn(true);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(inputBuilder).body(body.capture());
        String shortId =
                JsonParser.parseString(body.getValue()).getAsJsonObject().get("id").getAsString();
        when(success.body())
                .thenReturn(
                        """
                        {"jsonrpc":"2.0","id":"%s","result":{"task":{"id":"%s"}}}
                        """
                                .formatted(shortId, TASK_ID));
        inputResponse.complete(success);
        halfClose.get(5, TimeUnit.SECONDS);
        assertEquals(
                TransportInputResult.Kind.INDETERMINATE,
                input.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
        verify(downlink, never()).cancel();
        assertFalse(session.observation().completion().toCompletableFuture().isDone());
        session.close();
        verify(downlink).cancel();
        transport.close();
    }

    @Test
    void halfCloseBeforeDownlinkCompletionSettlesInputsAndDrainWhenCancellationThrows()
            throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder inputBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.AsyncSSECall downlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncPostCall inputCall = mock(A2AHttpClient.AsyncPostCall.class);
        A2AHttpClient.AsyncPostCall secondInputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CompletableFuture<Void> downlinkCompletion = new CompletableFuture<>();
        CompletableFuture<A2AHttpResponse> inputResponse = new CompletableFuture<>();
        CompletableFuture<A2AHttpResponse> secondInputResponse = new CompletableFuture<>();
        AtomicReference<Consumer<ServerSentEvent>> onEvent = new AtomicReference<>();
        AtomicReference<Runnable> onComplete = new AtomicReference<>();
        when(client.createPost()).thenReturn(openerBuilder, inputBuilder);
        when(openerBuilder.postAsyncSSECallStatusAware(any(), any(), any()))
                .thenAnswer(
                        call -> {
                            onEvent.set(call.getArgument(0));
                            onComplete.set(call.getArgument(2));
                            return downlink;
                        });
        when(downlink.completion()).thenReturn(downlinkCompletion);
        when(inputBuilder.postAsyncResponse()).thenReturn(inputCall, secondInputCall);
        when(inputCall.response()).thenReturn(inputResponse);
        when(secondInputCall.response()).thenReturn(secondInputResponse);
        doThrow(new IllegalStateException("downlink cancel failed")).when(downlink).cancel();
        doThrow(new IllegalStateException("input cancel failed")).when(inputCall).cancel();
        doThrow(new IllegalStateException("second input cancel failed"))
                .when(secondInputCall)
                .cancel();
        JSONRPCTransport transport = transport(client);
        TransportLiveSession session =
                transport.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                        SpiCallOptions.defaults(),
                        null);
        TransportInput input =
                session.submitInput(
                        input(TASK_ID, "ctx", "message"), SpiCallOptions.defaults(), null);
        TransportInput secondInput =
                session.submitInput(
                        input(TASK_ID, "ctx", "second-message"), SpiCallOptions.defaults(), null);
        var inputResult = input.result();
        var secondInputResult = secondInput.result();
        CompletableFuture<Void> drain = session.halfCloseInput().toCompletableFuture();
        assertFalse(drain.isDone());

        onComplete.get().run();
        downlinkCompletion.complete(null);
        assertEquals(
                TransportInputResult.Kind.INDETERMINATE,
                inputResult.toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
        assertEquals(
                TransportInputResult.Kind.INDETERMINATE,
                secondInputResult.toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
        drain.get(5, TimeUnit.SECONDS);
        try {
            session.close();
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("cancel"));
        }
        assertEquals(
                TransportInputResult.Kind.INDETERMINATE,
                inputResult.toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
        verify(downlink).cancel();
        verify(inputCall).cancel();
        verify(secondInputCall).cancel();
        try {
            transport.close();
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("input cancel failed"));
        }
    }

    @Test
    void shortCallChecksErrorEnvelopeIdBeforeWrappingHttpStatus() throws Exception {
        assertShortCallHttpFailure(
                requestId ->
                        """
                        {"jsonrpc":"2.0","id":"%s","error":{"code":-32000,"message":"denied"}}
                        """.formatted(requestId),
                A2AClientHTTPError.class);
        assertShortCallHttpFailure(
                ignored ->
                        """
                        {"jsonrpc":"2.0","id":"wrong","error":{"code":-32000,"message":"denied"}}
                        """,
                A2AClientException.class);
        assertShortCallHttpFailure(
                ignored ->
                        """
                        {"jsonrpc":"2.0","id":null,"error":{"code":-32700,"message":"parse error"}}
                        """,
                A2AClientHTTPError.class);
        assertShortCallHttpFailure(ignored -> "proxy denied", A2AClientHTTPError.class);
    }

    @Test
    void liveRequiresSelected11AndIsNotAdvertisedForLegacyTransports() {
        A2AHttpClient client = mock(A2AHttpClient.class);
        AgentInterface legacyInterface =
                new AgentInterface(
                        TransportProtocol.JSONRPC.asString(), "https://agent.example/a2a", null, "1.0");
        JSONRPCTransport legacy =
                new JSONRPCTransport(client, null, legacyInterface, null);

        assertFalse(legacy.capabilities().contains(ClientFeature.LIVE));
        assertThrows(
                UnsupportedOperationException.class,
                () ->
                        legacy.openLive(
                                LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                                SpiCallOptions.defaults(),
                                null));
        verify(client, never()).createPost();
    }

    @Test
    void expiredAdmissionDeadlineRejectsShortInputsLocallyWithoutAnyRequest() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        pendingDownlink(client, openerBuilder);
        JSONRPCTransport transport = transport(client);
        TransportLiveSession session =
                transport.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                        SpiCallOptions.defaults(),
                        null);

        TransportInput deadlineInput =
                session.submitInput(
                        input(TASK_ID, "ctx", "message"),
                        SpiCallOptions.defaults(),
                        null,
                        java.time.Duration.ZERO,
                        () -> TransportInput.DispatchDecision.PERMITTED);
        TransportInput prepared =
                TransportInput.prepare(
                        "prepared-local",
                        recorder ->
                                recorder.record(TransportInput.DispatchDecision.PERMITTED, null));
        session.submitPreparedInput(
                input(TASK_ID, "ctx", "second"),
                SpiCallOptions.defaults(),
                null,
                java.time.Duration.ZERO,
                prepared);

        for (TransportInput locallyRejected : List.of(deadlineInput, prepared)) {
            TransportInputResult result =
                    locallyRejected.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(TransportInputResult.Kind.NOT_SENT, result.kind());
            assertEquals(
                    TransportInput.DispatchDecision.DEADLINE_EXPIRED,
                    locallyRejected.currentDispatchDecision());
            assertTrue(result.cause() instanceof java.util.concurrent.TimeoutException);
        }
        // Only the opener request was ever built: neither rejected leg reached the wire.
        verify(client, times(1)).createPost();
        session.close();
        transport.close();
    }

    @Test
    void shortInputAfterHalfCloseOrSessionCloseIsRejectedLocallyWithoutRequest() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        pendingDownlink(client, openerBuilder);
        JSONRPCTransport transport = transport(client);
        TransportLiveSession session =
                transport.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                        SpiCallOptions.defaults(),
                        null);

        session.halfCloseInput().toCompletableFuture().get(5, TimeUnit.SECONDS);
        TransportInput afterHalfClose =
                session.submitInput(
                        input(TASK_ID, "ctx", "message"), SpiCallOptions.defaults(), null);
        TransportInputResult halfClosedResult =
                afterHalfClose.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportInputResult.Kind.NOT_SENT, halfClosedResult.kind());
        assertEquals(
                TransportInput.DispatchDecision.SESSION_CLOSED,
                afterHalfClose.currentDispatchDecision());

        session.close();
        TransportInput afterClose =
                session.submitInput(
                        input(TASK_ID, "ctx", "second"), SpiCallOptions.defaults(), null);
        TransportInputResult closedResult =
                afterClose.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportInputResult.Kind.NOT_SENT, closedResult.kind());
        assertEquals(
                TransportInput.DispatchDecision.SESSION_CLOSED,
                afterClose.currentDispatchDecision());

        // Only the opener request was ever built: neither rejection reached the wire.
        verify(client, times(1)).createPost();
        transport.close();
    }

    @Test
    void downlinkDeliversOnlyFramesMatchingTheOpenerIdAndFailsOnMismatch() throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        AtomicReference<Consumer<ServerSentEvent>> onEvent = new AtomicReference<>();
        A2AHttpClient.AsyncSSECall downlink = mock(A2AHttpClient.AsyncSSECall.class);
        when(client.createPost()).thenReturn(openerBuilder);
        when(openerBuilder.postAsyncSSECallStatusAware(any(), any(), any()))
                .thenAnswer(
                        call -> {
                            onEvent.set(call.getArgument(0));
                            return downlink;
                        });
        when(downlink.completion()).thenReturn(new CompletableFuture<>());
        JSONRPCTransport transport = transport(client);
        TransportLiveSession session =
                transport.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                        SpiCallOptions.defaults(),
                        null);
        ArgumentCaptor<String> openerBody = ArgumentCaptor.forClass(String.class);
        verify(openerBuilder).body(openerBody.capture());
        String openerId =
                JsonParser.parseString(openerBody.getValue()).getAsJsonObject().get("id").getAsString();

        List<TransportFrame> frames = new java.util.concurrent.CopyOnWriteArrayList<>();
        CountDownLatch terminal = new CountDownLatch(1);
        session.observation()
                .frames()
                .subscribe(
                        new java.util.concurrent.Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(
                                    java.util.concurrent.Flow.Subscription subscription) {
                                subscription.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(TransportFrame frame) {
                                frames.add(frame);
                            }

                            @Override
                            public void onError(Throwable failure) {
                                terminal.countDown();
                            }

                            @Override
                            public void onComplete() {
                                terminal.countDown();
                            }
                        });

        onEvent.get().accept(new ServerSentEvent(downlinkEnvelope(openerId)));
        assertEquals(1, frames.size());
        assertEquals(TASK_ID, assertInstanceOf(Task.class, frames.get(0).event()).id());

        onEvent.get().accept(new ServerSentEvent(downlinkEnvelope("intruder")));
        assertTrue(terminal.await(5, TimeUnit.SECONDS));
        assertTrue(
                session.observation().completion().toCompletableFuture().get(5, TimeUnit.SECONDS).cause()
                        != null,
                "a mismatched downlink frame must fail the observation");
        // The failed observation tears down its own downlink leg.
        verify(downlink).cancel();
        session.close();
        transport.close();
    }

    @Test
    void sameTaskSecondSessionObserverIsUnaffectedByAShortInputOnTheFirstSession()
            throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder firstOpenerBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder secondOpenerBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder inputBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        AtomicReference<Consumer<ServerSentEvent>> firstOnEvent = new AtomicReference<>();
        AtomicReference<Consumer<ServerSentEvent>> secondOnEvent = new AtomicReference<>();
        A2AHttpClient.AsyncSSECall firstDownlink = mock(A2AHttpClient.AsyncSSECall.class);
        A2AHttpClient.AsyncSSECall secondDownlink = mock(A2AHttpClient.AsyncSSECall.class);
        when(client.createPost()).thenReturn(firstOpenerBuilder, secondOpenerBuilder, inputBuilder);
        when(firstOpenerBuilder.postAsyncSSECallStatusAware(any(), any(), any()))
                .thenAnswer(
                        call -> {
                            firstOnEvent.set(call.getArgument(0));
                            return firstDownlink;
                        });
        when(secondOpenerBuilder.postAsyncSSECallStatusAware(any(), any(), any()))
                .thenAnswer(
                        call -> {
                            secondOnEvent.set(call.getArgument(0));
                            return secondDownlink;
                        });
        when(firstDownlink.completion()).thenReturn(new CompletableFuture<>());
        when(secondDownlink.completion()).thenReturn(new CompletableFuture<>());
        A2AHttpClient.AsyncPostCall inputCall = mock(A2AHttpClient.AsyncPostCall.class);
        when(inputBuilder.postAsyncResponse()).thenReturn(inputCall);
        CompletableFuture<A2AHttpResponse> inputResponse = new CompletableFuture<>();
        when(inputCall.response()).thenReturn(inputResponse);
        JSONRPCTransport transport = transport(client);
        TransportLiveSession writer =
                transport.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                        SpiCallOptions.defaults(),
                        null);
        TransportLiveSession observer =
                transport.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, 4L, null)),
                        SpiCallOptions.defaults(),
                        null);
        ArgumentCaptor<String> writerBody = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> observerBody = ArgumentCaptor.forClass(String.class);
        verify(firstOpenerBuilder).body(writerBody.capture());
        verify(secondOpenerBuilder).body(observerBody.capture());
        String writerId =
                JsonParser.parseString(writerBody.getValue()).getAsJsonObject().get("id").getAsString();
        String observerId =
                JsonParser.parseString(observerBody.getValue())
                        .getAsJsonObject()
                        .get("id")
                        .getAsString();
        assertTrue(!writerId.equals(observerId));

        TransportInput input =
                writer.submitInput(
                        input(TASK_ID, "ctx", "message"), SpiCallOptions.defaults(), null);
        ArgumentCaptor<String> inputRequestBody = ArgumentCaptor.forClass(String.class);
        verify(inputBuilder).body(inputRequestBody.capture());
        String shortId =
                JsonParser.parseString(inputRequestBody.getValue())
                        .getAsJsonObject()
                        .get("id")
                        .getAsString();
        assertTrue(!writerId.equals(shortId) && !observerId.equals(shortId));
        whenSuccess(
                inputResponse,
                """
                {"jsonrpc":"2.0","id":"%s","result":{"task":{"id":"%s"}}}
                """
                        .formatted(shortId, TASK_ID));
        assertEquals(
                TransportInputResult.Kind.INDETERMINATE,
                input.result().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());

        secondOnEvent.get().accept(new ServerSentEvent(downlinkEnvelope(observerId)));
        TransportFrame observerFrame =
                awaitFirstFrame(observer);
        assertEquals(TASK_ID, assertInstanceOf(Task.class, observerFrame.event()).id());
        assertFalse(observer.observation().completion().toCompletableFuture().isDone());
        verify(secondDownlink, never()).cancel();

        writer.close();
        assertFalse(observer.observation().completion().toCompletableFuture().isDone());
        verify(secondDownlink, never()).cancel();
        observer.close();
        transport.close();
    }

    private static String downlinkEnvelope(String requestId)
            throws org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException {
        Task task =
                Task.builder()
                        .id(TASK_ID)
                        .contextId("context-live")
                        .status(new org.a2aproject.sdk.spec.TaskStatus(TaskState.TASK_STATE_WORKING))
                        .build();
        JsonObject result = new JsonObject();
        result.add("task", JsonParser.parseString(org.a2aproject.sdk.jsonrpc.common.json.JsonUtil.toJson(task)));
        JsonObject envelope = new JsonObject();
        envelope.addProperty("jsonrpc", "2.0");
        envelope.addProperty("id", requestId);
        envelope.add("result", result);
        return envelope.toString();
    }

    private static TransportFrame awaitFirstFrame(TransportLiveSession session) throws Exception {
        CountDownLatch first = new CountDownLatch(1);
        List<TransportFrame> frames = new java.util.concurrent.CopyOnWriteArrayList<>();
        CountDownLatch terminal = new CountDownLatch(1);
        session.observation()
                .frames()
                .subscribe(
                        new java.util.concurrent.Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(
                                    java.util.concurrent.Flow.Subscription subscription) {
                                subscription.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(TransportFrame frame) {
                                frames.add(frame);
                                first.countDown();
                            }

                            @Override
                            public void onError(Throwable failure) {
                                terminal.countDown();
                            }

                            @Override
                            public void onComplete() {
                                terminal.countDown();
                            }
                        });
        assertTrue(first.await(5, TimeUnit.SECONDS));
        return frames.get(0);
    }

    private void assertShortCallHttpFailure(
            java.util.function.Function<String, String> bodyForRequest,
            Class<? extends Throwable> expectedCause)
            throws Exception {
        A2AHttpClient client = mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder openerBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        A2AHttpClient.PostBuilder inputBuilder =
                mock(A2AHttpClient.PostBuilder.class, RETURNS_SELF);
        pendingDownlink(client, openerBuilder);
        A2AHttpClient.AsyncPostCall inputCall = mock(A2AHttpClient.AsyncPostCall.class);
        CompletableFuture<A2AHttpResponse> inputResponse = new CompletableFuture<>();
        when(client.createPost()).thenReturn(openerBuilder, inputBuilder);
        when(inputBuilder.postAsyncResponse()).thenReturn(inputCall);
        when(inputCall.response()).thenReturn(inputResponse);
        JSONRPCTransport transport = transport(client);
        TransportLiveSession session =
                transport.openLive(
                        LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null)),
                        SpiCallOptions.defaults(),
                        null);
        TransportInput input =
                session.submitInput(
                        input(TASK_ID, "ctx", "message"), SpiCallOptions.defaults(), null);
        ArgumentCaptor<String> requestBody = ArgumentCaptor.forClass(String.class);
        verify(inputBuilder).body(requestBody.capture());
        String requestId =
                JsonParser.parseString(requestBody.getValue())
                        .getAsJsonObject()
                        .get("id")
                        .getAsString();

        A2AHttpResponse response = mock(A2AHttpResponse.class);
        when(response.success()).thenReturn(false);
        when(response.status()).thenReturn(403);
        when(response.body()).thenReturn(bodyForRequest.apply(requestId));
        when(response.headers()).thenReturn(A2AHttpHeaders.EMPTY);
        inputResponse.complete(response);

        TransportInputResult result = input.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(TransportInputResult.Kind.INDETERMINATE, result.kind());
        assertInstanceOf(expectedCause, result.cause());
        session.close();
        transport.close();
    }

    private static JSONRPCTransport transport(A2AHttpClient client) {
        return new JSONRPCTransport(client, CARD, INTERFACE, null);
    }

    private static A2AHttpClient.AsyncSSECall pendingDownlink(
            A2AHttpClient client, A2AHttpClient.PostBuilder builder) throws Exception {
        A2AHttpClient.AsyncSSECall downlink = mock(A2AHttpClient.AsyncSSECall.class);
        when(client.createPost()).thenReturn(builder);
        when(builder.postAsyncSSECallStatusAware(any(), any(), any())).thenReturn(downlink);
        when(downlink.completion()).thenReturn(new CompletableFuture<>());
        return downlink;
    }

    private static SendInputParams input(String task, String context, String messageId) {
        Message message =
                Message.builder()
                        .role(Message.Role.ROLE_USER)
                        .parts(List.of(new TextPart("hello")))
                        .taskId(task)
                        .contextId(context)
                        .messageId(messageId)
                        .build();
        return SendInputParams.builder().message(message).tenant("tenant-a").build();
    }

    private static void whenSuccess(CompletableFuture<A2AHttpResponse> response, String body) {
        A2AHttpResponse result = mock(A2AHttpResponse.class);
        when(result.success()).thenReturn(true);
        when(result.body()).thenReturn(body);
        response.complete(result);
    }
}
