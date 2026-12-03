# P4-T07 review 3: correction-diff re-review

Scope: the second-round corrections only, on the uncommitted tree on top of `a652e75f3`. Method: reading code, `git diff`
and `git status`. I did not run Maven or Docker. Counts quoted below come from the surefire XML that I was shown after the
implementer's round-2 runs; I did not rerun anything for this review. Model: Sol, medium. Astra not used.
`P4-T07-review.md` and `P4-T07-review-2.md` are untouched.

## Verdict: APPROVE

No blocking findings. The one blocking item of review 2 (the stale JSON-RPC cursor-rejection test) is fixed. The Should-Fix
items are fixed or honestly narrowed. The remaining points are nits. Approval is conditional on the developer's
own full build and on the Docker selector (selector 4 below), which the implementer did not rerun and I could not run.

## Status of the review-2 items

| Item | Status | Evidence |
|---|---|---|
| Blocking: stale `Phase3ClientGenerationTest.observeWithCursorIsRejectedBeforeAnyRequest` | Fixed | `client/transport/jsonrpc/.../Phase3ClientGenerationTest.java:192-211` is now `observeWithCursorSendsTheCursorIncludingZero`. For cursors 4 and 0 it clears `requests`, arms a fresh `heldOpen` latch, calls `observe`, waits for the latch, then asserts exactly one request, method `SubscribeToTask`, `params.lastSeenGeneration` present and equal to the cursor (zero included), then cancels. The server handler adds the request to `requests` (`:249`) before it counts the latch down (`:253`), so the `requests.size() == 1` assertion has no race. The 1.0 test below it is unchanged. The REST and gRPC copies are not modified (`git status` lists no REST or gRPC test file), as T08 will flip them. |
| SF1: R7 too weak | Fixed, one residual (N-R7) | `Phase4CursorScenarios.java:277-313`. Bound `closedAfterMillis < 15_000` measured from the lost commit. FAILED branch asserts `InternalError` with "GetTask" in the described cause chain via `assertTypedFailure` (`Phase3ScenarioSupport.java:150-161` checks the type and the message). It also asserts that no collected event is terminal. COMPLETED branch asserts a terminal final view. `GetTask` is then asserted COMPLETED. This mirrors `Phase3MutationScenarios.java:946-976`. |
| SF2: duplicated helpers and L1 | Fixed | `Phase4ScenarioSupport.java` holds the moved code. The `git diff` of `Phase4LongPollScenarios.java` shows a pure move: the bodies match the removed ones, and the only change is `elapsedSince` going from `private` to `protected`. `Phase4CursorScenarios` has no L1 test and its javadoc says where L1 lives (`:39`). |
| SF3: waiter gate or wording | Partly fixed (wording only) | See the finding below. The implementer chose the wording option, which review 2 allowed. One sentence in the handoff still reads stronger than the corrected row. |
| Nits | Fixed | `JSONRPCHandlerTest` imports `TaskOperation` (sorted) and verifies `times(1)` on the custom handler. `A2AServerRoutesTest` is renamed to `testObserveTask_MethodNameInContextAndCursorInRequest`. `Phase4JSONRPCCursorTest` has `assertNull` imported in sorted position and the vacuous waiter assertion removed. `JSONRPCCursorTransportTest` stores `serverExecutor` and calls `shutdownNow()` in `tearDown`, with `ExecutorService` imported in order. Docs gain one sentence with correct blank-line separation. |
| `PushNotificationSenderTest` | Unexplained, not a T07 problem | `git status` shows no `server-common` change, so T07 cannot have caused it. The implementer ran it alone three times (51 run, 0 failed) and claims no fix. That is an honest report. |

Earlier first-review findings (B1, S1 to S6, N1 to N3): nothing in the correction diff regresses them. I did not re-derive
them; review 2 confirmed them.

## Findings

### Blocking
None.

### Should-Fix
None.

### Nits

1. **Handoff E, line 59: "So B is woken while A's send is still in progress."** This sentence is an interpretation. The
   SF3 row two sections later says the evidence does not prove a waiter was registered before A committed. The two
   statements are in mild tension. Suggested fix: reword line 59 to "B answered before A's send returned, with the answer
   above the polled generation", or delete the "So ..." sentence. No test change is needed. For the record, the 2 s
   pending check plus an answer above the polled generation is reasonable evidence of a real cross-node wake, because the
   poll sat at an unchanged generation for 2 s before A committed. What it cannot show is that a registered waiter, rather
   than a recheck, did the waking.
2. **N-R7: the R7 test accepts either branch** (`Phase4CursorScenarios.java:299-309`). `Phase3MutationScenarios` scenario
   8 asserts FAILED deterministically for a `subscribeToTask` stream. An observation might legitimately complete via
   recovery instead, and each branch is guarded against the wrong outcome (stale view, invented terminal), so a wrong
   implementation still fails. The handoff admits the branch is unrecorded. Optional follow-up for T08 or later: log the
   branch, or assert the one that the run actually takes, so that a regression from one branch to the other is visible.
3. **N-bound: the 15 s bound is loose.** The test profile shortens recovery to about 200/1000/600 ms. 15 s is the same value
   Phase 3 uses, so it is consistent, but it would not catch a regression from about 1 s to 14 s. Accepted as a matching
   convention.
4. **Handoff "Final selector results" line 99** says the runs were not offline. That is accurate, but the earlier text in
   the file still mentions `/tmp/p4t07c/` for the first round only. Harmless.

## Verification of handoff claims

