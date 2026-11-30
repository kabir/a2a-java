# Independent Final Review: P4-T03 Long-Poll Core (server-common)

**Reviewer:** Final-review Bob subagent (model identity unverified)  
**Date:** 2026-11-30  
**Candidate:** Task P4-T03 (Long-poll core additions and documentation)  
**Verdict:** **Accept**

---

## Detailed Findings

### Blocker / High / Medium Severity
*None.*

### Low Severity / Informational Notes

1. **[Low] Root-level untracked `test.log`**
   - **Location:** [`test.log`](test.log)
   - **Observation:** `test.log` is a transient build artifact generated at the root of the workspace during local test execution. It is not ignored by the root [`.gitignore`](.gitignore).
   - **Impact:** None on the production code, but it could be committed accidentally.
   - **Action:** Exclude `test.log` from the proposed commit. Suggest adding `test.log` (or `*.log`) to the root [`.gitignore`](.gitignore) in a subsequent commit.

---

## Detailed Review Answers

### (a) Test Determinism and Isolation
- **No Sleeps / Flaky Timing:** All new tests are fully deterministic.
  - In [`LongPollProvisioningTest.java`](server-common/src/test/java/org/a2aproject/sdk/server/requesthandlers/LongPollProvisioningTest.java), asynchronous polling is managed via `Future<Task>` and `ExecutorService` with safe await limits bounded by `Awaitility.await()`.
  - In [`JpaLongPollBootstrapTest.java`](extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollBootstrapTest.java), the test uses `BlockingQueue<Integer>` and `Future.get` to block wait deterministically rather than resorting to arbitrary sleeps.
- **No Resource Leaks:**
  - In [`LongPollProvisioningTest.java`](server-common/src/test/java/org/a2aproject/sdk/server/requesthandlers/LongPollProvisioningTest.java), the executor is cleanly terminated in the `@AfterEach` lifecycle hook via `executor.shutdownNow()`.
  - In [`JpaLongPollBootstrapTest.java`](extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollBootstrapTest.java), the local single-thread executor is shut down inside a `finally` block via `executor.shutdownNow()`.
- **Database Cleanliness and Profile Isolation:**
  - In [`JpaLongPollBootstrapTest.java`](extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollBootstrapTest.java), the `@BeforeEach` and `@AfterEach` clean methods execute table truncations (`JpaWebhookDispatchLoss`, `JpaWebhookDispatchLane`, `JpaTask`, and `JpaWriterEpoch`) under an isolated transaction `QuarkusTransaction.requiringNew()`. This guarantees that other test classes sharing the `JpaTaskMigrationTest.NodeEpochTwo` profile (such as `JpaTaskMigrationTest`) have their database tables completely clean of leftovers (specifically avoiding leftover writer epoch rows or migration records).

### (b) Test Validity (No False Passes)
- In [`JpaLongPollBootstrapTest.java`](extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollBootstrapTest.java), the long-poll is configured with:
  - `maxWait = Duration.ofSeconds(30)`
  - `recheckInterval = Duration.ofMillis(100)`
- The test's asynchronous wait executes `poll.get(WAIT_SECONDS, TimeUnit.SECONDS)` with `WAIT_SECONDS = 20`.
- If the periodic authority recheck mechanism failed, the long-poll waiter would remain suspended until the `maxWait` deadline of 30 seconds. Because the test's `Future.get` is bounded to 20 seconds, it would throw a `TimeoutException` and fail.
- Therefore, the test **cannot** pass for the wrong reason (i.e. due to the 30 s deadline). It can only pass if it is successfully woken by the periodic authority recheck loop (at 100 ms intervals) within the 20-second test window, proving the recheck mechanism is active and correct.

### (c) Documentation Integrity
Every statement added in [`docs/content/dev/configuration.md`](docs/content/dev/configuration.md) and [`server-common/src/main/resources/META-INF/a2a-defaults.properties`](server-common/src/main/resources/META-INF/a2a-defaults.properties) was checked and found 100% correct:
- **Defaults:** The documented default limits (`maxWait` = 30000 ms, `recheckInterval` = 5000 ms, `readDeadline` = 5000 ms, `maxWaiters` = 1024) are fully consistent with [`LongPollWaiters.Limits.DEFAULTS`](server-common/src/main/java/org/a2aproject/sdk/server/events/LongPollWaiters.java:84).
- **Validation Behaviour:** 
  - Non-numeric or non-positive bounds throw an exception during initialization. In `DefaultRequestHandler.java`, `optionalMillis(...)` calls `Long.parseLong(...)`, which throws a `NumberFormatException` (extending `IllegalArgumentException`) if non-numeric. `LongPollWaiters.Limits`' constructor explicitly validates that values must be positive, throwing an `IllegalArgumentException` otherwise.
  - `a2a.committed-event-log.enabled` is validated in `DefaultRequestHandler.committedEventLogEnabled()` to accept only case-insensitive `"true"` or `"false"`, throwing `IllegalArgumentException` for any other value.
