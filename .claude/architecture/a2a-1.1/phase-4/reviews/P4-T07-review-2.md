# P4-T07 second independent review: JSON-RPC cursor-subscribe slice and one real cross-node check

- Reviewer: fresh-context Bob session. Model identity is unverified (not telemetry). Astra was not used. No subagent was used.
- Candidate: the corrected, uncommitted working tree on `support/a2a-1.1.0` over `a652e75f3`. `git log a652e75f3..HEAD` is empty.
- Method: read-only. I ran no Maven, no Docker and no tests. I used only `git status`, `git diff`, `git log`, `grep` and file reads. Nothing below says a test passed unless the developer's output shows it. At the time of review I had no run results from the developer.
- Inputs read: `AGENTS.md`; the plan (cost controls, sandbox workflow, trace rows R1-R9 and L1-L6, T07 and T08 and T09 cards); `handoffs/P4-T07.md` (with "Review corrections"); the first review `reviews/P4-T07-review.md`; the full diff and the new files; and the server-common, `JSONRPCUtils`, `ObserveTaskParamsMapper`, `ClientInputPolicy`, `Client.observeTask`, `A2AServerRoutes`, `VersionedOutputProjector` and `Phase3Cluster` sources that the checks needed. I did **not** reread the P4-T01, T02, T05, T06 and P3-T13 handoffs in full. I took the facts I needed from the source.
- The only file I wrote is this report. The first review was not touched by me.

## Verdict: REQUEST_CHANGES (revised after the developer's run; the first draft of this report said APPROVE conditional on green selectors)

The developer's broad run (`test.log`) produced two failures. One is caused by this task and is blocking, although the fix is small. The other is unrelated to T07. See "Update after the developer's run" at the end. Everything else I wrote stands: the production change is small and correct, and every first-review finding is fixed or reduced to a documented, narrower claim. The Should-Fix items are still recommended before T08.

## Findings

### Blocking

**B-new. A stale test now fails because T07 changed `JSONRPCTransport.observe`: `client/transport/jsonrpc/.../Phase3ClientGenerationTest.observeWithCursorIsRejectedBeforeAnyRequest`.**
`Phase3ClientGenerationTest.java:192-201` (log: `:195`, "Expected java.lang.UnsupportedOperationException to be thrown, but nothing was thrown").

- The test asserts the old behaviour that T07 intentionally removed (`JSONRPCTransport.java:358-362` no longer throws for a cursor on selected 1.1). Cursors 4 and 0 are now sent, so nothing is thrown and a request is made (`requests.size()` would be 2, not 0).
- It is the same class of miss as the first review's S5: a pre-existing test outside every T07 selector. Selector 2 lists `Phase3JSONRPCPublicClientTest`, `JSONRPCLongPollTransportTest` and `JSONRPCCursorTransportTest`, but not `Phase3ClientGenerationTest`. I should have searched for tests that assert the old cursor rejection; I did not (see the lesson in the addendum).
- It fails the T09 `clean install` and the module's `mvn install`.
- Suggested fix (developer or implementer; I did not change it): rewrite the test as the accept-side contract, or delete it, because `JSONRPCCursorTransportTest.observeSendsLastSeenGenerationOnWire` already covers the wire format. If you keep it, assert that cursors 4 and 0 do not throw and that each sends exactly one request carrying `lastSeenGeneration` (0 must be sent, not dropped). Keep `selectedOneZeroObserveIsUnsupportedBeforeAnyRequest...` (`:203-210`), which is still valid. Add `Phase3ClientGenerationTest` (jsonrpc) to the card's selector 2.
- The REST and gRPC `Phase3ClientGenerationTest.observeWithCursorIsRejectedBeforeAnyRequest` (`client/transport/rest/...:315`, `client/transport/grpc/...:260`) are still correct, because those transports are unchanged. T08 must flip them.

### Should-Fix (non-blocking; recommended before T08 copies the fixture)

**SF1. R7 is the loosest oracle in the fixture, and T08 will inherit it.**
`Phase4CursorScenarios.java:341-369` (`lostTerminalPublicationEndsObservationWithinBoundAndGetTaskShowsTerminal`).

