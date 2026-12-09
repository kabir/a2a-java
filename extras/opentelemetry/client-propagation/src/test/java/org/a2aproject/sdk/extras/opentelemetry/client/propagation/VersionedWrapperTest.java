package org.a2aproject.sdk.extras.opentelemetry.client.propagation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.InputHandle;
import org.a2aproject.sdk.client.InputOutcome;
import org.a2aproject.sdk.client.LiveSession;
import org.a2aproject.sdk.client.LiveSessionOptions;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.ClientTransport;
import org.a2aproject.sdk.client.transport.spi.ClientTransportConfig;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TaskDecodeEvidence;
import org.a2aproject.sdk.client.transport.spi.TransportCall;
import org.a2aproject.sdk.client.transport.spi.TransportInput;
import org.a2aproject.sdk.client.transport.spi.TransportInputResult;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.TransportResult;
import org.a2aproject.sdk.client.transport.spi.VersionedClientTransport;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.extras.opentelemetry.client.OpenTelemetryClientTransportWrapper;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

class VersionedWrapperTest {

    private static final String TASK_ID = "builder-task";
    private static final String CONTEXT_ID = "builder-context";
    private static final String MESSAGE_ID = "builder-message";
    private static final String ACK_THEN_THROW_MESSAGE_ID = "ack-then-throw";
    private static final String TRACE_ID_A = "11111111111111111111111111111111";
    private static final String SPAN_ID_A = "aaaaaaaaaaaaaaaa";

    @Test
    void builderSelectedWrapperChainPropagatesChildAndTracesPublicOutcomes() throws Exception {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        Client client = null;
        try {
            OpenTelemetry telemetry = OpenTelemetrySdk.builder().setTracerProvider(tracerProvider)
                    .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance())).build();
            BuilderSelectedClientTransportProvider.TestTransport rawTransport = mock(
                    BuilderSelectedClientTransportProvider.TestTransport.class);
            when(rawTransport.protocolVersion()).thenReturn("1.1");
            when(rawTransport.capabilities()).thenReturn(Set.of(ClientFeature.ORDINARY, ClientFeature.LIVE));
            BuilderSelectedClientTransportProvider.nextTransport = rawTransport;

