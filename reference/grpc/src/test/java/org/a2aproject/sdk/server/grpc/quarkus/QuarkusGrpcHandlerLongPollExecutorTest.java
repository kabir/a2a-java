package org.a2aproject.sdk.server.grpc.quarkus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;

import io.grpc.Attributes;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCall.Listener;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import io.quarkus.arc.Arc;
import io.quarkus.arc.InjectableContext;
import io.quarkus.arc.ManagedContext;
import io.quarkus.arc.runtime.context.ArcContextProvider;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.context.SmallRyeContextManager;
import io.smallrye.context.impl.DefaultValues;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import io.vertx.core.Vertx;
import org.a2aproject.sdk.grpc.A2AServiceGrpc;
import org.a2aproject.sdk.grpc.GetTaskRequest;
import org.a2aproject.sdk.grpc.Task;
import org.a2aproject.sdk.server.FixedInstance;
import org.a2aproject.sdk.server.common.quarkus.ReferenceLongPollAdmission;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.eclipse.microprofile.context.ThreadContext;
import org.eclipse.microprofile.context.spi.ThreadContextController;
import org.eclipse.microprofile.context.spi.ThreadContextProvider;
import org.eclipse.microprofile.context.spi.ThreadContextSnapshot;
import org.junit.jupiter.api.Test;

/**
 * P4-T09 (T08 review carry-over): a direct test of {@link QuarkusGrpcHandler#getLongPollExecutor()}. A long-poll read
 * leaves the thread the gRPC call arrived on, so the worker that runs it must carry the CDI request context of the
 * call. The handler is built by hand (as {@link QuarkusGrpcHandlerLazyResolutionTest} does) with the container's real
 * {@link ThreadContext}, so no gRPC call, security interceptor or agent is involved.
 */
@QuarkusTest
class QuarkusGrpcHandlerLongPollExecutorTest {

    /** A request-scoped bean: a value written in the caller's request context is only visible in that same context. */
    @RequestScoped
    public static class CallMarker {
        private static final AtomicInteger DESTRUCTIONS = new AtomicInteger();
        private volatile String value = "unset";
        private Runnable onDestroy = () -> { };

        public String value() {
            return value;
        }

        public void value(String newValue) {
            this.value = newValue;
        }

        public void onDestroy(Runnable observer) {
            onDestroy = observer;
        }

        @PreDestroy
        void destroy() {
            onDestroy.run();
            DESTRUCTIONS.incrementAndGet();
        }
    }

    @Inject
    ThreadContext threadContext;

    @Inject
    CallMarker marker;

    @Inject
    ReferenceLongPollAdmission admission;

    @Inject
    Vertx vertx;

    @Test
    void theLongPollReadRunsOnAWorkerThreadInTheRequestContextOfTheCaller() throws Exception {
        QuarkusGrpcHandler handler = new QuarkusGrpcHandler(FixedInstance.empty(), FixedInstance.empty(), null,
                FixedInstance.empty(), Runnable::run, null);
        handler.threadContext = threadContext;
        handler.referenceLongPollAdmission = admission;
        ManagedContext requestContext = Arc.container().requestContext();
        boolean activatedHere = !requestContext.isActive();
        if (activatedHere) {
            requestContext.activate();
        }
        try {
            String callerValue = "call-" + UUID.randomUUID();
            marker.value(callerValue);

            Observation onLongPollExecutor = runOn(handler.getLongPollExecutor());
            assertNotSame(Thread.currentThread(), onLongPollExecutor.thread(),
                    "the long-poll read must not run on the caller's thread");
            assertEquals(callerValue, onLongPollExecutor.markerValue(),
                    "the worker must run in the request context of the call, not in none or another");
            assertTrue(awaitAdmission(0, 5000), "the lane permit is released after worker exit");

            // Control: the bare worker pool does not carry the context, so the assertion above can fail.
            Observation onBareWorkerPool = runOn(Infrastructure.getDefaultWorkerPool());
            assertEquals("inactive", onBareWorkerPool.markerValue(),
                    "without the ThreadContext wrapper the worker has no request context");
        } finally {
            if (activatedHere) {
                requestContext.terminate();
            }
        }
    }

