package org.a2aproject.sdk.server.common.quarkus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.RejectedExecutionException;

import jakarta.enterprise.inject.Instance;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.InjectableContext;
import io.quarkus.arc.ManagedContext;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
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
import org.eclipse.microprofile.context.ThreadContext;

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
    @Mock
    Instance<ReferenceLongPollAdmission> referenceLongPollAdmissions;
    @Mock
    Instance<ThreadContext> threadContexts;
    @Mock
    ReferenceLongPollAdmission admission;
    @Mock
    ThreadContext threadContext;
    @Mock
    Context requestVertxContext;

    MockedStatic<Arc> arcStatic;
    MockedStatic<Context> vertxContextStatic;
    MockedStatic<Vertx> vertxStatic;
    VertxSecurityHelper helper;
    AtomicReference<Handler<Void>> closeHandler = new AtomicReference<>();
    AtomicReference<Handler<Void>> endHandler = new AtomicReference<>();
    Map<String, Object> routingData = new HashMap<>();
    ServerCallContext callContext;
    AtomicInteger cancelCalls = new AtomicInteger();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        arcStatic = mockStatic(Arc.class);
        vertxContextStatic = mockStatic(Context.class);
        vertxStatic = mockStatic(Vertx.class);
        arcStatic.when(Arc::container).thenReturn(arcContainer);
        vertxContextStatic.when(Context::isOnEventLoopThread).thenReturn(false);
        vertxStatic.when(Vertx::currentContext).thenReturn(requestVertxContext);
        when(arcContainer.requestContext()).thenReturn(requestContext);
        when(requestContext.isActive()).thenReturn(false);
        doAnswer(inv -> contextState).when(requestContext).activate();
        when(routingContext.response()).thenReturn(response);
        when(httpAuthenticator.isUnsatisfied()).thenReturn(true);
        doAnswer(inv -> {
            closeHandler.set(inv.getArgument(0));
            return response;
        }).when(response).closeHandler(any());
        doAnswer(inv -> {
            endHandler.set(inv.getArgument(0));
            return response;
        }).when(response).endHandler(any());
        org.mockito.Mockito.doAnswer(inv -> {
            Handler<Void> handler = endHandler.get();
            if (handler != null) {
                handler.handle(null);
            }
            return null;
        }).when(response).end();
        doAnswer(inv -> {
            ((Handler<Void>) inv.getArgument(0)).handle(null);
            return requestVertxContext;
        }).when(requestVertxContext).runOnContext(any());
        when(routingContext.put(any(), any())).thenAnswer(inv -> {
            routingData.put(inv.getArgument(0), inv.getArgument(1));
            return routingContext;
        });
        when(routingContext.get(any())).thenAnswer(inv -> routingData.get((String) inv.getArgument(0)));
        when(routingContext.remove(any())).thenAnswer(inv -> routingData.remove((String) inv.getArgument(0)));

        helper = new VertxSecurityHelper();
        helper.httpAuthenticator = httpAuthenticator;
        helper.currentIdentityAssociation = currentIdentityAssociation;
        helper.referenceLongPollAdmissions = referenceLongPollAdmissions;
        helper.threadContexts = threadContexts;
        when(referenceLongPollAdmissions.isUnsatisfied()).thenReturn(false);
        when(referenceLongPollAdmissions.get()).thenReturn(admission);
        when(threadContexts.isUnsatisfied()).thenReturn(false);
        when(threadContexts.get()).thenReturn(threadContext);
        when(threadContext.contextualRunnable(any())).thenAnswer(inv -> inv.getArgument(0));
        callContext = new ServerCallContext(UnauthenticatedUser.INSTANCE, Map.of(), Set.of());
        callContext.setEventConsumerCancelCallback(cancelCalls::incrementAndGet);
    }

    @AfterEach
    void tearDown() {
        arcStatic.close();
        vertxContextStatic.close();
        vertxStatic.close();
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
    void connectionCloseAfterResponseEndDoesNotReportDisconnectOrRepeatCleanup() {
        helper.runInRequestContextDeferred(routingContext, () -> { });

        when(response.ended()).thenReturn(true);
        response.end();
        closeHandler.get().handle(null);

        verify(admission, never()).recordObservedDisconnect();
        verify(requestContext, times(1)).destroy(contextState);
    }

    @Test
    void abortEndNotificationBeforeCloseStillCancelsAndRetainsContextUntilWorkerExit() {
        AtomicReference<Runnable> acceptedWorker = new AtomicReference<>();
        AtomicBoolean workRan = new AtomicBoolean();
        doAnswer(inv -> {
            acceptedWorker.set(inv.getArgument(0));
            return null;
        }).when(admission).execute(any());

        helper.runInRequestContextDeferred(routingContext, () -> {
            VertxSecurityHelper.watchDisconnect(routingContext, callContext);
            helper.executeLongPoll(routingContext, () -> workRan.set(true));
        });

        when(response.closed()).thenReturn(true);
        when(response.ended()).thenReturn(false);
        endHandler.get().handle(null);
        closeHandler.get().handle(null);

        assertEquals(1, cancelCalls.get(), "the abort-time end notification still delivers disconnect");
        verify(admission, times(1)).recordObservedDisconnect();
        verify(requestContext, never()).destroy(contextState);

        acceptedWorker.get().run();

        assertEquals(false, workRan.get(), "a disconnected poll does not enter the worker body");
        verify(requestContext, times(1)).destroy(contextState);
    }

    @Test
    void aDisconnectBeforeTheBlockingWrapperEntrySkipsAuthenticationAndDispatch() {
        when(response.closed()).thenReturn(true);
        AtomicBoolean dispatched = new AtomicBoolean();

        helper.runInRequestContextDeferred(routingContext, () -> dispatched.set(true));

        assertEquals(false, dispatched.get(), "a closed response never reaches authentication or dispatch");
        verify(requestContext, times(0)).activate();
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

    @Test
    void disconnectBeforeWorkerInstallsItsWaitCallbackIsRemembered() {
        callContext.setEventConsumerCancelCallback(null);
        callContext.invokeEventConsumerCancelCallback();
        callContext.setEventConsumerCancelCallback(cancelCalls::incrementAndGet);

        assertEquals(1, cancelCalls.get());
    }

    @Test
    void aRejectedSubmissionReleasesTheWorkerContextRetainExactlyOnce() {
        doThrow(new RejectedExecutionException("full")).when(admission).execute(any());

        org.junit.jupiter.api.Assertions.assertThrows(RejectedExecutionException.class,
                () -> helper.runInRequestContextDeferred(routingContext,
                        () -> helper.executeLongPoll(routingContext, () -> { })));

        verify(admission, times(1)).execute(any());
        verify(requestContext, times(1)).destroy(contextState);
    }

    @Test
    void contextCaptureFailureDoesNotRetainOrSubmitAWorker() {
        when(threadContext.contextualRunnable(any())).thenThrow(new IllegalStateException("capture failed"));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> helper.runInRequestContextDeferred(routingContext,
                        () -> helper.executeLongPoll(routingContext, () -> { })));

        verify(admission, times(0)).execute(any());
        verify(requestContext, times(1)).destroy(contextState);
    }

    @Test
    void acceptedPollContextInstallationFailureCompletesResponseAndReleasesOwnership() {
        AtomicReference<Runnable> accepted = new AtomicReference<>();
        AtomicBoolean failedOutsideContextWrapper = new AtomicBoolean();
        org.mockito.stubbing.Answer<Runnable> contextInstallFailure = invocation -> () -> {
            throw new IllegalStateException("context installation failed");
        };
        when(threadContext.contextualRunnable(any())).thenAnswer(contextInstallFailure);
        doAnswer(inv -> {
            accepted.set(inv.getArgument(0));
            return null;
        }).when(admission).execute(any());

        helper.runInRequestContextDeferred(routingContext, () -> helper.executeLongPoll(routingContext, () -> { }, failure -> {
            failedOutsideContextWrapper.set(true);
            VertxSecurityHelper.completeLongPollOnRequestContext(routingContext, response::end);
        }));
        accepted.get().run();

        assertEquals(true, failedOutsideContextWrapper.get());
        verify(response, times(1)).end();
        verify(requestContext, times(1)).destroy(contextState);
    }

    @Test
    void disconnectedPollDoesNotCompleteAResponseAfterWorkerExit() {
        AtomicReference<Runnable> accepted = new AtomicReference<>();
        doAnswer(inv -> {
            accepted.set(inv.getArgument(0));
            return null;
        }).when(admission).execute(any());

        helper.runInRequestContextDeferred(routingContext, () -> helper.executeLongPoll(routingContext, () -> {
            VertxSecurityHelper.watchDisconnect(routingContext, callContext);
            closeHandler.get().handle(null);
            VertxSecurityHelper.completeLongPollOnRequestContext(routingContext, response::end);
        }));
        accepted.get().run();

        assertEquals(1, cancelCalls.get());
        verify(response, times(0)).end();
        verify(requestContext, times(1)).destroy(contextState);
    }

    @Test
    void missingRequestVertxContextFailsBeforeAdmissionAndStillDestroysTheContext() {
        vertxStatic.when(Vertx::currentContext).thenReturn(null);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> helper.runInRequestContextDeferred(routingContext,
                        () -> helper.executeLongPoll(routingContext, () -> { })));

        verify(admission, times(0)).execute(any());
        verify(requestContext, times(1)).destroy(contextState);
    }

}
