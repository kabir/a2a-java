package org.a2aproject.sdk.server.apps.common;

import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Shared controls and bounded waits for public-client P5 live integration scenarios. */
public final class Phase5LiveScenarios {
    public static volatile boolean quietReplies;
    private Phase5LiveScenarios() {
    }

    public static void reset() {
        quietReplies = true;
        AgentExecutorProducer.PHASE5_LIVE_CONTEXT_VALUE.set(null);
        AgentExecutorProducer.PHASE5_LIVE_READY.set(false);
        AgentExecutorProducer.PHASE5_LIVE_INPUT_IDS.clear();
    }

    public static List<String> deliveredMessageIds() {
        return List.copyOf(AgentExecutorProducer.PHASE5_LIVE_INPUT_IDS);
    }

    public static boolean await(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }
}
