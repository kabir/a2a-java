package phase3probe;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.AtomicTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStateProvider;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;

/**
 * P4: a legacy-only custom TaskStore (implements TaskStore and TaskStateProvider, not AtomicTaskStore)
 * keeps working through the ordinary send path.
 */
public final class LegacyStoreProbe {
    private LegacyStoreProbe() {
    }

    /** A legacy-only store: plain get/save/delete, no atomic mutation API. */
    static final class LegacyStore implements TaskStore, TaskStateProvider {
        private final Map<String, Task> tasks = new ConcurrentHashMap<>();

        @Override
        public void save(Task task, boolean isReplicated) {
            tasks.put(task.id(), task);
        }

        @Override
        public Task get(String taskId) {
            return tasks.get(taskId);
        }

        @Override
        public void delete(String taskId) {
            tasks.remove(taskId);
        }

        @Override
        public ListTasksResult list(ListTasksParams params, ServerCallContext context) {
            throw new UnsupportedOperationException("not exercised by this probe");
        }

        @Override
        public boolean isTaskActive(String taskId) {
            Task task = tasks.get(taskId);
            return task != null && !isFinal(task.status().state());
        }

        @Override
        public boolean isTaskFinalized(String taskId) {
            Task task = tasks.get(taskId);
            return task != null && isFinal(task.status().state());
        }

        private static boolean isFinal(TaskState state) {
            return state == TaskState.TASK_STATE_COMPLETED || state == TaskState.TASK_STATE_FAILED
                    || state == TaskState.TASK_STATE_CANCELED || state == TaskState.TASK_STATE_REJECTED;
        }
    }

    public static void main(String[] args) throws Exception {
        LegacyStore store = new LegacyStore();
        TaskStore asTaskStore = store;
        if (asTaskStore instanceof AtomicTaskStore) {
            throw new AssertionError("legacy store must not be AtomicTaskStore");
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
        EventKind result = handler.onMessageSend(ProbeHarness.send("legacy store"), ProbeHarness.context());
        if (!(result instanceof Task task)) {
            throw new AssertionError("expected a Task result, got " + result);
        }
        Task stored = store.get(task.id());
        if (stored == null || stored.status().state() != TaskState.TASK_STATE_COMPLETED) {
            throw new AssertionError("legacy store did not persist COMPLETED: " + stored);
        }
        System.out.println("P4 PASS legacy-only store: state=" + stored.status().state()
                + " atomic=" + (asTaskStore instanceof AtomicTaskStore));
        System.exit(0);
    }
}
