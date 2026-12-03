package org.a2aproject.sdk.tests.multiversion.grpc;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;

import jakarta.annotation.Priority;
import jakarta.decorator.Decorator;
import jakarta.decorator.Delegate;
import jakarta.enterprise.inject.Any;
import jakarta.inject.Inject;

import io.quarkus.arc.Arc;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskQueryParams;

/**
 * Test probe: records whether the CDI request context is active when {@code onGetTask} runs. It is the same place an
 * OpenTelemetry or deployer decorator sees the context, and it changes nothing else. A decorator does not forward the
 * interface's default methods, so the input and observe boundaries are forwarded here explicitly.
 */
@Decorator
@Priority(200)
public abstract class RequestContextProbeDecorator implements RequestHandler {

    static final List<Boolean> GET_TASK_CONTEXT_ACTIVE = new CopyOnWriteArrayList<>();

    @Inject
    @Delegate
    @Any
    RequestHandler delegate;

    @Override
    public Task onGetTask(TaskQueryParams params, ServerCallContext context) throws A2AError {
        GET_TASK_CONTEXT_ACTIVE.add(Arc.container().requestContext().isActive());
        return delegate.onGetTask(params, context);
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
