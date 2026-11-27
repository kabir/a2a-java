# P3-T19 independent review: gRPC production end-to-end mutation slice

## Decision

**Changes required (test-evidence corrections; no production defect found in the new lines).**

The production change is small and correct for what it touches. The handler's removed guards are the right ones, explicit 1.0
still rejects advanced input, and `GrpcTransport.observe` reuses the existing observation lifecycle. All requested checks pass.
Three T19 acceptance items are not proven by any test, and one acceptance item (observe through the public `subscribeToTask`) is
not discriminated by its tests. I listed these as findings F1 to F3. None needs a change to shared T17 fixtures, so the fix
stays inside the gRPC slice. After they are closed I would expect "Accepted within scope".

## Provenance

| Item | Value |
|---|---|
| Reviewer start | 2026-11-27T09:28:24Z (container clock) |
| Review end | 2026-11-27T09:42Z. Elapsed about 14 minutes, well inside the 2 hour window |
| Requested model | none selected explicitly by the session |
| Observed model | not observable from inside the session. I make no identity claim. Astra was not used or selected |
| Workspace | `/home/agentuser/a2a-java`, branch `work/p3-t19`, candidate `6ae421d23`, base `827102e1f` |
| Committed tree | not modified. `git status` shows only the three untracked T19 documents (this review is the fourth). Scratch worktrees were created under `/tmp/p3-t19-review/` and removed (`git worktree list` shows only the main tree) |
| Maven repo | private copy `cp -a /tmp/p3-t19-m2 /tmp/p3-t19-review/m2`; all runs `-B -ntp -Dmaven.repo.local=/tmp/p3-t19-review/m2`, always `-am` |

## Scope read

`AGENTS.md`; `acceptance.md` (Run limits); `implementation-plan.md` T17 shared contract (1112-1180) and T19 (1216-1247);
`git diff 827102e1 6ae421d23` in full (10 files: `GrpcHandler`, `GrpcTransport`, `GrpcHandlerTest`, client gRPC
`Phase3ClientGenerationTest`, `client/base` `Phase3GrpcPublicClientTest`, multiversion gRPC `Phase3GrpcMutationTest`,
`Phase3GrpcNoUserArtifactsTest`/`Profile`, `Phase3GrpcTestProfile`, `Public03ClientSupport`). Also read the surrounding
`GrpcHandler` code (context creation, `convertToStreamResponse`, `handleError`), `ServerVersionPolicy`,
`VersionedOutputProjector`, `QuarkusGrpcHandler.getInterfaceRegistration`, `Client.subscribeSelected`, `GrpcErrorMapper`,
`Phase3MutationScenarios` (unchanged), and the untracked `decisions-T19.md` and `progress-T19.md`. I did not re-read the T17
review set beyond a grep for the unspecified-version and finite-demand wording. I did not read the REST/JSON-RPC handlers except
`JSONRPCHandler.rejectLegacyTimeline`, for parity.

## Re-run evidence

| Id | Command (prefix `mvn -B -ntp -Dmaven.repo.local=/tmp/p3-t19-review/m2`) | Result |
|---|---|---|
| a | `-pl transport/grpc,client/transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test` | BUILD SUCCESS. `GrpcHandlerTest` 71, `GrpcErrorMapperTest` 10, gRPC `Phase2PublicClientTest` 5, gRPC `Phase3ClientGenerationTest` 9, plus the JSON-RPC namesakes that `-am` pulls in (19 and 7). 0 failures, 0 errors, 0 skips |
| b | `-pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest -Dsurefire.failIfNoSpecifiedTests=false verify` | BUILD SUCCESS. `Phase3GrpcMutationTest` 22 run, 0 failures, 0 skips (54 s) |
| c | `-pl client/base -am -Dtest=Phase3GrpcPublicClientTest -Dsurefire.failIfNoSpecifiedTests=false test` | BUILD SUCCESS. 18 run, 0 failures, 0 skips |
| d (extra) | `-pl tests/multiversion/grpc -am "-Dtest=org.a2aproject.sdk.tests.multiversion.grpc.*Test" -Dsurefire.failIfNoSpecifiedTests=false verify` | BUILD SUCCESS. Whole module: all classes green. Skips are `MultiVersionGrpcTest` 9, `MultiVersionGrpcWithAuthTest` 2, `MultiVersion_v0_3_GrpcWithAuthTest` 2, `MultiVersion_v0_3_GrpcTest` 9. `Phase3GrpcNoUserArtifactsTest` 4 run, 0 skips |
| e (extra) | same as d, `MultiVersion*Test` only, in a worktree at base `827102e1f` | Same four skip counts at base (9/2/2/9, identical class sizes 71/4/4/38). The skips are not introduced by T19 |

