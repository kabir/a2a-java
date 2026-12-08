package org.a2aproject.sdk.tests.multiversion.jsonrpc;

import java.util.concurrent.Flow;

import jakarta.annotation.Priority;
import jakarta.decorator.Decorator;
import jakarta.decorator.Delegate;
import jakarta.enterprise.inject.Any;
import jakarta.inject.Inject;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskQueryParams;

/** Captures the exact HTTP call context before its authority read. */
@Decorator
@Priority(200)
public abstract class Phase5HttpCallProbeDecorator implements RequestHandler {
    @Inject
    @Delegate
    @Any
    RequestHandler delegate;

    @Inject
    Phase5JSONRPCBarrierTaskStore store;

    @Override
    public Task onGetTask(TaskQueryParams params, ServerCallContext context) throws A2AError {
        store.captureCallContext(context);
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