- The only bound is `completion().get(45, SECONDS)` (line 356). The Phase 3 sibling (`Phase3MutationScenarios.java:962-966`) asserts closure under 15 s against the same shortened test profile (200/1000/600 ms). A regression that stretched the close from about 2 s to 40 s would pass here.
- It accepts either a COMPLETED terminal view or a FAILED close with an `InternalError`. For the FAILED branch it checks only the type, not the "GetTask" resynchronize text that Phase 3 asserts (`:966`). It does not check that the lost terminal is never invented, which Phase 3 asserts at `:967`.
- Which bug would fail it? Only a hang of 45 s or more, or a close that is neither COMPLETED nor FAILED with `InternalError`. A wrong implementation that closes with `InternalError` late, or invents a terminal event, passes.
- Suggested fix: record `lostAt` before `commitWithoutPublication`, assert the close is under about 15 s, and in the FAILED branch assert the message names `GetTask` and that no delivered event is terminal (as P3 does).

**SF2. `Phase4CursorScenarios` copy-pastes about 100 lines of `Phase4LongPollScenarios`, and the "L1 re-use" is a copy.**

- Duplicated: `waitersOf` (`Phase4CursorScenarios.java:58-73`), the `@AfterEach phase4NoLeakedWaiters` (`:75-78`), `awaitWaiters` (`:80-86`), `PollResult`, `poll`, `finish`, `query` and `elapsedSince` (`:171-202`), `MAX_WAIT_MILLIS`, and the whole L1 test (`:449-485`, even reusing the message id `p4-l1-equal`). The originals are in `Phase4LongPollScenarios.java:49-120` and `:132-160`.
- The handoff calls L1 "re-use from T06" (handoff D table). It is a second copy. It runs a second time in `Phase4JSONRPCCursorTest`, and T08 would need two copies per transport.
- `AGENTS.md` says to use existing code instead of generating similar code, and the plan extends one T17 fixture across T06, T07 and T08.
- Suggested fix: move the shared helpers into `Phase3ScenarioSupport` or a small shared abstract base. Drop the L1 copy, or keep L1 only in `Phase4LongPollScenarios`. Do this before T08 so the mirror inherits one fixture.

**SF3. S1 is only partly met: the "waiter is really pending" check does not prove the waiter is registered, and the handoff overclaims.**
`Phase4CrossNodeMultiInstanceTest.java:188-195`.

- The check is `longPollFuture.get(2, SECONDS)` timing out. That shows the poll had not answered, not that node B had registered the waiter. If B's request reached B only after A's commit, B would answer at once with a newer generation and the test would pass without any wake.
- The handoff says "a still-pending check proves the waiter was actually waiting" (handoff, Review corrections S1). That is stronger than the code.
- It is practically strong. The logged answers came 515-539 ms before A's send completed, which a late-arriving request would not produce. The latency number is now meaningful (`:197-210`), and it is measured against A's send completing, not against `pollStart`.
- The assertion at `:209` is an upper bound only. A negative value always passes, and the wake source (tap versus the 5 s recheck) is not distinguished. The test name says "WithinRecheckBound", which is honest.
- Suggested fix, either of: (a) correct the handoff wording to "the poll was still unanswered 2 s after it started"; or (b) gate A's send on a registered waiter. `Phase3Instrumentation` and the node admin endpoint are candidates, if a waiter count is cheap to expose. (a) is enough for T09 if the gate evidence quotes the logged latency and does not claim registration.

### Nits

