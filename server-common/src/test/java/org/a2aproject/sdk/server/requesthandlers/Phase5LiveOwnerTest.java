package org.a2aproject.sdk.server.requesthandlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveInputSession;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStoreTestSupport;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.Test;

/**
 * Single-process live-owner lifecycle for design step 3: managed exact-owner lease renewal, renewal stops on
 * drain/fence/close and before clean release, and the enabled-cohort recovery scanner booting with the handler
 * lifecycle (including a restart with no incoming request). All timing is controlled through the store's clock
 * or explicit scheduler ticks; no sleep-based races.
 */
class Phase5LiveOwnerTest {

    private static final String TASK_ID = "phase5-live-owner-task";
    private static final String CONTEXT_ID = "phase5-live-owner-context";

    /** Manual renewal scheduler capturing the renewal tick for deterministic invocation. */
    private static final class ManualRenewalScheduler implements LiveExecutorRegistry.RenewalScheduler {
        private final AtomicReference<Runnable> tick = new AtomicReference<>();

        @Override
        public LiveExecutorRegistry.RenewalScheduler.Cancellable scheduleAtFixedRate(Runnable task,
                long periodMillis) {
            tick.set(task);
            return () -> tick.set(null);
        }

        void tick() {
            Runnable task = tick.get();
            assertNotNull(task, "managed renewal must still be scheduled");
            task.run();
        }

        boolean stopped() {
            return tick.get() == null;
        }
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        synchronized void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public synchronized Instant instant() {
            return instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    @Test
    void managedRenewalExtendsTheExactLeaseAndStopsOldTokenAdmission() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-11T00:00:00Z"));
        InMemoryTaskStore store = InMemoryTaskStoreTestSupport.withClock(clock);
        ManualRenewalScheduler scheduler = new ManualRenewalScheduler();
        LiveExecutorRegistry registry = new LiveExecutorRegistry(LiveExecutorRegistry.authorityFor(store, null, LiveExecutorRegistry.MANAGED_LEASE_DURATION),
                new LiveExecutorRegistry.Limits(8, 1_048_576), Runnable::run, scheduler);
        try {
            LiveExecutorRegistry.Lease lease = registry.reserve(TASK_ID, liveExecutor(), context());
            ExecutionClaim original = store.currentExecutionClaim(TASK_ID);
            assertNotNull(original);
            assertEquals(ExecutionClaim.Mode.LIVE, original.mode());
            assertTrue(original.expiresAt().isAfter(clock.instant().plus(Duration.ofSeconds(29))),
                    "managed leases start with the 30-second plan lease");
            assertTrue(original.expiresAt().isBefore(clock.instant().plus(Duration.ofSeconds(31))));

            clock.advance(Duration.ofSeconds(5));
            scheduler.tick();
            ExecutionClaim renewed = store.currentExecutionClaim(TASK_ID);
            assertEquals(original.epoch(), renewed.epoch(), "renewal retains the owner epoch");
            assertEquals(original.owner(), renewed.owner());
            assertEquals(original.mode(), renewed.mode());
            assertTrue(renewed.expiresAt().isAfter(original.expiresAt()),
                    "the renewed deadline comes from the persisted lease");

            assertFalse(store.validateExecutionClaim(original), "the prior exact token is stale after renewal");
            assertFalse(store.compareAndReleaseExecutionClaim(original), "late cleanup cannot release a renewed token");
            assertTrue(store.underExecutionClaim(original, () -> "stale").isEmpty(),
                    "the stale token cannot enter the claimed lifecycle");
            assertTrue(store.validateExecutionClaim(renewed));
            assertTrue(store.underExecutionClaim(renewed, () -> "current").isPresent(),
                    "a renewed managed worker settles queued work under the same incarnation");

            clock.advance(Duration.ofMinutes(2));
            assertTrue(store.renewExecutionClaim(renewed, Duration.ofSeconds(30)).isEmpty(),
                    "an expired exact token cannot renew");
            assertEquals(renewed, store.currentExecutionClaim(TASK_ID), "failed renewal keeps the old token");

            scheduler.tick();
            assertFalse(store.validateExecutionClaim(renewed), "lease loss stops admission for this incarnation");
            registry.executorExited(lease);
        } finally {
            registry.close();
        }
    }

