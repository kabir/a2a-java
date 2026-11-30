# P4-T01 + P4-T02 combined review

Fresh-context Bob reviewer (model identity unverified). Read-only: no production or test code was edited and nothing
was committed. Reviewed commits: T01 `9903b047f`, T02 `8de8a7bae` (base `2f93c4f13`), on `support/a2a-1.1.0`.
Read: `AGENTS.md`, plan "Cost controls", T01/T02 cards, trace rows R1-R9, both handoffs, `P4-T02-review.md`, the two
diffs, and the production and test files they touch (`ObserveTaskReplayTest`, `CommittedEventLogTest` and
`PublicationGapRecoveryTest` read in full or in the relevant ranges; `CommittedBatchTapTest` and
`CommittedEventLogProvisioningTest` sampled).

## Evidence run

Card selectors only, no reactor build (output in `/tmp/p4rev/sel.log`):

```
mvn -B -ntp -pl server-common,extras/opentelemetry/server -am test \
  -Dtest='PublicationGapRecoveryTest,CommittedEventLogTest,ObserveTaskReplayTest,CommittedBatchTapTest,CommittedEventLogProvisioningTest,OpenTelemetryRequestHandlerDecoratorTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
```

- server-common: 105 run (PublicationGapRecovery 49, ObserveTaskReplay 25, CommittedEventLog 19, CommittedBatchTap 7,
  CommittedEventLogProvisioning 5), 0 failures, 0 errors, 0 skipped.
- opentelemetry-server: `OpenTelemetryRequestHandlerDecoratorTest` 37 run, 0 failures, 0 skipped. BUILD SUCCESS.
- Neither card selector contains a Docker test, so there is no Docker skip to account for.
- Mutation probes were not run: the reviewer must not edit code. Item 5 below is by inspection.

Summary: **DEFECT 3, UNSURE 8, OK 12.**

---

## DEFECT

### D1. Documented bound and class Javadoc still say "no replay" (T02 card: "update the documented bound")
- `PublicationReconciler.java:66-68`: "it adds no protocol error code, retryability guarantee, replay range, cursor or
  snapshot replacement". The class now replays the retained range at a gap.
- `PublicationReconciler.java:71-78` (Bound): describes only the close at about 30 s. It does not say that a retained range
  is replayed at the reorder-gap or stranded deadline (about 10 s).
- `docs/content/dev/configuration.md:150`: "There is no replay or cursor". The updated bound exists only in the
  handoff (`P4-T02.md` "The Bound (Updated)"), not in the code or docs a user reads.
- Smallest fix: reword `PublicationReconciler.java:66-68` and add one sentence to the `Bound` section (replay when
  `CommittedEventLog` retains the whole range, otherwise the existing close). Update the `configuration.md:150` sentence the same way.
  `a2a.committed-event-log.enabled` is also undocumented, which T01 already recorded as outside its card; add it to
  `configuration.md` in the same edit.

### D2. `absentIntermediateEventWithEvictedLogFallsBackToBoundedClose` never asserts its own precondition
- `PublicationGapRecoveryTest.java:362-385`. The test logs batch 5, advances only the log's own clock by 10 s (retention is
  5 s) and expects `REORDER_GAP_DEADLINE`.
- It never asserts that the log held generation 5 before the eviction, nor that it is gone afterwards. If the
  `onCommittedBatch` call were dropped, the log were empty, or `retained` returned `null` for any other reason, the test
  would still pass. It then cannot be told apart from `absentIntermediateEventWithPartialLogFallsBackToBoundedClose`.
- Smallest fix: add `assertEquals(1, log.retainedEvents(TASK_ID))` before `clock.addAndGet(...)` and
  `assertEquals(0, log.retainedEvents(TASK_ID))` after the tick. Both calls exist on `CommittedEventLog`.

### D3. `gapInFrontOfLiveTerminalBatchWhereTerminalDroppedLogClosesWithReorderGapDeadline` does not prove the drop
- `PublicationGapRecoveryTest.java:276-297`. The expected result (`REORDER_GAP_DEADLINE`) is also what the pre-T02 code
  produces, and the test does not assert that the terminal batch emptied the log
  (`log.retainedEvents(TASK_ID) == 0` after `log.onCommittedBatch(batch6)`; batch 5 was logged first, so a missing drop would
  leave 1 event). A broken terminal drop would let the bounded close happen for a different reason, or turn into a replay.
