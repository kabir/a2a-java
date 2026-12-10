package org.a2aproject.sdk.server.requesthandlers;

import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

/** The first operation offered on a raw live exchange. */
public record LiveOpenParams(@Nullable ObserveTaskParams subscription, @Nullable SendInputParams input) {

    public LiveOpenParams {
        if ((subscription == null) == (input == null)) {
            throw new IllegalArgumentException("Exactly one subscription or input opener is required");
        }
    }

    public static LiveOpenParams subscribe(ObserveTaskParams params) {
        return new LiveOpenParams(Assert.checkNotNullParam("params", params), null);
    }

    public static LiveOpenParams input(SendInputParams params) {
        return new LiveOpenParams(null, Assert.checkNotNullParam("params", params));
    }
}
