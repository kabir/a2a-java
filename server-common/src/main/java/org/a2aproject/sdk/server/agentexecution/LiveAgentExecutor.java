package org.a2aproject.sdk.server.agentexecution;

import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.A2AError;

/** Opt-in companion for executors that remain active and consume committed live inputs. */
public interface LiveAgentExecutor extends AgentExecutor {

    /**
     * Runs the task-bound execution and consumes committed inputs from the supplied session.
     * Implementations call {@link LiveInputSession#markReady()} after initialization is complete.
     */
    void executeLive(RequestContext context, AgentEmitter emitter, LiveInputSession session) throws A2AError;
}