- N-a. `JSONRPCHandlerTest.java:322-348` (`selected11CursorReachesCustomHandlerAndNegativeIsRejected`): the `verify(customHandler).onObserveTask(...)` is placed before the negative call, so it cannot catch a second, wrongly forwarded call for the negative cursor. Add `Mockito.verifyNoMoreInteractions` or `times(1)` after the negative call.
- N-b. `JSONRPCHandlerTest.java:399` uses the fully qualified `org.a2aproject.sdk.server.auth.TaskOperation` instead of an import. It is consistent with neither the file's style nor the "no unused/sorted imports" rule's spirit. Not wrong.
- N-c. `A2AServerRoutesTest.testObserveTask_MethodNameAndCursorSetInContext` (`:394-426`): the name says "CursorSetInContext", but the cursor lands in the parsed request, not in the context. The test checks the parsed cursor and the method-name state. Rename to `..._MethodNameInContextAndCursorInRequest`. It is a mock-handler test and does not check HTTP or SSE.
- N-d. `Phase4JSONRPCCursorTest.java:135`: `assertEquals(0, longPollWaiterCount())` is vacuous in a test with no long-poll. `:160` should be `assertNull(done.failure(), ...)`.
- N-e. `JSONRPCCursorTransportTest.java:43`: `Executors.newCachedThreadPool()` is never shut down (`server.stop(0)` does not stop a user executor). Small thread leak per test.
- N-f. R8 (see S4 below) compares update kinds only. The opening Task of each version (`Frame.state`, `Frame.taskArtifactIds`) is not compared, and the plan card says "1.0 and 0.3 clients observe the same task reduced". The 1.0 and 0.3 observers are in-process handler subscribers, not wire clients. This is the same pattern as Phase 3 and the handoff says "kinds". Acceptable, but record it as a known limit.
- N-g. R5 "terminal during replay" (plan row R5) is not constructible, because terminal batches are not retained (T01). The test is honestly named `terminalEventAfterCursorAttach...`, but the handoff "Known limits" does not say the plan row's "during replay" half is untested.
- N-h. Handoff wording: R3's "unknown/expired-within-retention variants are covered at node level by R9b" is loose. R9b covers "not in this node's log" (an empty log after a restart). Eviction is a T01 server-common case.
- N-i. Root `test.log` is untracked and is being written right now (its mtime moves while I read it). The plan (T09 todo) says never to overwrite root `test.log`. It looks like the developer's live run output, so I did not attribute it to the implementer and I did not use its content. It must not be committed.
- N-j. The first review file now ends with a "Correction status" section (`reviews/P4-T07-review.md:147-157`) that the original reviewer did not write. I did not edit it. It may have been added by the implementer. If the review ledger needs to stay reviewer-authored, move it into the handoff.
- N-k. The docs paragraph is scoped to "the JSON-RPC transport binding" (`docs/content/dev/configuration.md:192`) and no longer says anything about REST and gRPC. The earlier sentence "No transport passes a cursor yet" was removed. It would be clearer to add that REST and gRPC follow in T08.

## Status of each first-review finding

