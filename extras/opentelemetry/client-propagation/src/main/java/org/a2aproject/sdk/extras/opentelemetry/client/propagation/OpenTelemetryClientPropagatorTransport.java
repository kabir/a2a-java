package org.a2aproject.sdk.extras.opentelemetry.client.propagation;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapSetter;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.ClientProtocolVersion;
import org.a2aproject.sdk.client.transport.spi.ClientTransport;
import org.a2aproject.sdk.client.transport.spi.LiveOpenParams;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TransportCall;
import org.a2aproject.sdk.client.transport.spi.TransportInput;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.TransportLiveSession;
import org.a2aproject.sdk.client.transport.spi.TransportResult;
import org.a2aproject.sdk.client.transport.spi.VersionedClientTransport;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.DeleteTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.GetExtendedAgentCardParams;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsResult;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.jspecify.annotations.Nullable;

/** Retains the delegate's immutable protocol profile while propagating ordinary call context. */
public class OpenTelemetryClientPropagatorTransport implements VersionedClientTransport {

    private static final String CAPTURED_CONTEXT_KEY =
            OpenTelemetryClientPropagatorTransport.class.getName() + ".capturedContext";

    private final String protocolVersion;
    private final Set<ClientFeature> capabilities;
    private final OpenTelemetry openTelemetry;
    private final ClientTransport delegate;

    private static final TextMapSetter<Map<String, String>> MAP_SETTER = new TextMapSetter<Map<String, String>>() {
        @Override
        public void set(@Nullable Map<String, String> carrier, String key, String value) {
            if (carrier != null) {
                carrier.put(key, value);
            }
        }
    };

    public OpenTelemetryClientPropagatorTransport(ClientTransport delegate, OpenTelemetry openTelemetry) {
        this.delegate = delegate;
        this.protocolVersion = delegate instanceof VersionedClientTransport versioned
                ? ClientProtocolVersion.validate(versioned.protocolVersion()) : "1.0";
        this.capabilities = delegate instanceof VersionedClientTransport versioned
                ? Set.copyOf(versioned.capabilities()) : Set.of(ClientFeature.ORDINARY);
        this.openTelemetry = openTelemetry;
    }

    @Override
    public String protocolVersion() {
        return protocolVersion;
    }

    @Override
    public Set<ClientFeature> capabilities() {
        return capabilities;
    }

    private ClientCallContext propagateContext(@Nullable ClientCallContext context) {
        ClientCallContext clientContext;
        if (context == null) {
            clientContext = new ClientCallContext(Map.of(), new HashMap<>());
        } else {
            clientContext =  new ClientCallContext(context.getState(), new HashMap<>(context.getHeaders()));
        }
        openTelemetry.getPropagators().getTextMapPropagator().inject(Context.current(), clientContext.getHeaders(), MAP_SETTER);
        return clientContext;
    }

    @Override
    public EventKind sendMessage(MessageSendParams request, @Nullable ClientCallContext context) throws A2AClientException {
        return delegate.sendMessage(request, propagateContext(context));
    }

    @Override
    public void sendMessageStreaming(MessageSendParams request, Consumer<StreamingEventKind> eventConsumer,
            Consumer<Throwable> errorConsumer, @Nullable ClientCallContext context) throws A2AClientException {
        delegate.sendMessageStreaming(request, eventConsumer, errorConsumer, propagateContext(context));
    }

    @Override
    public TransportCall<TransportResult<EventKind>> sendInput(SendInputParams params, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        return requireVersionedDelegate().sendInput(params, options, propagateContext(context));
    }

    @Override
    public TransportObservation streamInput(SendInputParams params, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        return requireVersionedDelegate().streamInput(params, options, propagateContext(context));
    }

    @Override
    public TransportObservation observe(ObserveTaskParams params, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        return requireVersionedDelegate().observe(params, options, propagateContext(context));
    }

