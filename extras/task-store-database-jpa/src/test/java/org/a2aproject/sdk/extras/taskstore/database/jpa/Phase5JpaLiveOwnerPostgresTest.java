package org.a2aproject.sdk.extras.taskstore.database.jpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import org.a2aproject.sdk.extras.common.events.TaskFinalizedEvent;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.events.QueueManager;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenParams;
import org.a2aproject.sdk.server.requesthandlers.LiveRequestExchange;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.ExecutionClaimConflictException;
import org.a2aproject.sdk.server.tasks.MutationPlan;
import org.a2aproject.sdk.server.tasks.ProcessLocalExecutionRecovery;
import org.a2aproject.sdk.server.tasks.TaskCommitSlot;
import org.a2aproject.sdk.server.tasks.TaskCommitSlotCallback;
import org.a2aproject.sdk.server.tasks.TaskMutation;
import org.a2aproject.sdk.server.tasks.TaskMutationNotCommittedException;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.eclipse.microprofile.config.ConfigProvider;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;

/** PostgreSQL claim transaction tests with independent backends and bounded lock observation. */
@QuarkusTest
@TestProfile(JpaTaskExecutionOwnerPostgresProfile.class)
@DisabledIfSystemProperty(named = "skipDockerTests", matches = "true")
public class Phase5JpaLiveOwnerPostgresTest {

    private static final Duration LEASE = Duration.ofSeconds(30);

    @Inject
    JpaTaskExecutionOwnerTransactions owners;

    @Inject
    JpaDatabaseTaskStore store;

    @Inject
    JpaTaskMigration migration;

    @Inject
    JpaTaskExecutionOwnerTestTransactions transactions;

    @Inject
    @DataSource("a2a-java")
    AgroalDataSource dataSource;

    @Inject
    QueueManager queues;

    @Inject
    MainEventBusProcessor processor;

    @BeforeAll
    static void installProductionOwnerSchemaAndWriterEpoch() throws IOException, SQLException {
        String ddl;
        try (var input = Phase5JpaLiveOwnerPostgresTest.class.getResourceAsStream(
                "/META-INF/a2a-task-execution-owner-schema.sql")) {
            assertNotNull(input);
            ddl = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection connection = DriverManager.getConnection(JpaTaskExecutionOwnerDatabaseResource.jdbcUrl(),
                JpaTaskExecutionOwnerDatabaseResource.username(), JpaTaskExecutionOwnerDatabaseResource.password());
                Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE a2a_task_execution_owners");
            for (String sql : ddl.split(";")) {
                if (!sql.isBlank()) {
                    statement.execute(sql.trim());
                }
            }
            statement.executeUpdate("INSERT INTO a2a_writer_epoch (epoch_id, epoch) VALUES (1, 2)");
        }
    }

    @Test
    void firstClaimSerializesBothModeOrdersAndLeavesNoTask() throws Exception {
        assertFirstClaimOrder("first-live", ExecutionClaim.Mode.LIVE, ExecutionClaim.Mode.ORDINARY);
        assertFirstClaimOrder("first-ordinary", ExecutionClaim.Mode.ORDINARY, ExecutionClaim.Mode.LIVE);
    }

