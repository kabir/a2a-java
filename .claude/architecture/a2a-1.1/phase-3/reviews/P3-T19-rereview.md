# P3-T19 targeted re-review: corrections in `191a300a5`

## Decision

**Changes required (one test-evidence gap, F1; one low partial item, F5).** F2, F3 and F4 are resolved. The correction diff has no new production defect and no flaky wait of consequence.

F1 is not an accepted limit. The rationale in `decisions-T19.md` D10 is factually wrong: a feasible black-box discriminator exists. I wrote one in a scratch worktree. It passes with `GrpcTransport.observe` and fails with `observe` disabled. See F1 below. Everything else in T19 is accepted as is. After F1 is closed with one public-client test, and F5 optionally, I would expect "Accepted within scope".

## Provenance

| Item | Value |
|---|---|
| Reviewer start / end | 2026-11-27T10:18:38Z / 2026-11-27T10:33Z+ (container clock; about 15 minutes plus writing, far inside the 2 hour window) |
| Requested model | none selected explicitly by the session |
| Observed model | not observable from inside the session. I make no identity claim. Astra was not used or selected |
| Workspace | `/home/agentuser/a2a-java`, branch `work/p3-t19`, HEAD `191a300a5`, candidate `6ae421d23`, base `827102e1f` |
| Committed tree | not modified. `git status --short` shows only the T19 untracked documents (decisions, progress, two briefs, the first review) plus this file. No push, no edit to shared status files |
| Scratch | worktrees `/tmp/p3-t19-rereview/{head,mut}` (created with `git worktree add --detach`, **removed**, `git worktree list` shows only the main tree); private Maven repo `/tmp/p3-t19-rereview/m2` (copy of `/tmp/p3-t19-m2`); logs `/tmp/p3-t19-rereview/*.log` |
| Maven | `mvn -B -ntp -Dmaven.repo.local=/tmp/p3-t19-rereview/m2`, always `-am`, `timeout 1200`, run in the `head` worktree at `191a300a5` so the workspace `target/` directories were not touched |

Read: `AGENTS.md`, `P3-T19-review.md`, `decisions-T19.md`, `progress-T19.md`, the whole `git diff 6ae421d23 191a300a5` (5 files, 160 insertions), `GrpcHandler` (`convertToStreamResponse`, `handleError`, `rejectLegacyTimeline`), `GrpcTransport.observe`, `Client.subscribeSelected`, `GenerationReliability`, `ClientTaskReducer`, `OrdinaryInputObservation.toClientEvent`, `JSONRPCHandler.rejectLegacyTimeline`, plan T17 "Existing-entry-point evidence" (`implementation-plan.md:1160-1167`) and T19 (`:1216-1247`).

## Re-run evidence (all at `191a300a5`)

| Id | Command (after the common Maven prefix) | Result |
|---|---|---|
| a | `-pl transport/grpc,client/transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test` | BUILD SUCCESS. `GrpcHandlerTest` 74 (was 71), `GrpcErrorMapperTest` 10, gRPC `Phase2PublicClientTest` 5, gRPC `Phase3ClientGenerationTest` 10 (was 9), plus the JSON-RPC namesakes 19 and 7. 0 failures, 0 errors, 0 skips. Log `a.log` |
| b | `-pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest -Dsurefire.failIfNoSpecifiedTests=false verify` | BUILD SUCCESS. `Phase3GrpcMutationTest` 22 run, 0 failures, 0 skips (55.7 s). Log `b.log` |
| c | `-pl client/base -am -Dtest=Phase3GrpcPublicClientTest,ExistingOrdinaryEntryPointReductionTest -Dsurefire.failIfNoSpecifiedTests=false test` | BUILD SUCCESS. `Phase3GrpcPublicClientTest` 21 (was 18; the new parameterised test adds 3), `ExistingOrdinaryEntryPointReductionTest` 31. 0 failures, 0 skips. Log `c.log` |
| d | `-pl client/transport/grpc -am -Dtest=GrpcTransportTest -Dsurefire.failIfNoSpecifiedTests=false test` | BUILD SUCCESS. `GrpcTransportTest` 20, 0 failures. Log `d.log` |
| e (extra) | `-pl transport/grpc,client/transport/grpc -am` with `-Dtest='org.a2aproject.sdk.transport.grpc.**.*Test,org.a2aproject.sdk.client.transport.grpc.*Test'` `test` | BUILD SUCCESS. Client gRPC module 86 tests, server gRPC module 78 tests, 0 failures, 0 skips. Whole-module regression for the `GrpcHandler` change. Log `full.log` |

