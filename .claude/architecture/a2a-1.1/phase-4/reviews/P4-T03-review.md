Self-review by the implementing session. Not independent evidence.

# Independent Review: P4-T03 Long-Poll Core (server-common)

**Reviewer:** Fresh-context Bob subagent (model identity unverified)  
**Date:** 2026-11-30  
**Candidate:** Task P4-T03 (Long-poll core, server-common)  
**Files Reviewed:**
- [`server-common/src/main/java/org/a2aproject/sdk/server/events/LongPollWaiters.java`](server-common/src/main/java/org/a2aproject/sdk/server/events/LongPollWaiters.java)
- [`server-common/src/main/java/org/a2aproject/sdk/server/requesthandlers/DefaultRequestHandler.java`](server-common/src/main/java/org/a2aproject/sdk/server/requesthandlers/DefaultRequestHandler.java)
- [`server-common/src/test/java/org/a2aproject/sdk/server/events/LongPollWaitersTest.java`](server-common/src/test/java/org/a2aproject/sdk/server/events/LongPollWaitersTest.java)
- [`server-common/src/test/java/org/a2aproject/sdk/server/events/LongPollGetTaskTest.java`](server-common/src/test/java/org/a2aproject/sdk/server/events/LongPollGetTaskTest.java)
- [`extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollAuthorityDatabaseTest.java`](extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollAuthorityDatabaseTest.java)
- [`extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollAuthorityH2Test.java`](extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollAuthorityH2Test.java)
- [`extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollAuthorityPostgresTest.java`](extras/task-store-database-jpa/src/test/java/org/a2aproject/sdk/extras/taskstore/database/jpa/JpaLongPollAuthorityPostgresTest.java)
- [`extras/opentelemetry/server/src/test/java/org/a2aproject/sdk/extras/opentelemetry/server/OpenTelemetryRequestHandlerDecoratorTest.java`](extras/opentelemetry/server/src/test/java/org/a2aproject/sdk/extras/opentelemetry/server/OpenTelemetryRequestHandlerDecoratorTest.java)
- Handoffs: [`.claude/architecture/a2a-1.1/phase-4/handoffs/P4-T03.md`](.claude/architecture/a2a-1.1/phase-4/handoffs/P4-T03.md), [`.claude/architecture/a2a-1.1/phase-4/handoffs/P4-T01.md`](.claude/architecture/a2a-1.1/phase-4/handoffs/P4-T01.md)

---

## Verdict

**Accept**

The implementation is robust, correct, and well-isolated. It fully satisfies the P4-T03 contract and traces L1–L6 from the implementation plan without introducing any `TaskStore` SPI break, memory/thread leaks, or lost wakeups.

---

## Detailed Findings

### Blocker / High / Medium Severity
*None.*

### Low Severity / Informational Notes

1. **[Low] Transport-level error mapping for capacity exhaustion**  
   - **Location:** [`LongPollWaiters.java:316-318`](server-common/src/main/java/org/a2aproject/sdk/server/events/LongPollWaiters.java:316)  
   - **Observation:** When waiter capacity (`maxWaiters`) is exceeded, `poll()` throws `org.a2aproject.sdk.spec.InternalError("Too many concurrent long-poll requests; ...")`.  
   - **Impact:** Functionally correct and bounded. When downstream transport bindings (T06 JSON-RPC, T08 REST/gRPC) wire long-poll, they should map this error code cleanly to client-facing HTTP/JSON-RPC/gRPC statuses.  
   - **Action:** Retain as documented in handoff for T06/T08 obligations.

2. **[Low] Long-poll configuration property documentation**  
   - **Location:** [`DefaultRequestHandler.java:255-258`](server-common/src/main/java/org/a2aproject/sdk/server/requesthandlers/DefaultRequestHandler.java:255)  
   - **Observation:** Properties `a2a.long-poll.max-wait.millis`, `a2a.long-poll.recheck-interval.millis`, `a2a.long-poll.read-deadline.millis`, and `a2a.long-poll.max-waiters` are read via `configProvider.getOptionalValue(...)` with safe fallback to `LongPollWaiters.Limits.DEFAULTS`. They are not yet present in `a2a-defaults.properties` or `docs/content/dev/configuration.md`.  
   - **Impact:** None on runtime execution; documented as a phase-gate / docs obligation for later tasks.