    @Test
    void waiterAcquiresAfterFirstClaimTransactionRollsBack() throws Exception {
        String taskId = "first-rollback";
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger firstPid = new AtomicInteger();
        AtomicReference<ExecutionClaim> firstClaim = new AtomicReference<>();
        AtomicInteger waiterPid = new AtomicInteger();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<ExecutionClaim> holder = workers.submit(() -> transactions.claimAndHold(taskId, "live-a",
                    ExecutionClaim.Mode.LIVE, acquired, finish, firstPid, firstClaim, true));
            await(acquired);
            Future<Optional<ExecutionClaim>> waiter = workers.submit(() -> transactions.acquireAndReportPid(taskId,
                    "ordinary-b", ExecutionClaim.Mode.ORDINARY, LEASE, waiterPid));
            awaitBlocked(waiterPid, firstPid.get());
            finish.countDown();
            assertThrowsExecutionFailure(holder);
            ExecutionClaim acquiredByWaiter = waiter.get(10, TimeUnit.SECONDS).orElseThrow();
            assertEquals(1, acquiredByWaiter.epoch(), "rolled-back anchor and claim must not consume an epoch");
            assertEquals(ExecutionClaim.Mode.ORDINARY, acquiredByWaiter.mode());
            assertNull(readTask(taskId), "claim rollback/wait must not materialize a Task");
        } finally {
            finish.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void renewalBlockedOnAnchorFailsWhenExactLeaseExpires() throws Exception {
        String taskId = "blocked-renewal-expiry";
        Duration shortLease = Duration.ofSeconds(4);
        ExecutionClaim original = owners.acquire(taskId, "live-owner", ExecutionClaim.Mode.LIVE, shortLease)
                .orElseThrow();
        assertTrue(databaseTimeBefore(original.expiresAt()), "the exact token must be valid before the wait starts");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        AtomicInteger holderPid = new AtomicInteger();
        AtomicInteger renewalPid = new AtomicInteger();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> holder = workers.submit(() -> transactions.lockAnchorAndHold(taskId, locked, releaseLock,
                    holderPid));
            await(locked);
            assertTrue(databaseTimeBefore(original.expiresAt()), "the holder must lock before lease expiry");
            Future<Optional<ExecutionClaim>> renewal = workers.submit(() -> transactions.renewAndReportPid(original,
                    LEASE, renewalPid));
            awaitBlocked(renewalPid, holderPid.get());
            assertTrue(databaseTimeBefore(original.expiresAt()), "renewal must be waiting while its token is valid");
            awaitDatabaseDeadline(original.expiresAt());
            assertEquals(original, owners.current(taskId).orElseThrow(),
                    "the exact persisted token fields remain unchanged while renewal waits");
            assertOwnerRow(taskId, original.epoch(), original.owner(), original.mode().name(),
                    Timestamp.from(original.expiresAt()), false);

            releaseLock.countDown();
            holder.get(10, TimeUnit.SECONDS);
            assertTrue(renewal.get(10, TimeUnit.SECONDS).isEmpty(),
                    "renewal must sample database time after it obtains the anchor lock");
            assertEquals(original, owners.current(taskId).orElseThrow());
            ExecutionClaim recovery = owners.fenceExpired(original, "recovery-after-renewal", LEASE).orElseThrow();
            assertEquals(original.epoch() + 1, recovery.epoch());
        } finally {
            releaseLock.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void renewalRequiresExactTokenAndReleaseRetainsEpochAnchor() throws Exception {
        String taskId = "renew-release";
        ExecutionClaim first = owners.acquire(taskId, "ordinary", ExecutionClaim.Mode.ORDINARY, LEASE).orElseThrow();
        ExecutionClaim renewed = owners.renew(first, LEASE).orElseThrow();

        assertEquals(first.epoch(), renewed.epoch());
        assertTrue(renewed.expiresAt().isAfter(first.expiresAt()));
        assertFalse(owners.validate(first), "the prior exact deadline is stale after renewal");
        assertFalse(owners.release(first), "late cleanup cannot release a renewed token");
        assertTrue(owners.validate(renewed));

        assertTrue(owners.release(renewed));
        assertTrue(owners.current(taskId).isEmpty());
        assertOwnerRow(taskId, first.epoch(), null, null, null, false);

        ExecutionClaim replacement = owners.acquire(taskId, "live", ExecutionClaim.Mode.LIVE, LEASE).orElseThrow();
        assertEquals(first.epoch() + 1, replacement.epoch());
        assertFalse(owners.release(renewed), "released exact token cannot remove a replacement");
    }

    @Test
    void staleScanCannotFenceAnExpiredRenewedClaim() throws Exception {
        String taskId = "stale-scan-renewal";
        ExecutionClaim original = owners.acquire(taskId, "owner", ExecutionClaim.Mode.ORDINARY, LEASE).orElseThrow();

        // Preserve the old exact token, then expire the renewed incarnation. A stale scan token must not fence it.
        ExecutionClaim renewed = owners.renew(original, LEASE).orElseThrow();
        transactions.expireUnstarted(taskId);
        ExecutionClaim expiredRenewed = owners.current(taskId).orElseThrow();
        assertEquals(renewed.owner(), expiredRenewed.owner());
        assertEquals(renewed.mode(), expiredRenewed.mode());
        assertEquals(renewed.epoch(), expiredRenewed.epoch());
        assertNotEquals(renewed.expiresAt(), expiredRenewed.expiresAt(),
                "fixture expiry changes only the persisted deadline after renewal");
        assertTrue(owners.fenceExpired(original, "recovery", LEASE).isEmpty(),
                "a stale pre-renewal scan token cannot fence the expired current incarnation");
        assertEquals(expiredRenewed, owners.current(taskId).orElseThrow());

        ExecutionClaim scanCandidate = expiredCandidate(taskId);
        assertEquals(expiredRenewed, scanCandidate);
        ExecutionClaim recovery = owners.fenceExpired(scanCandidate, "recovery", LEASE).orElseThrow();
        assertEquals(renewed.epoch() + 1, recovery.epoch());
    }

    @Test
    void expiredStartedClaimNeedsRecovery() throws Exception {
        String taskId = "expired-started-claim";
        ExecutionClaim expiring = owners.acquire(taskId, "owner-2", ExecutionClaim.Mode.LIVE, LEASE).orElseThrow();
        transactions.expireAndStart(taskId);
        ExecutionClaim expiredExact = owners.current(taskId).orElseThrow();
        assertEquals(expiring.owner(), expiredExact.owner());
        assertEquals(expiring.mode(), expiredExact.mode());
        assertEquals(expiring.epoch(), expiredExact.epoch());
        assertTrue(owners.renew(expiredExact, LEASE).isEmpty(), "expired exact token cannot renew");
        assertFalse(owners.release(expiredExact), "expired started work remains reserved for recovery");
        assertEquals(expiredExact, owners.current(taskId).orElseThrow(),
                "failed release keeps the exact claim occupied");
        ExecutionClaim recovery = owners.fenceExpired(expiredCandidate(taskId), "recovery-2", LEASE).orElseThrow();
        assertEquals(ExecutionClaim.Mode.RECOVERY, recovery.mode());
        assertEquals(expiring.epoch() + 1, recovery.epoch());
    }

    @Test
    void expiredUnstartedClaimCannotBeReleasedAndCanBeFenced() throws Exception {
        String taskId = "expired-unstarted-claim";
        ExecutionClaim original = owners.acquire(taskId, "owner", ExecutionClaim.Mode.ORDINARY, LEASE).orElseThrow();
        transactions.expireUnstarted(taskId);

        ExecutionClaim expiredExact = owners.current(taskId).orElseThrow();
        assertEquals(original.owner(), expiredExact.owner());
        assertEquals(original.mode(), expiredExact.mode());
        assertEquals(original.epoch(), expiredExact.epoch());
        assertNotEquals(original.expiresAt(), expiredExact.expiresAt());
        assertFalse(owners.release(expiredExact), "expired unstarted claims also remain reserved for recovery");
        assertEquals(expiredExact, owners.current(taskId).orElseThrow(),
                "release must leave an expired exact claim occupied");
        assertOwnerRow(taskId, expiredExact.epoch(), expiredExact.owner(), expiredExact.mode().name(),
                Timestamp.from(expiredExact.expiresAt()), false);

        ExecutionClaim candidate = expiredCandidate(taskId);
        assertEquals(expiredExact, candidate);
        ExecutionClaim recovery = owners.fenceExpired(expiredExact, "recovery-unstarted", LEASE).orElseThrow();
        assertEquals(ExecutionClaim.Mode.RECOVERY, recovery.mode());
        assertEquals(expiredExact.epoch() + 1, recovery.epoch());
    }

    @Test
    void startExecutionClaimPersistsTheExecutionStartTransitionExactlyOnce() throws Exception {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        store.save(JpaAtomicTaskMutationTest.task(taskId, 3, TaskState.TASK_STATE_WORKING), false);
        store.readSnapshot(taskId);
        ExecutionClaim live = owners.acquire(taskId, "start-owner", ExecutionClaim.Mode.LIVE, LEASE)
                .orElseThrow();

        assertTrue(store.startExecutionClaim(live));
        assertOwnerRow(taskId, live.epoch(), live.owner(), live.mode().name(),
                Timestamp.from(live.expiresAt()), true);
        assertFalse(store.startExecutionClaim(live), "the started transition happens exactly once per incarnation");

        ExecutionClaim renewed = store.renewExecutionClaim(live, LEASE).orElseThrow();
        assertEquals(live.epoch(), renewed.epoch(), "renewal retains the owner epoch");
        assertTrue(renewed.expiresAt().isAfter(live.expiresAt()));
        assertFalse(store.validateExecutionClaim(live), "the pre-renewal exact token is stale");
        assertFalse(store.startExecutionClaim(live), "a stale token cannot start execution");
        assertFalse(store.startExecutionClaim(renewed),
                "the persisted started marker survives renewal of the same incarnation");

        transactions.expireUnstarted(taskId);
        ExecutionClaim expired = owners.current(taskId).orElseThrow();
        assertFalse(store.startExecutionClaim(expired), "an expired token cannot start execution");
        assertOwnerRow(taskId, expired.epoch(), expired.owner(), expired.mode().name(),
                Timestamp.from(expired.expiresAt()), false);
    }

    @Test
    void underExecutionClaimGateLetsNestedRenewalProceedWithoutSelfBlocking() {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        ExecutionClaim claim = owners.acquire(taskId, "gate-owner", ExecutionClaim.Mode.ORDINARY, LEASE)
                .orElseThrow();

        // A JDBC lock across the generic underExecutionClaim supplier would self-block the nested REQUIRES_NEW
        // renewal; the process-local reentrant per-task gate lets it proceed on the same thread.
        Optional<ExecutionClaim> nested = store.underExecutionClaim(claim,
                () -> store.renewExecutionClaim(claim, LEASE).orElseThrow());
        assertTrue(nested.isPresent(), "the gate must not self-block a nested renewal");
        assertEquals(claim.epoch(), nested.get().epoch());
        assertTrue(nested.get().expiresAt().isAfter(claim.expiresAt()));
        assertFalse(store.validateExecutionClaim(claim));
        assertTrue(store.validateExecutionClaim(nested.get()));
        assertTrue(store.compareAndReleaseExecutionClaim(nested.get()));
    }

    @Test
    void explicitExactRevocationFencesAnUnexpiredOwnerAndSettlesUnknownOutcomes() throws Exception {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        ExecutionClaim healthy = owners.acquire(taskId, "healthy-owner", ExecutionClaim.Mode.LIVE, LEASE)
                .orElseThrow();
        assertTrue(owners.validate(healthy));
        assertTrue(store.expiredExecutionClaims(32).stream().noneMatch(candidate -> candidate.taskId().equals(taskId)),
                "an unexpired owner is not an expired-scan candidate");

        // Explicit exact revocation (handoff failure with a healthy owner) fences before expiry.
        ExecutionClaim recovery = store.fenceExecutionClaim(healthy, "recovery-explicit", LEASE).orElseThrow();
        assertEquals(ExecutionClaim.Mode.RECOVERY, recovery.mode());
        assertEquals(healthy.epoch() + 1, recovery.epoch());
        assertEquals(recovery, owners.current(taskId).orElseThrow());
        assertFalse(owners.validate(healthy), "the fenced token loses admission");

        assertTrue(store.beginExecutionRecovery(recovery), "the exact recovery claim can begin an attempt");
        assertFalse(store.beginExecutionRecovery(recovery), "only one in-process attempt at a time");
        store.finishExecutionRecovery(recovery, true);
        assertTrue(store.beginExecutionRecovery(recovery), "finishing clears the attempt marker");
        store.finishExecutionRecovery(recovery, false);
        assertTrue(store.compareAndReleaseExecutionClaim(recovery));

        // Unknown-outcome settlement replaces the exact failed token with a higher RECOVERY epoch.
        ExecutionClaim unknown = owners.acquire(taskId, "unknown-owner", ExecutionClaim.Mode.ORDINARY, LEASE)
                .orElseThrow();
        ExecutionClaim settled = store.settleUnknownExecutionClaim(unknown);
        assertNotNull(settled, "the exact failed token is settled into recovery");
        assertEquals(ExecutionClaim.Mode.RECOVERY, settled.mode());
        assertEquals(unknown.epoch() + 1, settled.epoch());
        assertNull(store.settleUnknownExecutionClaim(unknown),
                "a second settlement cannot fence the replacement claim");
        assertTrue(store.compareAndReleaseExecutionClaim(settled));

        // A stale pre-renewal token can neither fence nor settle a renewed owner.
        String renewedTaskId = JpaAtomicTaskMutationTest.id();
        ExecutionClaim original = owners.acquire(renewedTaskId, "renew-owner", ExecutionClaim.Mode.ORDINARY,
                LEASE).orElseThrow();
        ExecutionClaim renewed = owners.renew(original, LEASE).orElseThrow();
        assertTrue(store.fenceExecutionClaim(original, "recovery-stale", LEASE).isEmpty());
        assertNull(store.settleUnknownExecutionClaim(original));
        assertEquals(renewed, owners.current(renewedTaskId).orElseThrow());
        assertTrue(store.compareAndReleaseExecutionClaim(renewed));
    }

    @Test
    void expiredOwnerRecoveryTerminalizesThroughTheScannerWithProcessorFallback() throws Exception {
        migration.activate(2);
        cleanExecutionOwnerTable();
        String taskId = JpaAtomicTaskMutationTest.id();
        Task active = JpaAtomicTaskMutationTest.task(taskId, 4, TaskState.TASK_STATE_WORKING);
        store.save(active, false);
        store.readSnapshot(taskId);
        owners.acquire(taskId, "dying-owner", ExecutionClaim.Mode.ORDINARY, LEASE).orElseThrow();
        transactions.expireAndStart(taskId);
        queues.createOrTap(taskId);

        ProcessLocalExecutionRecovery recovery = new ProcessLocalExecutionRecovery(store, processor);
        try {
            ExecutionClaim candidate = store.expiredExecutionClaims(32).stream()
                    .filter(expired -> expired.taskId().equals(taskId)).findFirst().orElseThrow();
            assertNull(store.recoveryPublicationTarget(candidate),
                    "no local publication target survived for this claim; the scanner must use its processor");
            recovery.scanExpiredClaims();

            Task terminal = store.get(taskId);
            assertEquals(TaskState.TASK_STATE_FAILED, terminal.status().state(),
                    "recovery appends FAILED for an active task");
            assertEquals(active.generation() + 1, terminal.generation(),
                    "recovery appends one status without rewriting preserved history");
            assertNull(store.currentExecutionClaim(taskId),
                    "the scanner releases only its exact recovery claim");

            // A missing task receives no synthetic update.
            String absentId = JpaAtomicTaskMutationTest.id();
            owners.acquire(absentId, "ghost-owner", ExecutionClaim.Mode.ORDINARY, LEASE).orElseThrow();
            transactions.expireUnstarted(absentId);
            recovery.scanExpiredClaims();
            assertNull(store.get(absentId));
            assertNull(store.currentExecutionClaim(absentId));

            // An already-terminal task receives no synthetic update either.
            String doneId = JpaAtomicTaskMutationTest.id();
            Task completed = JpaAtomicTaskMutationTest.task(doneId, 2, TaskState.TASK_STATE_COMPLETED);
            store.save(completed, false);
            store.readSnapshot(doneId);
            owners.acquire(doneId, "done-owner", ExecutionClaim.Mode.ORDINARY, LEASE).orElseThrow();
            transactions.expireUnstarted(doneId);
            recovery.scanExpiredClaims();
            assertEquals(completed, store.get(doneId));
            assertNull(store.currentExecutionClaim(doneId));

            // A corrupted task stays occupied with the failure retained for a bounded retry.
            String corruptId = JpaAtomicTaskMutationTest.id();
            store.save(JpaAtomicTaskMutationTest.task(corruptId, 3, TaskState.TASK_STATE_WORKING), false);
            store.readSnapshot(corruptId);
            owners.acquire(corruptId, "corrupt-owner", ExecutionClaim.Mode.ORDINARY, LEASE).orElseThrow();
            transactions.expireAndStart(corruptId);
            corruptTaskRow(corruptId);
            recovery.scanExpiredClaims();
            ExecutionClaim retained = store.currentExecutionClaim(corruptId);
            assertNotNull(retained, "an unreadable task stays occupied for a bounded retry");
            assertEquals(ExecutionClaim.Mode.RECOVERY, retained.mode());
        } finally {
            recovery.close();
        }
    }

    @Test
    void handlerBootsTheExpiredOwnerScannerWhileLiveAdmissionStaysDisabled() throws Exception {
        migration.activate(2);
        cleanExecutionOwnerTable();
        assertFalse(store.liveCohortEnabled(), "durable live admission stays disabled");
        assertTrue(store.expiredOwnerRecoveryEnabled(),
                "the guarded cohort recovers already-recorded eligible expired owners");
        DefaultRequestHandler handler = handlerBuilder(mock(LiveAgentExecutor.class)).build();
        try {
            assertTrue(handler.isExecutionRecoveryActive(),
                    "the handler boots the expired-owner scanner while live admission stays disabled");

            String taskId = JpaAtomicTaskMutationTest.id();
            Task active = JpaAtomicTaskMutationTest.task(taskId, 4, TaskState.TASK_STATE_WORKING);
            store.save(active, false);
            store.readSnapshot(taskId);
            queues.createOrTap(taskId);
            ExecutionClaim previousOwner = owners.acquire(taskId, "dying-process-owner",
                    ExecutionClaim.Mode.ORDINARY, LEASE).orElseThrow();
            transactions.expireAndStart(taskId);

            assertTrue(awaitBounded(() -> store.get(taskId) != null
                    && TaskState.TASK_STATE_FAILED == store.get(taskId).status().state()
                    && store.currentExecutionClaim(taskId) == null),
                    "the booted scanner terminalizes an already-recorded eligible expired owner with no request");
            Task terminal = store.get(taskId);
            assertEquals(active.generation() + 1, terminal.generation(),
                    "recovery appends one FAILED status without rewriting committed history");
            assertEquals(active.contextId(), terminal.contextId(), "committed task identity is preserved");
            assertNull(store.currentExecutionClaim(taskId), "the scanner releases only its exact recovery claim");

            // No repeated consumption: further periodic scans leave the terminal task and released claim untouched.
            TaskSnapshot stable = store.readSnapshot(taskId);
            Thread.sleep(2_500);
            assertEquals(stable, store.readSnapshot(taskId),
                    "repeated scans append nothing to the recovered terminal task");
            assertNull(store.currentExecutionClaim(taskId));
            assertTrue(store.expiredExecutionClaims(32).stream().noneMatch(c -> c.taskId().equals(taskId)),
                    "the released claim is not returned to any later scan");

            // Stale output/refusal: the expired owner token cannot submit any mutation after recovery.
            AtomicInteger plans = new AtomicInteger();
            assertThrows(TaskMutationNotCommittedException.class, () -> store.mutateWithExecutionClaim(taskId,
                    previousOwner, current -> {
                        plans.incrementAndGet();
                        return JpaAtomicTaskMutationTest.plan(taskId, 5);
                    }, (slot, mutation) -> {
                    }));
            assertEquals(0, plans.get(), "a stale expired owner token is refused before planning");
            assertEquals(stable, store.readSnapshot(taskId));

            // The scanner cohort never enables durable LIVE admission.
            assertTrue(store.acquireExecutionClaim(JpaAtomicTaskMutationTest.id(), "live-owner",
                    ExecutionClaim.Mode.LIVE, LEASE).isEmpty(),
                    "durable LIVE admission stays refused while the scanner is active");
        } finally {
            handler.closePublicationReconciler();
        }
        assertFalse(handler.isExecutionRecoveryActive(), "the scanner stops with the handler lifecycle");
    }

    @Test
    void expiredOnlyScanFencingRefusesRenewedAndUnexpiredOwners() throws Exception {
        migration.activate(2);
        cleanExecutionOwnerTable();
        assertFalse(store.liveCohortEnabled());
        assertTrue(store.expiredOwnerRecoveryEnabled());
        String taskId = JpaAtomicTaskMutationTest.id();
        ExecutionClaim original = owners.acquire(taskId, "scan-owner", ExecutionClaim.Mode.ORDINARY, LEASE)
                .orElseThrow();

        assertTrue(store.fenceExpiredExecutionClaim(original, "recovery", LEASE).isEmpty(),
                "expired-only scan fencing never revokes the current unexpired owner");
        assertEquals(original, owners.current(taskId).orElseThrow());

        ExecutionClaim renewed = owners.renew(original, LEASE).orElseThrow();
        assertTrue(store.fenceExpiredExecutionClaim(original, "recovery", LEASE).isEmpty(),
                "a stale pre-renewal scan token cannot fence the renewed owner");
        assertEquals(renewed, owners.current(taskId).orElseThrow());

        transactions.expireUnstarted(taskId);
        ExecutionClaim expiredRenewed = owners.current(taskId).orElseThrow();
        ExecutionClaim recovery = store.fenceExpiredExecutionClaim(expiredRenewed, "recovery", LEASE).orElseThrow();
        assertEquals(ExecutionClaim.Mode.RECOVERY, recovery.mode());
        assertEquals(renewed.epoch() + 1, recovery.epoch());

        assertTrue(store.fenceExpiredExecutionClaim(expiredRenewed, "recovery-again", LEASE).isEmpty(),
                "a repeated fence of the consumed candidate is refused: no repeated consumption");
        assertEquals(recovery, owners.current(taskId).orElseThrow());
        assertTrue(store.compareAndReleaseExecutionClaim(recovery));
        assertTrue(owners.current(taskId).isEmpty());
    }

    private static boolean awaitBounded(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(50);
        }
        return condition.getAsBoolean();
    }

    private void cleanExecutionOwnerTable() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM a2a_task_execution_owners");
        }
    }

    private void corruptTaskRow(String taskId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE a2a_tasks SET task_data = '{not json' WHERE task_id = ?")) {
            statement.setString(1, taskId);
            assertEquals(1, statement.executeUpdate());
        }
    }

    @Test
    void occupiedClaimAndIdleEpochSurviveRestartedFactoryWithSchemaGenerationDisabled() throws Exception {
        String taskId = "restart-persistence";
        insertTask(taskId);
        ExecutionClaim occupied = owners.acquire(taskId, "ordinary", ExecutionClaim.Mode.ORDINARY, LEASE).orElseThrow();

        StandardServiceRegistry restartedRegistry = openRestartedRegistry();
        try (SessionFactory restartedFactory = new MetadataSources(restartedRegistry)
                .addAnnotatedClass(JpaTaskExecutionOwner.class).buildMetadata().buildSessionFactory();
                Session restartedContext = restartedFactory.openSession()) {
            JpaTaskExecutionOwner row = restartedContext.find(JpaTaskExecutionOwner.class, taskId);
            assertNotNull(row, "an independently opened persistence context sees the occupied durable claim");
            assertEquals(occupied.epoch(), row.getOwnerEpoch());
            assertEquals(occupied.owner(), row.getOwnerId());
            assertEquals(occupied.mode().name(), row.getMode());
            assertEquals(occupied.expiresAt(), row.getExpiresAt());
        } finally {
            StandardServiceRegistryBuilder.destroy(restartedRegistry);
        }

        assertTrue(owners.release(occupied));
        deleteTask(taskId);
        insertTask(taskId);

        restartedRegistry = openRestartedRegistry();
        try (SessionFactory restartedFactory = new MetadataSources(restartedRegistry)
                .addAnnotatedClass(JpaTaskExecutionOwner.class).buildMetadata().buildSessionFactory();
                Session restartedContext = restartedFactory.openSession()) {
            JpaTaskExecutionOwner row = restartedContext.find(JpaTaskExecutionOwner.class, taskId);
            assertNotNull(row, "the idle high-water anchor survives Task deletion and recreation");
            assertEquals(occupied.epoch(), row.getOwnerEpoch());
            assertNull(row.getOwnerId());
            assertNull(row.getMode());
            assertNull(row.getExpiresAt());
            assertFalse(row.isStarted());
        } finally {
            StandardServiceRegistryBuilder.destroy(restartedRegistry);
        }

        ExecutionClaim next = owners.acquire(taskId, "live", ExecutionClaim.Mode.LIVE, LEASE).orElseThrow();
        assertEquals(occupied.epoch() + 1, next.epoch());
        deleteTask(taskId);
    }

    @Test
    void productionSchemaRejectsMalformedOccupiedRows() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                    "INSERT INTO a2a_task_execution_owners "
                            + "(task_id, owner_epoch, owner_id, mode, expires_at, started) "
                            + "VALUES ('malformed-null-mode', 1, 'owner', NULL, clock_timestamp(), FALSE)"));
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                    "INSERT INTO a2a_task_execution_owners "
                            + "(task_id, owner_epoch, owner_id, mode, expires_at, started) "
                            + "VALUES ('malformed-blank-owner', 1, ' ', 'LIVE', clock_timestamp(), FALSE)"));
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                    "INSERT INTO a2a_task_execution_owners "
                            + "(task_id, owner_epoch, owner_id, mode, expires_at, started) "
                            + "VALUES ('malformed-tab-owner', 1, E'\\t', 'LIVE', clock_timestamp(), FALSE)"));
        }
    }

    @Test
    void handlerCannotAdmitDurableLiveOwnerWithWriteGuardsEnabled() throws Exception {
        assertTrue(ConfigProvider.getConfig().getValue("a2a.execution.live-cohort.enabled", Boolean.class));
        assertTrue(owners.postgresSchemaInstalled());
        var capabilities = store.authorityCapabilities();
        assertEquals(2L, capabilities.storageEpoch());
        assertEquals(capabilities.storageEpoch(), capabilities.nodeEpoch());
        assertTrue(capabilities.migrationComplete());

        LiveAgentExecutor executor = mock(LiveAgentExecutor.class);
        AtomicInteger executorLookups = new AtomicInteger();
        DefaultRequestHandler handler = handlerBuilder(executor).agentExecutorRouter(tenant -> {
            executorLookups.incrementAndGet();
            return executor;
        }).build();
        try {
            SendInputParams input = SendInputParams.builder().message(Message.builder()
                    .messageId("guarded-jpa-opener").role(Message.Role.ROLE_USER)
                    .parts(new TextPart("open")).build()).build();

            long before = ownerAnchorCount();
            try (LiveRequestExchange exchange = handler.onOpenLiveExchange(
                    new ServerCallContext(null, Map.of(), Set.of(), "1.1"))) {
                assertThrows(UnsupportedOperationError.class, () -> exchange.open(LiveOpenParams.input(input)));
                assertFalse(exchange.isBound());
            }
            assertEquals(1, executorLookups.get(), "the opener reached live executor selection");
            assertEquals(before, ownerAnchorCount(), "even an acquired and released claim would leave an anchor");
            verifyNoInteractions(executor);
            assertFalse(store.liveCohortEnabled());
            String direct = JpaAtomicTaskMutationTest.id();
            assertTrue(store.acquireExecutionClaim(direct, "live-owner", ExecutionClaim.Mode.LIVE, LEASE)
                    .isEmpty());
            assertOwnerRowNotVisible(direct, "the store admission API must also leave no durable anchor");
        } finally {
            // The booted expired-owner scanner must not leak into later tests of this shared store.
            handler.closePublicationReconciler();
        }
    }

    @Test
    void artifactOnlyInputAllowsOrdinaryOwnerWhileRawWritersRefuseIt() throws Exception {
        assertArtifactOnlyArbitration(ExecutionClaim.Mode.ORDINARY);
    }

    @Test
    void artifactOnlyInputRefusesLiveOwnerIncludingAfterExpiry() throws Exception {
        assertArtifactOnlyArbitration(ExecutionClaim.Mode.LIVE);
    }

    private void assertArtifactOnlyArbitration(ExecutionClaim.Mode mode) throws Exception {
        String taskId = JpaAtomicTaskMutationTest.id();
        Task task = JpaAtomicTaskMutationTest.task(taskId, 4, TaskState.TASK_STATE_WORKING);
        store.save(task, false);
        TaskSnapshot before = store.readSnapshot(taskId);
        ExecutionClaim claim = owners.acquire(taskId, "execution-owner", mode, LEASE).orElseThrow();
        AtomicInteger rawPlans = new AtomicInteger();
        AtomicInteger rawReservations = new AtomicInteger();
        TaskMutation rawMutation = current -> {
            rawPlans.incrementAndGet();
            return JpaAtomicTaskMutationTest.plan(taskId, 5);
        };
        assertThrows(ExecutionClaimConflictException.class, () -> store.save(task, false));
        assertThrows(ExecutionClaimConflictException.class, () -> store.save(task, true));
        assertThrows(ExecutionClaimConflictException.class, () -> store.delete(taskId));
        assertThrows(ExecutionClaimConflictException.class, () -> store.mutate(taskId, rawMutation,
                (slot, mutation) -> rawReservations.incrementAndGet()));
        assertThrows(ExecutionClaimConflictException.class, () -> transactions.joinedRawMutation(taskId, rawMutation));
        assertEquals(0, rawPlans.get());
        assertEquals(0, rawReservations.get());
        assertEquals(before, store.readSnapshot(taskId));

        LiveAgentExecutor executor = mock(LiveAgentExecutor.class);
        DefaultRequestHandler handler = handlerBuilder(executor).build();
        try {
            ServerCallContext context = new ServerCallContext(null, Map.of(), Set.of(), "1.1");
            context.attachEffectiveAgentCard(null, AgentCard.builder()
                    .name("test").description("Test agent").version("1.0")
                    .supportedInterfaces(List.of()).skills(List.of())
                    .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text"))
                    .capabilities(AgentCapabilities.builder().userArtifacts(true).build()).build());
            Artifact artifact = Artifact.builder().artifactId("artifact")
                    .parts(List.of(new TextPart("payload", Map.of()))).build();
            SendInputParams input = SendInputParams.builder().artifactUpdates(List.of(TaskArtifactUpdateEvent.builder()
                    .taskId(taskId).contextId(task.contextId()).artifact(artifact).build())).build();
            if (mode == ExecutionClaim.Mode.ORDINARY) {
                Task updated = assertInstanceOf(Task.class, handler.onSendInput(input, context));
                assertEquals(5, updated.generation());
                assertEquals(artifact.artifactId(), updated.artifacts().get(0).artifactId());
                assertEquals(updated, store.readSnapshot(taskId).task());
                assertEquals(claim, owners.current(taskId).orElseThrow());
            } else {
                assertThrows(UnsupportedOperationError.class, () -> handler.onSendInput(input, context));
                transactions.expireUnstarted(taskId);
                assertFalse(owners.hasActiveClaim(taskId));
                assertEquals(claim.epoch(), expiredCandidate(taskId).epoch());
                assertThrows(UnsupportedOperationError.class, () -> handler.onSendInput(input, context));
                assertEquals(before, store.readSnapshot(taskId));
            }
            verifyNoInteractions(executor);
        } finally {
            // The booted expired-owner scanner must not leak into later tests of this shared store.
            handler.closePublicationReconciler();
        }
    }

    @Test
    void malformedOwnerRefusesClaimedAndUnclaimedWritesBeforePlanningOrReservation() throws Exception {
        String taskId = JpaAtomicTaskMutationTest.id();
        store.save(JpaAtomicTaskMutationTest.task(taskId, 4, TaskState.TASK_STATE_WORKING), false);
        TaskSnapshot before = store.readSnapshot(taskId);
        ExecutionClaim claim = owners.acquire(taskId, "execution-owner", ExecutionClaim.Mode.LIVE, LEASE)
                .orElseThrow();
        // The PostgreSQL constraint accepts this file separator as an owner ID. Java's isBlank rejects it.
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE a2a_task_execution_owners SET owner_id = chr(28) WHERE task_id = ?")) {
            statement.setString(1, taskId);
            assertEquals(1, statement.executeUpdate());
        }
        AtomicInteger plans = new AtomicInteger();
        AtomicInteger reservations = new AtomicInteger();
        TaskMutation mutation = current -> {
            plans.incrementAndGet();
            return JpaAtomicTaskMutationTest.plan(taskId, 5);
        };
        TaskCommitSlotCallback slots = (slot, proposed) -> reservations.incrementAndGet();
        assertMalformedOwnerRefusal(() -> store.mutateWithExecutionClaim(taskId, claim, mutation, slots));
        assertMalformedOwnerRefusal(() -> store.mutateWithoutExecutionClaim(taskId, mutation, slots));
        assertMalformedOwnerRefusal(() -> store.mutate(taskId, mutation, slots));
        assertEquals(0, plans.get());
        assertEquals(0, reservations.get());
        assertEquals(before, store.readSnapshot(taskId));
    }

    private static void assertMalformedOwnerRefusal(org.junit.jupiter.api.function.Executable write) {
        var refusal = assertThrows(TaskMutationNotCommittedException.class, write);
        assertInstanceOf(JpaTaskExecutionOwnerTransactions.MalformedExecutionOwnerException.class, refusal.getCause());
    }

    private DefaultRequestHandler.Builder handlerBuilder(LiveAgentExecutor executor) {
        return DefaultRequestHandler.builder().agentExecutor(executor).taskStore(store).queueManager(queues)
                .mainEventBusProcessor(processor).executor(Runnable::run).eventConsumerExecutor(Runnable::run)
                .authorizationRequired(false).committedEventLog(null);
    }

    private long ownerAnchorCount() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT count(*) FROM a2a_task_execution_owners")) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    @Test
    void replacedOwnerRejectsHeldProposalAndLaterDeltaBeforePlanningOrReservation() throws Exception {
        assertFalse(store.liveCohortEnabled(), "JPA live admission stays disabled in this slice");
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        store.save(JpaAtomicTaskMutationTest.task(taskId, 4, TaskState.TASK_STATE_WORKING), false);
        TaskSnapshot before = store.readSnapshot(taskId);
        ExecutionClaim obsolete = owners.acquire(taskId, "proposal-owner-a", ExecutionClaim.Mode.ORDINARY, LEASE)
                .orElseThrow();

        AtomicInteger plans = new AtomicInteger();
        AtomicInteger reservations = new AtomicInteger();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        TaskMutation fullTaskProposal = new TaskMutation() {
            @Override
            public MutationPlan plan(@org.jspecify.annotations.Nullable TaskSnapshot current) {
                plans.incrementAndGet();
                return JpaAtomicTaskMutationTest.plan(taskId, 5);
            }

            @Override
            public boolean isTaskProposal() {
                return true;
            }
        };
        TaskCommitSlotCallback slotCallback = (slot, mutation) -> reservations.incrementAndGet();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> staleProposal = worker.submit(() -> {
                held.countDown();
                awaitUnchecked(resume);
                store.mutateWithExecutionClaim(taskId, obsolete, fullTaskProposal, slotCallback);
            });
            await(held);

            assertTrue(owners.release(obsolete));
            ExecutionClaim current = owners.acquire(taskId, "proposal-owner-b", ExecutionClaim.Mode.LIVE, LEASE)
                    .orElseThrow();
            resume.countDown();
            assertInstanceOf(TaskMutationNotCommittedException.class, assertFutureFailure(staleProposal));

            TaskMutation staleDelta = currentTask -> {
                plans.incrementAndGet();
                return JpaAtomicTaskMutationTest.plan(taskId,
                        currentTask == null ? 1 : currentTask.task().generation() + 1);
            };
            assertThrows(TaskMutationNotCommittedException.class,
                    () -> store.mutateWithExecutionClaim(taskId, obsolete, staleDelta, slotCallback));
            assertEquals(0, plans.get(), "both stale writes must be rejected before planner invocation");
            assertEquals(0, reservations.get(), "stale writes must not reserve commit slots");
            assertEquals(before, store.readSnapshot(taskId), "data, generation and revision remain unchanged");

            TaskSnapshot refreshed = store.readWithExecutionClaim(taskId, current);
            assertEquals(before, refreshed, "the current token refreshes the authoritative revision and Task");
            AtomicReference<TaskCommitSlot> confirmedSlot = new AtomicReference<>();
            CommittedMutation accepted = store.mutateWithExecutionClaim(taskId, current, currentTask -> {
                assertEquals(refreshed, currentTask, "the valid delta plans from its refreshed snapshot");
                return JpaAtomicTaskMutationTest.plan(taskId, currentTask.task().generation() + 1);
            }, (slot, mutation) -> {
                reservations.incrementAndGet();
                confirmedSlot.set(slot);
            });
            assertEquals(before.task().generation() + 1, accepted.snapshot().task().generation());
            assertTrue(accepted.snapshot().revision().value() > before.revision().value());
            assertNotNull(confirmedSlot.get());
            assertTrue(confirmedSlot.get().isPublishable(), "slot confirmation follows successful transaction return");
            assertEquals(1, reservations.get());
        } finally {
            resume.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void absentTaskCreationUsesOwnerGuardAndCurrentTokenCanCreate() throws Exception {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        ExecutionClaim obsolete = owners.acquire(taskId, "opening-owner-a", ExecutionClaim.Mode.LIVE, LEASE)
                .orElseThrow();
        AtomicInteger plans = new AtomicInteger();
        AtomicInteger reservations = new AtomicInteger();
        TaskMutation openingInput = current -> {
            plans.incrementAndGet();
            return JpaAtomicTaskMutationTest.plan(taskId, 1);
        };
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> staleOpening = worker.submit(() -> {
                held.countDown();
                awaitUnchecked(resume);
                store.mutateWithExecutionClaim(taskId, obsolete, openingInput,
                        (slot, mutation) -> reservations.incrementAndGet());
            });
            await(held);
            assertTrue(owners.release(obsolete));
            ExecutionClaim current = owners.acquire(taskId, "opening-owner-b", ExecutionClaim.Mode.ORDINARY, LEASE)
                    .orElseThrow();
            resume.countDown();
            assertInstanceOf(TaskMutationNotCommittedException.class, assertFutureFailure(staleOpening));
            assertNull(store.readSnapshot(taskId), "refused opening input must not materialize a Task");
            assertEquals(0, plans.get());
            assertEquals(0, reservations.get());

            CommittedMutation created = store.mutateWithExecutionClaim(taskId, current, openingInput,
                    (slot, mutation) -> reservations.incrementAndGet());
            assertEquals(1, created.snapshot().task().generation());
            assertEquals(created.snapshot(), store.readSnapshot(taskId));
            assertEquals(1, plans.get());
            assertEquals(1, reservations.get());
        } finally {
            resume.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void recoveryModeTokenCannotSubmitAnOrdinaryTaskMutation() {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        store.save(JpaAtomicTaskMutationTest.task(taskId, 3, TaskState.TASK_STATE_WORKING), false);
        TaskSnapshot before = store.readSnapshot(taskId);
        ExecutionClaim ordinary = owners.acquire(taskId, "expiring-owner", ExecutionClaim.Mode.ORDINARY, LEASE)
                .orElseThrow();
        transactions.expireUnstarted(taskId);
        ExecutionClaim candidate = expiredCandidate(taskId);
        ExecutionClaim recovery = owners.fenceExpired(candidate, "recovery-owner", LEASE).orElseThrow();
        assertEquals(ExecutionClaim.Mode.RECOVERY, recovery.mode());
        AtomicInteger plans = new AtomicInteger();
        AtomicInteger reservations = new AtomicInteger();

        assertThrows(TaskMutationNotCommittedException.class, () -> store.mutateWithExecutionClaim(taskId,
                recovery, current -> {
                    plans.incrementAndGet();
                    return JpaAtomicTaskMutationTest.plan(taskId, 4);
                }, (slot, mutation) -> reservations.incrementAndGet()));
        assertEquals(0, plans.get(), "RECOVERY cannot enter the normal Task planner");
        assertEquals(0, reservations.get());
        assertEquals(before, store.readSnapshot(taskId));
        assertEquals(ordinary.epoch() + 1, recovery.epoch());
    }

    @Test
    void aCurrentExecutionTokenCannotOverrideAStaleWriterEpoch() throws Exception {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        store.save(JpaAtomicTaskMutationTest.task(taskId, 7, TaskState.TASK_STATE_WORKING), false);
        TaskSnapshot before = store.readSnapshot(taskId);
        ExecutionClaim current = owners.acquire(taskId, "current-owner", ExecutionClaim.Mode.LIVE, LEASE)
                .orElseThrow();
        assertTrue(owners.validate(current));
        setWriterEpoch(3);
        AtomicInteger plans = new AtomicInteger();
        AtomicInteger reservations = new AtomicInteger();
        try {
            assertThrows(TaskMutationNotCommittedException.class, () -> store.mutateWithExecutionClaim(taskId,
                    current, snapshot -> {
                        plans.incrementAndGet();
                        return JpaAtomicTaskMutationTest.plan(taskId, 8);
                    }, (slot, mutation) -> reservations.incrementAndGet()));
            assertEquals(0, plans.get(), "writer fencing is checked before owner lookup and planning");
            assertEquals(0, reservations.get());
        } finally {
            setWriterEpoch(2);
        }
        assertTrue(owners.validate(current), "the execution token itself remains current");
        assertEquals(before, store.readSnapshot(taskId));
    }

    @Test
    void admittedOwnerUpdateHoldsAnchorThroughCommit() throws Exception {
        assertAdmittedMutationHoldsAnchor(false);
    }

    @Test
    void admittedOwnerCreationHoldsAnchorThroughCommit() throws Exception {
        assertAdmittedMutationHoldsAnchor(true);
    }

    private void assertAdmittedMutationHoldsAnchor(boolean create) throws Exception {
        String taskId = JpaAtomicTaskMutationTest.id();
        if (!create) {
            store.save(JpaAtomicTaskMutationTest.task(taskId, 2, TaskState.TASK_STATE_WORKING), false);
        }
        TaskSnapshot before = store.readSnapshot(taskId);
        ExecutionClaim claim = owners.acquire(taskId, "mutation-owner", ExecutionClaim.Mode.LIVE, LEASE).orElseThrow();
        CountDownLatch flushed = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger writerPid = new AtomicInteger();
        AtomicInteger contenderPid = new AtomicInteger();
        AtomicReference<TaskCommitSlot> slot = new AtomicReference<>();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            long generation = create ? 1 : 3;
            TaskState state = TaskState.TASK_STATE_COMPLETED;
            Future<CommittedMutation> writer = workers.submit(() -> transactions.commitAndHoldAfterFlush(taskId,
                    claim, current -> {
                        assertEquals(before, current);
                        return new MutationPlan(JpaAtomicTaskMutationTest.task(taskId, generation, state),
                                List.of(JpaAtomicTaskMutationTest.event(taskId, generation, state)), true);
                    }, (reserved, planned) -> slot.set(reserved), writerPid, flushed, finish));
            await(flushed);
            assertNotNull(slot.get());
            assertFalse(slot.get().isPublishable(), "an admitted and flushed mutation is still uncommitted");
            assertEquals(before, store.readSnapshot(taskId), "the flushed Task is invisible before commit");

            Future<Optional<ExecutionClaim>> contender = workers.submit(() -> transactions.renewAndReportPid(claim,
                    LEASE.multipliedBy(2), contenderPid));
            awaitBlocked(contenderPid, writerPid.get());
            finish.countDown();

            CommittedMutation committed = writer.get(10, TimeUnit.SECONDS);
            assertEquals(generation, committed.snapshot().task().generation());
            assertTrue(slot.get().isPublishable());
            assertTrue(contender.get(10, TimeUnit.SECONDS).orElseThrow().expiresAt().isAfter(claim.expiresAt()));
            assertEquals(committed.snapshot(), store.readSnapshot(taskId));
        } finally {
            finish.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void joinedOwnerMutationCanLockFirstAndOuterRollbackDiscardsProposedTask() throws Exception {
        assertJoinedAnchorHeldThroughRollback(true);
    }

    @Test
    void joinedMutationAcquiresAnchorAndHoldsItThroughOuterRollback() throws Exception {
        assertJoinedAnchorHeldThroughRollback(false);
    }

    private void assertJoinedAnchorHeldThroughRollback(boolean lockFirst) throws Exception {
        migration.activate(2);
        String taskId = JpaAtomicTaskMutationTest.id();
        store.save(JpaAtomicTaskMutationTest.task(taskId, 2, TaskState.TASK_STATE_WORKING), false);
        TaskSnapshot before = store.readSnapshot(taskId);
        ExecutionClaim claim = owners.acquire(taskId, "joined-owner", ExecutionClaim.Mode.LIVE, LEASE).orElseThrow();
        AtomicReference<CommittedMutation> proposal = new AtomicReference<>();
        CountDownLatch proposed = new CountDownLatch(1);
        CountDownLatch rollback = new CountDownLatch(1);
        AtomicInteger plans = new AtomicInteger();
        AtomicInteger writerPid = new AtomicInteger();
        AtomicInteger contenderPid = new AtomicInteger();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> outer = workers.submit(() -> transactions.joinedMutationThenRollback(taskId, claim, current -> {
                plans.incrementAndGet();
                return JpaAtomicTaskMutationTest.plan(taskId, 3);
            }, lockFirst, proposal, writerPid, proposed, rollback));
            await(proposed);
            assertNotNull(proposal.get());
            assertTrue(proposal.get().changed(), "joined call returns proposed state to its outer transaction");
            assertEquals(before, store.readSnapshot(taskId),
                    "an independent PostgreSQL connection cannot see uncommitted joined state");
            Future<Optional<ExecutionClaim>> contender = workers.submit(() -> transactions.renewAndReportPid(claim,
                    LEASE.multipliedBy(2), contenderPid));
            awaitBlocked(contenderPid, writerPid.get());
            rollback.countDown();
            assertInstanceOf(IllegalStateException.class, assertFutureFailure(outer));
            assertTrue(contender.get(10, TimeUnit.SECONDS).orElseThrow().expiresAt().isAfter(claim.expiresAt()));
            assertEquals(1, plans.get());
            assertEquals(before, store.readSnapshot(taskId), "outer rollback leaves Task data, generation and revision");
        } finally {
            rollback.countDown();
            workers.shutdownNow();
        }
    }

    private void setWriterEpoch(long epoch) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE a2a_writer_epoch SET epoch = ? WHERE epoch_id = 1")) {
            statement.setLong(1, epoch);
            assertEquals(1, statement.executeUpdate());
        }
    }

    private static Throwable assertFutureFailure(Future<?> future) throws Exception {
        try {
            future.get(10, TimeUnit.SECONDS);
            throw new AssertionError("the task transaction was expected to fail");
        } catch (ExecutionException expected) {
            return expected.getCause();
        }
    }

    private static void awaitUnchecked(CountDownLatch latch) {
        try {
            await(latch);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("test barrier interrupted", interrupted);
        }
    }

    private static StandardServiceRegistry openRestartedRegistry() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("hibernate.connection.driver_class", "org.postgresql.Driver");
        properties.put("hibernate.connection.url", JpaTaskExecutionOwnerDatabaseResource.jdbcUrl());
        properties.put("hibernate.connection.username", JpaTaskExecutionOwnerDatabaseResource.username());
        properties.put("hibernate.connection.password", JpaTaskExecutionOwnerDatabaseResource.password());
        properties.put("hibernate.hbm2ddl.auto", "none");
        properties.put("hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect");
        return new StandardServiceRegistryBuilder().applySettings(properties).build();
    }

    private void assertFirstClaimOrder(String taskId, ExecutionClaim.Mode firstMode, ExecutionClaim.Mode secondMode)
            throws Exception {
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger firstPid = new AtomicInteger();
        AtomicReference<ExecutionClaim> firstClaim = new AtomicReference<>();
        AtomicInteger secondPid = new AtomicInteger();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<ExecutionClaim> first = workers.submit(() -> transactions.claimAndHold(taskId, "first-owner",
                    firstMode, acquired, finish, firstPid, firstClaim, false));
            await(acquired);
            assertNotNull(firstClaim.get());
            assertOwnerRowNotVisible(taskId,
                    "a separate PostgreSQL connection cannot see the flushed first claim before commit");
            Future<Optional<ExecutionClaim>> second = workers.submit(() -> transactions.acquireAndReportPid(taskId,
                    "second-owner", secondMode, LEASE, secondPid));
            awaitBlocked(secondPid, firstPid.get());
            finish.countDown();
            ExecutionClaim winner = first.get(10, TimeUnit.SECONDS);
            assertEquals(firstMode, winner.mode());
            assertTrue(second.get(10, TimeUnit.SECONDS).isEmpty());
            assertEquals(winner, owners.current(taskId).orElseThrow());
            assertNull(readTask(taskId), "first claim on an unknown ID must not create a Task row");
        } finally {
            finish.countDown();
            workers.shutdownNow();
        }
    }

    private void awaitBlocked(AtomicInteger waiterPid, int blockerPid) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            int pid = waiterPid.get();
            if (pid != 0 && isBlockedBy(pid, blockerPid)) {
                assertNotEquals(blockerPid, pid, "the contender uses an independent PostgreSQL backend");
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("PostgreSQL did not report backend " + waiterPid.get()
                + " blocked by " + blockerPid);
    }

    private boolean isBlockedBy(int waiterPid, int blockerPid) throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT ? = ANY(pg_blocking_pids(?))")) {
            statement.setInt(1, blockerPid);
            statement.setInt(2, waiterPid);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getBoolean(1);
            }
        }
    }

    private String readTask(String taskId) throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT task_id FROM a2a_tasks WHERE task_id = ?")) {
            statement.setString(1, taskId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private void assertOwnerRowNotVisible(String taskId, String message) throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT task_id FROM a2a_task_execution_owners WHERE task_id = ?")) {
            statement.setString(1, taskId);
            try (ResultSet result = statement.executeQuery()) {
                assertFalse(result.next(), message);
            }
        }
    }

    private void assertOwnerRow(String taskId, long epoch, String owner, String mode, Object expiry, boolean started)
            throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT owner_epoch, owner_id, mode, expires_at, started "
                                + "FROM a2a_task_execution_owners WHERE task_id = ?")) {
            statement.setString(1, taskId);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals(epoch, result.getLong(1));
                assertEquals(owner, result.getString(2));
                assertEquals(mode, result.getString(3));
                assertEquals(expiry, result.getTimestamp(4));
                assertEquals(started, result.getBoolean(5));
            }
        }
    }

    private ExecutionClaim expiredCandidate(String taskId) {
        return owners.expiredCandidates(32).stream()
                .filter(candidate -> candidate.taskId().equals(taskId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no expired candidate found for " + taskId));
    }

    private boolean databaseTimeBefore(Instant deadline) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("SELECT clock_timestamp() < ?")) {
            statement.setTimestamp(1, Timestamp.from(deadline));
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getBoolean(1);
            }
        }
    }

    private void awaitDatabaseDeadline(Instant deadline) throws Exception {
        long timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < timeout) {
            if (!databaseTimeBefore(deadline)) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("PostgreSQL clock did not reach lease deadline " + deadline);
    }

    private void insertTask(String taskId) throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO a2a_tasks (task_id, task_data) VALUES (?, '{}')")) {
            statement.setString(1, taskId);
            statement.executeUpdate();
        }
    }

    private void deleteTask(String taskId) throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM a2a_tasks WHERE task_id = ?")) {
            statement.setString(1, taskId);
            statement.executeUpdate();
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(10, TimeUnit.SECONDS), "transaction barrier timed out");
    }

    private static void assertThrowsExecutionFailure(Future<?> future) throws Exception {
        try {
            future.get(10, TimeUnit.SECONDS);
            throw new AssertionError("the claim holder was expected to roll back");
        } catch (ExecutionException expected) {
            assertNotNull(expected.getCause());
        }
    }
}

