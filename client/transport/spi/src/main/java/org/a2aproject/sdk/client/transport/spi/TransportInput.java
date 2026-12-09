package org.a2aproject.sdk.client.transport.spi;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/** Dispatch and terminal evidence for one input on a {@link TransportLiveSession}. */
public final class TransportInput {
    public enum DispatchDecision {
        PENDING,
        PERMITTED,
        TASK_MISMATCH,
        GENERATION_TAINTED,
        DEADLINE_EXPIRED,
        CANCELLED,
        SESSION_CLOSED,
        INVALID
    }

    @FunctionalInterface
    public interface DispatchPermit {
        DispatchDecision acquire();
    }

    /** Runs the permit policy and records its decision before releasing any policy locks. */
    @FunctionalInterface
    public interface PreparedDispatchPermit {
        void acquire(DecisionRecorder recorder);
    }

    @FunctionalInterface
    public interface DecisionRecorder {
        /** Returns true if this call recorded the write permit. Call synchronously from the permit policy. */
        boolean record(DispatchDecision decision, @Nullable Throwable cause);
    }

    /** The recorded dispatch decision and, once terminal, the first result. */
    public record TerminalSnapshot(DispatchDecision dispatchDecision, @Nullable TransportInputResult result) {
        public TerminalSnapshot {
            Objects.requireNonNull(dispatchDecision, "dispatchDecision");
        }
    }

    private final String localId;
    private final PreparedDispatchPermit dispatchPermit;
    private final boolean requiresPreWritePermit;
    private final boolean prepared;
    private final CompletableFuture<TerminalSnapshot> recordedDecision = new CompletableFuture<>();
    private final CompletableFuture<TerminalSnapshot> recordedResult = new CompletableFuture<>();
    private final AtomicReference<TerminalSnapshot> state =
            new AtomicReference<>(new TerminalSnapshot(DispatchDecision.PENDING, null));
    private final AtomicBoolean permitAttempted = new AtomicBoolean();
    private @Nullable Runnable cancelAction;
    private volatile @Nullable CompletionStage<Boolean> authoritativeOutcome;
    private boolean cancellationRequested;

    private TransportInput(String localId, @Nullable Runnable cancelAction, PreparedDispatchPermit dispatchPermit,
            boolean requiresPreWritePermit, boolean prepared) {
        this.localId = Objects.requireNonNull(localId, "localId");
        this.cancelAction = cancelAction;
        this.dispatchPermit = Objects.requireNonNull(dispatchPermit, "dispatchPermit");
        this.requiresPreWritePermit = requiresPreWritePermit;
        this.prepared = prepared;
    }

    public static TransportInput create(String localId, Runnable cancelAction) {
        return new TransportInput(localId, Objects.requireNonNull(cancelAction, "cancelAction"),
                recorder -> recorder.record(DispatchDecision.PERMITTED, null), false, false);
    }

    public static TransportInput create(String localId, Runnable cancelAction, DispatchPermit dispatchPermit) {
        Objects.requireNonNull(dispatchPermit, "dispatchPermit");
        return new TransportInput(localId, Objects.requireNonNull(cancelAction, "cancelAction"),
                recorder -> recorder.record(dispatchPermit.acquire(), null), true, false);
    }

    /** Creates an input owned by client base before it invokes the transport. */
    public static TransportInput prepare(String localId, PreparedDispatchPermit dispatchPermit) {
        return new TransportInput(localId, null, dispatchPermit, true, true);
    }

    public String localId() {
        return localId;
    }

    /** Completes normally when bytes may have reached the peer, and exceptionally if dispatch is denied. */
    public CompletionStage<Void> dispatched() {
        return recordedDecision.<Void>thenApplyAsync(snapshot -> {
            if (snapshot.dispatchDecision() != DispatchDecision.PERMITTED) {
                TransportInputResult denial = Objects.requireNonNull(snapshot.result());
                throw new CompletionException(Objects.requireNonNullElseGet(denial.cause(),
                        () -> new IllegalStateException("Live input denied: " + snapshot.dispatchDecision())));
            }
            return null;
        }).minimalCompletionStage();
    }

