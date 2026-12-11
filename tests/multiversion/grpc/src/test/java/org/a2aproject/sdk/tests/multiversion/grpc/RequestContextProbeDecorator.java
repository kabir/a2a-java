package org.a2aproject.sdk.tests.multiversion.grpc;

import java.security.Principal;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;

import jakarta.annotation.Priority;
import jakarta.decorator.Decorator;
import jakarta.decorator.Delegate;
import jakarta.enterprise.inject.Any;
import jakarta.inject.Inject;

import io.quarkus.arc.Arc;
import io.quarkus.security.identity.SecurityIdentity;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.requesthandlers.LiveAcceptanceResult;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenParams;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenResult;
import org.a2aproject.sdk.server.requesthandlers.LiveRequestExchange;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.jspecify.annotations.Nullable;

/**
 * Test probe: records whether the CDI request context is active when {@code onGetTask} runs, and again, with the
 * request-scoped identity's principal, when it returns (so after a long-poll wait). It is the same place an
 * OpenTelemetry or deployer decorator sees the context, and it changes nothing else. A decorator does not forward the
 * interface's default methods, so the input and observe boundaries are forwarded here explicitly.
 */
@Decorator
@Priority(200)
public abstract class RequestContextProbeDecorator implements RequestHandler {

    static final List<Boolean> GET_TASK_CONTEXT_ACTIVE = new CopyOnWriteArrayList<>();
    static final List<ServerCallContext> GET_TASK_CONTEXTS = new CopyOnWriteArrayList<>();

    /** One entry per {@code onGetTask} return: {@code active:<principal>} or {@code inactive}. */
    static final List<String> GET_TASK_AFTER = new CopyOnWriteArrayList<>();

    @Inject
    @Delegate
    @Any
    RequestHandler delegate;

    @Override
    public LiveRequestExchange onOpenLiveExchange(ServerCallContext context) throws A2AError {
        LiveRequestExchange exchange = delegate.onOpenLiveExchange(context);
        return new LiveRequestExchange() {
            private volatile @Nullable LiveOpenParams lastOpener;

            @Override
            public LiveOpenResult open(LiveOpenParams opener) throws A2AError {
                lastOpener = opener;
                LiveOpenResult result = exchange.open(opener);
                if (exchange.isBound()) {
                    Phase5GrpcLiveWireProbe.attached(opener, result.taskId());
                }
                return result;
            }

            @Override
            public LiveAcceptanceResult submitInput(SendInputParams input) throws A2AError {
                return exchange.submitInput(input);
            }

            @Override
            public Flow.Publisher<StreamingEventKind> observation() {
                return exchange.observation();
            }

            @Override
            public boolean isBound() {
                return exchange.isBound();
            }

            @Override
            public void close() {
                try {
                    exchange.close();
                } finally {
                    LiveOpenParams opener = lastOpener;
                    if (opener != null) {
                        Phase5GrpcLiveWireProbe.exchangeReleased(opener);
                    }
                }
            }
        };
    }

    @Override
    public Task onGetTask(TaskQueryParams params, ServerCallContext context) throws A2AError {
        GET_TASK_CONTEXT_ACTIVE.add(Arc.container().requestContext().isActive());
        GET_TASK_CONTEXTS.add(context);
        try {
            return delegate.onGetTask(params, context);
        } finally {
            GET_TASK_AFTER.add(describeContext());
        }
    }

    private static String describeContext() {
        if (!Arc.container().requestContext().isActive()) {
            return "inactive";
        }
        try {
            Principal principal = Arc.container().instance(SecurityIdentity.class).get().getPrincipal();
            return "active:" + (principal == null ? "anonymous" : principal.getName());
        } catch (RuntimeException e) {
            return "active:identity-unreadable " + e;
        }
    }

    @Override
    public EventKind onSendInput(SendInputParams params, ServerCallContext context) throws A2AError {
        return delegate.onSendInput(params, context);
    }

    @Override
    public Flow.Publisher<StreamingEventKind> onSendInputStream(SendInputParams params, ServerCallContext context)
            throws A2AError {
        return delegate.onSendInputStream(params, context);
    }

    @Override
    public Flow.Publisher<StreamingEventKind> onObserveTask(ObserveTaskParams params, ServerCallContext context)
            throws A2AError {
        return delegate.onObserveTask(params, context);
    }
}
