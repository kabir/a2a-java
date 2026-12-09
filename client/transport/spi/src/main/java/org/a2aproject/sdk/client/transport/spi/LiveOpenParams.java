package org.a2aproject.sdk.client.transport.spi;

import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.jspecify.annotations.Nullable;

/** Selects the single opener for a task-bound live exchange. This is local client routing metadata. */
public record LiveOpenParams(@Nullable SendInputParams input, @Nullable ObserveTaskParams subscription) {
    public LiveOpenParams {
        if ((input == null) == (subscription == null)) {
            throw new IllegalArgumentException("Exactly one live input or subscription opener is required");
        }
    }

    public static LiveOpenParams sendInput(SendInputParams input) {
        return new LiveOpenParams(java.util.Objects.requireNonNull(input, "input"), null);
    }

    public static LiveOpenParams subscribe(ObserveTaskParams subscription) {
        return new LiveOpenParams(null, java.util.Objects.requireNonNull(subscription, "subscription"));
    }
}
