package org.a2aproject.sdk.server.common.quarkus;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ClientProxy;
import io.quarkus.arc.InjectableContext;
import io.quarkus.arc.ManagedContext;
import io.quarkus.security.identity.CurrentIdentityAssociation;
import io.quarkus.vertx.http.runtime.security.ChallengeData;
import io.quarkus.vertx.http.runtime.security.HttpAuthenticator;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.ext.web.RoutingContext;
import org.a2aproject.sdk.server.ServerCallContext;
import org.eclipse.microprofile.context.ThreadContext;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * CDI helper for integrating Quarkus security with Vert.x Web routes.
 *
 * <p>When using {@code @Observes Router} to register Vert.x routes (instead of Quarkus Reactive Routes),
 * the standard Quarkus HTTP authentication flow is bypassed. This helper provides utilities to manually
 * trigger authentication and activate the CDI request context so that {@code @Authenticated} interceptors
 * work correctly.
 *
 * <h2>Background</h2>
 * <p>Quarkus Reactive Routes (using {@code @Route}) automatically:
 * <ul>
 *   <li>Trigger HTTP authentication mechanisms (Basic, OAuth, etc.)</li>
 *   <li>Activate the CDI request context</li>
 *   <li>Populate {@code CurrentIdentityAssociation} with the authenticated identity</li>
 * </ul>
 *
 * <p>However, when using {@code @Observes Router} to register raw Vert.x Web routes, none of this happens
 * automatically. This helper bridges the gap by:
 * <ul>
 *   <li>Triggering authentication via {@link HttpAuthenticator}</li>
 *   <li>Activating the CDI request context</li>
 *   <li>Populating {@code CurrentIdentityAssociation} with the authenticated identity</li>
 *   <li>Executing {@code @Authenticated} methods within the active context</li>
 * </ul>
 *
 * <h2>Usage Pattern</h2>
 * <pre>{@code
 * @Inject VertxSecurityHelper securityHelper;
 *
 * void setupRoutes(@Observes Router router) {
 *     router.post("/api/endpoint")
 *         .blockingHandler(ctx -> {
 *             try {
 *                 // Authenticate and execute within request context
 *                 securityHelper.runInRequestContext(ctx, () -> {
 *                     myAuthenticatedMethod(); // Has @Authenticated annotation
 *                 });
 *             } catch (UnauthorizedException | ForbiddenException e) {
 *                 securityHelper.handleAuthError(ctx, e);
 *             } catch (Exception e) {
 *                 VertxSecurityHelper.handleGenericError(ctx);
 *             }
 *         });
 * }
 * }</pre>
 *
 * @see HttpAuthenticator
 * @see CurrentIdentityAssociation
 */
@Singleton
public final class VertxSecurityHelper {

    private static final Logger LOGGER = LoggerFactory.getLogger(VertxSecurityHelper.class);

    /** Routing-context key of the disconnect hook that {@link #watchDisconnect} installs. */
    private static final String DISCONNECT_HOOK_KEY = VertxSecurityHelper.class.getName() + ".disconnectHook";
    private static final String DEFERRED_CONTEXT_KEY = VertxSecurityHelper.class.getName() + ".deferredContext";
    private static final String RESPONSE_LIFECYCLE_KEY = VertxSecurityHelper.class.getName() + ".responseLifecycle";

    @Inject
    Instance<HttpAuthenticator> httpAuthenticator;

    @Inject
    Instance<CurrentIdentityAssociation> currentIdentityAssociation;

    @Inject
    Instance<ReferenceLongPollAdmission> referenceLongPollAdmissions;

    @Inject
    Instance<ThreadContext> threadContexts;

    @Inject
    Instance<ReferenceHttpPollCall> referenceHttpPollCalls;

    public VertxSecurityHelper() {
        // CDI-managed constructor
    }

