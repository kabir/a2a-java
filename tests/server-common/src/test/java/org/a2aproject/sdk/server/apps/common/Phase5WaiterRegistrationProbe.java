package org.a2aproject.sdk.server.apps.common;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import io.quarkus.arc.ClientProxy;
import org.a2aproject.sdk.server.events.LongPollWaiters;

/** Test-only cumulative count of registration attempts for one task, including transient registrations. */
public final class Phase5WaiterRegistrationProbe implements AutoCloseable {
    private final LongPollWaiters waiters;
    private final Object lock;
    private final Field tasksField;
    private final Map<String, Object> original;
    private final CountingMap counting;

    private Phase5WaiterRegistrationProbe(LongPollWaiters waiters, String taskId) throws ReflectiveOperationException {
        this.waiters = waiters;
        Field lockField = LongPollWaiters.class.getDeclaredField("lock");
        lockField.setAccessible(true);
        lock = lockField.get(waiters);
        tasksField = LongPollWaiters.class.getDeclaredField("tasks");
        tasksField.setAccessible(true);
        synchronized (lock) {
            @SuppressWarnings("unchecked")
            Map<String, Object> existing = (Map<String, Object>) tasksField.get(waiters);
            original = existing;
            counting = new CountingMap(existing, taskId);
            tasksField.set(waiters, counting);
        }
    }

    public static Phase5WaiterRegistrationProbe install(Object requestHandler, String taskId) {
        try {
            Object target = requestHandler instanceof ClientProxy ? ClientProxy.unwrap(requestHandler) : requestHandler;
            Class<?> type = target.getClass();
            while (!type.getSimpleName().equals("DefaultRequestHandler")) {
                type = type.getSuperclass();
            }
            Field field = type.getDeclaredField("longPoll");
            field.setAccessible(true);
            return new Phase5WaiterRegistrationProbe((LongPollWaiters) field.get(target), taskId);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    public int registrations() {
        return counting.registrations.get();
    }

    @Override
    public void close() {
        synchronized (lock) {
            try {
                original.clear();
                original.putAll(counting);
                tasksField.set(waiters, original);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final class CountingMap extends HashMap<String, Object> {
        private final String taskId;
        private final AtomicInteger registrations = new AtomicInteger();

        private CountingMap(Map<String, Object> entries, String taskId) {
            super(entries);
            this.taskId = taskId;
        }

        @Override
        public Object computeIfAbsent(String key, Function<? super String, ?> function) {
            if (taskId.equals(key)) {
                registrations.incrementAndGet();
            }
            return super.computeIfAbsent(key, function);
        }
    }
}
