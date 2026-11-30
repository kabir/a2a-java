package phase3probe;

import java.util.List;
import java.util.Map;

import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TextPart;

/**
 * P6: emitter migration examples through the public AgentExecutor path: status update (sink),
 * artifact delta (delta) and completion. The raw-queue example needs an internal EventQueue handle
 * that the public executor API does not expose; it is not run here.
 */
public final class EmitterProbe {
    private EmitterProbe() {
    }

    public static void main(String[] args) throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore();
        AgentExecutor executor = new AgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                emitter.submit();
                emitter.updateStatus(TaskState.TASK_STATE_WORKING,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(List.of(new TextPart("working"))).build());
                emitter.addArtifact(List.<Part<?>>of(new TextPart("artifact body")), "artifact-1", "report", Map.of());
                emitter.complete();
            }

            @Override
            public void cancel(RequestContext context, AgentEmitter emitter) {
                emitter.cancel();
            }
        };
        DefaultRequestHandler handler = ProbeHarness.handler(store, store, executor);
        EventKind result = handler.onMessageSend(ProbeHarness.send("emitter"), ProbeHarness.context());
        if (!(result instanceof Task task)) {
            throw new AssertionError("expected a Task result, got " + result);
        }
        Task stored = store.get(task.id());
        if (stored == null || stored.status().state() != TaskState.TASK_STATE_COMPLETED) {
            throw new AssertionError("emitter run did not persist COMPLETED: " + stored);
        }
        if (stored.artifacts().size() != 1 || !"artifact-1".equals(stored.artifacts().get(0).artifactId())) {
            throw new AssertionError("expected one artifact-1 delta, got " + stored.artifacts());
        }
        System.out.println("P6 PASS emitter status+artifact delta+complete: state=" + stored.status().state()
                + " artifacts=" + stored.artifacts().size());
        System.exit(0);
    }
}
