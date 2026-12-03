# P4-T08 review: REST and gRPC mirror of the unary long-poll, delivery version and cursor slices

## Verdict (after re-review of the corrections): APPROVE_WITH_NITS

The first pass was REQUEST_CHANGES because of M1. The implementer's corrections resolve it; see "Re-review" at the end of this file. The
original findings below are kept as written for the record; their status is in the re-review table.

## Verdict of the first pass: REQUEST_CHANGES (one MAJOR; everything else is NIT)

- Base: `support/a2a-1.1.0`, HEAD `f2cb3b39` (T07 = `e158c6298`). The T08 work is uncommitted (21 modified files, 8 untracked, 620/139 lines).
- Reviewer model: **Sol, medium, normal, as requested by the developer**. This is the requested identifier, not telemetry; the
  session cannot observe its own model. Astra was not used and no subagent was started.
- Reviewed the working tree, not the handoff. The six files flagged as touched after the handoff were re-read in full
  (`docs/content/dev/configuration.md`, `GrpcHandler.java`, `GrpcHandlerTest.java`, `RestHandler.java`, `RestHandlerTest.java`,
  `tests/multiversion/rest/pom.xml`). The diff stat is unchanged by this review.
- The implementation is close to correct. Every selector passes with the handoff's counts, both real-wire RED claims reproduce,
  and no forbidden file changed. I withhold approval for one reason: the gRPC long-poll runs on a thread that has lost the CDI
  request context that the previous executor carried, and no test covers a long-poll under authentication (M1).

## Findings

### M1 MAJOR: the gRPC long-poll no longer runs with the request context, and nothing tests it under authentication

- Where: `reference/grpc/.../QuarkusGrpcHandler.java:208-211` (`getLongPollExecutor()` returns `Infrastructure.getDefaultWorkerPool()`);
  `transport/grpc/.../GrpcHandler.java:272-285` (the hop) and `:296-321` (`readTask`).
- Evidence (temporary probe, reverted, see "Spot checks"):
  - `@Internal` executor (what every unary call used before this change): `requestContextActive=true`.
  - The worker pool that now runs `onGetTask`: `requestContextActive=false`, while the caller thread had it active.
  - Both runs were over the real reference app (`Phase4GRPCLongPollTest`, 8 samples each, no authentication).
  - The gRPC `Context` survives the hop: `readTask` saw `versionFromContext=1.1` and a non-ROOT `Context` on `executor-thread-N`.
    So `handleError(...)`, which calls `getVersionFromContext()` on the worker thread (`GrpcHandler.java:1043`), keeps the 1.1 mapping.
    I checked this because it looked like a risk and it is not one.
- Why it matters:
  - The REST and JSON-RPC blocking routes run `onGetTask` inside `runInRequestContext`. The gRPC long-poll is now the only
    binding that runs the request handler, the OpenTelemetry decorator and the task store/authorization chain with no active request scope.
  - Nothing in the SDK needs it today. `ServerCallContext` carries the user, `TaskAuthorizationProvider` takes the call
    context, and `JpaDatabaseTaskStore.get` is `@Transactional`.
  - Any deployer-supplied bean on that path that reads a `@RequestScoped` bean or the request-scoped `SecurityIdentity` fails only
    for a gRPC GetTask with `currentGeneration`, not for the same call over REST or JSON-RPC.
  - Spans from the OpenTelemetry decorator (`onGetTask` span) are no longer children of the gRPC server span.
  - The handoff admits the auth runners were not run. I ran them (below): they pass, but they exercise only GetTask
    **without** `currentGeneration`, which stays inline. They do not cover the changed path. Nothing in the repo does.
- Smallest fix, either of these (the developer picks):
  1. Keep the worker pool but carry the context: in `getLongPollExecutor()` return a wrapper that captures
     `ThreadContext.builder().build().contextualRunnable(r)` on the calling thread (same machinery the `@Internal`
     `ManagedExecutor` uses), then add one long-poll-with-authentication case (`MultiVersionGrpcWithTaskAuthorizationTest`
     or a new small runner) so the claim is tested.
  2. Or accept the loss: add the end-to-end authentication long-poll test (it should pass today) and a sentence in
     `docs/content/dev/configuration.md` "Threads" saying the gRPC long-poll runs without the CDI request context.