    @Test
    void renewalStopsBeforeCleanReleaseAndADrainStopsEveryLease() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-11T00:00:00Z"));
        InMemoryTaskStore store = InMemoryTaskStoreTestSupport.withClock(clock);
        ManualRenewalScheduler scheduler = new ManualRenewalScheduler();
        LiveExecutorRegistry registry = new LiveExecutorRegistry(LiveExecutorRegistry.authorityFor(store, null, LiveExecutorRegistry.MANAGED_LEASE_DURATION),
                new LiveExecutorRegistry.Limits(8, 1_048_576), Runnable::run, scheduler);
        try {
            LiveExecutorRegistry.Lease lease = registry.reserve(TASK_ID, liveExecutor(), context());
            assertNotNull(store.currentExecutionClaim(TASK_ID));
            assertFalse(scheduler.stopped());

            registry.release(lease);
            assertTrue(scheduler.stopped(), "local renewal stops before the clean claim release");
            assertNull(store.currentExecutionClaim(TASK_ID), "clean release removed the exact claim");
            assertTrue(store.acquireExecutionClaim(TASK_ID, "replacement-owner", ExecutionClaim.Mode.ORDINARY,
                    Duration.ofMinutes(1)).isPresent(), "a replacement owner can take the released task");

            LiveExecutorRegistry.Lease drained = registry.reserve(TASK_ID + "-drain", liveExecutor(),
                    context(TASK_ID + "-drain", CONTEXT_ID));
            assertFalse(scheduler.stopped());
            registry.close();
            assertTrue(scheduler.stopped(), "registry drain stops managed renewal");
            assertNull(store.currentExecutionClaim(TASK_ID + "-drain"));
        } finally {
            registry.close();
        }
    }

