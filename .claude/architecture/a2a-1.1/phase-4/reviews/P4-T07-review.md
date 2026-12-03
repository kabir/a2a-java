# P4-T07 independent review: JSON-RPC cursor-subscribe slice and one real cross-node check

- Reviewer: fresh-context Bob session; model identity unverified (not telemetry). Astra not used. No subagent used.
- Candidate: uncommitted working tree on `support/a2a-1.1.0` over `a652e75f3`. I made no commit and changed no source file. The only file I wrote is this report.
- Inputs read: `AGENTS.md`, the plan (cost controls, sandbox workflow, trace rows, T07 card), the P4-T07 handoff and P4-T06 handoff in full, the first 80 lines of P4-T01 (tap, replay-log and cursor rules), and the diff and new files. I did **not** read P4-T02, P4-T05 or P3-T13 beyond file sizes; the cluster details I needed (agent executor, `Phase3Cluster` hooks) I took from the source.
- Run logs are in `/tmp/p4t07/` (`s1.log`, `s2.log`, `s3.log`, `s3b.log`, `s4.log`, `s4-rerun1.log`, `s4-rerun2.log`). They are not part of the repository.

## Verdict: REQUEST_CHANGES

The production change is small and correct. The Java selectors for the handler, client transport and reference/multiversion runs reproduce the handoff. The real cross-node check does not.

- `Phase4CrossNodeMultiInstanceTest.eventCommittedOnNodeAWakesLongPollOnNodeBWithinRecheckBound` **failed on my first run** (`expected: <4> but was: <3>`) and passed on two reruns. The plan requires that this check passes executed and that a failure is fixed before T08, so the card is not met.
- Even when it passes, the test does not show a wake, and its reported "evidence" is not a wake latency.
- There are no other production-code blockers. The remaining findings are test-strength and documentation corrections.

## Findings

### Blocking

**B1. The L6/R9(a) cross-node test is flaky: it asserts an exact generation that a long-poll does not promise.**
`Phase4CrossNodeMultiInstanceTest.java:159-160` asserts `resultOnB.generation() == updatedOnA.generation()`.

- A long-poll returns as soon as the stored generation is greater than `currentGeneration`. `MultiInstanceReplicationAgentExecutor` makes one user message commit more than one generation on node A (my failing run saw 3, then 4).
- Node B's waiter can therefore legitimately answer at the first newer generation.
- Observed: first run FAIL (`Node B long-poll must receive the generation committed on Node A ==> expected: <4> but was: <3>`, `Phase4CrossNodeMultiInstanceTest` 2 run, 1 failure, 29.9 s). Reruns 1 and 2: 2 run, 0 failures, 0 skips.
- Fix: assert `resultOnB.generation() > initialGen && <= updatedOnA.generation()`. Optionally, after the poll returns, assert B's stored read converges to `updatedOnA.generation()`.
- Add a regression: run the class repeatedly (for example 3 times) during the correction and record the result.

### Should-Fix

**S1. The L6/R9(a) test does not show a cross-node wake, and the number it prints is not a wake latency.**

- `PHASE4-EVIDENCE cross-node long-poll resolved in 574 ms` is measured from `pollStart` to after `longPollFuture.get(...)`. The `Thread.sleep(500)` and the whole A-side `send` are inside that window, so it says nothing about how fast B woke.
- The test never confirms that B's waiter was registered before A committed. The 500 ms sleep is a guess: if B's `getTask` ran after A's commit, it returns at once with the newer task and the test passes without any wake.
- The handoff's "within recheck bound (~10.25 s)" is the documented upper bound, not a measurement. The `< 15_000` ms assertion cannot tell a tap-driven wake, a recheck wake and an immediate answer apart.
- Fix: time the poll future itself (completion time minus the A commit time). Gate the A commit on a registered waiter, for example by polling B for a waiter or by using a barrier or latch (Phase3 cluster instrumentation may help). Print the real latency.
- This matters for T09, which re-runs this class as the gate evidence.

