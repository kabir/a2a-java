package org.a2aproject.sdk.server.common.quarkus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class Phase5ReferenceAdmissionTest {

    @Test
    void aSharedAdmissionLaneUsesTheSmallerConfiguredAndLaneLimitAndReleasesAfterExit() throws Exception {
        try (ReferenceLongPollAdmission admission = new ReferenceLongPollAdmission(32,
                ReferenceLongPollAdmission.LANE_SLOTS)) {
            CountDownLatch entered = new CountDownLatch(ReferenceLongPollAdmission.LANE_SLOTS);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger exited = new AtomicInteger();
            Runnable heldPoll = () -> {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    exited.incrementAndGet();
                }
            };

            for (int slot = 0; slot < ReferenceLongPollAdmission.LANE_SLOTS; slot++) {
                admission.execute(heldPoll);
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(ReferenceLongPollAdmission.LANE_SLOTS, admission.capacity());
            assertEquals(ReferenceLongPollAdmission.LANE_SLOTS, admission.admittedCount());
            assertThrows(RejectedExecutionException.class, () -> admission.execute(() -> {
            }));

            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (admission.admittedCount() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertEquals(ReferenceLongPollAdmission.LANE_SLOTS, exited.get());
            assertEquals(0, admission.admittedCount());
            admission.execute(() -> {
            });
        }
    }

    @Test
    void configuredWaiterLimitCanLowerTheSixteenSlotLane() throws Exception {
        try (ReferenceLongPollAdmission admission = new ReferenceLongPollAdmission(1, 16)) {
            assertEquals(1, admission.capacity());
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            admission.execute(() -> {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertThrows(RejectedExecutionException.class, () -> admission.execute(() -> {
            }));
            release.countDown();
        }
    }
}