- Smallest fix: assert `assertEquals(1, log.retainedEvents(TASK_ID))` before and `0` after logging the terminal batch.

---

## UNSURE

### U1. Replay items lose the legacy shape (`legacyTaskSummary`, `proposalBatchEventIndex`, `committedSnapshot`), which matters for T02 on 0.3/1.0 streams
- `CommittedEventLog.java:214-215` builds replay items as `new LocalEventQueueItem(event, null, false, null, false, false, -1, generation)`.
  The live path (`MainEventBusProcessor.java:565-566` and `911-913`) sets `legacyTaskSummary=true`, `proposalBatchEventIndex=index`
  and the committed snapshot for proposal-origin batches. `DefaultRequestHandler.suppressCoveredProposalEvents`/`proposalSummaryOrEvent`
  (`:1862-1926`) use those fields to give 0.3/1.0 clients one Task summary and suppress the tail.
- T01 is fine on this point: only a 1.1 cursor client replays, and 1.1 is canonical. T02 is different. Gap replay runs for
  plain `onSubscribeToTask` and for `observeSendStream` (`DefaultRequestHandler.java:1436`, `2295-2317`), which also serve 0.3/1.0
  clients. Before T02 such a gap ended with an `InternalError`. Now the gap events are delivered as raw canonical events,
  in a different shape from the live items around them. The stream stays valid but not identical.
- No test covers a legacy-version observer with a gap replay (R8 is tested only on the cursor path).
- Decision needed: either accept and document the shape difference, or restrict gap replay to canonical items. Smallest
  fix if it must be avoided: have the log also store `legacyTaskSummary`/`proposalBatchEventIndex` from the tap
  (`MainEventBusProcessor.tapCommittedBatch` does not receive them today), or skip replay when the observer is below 1.1.

### U2. The sizer (JSON encoding) runs under `Observation.lock`
- `PublicationReconciler.java:770` (`holdReplayLocked`) calls `owner.sizer.applyAsLong`, which JSON-encodes each replay event
  (up to 128 events or 2 MiB) while holding `lock`. It is reached from `complete` (`:712`, request thread) and from `check` (`:814`, `:859`,
  scheduler thread). The event-bus thread's `admit` (`:627`) takes the same lock, so every commit for that task waits for the encoding.
  `admit` itself sizes before taking the lock (`:624`), so this is a new pattern, not an existing one.
- Bounded, so no deadlock; only latency on the event bus. Smallest fix: have `retained` return each entry's already computed
  `Entry.bytes` (the log sized them at tap time), or size the replay before `synchronized (lock)`.

### U3. The tap and log are on by default but no transport can ask for a cursor yet
- Every committed batch is JSON-encoded on the event-bus thread before child distribution (`CommittedEventLog.java:107-109`)
  and retained up to 64 MiB of encoded size (more as live objects). The log is on for every handler by default
  (`DefaultRequestHandler.Builder` field `new CommittedEventLog()` and `initConfig` `:467`), but the only consumers are cursor
  observation (no transport passes a cursor until T07) and gap recovery (off by default). The handoff documents the cost.
- Not a defect against the cards. Consider shipping default-off (`a2a.committed-event-log.enabled`, builder default `null`)
  until T07 turns it on.

### U4. Builder rebinding of a caller-supplied reconciler's log
- `DefaultRequestHandler.java:839-840` then `installReplayLog` (`:564-587`) calls `publicationReconciler.committedEventLog(log)`,
  or `committedEventLog(null)` when the builder log is `null`. A reconciler the caller built with its own log (the new public
  constructor/`forTaskStore` overloads) is overwritten. A reconciler shared by two handlers ends up bound to the last handler's log.
- Smallest fix: set the reconciler's log only when it has none, or document that the handler owns that field.

### U5. `complete()` returns `true` even when the attach then failed with overflow
- `PublicationReconciler.java:750-755`. If the replay was held and a later `beforeInstall` charge overflows, `fail(overflow)`
  runs but `return replayed` is still `true`. `subscribe` then omits the opening Task (`DefaultRequestHandler.java:1817-1819`), so the
  client sees only the `InternalError` instead of a snapshot followed by it. The observation is closed either way, so this
  is cosmetic. Smallest fix: `return overflow == null && replayed;`.