---

## What Was Verified

### 1. Concurrency, Race, and Lost-Wakeup Analysis
- **Check-Register-Recheck-Wait Sequence:** [`LongPollWaiters.poll()`](server-common/src/main/java/org/a2aproject/sdk/server/events/LongPollWaiters.java:173) performs an initial check read before registration, registers the waiter, then executes `waiter.rearm()` and a recheck read before entering `waiter.await()`.
  - A commit occurring before registration is caught by the recheck read.
  - A commit occurring between the recheck read and the wait sets `signalled = true` on the waiter, which is retained and bypasses `timedWait()` in `waiter.await()`.
  - A commit occurring during `timedWait()` notifies the monitor and breaks the wait.
- **Lock Ordering & Deadlock Freedom:** The registry `lock` protects internal data structures (`tasks`, `waiterCount`, `schedule`, `closed`). The `lock` is never held while invoking external callbacks (`reader.read()`), waking waiters (`waiter.signal()`), or ending waiters (`waiter.end()`). No lock nesting exists between `lock` and the `Waiter` monitor.
- **Token Handling & Periodic Recheck:** In [`LongPollWaiters.tick()`](server-common/src/main/java/org/a2aproject/sdk/server/events/LongPollWaiters.java:246), overdue in-flight authority reads are abandoned by incrementing `readToken` and clearing `readInFlight`. Late completions arriving at [`readDone()`](server-common/src/main/java/org/a2aproject/sdk/server/events/LongPollWaiters.java:286) discard stale results matching outdated tokens.
- **Shutdown & Close Races:** [`LongPollWaiters.close()`](server-common/src/main/java/org/a2aproject/sdk/server/events/LongPollWaiters.java:386) atomically transitions `closed = true` under `lock`, notifies all active waiters with `End.CLOSED`, terminates the scheduler, and shuts down the authority reader pool. Subsequent calls to `poll()` fail fast with `InternalError`. Double-close on both `LongPollWaiters` and [`DefaultRequestHandler.closePublicationReconciler()`](server-common/src/main/java/org/a2aproject/sdk/server/requesthandlers/DefaultRequestHandler.java:559) is idempotent.

### 2. Resource Management and Leak Prevention
- **Waiters:** Always unregistered in `finally` in [`LongPollWaiters.poll()`](server-common/src/main/java/org/a2aproject/sdk/server/events/LongPollWaiters.java:197) across normal completions, timeouts, cancel callbacks, thread interruptions, and runtime exceptions.
- **Scheduler Lifecycle:** `startScheduler()` creates a daemon `ScheduledThreadPoolExecutor` (`a2a-long-poll`) with `setRemoveOnCancelPolicy(true)` on the first waiter registration, and `stopScheduler()` shuts it down as soon as `waiterCount` reaches zero.
- **Reader Pool:** `StoreAuthorityHead` uses a bounded `ThreadPoolExecutor` (max 4 threads, queue 1024) with `allowCoreThreadTimeOut(true)` (5s keepalive) and clean shutdown in `close()`.
- **ServerCallContext Disconnect:** The cancel callback is attached on entry to `poll()` and removed (`null`) in `finally`.
- **Interruption Handling:** `InterruptedException` caught in `poll()` properly restores the thread interrupt flag (`Thread.currentThread().interrupt()`) and throws `InternalError`, executing all cleanup paths.
- **Scheduler Failure Backstop:** In `waiter.await()`, a wall-clock backstop timeout (`maxWait + authorityReadDeadline + 1s`) ensures the waiter terminates even if the scheduler thread hangs or crashes.

### 3. Correctness of `mustWait` & Tap/Recheck Logic
- **`mustWait(task, currentGeneration)`:** Returns `task.generation() <= currentGeneration && !task.status().state().isFinal()`.
  - Correctly returns `false` (immediate return) when `task.generation() > currentGeneration`.
  - Correctly returns `false` (immediate return) when `task` is in a final state (`isFinal() == true`).
  - Correctly waits when caller is equal or ahead of server generation (`task.generation() <= currentGeneration`) until a newer state is committed or deadline expires.
