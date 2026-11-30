# P4-T03 recheck review (correction diff on top of acd6d8f04)

Reviewer: fresh-context Bob. Scope: `git diff` of `LongPollWaiters.java`, `LongPollWaitersTest.java`,
`LongPollProvisioningTest.java`, `docs/content/dev/configuration.md` and `handoffs/P4-T03.md`. Nothing was edited.
`reviews/P4-T03-review.md` and `reviews/P4-T03-final-review.md` were ignored. `git diff --stat -- server-common/src/main` shows only `LongPollWaiters.java` changed in production.

## Run evidence (the two requested commands only; podman running)

1. Long-poll selector (`/tmp/p4t03rev/recheck1.log`), BUILD SUCCESS:
   - server-common: `LongPollWaitersTest` 27, `LongPollGetTaskTest` 14, `LongPollProvisioningTest` 5. 46 run, 0 failures, 0 skipped.
   - JPA: `JpaLongPollAuthorityH2Test` 2, **`JpaLongPollAuthorityPostgresTest` 2 (ran, 3.4 s, 0 skipped; surefire output shows `postgres:16` created and "started in PT0.99S")**, `JpaLongPollBootstrapTest` 1. 5 run, 0 failures.
   - OpenTelemetry server: `OpenTelemetryRequestHandlerDecoratorTest` 39 run, 0 failures, 0 skipped.
2. `DefaultRequestHandlerTest` (`/tmp/p4t03rev/recheck2.log`): 74 run, 0 failures, 0 skipped, BUILD SUCCESS.
These match the figures in the handoff's "Selector results".

---

## DEFECT

### R1. D3b: the test does not confirm that the new registry stays registered after re-install (test only)
- Evidence: `LongPollProvisioningTest.java:111-124` (`installingAgainDetachesThePreviousRegistryFromTheTap`). It verifies only that the old spy gets no further batch after `handler.initConfig()`. It never observes the registry that `initConfig` installed (`DefaultRequestHandler.java:479-480`). If `installLongPoll` removed the previous registry and then failed to add the new one (for example `mainEventBusProcessor.addCommittedBatchListener(waiters)` at `:606` deleted), the test would stay green. The old-registry half is real: it uses the real processor tap (`commitAndPublish` with no task queue reaches `tapCommittedBatch`, `MainEventBusProcessor.java:773`), and reverting `removeCommittedBatchListener(previous)` makes the count 2.
- Smallest fix: in the same test, after `initConfig()` with `a2a.long-poll.recheck-interval.millis` set very large (so only the tap can wake), start `handler.onGetTask(params(<current generation>), ctx)` on the executor, wait for the waiter's two reads, `commit(...)`, and assert the poll returns the new generation. Alternatively `builder.longPoll(second spy)` followed by a second builder-level install. Either one proves the new registry receives batches.

---

## UNSURE

### R2. U1: the post-registration cancel check (`LongPollWaiters.java:208-210`) has no test
- The production logic is correct by inspection. `cancelled.set(true)` then `waiterRef.get()` in the callback, against `waiterRef.set(waiter)` then `cancelled.get()` in `poll`, are all volatile (`AtomicBoolean`/`AtomicReference`), so at least one side sees the other. A cancel in the window between the first read and `register` is therefore never lost.
- The new test `aDisconnectBeforeRegistrationReturnsPromptlyAndLeavesNoWaiter` (`LongPollWaitersTest.java:188-202`) fires the callback inside read 1, so it exercises only the pre-registration check at `:203`. Deleting `:208-210` leaves every test green. It would be reachable by firing the callback from the mocked scheduler's `scheduleWithFixedDelay` answer (called in `register`, `:343-349`, before the waiter exists).
- Fix, if wanted: that test, asserting `reads == 2`, then return with `waiterCount() == 0`.

### R3. D2: the "no scheduler thread starts" assertion cannot fail
- `LongPollProvisioningTest.java:150-153` (Awaitility check for a thread named `a2a-long-poll`). The scheduler is created only in `register` (`LongPollWaiters.java:352-361`). `initConfig` never registers a waiter, so this holds with or without the D2 fix. The assertion that carries the proof is `assertThrows(IllegalArgumentException.class, handler::initConfig, ...)` at `:149`, which does fail without the fix (the handoff shows the failing output). The thread check is harmless but proves nothing. It is also global JVM state.
- The guarding itself is OK: see O2.

### R4. U3 wording: two residues and a docs gap
- `LongPollGetTaskTest.java:66` ("the poll never mutates anything") and the test name at `:127` still say it. They are not in the correction diff and are true for that fixture (a task already past generation 0). Developer decision whether to soften.
- `docs/content/dev/configuration.md` "Invalid values" bullet still says "A non-numeric or non-positive bound", so it does not mention that too-large bounds are now rejected.
- `handoffs/P4-T03.md:44` still says the `a2a.long-poll.*` properties are "not in `a2a-defaults.properties` or the docs page". Both were done later (same file, item 1 "Done"). Stale text.

### R5. D3a: the real-time bounds are reasonable but wall-clock
- `LongPollWaitersTest.java:253-267`. Expected end is about 500 ms (400 ms deadline, ending on the 250 ms tick at 500 ms). Bounds are >= 300 ms and < 1200 ms; the backstop is 1500 ms. The test fails if the scheduler tick never fires, so it does what is asked. A 700 ms margin on a loaded CI box is the only flake risk. Not a defect.

---

