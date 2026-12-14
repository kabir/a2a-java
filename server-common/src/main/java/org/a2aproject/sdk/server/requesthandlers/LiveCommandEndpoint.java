package org.a2aproject.sdk.server.requesthandlers;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.a2aproject.sdk.server.command.LiveCommand;
import org.a2aproject.sdk.server.command.LiveCommandClock;
import org.a2aproject.sdk.server.command.LiveCommandLimits;
import org.a2aproject.sdk.server.command.LiveCommandReply;
import org.a2aproject.sdk.server.command.LiveCommandReply.RejectionReason;
import org.a2aproject.sdk.server.tasks.TaskMutationOutcomeUnknownException;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.jspecify.annotations.Nullable;

/**
 * The owner-side receive lane for cluster live commands: immutable-expiry admission before cache
 * admission, the bounded duplicate cache, a receive permit budget independent from outbound
 * forwarding, and reply classification. The actual owner-side reauthorization, exact owner/epoch
 * check and fenced acceptance are supplied by {@link DefaultRequestHandler} through
 * {@link OwnerAcceptance}.
 */
final class LiveCommandEndpoint {

    private final LiveCommandClock clock;
    private final LiveCommandLimits limits;
    private final LiveCommandCache cache;
    private final Semaphore receivePermits;
    private final Semaphore outboundPermits;

    /** Runs the owner-side acceptance for one admitted command; throws only definitive rejections. */
    interface OwnerAcceptance {

        LiveCommandReply accept(LiveCommand command) throws A2AError;
    }

    LiveCommandEndpoint(LiveCommandClock clock, LiveCommandLimits limits) {
        this.clock = Objects.requireNonNull(clock);
        this.limits = Objects.requireNonNull(limits);
        this.cache = new LiveCommandCache(limits.cacheCapacity());
        this.receivePermits = new Semaphore(limits.receivePermits());
        this.outboundPermits = new Semaphore(limits.outboundPermits());
    }

    LiveCommandClock clock() {
        return clock;
    }

    long monotonicNanos() {
        return clock.monotonicNanos();
    }

    Duration commandBudget() {
        return limits.commandBudget();
    }

    /** Whether the command is still admissible: fails closed without clock health. */
    boolean admits(LiveCommand command) {
        return clock.isSynchronized()
                && clock.utcNow().plus(clock.uncertaintyBound()).isBefore(command.expiresAt());
    }

    boolean tryAcquireOutbound() {
        return outboundPermits.tryAcquire();
    }

    void releaseOutbound() {
        outboundPermits.release();
    }

    int cacheSize() {
        return cache.size();
    }

    /** Handles one inbound command from an authenticated sender node. */
    LiveCommandReply receive(String authenticatedSender, LiveCommand command, OwnerAcceptance acceptance) {
        Objects.requireNonNull(authenticatedSender);
        Objects.requireNonNull(command);
        Objects.requireNonNull(acceptance);
        if (authenticatedSender.isBlank()) {
            return LiveCommandReply.rejected(command, RejectionReason.UNSUPPORTED,
                    "the command sender is not authenticated");
        }
        if (!clock.isSynchronized()) {
            return LiveCommandReply.rejected(command, RejectionReason.CLOCK_UNSYNCHRONIZED,
                    "clock synchronization health is unavailable; admission fails closed");
        }
        Instant now = clock.utcNow();
        Duration skewBound = clock.uncertaintyBound();
        if (!now.plus(skewBound).isBefore(command.expiresAt())) {
            return LiveCommandReply.rejected(command, RejectionReason.EXPIRED,
                    "the command expired before admission");
        }
        LiveCommandCache.Admission admission = cache.admit(authenticatedSender, command, now, skewBound);
        if (admission instanceof LiveCommandCache.Admission.InvalidDuplicate) {
            return LiveCommandReply.rejected(command, RejectionReason.DUPLICATE_COMMAND_ID,
                    "the same command ID was already used with a different payload");
        }
        if (admission instanceof LiveCommandCache.Admission.Full) {
            return LiveCommandReply.rejected(command, RejectionReason.CAPACITY,
                    "the command retention budget is full");
        }
        if (admission instanceof LiveCommandCache.Admission.Observing) {
            LiveCommandReply reply = awaitObservation(command,
                    ((LiveCommandCache.Admission.Observing) admission).outcome());
            return reply != null ? reply
                    : LiveCommandReply.unknown(command, "the original execution is still in flight");
        }
        LiveCommandCache.Admission.Executing executing = (LiveCommandCache.Admission.Executing) admission;
        CompletableFuture<LiveCommandReply> outcome = executing.outcome();
        if (!receivePermits.tryAcquire()) {
            LiveCommandReply reply = LiveCommandReply.rejected(command, RejectionReason.CAPACITY,
                    "the live-command receive lane is full");
            outcome.complete(reply);
            return reply;
        }
        try {
            LiveCommandReply reply = acceptance.accept(command);
            outcome.complete(reply);
            return reply;
        } catch (TaskMutationOutcomeUnknownException unknown) {
            LiveCommandReply reply = LiveCommandReply.unknown(command,
                    "the owner could not establish the commit outcome: " + unknown.getMessage());
            outcome.complete(reply);
            return reply;
        } catch (A2AError rejection) {
            LiveCommandReply reply = LiveCommandReply.rejected(command, mapRejection(rejection),
                    rejection.getMessage());
            outcome.complete(reply);
            return reply;
        } catch (RuntimeException | Error failure) {
            // Never claim a rollback for an unexpected failure after admission: preserve uncertainty.
            LiveCommandReply reply = LiveCommandReply.unknown(command,
                    "the owner failed while handling the command: " + failure);
            outcome.complete(reply);
            return reply;
        } finally {
            receivePermits.release();
            cache.evictExpired(clock.utcNow(), clock.isSynchronized(), clock.uncertaintyBound());
        }
    }

    /** Waits for the original record at most until this command's own admission horizon. */
    private @Nullable LiveCommandReply awaitObservation(LiveCommand command,
            CompletableFuture<LiveCommandReply> observed) {
        Duration skewBound = clock.uncertaintyBound();
        Instant horizon = command.expiresAt().minus(skewBound);
        Duration remaining = Duration.between(clock.utcNow(), horizon);
        long nanos = remaining.isNegative() || remaining.isZero() ? 0 : remaining.toNanos();
        try {
            return nanos > 0 ? observed.get(nanos, TimeUnit.NANOSECONDS) : observed.getNow(null);
        } catch (java.util.concurrent.TimeoutException stillInFlight) {
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (java.util.concurrent.ExecutionException failed) {
            // The original execution failed unexpectedly; that record preserves its own uncertainty.
            return LiveCommandReply.unknown(command, "the original execution failed while being observed");
        }
    }

    private static RejectionReason mapRejection(A2AError rejection) {
        if (rejection instanceof TaskNotFoundError) {
            return RejectionReason.TASK_NOT_FOUND;
        }
        if (rejection instanceof InvalidParamsError) {
            return RejectionReason.INVALID_PARAMS;
        }
        if (rejection instanceof StaleLiveOwnerRejectedException) {
            return RejectionReason.STALE_OWNER;
        }
        if (rejection instanceof UnsupportedOperationError) {
            return RejectionReason.UNSUPPORTED;
        }
        return RejectionReason.INTERNAL;
    }
}