    /** Completes with the recorded transport result or a local terminal classification. */
    public CompletionStage<TransportInputResult> result() {
        return recordedResult.thenApplyAsync(snapshot -> Objects.requireNonNull(snapshot.result()))
                .minimalCompletionStage();
    }

    /**
     * Associates the client-classified outcome with this transport input. A tracing wrapper can use it to end an
     * operation span only after the public client has resolved the input. The value is true only for COMMITTED.
     */
    public void setAuthoritativeOutcome(CompletionStage<Boolean> outcome) {
        Objects.requireNonNull(outcome, "outcome");
        if (authoritativeOutcome != null) {
            throw new IllegalStateException("The authoritative input outcome is already set");
        }
        authoritativeOutcome = outcome;
    }

    /** Returns the client-classified outcome, or null when this input was not created by client base. */
    public @Nullable CompletionStage<Boolean> authoritativeOutcome() {
        return authoritativeOutcome;
    }

    public CompletionStage<DispatchDecision> dispatchDecision() {
        return recordedDecision.thenApplyAsync(TerminalSnapshot::dispatchDecision).minimalCompletionStage();
    }

    /** Registers a nonblocking internal listener for the recorded dispatch decision. */
    public void whenDispatchRecorded(Consumer<TerminalSnapshot> observer) {
        recordedDecision.thenAccept(observer);
    }

    public DispatchDecision currentDispatchDecision() {
        return snapshot().dispatchDecision();
    }

    public @Nullable TransportInputResult currentResult() {
        return snapshot().result();
    }

    public TerminalSnapshot snapshot() {
        return Objects.requireNonNull(state.get());
    }

    /** Delivers recorded terminal facts to client policy independently of the consumer stage. */
    public void whenResultRecorded(Consumer<TerminalSnapshot> observer) {
        recordedResult.thenAcceptAsync(observer);
    }

    public TerminalSnapshot claimTerminalSnapshot() {
        return seal(DispatchDecision.INVALID, new IllegalStateException("Live input sealed"));
    }

    /** Settles unresolved dispatch and result together, or returns the result that won first. */
    public TerminalSnapshot seal(DispatchDecision denial, Throwable cause) {
        Objects.requireNonNull(denial, "denial");
        Objects.requireNonNull(cause, "cause");
        if (denial == DispatchDecision.PENDING || denial == DispatchDecision.PERMITTED) {
            throw new IllegalArgumentException("Expected a dispatch denial");
        }
        TerminalSnapshot recorded = tryRecordTerminal(denial, null, cause);
        return recorded != null ? recorded : snapshot();
    }

    /** The adapter calls this once immediately before writing. False forbids the write. */
    public boolean markDispatched() {
        DispatchDecision current = currentDispatchDecision();
        if (current != DispatchDecision.PENDING) {
            return !prepared && current == DispatchDecision.PERMITTED;
        }
        if (!permitAttempted.compareAndSet(false, true)) {
            return false;
        }
        try {
            dispatchPermit.acquire(this::recordDecision);
            if (currentDispatchDecision() == DispatchDecision.PENDING) {
                recordDecision(DispatchDecision.INVALID,
                        new IllegalStateException("Live input permit supplied no decision"));
            }
        } catch (RuntimeException failure) {
            recordDecision(DispatchDecision.INVALID, failure);
        }
        return currentDispatchDecision() == DispatchDecision.PERMITTED;
    }

