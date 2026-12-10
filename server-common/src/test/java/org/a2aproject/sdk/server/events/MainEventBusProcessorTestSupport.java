package org.a2aproject.sdk.server.events;

import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskStore;

/** Test bridge for injecting and driving the processor's ordered publisher. */
public final class MainEventBusProcessorTestSupport {

    private MainEventBusProcessorTestSupport() {
    }

    public static MainEventBusProcessor withPublisher(MainEventBus eventBus, TaskStore taskStore,
            PushNotificationSender pushSender, QueueManager queueManager, OrderedTaskPublisher publisher) {
        return new MainEventBusProcessor(eventBus, taskStore, pushSender, queueManager, publisher);
    }

    public static MainEventBusProcessor withShutdownFinalizerExecutor(MainEventBus eventBus, TaskStore taskStore,
            PushNotificationSender pushSender, QueueManager queueManager, OrderedTaskPublisher publisher,
            Executor shutdownFinalizerExecutor) {
        return new MainEventBusProcessor(eventBus, taskStore, pushSender, queueManager, publisher,
                shutdownFinalizerExecutor);
    }

    public static MainEventBus holdingTakenSettlement(Runnable afterTakingSettlement) {
        return new MainEventBus() {
            private final AtomicBoolean held = new AtomicBoolean();

            @Override
            Object take() throws InterruptedException {
                Object item = super.take();
                if (item instanceof Runnable && held.compareAndSet(false, true)) {
                    afterTakingSettlement.run();
                }
                return item;
            }
        };
    }

    public static void submit(MainEventBus eventBus, Runnable action) {
        eventBus.submit(action);
    }

    public static void deliver(MainEventBusProcessor processor, EventQueue mainQueue, CommittedTaskBatch batch) {
        if (!(mainQueue instanceof EventQueue.MainQueue typedMainQueue)) {
            throw new IllegalArgumentException("A main queue is required");
        }
        processor.deliverCommittedBatch(typedMainQueue, batch, false);
    }
}