    /**
     * Authenticates the request and executes a task within an active CDI request context.
     *
     * <p>This method performs the full authentication and context setup flow required for
     * Vert.x Web routes registered via {@code @Observes Router}:
     * <ol>
     *   <li>Triggers HTTP authentication via {@link HttpAuthenticator#attemptAuthentication}</li>
     *   <li>Activates the CDI request context if needed</li>
     *   <li>Sets the authenticated identity in {@link CurrentIdentityAssociation}</li>
     *   <li>Executes the task (which may call {@code @Authenticated} methods)</li>
     *   <li>Terminates the request context if it was activated by this method</li>
     * </ol>
     *
     * <p><b>Thread Safety:</b> This must be called on a Vert.x worker thread (e.g., from a
     * {@code blockingHandler}), not the event loop thread. The authentication call blocks
     * the worker thread using {@code await().indefinitely()}, which is safe on worker threads
     * but would block the event loop on event loop threads.
     *
     * <p><b>Context cleanup:</b> Unlike {@link #runInRequestContextDeferred}, this method calls
     * {@code terminate()} immediately in the {@code finally} block, so there is no need to register
     * {@code endHandler}/{@code closeHandler} callbacks — the context and its beans are destroyed
     * before this method returns. Use this for non-streaming requests where the task runs synchronously
     * on the calling thread.
     *
     * @param ctx the Vert.x routing context containing the HTTP request
     * @param task the code to execute within the authenticated request context
     * @throws io.quarkus.security.UnauthorizedException if authentication fails
     * @throws io.quarkus.security.ForbiddenException if authorization fails
     * @throws RuntimeException if the task throws an exception
     * @see #runInRequestContextDeferred(RoutingContext, Runnable)
     */
    public void runInRequestContext(RoutingContext ctx, Runnable task) {
        if (Context.isOnEventLoopThread()) {
            throw new IllegalStateException(
                    "Cannot perform blocking authentication on event loop thread. Use blockingHandler().");
        }
        ManagedContext requestContext = Arc.container().requestContext();
        boolean wasActive = requestContext.isActive();
        if (!wasActive) {
            requestContext.activate();
        }
        try {
            if (!httpAuthenticator.isUnsatisfied()) {
                var identity = httpAuthenticator.get().attemptAuthentication(ctx).await().indefinitely();
                currentIdentityAssociation.get().setIdentity(identity);
            }
            task.run();
        } finally {
            if (!wasActive) {
                requestContext.terminate();
            }
        }
    }

