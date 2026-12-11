# P5-T03 claim transaction slice

## Assignment and boundary

- Base verified: `e8c05325277e379e8f5c5f6655299e2efac275fa`.
- Existing design handoff preserved byte-for-byte; SHA-256:
  `e0c3a34b96aac78feeafdd0277dfaa40dbf3db1e1cfb90490cc20b5b4783a95e`.
- Assignment window: started `2026-12-11 15:59:13 UTC`, two-hour deadline
  `2026-12-11 17:59:13 UTC`.
- Requested implementation role/model: Luna medium/normal, `gpt-6-luna`.
  Runtime model and speed telemetry were unavailable and are not asserted.
  Astra was not selected.
- Scope: durable PostgreSQL execution-owner entity and additive schema, test
  persistence registration, basic claim transactions, and focused PostgreSQL
  tests. No `server-common` source changed, so no shared seam checkpoint was
  needed. The task store still does not enable JPA live admission. Remote ingress
  and combined enrollment remain with T03a and T03b.

## Implementation

- Added `JpaTaskExecutionOwner` and
  `META-INF/a2a-task-execution-owner-schema.sql`. The table is separate from
  subject authorization, has no Task FK, preserves idle epoch anchors, checks
  claimed/idle field consistency, and indexes claimed expiry candidates.
- Added `JpaTaskExecutionOwnerTransactions` for first-anchor acquisition,
  exact renewal and release, current/active reads, bounded expiry scans, and
  exact expired-candidate fencing. It inserts an idle anchor with
  `ON CONFLICT DO NOTHING`, refreshes under `PESSIMISTIC_WRITE`, samples
  `clock_timestamp()` after the lock in a separate statement, uses strict
  expiry comparison, and preserves expired occupied claims for recovery.
  Lock and statement waits are locally bounded. Epoch increments use checked
  arithmetic.
- Registered the entity in the task-store test persistence unit and documented
  the additive rollout in the README. The push-config test persistence unit
  lists only `JpaPushNotificationConfig`, so its explicit entity list did not
  need a task entity addition.
- Added `Phase5JpaLiveOwnerPostgresTest` with independent JDBC backends, bounded
  latches, and `pg_blocking_pids` observation. It covers both first-claim mode
  orders, including a separate reader confirming the flushed first owner row is
  invisible before commit, rollback followed by waiter acquisition, expiry while blocked, exact
  renewal/release, stale-token fencing after renewal, expired started-claim
  retention, invalid production DDL rows, and fresh-factory restart reads.
  The restart leg opens a distinct Hibernate `SessionFactory` against the same
  PostgreSQL database with `hibernate.hbm2ddl.auto=none`, then closes it; it does
  not restart the Quarkus process itself.

## Verification

Final bounded selector, failure-ignore explicitly disabled:

```sh
timeout -k 30s 20m mvn -B -ntp -pl extras/task-store-database-jpa -am \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false \
  -DskipDockerTests=false \
  -Dtest=Phase5JpaLiveOwnerPostgresTest,JpaTaskMigrationTest,JpaWriterFencePostgresTest,JpaAtomicTaskMutationPostgresTest,JpaAtomicTaskMutationTest test
```

Exit code `0`; 39 tests, 0 failures, 0 errors, 0 skipped. Owning reports:

- `extras/task-store-database-jpa/target/surefire-reports/org.a2aproject.sdk.extras.taskstore.database.jpa.Phase5JpaLiveOwnerPostgresTest.txt` — 7/7.
- `extras/task-store-database-jpa/target/surefire-reports/TEST-org.a2aproject.sdk.extras.taskstore.database.jpa.Phase5JpaLiveOwnerPostgresTest.xml` — confirms seven executed cases, zero skips, and Testcontainers started PostgreSQL 16 at `jdbc:postgresql://localhost:46275/test`.
- `extras/task-store-database-jpa/target/surefire-reports/TEST-org.a2aproject.sdk.extras.taskstore.database.jpa.JpaAtomicTaskMutationPostgresTest.xml` — 2/2, including concurrent creation cases.
- `extras/task-store-database-jpa/target/surefire-reports/TEST-org.a2aproject.sdk.extras.taskstore.database.jpa.JpaTaskMigrationTest.xml` — 14/14, including baseline regression.
- `extras/task-store-database-jpa/target/surefire-reports/TEST-org.a2aproject.sdk.extras.taskstore.database.jpa.JpaWriterFencePostgresTest.xml` — 3/3.
- `extras/task-store-database-jpa/target/surefire-reports/TEST-org.a2aproject.sdk.extras.taskstore.database.jpa.JpaAtomicTaskMutationTest.xml` — 13/13, including revision-block and concurrent creation regressions.

The following four invocations occurred during fixture construction. Each
exited `1`; failure-ignore was not enabled. They used the same exact command:

```sh
timeout -k 30s 20m mvn -B -ntp -pl extras/task-store-database-jpa -am -Dsurefire.failIfNoSpecifiedTests=false -DskipDockerTests=false -Dtest=Phase5JpaLiveOwnerPostgresTest,JpaTaskMigrationTest,JpaWriterFencePostgresTest,JpaAtomicTaskMutationPostgresTest,JpaAtomicTaskMutationTest test
```

1. Invocation 1, exit `1`: test compilation reported a duplicate local name
   and a missing `Optional.orElseThrow()` in the fixture.
