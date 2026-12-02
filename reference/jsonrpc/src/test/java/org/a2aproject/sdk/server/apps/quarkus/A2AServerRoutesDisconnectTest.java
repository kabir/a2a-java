package org.a2aproject.sdk.server.apps.quarkus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.enterprise.inject.Instance;

import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RequestBody;
import io.vertx.ext.web.RoutingContext;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskResponse;
import org.a2aproject.sdk.server.AgentCardCacheMetadata;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.common.quarkus.VertxSecurityHelper;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.transport.jsonrpc.handler.JSONRPCHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * P4-T06 B1 / L3: a client that disconnects while a unary request is blocked in the handler (a GetTask
 * long-poll) must reach {@link ServerCallContext#invokeEventConsumerCancelCallback()}. The watch has to
 * be registered before the handler starts, fire once, and be gone once the handler returns.
 */
class A2AServerRoutesDisconnectTest {

    private static final String GET_TASK = """
            {"jsonrpc": "2.0", "id": "poll-1", "method": "GetTask",
             "params": {"id": "task-1", "currentGeneration": 3}}""";

    private A2AServerRoutes routes;
    private JSONRPCHandler handler;
    private RoutingContext rc;
    private final Map<String, Object> routingData = new HashMap<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        routes = new A2AServerRoutes();
        handler = mock(JSONRPCHandler.class);
        rc = mock(RoutingContext.class);
        HttpServerRequest request = mock(HttpServerRequest.class);
        HttpServerResponse response = mock(HttpServerResponse.class);
        RequestBody body = mock(RequestBody.class);
        Instance<CallContextFactory> factory = mock(Instance.class);
        setField("jsonRpcHandler", handler);
        setField("executor", mock(Executor.class));
        setField("callContextFactory", factory);
        setField("cacheMetadata", mock(AgentCardCacheMetadata.class));
        when(factory.isUnsatisfied()).thenReturn(true);
        when(rc.request()).thenReturn(request);
        when(rc.response()).thenReturn(response);
        when(rc.body()).thenReturn(body);
        when(rc.normalizedPath()).thenReturn("/");
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(response.setStatusCode(any(Integer.class))).thenReturn(response);
        when(response.putHeader(any(CharSequence.class), any(CharSequence.class))).thenReturn(response);
        when(rc.put(anyString(), any())).thenAnswer(inv -> {
            routingData.put(inv.getArgument(0), inv.getArgument(1));
            return rc;
        });
        when(rc.get(anyString())).thenAnswer(inv -> routingData.get((String) inv.getArgument(0)));
        when(rc.remove(anyString())).thenAnswer(inv -> routingData.remove((String) inv.getArgument(0)));
    }

    @Test
    void disconnectDuringTheBlockedHandlerCallReleasesTheCancelCallbackOnce() {
        AtomicInteger cancelled = new AtomicInteger();
        AtomicInteger cancelledWhileBlocked = new AtomicInteger();
        when(handler.onGetTask(any(GetTaskRequest.class), any(ServerCallContext.class))).thenAnswer(inv -> {
            ServerCallContext context = inv.getArgument(1);
            // This is what LongPollWaiters.poll does for the duration of the wait.
            context.setEventConsumerCancelCallback(cancelled::incrementAndGet);
            // The client disconnects while the handler is blocked: Vert.x runs the response close handler.
            VertxSecurityHelper.fireDisconnect(rc);
            VertxSecurityHelper.fireDisconnect(rc);
            cancelledWhileBlocked.set(cancelled.get());
            context.setEventConsumerCancelCallback(null);
            return new GetTaskResponse("poll-1", task());
        });

        routes.invokeJSONRPCHandler(GET_TASK, rc);

        assertEquals(1, cancelledWhileBlocked.get(), "the disconnect reached the callback once, before the call ended");
        assertEquals(1, cancelled.get());
        assertTrue(routingData.isEmpty(), "no disconnect hook is left on the routing context after the call");
    }

    @Test
    void aDisconnectAfterTheHandlerReturnedDoesNotReachALaterCallback() {
        AtomicReference<ServerCallContext> seen = new AtomicReference<>();
        AtomicInteger cancelled = new AtomicInteger();
        when(handler.onGetTask(any(GetTaskRequest.class), any(ServerCallContext.class))).thenAnswer(inv -> {
            seen.set(inv.getArgument(1));
            return new GetTaskResponse("poll-1", task());
        });

        routes.invokeJSONRPCHandler(GET_TASK, rc);
        assertNotNull(seen.get());
        seen.get().setEventConsumerCancelCallback(cancelled::incrementAndGet);
        VertxSecurityHelper.fireDisconnect(rc);

        assertEquals(0, cancelled.get(), "the response ended, so a late close must be a no-op");
    }

    @Test
    void theWatchIsAlsoRemovedWhenTheHandlerThrows() {
        when(handler.onGetTask(any(GetTaskRequest.class), any(ServerCallContext.class)))
                .thenThrow(new IllegalStateException("boom"));

        routes.invokeJSONRPCHandler(GET_TASK, rc);

        assertTrue(routingData.isEmpty(), "no disconnect hook is left on the routing context after a failure");
    }

    private static Task task() {
        return Task.builder().id("task-1").contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build();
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
