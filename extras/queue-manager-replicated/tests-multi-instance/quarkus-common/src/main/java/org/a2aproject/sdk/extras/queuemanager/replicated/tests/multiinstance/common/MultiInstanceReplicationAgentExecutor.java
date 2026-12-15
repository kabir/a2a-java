package org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance.common;

import java.util.Optional;

import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveInputSession;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TextPart;

/**
 * Shared test agent executor for multi-instance replication tests.
 *
 * Behavior:
 * 1. Creates task in SUBMITTED state on first message
 * 2. Adds messages as artifacts on subsequent messages
 * 3. Completes task when message contains "close"
 * 4. Phase 3: a message containing {@code hold:<name>} first waits at the {@code executor} barrier, so a test can
 *    keep an execution in flight while the storage authority changes underneath it
 * 5. Phase 5 live fixture: {@link #executeLive} marks the live session ready, then delivers committed inputs from
 *    the session; a delivered message containing {@code hold:<name>} waits at the same executor barrier before
 *    the reply is emitted, so a test controls when the first webhook-eligible publication happens. Every
 *    delivered message is echoed as a live status message and traced as {@code live-delivered} evidence.
 */
public class MultiInstanceReplicationAgentExecutor implements LiveAgentExecutor {
    private static final String HOLD_PREFIX = "hold:";

    @Override
    public void execute(RequestContext context, AgentEmitter agentEmitter) throws A2AError {
        Task task = context.getTask();

        String text = textOf(context.getMessage());

        // Check if message contains "close" signal
        boolean shouldClose = text.toLowerCase().contains("close");

        int hold = text.indexOf(HOLD_PREFIX);
        if (hold >= 0) {
            String name = text.substring(hold + HOLD_PREFIX.length()).trim().split("\\s+")[0];
            ClusterInstrumentation.trace("executor-hold", name);
            ClusterInstrumentation.pass(ClusterInstrumentation.EXECUTOR, name);
            ClusterInstrumentation.trace("executor-emit", name);
        }

        if (shouldClose) {
            // Close the task
            agentEmitter.complete();
        } else if (task == null) {
            // First message - create task in SUBMITTED state
            agentEmitter.submit();
        } else {
            // Subsequent messages - add as artifact
            agentEmitter.addArtifact(context.getMessage().parts());
        }
    }

    @Override
    public void executeLive(RequestContext context, AgentEmitter agentEmitter, LiveInputSession session)
            throws A2AError {
        ClusterInstrumentation.trace("live-ready", "task=" + context.getTaskId());
        session.markReady();
        Optional<LiveInput> next;
        try {
            next = session.read().toCompletableFuture().join();
        } catch (RuntimeException failure) {
            // Session ended before the first input: the live exchange closes without executor output.
            ClusterInstrumentation.trace("live-session-ended", "task=" + context.getTaskId() + " "
                    + failure.getClass().getSimpleName());
            return;
        }
        while (next.isPresent()) {
            LiveInput delivered = next.orElseThrow();
            Message message = delivered.input().message();
            String text = message == null ? "" : textOf(message);
            ClusterInstrumentation.trace("live-delivered", "task=" + context.getTaskId()
                    + (message == null ? " artifact-only" : " message-id=" + message.messageId()));

            int hold = text.indexOf(HOLD_PREFIX);
            if (hold >= 0) {
                String name = text.substring(hold + HOLD_PREFIX.length()).trim().split("\\s+")[0];
                ClusterInstrumentation.trace("live-hold", name);
                ClusterInstrumentation.pass(ClusterInstrumentation.EXECUTOR, name);
                ClusterInstrumentation.trace("live-hold-emit", name);
            }
            if (text.toLowerCase().contains("close")) {
                agentEmitter.complete();
            } else if (message != null && message.messageId() != null) {
                agentEmitter.sendMessage("live-input-accepted:" + message.messageId());
            }
            try {
                next = session.read().toCompletableFuture().join();
            } catch (RuntimeException failure) {
                ClusterInstrumentation.trace("live-session-ended", "task=" + context.getTaskId() + " "
                        + failure.getClass().getSimpleName());
                return;
            }
        }
    }

    private static String textOf(Message message) {
        if (message == null || message.parts() == null) {
            return "";
        }
        return message.parts().stream()
                .filter(part -> part instanceof TextPart tp && tp.text() != null)
                .map(part -> ((TextPart) part).text())
                .reduce("", (a, b) -> a + " " + b);
    }

    @Override
    public void cancel(RequestContext context, AgentEmitter agentEmitter) throws A2AError {
        agentEmitter.cancel();
    }
}