| Id | Status | Evidence |
| --- | --- | --- |
| B1 | **Fixed** | `Phase4CrossNodeMultiInstanceTest.java:208` asserts `resultOnB.generation() > polled`, not equality with A's last generation. The Javadoc (`:161-166`) says one message commits several generations. `:211-212` checks B's later read is `>=` A's. I see no remaining exact-match, ordering or sleep assumption. Residual flake risks: the `AssertionError` at `:191` fires if B answers within 2 s, which is only possible if a commit lands after the `polled` read (the executor commits nothing after `send` returns, and the first-review run saw none); and a poll that outlives `a2a.long-poll.max-wait.millis=30000` (default) would fail honestly. The handoff reports four consecutive passes. I could not verify them. |
| S1 | **Partly fixed** | Latency is now measured against A's send completing (`:197-210`). A pending check exists (`:188-195`), but it does not prove waiter registration, and the handoff overclaims (SF3). |
| S2 | **Fixed** | `Phase4JSONRPCCursorTest.java:127-166` has four raw-wire tests: `-32004` for selected 1.0 with cursors 0, head and 1000; `-32602` for selected 1.1 with cursor -1; `-32001` for a cursor on an unknown task; `-32004` for a cursor on a terminal task (1.1). The 1.0 negative cursor on the wire is covered by the unit test and the pre-parse (any non-null cursor). |
| S3 | **Fixed** (as the first review proposed) | `JSONRPCHandlerTest.java:389-419` is renamed to `observeTaskReturnsCoreErrorsAsTheFirstStreamFrame`. The unauthorized stub throws `TaskNotFoundError` (the real `DefaultRequestHandler.enforceRead`, `:955-965`), and the never-called check is there. It is still a stub: the real unauthorized path is not tested in T07 (the reference test app has no authorization provider). The real unknown and terminal paths are covered by the raw tests and R5. |
| S4 | **Mostly fixed**; R7 and R8 residuals | R2 (`:206-248`): no `Task` in replay or live, every generation `> cursor`, non-decreasing, max equals the head, then max equals the post-mutation generation. This fails on an off-by-one replay, an opening Task, a stale head, or a missing live event. It does not fail on a replay that skips an intermediate generation. R3 (`:252-285`): opening `Task`, `snapshot.generation() == current.generation()`, only the snapshot before the mutation, then live events above and not Tasks. Good. R5 (`:289-337`): typed `UnsupportedOperationError` with "terminal" in the text (the message in `DefaultRequestHandler.rejectTerminalSubscription` contains it), and the live terminal is the last generation and closes with a terminal final view. R7: loose (SF1). R8: kinds only (N-f), but see the next paragraph. |
| S5 | **Fixed** | `Phase2BoundaryTest.java:116-147`: selected 1.1 is authorized and forwarded with the delivery version preserved (`:117-130`); explicit 1.0 is rejected before route authorization and before `onSendInputStream` with `UnsupportedOperationError` (`:132-147`). The route rule is `A2AServerRoutes.rejectUnsupportedDeliveryVersion` (`V1_0` only). |
| S6 | **Fixed** | `docs/content/dev/configuration.md:192-198`: names `SubscribeToTask` and `Client.observeTask`, says 1.0 rejects any cursor whatever its value, and says the 0.3 contract has no cursor field. The terminal bullet says `UnsupportedOperationError`. |
| N1 | **Fixed** | `JSONRPCHandler.java:505-512`: the version check precedes the negative check. `JSONRPCHandlerTest.java:351-367` asserts a 1.0 negative cursor gives `UnsupportedOperationError`. |
| N2 | **Fixed** | `JSONRPCHandler.java:506` uses `!= ServerVersionPolicy.V1_1`. `selected03PolicyCursorIsRejectedBeforeCustomHandler` (`:370`) covers it. |
| N3 | **Fixed** | `A2AServerRoutesTest.java:68` places `ObserveTaskRequest` after `ListTasksResult` and before `SendMessageRequest` (sorted). Imports I checked in all touched and new files (`JSONRPCHandlerTest`, `JSONRPCHandler`, `JSONRPCTransport`, `JSONRPCCursorTransportTest`, `Phase4CursorScenarios`, `Phase4JSONRPCCursorTest`, `Phase4CrossNodeMultiInstanceTest`, `A2AServerRoutesTest`, `Phase2BoundaryTest`) are sorted, with none unused. `JSONRPCTransport` still uses `TaskIdParams` (`:593`). |

## Review focus summary

1. **Version isolation (`JSONRPCHandler.onObserveTask`, `:501-524`).**
   - 1.1 forwards the cursor. `new ObserveTaskParams(params.id(), params.lastSeenGeneration(), effective.tenant())` passes it unaltered.
   - A negative cursor on 1.1 gives `InvalidParamsError("lastSeenGeneration must be non-negative")` (-32602).
   - Any non-null cursor on a non-1.1 policy (explicit 1.0, negative included, and a 0.3 policy) gives `UnsupportedOperationError` (-32004), before preflight, authorization and the core. 0.3 is unchanged (no change under `compat-0.3`).
   - The cursor is not altered or defaulted anywhere on the path:
     - `JSONRPCUtils.validateVersion10Input` (`:303-309`) rejects any non-null `lastSeenGeneration` for 1.0 before parsing. The 1.1 parse goes through `ObserveTaskParamsMapper.fromProto`, which maps cursor presence (`hasLastSeenGeneration() ? value : null`).
     - `ClientInputPolicy.validateObserve` (`:33-42`) returns at once for a null cursor and rejects a non-1.1 cursor locally. `Client.observeTask` passes the params unchanged. `ObserveTaskParamsMapper.toProto` sets the field only when non-null.
   - The one oddity is that an unselected request resolves to 0.3 (`ServerVersionPolicy.resolveVersion`), and the shared endpoint rejects 0.3. That is not new.