- **Tap Batch Handling:** `signalFor(batch)` calculates `newest` as the maximum across snapshot generation and all event batch generation positions. Older out-of-order batches from the no-queue branch do not wake waiters.
- **Authority Recheck & Cluster Bound:** Covers generation changes that produce no local tapped batches (commits on other nodes, compat-bootstrap changes without events).

### 4. Authorization
- Evaluated on every leg of the call:
  1. Initial check: calls `enforceRead(context, taskId, TaskOperation.GET_TASK)`. Denied access throws before registering any waiter.
  2. Recheck after registration: executes `enforceRead(...)`. Denied access throws and unregisters the waiter.
  3. Every wake: re-executes `enforceRead(...)` before returning the updated task.
- Revocation while waiting denies access upon wake, ensuring no task state or payload is leaked to an unauthorized caller.

### 5. `DefaultRequestHandler` Wiring
- `onGetTask`: Fast path retained when `currentGeneration == null`, `longPoll == null`, or `!(taskStore instanceof AtomicTaskStore)`. 0.3 and 1.0 behaviors are untouched.
- Read projection (`TaskReadProjection.project(...)`) is applied downstream of long-poll resolution.
- `installLongPoll`: Registers with `MainEventBusProcessor` tap, closes previous instance, handles bare handlers without an event bus processor gracefully without leaking.
- `@PreDestroy` `closePublicationReconciler`: Correctly detaches and closes `longPoll`.

### 6. Test Suite and Trace Coverage
- Deterministic test architecture: all unit tests in [`LongPollWaitersTest.java`](server-common/src/test/java/org/a2aproject/sdk/server/events/LongPollWaitersTest.java) and [`LongPollGetTaskTest.java`](server-common/src/test/java/org/a2aproject/sdk/server/events/LongPollGetTaskTest.java) use injected nano-clocks, mock schedulers, manual authority heads, or blocking queues. No `Thread.sleep` or timing flakes.
- External edits to [`LongPollGetTaskTest.java`](server-common/src/test/java/org/a2aproject/sdk/server/events/LongPollGetTaskTest.java) (integrated alongside T04 webhook delivery version changes) were inspected and verified sound.
- Traces verified:
  - **L1** (below/equal/above/terminal/unset): `LongPollWaitersTest` & `LongPollGetTaskTest`.
  - **L2** (no lost wakeup across check/registration/wait windows): `LongPollWaitersTest`.
  - **L3** (deadline, cancel, disconnect, terminal, interrupt, close, no leaks): `LongPollWaitersTest` & `LongPollGetTaskTest`.
  - **L4** (authorization on register, recheck, wake): `LongPollWaitersTest` & `LongPollGetTaskTest`.
  - **L5** (waiter capacity bounding and recovery): `LongPollWaitersTest` & `LongPollGetTaskTest`.
  - **L6** (periodic authority recheck on shared store): `LongPollWaitersTest`, `LongPollGetTaskTest`, `JpaLongPollAuthorityH2Test`, `JpaLongPollAuthorityPostgresTest`.
- OpenTelemetry: [`OpenTelemetryRequestHandlerDecoratorTest.java`](extras/opentelemetry/server/src/test/java/org/a2aproject/sdk/extras/opentelemetry/server/OpenTelemetryRequestHandlerDecoratorTest.java) tests verify parameter forwarding, span duration covering the long-poll wait, and error recording.

### 7. Code Conventions and Style
- Sorted imports without wildcards.
- Correct nullability annotations (`@Nullable` from `org.jspecify.annotations`).
- Clean separation of concerns with zero `TaskStore` SPI modifications.

---

## Recommended Regression Tests for Subsequent Tasks

1. **Transport Binding Validation (T06 / T08):**
   - Verify that JSON-RPC, REST, and gRPC transports execute `onGetTask` on worker/virtual threads rather than event loop/IO threads when `currentGeneration` is passed.
   - Verify client disconnect propagation triggers `ServerCallContext.invokeEventConsumerCancelCallback()` to release the server-side waiter immediately.
2. **Multi-Node Real Infrastructure (T07):**
   - Confirm cross-node long-poll wakeup over Kafka/replicated stores matches the periodic authority recheck bounds under real network latency.
