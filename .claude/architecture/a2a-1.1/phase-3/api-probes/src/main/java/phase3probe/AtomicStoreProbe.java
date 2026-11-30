package phase3probe;

import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.AtomicTaskStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;

/** P5: AtomicTaskStore opt-in. The shipped InMemoryTaskStore is the opt-in store; the ordinary path must still complete. */
public final class AtomicStoreProbe {
    private AtomicStoreProbe() {
    }

    public static void main(String[] args) throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore();
        TaskStore asTaskStore = store;
        if (!(asTaskStore instanceof AtomicTaskStore atomic)) {
            throw new AssertionError("InMemoryTaskStore is expected to be the AtomicTaskStore opt-in");
        }
        AgentExecutor executor = new AgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                emitter.submit();
                emitter.startWork();
                emitter.complete();
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter emitter) {
                emitter.cancel();
            }
        };
        DefaultRequestHandler handler = ProbeHarness.handler(store, store, executor);
        EventKind result = handler.onMessageSend(ProbeHarness.send("atomic store"), ProbeHarness.context());
        if (!(result instanceof Task task)) {
            throw new AssertionError("expected a Task result, got " + result);
        }
        Task stored = store.get(task.id());
        if (stored == null || stored.status().state() != TaskState.TASK_STATE_COMPLETED) {
            throw new AssertionError("atomic store did not persist COMPLETED: " + stored);
        }
        System.out.println("P5 PASS AtomicTaskStore opt-in: state=" + stored.status().state()
                + " authorityScope=" + atomic.authorityCapabilities().scope());
        System.exit(0);
    }
}