2. Invocation 2, exit `1`: test compilation reported incorrect Testcontainers
   generic syntax and additional fixture-local corrections.
3. Invocation 3, exit `1`: Quarkus discovery found ambiguous default
   `EntityManager` injections after an extra XML persistence unit was added.
   That unit was removed; restart verification uses an independent Hibernate
   factory with schema generation disabled.
4. Invocation 4, exit `1`: the fixture injected the default H2 datasource for
   independent readers while JPA used the named PostgreSQL unit. The test now
   injects `@DataSource("a2a-java")`; the final reports show PostgreSQL tests
   actually ran.

After the visibility assertion was added, the bounded final command above was
rerun with failure-ignore explicitly disabled and exited `0` (39 tests, no
failures/errors/skips).

`git diff --check` exited `0`. No failure-ignore property was enabled in any
run. No changes are committed.

## Candidate patch export

The complete 10-path candidate diff, including untracked paths and the preserved
design handoff, is exported to
`/tmp/P5-T03-claim-transactions-20261211.patch`. Its SHA-256 is recorded in the
adjacent `.patch.sha256` sidecar and reported with the final handoff. Replay was
verified from the requested base in a clean detached worktree using:

```sh
git worktree add --detach /tmp/P5-T03-claim-replay-20261211 e8c05325277e379e8f5c5f6655299e2efac275fa
git apply --check /tmp/P5-T03-claim-transactions-20261211.patch
git apply /tmp/P5-T03-claim-transactions-20261211.patch
git diff --check
```

The replayed 10 candidate paths were byte-compared by SHA-256 with the source
worktree. `git apply --check` and the replay `git diff --check` both exited `0`.

## Handoff

Stop for the requested independent Sol review of the schema and claim
transactions. This slice does not wire guarded Task writes, live admission,
managed renewal, mailbox handoff, or automatic recovery.

## Sol review correction pass — 2026-12-11

- Review verdict: Sol review `01a265e6-a5b0-7b92-9016-d2f3fc4e3ad0` reported two
  P2 evidence findings. This correction assignment addresses both findings and
  the additionally requested expired-release and whitespace cases.
- Base verified: `e8c05325277e379e8f5c5f6655299e2efac275fa`. The supplied complete
  patch SHA-256 was
  `b78b5b9fc2a22a1d5139b53ddac686370bb9e10124e7f31a64c4aca753bf8803`; a fresh
  replay and `git write-tree` produced the supplied starting snapshot
  `9cc4fd80a3201386aa58c1579a6c6a1d0e6add16`.
- Correction assignment window: started `2026-12-11 16:23:24 UTC`, two-hour
  deadline `2026-12-11 18:23:24 UTC`.
- Requested implementation role/model: Luna medium/normal, `gpt-6-luna`.
  Runtime model and speed telemetry were unavailable and are not asserted.
  Astra was not selected.
- `JpaTaskExecutionOwnerTransactions.release` now refuses every expired exact
  claim, regardless of `started`. The PostgreSQL regression captures the exact
  expired unstarted token, verifies release leaves the row occupied, and fences
  that same token into RECOVERY. The started-expired case likewise checks the
  exact persisted token before release and fencing.
- The blocked-renewal regression locks the anchor in one PostgreSQL transaction,
  starts an exact renewal on another connection, confirms the waiter in
  `pg_blocking_pids`, and waits for the unchanged persisted deadline using
  bounded PostgreSQL `clock_timestamp()` polling. The renewal starts while the
  token is still valid, then fails after it obtains the lock beyond expiry. The
  test confirms the persisted claim token fields stayed unchanged while it
  waited. `renewInCurrentTransaction` is an additive MANDATORY seam used by the
  test wrapper to observe the actual renewal backend PID in the same transaction.
- The stale-fence regression now expires the renewed incarnation before applying
  the old pre-renewal token, proving the stale deadline cannot fence a current
  expired owner; the exact current expired scan candidate then fences
  successfully.
- Production DDL rejects whitespace-only owner IDs with PostgreSQL's POSIX
  `[[:space:]]` class. The test executes the actual DDL and rejects both the
  retained space-only insert and a direct tab-only insert.
- Exact bounded selector, Docker enabled and failure-ignore disabled:

  ```sh
  timeout -k 30s 20m mvn -B -ntp -pl extras/task-store-database-jpa -am -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false -DskipDockerTests=false -Dtest=Phase5JpaLiveOwnerPostgresTest,JpaTaskMigrationTest,JpaWriterFencePostgresTest,JpaAtomicTaskMutationPostgresTest,JpaAtomicTaskMutationTest test
  ```

  Exit code `0`; 41 tests, 0 failures, 0 errors, 0 skipped. The owning
  `Phase5JpaLiveOwnerPostgresTest` Surefire text/XML reports show 9/9 executed,
  zero skips; XML records Testcontainers PostgreSQL 16 at
  `jdbc:postgresql://localhost:38855/test`. Existing selectors: atomic
  PostgreSQL 2/2, writer fence PostgreSQL 3/3, migration 14/14, and H2 atomic
  mutation 13/13. The new DDL test ran against the production resource SQL.
- `git diff --check` and whitespace checks of the changed untracked source files
  passed. No failed Maven attempts occurred in this correction assignment. No
  `server-common` changes were made, JPA live admission remains disabled, and
  nothing was committed.

Stop for the requested independent Sol re-review. Correction and complete patch
exports and their SHA-256 values are recorded with the assignment result.
