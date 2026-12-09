package org.a2aproject.sdk.extras.opentelemetry.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Flow;
import java.util.concurrent.CompletableFuture;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.ClientTransport;
import org.a2aproject.sdk.client.transport.spi.ClientTransportConfig;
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
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.Message;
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

    @Test
    void configuredWrapperRetainsImmutableDelegateVersionAndFeatures() {
        VersionedClientTransport delegate = mock(VersionedClientTransport.class);
        Set<ClientFeature> features = EnumSet.of(ClientFeature.ORDINARY);
        when(delegate.protocolVersion()).thenReturn("1.1");
        when(delegate.capabilities()).thenReturn(features);
        ClientTransportConfig<ClientTransport> config = new ClientTransportConfig<>() { };
        config.setParameters(Map.of(OpenTelemetryClientTransportWrapper.OTEL_TRACER_KEY, OpenTelemetry.noop().getTracer("test")));

        ClientTransport wrapped = new OpenTelemetryClientTransportWrapper().wrap(delegate, config);
        VersionedClientTransport profile = assertInstanceOf(VersionedClientTransport.class, wrapped);
        when(delegate.protocolVersion()).thenReturn("1.0");
        features.clear();

        assertEquals("1.1", profile.protocolVersion());
        assertEquals(Set.of(ClientFeature.ORDINARY), profile.capabilities());
        assertThrows(UnsupportedOperationException.class, () -> profile.capabilities().clear());
    }

    @Test
    void tracingWrapperForwardsLiveObservationInputAndHalfClose() {
        VersionedClientTransport delegate = mock(VersionedClientTransport.class);
        when(delegate.protocolVersion()).thenReturn("1.1");
        when(delegate.capabilities()).thenReturn(Set.of(ClientFeature.ORDINARY, ClientFeature.LIVE));
        LiveOpenParams params = LiveOpenParams.subscribe(new ObserveTaskParams("task", null, null));
        SpiCallOptions options = SpiCallOptions.defaults();
        TransportObservation observation = TransportObservation.create(options, () -> { });
        TransportLiveSession live = mock(TransportLiveSession.class);
        when(live.observation()).thenReturn(observation);
        when(live.halfCloseInput()).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(null));
        when(delegate.openLive(eq(params), eq(options), any())).thenReturn(live);
        TransportInput input = TransportInput.create("input", () -> { });
        SendInputParams send = SendInputParams.builder().message(Message.builder().role(Message.Role.ROLE_USER)
                .parts(new TextPart("go")).build()).build();
        when(live.submitInput(eq(send), eq(options), any())).thenReturn(input);
        java.time.Duration deadline = java.time.Duration.ofSeconds(3);
        TransportInput.DispatchPermit permit = () -> TransportInput.DispatchDecision.PERMITTED;
        when(live.submitInput(eq(send), eq(options), any(), eq(deadline), same(permit))).thenReturn(input);
        VersionedClientTransport wrapper = new OpenTelemetryClientTransport(delegate,
                OpenTelemetry.noop().getTracer("test"));

        TransportLiveSession traced = wrapper.openLive(params, options, null);
        assertSame(observation, traced.observation());
        assertSame(input, traced.submitInput(send, options, null));
        assertSame(input, traced.submitInput(send, options, null, deadline, permit));
        traced.submitPreparedInput(send, options, null, deadline, input);
        traced.halfCloseInput();
        traced.close();

        verify(delegate).openLive(eq(params), eq(options), any());
        verify(live).submitInput(eq(send), eq(options), any());
        verify(live).submitInput(eq(send), eq(options), any(), eq(deadline), same(permit));
        verify(live).submitPreparedInput(eq(send), eq(options), any(), eq(deadline), same(input));
        verify(live).halfCloseInput();
        verify(live).close();
    }

    @Test
    void deferredLiveOperationsUseAdmissionContextAndEndSpansOnResults() throws Exception {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        try {
            VersionedClientTransport delegate = mock(VersionedClientTransport.class);
            when(delegate.protocolVersion()).thenReturn("1.1");
            when(delegate.capabilities()).thenReturn(Set.of(ClientFeature.ORDINARY, ClientFeature.LIVE));
            LiveOpenParams params = LiveOpenParams.subscribe(new ObserveTaskParams("task", null, null));
            SpiCallOptions options = SpiCallOptions.defaults();
            TransportLiveSession live = mock(TransportLiveSession.class);
            when(live.observation()).thenReturn(TransportObservation.create(options, () -> { }));
            when(delegate.openLive(eq(params), eq(options), any())).thenReturn(live);
            OpenTelemetry telemetry = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            OpenTelemetryClientTransport wrapper = new OpenTelemetryClientTransport(delegate,
                    telemetry.getTracer("test"));
            TransportLiveSession traced = wrapper.openLive(params, options, null);

            SpanContext admission = spanContext("1111111111111111");
            SpanContext dispatch = spanContext("2222222222222222");
            ContextKey<String> admissionValue = ContextKey.named("test.admission.value");
            Context admissionContext = Baggage.builder().put("tenant", "A").build()
                    .storeInContext(Context.root().with(Span.wrap(admission)).with(admissionValue, "A"));
            Context dispatchContext = Baggage.builder().put("tenant", "B").build()
                    .storeInContext(Context.root().with(Span.wrap(dispatch)).with(admissionValue, "B"));
            ClientCallContext captured;
            try (Scope ignored = admissionContext.makeCurrent()) {
                captured = traced.captureCallContext(null);
            }

            SendInputParams send = SendInputParams.builder().message(Message.builder()
                    .role(Message.Role.ROLE_USER).parts(new TextPart("deferred")).build()).build();
            TransportInput successInput = TransportInput.create("success", () -> { },
                    () -> TransportInput.DispatchDecision.PERMITTED);
            CompletableFuture<Boolean> publicSuccess = new CompletableFuture<>();
            successInput.setAuthoritativeOutcome(publicSuccess);
            java.util.concurrent.atomic.AtomicReference<SpanContext> invokedSpan =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<Context> invokedContext =
                    new java.util.concurrent.atomic.AtomicReference<>();
            org.mockito.Mockito.doAnswer(invocation -> {
                invokedSpan.set(Span.current().getSpanContext());
                invokedContext.set(Context.current());
                return null;
            }).when(live).submitPreparedInput(eq(send), eq(options), any(), any(), same(successInput));
            try (Scope ignored = dispatchContext.makeCurrent()) {
                traced.submitPreparedInput(send, options, captured, java.time.Duration.ofSeconds(2), successInput);
                assertEquals(dispatch.getSpanId(), Span.current().getSpanContext().getSpanId());
                assertEquals("B", Baggage.current().getEntryValue("tenant"));
                assertEquals("B", Context.current().get(admissionValue));
            }
            assertEquals(admission.getTraceId(), invokedSpan.get().getTraceId());
            assertEquals("A", Baggage.fromContext(invokedContext.get()).getEntryValue("tenant"));
            assertEquals("A", invokedContext.get().get(admissionValue));
            successInput.markDispatched();
            successInput.complete(TransportInputResult.committed("task", "success",
                    TransportInputResult.Evidence.EXACT_MESSAGE_UPDATE));
            successInput.result().toCompletableFuture().get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(0, exporter.getFinishedSpanItems().stream()
                    .filter(span -> span.getName().equals("LiveSendInput")).count());
            publicSuccess.complete(true);
            awaitNamedSpanCount(exporter, "LiveSendInput", 1);

            TransportInput failureInput = TransportInput.create("failure", () -> { },
                    () -> TransportInput.DispatchDecision.PERMITTED);
            CompletableFuture<Boolean> publicFailure = new CompletableFuture<>();
            failureInput.setAuthoritativeOutcome(publicFailure);
            try (Scope ignored = dispatchContext.makeCurrent()) {
                traced.submitPreparedInput(send, options, captured, java.time.Duration.ofSeconds(2), failureInput);
                assertEquals(dispatch.getSpanId(), Span.current().getSpanContext().getSpanId());
            }
            failureInput.markDispatched();
            failureInput.complete(TransportInputResult.rejected("task", "failure",
                    new IllegalStateException("rejected")));
            failureInput.result().toCompletableFuture().get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1, exporter.getFinishedSpanItems().stream()
                    .filter(span -> span.getName().equals("LiveSendInput")).count());
            publicFailure.complete(false);
            awaitNamedSpanCount(exporter, "LiveSendInput", 2);

            CompletableFuture<Void> halfClose = new CompletableFuture<>();
            CompletableFuture<Boolean> publicHalfClose = new CompletableFuture<>();
            when(live.halfCloseInput(any())).thenReturn(halfClose);
            when(live.halfCloseInput(any(), any())).thenReturn(halfClose);
            try (Scope ignored = dispatchContext.makeCurrent()) {
                traced.halfCloseInput(captured, publicHalfClose);
                assertEquals(dispatch.getSpanId(), Span.current().getSpanContext().getSpanId());
            }
            halfClose.complete(null);
            halfClose.thenApply(ignored -> null).toCompletableFuture().get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(0, exporter.getFinishedSpanItems().stream()
                    .filter(span -> span.getName().equals("LiveHalfClose")).count());
            publicHalfClose.complete(true);
            awaitNamedSpanCount(exporter, "LiveHalfClose", 1);

            CompletableFuture<Void> failedHalfClose = new CompletableFuture<>();
            CompletableFuture<Boolean> publicHalfCloseFailure = new CompletableFuture<>();
            when(live.halfCloseInput(any())).thenReturn(failedHalfClose);
            when(live.halfCloseInput(any(), any())).thenReturn(failedHalfClose);
            try (Scope ignored = dispatchContext.makeCurrent()) {
                traced.halfCloseInput(captured, publicHalfCloseFailure);
                assertEquals(dispatch.getSpanId(), Span.current().getSpanContext().getSpanId());
            }
            failedHalfClose.completeExceptionally(new IllegalStateException("half-close failed"));
            try {
                failedHalfClose.get(3, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException expected) {
                // The exported span records the failed asynchronous operation.
            }
            assertEquals(1, exporter.getFinishedSpanItems().stream()
                    .filter(span -> span.getName().equals("LiveHalfClose")).count());
            publicHalfCloseFailure.complete(false);

            awaitLiveOperationSpans(exporter);

            var spans = exporter.getFinishedSpanItems();
            var sends = spans.stream().filter(span -> span.getName().equals("LiveSendInput")).toList();
            assertEquals(2, sends.size());
            assertEquals(admission.getTraceId(), sends.get(0).getParentSpanContext().getTraceId());
            assertEquals(admission.getSpanId(), sends.get(0).getParentSpanContext().getSpanId());
            assertEquals(io.opentelemetry.api.trace.StatusCode.OK, sends.get(0).getStatus().getStatusCode());
            assertEquals(io.opentelemetry.api.trace.StatusCode.ERROR, sends.get(1).getStatus().getStatusCode());
            var closes = spans.stream().filter(span -> span.getName().equals("LiveHalfClose")).toList();
            assertEquals(2, closes.size());
            assertEquals(io.opentelemetry.api.trace.StatusCode.OK, closes.get(0).getStatus().getStatusCode());
            assertEquals(io.opentelemetry.api.trace.StatusCode.ERROR, closes.get(1).getStatus().getStatusCode());
        } finally {
            provider.close();
        }
    }

    private static SpanContext spanContext(String spanId) {
        return SpanContext.create("0123456789abcdef0123456789abcdef", spanId,
                TraceFlags.getSampled(), TraceState.getDefault());
    }

    private static void awaitNamedSpanCount(InMemorySpanExporter exporter, String name, int expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
        while (exporter.getFinishedSpanItems().stream().filter(span -> span.getName().equals(name)).count() < expected
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, exporter.getFinishedSpanItems().stream()
                .filter(span -> span.getName().equals(name)).count());
    }

    private static void awaitLiveOperationSpans(InMemorySpanExporter exporter) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
        while (exporter.getFinishedSpanItems().stream()
                .filter(span -> span.getName().equals("LiveSendInput") || span.getName().equals("LiveHalfClose"))
                .count() < 4 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(4, exporter.getFinishedSpanItems().stream()
                .filter(span -> span.getName().equals("LiveSendInput") || span.getName().equals("LiveHalfClose"))
                .count());
    }

    @Test
    void plainLegacyDelegateRetainsOrdinaryOneZeroProfile() {
        ClientTransportConfig<ClientTransport> config = new ClientTransportConfig<>() { };
        config.setParameters(Map.of(OpenTelemetryClientTransportWrapper.OTEL_TRACER_KEY, OpenTelemetry.noop().getTracer("test")));
        ClientTransport wrapped = new OpenTelemetryClientTransportWrapper().wrap(mock(ClientTransport.class), config);
        VersionedClientTransport profile = assertInstanceOf(VersionedClientTransport.class, wrapped);
        assertEquals("1.0", profile.protocolVersion());
        assertEquals(Set.of(ClientFeature.ORDINARY), profile.capabilities());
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
        VersionedClientTransport wrapped = new OpenTelemetryClientTransport(delegate,
                OpenTelemetry.noop().getTracer("test"));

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
        VersionedClientTransport wrapped = new OpenTelemetryClientTransport(delegate, OpenTelemetry.noop().getTracer("test"));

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
    void cursorObserveCurrentGenerationQueryAndDeliveryVersionPassThroughTheWrapperUnchanged() {
        VersionedClientTransport delegate = mock(VersionedClientTransport.class);
        when(delegate.protocolVersion()).thenReturn("1.1");
        when(delegate.capabilities()).thenReturn(Set.of(ClientFeature.ORDINARY));
        ObserveTaskParams cursor = new ObserveTaskParams("task", 4L, null);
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
        VersionedClientTransport wrapped = new OpenTelemetryClientTransport(delegate, OpenTelemetry.noop().getTracer("test"));

        TransportObservation observed = wrapped.observe(cursor, SpiCallOptions.defaults(), null);
        TransportResult<Task> polled = wrapped.getTaskAsync(poll, SpiCallOptions.defaults(), null)
                .result().toCompletableFuture().join();
        TransportResult<Task> decoded = wrapped.getTaskDecoded(poll, null);
        TaskPushNotificationConfig stored = wrapped.createTaskPushNotificationConfiguration(versioned, null);

        verify(delegate).observe(same(cursor), any(), any());
        verify(delegate).getTaskAsync(same(poll), any(), any());
        // the blocking long-poll path carries the same parameters, with a (non-null) wrapped call context
        verify(delegate).getTaskDecoded(same(poll), any(ClientCallContext.class));
        assertNotNull(observed);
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
        VersionedClientTransport wrappedFailing = new OpenTelemetryClientTransport(failing,
                OpenTelemetry.noop().getTracer("test"));

        assertSame(unsupported, assertThrows(UnsupportedOperationException.class,
                () -> wrappedFailing.observe(cursor, SpiCallOptions.defaults(), null)));
        assertSame(unsupported, assertThrows(UnsupportedOperationException.class,
                () -> wrappedFailing.getTaskAsync(poll, SpiCallOptions.defaults(), null)));
        verify(failing, times(1)).observe(same(cursor), any(), any());
        verify(failing, times(1)).getTaskAsync(same(poll), any(), any());

        // a plain legacy delegate cannot carry the parameters: fail clearly instead of dropping them
        ClientTransport legacy = mock(ClientTransport.class);
        VersionedClientTransport wrappedLegacy = new OpenTelemetryClientTransport(legacy,
                OpenTelemetry.noop().getTracer("test"));
        assertThrows(UnsupportedOperationException.class,
                () -> wrappedLegacy.observe(cursor, SpiCallOptions.defaults(), null));
        assertThrows(UnsupportedOperationException.class,
                () -> wrappedLegacy.getTaskAsync(poll, SpiCallOptions.defaults(), null));
        verifyNoInteractions(legacy);
    }

    @Test
    void unconfiguredWrapperRetainsOriginalTransport() {
        ClientTransport delegate = mock(ClientTransport.class);
        assertSame(delegate, new OpenTelemetryClientTransportWrapper().wrap(delegate, new ClientTransportConfig<>() { }));
    }
}
