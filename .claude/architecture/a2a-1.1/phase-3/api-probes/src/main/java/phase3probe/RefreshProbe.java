package phase3probe;

import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.ProposalResult;
import org.a2aproject.sdk.server.tasks.TaskProposal;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;

/**
 * P6 refresh example through the public AgentExecutor path. The executor captures a base with
 * {@link AgentEmitter#refreshTask()}, submits a proposal built on it, and observes the committed result.
 * A second proposal built on the now-stale original base is reported as a rejected local conflict,
 * and a fresh refresh followed by a new proposal commits again.
 */
public final class RefreshProbe {
    private RefreshProbe() {
    }

    static volatile String staleKind = "not-run";
    static volatile String committedKind = "not-run";

    public static void main(String[] args) throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore();
        AgentExecutor executor = new AgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                Task created = emitter.taskBuilder()
                        .status(new TaskStatus(TaskState.TASK_STATE_SUBMITTED))
                        .build();
                await(emitter.submitTask(new TaskProposal("refresh-create", null, created)));
                TaskSnapshot original = emitter.refreshTask();

                Task working = Task.builder(original.task())
                        .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                        .build();
                ProposalResult first = await(emitter.submitTask(new TaskProposal("refresh-1", original, working)));
                committedKind = first.getClass().getSimpleName();

                Task stale = Task.builder(original.task())
                        .status(new TaskStatus(TaskState.TASK_STATE_CANCELED))
                        .build();
                ProposalResult second = await(emitter.submitTask(new TaskProposal("refresh-stale", original, stale)));
                staleKind = second.getClass().getSimpleName();

                TaskSnapshot fresh = emitter.refreshTask();
                Task completed = Task.builder(fresh.task())
                        .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED))
                        .build();
                await(emitter.submitTask(new TaskProposal("refresh-2", fresh, completed)));
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter emitter) {
                emitter.cancel();
            }
        };

        DefaultRequestHandler handler = ProbeHarness.handler(store, store, executor);
        EventKind result = handler.onMessageSend(ProbeHarness.send("refresh"), ProbeHarness.context());
        if (!(result instanceof Task task)) {
            throw new AssertionError("expected a Task result, got " + result);
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Task stored = store.get(task.id());
        while (stored != null && stored.status().state() != TaskState.TASK_STATE_COMPLETED
                && System.nanoTime() < deadline) {
            Thread.sleep(20);
            stored = store.get(task.id());
        }
        if (stored == null || stored.status().state() != TaskState.TASK_STATE_COMPLETED) {
            throw new AssertionError("refresh run did not persist COMPLETED: " + stored);
        }
        if (!"Committed".equals(committedKind) || !"Rejected".equals(staleKind)) {
            throw new AssertionError("expected Committed then Rejected, got " + committedKind + " then " + staleKind);
        }
        System.out.println("P6 PASS refresh: first=" + committedKind + " stale=" + staleKind
                + " final=" + stored.status().state());
        System.exit(0);
    }

    private static ProposalResult await(CompletionStage<ProposalResult> stage) {
        return stage.toCompletableFuture().join();
    }
}