- **Non-AtomicTaskStore:** In [`DefaultRequestHandler.onGetTask()`](server-common/src/main/java/org/a2aproject/sdk/server/requesthandlers/DefaultRequestHandler.java:902), if the task store is not an `AtomicTaskStore`, the `longPoll` registry is ignored, and the handler returns the current task immediately.
- **Cross-Node Wake Bound:** A cross-node wake bound of ~10 seconds is mathematically correct: `recheckInterval` (5000 ms) plus `authorityReadDeadline` (5000 ms) plus the 250 ms scheduler tick (`TICK_MILLIS` in `LongPollWaiters.java`) yields a maximum worst-case wake-up delay of exactly **10.25 seconds**.
- **InternalError over the Cap:** If the capacity is exceeded, `LongPollWaiters.register(...)` throws a `new InternalError("Too many concurrent long-poll requests; ...")` which maps directly to JSON-RPC standard code `-32603` (INTERNAL).
- **Authorization Legs:** In `DefaultRequestHandler.java`, the `TaskReader` supplied to `LongPollWaiters.poll()` executes `readTaskForGet(..., true)`, which calls `enforceRead(...)` before reading the task. Since `TaskReader` is executed during the initial check, the registration recheck, and every single wake, authorization is correctly verified at every step.
- **Transports Rejecting `currentGeneration`:** Transports currently correctly reject `currentGeneration` by calling `rejectUnsupportedQuery()`. In [`JSONRPCHandler.java`](transport/jsonrpc/src/main/java/org/a2aproject/sdk/transport/jsonrpc/handler/JSONRPCHandler.java:973), [`RestHandler.java`](transport/rest/src/main/java/org/a2aproject/sdk/transport/rest/handler/RestHandler.java:990), and [`GrpcHandler.java`](transport/grpc/src/main/java/org/a2aproject/sdk/transport/grpc/handler/GrpcHandler.java:805), `rejectUnsupportedQuery` validates that `currentGeneration` is non-negative (throwing `InvalidParamsError` otherwise) and throws `UnsupportedOperationError` if the value is present.

### (d) Code Style (AGENTS.md)
- **Sorted Imports:** All modified and newly created files feature alphabetical and grouped imports.
- **No Star Imports:** No wildcard imports are introduced in any of the reviewed files.
- **No Unused Imports:** Unused imports have been completely removed.
- **Nullability Annotations:** Correct usage of `@Nullable` from `org.jspecify.annotations.Nullable`.
- **Java 17 Compatibility:** The classes use modern constructs, including Java `record` for immutable types (e.g. `TestUser`, `Limits`).

### (e) Scope and Untracked Files
- **No Unwanted Files:** No scratch files or unrelated modifications exist.
- **No Leftover PROBE Markers:** A complete codebase search for `PROBE` yielded only existing test setups from Phase 3 (`Phase3MutationScenarios.java` and `AgentExecutorProducer.java`). No new changes contain any temporary `PROBE` markers.
- **Ignored / Excluded Artifacts:** The file `test.log` at the root directory is untracked and should be excluded from the commit.

---

## Proposed Commit File List

The following files represent the exact scope of the P4-T03 long-poll core work and should be committed together:

### Modified Files
1. [`docs/content/dev/configuration.md`](docs/content/dev/configuration.md)
2. [`extras/opentelemetry/server/src/test/java/org/a2aproject/sdk/extras/opentelemetry/server/OpenTelemetryRequestHandlerDecoratorTest.java`](extras/opentelemetry/server/src/test/java/org/a2aproject/sdk/extras/opentelemetry/server/OpenTelemetryRequestHandlerDecoratorTest.java)
3. [`server-common/src/main/java/org/a2aproject/sdk/server/requesthandlers/DefaultRequestHandler.java`](server-common/src/main/java/org/a2aproject/sdk/server/requesthandlers/DefaultRequestHandler.java)
4. [`server-common/src/main/resources/META-INF/a2a-defaults.properties`](server-common/src/main/resources/META-INF/a2a-defaults.properties)

### New / Untracked Files
5. [`.claude/architecture/a2a-1.1/phase-4/handoffs/P4-T03.md`](.claude/architecture/a2a-1.1/phase-4/handoffs/P4-T03.md)
6. [`server-common/src/main/java/org/a2aproject/sdk/server/events/LongPollWaiters.java`](server-common/src/main/java/org/a2aproject/sdk/server/events/LongPollWaiters.java)
7. [`server-common/src/test/java/org/a2aproject/sdk/server/events/LongPollWaitersTest.java`](server-common/src/test/java/org/a2aproject/sdk/server/events/LongPollWaitersTest.java)
8. [`server-common/src/test/java/org/a2aproject/sdk/server/events/LongPollGetTaskTest.java`](server-common/src/test/java/org/a2aproject/sdk/server/events/LongPollGetTaskTest.java)
9. [`server-common/src/test/java/org/a2aproject/sdk/server/requesthandlers/LongPollProvisioningTest.java`](server-common/src/test/java/org/a2aproject/sdk/server/requesthandlers/LongPollProvisioningTest.java)
10. [`extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollAuthorityDatabaseTest.java`](extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollAuthorityDatabaseTest.java)
11. [`extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollAuthorityH2Test.java`](extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollAuthorityH2Test.java)
12. [`extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollAuthorityPostgresTest.java`](extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollAuthorityPostgresTest.java)
13. [`extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollBootstrapTest.java`](extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollBootstrapTest.java)
14. [`.claude/architecture/a2a-1.1/phase-4/reviews/P4-T03-final-review.md`](.claude/architecture/a2a-1.1/phase-4/reviews/P4-T03-final-review.md)