- Note: `max-waiters` bounds blocked threads, but they are now Quarkus worker threads shared with the REST and JSON-RPC blocking
  routes. This is the same exposure as those bindings and the docs already say so. It is only a tuning note.

### N1 NIT: `VertxSecurityHelper.watchUnaryDisconnect` replaces the close handler; it does not chain (handoff claim refuted)

- `reference/common/.../VertxSecurityHelper.java:317-320`: `ctx.response().closeHandler(v -> fireDisconnect(ctx))`. Vert.x keeps one close handler, so any earlier one is lost. The handoff says "chained with any existing close handler"; the Javadoc says the opposite ("Do not use it on a request already wrapped by `runInRequestContextDeferred`").
- Safe today: `getTask` runs through the non-deferred `runInRequestContext` in both `reference/rest` (`A2AServerRoutes.java:165-290` region) and `reference/multiversion-rest` (`versionDispatchNoBody(false, ...)`, `MultiVersionRestRoutes.java:77-82`). `grep closeHandler` over `reference/*/src/main` finds only `SseResponseWriter:84` and the deferred wrapper `VertxSecurityHelper:208`, neither on the GetTask path.
- Fix: correct the handoff wording, or save and call the previous handler (Vert.x has no getter, so the wording fix is the practical one).

### N2 NIT: a selected-1.0 negative REST cursor changed wire output, contrary to the handoff's "unchanged"

- HEAD: `RestHandler.subscribeToTask` treated a negative value as a parse failure, so selected 1.0 got `InvalidParams` ("bad lastSeenGeneration", HTTP 422). Now (`RestHandler.java:509-517`) a non-1.1 policy gets `UnsupportedOperation` first, negative included.
- This is the order the task statement and the JSON-RPC handler (`JSONRPCHandler.java:505-511`) require, and `docs/content/dev/configuration.md` states it. No HEAD test asserted the old behavior, so no expectation was weakened.
- It is still a selected-1.0 wire change, so record it as deliberate in the handoff and release notes. Non-numeric stays `InvalidParams` for every policy (`RestHandler.java:502-508`, confirmed).
- Confirmed unchanged: a selected-1.0 negative `currentGeneration` stays `InvalidParams` (REST parses it before the gate at `RestHandler.java:573-583`, gRPC checks negative before the version in `rejectUnsupportedQuery`, `GrpcHandler.java:849-856`; both lines are context lines in the diff, so pre-existing).

### N3 NIT: gRPC early-cancel replay is a no-op, and the worker-pool hop widens the window

- `GrpcHandler.java:335-338`: if the call is already cancelled, `onClientCancel.run()` calls `invokeEventConsumerCancelCallback()`, but `LongPollWaiters.poll` sets its callback only later (`LongPollWaiters.java:192`). The replay therefore finds no callback, sets `armed=false`, and the read then waits for the full maximum on a worker thread. The same applies to a cancel that lands while the task waits in the executor queue.
- Bounded by `max-wait` and documented ("a disconnect before the wait has registered is not seen"), so not a leak.
- Fix: at the top of `readTask`, return without reading when the observer `isCancelled()`. This needs no core change.

### N4 NIT: `A2AServerRoutesTest` relaxation is global to the helper

- `A2AServerRoutesTest.java:654` and `:997` add `verify(mockResponse, atMost(1)).closeHandler(any())` to the two shared helper methods, so every route's mock accepts a close handler. It hides no status, header or body regression (those stay verified and `verifyNoMoreInteractions` stays), but it would also permit an accidental close handler on other routes.
- Fix: apply it only in the GetTask tests, or assert `never()` elsewhere.

### N5 NIT: untested edges

- No test for the rejected-executor branch (`GrpcHandler.java:277-283`, disarm then rethrow). By inspection it is leak-free: the watch is disarmed, and the exception reaches the outer `catch (Throwable)` and becomes `handleInternalError`.
- No unit test for `QuarkusGrpcHandler.getLongPollExecutor()` beyond the runners.
- The selected-1.0 numeric status is not asserted on the real wire (REST HTTP status, gRPC code); only the reason `UNSUPPORTED_OPERATION` is, plus that the two rejections share a status. This is acceptable because `RestHandlerTest` and `GrpcHandlerTest` assert the mapping (`GrpcHandlerTest` asserts `UNIMPLEMENTED`), and the reason is the stable discriminator. Asserting the number once per transport would make the 1.0 contract explicit.
- The capacity `InternalError` is not driven over REST or gRPC. `A2AErrorCodes.INTERNAL` is `500`/`INTERNAL`, so the docs sentence is consistent with the mapping, but it is not wire-verified (the handoff says so).

