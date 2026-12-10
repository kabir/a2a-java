package org.a2aproject.sdk.server.tasks;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicBoolean;

/** Test-only access to the in-memory store's injectable clock constructor. */
public final class InMemoryTaskStoreTestSupport {
    private InMemoryTaskStoreTestSupport() {
    }

    public static InMemoryTaskStore withClock(Clock clock) {
        return new InMemoryTaskStore(clock, true);
    }

    public static FaultInjectingStore withUnknownAfterReplacement(Clock clock) {
        return new FaultInjectingStore(clock, new FaultState());
    }

    public static FaultInjectingStore withUnknownBeforeReplacement(Clock clock) {
        return new FaultInjectingStore(clock, new FaultState());
    }

    public static final class FaultInjectingStore extends InMemoryTaskStore {
        private final FaultState faultState;

        private FaultInjectingStore(Clock clock, FaultState faultState) {
            super((point, taskId, proposed) -> {
                if (point == CommitFaultPoint.AFTER_REPLACEMENT
                        && faultState.failAfter.compareAndSet(true, false)) {
                    throw new IllegalStateException("injected lost storage acknowledgement after replacement");
                }
                if (point == CommitFaultPoint.BEFORE_REPLACEMENT
                        && faultState.failBefore.compareAndSet(true, false)) {
                    throw new IllegalStateException("injected unknown outcome before replacement");
                }
            }, clock, true);
            this.faultState = faultState;
        }

        public void failAfterNextReplacement() {
            faultState.failAfter.set(true);
        }

        public void failBeforeNextReplacement() {
            faultState.failBefore.set(true);
        }
    }

    private static final class FaultState {
        private final AtomicBoolean failBefore = new AtomicBoolean();
        private final AtomicBoolean failAfter = new AtomicBoolean();
    }
}