### U6. Retention and ordering assumptions in the log
- `CommittedEventLog.java:269-278`: `trim` stops at the first (lowest-generation) entry that has not expired. An entry that is tapped out of
  generation order (documented for the `mainQueue == null` branch, `MainEventBusProcessor.java:773`) and therefore has a recent
  `storedAtNanos` at the front can keep older-stored entries behind it past retention. Bounded by the event, byte and task
  bounds.
- `CommittedEventLog.java:112`: a non-terminal batch tapped after that task's terminal batch recreates a log for a finished task
  until retention or LRU. Same bounds.
- No fix needed unless out-of-order taps become common.

### U7. No concurrent test for the log's bounds
- `CommittedEventLogTest` has no thread, latch or barrier. By inspection the bounds hold: every read and write of `tasks`
  and `totalBytes` is inside the single `synchronized (lock)` (`CommittedEventLog.java:99`, `110-125`, `129`, `202-218`, `222-239`), and
  the sizer runs outside it. Only the missing test is unsure.
- Smallest fix: one test with N threads calling `onCommittedBatch`/`retained` for a few tasks and asserting
  `retainedBytes() <= maxTotalBytes`, `retainedTasks() <= maxTasks` and, per task, `retainedEvents(task) <= maxEventsPerTask`.

### U8. `P4-T02-review.md` was committed in the implementation commit
- `8de8a7bae` contains the implementation, the handoff ("Review Corrections Applied") and `reviews/P4-T02-review.md` together.
  The plan says an independent review comes from "a separate fresh-context Bob session, never the implementing session". Authorship cannot be
  verified from the repo, but a review inside the implementation commit does not look independent, and it has errors: it
  reports 98 tests where the handoff reports 100, and it cites `server/events/PublicationGapRecoveryTest.java` as a main-source path.
  Treat it as self-review. It does not count as independent evidence, and its "OK" list is not relied on here.

---

## OK

### O1. Item 1 - unregister on every terminal/ended/failure path
- `terminalSeen` is set only in `drainLocked` (`PublicationReconciler.java:906`). Its callers all unregister: `admit` (`:647`, `:653-654`),
  `complete` (`:747`, `:752-753`) and `check` (`:815`, `:831-832`, `:836-838`). `judgeHeadLocked` ignores `drainLocked`'s return
  (`:860`) but `check` re-reads `terminalSeen` (`:831`), and a replay item is never final (built with `false, false`).
- `ended`/`failure` are set only in `fail` (`:879-880`), which unregisters at `:887` before `terminateObservation`.
  `childClosed` unregisters through `onChildClosed` (`:789-792`). The T02 defect (early `return null` skipping the unregister) is gone.
  Covered by `absentIntermediateEventFollowedByLiveTerminalItemReplaysAndUnregistersObservation`.

### O2. Item 1 - nothing under `lock` calls back or blocks, apart from U2
- Under `Observation.lock`: `child.offerToQueue` (non-blocking `queue.offer`; a full queue calls `close(true)` and then
  `onChildClosed`, which takes only `registryLock`; the documented lock order `PublicationReconciler.java:561-562`), `owner.nanoClock`, and now
  `CommittedEventLog.retained` (`:812`, `:857`). Lock order is `Observation.lock` -> `CommittedEventLog.lock`. The log never
  calls the reconciler, queue or an observation while holding its lock (`CommittedEventLog.java:110-125` only touches its own maps and the injected
  clock), so there is no cycle. `unregister` and `fail`'s `terminateObservation` run after the lock is released.

### O3. Item 1 - `judgeHeadLocked` preserves pre-T02 behavior with no log
- Compared with the removed code in the T02 diff: the same `head <= watermark || !held.isEmpty()` reset, the same first sighting,
  the same `now - suspectSince >= gapDeadline` test. With `replayLog == null` it falls through to `STRANDED_WATERMARK`
  (`:867`), and the reorder branch to `REORDER_GAP_DEADLINE` (`:820`, `:823`). The only change is that `head.isEmpty()` is
  now `!head.isPresent()` at the call site. The 37 pre-existing `PublicationGapRecoveryTest` tests pass unchanged.