Log files: `/tmp/p3-t19-review/{a,b,c,full,base-mv}.log`.

## Answers to the review questions

**1. Plan T19 and the T17 shared contract.**
`Phase3GrpcMutationTest` (`tests/multiversion/grpc/.../Phase3GrpcMutationTest.java:57-250`) inherits all 22
`Phase3MutationScenarios` tests unchanged and runs them through the real public `Client`, the real Quarkus gRPC service, the
real core and store, with an SDK-owned managed channel (`:87-91`). Every bullet of the shared contract (race, atomic
message+artifacts, direct Message, 1.0/0.3 writers, terminal/inline config, lost final publication plus explicit GetTask,
zero/equal generation taint) therefore has a real-path test. `tests/server-common` is untouched (`git diff --stat` shows no file
there), so the T17 fixture is frozen and T18 has no overlap. Items with no or incomplete evidence are F1 to F4 and Info I1.

**2. `GrpcHandler` guards (`transport/grpc/.../GrpcHandler.java`).**
* Removed on selected 1.1 (`:231`, `:466`): timelineLength reject on unary, and the artifact/ifGenerationMatch/timeline reject on
  streaming. Kept: the delivery-version gate through `rejectDeliveryVersion(configuration)` (`:747-753`), before
  `InputModeValidator`, `authorizeTaskAccess` and the handler, unary and streaming. Pinned by
  `selected11DeliveryVersionIsRejectedBeforeCustomHandler` (`verifyNoInteractions`).
* Explicit 1.0: the `else` branches call `rejectVersion10AdvancedInput` (`:238-240`, `:475-477`, unchanged lines) for artifact
  input, `ifGenerationMatch`, `timelineLength` and the delivery version, unary and streaming. `getTask` and `listTasks` reject
  `timelineLength` for V1_0 (`:769-774`, `:776-784`). `currentGeneration` still rejected for every version (`:781`) and the
  negative check is preserved (`:778`). Cursor on subscribe is still rejected (`:507-512`, 1.0 `:516-519`).
* Mutation check (scratch worktree at the candidate, then removed): I replaced the three guards with `if (false)`. The three
  tests `explicit10AdvancedInputIsRejectedBeforeLegacyDispatch`, `timelineLengthOnQueriesIsForwardedFor11AndRejectedForExplicit10`
  and `selected11DeliveryVersionIsRejectedBeforeCustomHandler` all failed (3 of 3: expected UNIMPLEMENTED/FAILED_PRECONDITION
  but was INTERNAL/NOT_FOUND/accepted). The names match what they assert.
* Differential probe (same scratch test at base and candidate; versions `null`, `""`, `2.0`, `1.0`, `1.1`; unary and streaming
  sends with ifGenerationMatch / artifact-only / timelineLength; getTask/listTasks with timeline/currentGeneration): the only
  differences are the intended 1.1 ones (timeline queries now `ok`, streaming now reaches `onSendInputStream`). With a card that
  advertises only 1.1, unspecified/`""`/`2.0` all fail the version check before any guard
  (`Protocol version '0.3' is not supported`), identical at base and candidate. See F4 for the one drift (a card that also
  advertises 0.3).
* The "unspecified -> V1_0" premise is not what the code does. `ServerVersionPolicy.forRequest(null)` returns **V0_3**
  (`ServerVersionPolicy.java:26-36`, `resolveVersion` defaults to "0.3"). V1_0 is only explicit "1.0" or an unknown string.
  `decisions-T19.md` D1/D2 repeat that incorrect premise. See F4.

