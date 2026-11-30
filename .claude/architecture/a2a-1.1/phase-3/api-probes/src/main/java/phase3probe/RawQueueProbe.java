package phase3probe;

import java.util.List;
import java.util.Map;

import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TextPart;

/**
 * P6 raw-queue migration example. A caller that owns an {@link EventQueue} (obtained from the public
 * {@link InMemoryQueueManager}) builds an {@link AgentEmitter} over it with the two-argument constructor.
 * Status and artifact emission work through that queue. Full-Task emission ({@code addTask}) requires
 * the three-argument constructor with execution-local proposal provenance, so this probe asserts the
 * documented boundary: the raw-queue emitter rejects {@code addTask} with an {@link IllegalStateException}.
 */
public final class RawQueueProbe {
    private RawQueueProbe() {
    }

    public static void main(String[] args) throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore();
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        processor.start();

        RequestContext context = new RequestContext.Builder()
                .setTaskId("raw-task")
                .setContextId("raw-context")
                .build();
        EventQueue queue = queues.createOrTap("raw-task");
        AgentEmitter emitter = new AgentEmitter(context, queue);

        emitter.submit();
        emitter.updateStatus(TaskState.TASK_STATE_WORKING, null);
        emitter.addArtifact(List.<Part<?>>of(new TextPart("raw body")), "raw-artifact", "raw", Map.of());
        emitter.complete();

        Task stored = awaitState(store, "raw-task", TaskState.TASK_STATE_COMPLETED);
        if (stored.artifacts().size() != 1 || !"raw-artifact".equals(stored.artifacts().get(0).artifactId())) {
            throw new AssertionError("expected one raw-artifact, got " + stored.artifacts());
        }

        try {
            emitter.addTask(Task.builder().id("raw-task").contextId("raw-context")
                    .status(new org.a2aproject.sdk.spec.TaskStatus(TaskState.TASK_STATE_COMPLETED)).build());
            throw new AssertionError("raw-queue addTask unexpectedly succeeded");
        } catch (IllegalStateException expected) {
            System.out.println("P6 boundary: raw-queue addTask rejected: " + expected.getMessage());
        }

        System.out.println("P6 PASS raw-queue status+artifact+complete: state=" + stored.status().state()
                + " artifacts=" + stored.artifacts().size());
        System.exit(0);
    }

    static Task awaitState(InMemoryTaskStore store, String taskId, TaskState expected) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Task task = store.get(taskId);
            if (task != null && task.status().state() == expected) {
                return task;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("task " + taskId + " did not reach " + expected + ": " + store.get(taskId));
    }
}
