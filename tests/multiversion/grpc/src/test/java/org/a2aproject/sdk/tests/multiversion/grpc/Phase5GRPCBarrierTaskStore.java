package org.a2aproject.sdk.tests.multiversion.grpc;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.Priority;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import io.quarkus.arc.Arc;
import io.quarkus.arc.InjectableContext;
import io.quarkus.arc.InjectableContext.ContextState;
import io.quarkus.security.identity.SecurityIdentity;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.config.A2AConfigProvider;
import org.a2aproject.sdk.server.tasks.InMemoryWebhookDispatchGate;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.jspecify.annotations.Nullable;

/** Initial-authority-read barrier for authenticated gRPC cancellation regression coverage. */
@Alternative
@Priority(1)
@ApplicationScoped
public class Phase5GRPCBarrierTaskStore extends InMemoryTaskStore {

    @Inject
    public Phase5GRPCBarrierTaskStore(@Any Instance<TaskAuthorizationProvider> authorizationProviderInstance,
            InMemoryWebhookDispatchGate webhookDispatchGate, A2AConfigProvider configProvider) {
        super(authorizationProviderInstance, webhookDispatchGate, configProvider);
    }

    @Inject
    Instance<Phase5GRPCPollRequestContext> requestContext;

    static final AtomicInteger DESTRUCTIONS = new AtomicInteger();
    private static final AtomicReference<ReadContext> BEFORE_READ = new AtomicReference<>();
    private static final AtomicReference<ReadContext> AFTER_READ = new AtomicReference<>();
    private volatile @Nullable String blockedTaskId;
    private volatile @Nullable String observedTaskId;
    private volatile CountDownLatch readEntered = new CountDownLatch(0);
    private volatile CountDownLatch readRelease = new CountDownLatch(0);
    private volatile CountDownLatch readExited = new CountDownLatch(0);
    private final AtomicReference<Boolean> contextPreserved = new AtomicReference<>(false);

    public void blockNextSnapshot(String taskId) {
        blockedTaskId = taskId;
        observedTaskId = taskId;
        readEntered = new CountDownLatch(1);
        readRelease = new CountDownLatch(1);
        readExited = new CountDownLatch(1);
        contextPreserved.set(false);
        BEFORE_READ.set(null);
        AFTER_READ.set(null);
    }

    public void observeNextSnapshot(String taskId) {
        observedTaskId = taskId;
        BEFORE_READ.set(null);
        AFTER_READ.set(null);
    }

    public void observeCallRequestContext() {
        requestContext.get().recordCallState();
    }

    @Override
    public @Nullable TaskSnapshot readSnapshot(String taskId) {
        boolean blocked = taskId.equals(blockedTaskId);
        boolean observe = blocked || taskId.equals(observedTaskId);
        if (!observe) {
            return super.readSnapshot(taskId);
        }
        if (blocked) {
            blockedTaskId = null;
        }
        observedTaskId = null;
        Phase5GRPCPollRequestContext request = requestContext.get();
        request.recordBeforeRead();
        BEFORE_READ.set(request.snapshot());
        if (blocked) {
            readEntered.countDown();
        }
        try {
            if (blocked) {
                readRelease.await();
            }
            TaskSnapshot snapshot = super.readSnapshot(taskId);
            request.recordAfterRead();
            AFTER_READ.set(request.snapshot());
            contextPreserved.set(request.readContextWasPreserved());
            return snapshot;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return super.readSnapshot(taskId);
        } finally {
            if (blocked) {
                readExited.countDown();
            }
        }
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

    public static @Nullable ReadContext beforeRead() {
        return BEFORE_READ.get();
    }

    public static @Nullable ReadContext afterRead() {
        return AFTER_READ.get();
    }

    static void resetProbe() {
        DESTRUCTIONS.set(0);
        BEFORE_READ.set(null);
        AFTER_READ.set(null);
    }

    record ReadContext(ContextState state, Object marker, String principal, boolean active) {
    }
}

@RequestScoped
class Phase5GRPCPollRequestContext {
    @Inject
    SecurityIdentity identity;

    private final Object marker = new Object();
    private @Nullable ContextState callState;
    private @Nullable ContextState stateBeforeRead;
    private @Nullable ContextState stateAfterRead;
    private String principalBeforeRead = "not-read";
    private String principalAfterRead = "not-read";
    private boolean activeBeforeRead;
    private boolean activeAfterRead;
    private boolean recordedAfterRead;

    void recordCallState() {
        callState = Arc.container().requestContext().getState();
    }

    void recordBeforeRead() {
        var requestContext = Arc.container().requestContext();
        activeBeforeRead = requestContext.isActive();
        stateBeforeRead = requestContext.getState();
        principalBeforeRead = identity.getPrincipal().getName();
    }

    void recordAfterRead() {
        var requestContext = Arc.container().requestContext();
        activeAfterRead = requestContext.isActive();
        stateAfterRead = requestContext.getState();
        principalAfterRead = identity.getPrincipal().getName();
        recordedAfterRead = true;
    }

    boolean readContextWasPreserved() {
        return activeBeforeRead && activeAfterRead && callState == stateBeforeRead && stateBeforeRead == stateAfterRead
                && principalBeforeRead.equals(principalAfterRead);
    }

    Phase5GRPCBarrierTaskStore.ReadContext snapshot() {
        if (recordedAfterRead) {
            return new Phase5GRPCBarrierTaskStore.ReadContext(java.util.Objects.requireNonNull(stateAfterRead), marker, principalAfterRead,
                    activeAfterRead);
        }
        return new Phase5GRPCBarrierTaskStore.ReadContext(java.util.Objects.requireNonNull(stateBeforeRead), marker,
                principalBeforeRead, activeBeforeRead);
    }

    @PreDestroy
    void destroy() {
        Phase5GRPCBarrierTaskStore.DESTRUCTIONS.incrementAndGet();
    }
}