2. **Terminal, unknown and unauthorized.** Confirmed against `DefaultRequestHandler.subscribe` (`:1837-1914`): unknown task gives `TaskNotFoundError` (`:1843-1845`); terminal gives `UnsupportedOperationError` with "task is in terminal state" (`:1850`, `:1916-1923`); unauthorized goes through `enforceRead` and gives `TaskNotFoundError` (`:955-965`, existence hidden). The docs say terminal is `UnsupportedOperationError`. The handoff says the same. They agree.

3. **Wiring.** `A2AServerRoutes.processStreamingRequest` (`:605-638`) already authorizes and dispatches `ObserveTaskRequest` to `onObserveTask`. `git status` shows no change under `reference/jsonrpc/src/main` or `reference/common`, and the handoff section B says so. Nothing is hidden or claimed. The client change is one line (`JSONRPCTransport.java:361`) plus a Javadoc line, and the `TaskIdParams` wrapper was removed, so the full `ObserveTaskParams` reaches the mapper.

4. **Public traces.**
   - R2, R3, R5 and R7 are in `Phase4CursorScenarios`, R8 compares kinds across versions, and L1 is a copy (SF2).
   - R8 (`:373-434`) compares status and artifact kinds of 1.1, 1.0 and 0.3 after filtering 1.1 message updates, and asserts the 1.0 client rejects a cursor locally. The reason for not comparing generations is sound. `VersionedOutputProjector.projectEvent` (`:38-63`) writes generation 0 into 1.0 status and artifact events and drops message updates, and the 0.3 types have no generation field (`frame03` hard-codes 0). Kind equality of 1.1, 1.0 and 0.3 requires the order and count of updates to match, so a filtering bug that dropped or duplicated an update fails it. A reduced-state comparison is not done (N-f).
   - R3 covers only a cursor above the head (`:259` `current.generation() + 1000`), as the handoff states.
   - R2 would fail on an opening `Task`, an off-by-one cursor, a stale head, or a lost live event. R3 fails on a missing snapshot, a stale snapshot generation, or an extra pre-mutation event. R5 fails on an untyped error or a missing terminal.

5. **Multi-instance check.** `Phase3Cluster` starts PostgreSQL 16, a SASL/ACL Kafka broker and two Quarkus apps on a shared network (`Phase3Cluster.java:63-130`), so L6/R9(a) is a real cross-node wake. `@Testcontainers`, `@RequiresDocker` and `@Order` match `Phase3AuthorityMultiInstanceTest`. A skipped class is not a pass. R9(b) restarts node B (`cluster.app2.restart(...)`, `:233`) so its in-memory committed log is empty, asserts A replays strictly after the cursor with no `Task` (`:244-249`), and asserts B opens with a `Task` at the stored head (`:262-264`). That is a real snapshot fallback on a node without the retained batch. The handoff states honestly that the "retained on A only" case is produced by restarting B and that the positive replicated-log case (B replays an A-committed batch without a restart) is untested (handoff "Known limits"). I confirm both statements match the test. The `PHASE4-EVIDENCE` line is the only `System.out` in the changed files.

6. **Working tree invariants.** Modified: the six files listed in the task. New: five test files and the handoff. Nothing under `docs/` outside `docs/content/dev/` changed, and `dev.yml` needed no change (no page added). `task-list.md`, `implementation-plan.md`, `AGENTS.md` and all production code outside `JSONRPCHandler` and `JSONRPCTransport` are untouched. No commits since `a652e75f3`. No `System.out`, `printStackTrace`, TODO or FIXME in the new tests other than the deliberate evidence line. The only stray file is the root `test.log` (N-i). Nothing in the diff looks unrelated to the corrections. The files that changed after the last verified run (for example `Phase4CursorScenarios`) are consistent with the S4, N5 and R7 corrections in the handoff.

## Verification of handoff claims