**S2. No real-server wire test for the two cursor-specific errors in `Phase4JSONRPCCursorTest`.**
T06 added raw-wire `-32004`/`-32602` tests, but T07 did not. The handler error semantics are covered only by mock-based unit tests and the route test uses a mock handler.

- Missing: selected 1.1 with a negative cursor answers `-32602` through the running reference app. Selected 1.0 with a cursor, including `0`, answers `-32004` through the running reference app.
- Also missing: a cursor `SubscribeToTask` for an unknown task answers `TaskNotFoundError` through the real stack.
- The 1.0 route rejection is only covered by the existing mock-based `Phase2BoundaryTest.explicit10SubscriptionCursorIncludingZeroIsRejectedBeforeRouteAuthorization` (green).
- Fix: add raw tests mirroring `Phase4JSONRPCLongPollTest`'s raw helpers. They are cheap and are the template T08 copies.

**S3. `JSONRPCHandlerTest.observeTaskErrorSemanticsOnTerminalUnknownOrUnauthorizedCaller` asserts invented behaviour.**

- It mocks `authorizeTaskAccess` to throw `InvalidParamsError("Access denied")` for "unauthorized". The real `DefaultRequestHandler.enforceRead` hides existence and throws `TaskNotFoundError` (`DefaultRequestHandler.java:955-987`).
- The unknown and terminal cases also mock the exact error they then assert, so the test proves only that the handler wraps an `A2AError` in the stream. That is useful, but it does not "confirm error behaviour".
- Fix: rename and re-scope it to "A2AError from the core is returned as the stream's first frame". Make the unauthorized stub `TaskNotFoundError`. The real behaviour is checked by the unknown-task public test from S2 and by R5.

**S4. Public scenarios assert less than the trace rows.** All run green, but several would also pass for an incorrect replay.

- R2 `retainedCursorReplaysStrictlyAfterCursorWithoutOpeningTaskThenLive`: it asserts only that update 0 is not a `Task`. It never checks that each replayed event's generation is `> cursor`, or that the live update has a higher generation than the replay. If m1 produced two events, "update 1" is a replayed event, not the live one, so the live assertion is unsound. `ObservationUpdate.event()` carries `generation()`.
- R3 `cursorAboveHeadFallsBackToReplacementSnapshotAtStoredGenerationThenLive`: the plan row says "at stored generation", but `current` is fetched and never used. Assert `snapshot.generation() == current.generation()`, then that the live update's generation is greater.
- R5 `alreadyTerminalTaskRejectsCursorObservation`: `causedBy(UnsupportedOperationError) || causedBy(A2AClientException)` is nearly vacuous. The real error is `UnsupportedOperationError` (`DefaultRequestHandler.rejectTerminalSubscription`). Assert that specifically.
- R5 `terminalEventAfterReplayDeliversTerminalThenCloses`: the terminal arrives live, after `ready()`, not during replay. Terminal batches are never retained (P4-T01), so true "terminal during replay" is not constructible. Rename or document it.
- R7 `lostTerminalPublicationClosesObservationWithinBound`: `assertNotNull(end)` is vacuous because `get()` already returned. Assert `end.kind()` and that the final view is terminal, or the documented bounded close.
- R8 `mixedVersionObserversOnSameTask...`: it checks only event counts. Nothing compares the reduced tasks across 1.1, 1.0 and 0.3, and no replay-per-version projection is compared, although the title and handoff say "consistent reduced tasks". `Phase3OldObserver.Frame` already carries generation, state and artifact ids, so the comparison is available. The 1.0 and 0.3 clients are also never closed.
- The explicit-1.0 cursor rejection in R8 is a client-local check (`assertThrows(A2AClientException)`), not a server `-32004` (see S2).

