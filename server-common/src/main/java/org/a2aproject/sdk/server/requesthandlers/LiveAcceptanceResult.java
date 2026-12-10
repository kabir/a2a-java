package org.a2aproject.sdk.server.requesthandlers;

import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.util.Assert;

/** The confirmed task state and committed input range accepted by a live owner. */
public record LiveAcceptanceResult(Task snapshot, LiveInput.BatchRange batchRange) {

    public LiveAcceptanceResult {
        Assert.checkNotNullParam("snapshot", snapshot);
        Assert.checkNotNullParam("batchRange", batchRange);
    }
}
