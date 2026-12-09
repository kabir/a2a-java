package org.a2aproject.sdk.client;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import org.a2aproject.sdk.spec.A2AClientException;

/** Client-owned bounded lane for publishing live readiness and its synchronous continuations. */
final class ReadinessNotifier {
    @FunctionalInterface
    interface ThreadStarter {
        void start(Thread thread);
    }

    private final Object lock = new Object();
    private final int capacity;
    private final String laneName;
    private final ThreadStarter threadStarter;
    private final Runnable beforeCommit;
    private final Queue<Notification> mailbox = new ArrayDeque<>();
    private int outstanding;
    private int workers;
    private long nextWorkerId;
    private boolean admissionClosed;

    ReadinessNotifier(int capacity) {
        this(capacity, "readiness", Thread::start, () -> { });
    }

    ReadinessNotifier(int capacity, String laneName) {
        this(capacity, laneName, Thread::start, () -> { });
    }

    ReadinessNotifier(int capacity, ThreadStarter threadStarter) {
        this(capacity, threadStarter, () -> { });
    }

    ReadinessNotifier(int capacity, ThreadStarter threadStarter, Runnable beforeCommit) {
        this(capacity, "readiness", threadStarter, beforeCommit);
    }

    private ReadinessNotifier(int capacity, String laneName, ThreadStarter threadStarter, Runnable beforeCommit) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Readiness notification capacity must be positive");
        }
        this.capacity = capacity;
        this.laneName = laneName;
        this.threadStarter = threadStarter;
        this.beforeCommit = beforeCommit;
    }

    Reservation reserve() throws A2AClientException {
        synchronized (lock) {
            if (admissionClosed) {
                throw new A2AClientException("Client is closed to new live " + laneName + " notifications");
            }
            if (outstanding >= capacity) {
                throw new A2AClientException("Client " + laneName + " notification capacity is exhausted");
            }
            outstanding++;
            if (workers < outstanding) {
                try {
                    Thread worker = new Thread(this::runWorker,
                            "a2a-live-" + laneName + "-" + (++nextWorkerId));
                    worker.setDaemon(true);
                    threadStarter.start(worker);
                    workers++;
                } catch (RuntimeException | OutOfMemoryError failure) {
                    outstanding--;
                    lock.notifyAll();
                    throw new A2AClientException("Unable to provision live " + laneName + " notification worker", failure);
                }
            }
            return new Reservation(this);
        }
    }

    void closeAdmission() {
        synchronized (lock) {
            admissionClosed = true;
            lock.notifyAll();
        }
    }

    int outstandingReservations() {
        synchronized (lock) {
            return outstanding;
        }
    }

    boolean awaitIdle(long timeout, TimeUnit unit) throws InterruptedException {
        long remaining = unit.toNanos(timeout);
        long deadline = System.nanoTime() + remaining;
        synchronized (lock) {
            while (outstanding != 0 || workers != 0) {
                if (remaining <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(lock, remaining);
                remaining = deadline - System.nanoTime();
            }
            return true;
        }
    }

    private void commit(Reservation reservation, Runnable notification) {
        synchronized (lock) {
            if (reservation.state != Reservation.State.RESERVED) {
                return;
            }
            beforeCommit.run();
            reservation.state = Reservation.State.QUEUED;
            mailbox.add(new Notification(reservation, notification, true));
            lock.notifyAll();
        }
    }

    private void signal(Reservation reservation, Runnable action) {
        synchronized (lock) {
            if (reservation.state != Reservation.State.RESERVED || reservation.signalled) {
                return;
            }
            reservation.signalled = true;
            mailbox.add(new Notification(reservation, action, false));
            lock.notifyAll();
        }
    }

    private void release(Reservation reservation) {
        synchronized (lock) {
            if (reservation.state == Reservation.State.RELEASED) {
                return;
            }
            if (reservation.state != Reservation.State.RESERVED) {
                return;
            }
            reservation.state = Reservation.State.RELEASED;
            outstanding--;
            lock.notifyAll();
        }
    }

    private void runWorker() {
        boolean interrupted = false;
        while (true) {
            Notification notification;
            synchronized (lock) {
                while (mailbox.isEmpty()) {
                    if (workers > outstanding || (admissionClosed && outstanding == 0)) {
                        workers--;
                        lock.notifyAll();
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        return;
                    }
                    try {
                        lock.wait();
                    } catch (InterruptedException caught) {
                        interrupted = true;
                    }
                }
                notification = mailbox.remove();
                if (notification.publication) {
                    notification.reservation.state = Reservation.State.RUNNING;
                } else {
                    notification.reservation.signalled = false;
                    if (notification.reservation.state != Reservation.State.RESERVED) {
                        continue;
                    }
                }
            }
            try {
                notification.action.run();
            } catch (RuntimeException | Error failure) {
                synchronized (lock) {
                    notification.reservation.state = Reservation.State.RELEASED;
                    outstanding--;
                    workers--;
                    lock.notifyAll();
                }
                throw failure;
            }
            synchronized (lock) {
                if (notification.publication) {
                    notification.reservation.state = Reservation.State.RELEASED;
                    outstanding--;
                }
                lock.notifyAll();
            }
        }
    }

    static final class Reservation {
        private enum State { RESERVED, QUEUED, RUNNING, RELEASED }

        private final ReadinessNotifier owner;
        private State state = State.RESERVED;
        private boolean signalled;

        private Reservation(ReadinessNotifier owner) {
            this.owner = owner;
        }

        void commit(Runnable notification) {
            owner.commit(this, notification);
        }

        /** Schedules bounded internal work without consuming this reservation. */
        void signal(Runnable action) {
            owner.signal(this, action);
        }

        /** Releases a pre-open reservation; committed work remains irrevocable. */
        void abort() {
            owner.release(this);
        }
    }

    private record Notification(Reservation reservation, Runnable action, boolean publication) { }
}