    @Test
    void failedContextCaptureReleasesTheRequestLeaseBeforeLaneSubmission() {
        ThreadContext failingContext = contextualizer(command -> {
            throw new IllegalStateException("context capture failed");
        });
        QuarkusGrpcHandler handler = handler(failingContext);
        AtomicBoolean commandRan = new AtomicBoolean();

        assertThrows(IllegalStateException.class, () -> handler.getLongPollExecutor().execute(() -> commandRan.set(true)));

        assertFalse(commandRan.get());
        assertEquals(0, admission.admittedCount(), "capture failure happens before acquiring a lane permit");
    }

    @Test
    void failedContextInstallationReleasesTheRequestLeaseAndAdmissionPermit() throws Exception {
        CountDownLatch installationFailed = new CountDownLatch(1);
        ThreadContext failingContext = contextualizer(command -> () -> {
            installationFailed.countDown();
            throw new IllegalStateException("context installation failed");
        });
        QuarkusGrpcHandler handler = handler(failingContext);
        AtomicBoolean commandRan = new AtomicBoolean();

        handler.getLongPollExecutor().execute(() -> commandRan.set(true));

        assertTrue(installationFailed.await(5, TimeUnit.SECONDS));
        assertTrue(awaitAdmission(0, 5000), "context installation failure unwinds the admitted lane task");
        assertFalse(commandRan.get(), "the command does not run when propagated context installation fails");
    }