    /**
     * Authenticates the request and executes a task, deferring CDI context destruction to the HTTP
     * response lifecycle.
     *
     * <p>Unlike {@link #runInRequestContext}, this method does <b>not</b> terminate the CDI request
     * context when the task completes. Instead, it:
     * <ol>
     *   <li>Activates the CDI request context (or captures the existing active state)</li>
     *   <li>Triggers HTTP authentication</li>
     *   <li>Executes the task</li>
     *   <li><b>Deactivates</b> the context on the calling thread (without destroying beans) — this
     *       prevents any external lifecycle manager (e.g. Quarkus's request filter) from calling
     *       {@code terminate()} and destroying beans while the agent thread is still running</li>
     *   <li>Destroys the context state when the HTTP response ends or the connection closes</li>
     * </ol>
     *
     * <p>This is required for streaming (SSE) requests where the task dispatches work to a background
     * thread (via {@code CompletableFuture.runAsync} with a {@code ManagedExecutor}) and returns
     * immediately. The {@code ManagedExecutor} captures the CDI context at submit time and propagates
     * it to the agent thread via {@link AsyncManagedExecutorProducer} — but only if the context
     * hasn't been destroyed yet. By deactivating (not destroying) in the finally block and deferring
     * destruction to the response lifecycle, the agent thread can access all {@code @RequestScoped}
     * beans (including OIDC token credentials for token propagation).
     *
     * <p>When the CDI context is already active (e.g. activated by a Quarkus request filter), this
     * method takes ownership of its destruction lifecycle to ensure it is not prematurely terminated
     * when the blocking handler thread returns. The context is destroyed by the SSE response
     * {@code endHandler} / {@code closeHandler} instead.
     *
     * <p>This method is also safe for non-streaming requests: {@code response.end()} is called
     * synchronously inside the task, and the {@code endHandler} fires the cleanup shortly after.
     *
     * @param ctx the Vert.x routing context containing the HTTP request
     * @param task the code to execute within the authenticated request context
     * @throws io.quarkus.security.UnauthorizedException if authentication fails
     * @throws io.quarkus.security.ForbiddenException if authorization fails
     * @throws RuntimeException if the task throws an exception
     * @see #runInRequestContext(RoutingContext, Runnable)
     * @see AsyncManagedExecutorProducer
     */
    public void runInRequestContextDeferred(RoutingContext ctx, Runnable task) {
        if (Context.isOnEventLoopThread()) {
            throw new IllegalStateException(
                    "Cannot perform blocking authentication on event loop thread. Use blockingHandler().");
        }
        ResponseLifecycle lifecycle = installDeferredResponseLifecycle(ctx);
        if (ctx.response().ended()) {
            lifecycle.markEnded();
            ctx.remove(RESPONSE_LIFECYCLE_KEY);
            return;
        }
        if (ctx.response().closed()) {
            lifecycle.markClosed();
            ctx.remove(RESPONSE_LIFECYCLE_KEY);
            return;
        }
        ManagedContext requestContext = Arc.container().requestContext();
        // If already active, capture the existing state; otherwise activate a fresh context.
        // Either way we take ownership of destruction — deactivate() in finally prevents any
        // external manager (Quarkus request filter) from calling terminate() and destroying beans
        // while the ManagedExecutor agent thread is still running. Actual destruction is deferred
        // to the SSE response endHandler / closeHandler.
        InjectableContext.ContextState state = requestContext.isActive()
                ? requestContext.getState()
                : requestContext.activate();

        ReferenceHttpPollCall callEvidence = referenceHttpPollCalls == null || referenceHttpPollCalls.isUnsatisfied()
                ? null : ClientProxy.unwrap(referenceHttpPollCalls.get());
        DeferredRequestContext deferredContext = new DeferredRequestContext(requestContext, state, callEvidence,
                Vertx.currentContext(), () -> {
                    ctx.remove(DEFERRED_CONTEXT_KEY);
                    ctx.remove(RESPONSE_LIFECYCLE_KEY);
                });
        ctx.put(DEFERRED_CONTEXT_KEY, deferredContext);
        Runnable cleanup = deferredContext::finish;
        lifecycle.attach(() -> {
            try {
                deferredContext.disconnect();
                deferredContext.markCallDisconnected();
                fireDisconnect(ctx);
            } finally {
                if (referenceLongPollAdmissions != null && !referenceLongPollAdmissions.isUnsatisfied()) {
                    referenceLongPollAdmissions.get().recordObservedDisconnect();
                }
                cleanup.run();
            }
        }, cleanup);

        try {
            if (lifecycle.isClosed() || lifecycle.isEnded() || ctx.response().closed() || ctx.response().ended()) {
                if (ctx.response().ended()) {
                    lifecycle.markEnded();
                } else {
                    lifecycle.markClosed();
                }
                cleanup.run();
            } else if (!httpAuthenticator.isUnsatisfied()) {
                var identity = httpAuthenticator.get().attemptAuthentication(ctx).await().indefinitely();
                currentIdentityAssociation.get().setIdentity(identity);
            }
            if (!lifecycle.isClosed() && !lifecycle.isEnded() && !ctx.response().closed() && !ctx.response().ended()) {
                task.run();
            }
        } catch (Throwable t) {
            // Destroy bean instances immediately on error. The subsequent deactivate() in the
            // finally block is still needed to detach the (now-empty) context from the worker
            // thread. destroy(state) only destroys beans — it does not deactivate the context.
            cleanup.run();
            throw t;
        } finally {
            // Deactivate on the calling thread so that Arc's terminate() (called by any external
            // lifecycle manager when this thread returns) sees isActive() == false and skips its
            // own destroy(). Destruction is handled exclusively by the cleanup registered above.
            requestContext.deactivate();
            deferredContext.releaseSubmitter();
        }
    }

    /** Installs response close ownership before a blocking route is dispatched when the route can do so. */
    public ResponseLifecycle installDeferredResponseLifecycle(RoutingContext ctx) {
        Object existing = ctx.get(RESPONSE_LIFECYCLE_KEY);
        if (existing instanceof ResponseLifecycle lifecycle) {
            // A blocking route can replace response handlers during dispatch; reassert this owner on worker entry,
            // then reconcile states Vert.x does not replay to a later handler registration.
            installResponseLifecycleHandlers(ctx, lifecycle);
            return lifecycle;
        }
        ResponseLifecycle lifecycle = new ResponseLifecycle();
        ctx.put(RESPONSE_LIFECYCLE_KEY, lifecycle);
        installResponseLifecycleHandlers(ctx, lifecycle);
        return lifecycle;
    }

