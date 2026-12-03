package org.a2aproject.sdk.server.rest.quarkus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.enterprise.inject.Instance;

import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.common.quarkus.VertxSecurityHelper;
import org.a2aproject.sdk.transport.rest.handler.RestHandler;
import org.a2aproject.sdk.transport.rest.handler.RestHandler.HTTPRestResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * P4-T08 B / L3: a client that disconnects while a unary GetTask is blocked in the handler (a long-poll)
 * must reach {@link ServerCallContext#invokeEventConsumerCancelCallback()}. The REST unary route does not
 * run through the deferred request-context wrapper, so nothing else registers a response close handler.
 */
class A2AServerRoutesDisconnectTest {

    private A2AServerRoutes routes;
    private RestHandler handler;
    private RoutingContext rc;
    private final Map<String, Object> routingData = new HashMap<>();
    private final AtomicReference<Handler<Void>> closeHandler = new AtomicReference<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        routes = new A2AServerRoutes();
        handler = mock(RestHandler.class);
        rc = mock(RoutingContext.class);
        HttpServerRequest request = mock(HttpServerRequest.class);
        HttpServerResponse response = mock(HttpServerResponse.class);
        Instance<CallContextFactory> factory = mock(Instance.class);
        setField("jsonRestHandler", handler);
        setField("executor", mock(Executor.class));
        setField("callContextFactory", factory);
        when(factory.isUnsatisfied()).thenReturn(true);
        when(rc.request()).thenReturn(request);
        when(rc.response()).thenReturn(response);
        when(rc.pathParam("taskId")).thenReturn("task-1");
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(request.params()).thenReturn(MultiMap.caseInsensitiveMultiMap().set("currentGeneration", "3"));
        when(response.setStatusCode(any(Integer.class))).thenReturn(response);
        when(response.putHeader(any(CharSequence.class), any(CharSequence.class))).thenReturn(response);
        when(response.end(anyString())).thenReturn(Future.succeededFuture());
        doAnswer(inv -> {
            closeHandler.set(inv.getArgument(0));
            return response;
        }).when(response).closeHandler(any());
        when(rc.put(anyString(), any())).thenAnswer(inv -> {
            routingData.put(inv.getArgument(0), inv.getArgument(1));
            return rc;
        });
        when(rc.get(anyString())).thenAnswer(inv -> routingData.get((String) inv.getArgument(0)));
        when(rc.remove(anyString())).thenAnswer(inv -> routingData.remove((String) inv.getArgument(0)));
    }

    @Test
    void disconnectDuringTheBlockedGetTaskReleasesTheCancelCallbackOnce() {
        AtomicInteger cancelled = new AtomicInteger();
        AtomicInteger cancelledWhileBlocked = new AtomicInteger();
        when(handler.getTask(any(ServerCallContext.class), anyString(), eq("task-1"), any(), any(), any()))
                .thenAnswer(inv -> {
                    ServerCallContext context = inv.getArgument(0);
                    // This is what LongPollWaiters.poll does for the duration of the wait.
                    context.setEventConsumerCancelCallback(cancelled::incrementAndGet);
                    // The client disconnects while the handler is blocked: Vert.x runs the response close handler.
                    assertNotNull(closeHandler.get(), "a close handler is registered before the handler call");
                    closeHandler.get().handle(null);
                    closeHandler.get().handle(null);
                    cancelledWhileBlocked.set(cancelled.get());
                    context.setEventConsumerCancelCallback(null);
                    return new HTTPRestResponse(200, "application/json", "{}");
                });

        routes.getTask(rc);

        assertEquals(1, cancelledWhileBlocked.get(), "the disconnect reached the callback once, before the call ended");
        assertEquals(1, cancelled.get());
        assertTrue(routingData.isEmpty(), "no disconnect hook is left on the routing context after the call");
    }

    @Test
    void aDisconnectAfterTheHandlerReturnedDoesNotReachALaterCallback() {
        AtomicReference<ServerCallContext> seen = new AtomicReference<>();
        AtomicInteger cancelled = new AtomicInteger();
        when(handler.getTask(any(ServerCallContext.class), anyString(), eq("task-1"), any(), any(), any()))
                .thenAnswer(inv -> {
                    seen.set(inv.getArgument(0));
                    return new HTTPRestResponse(200, "application/json", "{}");
                });

        routes.getTask(rc);
        assertNotNull(seen.get());
        seen.get().setEventConsumerCancelCallback(cancelled::incrementAndGet);
        VertxSecurityHelper.fireDisconnect(rc);
        closeHandler.get().handle(null);

        assertEquals(0, cancelled.get(), "the response ended, so a late close must be a no-op");
    }

    @Test
    void theWatchIsAlsoRemovedWhenTheHandlerThrows() {
        when(handler.getTask(any(ServerCallContext.class), anyString(), eq("task-1"), any(), any(), any()))
                .thenThrow(new IllegalStateException("boom"));
        when(handler.createErrorResponse(any()))
                .thenReturn(new HTTPRestResponse(500, "application/json", "{}"));

        routes.getTask(rc);

        assertTrue(routingData.isEmpty(), "no disconnect hook is left on the routing context after a failure");
    }

    private void setField(String name, Object value) {
        try {
            var field = A2AServerRoutes.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(routes, value);
        } catch (Exception e) {
            throw new RuntimeException("Failed to set field: " + name, e);
        }
    }
}