            LiveOpenParams openParams = LiveOpenParams.subscribe(new ObserveTaskParams(TASK_ID, null, null));
            BuilderSelectedLivePeer peer = new BuilderSelectedLivePeer();
            when(rawTransport.openLive(eq(openParams), any(), any())).thenReturn(peer);
            ClientTransportConfig<BuilderSelectedClientTransportProvider.TestTransport> transportConfig =
                    new ClientTransportConfig<>() { };
            transportConfig.setParameters(Map.of(
                    OpenTelemetryClientTransportWrapper.OTEL_TRACER_KEY, telemetry.getTracer("builder-test"),
                    OpenTelemetryClientPropagatorTransportWrapper.OTEL_OPEN_TELEMETRY_KEY, telemetry));
            AgentCard card = AgentCard.builder().name("builder-chain").description("test")
                    .version("1").capabilities(AgentCapabilities.builder().streaming(true).build())
                    .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                    .supportedInterfaces(List.of(new AgentInterface("P5TEST", "http://localhost", null, "1.1")))
                    .build();
            client = Client.builder(card)
                    .withTransport(BuilderSelectedClientTransportProvider.TestTransport.class, transportConfig)
                    .clientConfig(new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true).build())
                    .build();

            LiveSession session = client.openLive(openParams, null, LiveSessionOptions.builder()
                    .inputTimeout(java.time.Duration.ofMillis(250)).build());
            SpanContext admissionSpan = SpanContext.create(TRACE_ID_A, SPAN_ID_A,
                    TraceFlags.getSampled(), TraceState.getDefault());
            ContextKey<String> admissionValue = ContextKey.named("builder.admission.value");
            Context admission = Baggage.builder().put("tenant", "A").build()
                    .storeInContext(Context.root().with(Span.wrap(admissionSpan)).with(admissionValue, "A"));
            SpanContext dispatchSpan = SpanContext.create("22222222222222222222222222222222", "bbbbbbbbbbbbbbbb",
                    TraceFlags.getSampled(), TraceState.getDefault());
            Context dispatch = Baggage.builder().put("tenant", "B").build()
                    .storeInContext(Context.root().with(Span.wrap(dispatchSpan)).with(admissionValue, "B"));

            SendInputParams send = SendInputParams.builder().message(Message.builder()
                    .role(Message.Role.ROLE_USER).messageId(MESSAGE_ID).taskId(TASK_ID).contextId(CONTEXT_ID)
                    .parts(new TextPart("queued")).build()).build();
            InputHandle handle;
            try (Scope ignored = admission.makeCurrent()) {
                handle = session.sendInput(send, null);
                assertEquals("A", Baggage.current().getEntryValue("tenant"));
            }
            try (Scope ignored = dispatch.makeCurrent()) {
                peer.observation.markReady();
                assertTrue(peer.observation.publish(bindingFrame()));
                assertTrue(peer.submitted.await(1, TimeUnit.SECONDS), "binding callback submits queued input");
                assertEquals("B", Baggage.current().getEntryValue("tenant"));
                assertEquals("B", Context.current().get(admissionValue));
            }

            ClientCallContext submittedContext = Objects.requireNonNull(peer.submittedContext);
            Context invocationContext = Objects.requireNonNull(peer.invocationContext);
            TransportInput submittedInput = Objects.requireNonNull(peer.submittedInput);
            String[] traceParent = Objects.requireNonNull(submittedContext.getHeaders().get("traceparent")).split("-");
            assertEquals(TRACE_ID_A, traceParent[1]);
            assertNotEquals(SPAN_ID_A, traceParent[2], "the peer must receive the LiveSendInput child span");
            assertEquals("A", Baggage.fromContext(invocationContext).getEntryValue("tenant"));
            assertEquals("A", invocationContext.get(admissionValue));
            assertEquals(TransportInput.DispatchDecision.PERMITTED, submittedInput.currentDispatchDecision());
            assertTrue(exporter.getFinishedSpanItems().stream()
                    .noneMatch(span -> span.getName().equals("LiveSendInput")),
                    "an SPI COMMITTED result without matching downlink evidence is not public success");

            InputOutcome publicInputOutcome = handle.result().toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.INDETERMINATE, publicInputOutcome.kind());
            awaitNamedSpans(exporter, "LiveSendInput", 1);
            var sendSpan = exporter.getFinishedSpanItems().stream()
                    .filter(span -> span.getName().equals("LiveSendInput")).findFirst().orElseThrow();
            assertEquals(io.opentelemetry.api.trace.StatusCode.ERROR, sendSpan.getStatus().getStatusCode());
            assertEquals(TRACE_ID_A, sendSpan.getParentSpanContext().getTraceId());
            assertEquals(SPAN_ID_A, sendSpan.getParentSpanContext().getSpanId());
            assertEquals(traceParent[2], sendSpan.getSpanContext().getSpanId());

            int sendSpansBeforeAckThenThrow = (int) exporter.getFinishedSpanItems().stream()
                    .filter(span -> span.getName().equals("LiveSendInput")).count();
            SendInputParams ackThenThrow = SendInputParams.builder().message(Message.builder()
                    .role(Message.Role.ROLE_USER).messageId(ACK_THEN_THROW_MESSAGE_ID).taskId(TASK_ID)
                    .contextId(CONTEXT_ID).parts(new TextPart("acknowledged before throw")).build()).build();
            InputHandle ackThenThrowHandle;
            try (Scope ignored = admission.makeCurrent()) {
                ackThenThrowHandle = session.sendInput(ackThenThrow, null);
            }
            assertTrue(peer.acknowledgementBeforeThrow.await(1, TimeUnit.SECONDS),
                    "the peer records an exact acknowledgement after acquiring the write permit");
            InputOutcome ackThenThrowOutcome = ackThenThrowHandle.result().toCompletableFuture()
                    .get(3, TimeUnit.SECONDS);
            assertEquals(InputOutcome.Kind.COMMITTED, ackThenThrowOutcome.kind());
            awaitNamedSpans(exporter, "LiveSendInput", sendSpansBeforeAckThenThrow + 1);
            var sendSpansAfterAckThenThrow = exporter.getFinishedSpanItems().stream()
                    .filter(span -> span.getName().equals("LiveSendInput")).toList();
            assertEquals(sendSpansBeforeAckThenThrow + 1, sendSpansAfterAckThenThrow.size());
            assertEquals(io.opentelemetry.api.trace.StatusCode.OK,
                    sendSpansAfterAckThenThrow.get(sendSpansBeforeAckThenThrow).getStatus().getStatusCode());

            CompletionStage<Void> publicHalfClose;
            try (Scope ignored = admission.makeCurrent()) {
                publicHalfClose = session.halfCloseInput();
            }
            assertTrue(peer.halfCloseCalled.await(1, TimeUnit.SECONDS));
            session.close();
            assertThrows(ExecutionException.class,
                    () -> publicHalfClose.toCompletableFuture().get(1, TimeUnit.SECONDS));
            peer.halfClose.complete(null);
            awaitNamedSpans(exporter, "LiveHalfClose", 1);
            var halfCloseSpan = exporter.getFinishedSpanItems().stream()
                    .filter(span -> span.getName().equals("LiveHalfClose")).findFirst().orElseThrow();
            assertEquals(io.opentelemetry.api.trace.StatusCode.ERROR, halfCloseSpan.getStatus().getStatusCode());
        } finally {
            if (client != null) {
                client.close();
            }
            BuilderSelectedClientTransportProvider.nextTransport = null;
            tracerProvider.close();
        }
    }

    private static TransportFrame bindingFrame() {
        TaskStatusUpdateEvent event = new TaskStatusUpdateEvent(TASK_ID,
                new TaskStatus(TaskState.TASK_STATE_WORKING), CONTEXT_ID, null, 1);
        return new TransportFrame(event, false, List.of(), null, 1);
    }

    private static void awaitNamedSpans(InMemorySpanExporter exporter, String name, int expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (exporter.getFinishedSpanItems().stream().filter(span -> span.getName().equals(name)).count() < expected
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, exporter.getFinishedSpanItems().stream()
                .filter(span -> span.getName().equals(name)).count());
    }

    private static final class BuilderSelectedLivePeer implements TransportLiveSession {
        private final TransportObservation observation = TransportObservation.create(SpiCallOptions.defaults(),
                () -> { });
        private final CompletableFuture<Void> halfClose = new CompletableFuture<>();
        private final CountDownLatch submitted = new CountDownLatch(1);
        private final CountDownLatch acknowledgementBeforeThrow = new CountDownLatch(1);
        private final CountDownLatch halfCloseCalled = new CountDownLatch(1);
        private volatile @org.jspecify.annotations.Nullable ClientCallContext submittedContext;
        private volatile @org.jspecify.annotations.Nullable Context invocationContext;
        private volatile @org.jspecify.annotations.Nullable TransportInput submittedInput;

        @Override
        public TransportObservation observation() {
            return observation;
        }

        @Override
        public @org.jspecify.annotations.Nullable TransportInput openingInput() {
            return null;
        }

        @Override
        public TransportInput submitInput(SendInputParams params, SpiCallOptions options,
                @org.jspecify.annotations.Nullable ClientCallContext context) {
            throw new UnsupportedOperationException("Builder test uses prepared live input");
        }

        @Override
        public void submitPreparedInput(SendInputParams params, SpiCallOptions options,
                @org.jspecify.annotations.Nullable ClientCallContext context,
                java.time.Duration remainingAdmissionDeadline, TransportInput input) {
            submittedContext = context;
            invocationContext = Context.current();
            submittedInput = input;
            if (!input.markDispatched()) {
                throw new IllegalStateException("Client denied the test input dispatch permit");
            }
            if (params.message() != null && ACK_THEN_THROW_MESSAGE_ID.equals(params.message().messageId())) {
                if (!input.complete(TransportInputResult.committed(TASK_ID, ACK_THEN_THROW_MESSAGE_ID,
                        TransportInputResult.Evidence.EXACT_REQUEST_ACKNOWLEDGEMENT))) {
                    throw new IllegalStateException("Unable to record the exact request acknowledgement");
                }
                acknowledgementBeforeThrow.countDown();
                throw new IllegalStateException("scripted local channel failure after acknowledgement");
            }
            if (!input.complete(TransportInputResult.committed(TASK_ID, MESSAGE_ID,
                    TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE))) {
                throw new IllegalStateException("Unable to publish the scripted SPI result");
            }
            submitted.countDown();
        }

        @Override
        public CompletionStage<Void> halfCloseInput() {
            halfCloseCalled.countDown();
            return halfClose;
        }

        @Override
        public void close() {
        }
    }

    @Test
    void configuredWrapperRetainsImmutableDelegateVersionAndFeatures() {
        VersionedClientTransport delegate = mock(VersionedClientTransport.class);
        Set<ClientFeature> features = EnumSet.of(ClientFeature.ORDINARY);
        when(delegate.protocolVersion()).thenReturn("1.1");
        when(delegate.capabilities()).thenReturn(features);
        ClientTransportConfig<ClientTransport> config = new ClientTransportConfig<>() { };
        config.setParameters(Map.of(OpenTelemetryClientPropagatorTransportWrapper.OTEL_OPEN_TELEMETRY_KEY, OpenTelemetry.noop()));

        ClientTransport wrapped = new OpenTelemetryClientPropagatorTransportWrapper().wrap(delegate, config);
        VersionedClientTransport profile = assertInstanceOf(VersionedClientTransport.class, wrapped);
        when(delegate.protocolVersion()).thenReturn("1.0");
        features.clear();

        assertEquals("1.1", profile.protocolVersion());
        assertEquals(Set.of(ClientFeature.ORDINARY), profile.capabilities());
        assertThrows(UnsupportedOperationException.class, () -> profile.capabilities().clear());
    }

    @Test
    void liveOpenAndInputForwardThroughPropagatorWithContext() {
        VersionedClientTransport delegate = mock(VersionedClientTransport.class);
        when(delegate.protocolVersion()).thenReturn("1.1");
        when(delegate.capabilities()).thenReturn(Set.of(ClientFeature.ORDINARY, ClientFeature.LIVE));
        LiveOpenParams params = LiveOpenParams.subscribe(new ObserveTaskParams("task", null, null));
        SpiCallOptions options = SpiCallOptions.defaults();
        TransportObservation observation = TransportObservation.create(options, () -> { });
        TransportLiveSession live = mock(TransportLiveSession.class);
        when(live.observation()).thenReturn(observation);
        when(live.halfCloseInput()).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(null));
        AtomicReference<ClientCallContext> openContext = new AtomicReference<>();
        when(delegate.openLive(eq(params), eq(options), any())).thenAnswer(invocation -> {
            openContext.set(invocation.getArgument(2));
            return live;
        });
        SendInputParams inputParams = SendInputParams.builder().message(Message.builder()
                .role(Message.Role.ROLE_USER).parts(new TextPart("later")).build())
                .configuration(MessageSendConfiguration.builder().build()).build();
        TransportInput input = TransportInput.create("input", () -> { });
        AtomicReference<ClientCallContext> inputContext = new AtomicReference<>();
        AtomicReference<TransportInput.DispatchPermit> observedPermit = new AtomicReference<>();
        java.time.Duration deadline = java.time.Duration.ofSeconds(3);
        when(live.submitInput(eq(inputParams), eq(options), any())).thenAnswer(invocation -> {
            inputContext.set(invocation.getArgument(2));
            return input;
        });
        when(live.submitInput(eq(inputParams), eq(options), any(), eq(deadline), any())).thenAnswer(invocation -> {
            inputContext.set(invocation.getArgument(2));
            observedPermit.set(invocation.getArgument(4));
            return input;
        });
        OpenTelemetry telemetry = OpenTelemetry.propagating(
                ContextPropagators.create(W3CTraceContextPropagator.getInstance()));
        VersionedClientTransport wrapper = new OpenTelemetryClientPropagatorTransport(delegate, telemetry);
        ClientCallContext caller = new ClientCallContext(Map.of("scope", "tenant"), Map.of("A2A-Version", "1.1"));
        SpanContext span = SpanContext.create("0123456789abcdef0123456789abcdef", "0123456789abcdef",
                TraceFlags.getSampled(), TraceState.getDefault());
        try (Scope ignored = Span.wrap(span).makeCurrent()) {
            TransportLiveSession wrapped = wrapper.openLive(params, options, caller);
            assertSame(observation, wrapped.observation());
            assertSame(input, wrapped.submitInput(inputParams, options, caller));
            TransportInput.DispatchPermit permit = () -> TransportInput.DispatchDecision.PERMITTED;
            assertSame(input, wrapped.submitInput(inputParams, options, caller, deadline, permit));
            wrapped.submitPreparedInput(inputParams, options, caller, deadline, input);
            assertSame(permit, observedPermit.get());
            wrapped.halfCloseInput();
            wrapped.close();
        }
        String expectedTraceparent = "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01";
        assertEquals(expectedTraceparent, openContext.get().getHeaders().get("traceparent"));
        assertEquals(expectedTraceparent, inputContext.get().getHeaders().get("traceparent"));
        var preparedContext = org.mockito.ArgumentCaptor.forClass(ClientCallContext.class);
        verify(live).submitPreparedInput(eq(inputParams), eq(options), preparedContext.capture(), eq(deadline),
                org.mockito.ArgumentMatchers.same(input));
        assertEquals(expectedTraceparent, preparedContext.getValue().getHeaders().get("traceparent"));
        assertEquals(Map.of("scope", "tenant"), openContext.get().getState());
        assertEquals(Map.of("A2A-Version", "1.1"), caller.getHeaders());
        verify(delegate).openLive(eq(params), eq(options), any());
        verify(live).submitInput(eq(inputParams), eq(options), any());
        verify(live).submitInput(eq(inputParams), eq(options), any(), eq(deadline), any());
        verify(live).halfCloseInput();
        verify(live).close();
    }

    @Test
    void deferredPreparedInputPropagatesAdmissionContextAndRestoresDispatchContext() {
        VersionedClientTransport delegate = mock(VersionedClientTransport.class);
        when(delegate.protocolVersion()).thenReturn("1.1");
        when(delegate.capabilities()).thenReturn(Set.of(ClientFeature.ORDINARY, ClientFeature.LIVE));
        LiveOpenParams params = LiveOpenParams.subscribe(new ObserveTaskParams("task", null, null));
        SpiCallOptions options = SpiCallOptions.defaults();
        TransportLiveSession live = mock(TransportLiveSession.class);
        when(live.observation()).thenReturn(TransportObservation.create(options, () -> { }));
        when(delegate.openLive(eq(params), eq(options), any())).thenReturn(live);
        AtomicReference<ClientCallContext> submittedContext = new AtomicReference<>();
        AtomicReference<SpanContext> invocationContext = new AtomicReference<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            submittedContext.set(invocation.getArgument(2));
            invocationContext.set(Span.current().getSpanContext());
            return null;
        }).when(live).submitPreparedInput(any(), eq(options), any(), any(), any());
        OpenTelemetry telemetry = OpenTelemetry.propagating(
                ContextPropagators.create(W3CTraceContextPropagator.getInstance()));
        VersionedClientTransport wrapper = new OpenTelemetryClientPropagatorTransport(delegate, telemetry);
        TransportLiveSession wrapped = wrapper.openLive(params, options, null);

        SpanContext admission = SpanContext.create("0123456789abcdef0123456789abcdef", "0123456789abcdef",
                TraceFlags.getSampled(), TraceState.getDefault());
        SpanContext dispatch = SpanContext.create("fedcba9876543210fedcba9876543210", "fedcba9876543210",
                TraceFlags.getSampled(), TraceState.getDefault());
        ClientCallContext captured;
        try (Scope ignored = Span.wrap(admission).makeCurrent()) {
            captured = wrapped.captureCallContext(null);
        }
        SendInputParams input = SendInputParams.builder().message(Message.builder().role(Message.Role.ROLE_USER)
                .parts(new TextPart("queued")).build()).build();
        TransportInput prepared = TransportInput.prepare("queued", recorder -> { });
        java.time.Duration deadline = java.time.Duration.ofSeconds(5);
        try (Scope ignored = Span.wrap(dispatch).makeCurrent()) {
            wrapped.submitPreparedInput(input, options, captured, deadline, prepared);
            assertEquals(dispatch.getSpanId(), Span.current().getSpanContext().getSpanId());
        }

        assertEquals(admission.getTraceId(), invocationContext.get().getTraceId());
        assertEquals(admission.getTraceId(), submittedContext.get().getHeaders().get("traceparent").substring(3, 35));
        org.mockito.Mockito.verify(live).submitPreparedInput(eq(input), eq(options), any(), eq(deadline), same(prepared));
    }

    @Test
    void plainLegacyDelegateRetainsOrdinaryOneZeroProfile() {
        ClientTransportConfig<ClientTransport> config = new ClientTransportConfig<>() { };
        config.setParameters(Map.of(OpenTelemetryClientPropagatorTransportWrapper.OTEL_OPEN_TELEMETRY_KEY, OpenTelemetry.noop()));
        ClientTransport wrapped = new OpenTelemetryClientPropagatorTransportWrapper().wrap(mock(ClientTransport.class), config);
        VersionedClientTransport profile = assertInstanceOf(VersionedClientTransport.class, wrapped);
        assertEquals("1.0", profile.protocolVersion());
        assertEquals(Set.of(ClientFeature.ORDINARY), profile.capabilities());
    }

    @Test
    void versionedOrdinaryCallStillInjectsTraceContextAndPreservesCallerContext() {
        VersionedClientTransport delegate = mock(VersionedClientTransport.class);
        when(delegate.protocolVersion()).thenReturn("1.1");
        when(delegate.capabilities()).thenReturn(Set.of(ClientFeature.ORDINARY));
        TaskQueryParams request = new TaskQueryParams("task");
        Task expected = new Task("task", "context", new TaskStatus(TaskState.TASK_STATE_WORKING), null, null, null);
        AtomicReference<ClientCallContext> received = new AtomicReference<>();
        when(delegate.getTask(org.mockito.ArgumentMatchers.eq(request), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> {
                    received.set(invocation.getArgument(1));
                    return expected;
                });
        OpenTelemetry telemetry = OpenTelemetry.propagating(ContextPropagators.create(W3CTraceContextPropagator.getInstance()));
        OpenTelemetryClientPropagatorTransport transport = new OpenTelemetryClientPropagatorTransport(delegate, telemetry);
        ClientCallContext caller = new ClientCallContext(Map.of("scope", "tenant"), Map.of("A2A-Version", "1.1"));
        SpanContext span = SpanContext.create("0123456789abcdef0123456789abcdef", "0123456789abcdef",
                TraceFlags.getSampled(), TraceState.getDefault());
        try (Scope ignored = Span.wrap(span).makeCurrent()) {
            assertSame(expected, transport.getTask(request, caller));
        }
        assertEquals("00-0123456789abcdef0123456789abcdef-0123456789abcdef-01", received.get().getHeaders().get("traceparent"));
        assertEquals("1.1", received.get().getHeaders().get("A2A-Version"));
        assertEquals(Map.of("scope", "tenant"), received.get().getState());
        assertEquals(Map.of("A2A-Version", "1.1"), caller.getHeaders());
    }

    @Test
    void observeAndSendInputPassSkippedEvidenceThroughTheWrapperUnchanged() {
        VersionedClientTransport delegate = mock(VersionedClientTransport.class);
        when(delegate.protocolVersion()).thenReturn("1.1");
        when(delegate.capabilities()).thenReturn(Set.of(ClientFeature.ORDINARY));
        TaskStatusUpdateEvent update = new TaskStatusUpdateEvent("task",
                new TaskStatus(TaskState.TASK_STATE_WORKING), "ctx", null, 3);
        TransportFrame skipped = new TransportFrame(update, true, List.of(7L), null, 1);
        TransportObservation observation = TransportObservation.create(SpiCallOptions.defaults(), () -> { });
        observation.markReady();
        observation.publish(skipped);
        ObserveTaskParams observe = new ObserveTaskParams("task", null, null);
        when(delegate.observe(eq(observe), any(), any())).thenReturn(observation);
        Task task = new Task("task", "ctx", new TaskStatus(TaskState.TASK_STATE_WORKING), null, null, null);
        TransportResult<EventKind> envelope = new TransportResult<>(task,
                List.of(new TaskDecodeEvidence("task", List.of(7L), true)));
        TransportCall<TransportResult<EventKind>> call = TransportCall.create(() -> { });
        call.complete(envelope);
        SendInputParams input = SendInputParams.builder().message(Message.builder().role(Message.Role.ROLE_USER)
                .parts(new TextPart("go")).build()).build();
        when(delegate.sendInput(eq(input), any(), any())).thenReturn(call);
        VersionedClientTransport wrapped = new OpenTelemetryClientPropagatorTransport(delegate, OpenTelemetry.noop());

        TransportObservation observed = wrapped.observe(observe, SpiCallOptions.defaults(), null);
        List<TransportFrame> frames = new ArrayList<>();
        observed.frames().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(1);
            }

            @Override
            public void onNext(TransportFrame frame) {
                frames.add(frame);
            }

            @Override
            public void onError(Throwable throwable) {
            }

            @Override
            public void onComplete() {
            }
        });
        TransportResult<EventKind> result = wrapped.sendInput(input, SpiCallOptions.defaults(), null)
                .result().toCompletableFuture().join();

        assertEquals(1, frames.size());
        assertSame(skipped, frames.get(0));
        assertEquals(List.of(7L), frames.get(0).skippedTimelineGenerations());
        assertSame(envelope, result);
        assertEquals(List.of(7L), result.taskEvidence().get(0).skippedTimelineGenerations());
    }

    @Test
    void streamInputPassesSkippedEvidenceThroughTheWrapperUnchanged() {
        VersionedClientTransport delegate = mock(VersionedClientTransport.class);
        when(delegate.protocolVersion()).thenReturn("1.1");
        when(delegate.capabilities()).thenReturn(Set.of(ClientFeature.ORDINARY));
        TaskStatusUpdateEvent update = new TaskStatusUpdateEvent("task",
                new TaskStatus(TaskState.TASK_STATE_WORKING), "ctx", null, 3);
        TransportFrame skipped = new TransportFrame(update, true, List.of(9L), null, 1);
        TransportObservation observation = TransportObservation.create(SpiCallOptions.defaults(), () -> { });
        observation.markReady();
        observation.publish(skipped);
        SendInputParams input = SendInputParams.builder().message(Message.builder().role(Message.Role.ROLE_USER)
                .parts(new TextPart("go")).build()).build();
        when(delegate.streamInput(eq(input), any(), any())).thenReturn(observation);
        VersionedClientTransport wrapped = new OpenTelemetryClientPropagatorTransport(delegate, OpenTelemetry.noop());

        TransportObservation streamed = wrapped.streamInput(input, SpiCallOptions.defaults(), null);
        List<TransportFrame> frames = new ArrayList<>();
        streamed.frames().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(1);
            }

            @Override
            public void onNext(TransportFrame frame) {
                frames.add(frame);
            }

            @Override
            public void onError(Throwable throwable) {
            }

            @Override
            public void onComplete() {
            }
        });

        assertEquals(1, frames.size());
        assertSame(skipped, frames.get(0));
        assertEquals(List.of(9L), frames.get(0).skippedTimelineGenerations());
    }

    @Test
    void cursorObserveCurrentGenerationQueryAndDeliveryVersionPassThroughTheWrapperUnchanged() throws Exception {
        VersionedClientTransport delegate = mock(VersionedClientTransport.class);
        when(delegate.protocolVersion()).thenReturn("1.1");
        when(delegate.capabilities()).thenReturn(Set.of(ClientFeature.ORDINARY));
        ObserveTaskParams cursor = new ObserveTaskParams("task", 4L, "tenant");
        TransportObservation observation = TransportObservation.create(SpiCallOptions.defaults(), () -> { });
        observation.markReady();
        when(delegate.observe(same(cursor), any(), any())).thenReturn(observation);
        TaskQueryParams poll = TaskQueryParams.builder().id("task").currentGeneration(3L).timelineLength(2).build();
        Task task = new Task("task", "ctx", new TaskStatus(TaskState.TASK_STATE_WORKING), null, null, null);
        TransportCall<TransportResult<Task>> call = TransportCall.create(() -> { });
        TransportResult<Task> envelope = new TransportResult<>(task, List.of(new TaskDecodeEvidence("task", List.of(), false)));
        call.complete(envelope);
        when(delegate.getTaskAsync(same(poll), any(), any())).thenReturn(call);
        TaskPushNotificationConfig versioned = TaskPushNotificationConfig.builder().id("c").taskId("task")
                .url("https://example.test/hook").protocolVersion("1.1").build();
        when(delegate.createTaskPushNotificationConfiguration(same(versioned), any())).thenReturn(versioned);
        when(delegate.getTaskDecoded(same(poll), any(ClientCallContext.class))).thenReturn(envelope);
        VersionedClientTransport wrapped = new OpenTelemetryClientPropagatorTransport(delegate, OpenTelemetry.noop());

        TransportObservation observed = wrapped.observe(cursor, SpiCallOptions.defaults(), null);
        TransportResult<Task> polled = wrapped.getTaskAsync(poll, SpiCallOptions.defaults(), null)
                .result().toCompletableFuture().join();
        TransportResult<Task> decoded = wrapped.getTaskDecoded(poll, null);
        TaskPushNotificationConfig stored = wrapped.createTaskPushNotificationConfiguration(versioned, null);

        verify(delegate).observe(same(cursor), any(), any());
        verify(delegate).getTaskAsync(same(poll), any(), any());
        // the blocking long-poll path carries the same parameters, with a (non-null) propagated call context
        verify(delegate).getTaskDecoded(same(poll), any(ClientCallContext.class));
        assertSame(observation, observed);
        assertSame(envelope, polled);
        assertSame(envelope, decoded);
        assertSame(versioned, stored);
        assertEquals("1.1", stored.protocolVersion());
    }

    @Test
    void failingOrUnmigratedDelegateIsNeverBypassedForTheNewParameters() {
        VersionedClientTransport failing = mock(VersionedClientTransport.class);
        when(failing.protocolVersion()).thenReturn("1.1");
        when(failing.capabilities()).thenReturn(Set.of(ClientFeature.ORDINARY));
        ObserveTaskParams cursor = new ObserveTaskParams("task", 4L, null);
        TaskQueryParams poll = TaskQueryParams.builder().id("task").currentGeneration(3L).build();
        UnsupportedOperationException unsupported = new UnsupportedOperationException("Cursor observation is not supported");
        when(failing.observe(same(cursor), any(), any())).thenThrow(unsupported);
        when(failing.getTaskAsync(same(poll), any(), any())).thenThrow(unsupported);
        VersionedClientTransport wrappedFailing = new OpenTelemetryClientPropagatorTransport(failing, OpenTelemetry.noop());

        assertSame(unsupported, assertThrows(UnsupportedOperationException.class,
                () -> wrappedFailing.observe(cursor, SpiCallOptions.defaults(), null)));
        assertSame(unsupported, assertThrows(UnsupportedOperationException.class,
                () -> wrappedFailing.getTaskAsync(poll, SpiCallOptions.defaults(), null)));
        verify(failing, times(1)).observe(same(cursor), any(), any());
        verify(failing, times(1)).getTaskAsync(same(poll), any(), any());

        // a plain legacy delegate cannot carry the parameters: fail clearly instead of dropping them
        ClientTransport legacy = mock(ClientTransport.class);
        VersionedClientTransport wrappedLegacy = new OpenTelemetryClientPropagatorTransport(legacy, OpenTelemetry.noop());
        assertThrows(UnsupportedOperationException.class,
                () -> wrappedLegacy.observe(cursor, SpiCallOptions.defaults(), null));
        assertThrows(UnsupportedOperationException.class,
                () -> wrappedLegacy.getTaskAsync(poll, SpiCallOptions.defaults(), null));
        verifyNoInteractions(legacy);
    }

    @Test
    void unconfiguredWrapperRetainsOriginalTransport() {
        ClientTransport delegate = mock(ClientTransport.class);
        assertSame(delegate, new OpenTelemetryClientPropagatorTransportWrapper().wrap(delegate, new ClientTransportConfig<>() { }));
    }
}