    private static void installResponseLifecycleHandlers(RoutingContext ctx, ResponseLifecycle lifecycle) {
        ctx.response().closeHandler(ignored -> lifecycle.close(ctx.response().ended()));
        ctx.response().endHandler(ignored -> lifecycle.end(ctx.response().closed(), ctx.response().ended()));
        reconcileResponseLifecycle(ctx, lifecycle);
    }

    private static void reconcileResponseLifecycle(RoutingContext ctx, ResponseLifecycle lifecycle) {
        if (ctx.response().ended()) {
            lifecycle.markEnded();
        } else if (ctx.response().closed()) {
            lifecycle.markClosed();
        }
    }

    /**
     * Submits a validated guarded GetTask to the shared reference poll lane. The request context is retained
     * independently of the HTTP response so disconnect cleanup cannot destroy it while the worker is exiting.
     */
    public void executeLongPoll(RoutingContext ctx, Runnable task) {
        executeLongPoll(ctx, task, failure -> {
            LOGGER.error("Context failed while running guarded long poll", failure);
            if (!completeLongPollOnRequestContext(ctx, () -> {
                if (!ctx.response().ended() && !ctx.response().closed()) {
                    ctx.response().setStatusCode(500).end();
                }
            })) {
                if (!ctx.response().ended() && !ctx.response().closed()) {
                    ctx.response().setStatusCode(500).end();
                }
            }
        });
    }

    public void executeLongPoll(RoutingContext ctx, Runnable task, java.util.function.Consumer<Throwable> contextFailure) {
        Object value = ctx.get(DEFERRED_CONTEXT_KEY);
        if (!(value instanceof DeferredRequestContext deferredContext)) {
            throw new IllegalStateException("Guarded reference polls require deferred request-context ownership");
        }
        if (deferredContext.requestVertxContext == null) {
            throw new IllegalStateException("Guarded reference poll has no captured request Vert.x context");
        }
        Runnable release = deferredContext.retain();
        CountDownLatch startGate = new CountDownLatch(1);
        try {
            Runnable contextualWorker = task;
            if (threadContexts != null && !threadContexts.isUnsatisfied()) {
                contextualWorker = threadContexts.get().contextualRunnable(task);
            }
            Runnable worker = contextualWorker;
            referenceLongPollAdmissions.get().execute(() -> {
                try {
                    startGate.await();
                    if (!deferredContext.beginWorker()) {
                        return;
                    }
                    worker.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Throwable failure) {
                    contextFailure.accept(failure);
                } finally {
                    release.run();
                }
            });
            deferredContext.commitSubmission();
            startGate.countDown();
        } catch (RuntimeException | Error failure) {
            startGate.countDown();
            release.run();
            throw failure;
        }
    }

    /** Completes an admitted response on the Vert.x context captured before worker submission. */
    public static boolean completeLongPollOnRequestContext(RoutingContext ctx, Runnable completion) {
        Object value = ctx.get(DEFERRED_CONTEXT_KEY);
        if (value instanceof DeferredRequestContext deferredContext) {
            return deferredContext.completeOnRequestContext(completion);
        }
        return false;
    }

    /** True when this request is owned by the deferred route wrapper. */
    public static boolean hasDeferredRequestContext(RoutingContext ctx) {
        return ctx.get(DEFERRED_CONTEXT_KEY) instanceof DeferredRequestContext;
    }

    public static final class ResponseLifecycle {
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean ended = new AtomicBoolean();
        private final AtomicBoolean closeActionRun = new AtomicBoolean();
        private volatile @Nullable Runnable closeAction;
        private volatile @Nullable Runnable endAction;

        private void attach(Runnable closeAction, Runnable endAction) {
            this.closeAction = closeAction;
            this.endAction = endAction;
            if (ended.get()) {
                runEndAction();
            } else if (closed.get()) {
                runCloseAction();
            }
        }

        private void close(boolean responseEnded) {
            if (responseEnded) {
                markEnded();
                return;
            }
            markClosed();
        }

        private void end(boolean responseClosed, boolean responseEnded) {
            if (responseEnded) {
                markEnded();
            } else if (responseClosed) {
                markClosed();
            } else {
                // Vert.x end notifications normally mean the response completed. A close notification
                // that arrives first is distinguished by responseClosed above.
                markEnded();
            }
        }

        private void markClosed() {
            closed.set(true);
            if (!ended.get()) {
                runCloseAction();
            }
        }

        private void markEnded() {
            ended.set(true);
            runEndAction();
        }

