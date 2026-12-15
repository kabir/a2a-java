package org.a2aproject.sdk.tests.multiversion.jsonrpc;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ClientProxy;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.common.quarkus.ReferenceHttpPollCall;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.InMemoryWebhookDispatchGate;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.a2aproject.sdk.spec.Task;
import org.jspecify.annotations.Nullable;

/** Test-only authority read barrier for proving JSON-RPC admission and request-context lifetime. */
@Alternative
@Priority(1)
@ApplicationScoped
public class Phase5JSONRPCBarrierTaskStore extends InMemoryTaskStore {

    @Inject
    public Phase5JSONRPCBarrierTaskStore(@Any Instance<TaskAuthorizationProvider> authorizationProviderInstance,
            InMemoryWebhookDispatchGate webhookDispatchGate) {
        // The dispatcher must see the same webhook lanes as the store.
        super(authorizationProviderInstance, webhookDispatchGate);
    }

    @Inject
    Instance<Phase5JSONRPCRequestContext> requestContext;

    private volatile @Nullable String blockedTaskId;
    private volatile CountDownLatch readEntered = new CountDownLatch(0);
    private volatile CountDownLatch readRelease = new CountDownLatch(0);
    private volatile CountDownLatch readExited = new CountDownLatch(0);
    private final AtomicReference<Boolean> contextPreserved = new AtomicReference<>(false);
    private final AtomicReference<Phase5JSONRPCRequestContext.Observation> blockedCall = new AtomicReference<>();
    private final AtomicReference<Phase5JSONRPCRequestContext.Observation> serializationCall = new AtomicReference<>();
    private final AtomicReference<Boolean> disconnectObserved = new AtomicReference<>(false);
    private volatile @Nullable String serializationFailureTaskId;

    public void failSerializationForTask(String taskId) {
        serializationFailureTaskId = taskId;
        serializationCall.set(null);
    }

    public void blockNextSnapshot(String taskId) {
        blockedTaskId = taskId;
        readEntered = new CountDownLatch(1);
        readRelease = new CountDownLatch(1);
        readExited = new CountDownLatch(1);
        contextPreserved.set(false);
        blockedCall.set(null);
        disconnectObserved.set(false);
    }

    void captureCallContext(ServerCallContext context) {
        if (Arc.container().requestContext().isActive()) {
            requestContext.get().captureCallContext(context);
        }
    }

    @Override
    public @Nullable TaskSnapshot readSnapshot(String taskId) {
        Phase5JSONRPCRequestContext currentRequest = Arc.container().requestContext().isActive()
                ? requestContext.get() : null;
        if (currentRequest != null) {
            currentRequest.recordSnapshotRead();
        }
        if (taskId.equals(blockedTaskId)) {
            blockedTaskId = null;
            if (currentRequest == null) {
                throw new IllegalStateException("blocked HTTP poll read has no active request context");
            }
            blockedCall.set(currentRequest.observation());
            Object marker = currentRequest.marker();
            readEntered.countDown();
            try {
                readRelease.await();
                contextPreserved.set(currentRequest.marker() == marker);
                disconnectObserved.set(currentRequest.wasDisconnected());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                readExited.countDown();
            }
        }
        TaskSnapshot snapshot = super.readSnapshot(taskId);
        if (snapshot != null && taskId.equals(serializationFailureTaskId)) {
            if (currentRequest == null) {
                throw new IllegalStateException("serialization failure fixture has no active request context");
            }
            serializationFailureTaskId = null;
            serializationCall.set(currentRequest.observation());
            @SuppressWarnings({"unchecked", "rawtypes"})
            Map<String, Object> malformedMetadata = (Map) Map.of("nested", Map.of(1, "not-a-string-key"));
            Task malformed = Task.builder(snapshot.task())
                    .metadata(malformedMetadata).build();
            return new TaskSnapshot(malformed, snapshot.revision());
        }
        return snapshot;
    }

    public boolean awaitBlockedRead(long timeout, TimeUnit unit) throws InterruptedException {
        return readEntered.await(timeout, unit);
    }

    public void releaseBlockedRead() {
        readRelease.countDown();
    }

    public boolean awaitReadExit(long timeout, TimeUnit unit) throws InterruptedException {
        return readExited.await(timeout, unit);
    }

    public boolean contextWasPreserved() {
        return contextPreserved.get();
    }

    public boolean blockedCallDisconnected() {
        return blockedCall.get() != null && blockedCall.get().pollCall().wasDisconnected();
    }

    public boolean blockedCallCancelled() {
        return blockedCall.get() != null && blockedCall.get().callContext().isEventConsumerCancelled();
    }

    public boolean disconnectWasObservedAtReadExit() {
        return disconnectObserved.get();
    }

    public int blockedCallDestructions() {
        return blockedCall.get() == null ? 0 : blockedCall.get().destructions().get();
    }

    public int blockedCallSnapshotReads() {
        return blockedCall.get() == null ? 0 : blockedCall.get().snapshotReads().get();
    }

    public int serializationCallDestructions() {
        Phase5JSONRPCRequestContext.Observation observation = serializationCall.get();
        return observation == null ? 0 : observation.destructions().get();
    }

    public boolean awaitSerializationCallDestruction(long timeout, TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        Phase5JSONRPCRequestContext.Observation observation = serializationCall.get();
        while ((observation == null || observation.destructions().get() != 1) && System.nanoTime() < deadline) {
            Thread.sleep(5);
            observation = serializationCall.get();
        }
        return observation != null && observation.destructions().get() == 1;
    }
}

@jakarta.enterprise.context.RequestScoped
class Phase5JSONRPCRequestContext {
    private final Object marker = new Object();
    private final AtomicInteger snapshotReads = new AtomicInteger();
    private final AtomicInteger destructions = new AtomicInteger();
    private @Nullable ServerCallContext callContext;

    record Observation(AtomicInteger snapshotReads, AtomicInteger destructions, ReferenceHttpPollCall pollCall,
            ServerCallContext callContext) {
    }

    @Inject
    Instance<ReferenceHttpPollCall> pollCall;

    Object marker() {
        return marker;
    }

    ReferenceHttpPollCall callEvidence() {
        return pollCall.get();
    }

    void captureCallContext(ServerCallContext context) {
        callContext = context;
    }

    Observation observation() {
        // Unwrap while this worker owns the request context; the test thread has another context.
        return new Observation(snapshotReads, destructions, ClientProxy.unwrap(pollCall.get()),
                java.util.Objects.requireNonNull(callContext, "request handler must capture the call context"));
    }

    void recordSnapshotRead() {
        snapshotReads.incrementAndGet();
    }

    int snapshotReads() {
        return snapshotReads.get();
    }

    boolean wasDisconnected() {
        return callEvidence().wasDisconnected();
    }

    @PreDestroy
    void destroy() {
        destructions.incrementAndGet();
    }
}