    @Override
    public TransportLiveSession openLive(LiveOpenParams params, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        TransportLiveSession live = requireVersionedDelegate().openLive(params, options, propagateContext(context));
        return new TransportLiveSession() {
            @Override
            public @Nullable ClientCallContext captureCallContext(@Nullable ClientCallContext inputContext) {
                ClientCallContext captured = live.captureCallContext(inputContext);
                Map<String, Object> state = captured == null ? new HashMap<>() : new HashMap<>(captured.getState());
                state.putIfAbsent(CAPTURED_CONTEXT_KEY, Context.current());
                Map<String, String> headers = captured == null ? new HashMap<>()
                        : new HashMap<>(captured.getHeaders());
                return new ClientCallContext(state, headers);
            }

            @Override
            public TransportObservation observation() {
                return live.observation();
            }

            @Override
            public @Nullable TransportInput openingInput() {
                return live.openingInput();
            }

            @Override
            public TransportInput submitInput(SendInputParams input,
                    SpiCallOptions inputOptions, @Nullable ClientCallContext inputContext) {
                return withCapturedContext(inputContext,
                        () -> live.submitInput(input, inputOptions, propagateContext(inputContext)));
            }

            @Override
            public TransportInput submitInput(SendInputParams input, SpiCallOptions inputOptions,
                    @Nullable ClientCallContext inputContext, Duration remainingAdmissionDeadline,
                    TransportInput.DispatchPermit dispatchPermit) {
                return withCapturedContext(inputContext, () -> live.submitInput(input, inputOptions,
                        propagateContext(inputContext), remainingAdmissionDeadline, dispatchPermit));
            }

            @Override
            public void submitPreparedInput(SendInputParams params, SpiCallOptions inputOptions,
                    @Nullable ClientCallContext inputContext, Duration remainingAdmissionDeadline,
                    TransportInput input) {
                withCapturedContext(inputContext, () -> {
                    live.submitPreparedInput(params, inputOptions, propagateContext(inputContext),
                            remainingAdmissionDeadline, input);
                    return null;
                });
            }

            @Override
            public java.util.concurrent.CompletionStage<Void> halfCloseInput() {
                return live.halfCloseInput();
            }

            @Override
            public java.util.concurrent.CompletionStage<Void> halfCloseInput(
                    @Nullable ClientCallContext inputContext) {
                return withCapturedContext(inputContext, () -> live.halfCloseInput(inputContext));
            }

            @Override
            public java.util.concurrent.CompletionStage<Void> halfCloseInput(
                    @Nullable ClientCallContext inputContext,
                    java.util.concurrent.CompletionStage<?> authoritativeOutcome) {
                return withCapturedContext(inputContext,
                        () -> live.halfCloseInput(inputContext, authoritativeOutcome));
            }

            @Override
            public void close() {
                live.close();
            }
        };
    }

    private <T> T withCapturedContext(@Nullable ClientCallContext callContext, Supplier<T> invocation) {
        Object value = callContext == null ? null
                : callContext.getState().get(ClientCallContext.ACTIVE_CALL_CONTEXT_STATE_KEY);
        if (!(value instanceof Context)) {
            value = callContext == null ? null : callContext.getState().get(CAPTURED_CONTEXT_KEY);
        }
        Context captured = value instanceof Context context ? context : Context.current();
        try (Scope ignored = captured.makeCurrent()) {
            return invocation.get();
        }
    }

    @Override
    public TransportCall<TransportResult<Task>> getTaskAsync(TaskQueryParams params, SpiCallOptions options,
            @Nullable ClientCallContext context) {
        return requireVersionedDelegate().getTaskAsync(params, options, propagateContext(context));
    }

    @Override
    public TransportResult<Task> getTaskDecoded(TaskQueryParams params, @Nullable ClientCallContext context) {
        return requireVersionedDelegate().getTaskDecoded(params, propagateContext(context));
    }

    @Override
    public TransportResult<ListTasksResult> listTasksDecoded(ListTasksParams params,
            @Nullable ClientCallContext context) {
        return requireVersionedDelegate().listTasksDecoded(params, propagateContext(context));
    }

    private VersionedClientTransport requireVersionedDelegate() {
        if (delegate instanceof VersionedClientTransport versioned) {
            return versioned;
        }
        throw new UnsupportedOperationException("Transport does not support Phase 2 client operations");
    }

    @Override
    public Task getTask(TaskQueryParams request, @Nullable ClientCallContext context) throws A2AClientException {
        return delegate.getTask(request, propagateContext(context));
    }

    @Override
    public Task cancelTask(CancelTaskParams request, @Nullable ClientCallContext context) throws A2AClientException {
        return delegate.cancelTask(request, propagateContext(context));
    }

    @Override
    public ListTasksResult listTasks(ListTasksParams request, @Nullable ClientCallContext context) throws A2AClientException {
        return delegate.listTasks(request, propagateContext(context));
    }

    @Override
    public TaskPushNotificationConfig createTaskPushNotificationConfiguration(TaskPushNotificationConfig request,
            @Nullable ClientCallContext context) throws A2AClientException {
        return delegate.createTaskPushNotificationConfiguration(request, propagateContext(context));
    }

    @Override
    public TaskPushNotificationConfig getTaskPushNotificationConfiguration(GetTaskPushNotificationConfigParams request,
            @Nullable ClientCallContext context) throws A2AClientException {
        return delegate.getTaskPushNotificationConfiguration(request, propagateContext(context));
    }

    @Override
    public ListTaskPushNotificationConfigsResult listTaskPushNotificationConfigurations(ListTaskPushNotificationConfigsParams request,
            @Nullable ClientCallContext context) throws A2AClientException {
        return delegate.listTaskPushNotificationConfigurations(request, propagateContext(context));
    }

    @Override
    public void deleteTaskPushNotificationConfigurations(DeleteTaskPushNotificationConfigParams request,
            @Nullable ClientCallContext context) throws A2AClientException {
        delegate.deleteTaskPushNotificationConfigurations(request, propagateContext(context));
    }

    @Override
    public void subscribeToTask(TaskIdParams request, Consumer<StreamingEventKind> eventConsumer,
            Consumer<Throwable> errorConsumer, @Nullable ClientCallContext context) throws A2AClientException {
        delegate.subscribeToTask(request, eventConsumer, errorConsumer, propagateContext(context));
    }

    @Override
    public AgentCard getExtendedAgentCard(GetExtendedAgentCardParams request, @Nullable ClientCallContext context) throws A2AClientException {
        return delegate.getExtendedAgentCard(request, propagateContext(context));
    }

    @Override
    public void close() {
        delegate.close();
    }
}
