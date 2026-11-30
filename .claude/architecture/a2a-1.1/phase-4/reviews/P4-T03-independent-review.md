# P4-T03 independent review (GetTask long-poll core), commit acd6d8f04

Reviewer: fresh-context Bob. Read-only review: no production or test edits, no commit.
Inputs: `AGENTS.md`, plan "Cost controls" and the T03 card, `handoffs/P4-T03.md`, `handoffs/P4-T01.md`,
`git show acd6d8f04`, and the production and test files it touches. The implementer's `P4-T03-review.md` and
`P4-T03-final-review.md` were not used.

## Run evidence (card Selector only, no reactor build)

`mvn -B -ntp -pl server-common,extras/task-store-database-jpa,extras/opentelemetry/server -am test -Dtest='LongPollWaitersTest,LongPollGetTaskTest,LongPollProvisioningTest,JpaLongPollAuthorityH2Test,JpaLongPollAuthorityPostgresTest,JpaLongPollBootstrapTest,OpenTelemetryRequestHandlerDecoratorTest' -Dsurefire.failIfNoSpecifiedTests=false`

- Run 1 (`/tmp/p4t03rev/run.log`): `JpaLongPollAuthorityPostgresTest` errored with "Could not find a valid Docker environment"
  (podman was not running). **Not-run evidence**; it was an environment fault, not a code fault. The build stopped at the JPA module.
- Run 2 (`/tmp/p4t03rev/run2.log`, podman running, `-Dmaven.test.failure.ignore=true`):
  - server-common: `LongPollWaitersTest` 25, `LongPollGetTaskTest` 14, `LongPollProvisioningTest` 3. 42 run, 0 failures, 0 skipped.
  - JPA: `JpaLongPollAuthorityH2Test` 2, **`JpaLongPollAuthorityPostgresTest` 2 (ran, 4.3 s, 0 skipped; the surefire output shows
    `postgres:16` created and started by Testcontainers)**, `JpaLongPollBootstrapTest` 1. 5 run, 0 failures, 0 skipped.
  - OpenTelemetry server: `OpenTelemetryRequestHandlerDecoratorTest` 39 run, 0 failures, 0 skipped.
