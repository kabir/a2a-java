package org.a2aproject.sdk.server.common.quarkus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.enterprise.inject.Instance;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.InjectableContext;
import io.quarkus.arc.ManagedContext;
import io.vertx.core.Context;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * Client disconnect of a non-streaming (unary) request: the disconnect must reach the call context's
 * event-consumer cancel callback (this is what releases a long-poll waiter) without breaking the
 * request-context cleanup that shares the response close handler.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class VertxSecurityHelperDisconnectTest {

    @Mock
    ArcContainer arcContainer;
    @Mock
    ManagedContext requestContext;
    @Mock
    InjectableContext.ContextState contextState;
    @Mock
    RoutingContext routingContext;
    @Mock
    HttpServerResponse response;
    @Mock
    Instance<io.quarkus.vertx.http.runtime.security.HttpAuthenticator> httpAuthenticator;
    @Mock
    Instance<io.quarkus.security.identity.CurrentIdentityAssociation> currentIdentityAssociation;

    MockedStatic<Arc> arcStatic;
    MockedStatic<Context> vertxContextStatic;
    VertxSecurityHelper helper;
    AtomicReference<Handler<Void>> closeHandler = new AtomicReference<>();
    Map<String, Object> routingData = new HashMap<>();
    ServerCallContext callContext;
    AtomicInteger cancelCalls = new AtomicInteger();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        arcStatic = mockStatic(Arc.class);
        vertxContextStatic = mockStatic(Context.class);
        arcStatic.when(Arc::container).thenReturn(arcContainer);
        vertxContextStatic.when(Context::isOnEventLoopThread).thenReturn(false);
        when(arcContainer.requestContext()).thenReturn(requestContext);
        when(requestContext.isActive()).thenReturn(false);
        doAnswer(inv -> contextState).when(requestContext).activate();
        when(routingContext.response()).thenReturn(response);
        when(httpAuthenticator.isUnsatisfied()).thenReturn(true);
        doAnswer(inv -> {
            closeHandler.set(inv.getArgument(0));
            return response;
        }).when(response).closeHandler(any());
        when(routingContext.put(any(), any())).thenAnswer(inv -> {
            routingData.put(inv.getArgument(0), inv.getArgument(1));
            return routingContext;
        });
        when(routingContext.get(any())).thenAnswer(inv -> routingData.get((String) inv.getArgument(0)));
        when(routingContext.remove(any())).thenAnswer(inv -> routingData.remove((String) inv.getArgument(0)));

        helper = new VertxSecurityHelper();
        helper.httpAuthenticator = httpAuthenticator;
        helper.currentIdentityAssociation = currentIdentityAssociation;
        callContext = new ServerCallContext(UnauthenticatedUser.INSTANCE, Map.of(), Set.of());
        callContext.setEventConsumerCancelCallback(cancelCalls::incrementAndGet);
    }

    @AfterEach
    void tearDown() {
        arcStatic.close();
        vertxContextStatic.close();
    }

    @Test
    void disconnectWhileTheHandlerRunsInvokesTheCancelCallbackOnceAndStillCleansUp() {
        helper.runInRequestContextDeferred(routingContext, () -> {
            VertxSecurityHelper.watchDisconnect(routingContext, callContext);
            // The client goes away while the handler is blocked (for example a long-poll wait).
            closeHandler.get().handle(null);
            closeHandler.get().handle(null);
        });

        assertEquals(1, cancelCalls.get(), "the cancel callback runs once even if close fires twice");
        verify(requestContext, times(1)).destroy(contextState);
    }

    @Test
    void disconnectAfterTheHandlerReturnedDoesNotTouchTheCancelCallback() {
        AtomicReference<Runnable> disarm = new AtomicReference<>();
        helper.runInRequestContextDeferred(routingContext,
                () -> disarm.set(VertxSecurityHelper.watchDisconnect(routingContext, callContext)));
        assertNotNull(routingData.values().stream().findAny().orElse(null), "armed while registered");

        disarm.get().run();
        closeHandler.get().handle(null);

        assertEquals(0, cancelCalls.get(), "a disarmed watch must not leak into a later close");
        assertNull(routingData.values().stream().findAny().orElse(null), "no hook is left on the routing context");
        verify(requestContext, times(1)).destroy(contextState);
    }

    @Test
    void disconnectWithoutAnyWatchOnlyCleansUp() {
        helper.runInRequestContextDeferred(routingContext, () -> { });

        closeHandler.get().handle(null);

        assertEquals(0, cancelCalls.get());
        verify(requestContext, times(1)).destroy(contextState);
    }

    @Test
    void aFailingCancelCallbackDoesNotSkipTheRequestContextCleanup() {
        callContext.setEventConsumerCancelCallback(() -> {
            throw new IllegalStateException("boom");
        });

        helper.runInRequestContextDeferred(routingContext, () -> {
            VertxSecurityHelper.watchDisconnect(routingContext, callContext);
            try {
                closeHandler.get().handle(null);
            } catch (IllegalStateException expected) {
                // the close handler must not let a hook failure escape into Vert.x
                throw new AssertionError("close handler leaked the hook failure", expected);
            }
        });

        verify(requestContext, times(1)).destroy(contextState);
    }

    @Test
    void aRequestOutsideTheDeferredWrapperGetsItsOwnCloseHandlerThatFiresOnce() {
        Runnable disarm = VertxSecurityHelper.watchUnaryDisconnect(routingContext, callContext);

        assertNotNull(closeHandler.get(), "nothing else installs a close handler on a non-deferred response");
        closeHandler.get().handle(null);
        closeHandler.get().handle(null);
        assertEquals(1, cancelCalls.get());

        disarm.run();
        assertNull(routingData.values().stream().findAny().orElse(null), "no hook is left on the routing context");
    }

    @Test
    void aDisarmedUnaryWatchIgnoresALaterClose() {
        Runnable disarm = VertxSecurityHelper.watchUnaryDisconnect(routingContext, callContext);

        disarm.run();
        closeHandler.get().handle(null);

        assertEquals(0, cancelCalls.get());
    }

}