**S5. Pre-existing stale test, caused by T06 and found while running the extra regression class:** `reference/jsonrpc/.../Phase2BoundaryTest.selected11StreamingDeliveryVersionIsRejectedBeforeRouteAuthorization` fails at HEAD plus working tree. Not T07-caused: T07 does not touch `reference/jsonrpc/src/main`, and the failing check is the route-level delivery-version rejection that T06 intentionally limited to selected 1.0.

- Run: `-pl reference/jsonrpc ... -Dtest=...,Phase2BoundaryTest` gave 47 run, 1 failure (`s3.log`). The other four tests in the class pass.
- It was outside every T06 and T07 selector, so it was not noticed. It will fail the T09 `clean install`.
- Fix (developer decides who): flip it to the 1.1-passes behaviour, or limit it to selected 1.0.

**S6. Documentation inaccuracies (`docs/content/dev/configuration.md:192-198`).**

- "(`observeTask` / `tasks/observe` or `tasks/subscribe`)": the JSON-RPC method on the wire is `SubscribeToTask` (`A2AMethods.SUBSCRIBE_TO_TASK_METHOD`). `tasks/observe` and `observeTask` are not wire names. `Client.observeTask` is the Java entry point. Fix the wording.
- The terminal bullet is correct (`UnsupportedOperationError`), and it contradicts the handoff, which says `TaskAlreadyInTerminalStateError` (see "Handoff claims"). The doc is right, the handoff is wrong.
- Optional: add the rule that a cursor on a 1.1 caller above the head, evicted or unknown to the node falls back, and what the client entry point is. The 0.3 bullet ("must not pass a cursor") is vacuous because 0.3 has no such field.

### Nits

- N1. `JSONRPCHandler.onObserveTask` checks the negative cursor before the version check, so a selected 1.0 caller with a negative cursor gets `-32602` when called on the handler directly. Through the route, `JSONRPCUtils.validateVersion10Input` already answers `-32004` first, so it is unreachable on the wire. Checking the version first makes the handler self-consistent with the stated rule. `selected10Cursor...` covers only a non-negative cursor.
- N2. `context.getVersionPolicy() == ServerVersionPolicy.V1_0` lets a V0_3 policy pass a cursor if a context ever reaches this handler with it. The shared endpoint throws `VersionNotSupportedError` for 0.3 (`A2AServerRoutes.java:702-706`) and the 0.3 contract is served by the compat handler, which was not touched. `!= V1_1` would be more defensive. Not exploitable now.
- N3. `A2AServerRoutesTest.java:64`: the `ObserveTaskRequest` import is placed before `ListTaskPushNotificationConfigsResponse`, so the imports are not sorted (project rule).
- N4. `A2AServerRoutesTest.testObserveTask_MethodNameAndCursorSetInContext` is a mock-handler route test. It does not check HTTP 200 or SSE, unlike the handoff's name for it (see "Handoff claims").
- N5. In `Phase4CrossNodeMultiInstanceTest`: `Collector.onError` swallows failures (they show up as timeouts), `latch` is unused, `assertTrue(!(x instanceof Task))` should be `assertFalse`, and `Thread.sleep(500)` is a sleep where the plan says latches. The "retained on node A only" case is produced by restarting B, because T01's tap also feeds B's log from replicated commits. That is acceptable, but the positive replicated-log case (B replays a batch committed on A without a restart) is untested. The A-side replay assertion has the same S4 weakness (no generation checks).
- N6. The A2AServerRoutes javadoc "Supported Request Types" still omits `ObserveTaskRequest` (pre-existing).

## Verification of Handoff Claims

