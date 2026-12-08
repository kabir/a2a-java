package org.a2aproject.sdk.server.common.quarkus;

import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.enterprise.context.RequestScoped;

/** Per-request close evidence retained with a deferred reference HTTP poll context. */
@RequestScoped
public class ReferenceHttpPollCall {
    private final AtomicBoolean disconnected = new AtomicBoolean();

    void markDisconnected() {
        disconnected.set(true);
    }

    public boolean wasDisconnected() {
        return disconnected.get();
    }
}