    private boolean recordDecision(DispatchDecision decision, @Nullable Throwable cause) {
        Objects.requireNonNull(decision, "dispatch decision");
        if (decision == DispatchDecision.PENDING) {
            throw new IllegalArgumentException("Expected a final dispatch decision");
        }
        if (decision == DispatchDecision.PERMITTED) {
            TerminalSnapshot previous = snapshot();
            return previous.dispatchDecision() == DispatchDecision.PENDING
                    && record(previous, new TerminalSnapshot(decision, null));
        }
        // A policy denial only applies before dispatch, even if the recorder is called again.
        TerminalSnapshot previous = snapshot();
        if (previous.dispatchDecision() == DispatchDecision.PENDING) {
            Throwable reason = cause != null ? cause : new IllegalStateException("Live input denied: " + decision);
            record(previous, new TerminalSnapshot(decision, TransportInputResult.notSent(null, reason)));
        }
        return false;
    }

    public boolean wasDispatched() {
        return currentDispatchDecision() == DispatchDecision.PERMITTED;
    }

    public boolean complete(TransportInputResult value) {
        Objects.requireNonNull(value, "value");
        if (value.kind() == TransportInputResult.Kind.COMMITTED
                || value.kind() == TransportInputResult.Kind.REJECTED) {
            if (!wasDispatched() && (requiresPreWritePermit || !markDispatched())) {
                return false;
            }
        }
        return tryRecordTerminal(DispatchDecision.INVALID, value, null) != null;
    }

    public boolean fail(Throwable failure) {
        return tryRecordTerminal(DispatchDecision.INVALID, null, Objects.requireNonNull(failure, "failure")) != null;
    }

    private @Nullable TerminalSnapshot tryRecordTerminal(DispatchDecision denial, @Nullable TransportInputResult value,
            @Nullable Throwable cause) {
        while (true) {
            TerminalSnapshot previous = snapshot();
            if (previous.result() != null) {
                return null;
            }
            TerminalSnapshot next = terminal(previous, denial, value, cause);
            if (record(previous, next)) {
                return next;
            }
        }
    }

    private static TerminalSnapshot terminal(TerminalSnapshot previous, DispatchDecision denial,
            @Nullable TransportInputResult value, @Nullable Throwable cause) {
        DispatchDecision dispatch = previous.dispatchDecision();
        if (dispatch == DispatchDecision.PENDING) {
            dispatch = denial;
        }
        TransportInputResult terminal = value;
        if (terminal == null) {
            terminal = dispatch == DispatchDecision.PERMITTED
                    ? TransportInputResult.indeterminate(null, null, cause)
                    : TransportInputResult.notSent(null, cause);
        }
        return new TerminalSnapshot(dispatch, terminal);
    }

    private boolean record(TerminalSnapshot previous, TerminalSnapshot next) {
        if (!state.compareAndSet(previous, next)) {
            return false;
        }
        // Public stage views use asynchronous dependents; the client-internal dispatch listener
        // must only signal its reserved lane and must not block this recording operation.
        if (previous.dispatchDecision() == DispatchDecision.PENDING) {
            recordedDecision.complete(next);
        }
        if (next.result() != null) {
            recordedResult.complete(next);
        }
        return true;
    }

    /** Registers the adapter's operation-local cancellation hook on a prepared input. */
    public void onCancel(Runnable action) {
        Objects.requireNonNull(action, "action");
        boolean cancelled;
        synchronized (this) {
            if (!prepared || cancelAction != null) {
                throw new IllegalStateException("Live input already has a cancellation hook");
            }
            cancelAction = action;
            cancelled = cancellationRequested;
        }
        if (cancelled) {
            CompletableFuture.runAsync(action);
        }
    }

    /** Settles the local cancellation if needed, then requests cancellation of adapter work. */
    public void cancel() {
        seal(DispatchDecision.CANCELLED, new CancellationException("Live input cancelled"));
        Runnable action;
        synchronized (this) {
            if (cancellationRequested) {
                return;
            }
            cancellationRequested = true;
            action = cancelAction;
        }
        if (action != null) {
            CompletableFuture.runAsync(action);
        }
    }
}
