package org.a2aproject.sdk.server.agentexecution;

import java.util.Optional;
import java.util.concurrent.CompletionStage;

import org.a2aproject.sdk.server.tasks.LiveInput;

/** Executor-facing, single-consumer read side of a task's live-input mailbox. */
public interface LiveInputSession {

    /** Stable task identity bound to this execution. */
    String taskId();

    /**
     * Reads the next committed input in owner-admission order. A session permits one outstanding read.
     * An empty result means admission has stopped and all committed inputs have been drained.
     */
    CompletionStage<Optional<LiveInput>> read();

    /** Marks executor initialization complete and opens the owner-side admission gate. */
    void markReady();

    /** Completes when the executor marks this session ready; fails if it is abandoned first. */
    CompletionStage<Void> readiness();

    /** Stops new reservations while allowing already committed inputs to drain. */
    void stopAccepting();

    /** Whether this session currently accepts new owner-side reservations. */
    boolean isAccepting();
}
