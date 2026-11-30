package org.a2aproject.sdk.server.events;

import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_INPUT_REQUIRED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskMutationAuthority;
import org.a2aproject.sdk.server.tasks.TaskMutationPlanner;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.junit.jupiter.api.Test;

/**
 * The committed-batch tap: one seam that reports every batch this node saw committed, local or replicated, with or
 * without a task queue, before any observer of this node sees it. The tap never causes a webhook or a replication.
 */
class CommittedBatchTapTest {

    private static final String TASK_ID = "tap-task";
    private static final String CONTEXT_ID = "tap-context";

    @Test
    void aLocalCommitIsReportedOnceBeforeAnyObserverOfTheNodeSeesIt() {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            EventQueue.ChildQueue observer = (EventQueue.ChildQueue) rig.queueManager.createOrTap(TASK_ID);
            List<Integer> observerQueueSizeAtTap = new ArrayList<>();
            rig.processor.addCommittedBatchListener(batch -> observerQueueSizeAtTap.add(observer.size()));
            List<CommittedTaskBatch> seen = rig.listen();

            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED);

            assertEquals(1, seen.size());
            assertEquals(List.of(5L), seen.get(0).generationPositions());
            assertEquals(List.of(0), observerQueueSizeAtTap, "the tap precedes distribution to observers");
            assertEquals(1, observer.size(), "and the observer still receives the event");
        }
    }

    @Test
    void aReplicatedCommitIsReportedWithoutAWebhook() {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            EventQueue.MainQueue main = rig.mainQueue();
            CommittedTaskBatch batch = rig.commit(TASK_STATE_INPUT_REQUIRED);
            List<CommittedTaskBatch> seen = rig.listen();

            rig.processor.deliverCommittedBatch(main, batch, true);

            assertEquals(List.of(batch), seen);
            assertTrue(rig.pushes.isEmpty(), "a remote copy never dispatches a webhook");
        }
    }

    @Test
    void aCommitPublishedWithoutAnyTaskQueueIsStillReported() {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            List<CommittedTaskBatch> seen = rig.listen();
            assertNull(rig.queueManager.get(TASK_ID), "no task queue exists");

            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED);

            assertEquals(1, seen.size());
            assertEquals(List.of(5L), seen.get(0).generationPositions());
        }
    }

    @Test
    void aTerminalBatchIsReportedAsFinal() {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            List<CommittedTaskBatch> seen = rig.listen();

            rig.commitAndPublish(TASK_STATE_COMPLETED);

            assertEquals(1, seen.size());
            assertTrue(seen.get(0).isFinal());
        }
    }

    @Test
    void aListenerThatFailsDoesNotStopDeliveryOrTheOtherListeners() {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            EventQueue.ChildQueue observer = (EventQueue.ChildQueue) rig.queueManager.createOrTap(TASK_ID);
            rig.processor.addCommittedBatchListener(batch -> {
                throw new IllegalStateException("listener failure");
            });
            List<CommittedTaskBatch> seen = rig.listen();

            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED);

            assertEquals(1, seen.size());
            assertEquals(1, observer.size(), "the observer still receives the committed event");
        }
    }

    @Test
    void aRemovedListenerIsNoLongerCalled() {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            AtomicInteger calls = new AtomicInteger();
            CommittedBatchListener listener = batch -> calls.incrementAndGet();
            rig.processor.addCommittedBatchListener(listener);
            rig.commitAndPublish(TASK_STATE_INPUT_REQUIRED);
            rig.processor.removeCommittedBatchListener(listener);

            rig.commitAndPublish(TASK_STATE_WORKING);

            assertEquals(1, calls.get());
        }
    }

    @Test
    void anExecutorEventThatTravelsThroughTheBusIsReportedExactlyOnceInOrder() throws Exception {
        try (Rig rig = new Rig()) {
            rig.save(4, TASK_STATE_WORKING);
            CountDownLatch both = new CountDownLatch(2);
            List<CommittedTaskBatch> seen = new CopyOnWriteArrayList<>();
            rig.processor.addCommittedBatchListener(batch -> {
                seen.add(batch);
                both.countDown();
            });
            EventQueueUtil.start(rig.processor);
            try {
                EventQueue producer = rig.mainQueue().tap();
                producer.enqueueEvent(TaskStatusUpdateEvent.builder().taskId(TASK_ID).contextId(CONTEXT_ID)
                        .status(new TaskStatus(TASK_STATE_INPUT_REQUIRED)).build());
                producer.enqueueEvent(TaskStatusUpdateEvent.builder().taskId(TASK_ID).contextId(CONTEXT_ID)
                        .status(new TaskStatus(TASK_STATE_WORKING)).build());

                assertTrue(both.await(10, TimeUnit.SECONDS), "both batches must be reported");
                assertEquals(List.of(List.of(5L), List.of(6L)),
                        seen.stream().map(CommittedTaskBatch::generationPositions).toList());
            } finally {
                EventQueueUtil.stop(rig.processor);
            }
        }
    }

    private static final class Rig implements AutoCloseable {

        private final InMemoryTaskStore store = new InMemoryTaskStore();
        private final MainEventBus bus = new MainEventBus();
        private final InMemoryQueueManager queueManager = new InMemoryQueueManager(store, bus);
        private final List<Event> pushes = new CopyOnWriteArrayList<>();
        private final MainEventBusProcessor processor = new MainEventBusProcessor(bus, store,
                (event, snapshot) -> {
                    pushes.add(event);
                    return true;
                }, queueManager);
        private final TaskMutationAuthority authority = new TaskMutationAuthority(store);

        private Rig() {
            processor.setPushNotificationExecutor(Runnable::run);
        }

        private void save(long generation, TaskState state) {
            store.save(Task.builder().id(TASK_ID).contextId(CONTEXT_ID).status(new TaskStatus(state))
                    .generation(generation).history(List.of()).artifacts(List.of()).build(), false);
        }

        private List<CommittedTaskBatch> listen() {
            List<CommittedTaskBatch> seen = new CopyOnWriteArrayList<>();
            processor.addCommittedBatchListener(seen::add);
            return seen;
        }

        private EventQueue.MainQueue mainQueue() {
            if (queueManager.get(TASK_ID) == null) {
                queueManager.createOrTap(TASK_ID);
            }
            return (EventQueue.MainQueue) queueManager.get(TASK_ID);
        }

        private CommittedTaskBatch commit(TaskState state) {
            CommittedMutation mutation = authority.mutate(TASK_ID, current -> TaskMutationPlanner.planStatus(
                    current, TaskStatusUpdateEvent.builder().taskId(TASK_ID).contextId(CONTEXT_ID)
                            .status(new TaskStatus(state)).build()));
            return new CommittedTaskBatch(mutation.snapshot(), mutation.events());
        }

        private void commitAndPublish(TaskState state) {
            processor.commitAndPublish(TASK_ID, current -> TaskMutationPlanner.planStatus(current,
                    TaskStatusUpdateEvent.builder().taskId(TASK_ID).contextId(CONTEXT_ID)
                            .status(new TaskStatus(state)).build()));
        }

        @Override
        public void close() {
            try {
                queueManager.close(TASK_ID);
            } catch (NoTaskQueueException alreadyClosed) {
                // No queue was created, or the last observer closed it.
            }
        }
    }
}