### N6 NIT: V0_3 policy and the 1.0 `GrpcHandler` (pre-existing, informational)

- `GrpcHandler.subscribeToTask` rejects a cursor only for `V1_0` (`:569-572`, unchanged), so a `V0_3` policy would ignore a cursor. A registered runtime cannot reach it (`createRegisteredCallContext` rejects a selected 0.3 with `VersionNotSupportedError`, `GrpcHandler.java:979`), and the REST gate is `!= V1_1`, so it covers 0.3. The 0.3 wire is served by the untouched compat handlers.
- Not a T08 regression, but the "0.3 at every call site" wording is true for REST and for the registered gRPC runtime only.
- Also, the Javadoc of `createCallContext` now sits above `rejectVersion10AdvancedInput` (`GrpcHandler.java:~826`). It was already detached from its method at HEAD, and the removed method was the one it sat on. It is trivial to move.

## What I checked and found correct

- **A. Handler gates.** `policy != V1_1` is the predicate at every site.
  - REST `getTask`/`rejectUnsupportedQuery` (`RestHandler.java:986`), `createTaskPushNotificationConfiguration` (`:993-1000`), cursor (`:509-517`).
  - gRPC `rejectUnsupportedQuery` (`GrpcHandler.java:854`), `createTaskPushNotificationConfiguration` (`:409`, `:868-873`).
  - Send and streaming send: selected 1.1 reaches the core (`supportsPhase2Output()` is `this == V1_1`). Selected 1.0 is gated by `rejectVersion10AdvancedInput`, whose `hasAdvancedConfiguration` includes `protocolVersion`, so removing the 1.1-branch call loses nothing. `RestHandlerTest.selected10DeliveryVersionIsRejectedAtEveryCallSiteBeforeTheCore` and the gRPC twin use `verifyNoInteractions`.
  - Cursor order: REST non-1.1 gives Unsupported (negative included), then 1.1 negative gives InvalidParams. gRPC selected 1.0 gives Unsupported through `hasLastSeenGeneration()` (so negative is Unsupported too), and selected 1.1 negative gives InvalidParams.
  - No `protocolVersion` is dropped. The REST/gRPC mappers already carry it, and the config round trip is asserted at unit and runner level.
  - Other gates: `grep` over `reference/`, `reference/multiversion-rest` and `QuarkusGrpcHandler` finds only parameter forwarding. `A2AServerRoutes.java:551` passes `lastSeenGeneration`, and `getTask` passes `currentGeneration`. No second check exists.
- **B. REST disconnect.** `watchUnaryDisconnect` is armed before `jsonRestHandler.getTask` (`A2AServerRoutes.java:449-450`) and disarmed in `finally` before `sendResponse`. The hook is an `AtomicBoolean` CAS, so it fires once, and `ctx.remove` makes a later close a no-op. A GetTask without `currentGeneration` pays only a close-handler registration, and the wire output is unchanged (`A2AServerRoutesTest` 85 pass). `multiversion-rest` calls `v10Routes.getTask`, so it shares the fix.
- **B. gRPC disconnect.** `setOnCancelHandler` is registered inside the service method (required by gRPC), fires once, and is disarmed in a `finally` around `onGetTask`. The cancel signal arrives through the call listener's `onCancel`, so it fires on the transport thread while the worker is blocked, and `LongPollWaiters.poll`'s callback (`:192`) is the one invoked. A GetTask without `currentGeneration` runs inline (`getTaskWithoutCurrentGenerationStaysOnTheCallerThread`). The rejected-executor path is leak-free (N5).
- **C. Clients.**
  - `currentGeneration` (0 included) goes out as the REST query parameter and the gRPC field.
  - `lastSeenGeneration` (0 included) goes out on both (flipped tests assert `hasLastSeenGeneration()` for 0).
  - The legacy REST `getTask` never sent `currentGeneration` and still does not. Selected 1.0 keeps rejecting locally (`requireDecodedOneOneRead`, gRPC `requireSupportedTaskQuery`).
  - Opening deadline: `orTimeout` completes the same future, so no extra future exists and the timer is cancelled on normal completion. On timeout the HTTP call is cancelled and an `A2AClientException("Task read exceeded its deadline")` is produced. gRPC uses `withDeadlineAfter`, and `DEADLINE_EXCEEDED` maps to the same typed error. A far deadline is safe: `millisUntil` catches the `Duration.toMillis` overflow and gRPC clamps its deadline offset internally, so `Long.MAX_VALUE` does not wrap.
  - `Client.pollTask` works end to end: both runners drive the shared scenario through `poller.pollTask` (`Phase4LongPollScenarios.java:58,109`).
  - `getTaskDecoded` has no deadline on either transport (as on JSON-RPC); documented limit.
