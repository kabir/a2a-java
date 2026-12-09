package org.a2aproject.sdk.client;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Local handle for one live input; cancelling its result view never cancels transport classification. */
public final class InputHandle {
    private final String localId;
    private final Runnable cancelAction;
    private final CompletableFuture<InputOutcome> result = new CompletableFuture<>();

    InputHandle(String localId, Runnable cancelAction) {
        this.localId = Objects.requireNonNull(localId, "localId");
        this.cancelAction = Objects.requireNonNull(cancelAction, "cancelAction");
    }

    public String localId() {
        return localId;
    }

    public CompletionStage<InputOutcome> result() {
        return result.thenApplyAsync(outcome -> outcome).minimalCompletionStage();
    }

    public void cancel() {
        cancelAction.run();
    }

    void complete(InputOutcome outcome) {
        result.complete(Objects.requireNonNull(outcome, "outcome"));
    }

    boolean isDone() {
        return result.isDone();
    }
}
