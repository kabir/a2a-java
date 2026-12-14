package org.a2aproject.sdk.server.command;

import java.time.Duration;

import org.a2aproject.sdk.util.Assert;

/**
 * Finite, validated limits for the cluster live-command lane. The outbound (ingress) wait budget
 * and the inbound (owner) receive lane are separate permit budgets so an ingress swarm cannot
 * consume the receiving lane. Initial experimental reference settings: 16 live/command blocking
 * operations each way and a finite command cache.
 */
public record LiveCommandLimits(int outboundPermits, int receivePermits, int cacheCapacity,
        Duration commandBudget) {

    public static final LiveCommandLimits DEFAULTS = new LiveCommandLimits(16, 16, 128,
            Duration.ofSeconds(30));

    public LiveCommandLimits {
        Assert.checkNotNullParam("commandBudget", commandBudget);
        if (outboundPermits <= 0 || receivePermits <= 0 || cacheCapacity <= 0) {
            throw new IllegalArgumentException("live-command permits and cache capacity must be positive");
        }
        if (commandBudget.isZero() || commandBudget.isNegative()) {
            throw new IllegalArgumentException("live-command budget must be positive");
        }
    }
}