| # | Claim in `handoffs/P4-T07.md` | Result |
| --- | --- | --- |
| 1 | A: check order version then negative; `UnsupportedOperationError` for non-1.1, `InvalidParamsError("lastSeenGeneration must be non-negative")` for negative 1.1 | **Confirmed** (`JSONRPCHandler.java:505-512`) |
| 2 | Core: terminal gives `UnsupportedOperationError`, unknown `TaskNotFoundError`, unauthorized `TaskNotFoundError`, above-head gives a snapshot at the stored generation | **Confirmed** in `DefaultRequestHandler` and by the raw and public tests. "Unauthorized ... asserted by tests" is **only** a handler stub test; the real unauthorized path is not tested in T07 |
| 3 | B: no production change in `reference/jsonrpc` or `reference/common`; routes and `SseResponseWriter` unchanged | **Confirmed** (`git status`) |
| 4 | C: `observe` passes `ObserveTaskParams` to `ToProto.subscribeToTaskRequest`; `JSONRPCCursorTransportTest` has 3 tests with the named methods | **Confirmed** (code and names; count not run) |
| 5 | D: `Phase4JSONRPCCursorTest` has 11 tests (7 inherited, 4 raw); scenario names | **Confirmed** by count of `@Test` methods (R2, R3, R5 x2, R7, R8, L1 = 7; raw = 4). Not run |
| 6 | D: "L1 long-poll semantics reused" | **Contradicted in wording**: it is a copy (SF2) |
| 7 | D: R2 "every replayed generation > cursor, ordered; then live updates above replay" | **Confirmed**, with a note: the "live above replay" check is the final max generation and the non-decreasing order, not a per-event comparison |
| 8 | D: R7 "within bound" | **Weaker than stated**: the bound is 45 s (SF1) |
| 9 | D: R8 compares kinds; 1.0/0.3 frames carry no generation | **Confirmed**, and the reason is sound (see focus point 4) |
| 10 | E: L6 assertions (`> polled`, within 10.25 s of A's send completing, later B read `>=` A's) | **Confirmed** (`:208-212`) |
| 11 | E: "asserts the poll is still pending after 2 s" and "proves the waiter was actually waiting" | First part **confirmed**; second part **overclaimed** (SF3) |
| 12 | E: evidence `-515 ms`, `-539 ms`, `-538 ms`; answered 3 or 4, A reported 4 | **Unverifiable** (logs are in `/tmp`, not in the repository) |
| 13 | E: R9(b) generation-checked replay on A, fallback on B at stored head | **Confirmed** (`:235-266`). "Retained on A only" is produced by restarting B; stated honestly in "Known limits" |
| 14 | F: docs only under `docs/content/dev/`, names `SubscribeToTask` / `Client.observeTask`, 1.0 rejects any cursor, 0.3 has no field | **Confirmed** |
| 15 | Review corrections table (B1, S1-S6, N1-N3, N5) | **Confirmed** against code, except the S1 wording (SF3) |
| 16 | "`JSONRPCHandlerTest` was 87, not 86" | **Plausible**: 87 `@Test` methods now (84 at HEAD, +3 added), one `@Disabled` (`:1833`). Not run |
| 17 | `A2AServerRoutesTest` 42 and `Phase2BoundaryTest` 6 | `Phase2BoundaryTest` has 6 `@Test` methods (**confirmed**). `A2AServerRoutesTest` has 30 `@Test` plus 3 parameterized methods; 42 run is **plausible** but unverified |
| 18 | Final selector results (87/0/0/1; 28/0/0; 48+48/0/0; 14/0/0/0) and four consecutive passes of the cross-node class | **Unverifiable by me**: I did not run Maven or Docker, and the logs are not in the repository. See below |
| 19 | No commit; plan and `task-list.md` unedited | **Confirmed** |
| 20 | "Deferred to T08: REST `lastSeenGeneration` query parameter; negative gives 400; gRPC `INVALID_ARGUMENT`" | **Unverified suggestions**, labelled as such by the handoff. T08 must check them against `ServerVersionPolicy.httpStatus/grpcStatus` (for example 1.1 maps `UNSUPPORTED_OPERATION` to `FAILED_PRECONDITION`) |

Claims I could not confirm: items 12 and 18, and the exact `A2AServerRoutesTest` count of 42.

## What I did not verify (no tests run)

I judged by reading. The developer should run these exact selectors. A pass means 0 failures, 0 errors, and the skip count stated.