- **C. Flipped tests are legitimate.** Each replaced a "rejected before any I/O" assertion with an assertion of what is on the wire (query string `lastSeenGeneration=<n>`, `currentGeneration=4` exactly twice, `hasLastSeenGeneration()` for 0 and 4, `getCurrentGeneration()==7`). The selected-1.0 local rejections are re-asserted in `RestLongPollTransportTest` and `GrpcLongPollTransportTest`. The three server-handler flips (`RestHandlerTest`, `GrpcHandlerTest`) were paired with new "selected 1.0 stays Unsupported before the core, including negative cursors" tests. No assertion was loosened. `grep` over every `src/test` tree (client, reference, tests, transport, compat-0.3, extras) found no remaining assertion of the old rejection; `client/base` matches use fake transports and assert the 1.0 local rejection, which stays true.
- **D. Runners.** The four runners subclass `Phase4LongPollScenarios` and `Phase4CursorScenarios`. The only edit to a shared class is one `System.out.println` in `Phase4CursorScenarios.java:299-301` (after the assertion, using values already computed), so behavior is unchanged. The raw-wire cases are real HTTP and gRPC calls:
  - REST: selected 1.0 cursors 0, head, 1000, -1 give `UNSUPPORTED_OPERATION`; selected 1.1 negative and non-numeric give 422 `INVALID_PARAMS`; unknown task gives 404 `TASK_NOT_FOUND`; terminal task gives `UNSUPPORTED_OPERATION`.
  - gRPC: selected 1.1 negative gives `INVALID_ARGUMENT`; unknown task `NOT_FOUND`; terminal task `FAILED_PRECONDITION` (existing 1.1 mapping); delivery version `2.0` gives `INVALID_ARGUMENT`.
  - Statuses match the existing mapping (N5 on selected-1.0 numbers).
- **D. R7.** The recorded branch is the same on both transports, "InternalError mentioning GetTask": REST 776 ms and gRPC 820 ms in my run (handoff: 744 and 805), JSON-RPC 743 ms. The replayed-terminal branch did not occur. R8 stays update kinds only.
- **D. OpenTelemetry.** Test-scope dependencies and exporters-off lines are in `tests/multiversion/rest` and `tests/multiversion/grpc`, and each long-poll runner has the decorator test (`ClientProxy.unwrap(...)` ends with `_Subclass`), which passed. The T08 card (L355-358) names "wrappers intact" and no `reference/*` OpenTelemetry module, and T06 only put it in `tests/multiversion/jsonrpc`, so not adding it to `reference/rest` or `reference/grpc` is within the card. T09 may add it if wanted.
- **E. Docs.** Every new sentence in `docs/content/dev/configuration.md` matches the code and observed mappings:
  - Cursor rules: REST `GET` for 1.1 and `POST` for 1.0 (`A2AServerRoutes.java:88-89`), non-numeric 422 for every caller, negative InvalidParams for 1.1, Unsupported for 1.0 including negative (N2).
  - gRPC field name, unknown-task and terminal-task errors, capacity as the transport's own `InternalError`, disconnect, delivery version.
  - Threads sentence (gRPC worker pool) is true. It would gain the M1 sentence under fix 2.
  - Client deadline sentence is true for REST and gRPC (tests) and JSON-RPC (T06).
  - Only `docs/content/dev/configuration.md` changed under `docs/`.
