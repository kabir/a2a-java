package org.a2aproject.sdk.server.grpc.quarkus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import org.a2aproject.sdk.server.FixedInstance;
import org.eclipse.microprofile.context.ThreadContext;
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
        private volatile String value = "unset";

        public String value() {
            return value;
        }

        public void value(String newValue) {
            this.value = newValue;
        }
    }

    @Inject
    ThreadContext threadContext;

    @Inject
    CallMarker marker;

    @Test
    void theLongPollReadRunsOnAWorkerThreadInTheRequestContextOfTheCaller() throws Exception {
        QuarkusGrpcHandler handler = new QuarkusGrpcHandler(FixedInstance.empty(), FixedInstance.empty(), null,
                FixedInstance.empty(), Runnable::run, null);
        handler.threadContext = threadContext;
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
}