1. `mvn -B -ntp -pl transport/jsonrpc -am test -Dtest='JSONRPCHandlerTest' -Dsurefire.failIfNoSpecifiedTests=false`
   - Pass: 0 failures and 0 errors. Expect 87 run, 1 skipped (the existing `@Disabled observeTask_whenExecutorReturnsEvents_shouldWriteEventsToResponse`). It must include `selected11CursorReachesCustomHandlerAndNegativeIsRejected`, `selected10CursorIsRejectedBeforeCustomHandler`, `selected03PolicyCursorIsRejectedBeforeCustomHandler` and `observeTaskReturnsCoreErrorsAsTheFirstStreamFrame`.
2. `mvn -B -ntp -pl client/transport/jsonrpc,client/base -am test -Dtest='Phase3JSONRPCPublicClientTest,JSONRPCLongPollTransportTest,JSONRPCCursorTransportTest' -Dsurefire.failIfNoSpecifiedTests=false`
   - Pass: 0 failures, 0 skipped. Expect 18 + 7 + 3 = 28. The 3 include the on-the-wire cursor test and the no-cursor-absent test.
3. `mvn -B -ntp -pl reference/common,reference/jsonrpc,tests/multiversion/jsonrpc -am test -Dtest='A2AServerRoutesTest,Phase2BoundaryTest,Phase3JSONRPCMutationTest,Phase3JSONRPCNoUserArtifactsTest,Phase4JSONRPCLongPollTest,Phase4JSONRPCCursorTest' -Dsurefire.failIfNoSpecifiedTests=false`
   - Pass: 0 failures, 0 skipped. Expect `reference/jsonrpc` 48 (42 + 6) and `tests/multiversion/jsonrpc` 48 (22 + 11 + 11 + 4). `Phase4JSONRPCCursorTest` must show 11/11, including the four raw-wire tests and R7 and R8. The first review found `Phase2BoundaryTest` was missing from the task's selector, so it must stay in this one.