- **Forbidden files.** `git status` and `git diff --stat` show no change to `PublicationReconciler`, `CommittedEventLog`, `LongPollWaiters`, `DefaultRequestHandler`, any T01-T03 class, `Phase3MutationScenarios`, `task-list.md`, the plan, `spec*`, `server-common` or `docs/data`. `grep -rn TEMP-RED --include=*.java` is empty. The only untracked files are the handoff and the expected new tests. The only `System.out.println` in changed Java files is the R7 line.

## Handoff claims against what I verified

| Claim | Result |
|---|---|
| Gate is `policy != V1_1`; selected 1.0 and 0.3 keep every rejection | Confirmed for 1.0 everywhere, and for REST 0.3. gRPC 0.3 is unreachable when registered (N6). |
| Cursor order: non-1.1 Unsupported first (negative included), then 1.1 negative InvalidParams; REST non-numeric InvalidParams for all | Confirmed (code and `RestHandlerTest`/`GrpcHandlerTest`/raw runners). |
| Selected-1.0 negative `currentGeneration` stays InvalidParams, as before | Confirmed pre-existing (unchanged context lines in both handlers). |
| "Selected 1.0 ... unchanged" for REST cursors | **Refuted for the negative cursor** (422 InvalidParams at HEAD, Unsupported now). Deliberate and documented; see N2. |
| REST had no close handler on unary routes; fixed with `watchUnaryDisconnect` armed before and disarmed in `finally` | Confirmed. |
| "chained with any existing close handler" | **Refuted**: it replaces (N1). Harmless today. |
| gRPC cancel handler fires once, replays an early cancel, disarmed in `finally` | Confirmed once and disarm. The replay is a no-op for a read that has not registered (N3). |
| GetTask without `currentGeneration` stays inline; with it runs on `getLongPollExecutor()` | Confirmed. |
| The worker-pool change is covered by the Phase 3/4 runners | Confirmed they pass, but they do not cover authentication or the request context (M1, **new evidence**: scope inactive on the worker). |
| Real-wire RED for REST disconnect watch and for gRPC `setOnCancelHandler` | **Confirmed independently** (both spot checks failed at `Phase4LongPollScenarios:119`). |
| Client sends `currentGeneration`/cursor/config version for 1.1; 1.0 rejects locally | Confirmed by the new transport tests. |
| REST/gRPC opening deadline added; typed `A2AClientException`; no leak | Confirmed; the typed error and cancel are asserted. Timer/future leak absent by construction. |
| Flipped tests legitimate; no stale rejection remains | Confirmed (grep of every test tree, diffs read). |
| R7 branch per transport (REST 744 ms, gRPC 805 ms) | Confirmed in `target/surefire-reports` (776 ms, 820 ms; same branch). |
| OpenTelemetry deps in `tests/multiversion/rest` and `grpc`, not in `reference/*` | Confirmed; within the card. |
| Docs match the code | Confirmed (N5 notes the one unwired mapping). |
| Final selectors: 0 failures, 0 skips except the existing `@Disabled` | Confirmed (counts below). |
| `RestHandler_v0_3_Test`, `GrpcHandler_v0_3_Test`, Phase 3 REST/gRPC mutation and NoUserArtifacts tests pass unchanged | Confirmed; none of those files is in the diff. |
| Auth runners were not run | True; I ran them (below). They pass, and do not cover the changed path. |

## Runs (finite, each once; logs in `/tmp/p4t08-review/`)

