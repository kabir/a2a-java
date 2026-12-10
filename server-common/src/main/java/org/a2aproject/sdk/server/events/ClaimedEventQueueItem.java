package org.a2aproject.sdk.server.events;

import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.spec.Event;

/** Local mutating executor output carrying the exact claim that must authorize its commit. */
public final class ClaimedEventQueueItem implements EventQueueItem {
    private final Event event;
    private final ExecutionClaim claim;

    public ClaimedEventQueueItem(Event event, ExecutionClaim claim) {
        this.event = java.util.Objects.requireNonNull(event, "event");
        this.claim = java.util.Objects.requireNonNull(claim, "claim");
    }

    @Override
    public Event getEvent() {
        return event;
    }

    public ExecutionClaim claim() {
        return claim;
    }

    @Override
    public boolean isReplicated() {
        return false;
    }
}