4. `mvn -B -ntp -pl extras/queue-manager-replicated/tests-multi-instance/tests -am -Dtest='Phase3AuthorityMultiInstanceTest,Phase4CrossNodeMultiInstanceTest' -Dsurefire.failIfNoSpecifiedTests=false verify`
   - Needs Docker. Pass: 14 run (12 + 2), 0 failures, **0 skipped**. A skipped Docker class is not a pass. Ask for the `PHASE4-EVIDENCE` line from the report output, and for at least three consecutive passes of `Phase4CrossNodeMultiInstanceTest` (the first review's B1 failed once in three runs).

I also did not run the T01-T06 regression selectors. This diff does not touch server-common, spec, REST, gRPC or compat-0.3.

## Recommendations for P4-T08 (REST and gRPC mirror)

1. Before copying the fixture, resolve SF2 so T08 mirrors one `Phase4CursorScenarios` and does not inherit two copies of the long-poll helpers. Tighten R7 (SF1) in the same change, since REST and gRPC will inherit it.
2. Mirror the four raw-wire tests per transport, as the T07 handoff says. The public client can wrap or hide the wire error code. For REST, `GET /tasks/{id}:subscribe?lastSeenGeneration=` (check `reference/rest/.../A2AServerRoutes.java` and `RestHandler`, which already parse and reject the parameter). For gRPC, `SubscribeToTaskRequest.last_seen_generation` is a proto3 `optional int64`. Verify the status mapping in `ServerVersionPolicy.httpStatus` and `grpcStatus` before adopting the handoff's suggested rules.
3. Re-check the three places T06 and T07 each found a copy of the 1.0 cursor rule: the handler, the route or edge (the JSON-RPC pre-parse `validateVersion10Input` is one), and the client transport and `ClientInputPolicy`.
4. Add the OpenTelemetry test-scope dependencies to the REST and gRPC reference test modules so the decorator's `onObserveTask` override is exercised there (T06 recommendation, still open).
5. Add the 1.0 negative-cursor wire case, which T07 covers only through the unit test and the pre-parse, to each transport's raw tests.
6. Keep `Phase4CrossNodeMultiInstanceTest` unchanged for T09. If a waiter count is cheap, gate A's send on it (SF3). Consider the positive replicated-log case (B replays a batch committed on A without a restart) as a cheap extension while the cluster is up.
7. Do not commit or overwrite root `test.log` (N-i), and record executed and skipped counts for every Docker class in the T08 handoff.

---

## Update after the developer's run

Source: the developer pasted `grep "<<<" test.log` and I read the matching blocks of root `test.log` (`:705-736`, `:1367-1373`). I did not run anything. The log shows a broad build, not the four card selectors, and I have not seen its end, so more failures further down the reactor are possible.

| # | Failure | Caused by T07? | Status |
| --- | --- | --- | --- |
| 1 | `client/transport/jsonrpc` `Phase3ClientGenerationTest.observeWithCursorIsRejectedBeforeAnyRequest` (`:195`, module result 109 run, 1 failure) | **Yes** | **Blocking** (B-new above) |
| 2 | `server-common` `PushNotificationSenderTest.standardAbortPolicyRejectionsReleaseShellCapacityForLaterHealthyDispatch` (`PushNotificationSenderTest.java:211`, class result 51 run, 1 failure) | **No, by reading** | Pre-existing flake; not a T07 finding. Needs a rerun to confirm |

### Failure 2: why I judge it unrelated

- T07 changes nothing under `server-common` (`git status` and `git diff a652e75f3 -- server-common` are empty). The test file was last changed in commits before T06 (`2f93c4f1`, `16bc3cef`).
- The failing line is `assertTrue(sender.sendOrderedBatch(...).get(5 s))` right after `releaseExecutor.countDown()` (`:210-212`). The executor is `new ThreadPoolExecutor(1, 1, 0, ms, new SynchronousQueue<>())` (`:193-194`). A `SynchronousQueue` hands work over only to a worker that is already waiting in `poll`. Immediately after the latch is released, the single worker may still be finishing its blocked task, so the submission is rejected (`AbortPolicy`) and `sendOrderedBatch` returns `false`. That is a timing race in the test's setup, independent of cursor observation. This is my reading of the code, not a measured cause.
- To confirm without a Maven run on my side, the developer should rerun only this class a few times: `mvn -B -ntp -pl server-common test -Dtest='PushNotificationSenderTest' -Dsurefire.failIfNoSpecifiedTests=false`. If it passes on rerun, record it as a pre-existing flake in the handoff and the T09 checklist and fix it separately (for example wait until the worker is idle, or poll until the submission is accepted). If it fails every time on an untouched tree, it is a real pre-existing failure that T09 must also deal with. Either way it does not belong to the T07 correction.

### Lesson and process point (my own miss)

The first review found one stale test outside the selectors (S5). This run found a second (failure 1). My second pass checked that the corrected tree matched the corrected card, but I did not grep the whole tree for other tests that assert the behaviour T07 removed (a client `observe` cursor rejection). A search on `ObserveTaskParams(... , <number>L` and `"lastSeenGeneration"` in `src/test` finds the candidates: only `client/transport/jsonrpc/.../Phase3ClientGenerationTest` asserts the old JSON-RPC rejection. The REST and gRPC copies of that test are still valid until T08. The other hits (`client/base`, OpenTelemetry, `server-common`, `spec`, `Phase2BoundaryTest` in `reference/rest`) are tests of the shared model, policy and decorators that do not call the changed JSON-RPC transport; I did not read each of them, so the broad run is the real check.

For T08, add a step to the card: before the first commit, grep the test trees for assertions of the old rejection of the transport being changed, and add every hit to the selector.

### Revised "what I did not verify" list

The four selectors in the earlier section stay as written, with one addition to selector 2:

2. `mvn -B -ntp -pl client/transport/jsonrpc,client/base -am test -Dtest='Phase3JSONRPCPublicClientTest,JSONRPCLongPollTransportTest,JSONRPCCursorTransportTest,Phase3ClientGenerationTest' -Dsurefire.failIfNoSpecifiedTests=false`
   - Pass: 0 failures, 0 skipped. `Phase3ClientGenerationTest` in the `jsonrpc` module must pass after the stale test is fixed (the `rest` and `grpc` classes of the same name are in other modules and are not selected here).

After the fix, rerun selector 2, then the broad build, and rerun `PushNotificationSenderTest` to settle failure 2. When both are green I expect to change the verdict to APPROVE without rereading anything beyond the one-test correction diff (plan cost control 6).