## Mutation and probe evidence (scratch worktree at `191a300a5`, one change per run, reverted after each)

| Id | Change | Test run | Result |
|---|---|---|---|
| A | `ClientTaskReducer` status branch: `generation = (int) status.generation();` | `Phase3GrpcPublicClientTest#generationsAboveIntRangeAreReducedAndGuardedUnchanged` | **killed**: 2 of 3 routes fail (the two streaming routes; the unary route never uses a status update, so it is not affected by this narrowing) |
| B | `MessageSendConfigurationMapper` proto to domain: `(long) (int) proto.getIfGenerationMatch()` | `GrpcHandlerTest#generationsAboveIntRangeAreForwardedUnchanged` | **killed** |
| D | revert F3 fix: `completeStream()` instead of `completed.set(true)` in stream `onError` | `GrpcHandlerTest#streamErrorTerminatesTheCallExactlyOnce` | **killed** |
| E | `rejectLegacyTimeline` condition back to `== V1_0` | `GrpcHandlerTest#unspecifiedVersionStillRejectsTimelineOnQueries` | **killed** |
| F5a | `observe` uses `asyncStub` instead of `createAsyncStubWithMetadata(context, payloadAndHeaders)` (drops the metadata attach) | `GrpcTransportTest,Phase3ClientGenerationTest` | **survives** (30 of 30 pass) |
| F5b | `observe` skips `applyInterceptors` (`new PayloadAndHeaders(grpcRequest, Map.of())`) | same | **killed**: `contextConflictFails…` and `interceptorConflictFails…` fail |
| G1 | `observe` disabled (`throw new UnsupportedOperationException` first), gRPC client module | `GrpcTransportTest,Phase3ClientGenerationTest` | killed: 3 `GrpcTransportTest` and 8 `Phase3ClientGenerationTest` fail or error |
| G2 | `observe` disabled, public client | whole `Phase3GrpcPublicClientTest` | **survives**: 21 of 21 pass |
| G3 | `observe` disabled, public client | new scratch test `scratchSubscribeUnknownVariantThenUpdate` (below) | **killed** with observe enabled it passes, with observe disabled it fails: `uncertain: update must not advance the task ==> expected: <1> but was: <2>` |

The F2 transport-level test (`generationsAboveIntRangeAreReportedUnchanged`) is a peer round trip through `ToProto` and `StreamDecoder` generated mapper code. I did not find a clean one-line narrowing mutation for generated MapStruct code and did not mutate it.

## Per-finding verdicts