        private boolean isClosed() {
            return closed.get();
        }

        private boolean isEnded() {
            return ended.get();
        }

        private void runEndAction() {
            Runnable action = endAction;
            if (action != null) {
                action.run();
            }
        }

        private void runCloseAction() {
            Runnable action = closeAction;
            if (action != null && !ended.get() && closeActionRun.compareAndSet(false, true) && !ended.get()) {
                action.run();
            }
        }
    }

    private static final class DeferredRequestContext {
        private final ManagedContext context;
        private final InjectableContext.ContextState state;
        private final @Nullable ReferenceHttpPollCall callEvidence;
        private final Runnable onDestroyed;
        private final AtomicInteger retainedWorkers = new AtomicInteger();
        private final AtomicInteger retainedSubmitters = new AtomicInteger(1);
        private final AtomicBoolean responseFinished = new AtomicBoolean();
        private final AtomicBoolean destroyed = new AtomicBoolean();
        private final AtomicBoolean disconnected = new AtomicBoolean();
        private final AtomicBoolean handedOff = new AtomicBoolean();
        private final AtomicBoolean responseScheduled = new AtomicBoolean();
        private final @Nullable Context requestVertxContext;

        private DeferredRequestContext(ManagedContext context, InjectableContext.ContextState state,
                @Nullable ReferenceHttpPollCall callEvidence,
                @Nullable Context requestVertxContext, Runnable onDestroyed) {
            this.context = context;
            this.state = state;
            this.callEvidence = callEvidence;
            this.requestVertxContext = requestVertxContext;
            this.onDestroyed = onDestroyed;
        }

        private Runnable retain() {
            synchronized (this) {
            if (responseFinished.get()) {
                throw new IllegalStateException("HTTP response finished before poll admission");
            }
            retainedWorkers.incrementAndGet();
            AtomicBoolean released = new AtomicBoolean();
            return () -> {
                if (released.compareAndSet(false, true)) {
                    release();
                }
            };
            }
        }

        private synchronized void commitSubmission() {
            handedOff.set(true);
        }

        private synchronized boolean disconnected() {
            return disconnected.get();
        }

        private synchronized boolean beginWorker() {
            return handedOff.get() && !disconnected.get() && !responseFinished.get();
        }

        private synchronized void disconnect() {
            disconnected.set(true);
        }

        private void markCallDisconnected() {
            if (callEvidence != null) {
                callEvidence.markDisconnected();
            }
        }

        private synchronized boolean completeOnRequestContext(Runnable completion) {
            Context requestContext = requestVertxContext;
            if (requestContext == null) {
                return false;
            }
            if (disconnected.get() || responseFinished.get() || !responseScheduled.compareAndSet(false, true)) {
                return true;
            }
            requestContext.runOnContext(ignored -> {
                synchronized (DeferredRequestContext.this) {
                    if (disconnected.get() || responseFinished.get()) {
                        return;
                    }
                }
                completion.run();
            });
            return true;
        }

        private void releaseSubmitter() {
            if (retainedSubmitters.decrementAndGet() == 0) {
                destroyIfFinished();
            }
        }

        private void release() {
            retainedWorkers.decrementAndGet();
            destroyIfFinished();
        }

        private void finish() {
            responseFinished.set(true);
            destroyIfFinished();
        }

        private void destroyIfFinished() {
            if (responseFinished.get() && retainedWorkers.get() == 0 && retainedSubmitters.get() == 0
                    && destroyed.compareAndSet(false, true)) {
                try {
                    context.destroy(state);
                } finally {
                    onDestroyed.run();
                }
            }
        }
    }