**3. Typed mismatch.**
`TaskGenerationMismatchError` goes through the existing `handleError` (`:972-990`) as gRPC `ABORTED` with a packed
`google.rpc.ErrorInfo` (`reason=TASK_GENERATION_MISMATCH`, domain `a2a-protocol.org`). The new
`taskGenerationMismatchIsTypedErrorInfoForUnaryAndStreaming` asserts both code and `ErrorInfo.reason` for unary and streaming.
Client side: `GrpcErrorMapper.java:45,117` maps the reason to `TaskGenerationMismatchError`, and `GrpcErrorMapperTest:171-178`
asserts both the typed case and that a generic status does not invent one. The end-to-end race tests
(`twoUnary…`/`twoStreaming…RaceTheSameGuard…`) passed, and they require one typed mismatch with ingress counting. This question
is satisfied.

**4. `GrpcTransport.observe` (`client/transport/grpc/.../GrpcTransport.java:266-288`).**
Selected-1.1 only, otherwise `UnsupportedOperationException` before I/O; a cursor, including 0, rejected before I/O; request
built with `resolveTenant`, passed through `applyInterceptors(SUBSCRIBE_TO_TASK_METHOD …)` and `createAsyncStubWithMetadata`,
then the shared `startObservation` used by `streamInput` and the 1.1 callback `subscribeToTask`. `close()` (`:791-796`) cancels
`activeObservations` before closing the owned channel. No raw channel or new channel path. The only `ManagedChannel` in the
new tests is the deliberate raw-protobuf supplement in `assertRawMalformedFinalArtifactRejected` (`Phase3GrpcMutationTest:208-243`),
shut down and awaited in `finally`; it is not handed to the public client. No leak found in the new code. Gaps in test evidence
for metadata/interceptor handling and exactly-one completion are F2 and I3.

**5. Phase 4/5/6 exclusions.** Respected: no duplex/live code, cursor replay still rejected in both handler and transport,
`currentGeneration` still unsupported in handler and client (`requireSupportedTaskQuery`), no change to `server-common`,
`spec`, REST or JSON-RPC. No shared fixture changed.

**6. Test quality.** Names match assertions in the tests I mutated (above). Sleeps: the new
`Phase3GrpcPublicClientTest` uses `Thread.sleep` for polling and one 300 ms negative wait (`:325`, `:337`, `:402`, `:550`);
all are bounded and against a local deterministic peer, so Low flake risk (I3). `Phase3ClientGenerationTest` and the handler
tests do not sleep. No `@Disabled`, no skipped test in the new classes, no `assertTrue(true)`-style assertion. The shared
scenarios keep their T17 sleeps (unchanged). Findings F1 to F3 are evidence that is missing or not discriminating.

## Findings