| Claim | Result |
|---|---|
| `Phase4JSONRPCCursorTest` has 10 tests (6 inherited + 4 raw-wire) | Confirmed by the surefire XML shown (10 test cases, 6 scenario names plus 4 `raw...` names). |
| Selector 1: 87 run, 1 skipped, the `@Disabled` method is `testDefaultRequestHandlerWithCustomComponents` | Confirmed by the XML and by `JSONRPCHandlerTest.java:1835` (the only `@Disabled`). The handoff corrects the earlier wrong method name. |
| Selector 2: 35 run (18 + 7 + 3 + 7) | Confirmed from the fresh XML timestamps, not rerun by me. |
| Selector 3: 48 + 47 = 95, 0 failed, 0 skipped | Confirmed from the XML shown. `Phase4JSONRPCLongPollTest` still runs 11, so the move kept its inherited `@AfterEach` leak check working. |
| `PushNotificationSenderTest` 3 runs, 51 each, no fix claimed | Confirmed from the logs shown; no `server-common` file changed. |
| "No production file was changed in round 2" | Consistent. `JSONRPCHandler.java` mtime is 11:27 and `JSONRPCTransport.java` mtime is Dec 2, both before the round-2 edits. The production diff contains only the intended `onObserveTask` and `observe` changes. |
| "Unauthorized -> `TaskNotFoundError` is covered only by the stubbed handler test" | Confirmed, and this is an honest narrowing. |
| `Phase4CrossNodeMultiInstanceTest` not changed and not rerun in round 2 | Consistent: the file's mtime is 11:31, before round 2. The first-round result stays valid only for that file; it is not evidence about the refactored `Phase4ScenarioSupport`, which this class does not use. |
| Docs statement "REST and gRPC follow later" | Confirmed at `docs/content/dev/configuration.md:198`. The wording says "Java client", which is accurate. |
| No unused imports in the touched test files | The implementer ran a script. I found no unused import in `JSONRPCTransport.java` either (`TaskIdParams` is still used at `:593`). |
| No stray debug output | `grep` for `System.out` and `printStackTrace` in the Phase 4 test files returns nothing. `PHASE4-EVIDENCE` is in the multi-instance class that this round did not touch. |

Unverifiable by me: that R7 took its FAILED or COMPLETED branch, and that the broad build passes (`test.log` is the
developer's live log and I did not use it).

## Working-tree invariants

- No commits since `a652e75f3`. `task-list.md` and `implementation-plan.md` are not in `git status`.
- Under `docs/`, only `docs/content/dev/configuration.md` changed.
- `git status` shows no `reference/common` change and no `reference/jsonrpc` production change; the only
  `reference/jsonrpc` edits are the two test files.
- Untracked files are the expected new tests, the handoff and the three review files, plus the developer's `test.log`,
  which must not be committed.

## What I did not verify, and the selectors to run

I ran nothing. The developer should run these. A pass means 0 failures and 0 errors, and for Docker also 0 skipped.

1. `mvn -B -ntp -pl transport/jsonrpc -am test -Dtest='JSONRPCHandlerTest' -Dsurefire.failIfNoSpecifiedTests=false`
   Pass: 87 run, 1 skipped (the existing `@Disabled`).
2. `mvn -B -ntp -pl client/transport/jsonrpc,client/base -am test -Dtest='Phase3JSONRPCPublicClientTest,JSONRPCLongPollTransportTest,JSONRPCCursorTransportTest,Phase3ClientGenerationTest' -Dsurefire.failIfNoSpecifiedTests=false`
   Pass: 35 run. `Phase3ClientGenerationTest` must be in the selector, because it was the test that the earlier selectors missed.
3. `mvn -B -ntp -pl reference/common,reference/jsonrpc,tests/multiversion/jsonrpc -am test -Dtest='A2AServerRoutesTest,Phase2BoundaryTest,Phase3JSONRPCMutationTest,Phase3JSONRPCNoUserArtifactsTest,Phase4JSONRPCLongPollTest,Phase4JSONRPCCursorTest' -Dsurefire.failIfNoSpecifiedTests=false`
   Pass: 95 run (42 + 6 + 22 + 4 + 11 + 10).
4. `mvn -B -ntp -pl extras/queue-manager-replicated/tests-multi-instance/tests -am -Dtest='Phase3AuthorityMultiInstanceTest,Phase4CrossNodeMultiInstanceTest' -Dsurefire.failIfNoSpecifiedTests=false verify`
   Needs Docker. Pass: 14 run and 0 skipped. A skipped Docker class is not a pass.
5. The broad build that previously exposed the stale test (for example `mvn -B -ntp clean install` with output to a file, as
   in `AGENTS.md`). Pass: the only previously failing items were `observeWithCursorIsRejectedBeforeAnyRequest`, now fixed,
   and `PushNotificationSenderTest...:211`. If the latter fails again, treat it as a separate defect in `server-common`
   with its own task and a Sol diagnosis. It is not a T07 blocker, because T07 does not touch `server-common`.

## Recommendations for P4-T08

- Flip the REST and gRPC `Phase3ClientGenerationTest.observeWithCursorIsRejectedBeforeAnyRequest` copies in the same task
  that wires the REST and gRPC cursor, and add their `Phase3ClientGenerationTest` to the task's selector list from the
  start. Run every transport's client test class in the selector, not only the new Phase 4 classes.
- Subclass `Phase4CursorScenarios` for REST and gRPC (it now sits on `Phase4ScenarioSupport`) and mirror the four raw-wire
  cases per transport, as the handoff says.
- Decide whether R7 should assert one branch, using the recorded behaviour of each transport.
- If a stronger claim about the L6 wake is wanted, gate A's send on a registered waiter on B (for example by polling the
  long-poll waiter count over the reference app, if a hook exists) rather than rely on the 2 s pending check.
- Keep the "retained on A only is produced by restarting B; the positive replicated-log case is untested" limit visible in
  the T08 handoff.