@jakarta.enterprise.context.ApplicationScoped
class JpaTaskExecutionOwnerTestTransactions {

    @Inject
    JpaTaskExecutionOwnerTransactions owners;

    @Inject
    JpaDatabaseTaskStore store;

    @PersistenceContext(unitName = "a2a-java")
    EntityManager em;

    private final ThreadLocal<Runnable> afterTaskFlush = new ThreadLocal<>();

    public CommittedMutation commitAndHoldAfterFlush(String taskId, ExecutionClaim claim, TaskMutation mutation,
            TaskCommitSlotCallback slots, AtomicInteger pid, CountDownLatch flushed, CountDownLatch finish) {
        afterTaskFlush.set(() -> {
            pid.set(backendPid());
            flushed.countDown();
            awaitTransaction(finish);
        });
        try {
            return store.mutateWithExecutionClaim(taskId, claim, mutation, slots);
        } finally {
            afterTaskFlush.remove();
        }
    }

    // The synchronous observer runs on the writer thread after persist() flushes the terminal Task.
    void afterTerminalTaskFlush(@Observes TaskFinalizedEvent event) {
        Runnable barrier = afterTaskFlush.get();
        if (barrier != null) {
            barrier.run();
        }
    }

    @jakarta.transaction.Transactional(jakarta.transaction.Transactional.TxType.REQUIRES_NEW)
    public void joinedRawMutation(String taskId, TaskMutation mutation) {
        store.mutateInTransaction(taskId, mutation);
    }