| # | Verdict | Evidence and reasoning |
|---|---|---|
| **F1** public gRPC client does not discriminate `observe` | **Not resolved. The accepted-limit rationale (D10) is unsound.** | See "F1 detail" below. A discriminator exists and the implementer missed it. G2 survives on the existing 21 tests, G3 is killed by one 15-line test. Severity stays Medium |
| **F2** long generations | **Resolved** (one residual note) | `GrpcHandlerTest.java:345`, `Phase3GrpcPublicClientTest.java:159`, `Phase3ClientGenerationTest.java:164`. Mutations A and B are killed. The public test uses `5_000_000_000L` for the task, `+1` for the status update, checks the reduced `Task.generation()` and the peer-captured `SendMessageRequest.getConfiguration().getIfGenerationMatch()`, on all three routes. The handler test pins that a guard above 2^31 reaches `onSendInput` unchanged. Residual: no e2e (real server and store) long stamp, which the plan phrase "long stamps" could be read to mean. The server cannot be driven past int range without a shared-fixture change (T17 fixtures are frozen), and server side long encoding is covered by the transport round trip. I accept that as within scope |
| **F3** exactly one termination | **Resolved** | `GrpcHandler.java:647` now `completed.set(true)` instead of `completeStream()`. Mutation D proves the new test discriminates. No other path double-terminates: `onComplete()` (`:651`) and the final-status branch of `onNext` (`:~625`) use `completeStream()` whose `compareAndSet` guards `onCompleted`; after the fix `onError` flips the same flag, so a later `onComplete` is a no-op; `onNext` after `onError` cannot happen because the subscription is cancelled first (`:~640`); `handleError` / `handleInternalError` / `handleSecurityException` each end in exactly one `responseObserver.onError` and the synchronous outer catch blocks never also reach `convertToStreamResponse`'s subscriber. The 22 e2e scenarios (run b) and the 78 server-module and 86 client-module tests (run e) pass, so nothing relied on the old second call. Residual (Info, I6): if a publisher signals `onError` after the final-status `completeStream()` already ran, `handleError` would still call `onError` after `onCompleted`. That is a Flow-spec violation by the publisher (the subscription was cancelled) and was already true before T19, so I do not require a change. Client side: `Phase3ClientGenerationTest` now counts terminals in two tests (`:91-92`, `:208-209`); see "Correction diff review" for its weakness |
| **F4** timeline reject `!= V1_1` | **Resolved. Leaving the difference to `JSONRPCHandler` is acceptable.** | `GrpcHandler.java:770-775`. Base rejected `timelineLength` on getTask/listTasks for every version (`git show 827102e1f:…GrpcHandler.java` lines 779 and 785, unconditional). Candidate `6ae421d23` loosened it to `== V1_0` (a regression for the unspecified/V0_3 policy). `191a300a5` restores base behaviour for every non-1.1 policy and allows only selected 1.1, which is the T19 intent. So versus base, the only behavioural change is the intended 1.1 one. Pinned by `unspecifiedVersionStillRejectsTimelineOnQueries` (`GrpcHandlerTest.java:364`, a card advertising 0.3, 1.0 and 1.1, header absent, both getTask and listTasks, `verifyNoInteractions`), killed by mutation E. `JSONRPCHandler.java:965-971` keeps `== V1_0`, so an unspecified-version JSON-RPC call on a card that also advertises 0.3 is allowed through and then projected to the 0.3 shape (timeline dropped). gRPC is now stricter than JSON-RPC. Stricter means safe (no new field can leak) and it is the base behaviour. The decision file records the divergence and leaves JSON-RPC alone as out of scope. Recommend the developer aligns JSON-RPC separately, but I do not require it for T19 |
| **F5** `observe` in `GrpcTransportTest.operations` | **Partially resolved** (Low) | `GrpcTransportTest.java:354` adds `observe` to the three every-operation tests. Mutation F5b is killed (interceptor application and context header conflict are exercised for `observe`), and G1 shows the selected-version test catches a missing or disabled `observe`. But F5a survives: the metadata attach of **non-conflicting** context headers and interceptor-added headers for `observe` is not asserted anywhere (the version header reaches the server through the owned channel, so the version test is satisfied without it). This is what the first review asked for ("a context with a header and an interceptor that adds one, assert the server interceptor sees it"). It is a one-test gap in a line of eight characters that the other operations share, so Low. Suggested closure: one `GrpcTransportTest` case with a `ClientCallContext` header and an interceptor header, calling `observe`, asserting `receivedMetadata` contains both |
| **F6** finite demand not on the wire | Accepted-limit (unchanged) | Matches the recorded T17 limit; not re-opened |

## F1 detail

`decisions-T19.md` D10 argues that the callback fallback "reduces the same events, differing only in skipped-variant evidence (`markSkippedEvidenceUnavailable`), which no public `subscribeToTask` surface exposes." The second half is false.

* The fallback path is `Client.subscribeSelected` (`Client.java:1036-1037`) to `dispatchReduced` to `GenerationReliability.reduceEventWithoutEvidence` (`GenerationReliability.java:72-79`) to `ClientTaskReducer.apply(event)`, which passes `unknownSkipped=false` and an empty skipped list.
* The `observe` path reduces decoded frames via `applyFrame`, and an unknown stream variant becomes a frame with `event == null` that goes to `applyUnknown` and `markUncertain()` (`ClientTaskReducer.java:146-150`). From then on `applyEventLocked` stops applying updates: "preserve the last safely interpreted state" (`:214-216`).
* `OrdinaryInputObservation.toClientEvent` builds `TaskUpdateEvent` from `view.task()` (`:150-159`). So the **public callback event's `getTask()`** differs: with `observe` the later update is not folded in (uncertain), with the fallback the transport silently drops the unknown frame and the update is folded in.

Black-box test (scratch only, added to `Phase3GrpcPublicClientTest` in the removed worktree), using the existing helpers:

```java
@Test
void scratchSubscribeUnknownVariantThenUpdate() throws Exception {
    try (Peer peer = new Peer()) {
        peer.stream = out -> {
            out.onNext(frame(task(1)));
            out.onNext(futureStreamVariant());
            out.onNext(frame(statusUpdate(2)));
            out.onCompleted();
        };
        Client client = client(peer, "1.1", true);
        List<ClientEvent> events = new CopyOnWriteArrayList<>();
        runEntry(client, Route.SUBSCRIBE_NO_CURSOR, events);
        assertEquals(2, events.size(), String.valueOf(events));
        assertEquals(1L, lastTask(events).generation(), "uncertain: update must not advance the task");
        client.close();
    }
}
```

