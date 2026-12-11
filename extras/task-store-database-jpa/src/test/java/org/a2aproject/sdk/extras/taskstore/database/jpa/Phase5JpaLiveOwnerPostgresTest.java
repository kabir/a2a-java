package org.a2aproject.sdk.extras.taskstore.database.jpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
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
    JpaTaskExecutionOwnerTestTransactions transactions;

    @Inject
    @DataSource("a2a-java")
    AgroalDataSource dataSource;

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
    }

    @Test
    void productionSchemaRejectsMalformedOccupiedRows() throws IOException, SQLException {
        String ddl;
        try (var input = getClass().getResourceAsStream("/META-INF/a2a-task-execution-owner-schema.sql")) {
            assertNotNull(input);
            ddl = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE a2a_task_execution_owners");
            for (String sql : ddl.split(";")) {
                if (!sql.isBlank()) {
                    statement.execute(sql.trim());
                }
            }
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

    @PersistenceContext(unitName = "a2a-java")
    EntityManager em;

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