    @jakarta.transaction.Transactional(jakarta.transaction.Transactional.TxType.REQUIRES_NEW)
    public ExecutionClaim claimAndHold(String taskId, String owner, ExecutionClaim.Mode mode,
            CountDownLatch acquired, CountDownLatch finish, AtomicInteger pid,
            AtomicReference<ExecutionClaim> claimReference, boolean rollback) {
        pid.set(backendPid());
        ExecutionClaim claim = owners.acquireInCurrentTransaction(taskId, owner, mode, Duration.ofSeconds(30))
                .orElseThrow();
        claimReference.set(claim);
        acquired.countDown();
        awaitTransaction(finish);
        if (rollback) {
            throw new IllegalStateException("test requested transaction rollback");
        }
        return claim;
    }

    @jakarta.transaction.Transactional(jakarta.transaction.Transactional.TxType.REQUIRES_NEW)
    public Optional<ExecutionClaim> acquireAndReportPid(String taskId, String owner, ExecutionClaim.Mode mode,
            Duration lease, AtomicInteger pid) {
        pid.set(backendPid());
        return owners.acquireInCurrentTransaction(taskId, owner, mode, lease);
    }

    @jakarta.transaction.Transactional(jakarta.transaction.Transactional.TxType.REQUIRES_NEW)
    public void lockAnchorAndHold(String taskId, CountDownLatch locked, CountDownLatch release,
            AtomicInteger pid) {
        JpaTaskExecutionOwner anchor = em.createQuery(
                "SELECT owner FROM JpaTaskExecutionOwner owner WHERE owner.taskId = :id",
                JpaTaskExecutionOwner.class).setParameter("id", taskId)
                .setLockMode(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE).getSingleResult();
        em.refresh(anchor, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        pid.set(backendPid());
        locked.countDown();
        awaitTransaction(release);
    }

    @jakarta.transaction.Transactional(jakarta.transaction.Transactional.TxType.REQUIRES_NEW)
    public Optional<ExecutionClaim> renewAndReportPid(ExecutionClaim claim, Duration lease, AtomicInteger pid) {
        pid.set(backendPid());
        return owners.renewInCurrentTransaction(claim, lease);
    }

    @jakarta.transaction.Transactional(jakarta.transaction.Transactional.TxType.REQUIRES_NEW)
    public void joinedMutationThenRollback(String taskId, ExecutionClaim claim, TaskMutation mutation,
            boolean lockFirst, AtomicReference<CommittedMutation> proposedMutation, AtomicInteger pid,
            CountDownLatch proposed, CountDownLatch rollback) {
        if (lockFirst) {
            store.lockExecutionClaimInTransaction(claim);
        }
        proposedMutation.set(store.mutateInTransaction(taskId, claim, mutation));
        pid.set(backendPid());
        proposed.countDown();
        awaitTransaction(rollback);
        throw new IllegalStateException("test requested outer transaction rollback");
    }

    @jakarta.transaction.Transactional(jakarta.transaction.Transactional.TxType.REQUIRES_NEW)
    public void expireAndStart(String taskId) {
        em.createNativeQuery("UPDATE a2a_task_execution_owners "
                + "SET expires_at = clock_timestamp() - interval '1 microsecond', started = TRUE "
                + "WHERE task_id = :id")
                .setParameter("id", taskId).executeUpdate();
    }

    @jakarta.transaction.Transactional(jakarta.transaction.Transactional.TxType.REQUIRES_NEW)
    public void expireUnstarted(String taskId) {
        em.createNativeQuery("UPDATE a2a_task_execution_owners "
                + "SET expires_at = clock_timestamp() - interval '1 microsecond', started = FALSE "
                + "WHERE task_id = :id")
                .setParameter("id", taskId).executeUpdate();
    }

    private int backendPid() {
        return ((Number) em.createNativeQuery("SELECT pg_backend_pid()").getSingleResult()).intValue();
    }

    private static void awaitTransaction(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test transaction barrier timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("test transaction barrier interrupted", interrupted);
        }
    }
}
