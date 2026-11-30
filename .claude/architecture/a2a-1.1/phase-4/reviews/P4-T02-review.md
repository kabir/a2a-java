Self-review by the implementing session. Not independent evidence; see P4-T01-T02-review.md.

# P4-T02 review: gap recovery upgrade (server-common)

Independent read-only review of the frozen candidate diff for P4-T02.

## Summary of Findings

- **DEFECT**: 1 (Latent: terminal drain on reorder-gap recovery path skips `owner.unregister(this)` due to early returns inside lock).
- **UNSURE**: 1 (Design limit: gap in front of terminal item cannot be recovered due to log drop-on-terminal).
- **OK**: 4 (Replay accounting and `retained()` contract, wiring functionality, behavioral backward compatibility and non-regression of existing tests, code style/NullAway compliance).

---

## DEFECT Findings

### D1. Reorder-gap recovery path skips `owner.unregister(this)` on terminal drain (latent)
- **File / Lines**: `server-common/src/main/java/org/a2aproject/sdk/server/events/PublicationReconciler.java:813-863`
- **Evidence**:
  In `PublicationReconciler.Observation.check(now, head)`:
  ```java
  if (!held.isEmpty() && gapSince != NONE && now - gapSince >= gapDeadline) {
      ...
      if (holdReplayLocked(replay)) {
          terminal = drainLocked();
      }
      ...
  }
  if (failureReason != null) {
      return failureReason;
  }
  if (head.isEmpty()) {
      return null; // <--- RETURNS HERE! Skips line 861 if (terminal) owner.unregister(this);
  }
  ```
  `reconcile()` always calls `check(now, OptionalLong.empty())` first (`PublicationReconciler.java:397`). When `terminal = drainLocked()` is true from reorder-gap recovery, the subsequent `if (head.isEmpty()) return null;` (or `head <= watermark` returns) exits early inside the lock and bypasses the `if (terminal) owner.unregister(this)` call at line 861.
  This leaves `terminalSeen == true` while the observation remains in `watches` until the child queue closes and calls `onChildClosed()`.
- **Latency**: `CommittedEventLog.drop()` drops the task log on terminal commit and `retained()` sets final flags to false, so `CommittedEventLog` never supplies a terminal item directly today. However, if `held` contained a live terminal item that was drained upon reorder gap recovery, the unregister call is bypassed.
- **Smallest fix**:
  Wrap the post-reorder stranded check logic (lines 828-859) in `if (!terminal) { ... }`, or ensure `if (terminal) { owner.unregister(this); return null; }` handles terminal unregistration immediately upon drain.

---

## UNSURE Findings

### U1. Gap in front of a live terminal item cannot be recovered from log due to drop-on-terminal
- **File / Lines**: `server-common/src/main/java/org/a2aproject/sdk/server/events/CommittedEventLog.java:98-102`
- **Evidence**:
  When a terminal batch commits, `CommittedEventLog.onCommittedBatch` calls `drop(taskId)`. If an observer has a gap for an earlier intermediate event while holding the terminal event in `held`, by the time the gap deadline expires, the log for that task has already been dropped. Consequently, `retained()` returns `null` and the observation closes with `REORDER_GAP_DEADLINE` (bounded close).
- **Assessment**:
  Consistent with Decision D1 and SDK policy that terminal state drops replay log and falls back to bounded close with `GetTask`.

---

## OK Findings

### O1. `retained()` contract and boundary safety
- **File / Lines**: `server-common/src/main/java/org/a2aproject/sdk/server/events/CommittedEventLog.java:194-209`
- **Evidence**:
  - `cursor == head` returns `List.of()`.
  - `cursor < 0 || cursor > head` returns `null`.
  - Non-contiguous or expired entries return `null`.
  - `completeAttach` behavior is identical to T01 across all edge cases (retained, negative, greater than head, evicted, non-contiguous).
  - Reconciler's `to > from` guard ensures `retained()` is never invoked with empty/inverted range.
  - Locking order is safe (`Observation.lock` -> `CommittedEventLog.lock`; log never calls observation under lock).

### O2. Wiring and lifecycle in `DefaultRequestHandler`
- **File / Lines**: `server-common/src/main/java/org/a2aproject/sdk/server/requesthandlers/DefaultRequestHandler.java:467-471, 563-586, 609-616`
- **Evidence**:
  - `installReplayLog` correctly updates `replayLog` and synchronizes the active log reference to both `publicationReconciler` and `cursorReconciler`.
  - Constructor and lazy `observationReconciler` initialize reconcilers with `replayLog`.
  - Disabling log (`installReplayLog(null)`) clears the listener and reconciler log references.

### O3. Behavioral regressions and backward compatibility
- **File / Lines**: `server-common/src/main/java/org/a2aproject/sdk/server/events/PublicationGapRecoveryTest.java`
- **Evidence**:
  - All 37 existing Phase 3 / T01 gap recovery tests pass unmodified.
  - When log is disabled (`null`), behavior is 100% identical to Phase 3 bounded close.
  - Lost terminal publication with no later mutation (Trace R7) correctly closes with `STRANDED_WATERMARK` and `InternalError` guiding client to `GetTask`.
  - Buffer overflow, authority read failure, read deadline, slow consumer, and stale late arrivals continue to cleanly isolate and terminate only the affected observation.
  - Recovery creates no mutations, webhooks, or replications (Trace R6).

### O4. Code style, NullAway, and test execution
- **Evidence**:
  - JSpecify `@Nullable` annotations applied properly.
  - Sorted imports, no star imports.
  - Card selector `mvn -B -ntp -pl server-common -am test -Dtest='PublicationGapRecoveryTest,CommittedEventLogTest,ObserveTaskReplayTest,CommittedBatchTapTest' -Dsurefire.failIfNoSpecifiedTests=false` passes (98 tests run, 0 failures, 0 errors, 0 skipped).
  - Extended selector with handler tests passes (388 tests in `server-common`, 37 in `opentelemetry-server`, 0 failures, 0 errors, 0 skipped).