    @Test
    void fenceStopsRenewalAndConfinesLateCleanupToItsLocalResources() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-11T00:00:00Z"));
        InMemoryTaskStore store = InMemoryTaskStoreTestSupport.withClock(clock);
        ManualRenewalScheduler scheduler = new ManualRenewalScheduler();
        LiveExecutorRegistry registry = new LiveExecutorRegistry(LiveExecutorRegistry.authorityFor(store, null, LiveExecutorRegistry.MANAGED_LEASE_DURATION),
                new LiveExecutorRegistry.Limits(8, 1_048_576), Runnable::run, scheduler);
        try {
            LiveExecutorRegistry.Lease lease = registry.reserve(TASK_ID, liveExecutor(), context());
            clock.advance(Duration.ofSeconds(3));
            scheduler.tick();
            ExecutionClaim current = store.currentExecutionClaim(TASK_ID);
            assertNotNull(current);
            assertTrue(current.expiresAt().isAfter(clock.instant().plus(Duration.ofSeconds(29))));

            ExecutionClaim recovery = store.fenceExecutionClaim(current, "recovery-after-renewal",
                    Duration.ofMinutes(1)).orElseThrow();
            assertTrue(scheduler.stopped(), "the fence stops managed renewal");
            assertEquals(recovery, store.currentExecutionClaim(TASK_ID));

            registry.executorExited(lease);
            assertEquals(recovery, store.currentExecutionClaim(TASK_ID),
                    "late cleanup of the revoked lease cannot affect the replacement claim");
            assertTrue(store.compareAndReleaseExecutionClaim(recovery));
        } finally {
            registry.close();
        }
    }

    @Test
    void bootedScannerRecoversExpiredOwnersWithNoIncomingRequestAndStopsWithTheHandler() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-11T00:00:00Z"));
        InMemoryTaskStore store = InMemoryTaskStoreTestSupport.withClock(clock);
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(liveExecutor())
                .taskStore(store).queueManager(queues).mainEventBusProcessor(processor).executor(Runnable::run)
                .eventConsumerExecutor(Runnable::run).build();
        assertTrue(handler.isExecutionRecoveryActive(),
                "the enabled-cohort scanner starts with the handler lifecycle at boot");

        String firstTaskId = "boot-scan-task-1";
        store.save(activeTask(firstTaskId), false);
        queues.createOrTap(firstTaskId);
        ExecutionClaim previousOwner = store.acquireExecutionClaim(firstTaskId, "previous-process-owner",
                ExecutionClaim.Mode.ORDINARY, Duration.ofSeconds(30)).orElseThrow();
        clock.advance(Duration.ofMinutes(1));
        assertTrue(awaitBounded(() -> store.get(firstTaskId) != null
                && TaskState.TASK_STATE_FAILED == store.get(firstTaskId).status().state()
                && store.currentExecutionClaim(firstTaskId) == null),
                "the booted scanner terminalizes an expired owner without any incoming request");
        assertNull(store.currentExecutionClaim(firstTaskId), "the scanner releases only its exact recovery claim");
        assertFalse(store.validateExecutionClaim(previousOwner), "the expired token stays fenced");

        handler.closePublicationReconciler();
        assertFalse(handler.isExecutionRecoveryActive(), "the scanner stops with the handler lifecycle");

        // Restart with no incoming request: a fresh handler boots a fresh scanner against the same store.
        String secondTaskId = "boot-scan-task-2";
        store.save(activeTask(secondTaskId), false);
        queues.createOrTap(secondTaskId);
        store.acquireExecutionClaim(secondTaskId, "expired-owner-after-restart", ExecutionClaim.Mode.ORDINARY,
                Duration.ofSeconds(30)).orElseThrow();
        clock.advance(Duration.ofMinutes(1));
        DefaultRequestHandler restarted = DefaultRequestHandler.builder().agentExecutor(liveExecutor())
                .taskStore(store).queueManager(queues).mainEventBusProcessor(processor).executor(Runnable::run)
                .eventConsumerExecutor(Runnable::run).build();
        try {
            assertTrue(restarted.isExecutionRecoveryActive(),
                    "a restarted handler boots its scanner with no incoming request");
            assertTrue(awaitBounded(() -> store.get(secondTaskId) != null
                    && TaskState.TASK_STATE_FAILED == store.get(secondTaskId).status().state()
                    && store.currentExecutionClaim(secondTaskId) == null),
                    "the restarted scanner recovers another expired owner without any request");
            assertNull(store.currentExecutionClaim(secondTaskId));
        } finally {
            restarted.closePublicationReconciler();
        }
        assertFalse(restarted.isExecutionRecoveryActive());
    }

    @Test
    void scannerBootsForExpiredOwnerRecoveryOnlyEligibilityWhileLiveAdmissionStaysDisabled() {
        // A store that opts into expired-owner recovery without live admission still boots the scanner.
        InMemoryTaskStore recoveryOnly = new InMemoryTaskStore(false) {
            @Override
            public boolean expiredOwnerRecoveryEnabled() {
                return true;
            }
        };
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(recoveryOnly, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, recoveryOnly, PushNotificationSender.NOOP,
                queues);
        assertFalse(recoveryOnly.liveCohortEnabled(), "live admission stays disabled");
        assertTrue(recoveryOnly.expiredOwnerRecoveryEnabled(),
                "the store opts into expired-owner recovery only");
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(liveExecutor())
                .taskStore(recoveryOnly).queueManager(queues).mainEventBusProcessor(processor).executor(Runnable::run)
                .eventConsumerExecutor(Runnable::run).build();
        try {
            assertTrue(handler.isExecutionRecoveryActive(),
                    "expired-owner recovery alone boots the handler scanner");
        } finally {
            handler.closePublicationReconciler();
        }
        assertFalse(handler.isExecutionRecoveryActive());

        // The production default stays unchanged: a fully disabled store boots no scanner.
        InMemoryTaskStore disabled = new InMemoryTaskStore(false);
        MainEventBus disabledBus = new MainEventBus();
        InMemoryQueueManager disabledQueues = new InMemoryQueueManager(disabled, disabledBus);
        DefaultRequestHandler plain = DefaultRequestHandler.builder().agentExecutor(liveExecutor())
                .taskStore(disabled).queueManager(disabledQueues)
                .mainEventBusProcessor(new MainEventBusProcessor(disabledBus, disabled,
                        PushNotificationSender.NOOP, disabledQueues))
                .executor(Runnable::run).eventConsumerExecutor(Runnable::run).build();
        try {
            assertFalse(plain.isExecutionRecoveryActive(),
                    "a store without the expired-owner recovery cohort boots no scanner");
        } finally {
            plain.closePublicationReconciler();
        }
    }

    private static boolean awaitBounded(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.getAsBoolean();
    }

    private static Task activeTask(String taskId) {
        return Task.builder().id(taskId).contextId(taskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
    }

    private static LiveAgentExecutor liveExecutor() {
        return new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, AgentEmitter emitter) {
                // Ordinary entry remains available; this test drives no request.
            }

            @Override
            public void executeLive(RequestContext context, AgentEmitter emitter, LiveInputSession session) {
                session.markReady();
            }
        };
    }

    private static RequestContext context() {
        return new RequestContext.Builder().setTaskId(TASK_ID).setContextId(CONTEXT_ID).build();
    }

    private static RequestContext context(String taskId, String contextId) {
        return new RequestContext.Builder().setTaskId(taskId).setContextId(contextId).build();
    }
}
