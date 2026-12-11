package org.a2aproject.sdk.server.apps.common;

import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.concurrent.atomic.AtomicInteger;
import org.a2aproject.sdk.server.tasks.LiveInput;

/** Shared controls and bounded waits for public-client P5 live integration scenarios. */
public final class Phase5LiveScenarios {
    public static volatile boolean quietReplies;
    public static final AtomicInteger EXECUTIONS = new AtomicInteger();
    private static final java.util.concurrent.CopyOnWriteArrayList<LiveInput> DELIVERED_INPUTS =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private Phase5LiveScenarios() {
    }

    public static void reset() {
        quietReplies = true;
        EXECUTIONS.set(0);
        AgentExecutorProducer.PHASE5_LIVE_CONTEXT_VALUE.set(null);
        AgentExecutorProducer.PHASE5_LIVE_READY.set(false);
        AgentExecutorProducer.PHASE5_LIVE_INPUT_IDS.clear();
        DELIVERED_INPUTS.clear();
    }

    public static List<String> deliveredMessageIds() {
        return List.copyOf(AgentExecutorProducer.PHASE5_LIVE_INPUT_IDS);
    }

    public static List<LiveInput> deliveredInputs() {
        return List.copyOf(DELIVERED_INPUTS);
    }

    public static void recordDeliveredInput(LiveInput input) {
        DELIVERED_INPUTS.add(input);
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