| # | Selector | Result | Log |
|---|---|---|---|
| 1 | `RestHandlerTest`, `RestHandler_v0_3_Test` | 107 + 44, 0 fail, 0 skip. BUILD SUCCESS | `run1-rest-handler.log` |
| 2 | `GrpcHandlerTest`, `GrpcHandler_v0_3_Test` | 83 + 22, 0 fail, 0 skip. BUILD SUCCESS | `run2-grpc-handler.log` |
| 3 | client transports and base | REST: `Phase2PublicClientTest` 22, `Phase3ClientGenerationTest` 13, `RestLongPollTransportTest` 8, `RestTransportTest` 29. gRPC: 5, 10, `GrpcLongPollTransportTest` 9, `GrpcTransportTest` 21. base: `Phase2PublicClientTest` 12, `Phase3RestPublicClientTest` 18, `Phase3GrpcPublicClientTest` 22. JSON-RPC same-name classes 19 and 7. 0 fail, 0 skip. BUILD SUCCESS | `run3-client.log` |
| 4 | reference and runners | `VertxSecurityHelperDisconnectTest` 6; `A2AServerRoutesDisconnectTest` 3, `A2AServerRoutesTest` 85; REST runners `Phase3RestMutationTest` 22, `Phase4RESTCursorTest` 10, `Phase4RESTLongPollTest` 11, `Phase3RestNoUserArtifactsTest` 4; gRPC runners 23, 10, 11, 4. 0 fail, 0 skip. BUILD SUCCESS | `run4-reference.log` |
| 5 | shared fixture, JSON-RPC | `JSONRPCHandlerTest` 87 with **1 skip** (existing `@Disabled testDefaultRequestHandlerWithCustomComponents`, confirmed in the XML), `Phase4JSONRPCCursorTest` 10, `Phase4JSONRPCLongPollTest` 11. BUILD SUCCESS | `run5-jsonrpc.log` |
| 6 | gap check (auth) | `MultiVersionRestWithAuthTest` 4, `MultiVersionRestWithTaskAuthorizationTest` 7, `MultiVersionGrpcWithTaskAuthorizationTest` 7, `MultiVersionGrpcWithAuthTest` 4 with **2 skips** (`testGetAgentCardIsPublic`, `testBasicAuthWorksViaHttp`, both `@Disabled` in a file this task did not change). 0 failures. BUILD SUCCESS. These do not exercise `currentGeneration`. | `run6-auth.log` |

Counts equal the handoff's. No Docker-dependent test is in these selectors and none was run; the multi-instance suite is out of scope
for T08. Nothing here is a skipped Docker test passed off as evidence.

### Spot checks and probes (all reverted; SHA-1 of each restored file equals the pre-check hash; TEMP-RED count is 0)

- gRPC: commented out the unary `callObserver.setOnCancelHandler(onClientCancel)` (`GrpcHandler.java:335` only, not the streaming copy at `:644`). `Phase4GRPCLongPollTest.cancellingOrClosingThePollObservationReleasesTheWaiterWellBeforeTheMaximumWait` failed at `Phase4LongPollScenarios.java:119`, "cancel: the disconnect must release the waiter" (`mut-grpc.log`). **Implementer's RED claim confirmed.**
- REST: replaced the `watchUnaryDisconnect` call in `A2AServerRoutes.getTask` with a no-op. The same scenario failed at the same line in `Phase4RESTLongPollTest` (`mut-rest.log`). **Confirmed.**
- Probe 1 (`readTask` print of thread, `getVersionFromContext()`, gRPC `Context`): worker thread `executor-thread-N`, version `1.1`, non-ROOT context (`probe-grpc.log`).
- Probe 2 (`getLongPollExecutor()` print of `Arc.container().requestContext().isActive()` on the `@Internal` executor and on the worker): `true` and `false`, 8 samples each (`probe-grpc2.log`). This is the evidence behind M1.
- The Surefire report directories under `tests/multiversion/grpc` and `tests/multiversion/rest` now hold the output of the last single-class run, not of the full selector; use the logs above.

## Recommendations for P4-T09

- Resolve M1 (context propagation or an explicit accepted limit) and add the gRPC long-poll-under-authentication case to the
  gate evidence. If the wrapper option is chosen, re-run `Phase4GRPCLongPollTest`, `MultiVersionGrpcWithTaskAuthorizationTest` and
  `GrpcHandlerTest` only.
- Carry-overs, unchanged from the handoff and the T07 review:
  - The positive replicated-log cursor case (replay strictly after a retained cursor across nodes) is untested on REST and gRPC, as on JSON-RPC.
  - The Docker multi-instance suite (executed, not skipped) belongs to the gate.
  - The auth runners for REST and gRPC (run here, but only for the no-`currentGeneration` paths).
  - OpenTelemetry in the `reference/rest` and `reference/grpc` modules is optional; the decorator is covered in `tests/multiversion/*`.
