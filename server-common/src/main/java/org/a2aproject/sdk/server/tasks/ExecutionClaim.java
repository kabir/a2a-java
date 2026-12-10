package org.a2aproject.sdk.server.tasks;

import java.time.Instant;
import java.util.Objects;

/** Exact process-local execution ownership token. */
public record ExecutionClaim(String taskId, String owner, Mode mode, long epoch, Instant expiresAt) {
    public ExecutionClaim {
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(expiresAt, "expiresAt");
        if (epoch <= 0) {
            throw new IllegalArgumentException("epoch must be positive");
        }
    }

    public enum Mode {
        ORDINARY,
        LIVE,
        RECOVERY
    }
}