- Not run (outside the card's Selector): `DefaultRequestHandler*Test` and the other regression classes the implementer added.
  The card's Selector names none, although `DefaultRequestHandler.onGetTask` changed (plan cost control 3 asks for named extras on the card).

---

## DEFECT

### D1. Authority-read tokens are per `TaskEntry`, so a late answer from a previous entry can be accepted by a new one (Q3, low severity)
- Evidence: `LongPollWaiters.java:418` (`private long readToken` inside `TaskEntry`, starts at 0), `:268` (`++entry.readToken`),
  `:290` (`entry.readToken != token || !entry.readInFlight`). `unregister` removes the entry when its last waiter leaves (`:343-345`)
  even while its head read is still in flight. A later poll on the same task id creates a new `TaskEntry` (`:329`) whose first read again gets token 1.
  The old read's late `readDone(taskId, 1, ...)` then matches the new entry and `readInFlight`.
- Effect: the stale (older, possibly lower) head is taken as the new entry's answer. The waiter is not woken, and `nextRead` moves
  forward by one `recheckInterval`. The real answer of the new read is then dropped (`readInFlight` is already false). A cross-node or
  bootstrap-only change is therefore found one interval late. It is bounded by the waiter's own deadline and needs an old read that outlives its entry. It cannot
  wake a waiter wrongly, because a woken waiter re-reads. The "late answer ignored by token" guarantee (`:260`, test at `LongPollWaitersTest.java:401`) holds
  only within one entry lifetime.
- Smallest fix: one registry-wide counter instead of the per-entry one, e.g. `private long readTokens;` and `long token = ++readTokens;` at `:268`, under `lock`.
  Add a test: abandon or end the entry with a read in flight, re-poll the same task, complete the old read, and assert that it is ignored.

### D2. `Limits` accepts bounds whose nanosecond arithmetic overflows; the failure comes at request time, not at initialization (Q5/Q3, low-medium)
- Evidence: `LongPollWaiters.java:87-95` only checks `> 0`. `optionalMillis` at `DefaultRequestHandler.java:555-558` is `Duration.ofMillis(Long.parseLong(..))`. A value such as
  `a2a.long-poll.max-wait.millis=9223372036854775807` passes `initConfig`, then `register` (`:328`, `limits.maxWait().toNanos()`) and `poll` (`:192`,
  `maxWait.plus(..).plusSeconds(1).toNanos()`) throw `ArithmeticException`, an unchecked error that is not an `A2AError`.
  In `register` this happens after `startScheduler()` (`:319-326`), so the scheduler thread stays up with `waiterCount == 0` until the next register/unregister.
- Why it counts: the review brief says "a bad value fails initialization", and the T01 second review set a precedent (`CommittedEventLog.Limits`
  "rejects a negative or overflowing retention").
- Smallest fix: in the `Limits` compact constructor, force the arithmetic and convert failure to `IllegalArgumentException`
  (`maxWait.plus(authorityReadDeadline).plusSeconds(1).toNanos()`, `recheckInterval.toNanos()`). Add a provisioning-test row for an overflowing value.

### D3. Two tests would still pass with their production behaviour removed (Q7)
- `LongPollWaitersTest.withTheRealSchedulerTheDeadlineHoldsAndNoThreadOrWaiterIsLeftBehind` (`:234-247`). The head is constant at 5 and the call is
  made without a clock. If the scheduler's deadline (`tick`, `:255`) never fired, the real-time backstop in `Waiter.await` (`:463-474`, 400 ms + 100 ms + 1 s)
  would still end the wait with generation 5 and `waiterCount() == 0`. The test never asserts a lower or upper elapsed time, so it does not prove the 400 ms deadline.
  The JPA test at `JpaLongPollAuthorityDatabaseTest.java:76` does assert a lower bound; this one should too (and an upper bound below the backstop).
- `LongPollProvisioningTest.destroyingTheHandlerReleasesAWaiterAndTurnsLongPollOff` (`:70-86`) and the builder/initConfig paths. Nothing asserts that the
  registry is removed from the processor's tap on shutdown or re-install (`DefaultRequestHandler.java:593-595`). Reverting
  `removeCommittedBatchListener(previous)` leaves the tests green, because a closed registry ignores batches. `CommittedEventLogProvisioningTest` has such an
  assertion for the log, so the T03 equivalent is missing. This is the "unregister on shutdown" half of Q1.
  Smallest fix: a processor-level check (for example a counting listener or `deliverCommittedBatch` reaching a spy registry) after `closePublicationReconciler()`
  and after a second `installLongPoll`.

---

## UNSURE

### U1. Disconnect that arrives before the cancel callback is installed is lost (Q2)
`LongPollWaiters.java:177-184`. The first `reader.read()` (`:177`) and `register` run before `context.setEventConsumerCancelCallback` (`:183`).
A disconnect in that window is invoked on a context with no callback and never reaches the waiter. The result is bounded: the waiter lives to `maxWait` (30 s) and
holds one of 1024 slots. The transport (T06) could also check for disconnect after installing it, but nothing in T03 covers the window.
Possible fix: install the callback before the first read, or have T06/T08 re-check `invokeEventConsumerCancelCallback` state after the call starts.
`poll` also overwrites and then nulls any existing callback on the context (documented in the handoff). That is fine only if no other user of the context exists.

### U2. The caller's own reads are not deadline-bounded (Q3)
The authority reads are bounded (`readDeadline`, `:259-264`). But the check, the recheck and each wake call `reader.read()` on the caller's thread with no deadline
(`:177`, `:188`), and none of them is interruptible by `tick`, cancel or `close()` (`:386`). A hung store read blocks the request thread beyond `maxWait`;
after a timeout, cancel or close the poll also does one more such read before it returns (`:187-190`). This equals plain `onGetTask` behaviour, so it may be acceptable,
but "a wait must never outlive its bound" is then true only for the waiting part. Needs a developer decision; the handoff does not record it.
Related: `Waiter.await` is given a fresh full backstop on every loop iteration (`:192`), so the real-time backstop does not bound repeated spurious wakeups if the scheduler is
dead. The injected-clock deadline in `tick` is the actual bound.

### U3. A poll can mutate a legacy row, contradicting "A poll never mutates a task" (Q2/Q6)
`readAuthoritativeTask` (`TaskManager.java:82-90`) goes through `AtomicTaskStore.readSnapshot`. For a legacy generation-0 row that baselines the task to generation 1
(handoff "Compat-bootstrap on a legacy store", `JpaLongPollBootstrapTest`). The commit message ("never mutates a task") and the docs line "The wait never changes the task" are
true for events, webhooks and replication only. The baseline is existing T14 behaviour shared with `subscribe`, and the first leg is authorized, so it is not a security defect.
But the wording is overstated: soften the commit/doc text or note the baseline.

### U4. A caller ahead of the head is not woken early by a cross-node terminal commit (Q1/Q2)
`readDone` wakes only when `waiter.generation < head` or the task is absent (`:302`). A waiter with `currentGeneration >= head` whose task becomes terminal on **another** node is
not woken by the periodic read (the tap's terminal wake, `:233`, is node-local only), so it waits until `maxWait`. Such a caller is abnormal (ahead of the server), and the plan says only
"newer, final or deadline". Needs a decision; fix is to have the head read report terminal state, which would change `AuthorityHead`, so it is not a one-line fix.

### U5. Weak negative assertions (Q7)
`assertFalse(poll.isDone())` after `tick()` is a snapshot of an async future with no handshake, so it cannot fail reliably if production wrongly ended the wait early
(`LongPollWaitersTest.java:163, 377, 392, 412`). The deterministic parts (`head.requests()`, `signalFor` return values, `waiterCount`) carry the real checks, so the tests
are meaningful overall. The `Awaitility` thread-name checks (`:243-245`, `LongPollGetTaskTest.java:246-248`) depend on global JVM thread state, so they can cross-couple if tests ever run in parallel.

### U6. Scope: documentation and T01 property, and committed review files (Q6)
The card (plan `:253-271`) lists `server-common`, the JPA store and the OpenTelemetry decorator in its Selector and Todo. It does **not** list `docs/content/dev/configuration.md`
or `a2a-defaults.properties`. The commit adds docs for both the T03 `a2a.long-poll.*` keys and T01's `a2a.committed-event-log.enabled` (a T01 obligation, `P4-T01.md:107`). That is allowed by
AGENTS.md (`docs/content/dev/` only) and is harmless, but it is outside the card; confirm the developer wants it here. The commit also stores the implementer's
`reviews/P4-T03-review.md` and `P4-T03-final-review.md`. The working tree has a further modification to `P4-T03-review.md`, which I did not touch.

### U7. Process: tests written after the implementation (Q1)
The handoff admits the registry was implemented before its tests, so RED was never seen (cost control 2 says tests first). It compensates with mutation probes (tap off,
recheck off, capacity off, counter off). I checked the logic for the register/notify race by reading (below) and the L2 tests are deterministic, but the probes are not reproducible from the repo.

### U8. Per-task / per-caller cap is absent (Q3)
Only the global cap of 1024 per node exists (`:315`). One authorized caller can fill it for a single task and block everyone else with `InternalError`. The handoff records this
as an open decision (item 6). It meets "no unbounded growth", not "fair".

### U9. `StoreAuthorityHead` copies the reader pool of the private reconciler class (Q6)
`LongPollWaiters.java:477-517`. Deliberate, because `PublicationReconciler` was out of scope; it is recorded as a follow-up (handoff item 7). No defect.

---

## OK

### Q1. Tap and lost wakeups
- Registration: OK. `DefaultRequestHandler.installLongPoll` (`:590-607`) calls `mainEventBusProcessor.addCommittedBatchListener(waiters)` once per install and
  removes and closes a previous registry first. It is reached once from `initConfig` (`:479-480`) or `build()` (`:911-912`). Unregistering on shutdown is
  in `closePublicationReconciler` (`:582`) (but see D3 for the missing test).
- The tap is called after the commit and before child distribution (`MainEventBusProcessor.java:864`; contract in `P4-T01.md`), so a recheck after registration sees any batch whose tap was missed.
- Lost-wakeup window: OK. `poll` (`:173-203`) is check, register, then a loop of `rearm`, read, return-if-newer, `await`. A signal after registration is retained (`signalled`
  stays true until the next `rearm`, `:441-460`), and a commit before registration is seen by the first loop read. Tests
  `LongPollWaitersTest.java:120-152` drive both windows deterministically with an after-read hook and no sleeps.
- Out-of-order tap: OK. `signalFor` (`:220-240`) compares each waiter's own generation with the batch's maximum and never keeps a high-water mark;
  `LongPollWaitersTest.java:440-453` covers it.
- Changes with no tap (other node, compat bootstrap, empty commit): OK. The coalesced periodic head read (`:246-308`) covers them; tests `:328-436`, in-memory real store `:472-503`,
  JPA H2/Postgres `JpaLongPollAuthorityDatabaseTest`, bootstrap `JpaLongPollBootstrapTest`.

### Q2. Wait semantics
- `currentGeneration` below/equal/above: `mustWait` (`:206-208`) is `generation <= current && !final`; tests `LongPollWaitersTest.java:70-116`
  (newer returns at once and registers nothing, equal waits, ahead waits and answers at the deadline, terminal returns at once).
- Timeout, interrupt, cancel, close: waiter ends once (`Waiter.end` keeps the first reason, `:446-451`), `unregister` is idempotent (`:337-340`), the waiter is removed in `finally` (`:197-202`);
  tests `:156-247`.
- Max-wait: the deadline is `registration + maxWait` on the injected clock (`:328`), enforced by `tick` (`:255`); the backstop is real time.
- No `AtomicTaskStore`: `onGetTask` answers at once (`DefaultRequestHandler.java:926-928`; test `LongPollGetTaskTest.java:220-228`).
- A request without `currentGeneration` is unchanged: `readTaskForGet(..., false)` (`DefaultRequestHandler.java:943-951`) is the old `enforceRead` + `taskStore.get` + `TaskNotFoundError`
  sequence, followed by the same projection (`:935`); test `LongPollGetTaskTest.java:77-85`.

### Q3. Concurrency and bounds
- `maxWaiters` is checked under `lock` before the waiter is added (`:315-318`) and counted/uncounted symmetrically (`:331`, `:342`); tests `LongPollWaitersTest.java:298-323`, `LongPollGetTaskTest.java:173-188`.
- Nothing that can call back into the store, the queue or the caller runs under `lock`: `signalFor`, `readDone`, `tick` and `close` collect waiters under the lock and signal/end/start reads
  outside it (`:226-238`, `:250-275`, `:287-307`, `:387-393`). The only calls under the lock are the injected clock and scheduler start/stop; there is no lock-order inversion with the `Waiter` monitor.
- Authority reads are bounded: one in flight per task, abandoned at `authorityReadDeadline` (`:259-264`), pool of 4 plus a 1024-entry queue, rejection handled (`:507-509`); test `LongPollWaitersTest.java:401-417`.
- Concurrent register, notify, cancel and close: consistent (single lock, per-waiter monitor, idempotent end/unregister, `closed` checked in `register`).

### Q4. Authorization
`readTaskForGet(..., true)` runs `enforceRead` before every read (`DefaultRequestHandler.java:943-951`) and the registry calls it on the check, the recheck after registration and every wake.
The capacity error is reachable only after an authorized first read. The periodic head read returns only a generation number to the registry and never a task to the caller.
Revoked callers get `TaskNotFoundError`, not the task: `LongPollWaitersTest.java:249-294`, `LongPollGetTaskTest.java:192-216` (counts checks 1/2/3).

### Q5. Wiring and configuration
- CDI (`initConfig`, `:479-480`) and builder (`build`, `:911-912`) both install a registry for an `AtomicTaskStore`; `longPoll(null)` disables it; a builder-supplied registry is honoured
  (`longPollConfigured`). The registry is built from the builder's final state in `build()`, so later builder changes are picked up.
- Keys are strict: `Long.parseLong`/`Integer.parseInt` plus `Limits` positivity (`LongPollWaiters.java:91-93`); the four bad values (`0`, `-1`, `soon`, `0`) fail `initConfig`
  (`LongPollProvisioningTest.java:105-116`), subject to D2. Keys are optional and listed as comments in `a2a-defaults.properties` (no values set, so behaviour is unchanged).
- Docs (`docs/content/dev/configuration.md`, section "GetTask Long-Poll") match the real defaults: 30000 / 5000 / 5000 / 1024 and the ~10 s cross-node bound (code: 5 s + 5 s + 250 ms).

### Q6. Scope and style
- `PublicationReconciler.java`, `CommittedEventLog.java` and `MainEventBusProcessor.java` are **not** touched; only `DefaultRequestHandler` (T01/T03 different methods, per the plan's ownership table), `LongPollWaiters` (new),
  `a2a-defaults.properties` (comments) and the docs.
- The JPA tests and the OpenTelemetry test are card-listed: the card Selector names `extras/task-store-database-jpa` and `OpenTelemetryRequestHandlerDecoratorTest`, and the Todo says "L6 against in-memory and JPA stores" and "add the decorator override if missing, with a test".
  The decorator override already existed (`P4-T03.md` says no production change), so only the two decorator tests were added.
- No unused imports and no star imports in the new/changed Java files (scripted check; sorted). Minor Javadoc gaps only: no Javadoc on the public `Limits` compact constructor
  (`LongPollWaiters.java:87`) or on `TaskReader.read()` (`:102`).

### Q7. Tests (other than D3/U5)
Each new registry and handler test asserts its precondition (`awaitReads(2)`, `awaitRegistered`, `signalFor` return counts, `head.requests()`, `reads.poll(...)` ordering) and uses latches,
queues, an injected clock and a mocked scheduler. No `sleep` calls exist in the T03 tests. The JPA tests use real time only for generous upper limits (20 s) and a lower bound (`:76`).
The Postgres test executed (see run evidence).

### Known open decision, not a defect
The capacity failure is `InternalError` (-32603) (`LongPollWaiters.java:316`); mapping is deferred to the developer and T06/T08 (handoff "Must be done", item 2).