- Cheap items to fold in with M1, if wanted: N3 (`isCancelled()` check in `readTask`), N4 (narrow the `closeHandler` allowance), the selected-1.0 numeric statuses on the raw wire (N5), and a one-line correction of the "chains" and "unchanged" wording in the handoff (N1, N2).
- The capacity `InternalError` over REST and gRPC (HTTP 500 / `INTERNAL`) is documented but never driven on the wire; the per-task waiter cap, if it comes, should be driven on one binding.

---

# Re-review of the corrections (second independent pass)

Reviewer model requested: **Sol, medium, normal** (a requested identifier, not telemetry). Same base: `f2cb3b39`, still uncommitted
(21 modified files, now 11 untracked; the stat is 654/139). I read the correction diff, not the handoff, and re-ran every selector.

## Verdict: APPROVE_WITH_NITS

M1 is fixed and independently confirmed. N3 and N4 are fixed, N5 is mostly fixed, and N1 and N2 are corrected in the docs. No blocker
or major finding remains.

## Status of the first-pass findings

| Finding | Status | Evidence |
|---|---|---|
| M1 request context lost on the gRPC worker pool | **Fixed** | `QuarkusGrpcHandler.java:212-217` injects a MicroProfile `ThreadContext` and wraps the worker pool with `contextualRunnable(command)`. The `reference/grpc` module has `quarkus-smallrye-context-propagation` at compile scope (checked with `dependency:tree`). The context is captured in `execute()` on the service thread, which still has the request context. New `Phase4GRPCAuthenticatedLongPollTest` passes. |
| N1 "chains" wording | Fixed (handoff and docs corrected) | Code unchanged (replaces, harmless). |
| N2 selected-1.0 negative REST cursor | Fixed (documented) | `docs/content/dev/configuration.md` now says it used to be `InvalidParamsError` and is `UnsupportedOperationError`. |
| N3 early cancel replay | **Fixed** | `GrpcHandler.readTask` (`:296-301`) returns without reading when `isCancelled()`. New `GrpcHandlerTest.aCallCancelledWhileTheReadWaitedForAThreadIsNotReadAtAll` asserts no `onGetTask` and no `onNext`/`onCompleted`. The check also covers the inline path, where it is harmless. |
| N4 global `closeHandler` allowance | **Fixed** | `A2AServerRoutesTest` uses a per-test `maxCloseHandlers` field (default 0, JUnit 5 creates a new instance per test), set to 1 only in `testGetTaskRawInputValidationOrder` and `testGetTaskForwardsRawPathAndQueryValues`. Every other route now asserts no close handler. |
| N5 numeric statuses and untested edges | **Mostly fixed** | REST raw tests assert HTTP 400 for selected 1.0 (`Phase4RESTLongPollTest:108`, `Phase4RESTCursorTest:156`). gRPC asserts `UNIMPLEMENTED` (`Phase4GRPCLongPollTest:116`, `Phase4GRPCCursorTest:139`), and the terminal-task case asserts `FAILED_PRECONDITION` (1.1 mapping, `:172`). The rejected-executor branch and the capacity error over the wire are still untested (carried to T09 as NITs). |
| N6 misplaced Javadoc | Left alone | Pre-existing, unrelated. Accepted. |

## Corrections to my first pass

- I wrote that nothing in the SDK needed the request context. That was wrong in effect: the class-level `@Authenticated` interceptor
  on `QuarkusGrpcHandler` runs when the service method is entered, and with the context missing the call failed with gRPC `INTERNAL`
  (a `ContextNotActiveException`, as the implementer reports). My mutation check confirms the failure: removing the wrapper (reverted)
  makes `Phase4GRPCAuthenticatedLongPollTest` fail at line 86 with `StatusRuntimeException: INTERNAL: Internal error`
  (`/tmp/p4t08-review/mut3.log`). So M1 was a real defect, not just a risk, and the fix is correct.
- The first pass's "no test covers a long-poll under authentication" is now answered by that test.

## Gap the implementer left, checked by me

The implementer's note: the authenticated test covers only a poll that is already behind the current generation, and no separate test was
added for the waiting path. The concern is that the call context could be terminated once the service method returns, while a waiting
read still runs. I probed it (temporary, reverted; file SHA-1s equal the originals; `TEMP-RED` count 0):