    /**
     * Handles authentication or authorization errors by sending the appropriate HTTP error response.
     *
     * <p>This should be called when catching {@code UnauthorizedException} or {@code ForbiddenException}
     * thrown by {@code @Authenticated} interceptors or authentication mechanisms.
     *
     * <ul>
     *   <li>{@code ForbiddenException} → HTTP 403 Forbidden</li>
     *   <li>All other auth errors → delegates to {@link HttpAuthenticator#getChallenge} to obtain
     *       the correct {@code WWW-Authenticate} header for the configured auth mechanism
     *       (Basic, Bearer, etc.) and sends HTTP 401 with the challenge header</li>
     * </ul>
     *
     * @param ctx the routing context
     * @param e the authentication or authorization exception
     */
    public void handleAuthError(RoutingContext ctx, Exception e) {
        if (!ctx.response().ended()) {
            if (e instanceof io.quarkus.security.ForbiddenException) {
                ctx.response()
                    .setStatusCode(403)
                    .end();
            } else {
                int status = 401;
                if (!httpAuthenticator.isUnsatisfied()) {
                    ChallengeData challenge = httpAuthenticator.get().getChallenge(ctx).await().indefinitely();
                    if (challenge != null) {
                        status = challenge.status;
                        for(Map.Entry<CharSequence, String> header : challenge.getHeaders().entrySet()) {
                            ctx.response().putHeader(header.getKey(), header.getValue());
                        }
                    }
                }
                ctx.response()
                    .setStatusCode(status)
                    .end();
            }
        }
    }

    /**
     * Routes a client disconnect of a non-streaming request to the call context's event-consumer cancel
     * callback ({@link ServerCallContext#invokeEventConsumerCancelCallback()}), the way
     * {@link SseResponseWriter} does for SSE. This releases a blocked GetTask long-poll waiter.
     *
     * <p>Register it before the handler call starts, on a request that runs through
     * {@link #runInRequestContextDeferred}. The returned action disarms the watch and must run when the
     * handler call ends, so a later close cannot reach a callback that belongs to a finished call.
     * The hook runs at most once. A disconnect that happens before the watch is registered is not
     * delivered; the waiter then ends at its own deadline.
     *
     * @param ctx the routing context of the request
     * @param callContext the call context passed to the handler
     * @return the action that removes the watch
     */
    public static Runnable watchDisconnect(RoutingContext ctx, ServerCallContext callContext) {
        AtomicBoolean armed = new AtomicBoolean(true);
        Runnable hook = () -> {
            if (armed.compareAndSet(true, false)) {
                callContext.invokeEventConsumerCancelCallback();
            }
        };
        ctx.put(DISCONNECT_HOOK_KEY, hook);
        Object owner = ctx.get(DEFERRED_CONTEXT_KEY);
        if (owner instanceof DeferredRequestContext deferredContext && deferredContext.disconnected()) {
            hook.run();
        }
        return () -> {
            armed.set(false);
            ctx.remove(DISCONNECT_HOOK_KEY);
        };
    }

    /**
     * Like {@link #watchDisconnect}, for a unary request that did <b>not</b> run through
     * {@link #runInRequestContextDeferred} (for example the REST routes that use
     * {@link #runInRequestContext}). Nothing else owns the response close handler there, so this installs
     * one that delivers the disconnect to the watch. Do not use it on a request already wrapped by
     * {@code runInRequestContextDeferred}: that would replace its cleanup handler.
     *
     * @param ctx the routing context of the request
     * @param callContext the call context passed to the handler
     * @return the action that removes the watch
     */
    public static Runnable watchUnaryDisconnect(RoutingContext ctx, ServerCallContext callContext) {
        Runnable disarm = watchDisconnect(ctx, callContext);
        ctx.response().closeHandler(v -> fireDisconnect(ctx));
        return disarm;
    }

    /** Installs a unary disconnect watch without replacing a deferred request-context cleanup handler. */
    public static Runnable watchUnaryRequestDisconnect(RoutingContext ctx, ServerCallContext callContext) {
        return ctx.get(DEFERRED_CONTEXT_KEY) instanceof DeferredRequestContext
                ? watchDisconnect(ctx, callContext)
                : watchUnaryDisconnect(ctx, callContext);
    }

    /**
     * Runs the watch registered with {@link #watchDisconnect}, if any. Called by the response close
     * handler; never throws.
     *
     * @param ctx the routing context of the request
     */
    public static void fireDisconnect(RoutingContext ctx) {
        Object hook = ctx.get(DISCONNECT_HOOK_KEY);
        if (hook instanceof Runnable runnable) {
            try {
                runnable.run();
            } catch (RuntimeException e) {
                LOGGER.warn("Client disconnect hook failed", e);
            }
        }
    }

    /**
     * Handles generic errors by sending a 500 Internal Server Error response.
     *
     * @param ctx the routing context
     */
    public static void handleGenericError(RoutingContext ctx) {
        if (!ctx.response().ended()) {
            ctx.response()
                .setStatusCode(500)
                .end("Internal Server Error");
        }
    }

}