## OK

### O1. D1 (stale authority-read token)
- One registry-wide counter: `private long readTokens;` (`LongPollWaiters.java:126`), `long token = ++readTokens;` at `:294` inside `synchronized (lock)` (`:279`). The entry stores it for matching (`:295`, checked at `:317` under the lock).
- The removed `entry.readToken++` on abandon is safe: after abandon `readInFlight` is false, so a late answer fails the `!entry.readInFlight` guard at `:317`; if a new read starts, it takes a fresh global token. The abandoned-read test (`LongPollWaitersTest.java:~424-440`) still passes.
- New test `anOldReadFromAPreviousEntryForSameTaskIsIgnoredByTokenWhenNewEntryExists` (`:443-475`). I traced it with a per-entry counter. Both reads get token 1, so completing request 0 with head 99 is accepted for the new entry, clears `readInFlight` and wakes the waiter (which goes back to waiting). Request 1 is then dropped, so `secondPoll` times out at `:472`. It therefore fails if the counter is per-entry again. Read counts for `awaitReads(3)` are deterministic.

### O2. D2 (overflowing bounds)
- `Limits` compact constructor (`:97-104`) now evaluates `maxWait.plus(authorityReadDeadline).plusSeconds(1).toNanos()` (exactly the `poll` expression at `:217`), `recheckInterval.toNanos()` and `authorityReadDeadline.toNanos()`, and maps `ArithmeticException` to `IllegalArgumentException`. The sum covers `maxWait.toNanos()` used in `register`. `Duration.plus` overflow is also an `ArithmeticException`, so it is caught.
- The other configured values: `max-waiters` goes through `Integer.parseInt` plus `maxWaiters <= 0`; non-numeric strings are `NumberFormatException` (an `IllegalArgumentException`). `now + toNanos()` additions stay within long range because the sum above fits, and the `now - deadline >= 0` idiom is wrap-safe for intervals below 2^63. No unguarded `toNanos()` or `plus` on a configured value remains.
- Provisioning test row `a2a.long-poll.max-wait.millis=9223372036854775807` (`LongPollProvisioningTest.java:148`) makes `initConfig` throw, and without the fix nothing is thrown, so it fails on revert (see R3 for the thread check).

### O3. D3a: see R5. It asserts both a lower and an upper bound, and fails if the tick never fires (the backstop would end it at about 1500 ms).

### O4. D3b (first half)
- `destroyingTheHandlerDetachesTheRegistryFromTheTap` (`:97-108`) and the old-registry half of `installingAgainDetachesThePreviousRegistryFromTheTap` use a Mockito spy registered through the builder and the **real** `MainEventBusProcessor` tap. A first commit proves the spy is registered (`times(1)`), and a second proves detachment. They fail when `removeCommittedBatchListener(previous)` is reverted (`DefaultRequestHandler.java:593-595` for re-install, and the `installLongPoll(null)` call in `closePublicationReconciler`, `:582`). The remaining part is R1.

### O5. U1 (cancel before first read and registration)
- The callback is installed first (`LongPollWaiters.java:191-199`), before `reader.read()` (`:202`) and `register` (`:206`). A disconnect during or after the first read returns the task read without registering (`:203`), leaving no waiter. A disconnect between the first read and `register`, or just after it, is handled by the `cancelled` check at `:208-210` plus the callback's `waiterRef` branch.
- Exit paths: the `finally` (`:222-229`) clears the callback always and unregisters only when a waiter exists. That covers capacity refusal (`register` throws, waiter null), a denied read, interruption and normal return. `Waiter.end` keeps the first reason, and `unregister` is idempotent, so a cancel during the wait ends the waiter once.
- Test: `aDisconnectBeforeRegistrationReturnsPromptlyAndLeavesNoWaiter` fires the callback inside read 1. With a late installation the callback is null, the poll registers and waits, and `poll.get` times out. It also asserts `reads == 1` and `waiterCount() == 0`. The existing test `aDisconnectThroughTheCallContextEndsTheWaitAndReleasesTheWaiter` (`:172`) still covers a cancel while waiting.

### O6. U2 and U3 text
- `poll` Javadoc (`:175-176`) now states that the caller's own store reads are not deadline-bounded and that only the waiting period is. `configuration.md:207-212` says the wait "emits no events, webhooks or replication" and that a legacy generation-0 row can be baselined to generation 1 (existing behaviour shared with subscribe). "Never changes the task" is gone from docs and the handoff. The class Javadoc (`:63-65`, "the registry never ... mutates anything ... creates no mutation, webhook, replication or generation") refers to the registry itself and remains accurate.

### O7. Regressions
- A request without `currentGeneration` is unchanged: `DefaultRequestHandler.java` is not in the diff, and `DefaultRequestHandlerTest` passes (74).
- No new call out of the registry under `lock`: the diff adds only a counter increment (`:294`) and an `AtomicBoolean`/`AtomicReference` callback in `poll` that takes no registry lock. `signalFor`, `readDone`, `tick` and `close` are unchanged in structure.
- The changed hunks have no unused or star imports (scripted check on the three Java files; the new imports `AtomicBoolean`, `AtomicReference`, `LongPollWaiters`, `TaskMutationPlanner`, `TaskState`, `TaskStatusUpdateEvent`, Mockito `spy/times/verify/any` are all used). New code has Javadoc where it adds members (`commit` helper); the pre-existing missing Javadoc on the `Limits` constructor is unchanged.