- I added an identity read (`SecurityIdentity.getPrincipal()`) and an "after" print to the probe decorator, and a poll with
  `currentGeneration = generation + 1000` to the authenticated test, which waits for the profile's maximum (about 4 s).
- Result: before the wait `active=true principal=testuser`; after the wait `active=true principal=testuser`; the poll returned the task
  after 4067 ms. The non-owner read also saw `principal=userB`.
- So the captured request context stays valid across a real wait, and the identity is readable after it. The implementer's inference is
  right, but it is evidence by reasoning in their handoff. I recommend promoting this to a permanent case (see T09).

## Other correction checks

- **Probe decorator.** `RequestContextProbeDecorator` is a test-only `@Decorator` at priority 200 for the whole `tests/multiversion/grpc`
  module. `RequestHandler` has exactly three default methods (`onSendInput`, `onSendInputStream`, `onObserveTask`), and the probe forwards all
  three, so the decorator chain (the OpenTelemetry decorator at priority 100 sits inside it) does not skip the real handler for any method.
  `Phase3Grpc*` and `Phase4GRPC*` runners and the auth runners pass through it.
- **Shared code.** Production changes since the first pass: `QuarkusGrpcHandler` (ThreadContext) and `GrpcHandler.readTask` (cancel
  check) only. Nothing in a forbidden file changed; `git status` and `git diff --stat` still show no change to `PublicationReconciler`,
  `CommittedEventLog`, `LongPollWaiters`, `DefaultRequestHandler`, any T01-T03 class, `Phase3MutationScenarios`, `task-list.md`, the plan,
  or `docs/` outside `docs/content/dev/`. `grep -rn TEMP-RED --include=*.java` is empty.
- **Docs.** The Threads bullet now says the gRPC read keeps the CDI request context; this matches the code and the new test. The N2
  sentence matches `RestHandler.java:509-517`.

## Runs (second pass; logs `/tmp/p4t08-review/r2-run1.log` to `r2-run5.log`)

| # | Selector | Result |
|---|---|---|
| 1 | `RestHandlerTest`, `RestHandler_v0_3_Test` | 107 + 44, 0 fail, 0 skip |
| 2 | `GrpcHandlerTest`, `GrpcHandler_v0_3_Test` | **84** (one new) + 22, 0 fail, 0 skip |
| 3 | client transports and base | REST 22/13/8/29, gRPC 5/10/9/21, base 12/22/18, JSON-RPC 19/7; unchanged, 0 fail, 0 skip |
| 4 | reference and runners, plus `Phase4GRPCAuthenticatedLongPollTest` and the four auth runners | `VertxSecurityHelperDisconnectTest` 6, `A2AServerRoutesDisconnectTest` 3, `A2AServerRoutesTest` 85; REST runners 22/10/11/4 and auth 4 + 7; gRPC runners 23/10/11/4, auth 4 (**2 existing `@Disabled` skips**) + 7, `Phase4GRPCAuthenticatedLongPollTest` 1. 0 failures. |
| 5 | JSON-RPC shared fixture | `JSONRPCHandlerTest` 87 with **1 existing `@Disabled` skip**, cursor 10, long-poll 11. 0 failures. |

No Docker-dependent test is in these selectors. Counts match the implementer's report.

## Remaining NITs and recommendations for P4-T09

- Promote the waiting-path probe above to a permanent case in `Phase4GRPCAuthenticatedLongPollTest` (a poll that waits and then
  returns, or is woken by an update), so the request context across a wait is asserted rather than inferred. It needs about the profile's
  maximum wait in time, or an update from a second client to wake it.
- Still untested: the executor-rejection branch of `GrpcHandler.getTask`, `QuarkusGrpcHandler.getLongPollExecutor()` beyond the runners,
  and the capacity `InternalError` over REST and gRPC.
- Carry-overs unchanged: the positive replicated-log cursor case on REST and gRPC, the Docker multi-instance suite (executed, not
  skipped), and OpenTelemetry in `reference/rest` and `reference/grpc` (optional).
- Record in the T09 notes that the gRPC long-poll runs on the Quarkus worker pool with a propagated `ThreadContext`, and that
  `max-waiters` bounds Quarkus worker threads shared with the REST and JSON-RPC blocking routes.