| # | Severity | Finding | Concrete repro / evidence |
|---|---|---|---|
| F1 | **Medium** | No test requires the public `subscribeToTask` to use the new `GrpcTransport.observe`. The plan (T17 "Existing-entry-point evidence", applied to T19) asks to prove, through ordinary `subscribeToTask`, that `observe` is the path. All 18 `Phase3GrpcPublicClientTest` and all 22 `Phase3GrpcMutationTest` tests pass with `observe` disabled, because `Client.subscribeSelected` (`Client.java:1016-1038`) silently falls back to the callback `subscribeToTask`, which sends the same `SubscribeToTaskRequest` and reduces the same events. The `SUBSCRIBE_NO_CURSOR` route in `streamingSendAndNoCursorObserveReduce…` and `zeroAndEqual…` is therefore not discriminating. The `subscribe` route of the shared `unaryStreamingAndNoCursorSubscribeReduceTheSameCommittedStamps` additionally does not assert the subscriber's own reduced view (`Phase3MutationScenarios.java:1047-1052`, only `awaitEvents(1)`). The only tests that fail without `observe` are the direct transport calls in `Phase3ClientGenerationTest`. | In a scratch worktree at `6ae421d23` change `GrpcTransport.observe` to `if (true) { throw new UnsupportedOperationException(...) }` at the version check. `mvn … -pl client/base -am -Dtest=Phase3GrpcPublicClientTest test` gives 18/18 pass. `mvn … -pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest verify` gives 22/22 pass. Fix: add a public-client `subscribeToTask` case whose outcome differs between observe and fallback, e.g. a peer that sends `task(1)`, a future-variant frame, then a message update, and assert the retained uncertainty through the existing public surface (guarded input refused, or a view exposing `INCOMPLETE`). Alternatively assert, through a peer-side counter or a recording wrapper, that the observation path was taken. Do not touch the shared fixture. |
| F2 | **Medium** | T19 acceptance names "long stamps" for gRPC. There is no T19 test with a generation above `Integer.MAX_VALUE` over gRPC (all generations in `Phase3GrpcPublicClientTest`/`Phase3ClientGenerationTest` are 0 to 4; the e2e generations are small). A narrowing to `int` anywhere in the 1.1 decode, reducer, guard (`ifGenerationMatch`, int64 in `a2a.proto:184`) or stamp comparison would pass the whole suite. | Search: `grep -rn "[0-9]\{10,\}L\|MAX_VALUE *+" client/base/src/test/.../Phase3GrpcPublicClientTest.java client/transport/grpc/src/test tests/multiversion/grpc/src/test transport/grpc/src/test` returns nothing relevant. Fix: in the controlled-peer matrix, send a task/status/message with generation such as `5_000_000_000L` and assert the reduced `Task.generation()`, `TimelineEntry.generation()`, `throughGeneration` and that a guarded `sendInput(ifGenerationMatch=5_000_000_000L)` carries exactly that long on the wire (peer-captured `SendMessageRequest`), plus a handler-level `ifGenerationMatch` above 2^31 forwarded unchanged to `onSendInput`. |
| F3 | **Medium** | T19 acceptance requires "exactly-one completion", with no test for it, and the server stream error path double-terminates. In `GrpcHandler.convertToStreamResponse.onError` (`:636-647`, unchanged by T19) the handler calls `handleError`/`handleInternalError`, which call `responseObserver.onError`, and then `completeStream()`, which calls `responseObserver.onCompleted()` because the `completed` flag is only set by `completeStream`. | Scratch handler test at the candidate: a publisher that calls `onSubscribe` then `onError(new TaskGenerationMismatchError())`, a counting `StreamObserver`, `sendStreamingMessage` with selected 1.1. Result: `errors=1 completes=1`. On a real `ServerCallStreamObserver` the second terminal call throws `IllegalStateException("call already closed")` into the publisher's error path (unverified on the wire here; the client already has the error, so the observable effect is a logged exception, not a wrong result). Client side, `Phase3ClientGenerationTest` collects completion in a latch but never asserts a single terminal signal (compare `EventStreamObserverTest:122`, which does for the deadline case). Fix: assert exactly one terminal call on the server for the in-stream error path (and fix `onError` to mark `completed` or not call `completeStream`), and assert one terminal per observation on the client matrices. |
| F4 | **Low** | `decisions-T19.md` D1/D2 and the brief state that unspecified version maps to V1_0 and stays guarded by `rejectVersion10AdvancedInput`. It maps to **V0_3**, which was never guarded on the send branch, and the T19 change to `rejectLegacyTimeline` (`== V1_0`) removes the previous reject of `timelineLength` on getTask/listTasks for V0_3 policy. Reachable only when the card advertises a 0.3 gRPC interface and no interface registration is present (with a registration V0_3 is rejected at `GrpcHandler.java:905-908`; with a 1.1-only card it fails the version check first). The output is still projected to the 0.3 shape (`VersionedOutputProjector.projectTask` drops the timeline), so no new field leaks. JSON-RPC (accepted T17) has the same `== V1_0` check. | Scratch handler test at base vs candidate, `version=null`, card with 0.3/1.0/1.1 gRPC interfaces: `getTask`/`listTasks` with `timelineLength=2` is `UNIMPLEMENTED` at base and `ok` at the candidate. Send-side ifGenerationMatch/artifact/timeline reach `onMessageSend` identically at both (pre-existing). Suggested: use `policy != V1_1` for the legacy-timeline reject, or correct the documents and add a test pinning the unspecified-version behavior. No test pins unspecified version today. |
| F5 | **Low** | Observe has no test with a non-null `ClientCallContext` or a `ClientCallInterceptor`: metadata/headers and interceptor application to `SUBSCRIBE_TO_TASK_METHOD` are asserted for the version header only (`Phase3ClientGenerationTest:88`). T19 acceptance lists "metadata/tenant". The tenant half is covered (`observeUsesTheRequestTenantWhenSupplied`, plus the shared tenant-not-provisioned case). | Fix: one controlled-peer test that passes a context with a header (and an interceptor that adds one) to `observe` and asserts the server interceptor sees it. |
| F6 | **Low** | Finite filtered demand is not applied on the wire. `observeUnderFiniteDemand` (`Phase3GrpcMutationTest:136-147`) subscribes to `requestHandler.onSubscribeToTask` plus `VersionedOutputProjector.projectStream` and to `Convert_v0_3_To10RequestHandler.onResubscribeToTask`, not to `GrpcHandler.subscribeToTask`/`convertToStreamResponse`. The class comment states this. It matches the recorded T17 limit, so I report it as accepted-limit, not new. | n/a |