### O4. Item 2 - bounds under concurrency and accounting
- Per-task events/bytes/retention, total bytes, task count and the idle sweep are all enforced inside one monitor
  (`CommittedEventLog.java:110-125`, `trim` `:269-278`). A duplicate or replacement generation subtracts the replaced entry's bytes before
  adding (`:258-266`); an out-of-order generation lands in the sorted `TreeMap`. The eviction `while` cannot hit an empty map: every
  removal subtracts exactly the removed bytes, and an oversize event leaves no empty entry (`:117-120`). Tested by
  `retainedBytesAreExactAcrossReplacementTerminalDropAndClear` and `aSingleEventLargerThanThePerTaskBoundLeavesNoEmptyEntryBehind`.
  Reads (`retained`) promote the task in the access-order map under the same lock. See U7 for the missing concurrent test.

### O5. Item 2 - a terminal batch always drops the log
- `CommittedEventLog.java:98-102` drops the task on `batch.isFinal()` (includes `TASK_STATE_UNSPECIFIED`) and never stores it. The tap is called
  for every local, replicated and no-queue batch (`MainEventBusProcessor.java:773`, `864`), before distribution and before any observer
  sees it. The only exception is the documented "not tapped" cases (compat bootstrap, no events). See U6.

### O6. Item 3 - `completeAttach` cursor rules
- `cursor == head` -> `complete(head)` and `true`, no replay (`CommittedEventLog.java:179-182`); `cursor > head` or negative -> snapshot
  (`:175-178`); partial or evicted -> `retained` returns `null` -> snapshot (`:184-187`, `:208-211`); a buffer too small -> `holdReplayLocked` rolls back and returns
  `false`, the attach completes from the snapshot and the observer stays healthy (`PublicationReconciler.java:763-781`; test
  `aReplayThatDoesNotFitTheObserverBufferFallsBackToTheSnapshotAndKeepsTheObserverHealthy`). Tests cover each case
  (`ObserveTaskReplayTest` `:208-318`).

### O7. Item 3 - nothing at or below the cursor, no duplicates with the live overlap
- The watermark is set to `cursor` (`first replay generation - 1`, `:736-738`); held items at or below it are uncharged (`:743-745`); `admit` discards
  `generation <= watermark` and a generation already held (`:631-641`); `holdReplayLocked` skips a generation a live delivery holds (`:767-769`).
  Covered by `betweenRegistrationAndSnapshot`, the committed-not-yet-tapped and tapped-not-yet-distributed rigs
  (`ObserveTaskReplayTest.java:127-180`), each with local and injected-remote variants where relevant.

### O8. Item 4 - wiring for CDI and builder
- CDI: `initConfig` calls `installReplayLog` (`DefaultRequestHandler.java:467`) and then builds the reconciler with `replayLog` (`:470-471`). Builder:
  `build()` calls `installReplayLog` (`:840`). The lazy cursor reconciler gets `replayLog` (`:613-615`) and later changes are propagated (`:574-586`).
  `a2a.committed-event-log.enabled` is strict (`committedEventLogEnabled`, `:501-515`).

### O9. Item 4 - tap registered once, removed on shutdown
- `installReplayLog` removes the previous log before adding the new one (`:564-568`, `:580`); `@PreDestroy`
  nulls `replayLog` under the same lock that creates the lazy reconciler, closes it, removes the listener and clears the log (`:536-558`).
  `CommittedEventLogProvisioningTest` pins re-install and destroy. A bare handler with no processor installs nothing (`:569`).

### O10. Item 4 - no cursor can reach `onObserveTask` for a non-1.1 client today
- Only three call sites exist: `JSONRPCHandler.java:504-510` (throws `UnsupportedOperationError` before the call when
  `lastSeenGeneration != null`), `GrpcHandler.java:509-516` (rejects a negative cursor and any cursor), `RestHandler.java:532` (passes
  `null`). The 0.3 conversion handler never calls `onObserveTask`. 0.3/1.0 gRPC goes through `onSubscribeToTask` (`:518-523`).