    @Test
    void managedContextInstallationFailureClosesOneLeasedCallAndReleasesItsWorkerReference() throws Exception {
        int destructionsBefore = CallMarker.DESTRUCTIONS.get();
        AtomicInteger handlerInvocations = new AtomicInteger();
        RecordingServerCall call = new RecordingServerCall();
        ProviderProbe provider = new ProviderProbe(true, false);
        ManagedExecutor executor = provider.newExecutor();
        Listener<GetTaskRequest> listener = leasedListener(call, executor, provider, handlerInvocations);
        try {
            onVertx(listener::onHalfClose);
            assertTrue(call.awaitClosed(5, TimeUnit.SECONDS), "provider installation failure closes the connected call");
            assertEquals(Status.Code.INTERNAL, call.status().getCode());
            assertTrue(call.status().getDescription().contains("provider install"));
            assertEquals(0, handlerInvocations.get(), "failed installation never enters the SDK callback");
            onVertx(listener::onComplete);

            assertTrue(awaitDestructions(destructionsBefore + 1, 5000),
                    "the leased Arc state is destroyed after terminal delivery");
            assertEquals(new CleanupObservation(false, 1, 0), provider.cleanup.get());
            assertEquals(1, call.closeCount.get(), "the failure produces one terminal response");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void successfulManagedInvocationReleasesItsLeaseAfterProviderRestoration() throws Exception {
        assertManagedRestoration(false);
    }

    @Test
    void managedContextRestorationFailureClosesOneLeasedCallAndReleasesItsWorkerReference() throws Exception {
        assertManagedRestoration(true);
    }

    private void assertManagedRestoration(boolean failRestoration) throws Exception {
        int destructionsBefore = CallMarker.DESTRUCTIONS.get();
        AtomicInteger handlerInvocations = new AtomicInteger();
        RecordingServerCall call = new RecordingServerCall();
        ProviderProbe provider = new ProviderProbe(false, failRestoration);
        ManagedExecutor executor = provider.newExecutor();
        Listener<GetTaskRequest> listener = leasedListener(call, executor, provider, handlerInvocations);
        try {
            onVertx(listener::onHalfClose);
            assertTrue(provider.restorationEntered.await(5, TimeUnit.SECONDS), "the provider reached restoration");
            assertEquals(1, handlerInvocations.get(), "the installed context carries the leased call marker");
            onVertx(listener::onComplete);
            assertEquals(destructionsBefore, CallMarker.DESTRUCTIONS.get(),
                    "terminal delivery retains the lease during provider restoration");

            provider.restore.countDown();
            assertTrue(awaitDestructions(destructionsBefore + 1, 5000), "the worker releases the lease after restoration");
            assertEquals(new CleanupObservation(false, 1, 1), provider.cleanup.get(),
                    "lease cleanup runs outside provider context after the only restoration");
            if (failRestoration) {
                assertEquals(Status.Code.INTERNAL, call.status().getCode());
                assertTrue(call.status().getDescription().contains("provider restore"));
            }
            assertEquals(failRestoration ? 1 : 0, call.closeCount.get());
        } finally {
            provider.restore.countDown();
            executor.shutdownNow();
        }
    }

    private QuarkusGrpcHandler handler(ThreadContext contextualizer) {
        QuarkusGrpcHandler handler = new QuarkusGrpcHandler(FixedInstance.empty(), FixedInstance.empty(), null,
                FixedInstance.empty(), Runnable::run, null);
        handler.threadContext = contextualizer;
        handler.referenceLongPollAdmission = admission;
        return handler;
    }

    private ThreadContext contextualizer(java.util.function.Function<Runnable, Runnable> wrapperFactory) {
        return (ThreadContext) Proxy.newProxyInstance(ThreadContext.class.getClassLoader(),
                new Class<?>[] {ThreadContext.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("contextualRunnable") && arguments != null
                            && arguments.length == 1 && arguments[0] instanceof Runnable runnable) {
                        return wrapperFactory.apply(runnable);
                    }
                    throw new UnsupportedOperationException(method.toString());
                });
    }

    private boolean awaitAdmission(int expected, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (admission.admittedCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        return admission.admittedCount() == expected;
    }

    private Observation runOn(Executor executor) throws Exception {
        CompletableFuture<Observation> seen = new CompletableFuture<>();
        AtomicReference<Thread> worker = new AtomicReference<>();
        executor.execute(() -> {
            worker.set(Thread.currentThread());
            try {
                seen.complete(new Observation(worker.get(),
                        Arc.container().requestContext().isActive() ? marker.value() : "inactive"));
            } catch (Throwable failure) {
                seen.completeExceptionally(failure);
            }
        });
        return seen.get(10, TimeUnit.SECONDS);
    }

    private record Observation(Thread thread, String markerValue) {
    }

    private Listener<GetTaskRequest> leasedListener(RecordingServerCall call,
            ManagedExecutor executor, ProviderProbe provider, AtomicInteger handlerInvocations) throws Exception {
        BlockingOffloadInterceptor offload = new BlockingOffloadInterceptor(executor);
        offload.handoffObserver = new GrpcWorkerHandoffObserver();
        GrpcTerminalCallbackInterceptor terminal = new GrpcTerminalCallbackInterceptor();
        GrpcRequestContextLeaseInterceptor owner = new GrpcRequestContextLeaseInterceptor();
        ServerCallHandler<GetTaskRequest, Task> service = (ignoredCall, ignoredHeaders) -> {
            marker.value("leased-call-marker");
            marker.onDestroy(provider::recordCleanup);
            return new Listener<>() {
                @Override
                public void onHalfClose() {
                    if (!"leased-call-marker".equals(marker.value()) || !provider.isActive()) {
                        throw new AssertionError("the managed handoff lost the leased CDI or probe context");
                    }
                    handlerInvocations.incrementAndGet();
                }
            };
        };
        return onVertx(() -> owner.interceptCall(call, new Metadata(), (activeCall, headers) ->
                terminal.interceptCall(activeCall, headers,
                        (terminalCall, terminalHeaders) -> offload.interceptCall(terminalCall, terminalHeaders, service))));
    }

    private void onVertx(Runnable action) throws Exception {
        onVertx(() -> {
            action.run();
            return null;
        });
    }

    private <T> T onVertx(Callable<T> action) throws Exception {
        CompletableFuture<T> result = new CompletableFuture<>();
        vertx.runOnContext(ignored -> {
            ManagedContext requestContext = Arc.container().requestContext();
            InjectableContext.ContextState previousState = null;
            if (requestContext.isActive()) {
                previousState = requestContext.getState();
                requestContext.deactivate();
            }
            try {
                result.complete(action.call());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            } finally {
                if (previousState != null) {
                    requestContext.activate(previousState);
                }
            }
        });
        return result.get(10, TimeUnit.SECONDS);
    }

    private boolean awaitDestructions(int expected, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (CallMarker.DESTRUCTIONS.get() != expected && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        return CallMarker.DESTRUCTIONS.get() == expected;
    }

    private record CleanupObservation(boolean contextActive, int installs, int restores) {
    }

    /** The reviewer's SmallRye provider probe, with the actual Arc snapshot for the leased call. */
    private static final class ProviderProbe implements ThreadContextProvider {
        private final ArcContextProvider arc = new ArcContextProvider();
        private final ThreadLocal<Boolean> active = new ThreadLocal<>();
        private final AtomicInteger installs = new AtomicInteger();
        private final AtomicInteger restores = new AtomicInteger();
        private final CountDownLatch restorationEntered = new CountDownLatch(1);
        private final CountDownLatch restore = new CountDownLatch(1);
        private final AtomicReference<CleanupObservation> cleanup = new AtomicReference<>();
        private final boolean failInstallation;
        private final boolean failRestoration;

        private ProviderProbe(boolean failInstallation, boolean failRestoration) {
            this.failInstallation = failInstallation;
            this.failRestoration = failRestoration;
        }

        ManagedExecutor newExecutor() {
            SmallRyeContextManager manager = new SmallRyeContextManager.Builder()
                    .withDefaultValues(DefaultValues.empty())
                    .withThreadContextProviders(this)
                    .build();
            return manager.newManagedExecutorBuilder().propagated(getThreadContextType()).withNewExecutorService().build();
        }

        @Override
        public String getThreadContextType() {
            return "review-probe";
        }

        @Override
        public ThreadContextSnapshot currentContext(Map<String, String> properties) {
            ThreadContextSnapshot snapshot = arc.currentContext(properties);
            return () -> {
                installs.incrementAndGet();
                if (failInstallation) {
                    throw new IllegalStateException("provider install");
                }
                ThreadContextController installed = snapshot.begin();
                active.set(true);
                return () -> {
                    restorationEntered.countDown();
                    try {
                        if (!restore.await(10, TimeUnit.SECONDS)) {
                            throw new AssertionError("timed out waiting to restore provider context");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    } finally {
                        installed.endContext();
                        active.remove();
                        restores.incrementAndGet();
                    }
                    if (failRestoration) {
                        throw new IllegalStateException("provider restore");
                    }
                };
            };
        }

        @Override
        public ThreadContextSnapshot clearedContext(Map<String, String> properties) {
            throw new AssertionError("expected the probe context to propagate");
        }

        boolean isActive() {
            return Boolean.TRUE.equals(active.get());
        }

        void recordCleanup() {
            cleanup.set(new CleanupObservation(isActive(), installs.get(), restores.get()));
        }
    }

    private static final class RecordingServerCall extends ServerCall<GetTaskRequest, Task> {
        private final AtomicInteger closeCount = new AtomicInteger();
        private final AtomicReference<Status> status = new AtomicReference<>();
        private final CountDownLatch closed = new CountDownLatch(1);

        @Override
        public void request(int numMessages) {
        }

        @Override
        public void sendHeaders(Metadata headers) {
        }

        @Override
        public void sendMessage(Task message) {
        }

        @Override
        public void close(Status status, Metadata trailers) {
            this.status.set(status);
            closeCount.incrementAndGet();
            closed.countDown();
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public MethodDescriptor<GetTaskRequest, Task> getMethodDescriptor() {
            return A2AServiceGrpc.getGetTaskMethod();
        }

        @Override
        public Attributes getAttributes() {
            return Attributes.EMPTY;
        }

        Status status() {
            return status.get();
        }

        boolean awaitClosed(long timeout, TimeUnit unit) throws InterruptedException {
            return closed.await(timeout, unit);
        }
    }
}