With `observe` enabled it passes (run `mut1` exit 0). With `observe` disabled it fails (`expected: <1> but was: <2>`, run `mut1` exit 1, G3). The same helper stream is already used by the existing `unknownStreamVariantRetainsUncertaintyAndCancellationDetachesOnlyTheObserver` test, but that test goes through `sendInputObserved`, not through ordinary `subscribeToTask`, which is precisely the plan's requirement ("a sendInputObserved-only test does not close the finding", `implementation-plan.md:1164`).

Required fix: add this test (or an equivalent that also asserts the ordinary `subscribeToTask` route retains uncertainty) to `Phase3GrpcPublicClientTest`, and replace D10 in `decisions-T19.md` with the corrected statement. Optionally add the same case to `ExistingOrdinaryEntryPointReductionTest`-style coverage for REST later (T18). Note for the developer: the JSON-RPC T17 public-client test class has the same pattern (`Phase3JSONRPCPublicClientTest.java:173` is `sendInputObserved` only) and may carry the same hole. I did not test it and it is outside T19.

## Correction diff review (`git diff 6ae421d23 191a300a5`)

Production: two lines, both reviewed above, no new defect. `completed.set(true)` correctly marks termination, and the comment states why.

Tests, new observations:

* **N1 (Info)** `Phase3ClientGenerationTest`: the `terminals` counter is an instance field, so the `collect` helper became non-static. It is asserted in only two tests (`:91-92` and `:208-209`), each after `Thread.sleep(100)`. The assertion is a short negative wait: a late second signal beyond 100 ms would be missed (false pass), but the test cannot fail spuriously, so it is not flaky. Acceptable. The client-side terminal count in the other 8 tests is not asserted.
* **N2 (Info)** `GrpcHandlerTest.streamErrorTerminatesTheCallExactlyOnce` waits for the error on a latch, then `Thread.sleep(200)` before asserting zero completions. Deterministic enough: the completion would be issued synchronously right after the error in the same callback, so the sleep is slack, not a race. Mutation D confirms it fails when the fix is reverted. Not vacuous.
* **N3 (Info)** Style: the new tests use fully qualified `java.util.concurrent.atomic.AtomicInteger` / `CountDownLatch` and `@org.jspecify.annotations.Nullable` rather than imports. `GrpcHandlerTest` already does this widely; `Phase3ClientGenerationTest` adds one more. AGENTS.md says imports should be sorted and star imports avoided; FQN use is not prohibited. Optional cleanup only.
* **N4 (Info)** `GrpcTransportTest.operations` changed its parameter type from `ClientTransport` to `GrpcTransport` (necessary because `observe` is on `VersionedClientTransport`/`GrpcTransport`). The removed `ClientTransport` import is correct, and the new `SpiCallOptions` and `ObserveTaskParams` imports are sorted. No other test was affected (run d, 20 of 20).
* **N5 (Info)** `Phase3GrpcPublicClientTest.generationsAboveIntRangeAreReducedAndGuardedUnchanged` re-uses `awaitQuiescent` (a bounded 100 ms poll) from the earlier tests, so the first review's I3 caveat applies unchanged. Three green runs of this module in my session (c, G2, G3) showed no flake.
* No `@Disabled`, no `assertTrue(true)`, no unbounded wait found in the correction diff.

## Evidence table

| Question | Result | Evidence |
|---|---|---|
| F1 closed or soundly accepted | **No** | Runs G2/G3 and the test above; D10 is incorrect on the "no public surface" claim |
| F2 long stamps really exercised | Yes (handler, transport round trip, public client incl. wire guard) | Mutations A and B killed; tests at the three lines above |
| F3 exactly one termination, no other double terminal, e2e unaffected | Yes | `GrpcHandler.java:647,651`, mutation D, runs b and e |
| F4 no regression for 1.1; non-1.1 equals base | Yes | `GrpcHandler.java:770-775`, base lines 779/785, mutation E; JSON-RPC difference acceptable (stricter) |
| F5 observe in operations tests exercises version/context/interceptor | Mostly. Version, conflict and interceptor yes; non-conflicting header attach no | Mutations F5b killed, F5a survives, G1 killed |
| New defects in the correction diff | None above Info | N1 to N5 |
| Required reruns a to d | All pass | table above |
| Workspace and scratch cleanup | Done | `git worktree list` shows only the main tree; no tracked file changed |

REVIEW-COMPLETE
