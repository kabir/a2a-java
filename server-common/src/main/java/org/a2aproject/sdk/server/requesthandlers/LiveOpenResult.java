package org.a2aproject.sdk.server.requesthandlers;

import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

/** Resolved identity and optional opening baseline established by a live exchange. */
public record LiveOpenResult(String taskId, @Nullable Task baseline, long generation,
        long firstGeneration, long lastGeneration) {

    public LiveOpenResult {
        Assert.checkNotNullParam("taskId", taskId);
        if (taskId.isBlank() || generation < 0 || firstGeneration < 0 || lastGeneration < firstGeneration
                || (firstGeneration == 0) != (lastGeneration == 0)) {
            throw new IllegalArgumentException("A live open result requires a task ID and non-negative generation");
        }
    }
}