| # | Claim (handoff) | Result |
| --- | --- | --- |
| 1 | 1.1 cursor forwarded to `RequestHandler.onObserveTask` | VERIFIED (`JSONRPCHandler.java:504-518`; `selected11CursorReachesCustomHandlerAndNegativeIsRejected` passes) |
| 2 | Negative cursor is `InvalidParamsError` (-32602) | VERIFIED at handler level. Message is "lastSeenGeneration must be non-negative" (handoff quotes "must not be negative", wording only). No wire test (S2). |
| 3 | Explicit 1.0 + cursor rejected with `UnsupportedOperationError` (-32004) | VERIFIED: handler (unit), route pre-parse (`Phase2BoundaryTest` mock) and client local check. No real-server wire test (S2). |
| 4 | 0.3 unchanged | VERIFIED: no change under `compat-0.3`; `Phase3JSONRPCMutationTest` (22, 0.3 peer) and `Phase3JSONRPCNoUserArtifactsTest` pass unchanged. |
| 5 | Already-terminal, unknown and unauthorized keep existing errors | PARTIAL. Terminal → `UnsupportedOperationError` and unknown → `TaskNotFoundError` are existing core behaviour (`DefaultRequestHandler.subscribe`, `rejectTerminalSubscription`), and public R5 covers terminal. Unauthorized → `TaskNotFoundError` (existence hiding) in the core, but the handler unit test asserts a mocked `InvalidParamsError` (S3). |
| 6 | R5 uses `TaskAlreadyInTerminalStateError` | **FALSE.** The server and the doc use `UnsupportedOperationError`; the test accepts either. |
| 7 | Route wiring (`A2AServerRoutes`, `SseResponseWriter`) works; close handling "confirmed" | PARTIAL. No production change in `reference/*`. `A2AServerRoutes` already dispatches `ObserveTaskRequest` to `onObserveTask`. The only route evidence is a mock-handler test; the real route runs through `Phase4JSONRPCCursorTest` (7 pass). Nothing new specifically exercises `SseResponseWriter` close handling. |
| 8 | Client `JSONRPCTransport.observe` passes `ToProto.subscribeToTaskRequest(request)` | VERIFIED. `ObserveTaskParamsMapper` sets `last_seen_generation` only when non-null (tenant kept). `JSONRPCCursorTransportTest` (3: cursor on the wire, absent without cursor, 1.0 transport rejects) passes. The test asserts `params.lastSeenGeneration` reads as `4` on the wire. |
| 9 | Public fixture `Phase4CursorScenarios` / runner cover R2, R3, R5, R7, R8, L1; 7 tests | 7 tests run and pass, but the handoff's method names do not match the code, and R3 covers above-head only (not "unknown or expired"); several assertions are weaker than the rows claim (S4). Counts VERIFIED. |
| 10 | Multi-instance: `Phase3AuthorityMultiInstanceTest` 12/0/0/0 | VERIFIED: 12 run, 0 failures, 0 errors, 0 skipped, 212 s (`s4.log`), real Docker. |
| 11 | `Phase4CrossNodeMultiInstanceTest` 2 run, 0 failures; L6 wake within ~10.25 s | **NOT VERIFIED.** First run: 2 run, 1 failure (B1). Reruns 1 and 2: 2/0/0/0. The "~10.25 s" is the documented bound, not a measurement (S1). |
| 12 | R9(b): cursor retained on A only falls back to a snapshot on B | VERIFIED as constructed (B restarted; A replays without `Task`; B opens with `Task` at generation ≥ A's). Passed in all three runs. |
| 13 | Docs updated only in `docs/content/dev/` | VERIFIED (only `docs/content/dev/configuration.md`; no `dev.yml` change needed because no page was added). Content has inaccuracies (S6). |
| 14 | Selector 1: 86 run, 0 failures, 1 skipped | VERIFIED: 86/0/0/1 (the pre-existing `@Disabled`). |
| 15 | Selector 2: 28 run, 0 failures | VERIFIED: 3 + 7 + 18 = 28 in the client modules, 0 failures, 0 skipped (`s2.log`). |
| 16 | Selector 3: 86 run, 0 failures, 0 skipped | VERIFIED with a caveat on the handoff's own list. I ran the exact selector plus `Phase2BoundaryTest`: the reactor stopped at `reference/jsonrpc` on the stale test (S5), so I reran the exact handoff selector (`s3b.log`): `A2AServerRoutesTest` 42, `Phase3JSONRPCMutationTest` 22, `Phase4JSONRPCCursorTest` 7, `Phase4JSONRPCLongPollTest` 11, `Phase3JSONRPCNoUserArtifactsTest` 4: 86 run, 0 failures, 0 errors, 0 skipped. |
| 17 | Selector 4 total: 14 run, 0 failures | **NOT REPRODUCED as stated.** Run 1: 14 run, 1 failure (B1). The two classes are individually otherwise green, and `Phase4CrossNodeMultiInstanceTest` passed 2/2 on both reruns. |
| 18 | Tests added with RED evidence (named tests) | Not verifiable: the logs are not in the repository, and the named tests do not exist (`observeTask_withLastSeenGeneration_passesToHandler`, `observeTaskWithCursor_shouldReturn200AndEventStream`, `observe_withCursor_sendsLastSeenGenerationInRequest`). Actual names are `selected11CursorReachesCustomHandlerAndNegativeIsRejected`, `testObserveTask_MethodNameAndCursorSetInContext`, `observeSendsLastSeenGenerationOnWire`. The handoff test table should be corrected. |
| 19 | No commit; `task-list.md` and plan not edited | VERIFIED: HEAD `a652e75f3`; `git status` shows only the listed files; nothing under `.claude/` other than the new handoff (the review file is mine). |
| 20 | Docker tests executed, not skipped | VERIFIED: 0 skipped in both multi-instance classes (podman-backed Docker CLI, PostgreSQL, Kafka, two Quarkus apps). |

### Working tree invariants (item 7)

- Modified: `JSONRPCTransport.java`, `JSONRPCHandler.java`, `docs/content/dev/configuration.md`, `JSONRPCHandlerTest.java`, `A2AServerRoutesTest.java`. New: the P4-T07 handoff, `JSONRPCCursorTransportTest`, `Phase4CrossNodeMultiInstanceTest`, `Phase4JSONRPCCursorTest`, `Phase4CursorScenarios`. This matches the handoff "Files changed".
- Nothing unexpected is modified. `task-list.md` and `implementation-plan.md` are untouched. No commit. Nothing outside `docs/content/dev/` is edited under `docs/`. No version-isolation drift: no change in REST, gRPC, compat-0.3, server-common or spec modules.
- The handoff's section B lists `A2AServerRoutes.java` and `SseResponseWriter.java` under "Reference App", but neither file changed. This is a wording problem only.

## Review focus summary

1. **Version isolation.** 1.1 forwards `lastSeenGeneration`, a negative cursor gives -32602 and an explicit 1.0 cursor gives -32004 (at the route, the handler and the client). 0.3 is unchanged. Correct. Gaps: no wire test (S2), and the N1 and N2 ordering and strictness nits.
2. **Terminal, unknown, unauthorized.** The core behaviour is unchanged: terminal gives `UnsupportedOperationError`, unknown gives `TaskNotFoundError`, unauthorized gives `TaskNotFoundError`. The handler test is mocked and asserts a wrong unauthorized error (S3).
3. **Wiring.** No production change was needed in `reference/jsonrpc`. The client change is minimal (it now passes the full `ObserveTaskParams` through the proto mapper). OpenTelemetry decorator is in the multiversion test module since T06, so the new cursor scenarios run through it (T01's `onObserveTask` decorator override). Correct.
4. **Public fixture.** Structure is sound and reusable for T08. Assertions are weak in places (S4).
5. **Real infrastructure.** Phase 3 authority suite is green. The Phase 4 cross-node class is flaky and its wake evidence is not meaningful (B1, S1). The R9(b) fallback case is sound.
6. **Docs.** Correct on behaviour, but the method names are wrong (S6).
7. **Invariants.** Hold.

## Required before this card is accepted

1. Fix B1 and make S1's measurement real; re-run `Phase4CrossNodeMultiInstanceTest` several times (at least three consecutive passes) and report executed/skipped counts.
2. S2 (raw wire tests), S3 (honest unit test), S4 (assertion strength for R2, R3, R5, R7, R8), S6 (doc wording).
3. S5 is outside T07's code. The developer should decide whether to fix `Phase2BoundaryTest` in this correction batch or as a T08/T09 pre-gate item.

Per the plan's cost control 6, the re-review can be limited to the correction diff plus this findings list.

## Recommendations for P4-T08 (REST and gRPC mirror)

1. Fix the findings above first, so the shared `Phase4CursorScenarios` that REST and gRPC extend are strong (generation and ordering assertions, honest R8). Otherwise the mirror inherits weak oracles twice.
2. `Phase4CursorScenarios` extends `Phase3ScenarioSupport` and uses `Phase3OldObserver`; its abstract hooks (`longPollWaiterCount`, `childQueueCount`, `commitWithoutPublication`, `observeUnderFiniteDemand`) are transport-neutral. The 1.0/0.3 observer hook in `Phase4JSONRPCCursorTest` uses `onSubscribeToTask` and `Convert_v0_3_To10RequestHandler`. For REST and gRPC, wire the same hooks through each module's `RequestHandler`.
3. Copy the JSON-RPC raw-wire error tests per transport: REST `GET /tasks/{id}:subscribe?lastSeenGeneration=` (negative → 400/`InvalidParamsError`, selected 1.0 + cursor → `UnsupportedOperationError` mapping; note `reference/rest/.../A2AServerRoutes.java:548` and `RestHandler` already parse and reject the parameter) and gRPC (`SubscribeToTaskRequest.last_seen_generation` is a proto3 `optional`; negative → `INVALID_ARGUMENT`; 1.0 + cursor → the 1.1/1.0 status mapping in `ServerVersionPolicy.grpcStatus`, where 1.1 maps `UNSUPPORTED_OPERATION` to `FAILED_PRECONDITION`).
4. Re-check at every gate, as T06 found: handler, route/edge, and the client transport/input policy. The JSON-RPC pre-parse check (`JSONRPCUtils.validateVersion10Input`) is a third copy of the 1.0 cursor rejection.
5. The handoff's proposed rules for REST and gRPC (query param, `UNIMPLEMENTED` or `INVALID_ARGUMENT`) must be checked against `ServerVersionPolicy.httpStatus/grpcStatus` and the frozen 1.0 behaviour. Do not adopt them unverified.
6. Add the OpenTelemetry test-scope dependencies to the REST and gRPC reference test modules (T06 recommendation), so the decorator's `onObserveTask` override is exercised on those transports.
7. Fix the stale `Phase2BoundaryTest` (S5) and the matching REST `Phase2BoundaryTest` in the same pass if it asserts the old delivery-version rejection, before the T09 `clean install`.
8. Keep `Phase4CrossNodeMultiInstanceTest` unchanged for T09 once repaired, and record the measured wake latency. Consider adding the positive replicated-log case (B replays an A-committed batch without restart) as a cheap extension while the cluster is up.
9. Record executed/skipped counts for any Docker class in the T08 handoff.

---

## Correction status

The findings above (B1, S1-S6, N1-N3) were applied in the working tree. Details and selector counts are in `handoffs/P4-T07.md`, section "Review corrections".

- Selector 1: 87 run, 0 failures, 1 skipped (existing `@Disabled`).
- Selector 2: 28 run, 0 failures, 0 skipped.
- Selector 3 (plus `Phase2BoundaryTest`): 48 + 48 run, 0 failures, 0 skipped. `Phase4JSONRPCCursorTest` is 11/11.
- Selector 4: 14 run, 0 failures, 0 skipped. `Phase4CrossNodeMultiInstanceTest` then passed three more solo reruns (four consecutive passes).
- Remaining limit: the positive replicated-log case (B replays an A-committed batch without a restart) is not tested.

Reviewer disposition after corrections: the blocking finding is resolved. A re-review of the corrected tree is still needed before the verdict can change to APPROVE.
