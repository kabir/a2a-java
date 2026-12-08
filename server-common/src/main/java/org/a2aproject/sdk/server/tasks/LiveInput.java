package org.a2aproject.sdk.server.tasks;

import org.a2aproject.sdk.util.Assert;

/** A normalized input whose acceptance and task-generation range are already authoritative. */
public record LiveInput(PendingTaskInput input, String commandId, BatchRange batchRange) {

    public LiveInput {
        Assert.checkNotNullParam("input", input);
        Assert.checkNotNullParam("commandId", commandId);
        Assert.checkNotNullParam("batchRange", batchRange);
        if (commandId.isBlank()) {
            throw new IllegalArgumentException("commandId must not be blank");
        }
        if (!input.admission().authorized()) {
            throw new IllegalArgumentException("live input must be authorized before delivery");
        }
    }

    /** Inclusive protocol-generation range assigned to this committed input batch. */
    public record BatchRange(long firstGeneration, long lastGeneration) {
        public BatchRange {
            if (firstGeneration <= 0 || lastGeneration < firstGeneration) {
                throw new IllegalArgumentException("batch range must be positive and ordered");
            }
        }
    }
}