### O11. Item 5 - batches are not logged twice; other tests assert their preconditions
- `PublicationGapRecoveryTest` fixtures register the log with the processor but publish with `mainQueue.distributeToChildren`
  (`:1379-1381`), not through the processor, and tests call `log.onCommittedBatch` once per batch by hand; the one rig that does both
  (`handlerObservationRecoversMissingIntermediateEventThroughReplayLog`, `:484-507`) logs gen 5 by hand (never published) and gen 6 only through the
  processor, so nothing is double. `ObserveTaskReplayTest`'s rig has `log` as the only log listener; the extra listener at `:166` is a
  probe. Preconditions are asserted in the R6 tests (`:412-413` assert that push and replication counts are non-zero first, so the "no
  change" check can fail), the cleanup test (`:361`), the buffered/watermark assertions in `PublicationGapRecoveryTest` (`:201-203`, `:233-234`, `:257-260`, `:288`)
  and the terminal tests (`retainedEvents == 0`). Exceptions: D2, D3.
- Tests that would still pass with their T02 production change reverted, all intentional regression guards of the old bounded close:
  `absentIntermediateEventWithEvictedLogFallsBackToBoundedClose` (D2), `absentIntermediateEventWithPartialLogFallsBackToBoundedClose`,
  `gapInFrontOfLiveTerminalBatchWhereTerminalDroppedLogClosesWithReorderGapDeadline` (D3),
  `lostTerminalPublicationCannotBeReplayedAndClosesTheObservationWithGetTaskGuidance`. The other 8 new T02 tests fail without the replay (they expect delivered
  generations, no failure or `BUFFER_OVERFLOW`). For T01, the handoff's own mutation probes (contiguity, tap removal, forced opening Task)
  were not re-run (reviewer is read-only), so that claim is unverified here.

### O12. Item 6 - scope and style
- The T01 diff touches only the T01 card's files plus the decorator and its test; the T02 diff only `CommittedEventLog` (visibility and
  boundary guard), `PublicationReconciler`, `DefaultRequestHandler` wiring and `PublicationGapRecoveryTest`, plus its handoff/review.
  A script check of every import in the eight touched source and test files found no unused import and no star imports.
  Public and package-private additions carry Javadoc (`Limits` compact constructor has none, as with other records here).
  Package rule respected (new types in `org.a2aproject.sdk.server.events`, which already belongs to `server-common`). Commit titles
  follow Conventional Commits. See D1 for the documentation gap and U8 for the review-file issue.

---

## Round 2: verdict on the implementer's corrections (working tree on top of `8de8a7bae`)

Re-reviewed the correction diff only. Card selectors re-run (server-common 108 run, OpenTelemetry server 37 run, 0 failures,
0 errors, 0 skipped; no Docker tests in either selector). BUILD SUCCESS.

| Finding | Verdict | Evidence |
|---|---|---|
| D1 documented bound | Fixed | `PublicationReconciler` class Javadoc and "Bound" section, `configuration.md` recovery text, new "Committed Event Log" section for `a2a.committed-event-log.enabled`; notes that no transport passes a cursor until P4-T07. |
| D2 evicted-log test precondition | Fixed | `PublicationGapRecoveryTest` asserts `retainedEvents` 1 before the clock advance, 0 after. |
| D3 terminal-drop test precondition | Fixed | Same test class asserts 1 before and 0 after the terminal batch is logged. |
| U1 legacy shape of replayed gap events | Documented, not fixed | Stated in Javadoc and `configuration.md`; no test pins it. Revisit before T07/T08. |
| U2 sizer under `Observation.lock` | Deferred | Latency only. |
| U3 log on by default | Deferred | Documented in `configuration.md`. |
| U4 builder overwrote caller's reconciler log | Fixed | `DefaultRequestHandler.bindReplayLog`; `aReconcilerSuppliedWithItsOwnLogKeepsItAfterBuild`. |
| U5 `complete()` returned `true` after overflow | Fixed | Returns `overflow == null && replayed`; `anAttachThatFailsAfterTheReplayWasHeldTellsTheObserverToSendTheSnapshot`. |
| U6 retention/out-of-order edge cases | Deferred | Bounded. |
| U7 no concurrent bounds test | Fixed | `concurrentCommitsAndReadsKeepEveryBound`: 8 threads, shared generations so replacements race, start latch, finite timeouts, asserts the three bounds and `retainedBytes == retained events x 100` (no byte drift). |
| U8 review file inside implementation commit | Mitigated | `P4-T02-review.md` now opens with a self-review disclaimer. |

No new defects found in the correction diff. T01+T02 is accepted with U1, U2, U3 and U6 carried forward as follow-ups.