## Info

* **I1.** `GrpcHandlerTest.selected11ArtifactOnlyInputUsesCompanionBoundaryBeforeLegacyHandler` (unchanged) and the three renamed
  1.1 tests assert `FAILED_PRECONDITION/UNSUPPORTED_OPERATION` from the *default* `RequestHandler` companion on a
  `CALLS_REAL_METHODS` mock. That proves the transport no longer refuses (captor shows the params reached
  `onSendInput`/`onSendInputStream`), not that real core accepts. Real acceptance is by the e2e class. Fine.
* **I2.** `Phase3GrpcPublicClientTest` pins one ingress per entry point with controlled peers
  (`peer.requests.size()`), and the zero/equal-generation guard refusal before I/O through `sendInput`, `sendInputObserved` and
  legacy `sendMessage` (`:109-122`). The strictly increasing control (`strictlyIncreasingGenerationsKeepTheGuardUsable`) shows
  the guard is not refused spuriously.
* **I3.** Test sleeps in `Phase3GrpcPublicClientTest` are bounded polls and a 300 ms negative wait. `awaitQuiescent` ends when no
  event arrives for 100 ms; with a local peer I did not see this flake in three runs, but an event delayed more than 100 ms would
  truncate a stream matrix silently. Prefer waiting on the observation's completion where one exists.
* **I4.** Known retained limits (message-role validation in T20, Android SSE failure) are not reported as findings.
* **I5.** `progress-T19.md` states "No mutation probes on the new production lines beyond the RED run at base production". My
  probes above fill part of that gap (guards killed 3 of 3; observe not killed at the public level, F1).

## Evidence table

| Question | Result | Evidence |
|---|---|---|
| Q1 shared scenarios over real public gRPC | Met, except F1/F2/F3 specifics | `Phase3GrpcMutationTest` 22/22 (run b); `Phase3GrpcNoUserArtifactsTest` 4/4 (run d); `tests/server-common` unchanged |
| Q2 guards removed correctly | Yes | `GrpcHandler.java:231,466,747-784`; mutation 3/3 killed; differential probe base vs head |
| Q2 explicit 1.0 still rejects advanced input | Yes, unary and streaming, getTask and listTasks | `:238-240,475-477,755-774`; `explicit10AdvancedInputIsRejectedBeforeLegacyDispatch`; `timelineLengthOnQueries…` |
| Q2 delivery-version, cursor, currentGeneration, tenant, version gates | Preserved | `:747-753`, `:507-519`, `:776-784`, `:895-908`; unchanged `selected11CursorIsRejectedBeforeCustomHandler` |
| Q2 unspecified version | Fails version validation first with a 1.1-only card; with a 0.3-advertising card the V0_3 policy loses the timeline-query reject | F4, probe `probe-base2` vs `probe-head2` |
| Q3 typed mismatch | Met | `handleError :972-990`; `GrpcHandlerTest:271-293`; `GrpcErrorMapper:45,117`; `GrpcErrorMapperTest:171-178`; e2e races |
| Q4 observe lifecycle, cancel, close, cursor, 1.0 | Met | `GrpcTransport.java:266-288,428-459,791-796`; `Phase3ClientGenerationTest` cancel, close, cursor, 1.0, error-envelope, unknown-frame tests |
| Q4 interceptor/metadata through observe | Code path present, untested | F5 |
| Q5 exclusions | Respected | cursor/currentGeneration still rejected; no server-common/REST/JSON-RPC change |
| Q6 test quality | Names match; some acceptance items undiscriminated | F1, F2, F3; I3 |
| Q7 reruns | All pass | table above |

REVIEW-COMPLETE
