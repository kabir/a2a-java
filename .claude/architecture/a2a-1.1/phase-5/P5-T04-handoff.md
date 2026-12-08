# P5-T04 · Reference blocking capacity handoff

## Assignment identity and environment

- Repository: `a2aproject/a2a-java`
- isx instance: `p5-t04` (`ISX_CONTAINER`; template `tpl-a2a-java-3053-codex`)
- Proposed branch: `p5-t04-reference-poll-admission`
- Starting commit: `d438e72e8a218f81385407ef7d16eecfbf19f0b0`; verified at start and still HEAD.
- Initial working tree: clean.
- Protocol pin: `v1.1.0-rc` at `78e1d6a1f7f118c8e9bc830b04a8579c1119cb78`.
- Requested model settings: Luna, medium reasoning, normal speed.
- Observed serving metadata: unavailable. The available session listing did not expose model, reasoning, or speed telemetry. The requested settings are not claimed as verified; no substitution was requested or made.
- Java: Temurin OpenJDK 17.0.20.1+1.
- Maven: Apache Maven 3.10.2.
- Start: 2026-12-04 12:17:37 UTC. Assignment deadline: 2026-12-04 14:17:37 UTC.

## Implementation

`ReferenceLongPollAdmission` is a CDI singleton with a 16-worker `ThreadPoolExecutor`, `SynchronousQueue` handoff, zero queue backlog, and effective capacity `min(a2a.long-poll.max-waiters, 16)`. A permit is retained until the worker exits. The existing lower-level waiter limit remains unchanged.

The reference standalone REST and JSON-RPC routes classify validated 1.1 `GetTask` requests before admission and before task-store reads. The multiversion REST route now uses deferred request-context ownership; its JSON-RPC adapter transfers the already-deferred context and completion to the worker. Worker completion is posted to Vert.x. Context propagation covers CDI/security/tracing, and the server call context remembers cancellation if disconnect precedes waiter registration. gRPC uses the same singleton executor and translates saturation to its existing capacity `InternalError`. Other reads, non-reference waiter limits, legacy dispatch and ordinary send waiting remain on their previous paths.

The focused tests add a blocked initial-read fixture for each multiversion HTTP front door, verify invalid-input precedence and ordinary-call progress under occupancy, and check disconnect, worker-context lifetime, admission release and existing capacity errors. The common admission test fills all 16 slots and checks configured capacity reduction to one. No generated code, live-control/remote-command capacity, protocol mapping, or cluster fixture was changed.

## Finding 1 correction checkpoint · 2026-12-04 15:34 UTC

- Assignment requested: correct P5-T04 finding 1 only, using Luna, medium reasoning, normal speed. The active session cannot select Luna. The runtime identifies the agent family as GPT-6; exact serving model identifier, reasoning setting, and speed telemetry are unavailable. This is not a verified Luna session, so implementation and test commands were not started.
- Deadline remains 2026-12-04 16:43:37 UTC. Resume this correction in a session configured for the requested Luna settings; retain the three-attempt stop rule and do not commit before acceptance and explicit approval.
- Verified the assignment fingerprints against `/tmp/p5-t04-finding1.HVgq0S/diagnosis.md`: branch `p5-t04-reference-poll-admission`, base/merge-base/HEAD `d438e72e8a218f81385407ef7d16eecfbf19f0b0`, tracked diff `c401ecb48f9e98918f9a15819bb5a454e72eb1d17b34c027c25288bcd28c5923`, untracked files `d489d49908abaf8b00960825cb5da3286d8cd2ec17efb798ec077826c59d4b5d`, and candidate patch `30da75852068489512787bacdfb8e5f40a0346c53b9d9635bfa0f981b19d2600`. `git diff --check` passed.
- The preserved original review/failure evidence manifest passed. The original Surefire manifest also passed (46 entries). No code changed, no selectors ran, and no new module reports or correction failures were produced.

## Verification

Both prescribed commands were run from the reactor root. Each invocation used `timeout -k 30s 1200s` and retained its output under `/tmp/p5-t04-run/`.

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl reference/common,reference/jsonrpc,reference/rest,reference/grpc,reference/multiversion-rest,reference/multiversion-jsonrpc,server-common -am -Dtest=A2AServerRoutesDisconnectTest,VertxSecurityHelperDisconnectTest,MultiVersionRestSubscriptionRouteTest,QuarkusGrpcHandlerLongPollExecutorTest,LongPollWaitersTest,LongPollGetTaskTest,Phase5ReferenceAdmissionTest -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-run/focused-reference-final4.log
```

Result: `BUILD SUCCESS`, finished 2026-12-04 12:29:47 UTC. 64 selected test methods passed; zero failures, errors or skips.

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/jsonrpc,tests/multiversion/rest,tests/multiversion/grpc -am -Dtest=Phase4JSONRPCLongPollTest,Phase4RESTLongPollCapacityTest,Phase4GRPCLongPollCapacityTest,Phase4GRPCAuthenticatedLongPollTest,Phase5JSONRPCLongPollCapacityTest -Dsurefire.failIfNoSpecifiedTests=false verify 2>&1 | tee /tmp/p5-t04-run/focused-wire-final4.log
```

Result: `BUILD SUCCESS`, finished 2026-12-04 12:33:54 UTC. 20 selected test methods passed; zero failures, errors or skips.

Actual Surefire XML reports in the owning modules:

| Owning module | Class | Pass/fail/error/skip | Report |
| --- | --- | ---: | --- |
| `reference/common` | `Phase5ReferenceAdmissionTest` | 2/0/0/0 | `reference/common/target/surefire-reports/TEST-org.a2aproject.sdk.server.common.quarkus.Phase5ReferenceAdmissionTest.xml` |
| `reference/common` | `VertxSecurityHelperDisconnectTest` | 7/0/0/0 | `reference/common/target/surefire-reports/TEST-org.a2aproject.sdk.server.common.quarkus.VertxSecurityHelperDisconnectTest.xml` |
| `reference/rest` | `A2AServerRoutesDisconnectTest` | 3/0/0/0 | `reference/rest/target/surefire-reports/TEST-org.a2aproject.sdk.server.rest.quarkus.A2AServerRoutesDisconnectTest.xml` |
| `reference/jsonrpc` | `A2AServerRoutesDisconnectTest` | 3/0/0/0 | `reference/jsonrpc/target/surefire-reports/TEST-org.a2aproject.sdk.server.apps.quarkus.A2AServerRoutesDisconnectTest.xml` |
| `reference/grpc` | `QuarkusGrpcHandlerLongPollExecutorTest` | 1/0/0/0 | `reference/grpc/target/surefire-reports/TEST-org.a2aproject.sdk.server.grpc.quarkus.QuarkusGrpcHandlerLongPollExecutorTest.xml` |
| `reference/multiversion-rest` | `MultiVersionRestSubscriptionRouteTest` | 6/0/0/0 | `reference/multiversion-rest/target/surefire-reports/TEST-org.a2aproject.sdk.server.multiversion.rest.MultiVersionRestSubscriptionRouteTest.xml` |
| `server-common` | `LongPollWaitersTest` | 28/0/0/0 | `server-common/target/surefire-reports/TEST-org.a2aproject.sdk.server.events.LongPollWaitersTest.xml` |
| `server-common` | `LongPollGetTaskTest` | 14/0/0/0 | `server-common/target/surefire-reports/TEST-org.a2aproject.sdk.server.events.LongPollGetTaskTest.xml` |
| `tests/multiversion/jsonrpc` | `Phase4JSONRPCLongPollTest` | 11/0/0/0 | `tests/multiversion/jsonrpc/target/surefire-reports/TEST-org.a2aproject.sdk.tests.multiversion.jsonrpc.Phase4JSONRPCLongPollTest.xml` |
| `tests/multiversion/jsonrpc` | `Phase5JSONRPCLongPollCapacityTest` | 2/0/0/0 | `tests/multiversion/jsonrpc/target/surefire-reports/TEST-org.a2aproject.sdk.tests.multiversion.jsonrpc.Phase5JSONRPCLongPollCapacityTest.xml` |
| `tests/multiversion/rest` | `Phase4RESTLongPollCapacityTest` | 3/0/0/0 | `tests/multiversion/rest/target/surefire-reports/TEST-org.a2aproject.sdk.tests.multiversion.rest.Phase4RESTLongPollCapacityTest.xml` |
| `tests/multiversion/grpc` | `Phase4GRPCLongPollCapacityTest` | 1/0/0/0 | `tests/multiversion/grpc/target/surefire-reports/TEST-org.a2aproject.sdk.tests.multiversion.grpc.Phase4GRPCLongPollCapacityTest.xml` |
| `tests/multiversion/grpc` | `Phase4GRPCAuthenticatedLongPollTest` | 3/0/0/0 | `tests/multiversion/grpc/target/surefire-reports/TEST-org.a2aproject.sdk.tests.multiversion.grpc.Phase4GRPCAuthenticatedLongPollTest.xml` |

The two distinct standalone `A2AServerRoutesDisconnectTest` classes were confirmed in their respective REST and JSON-RPC module reports, not inferred from aggregate reactor output. The focused totals are 64 reference-module methods and 20 multiversion methods (84 overall), all passing.

### Trace mapping

- **A09 / L4:** `Phase4JSONRPCLongPollTest`, `LongPollGetTaskTest`, `LongPollWaitersTest`, both standalone `A2AServerRoutesDisconnectTest` classes and `VertxSecurityHelperDisconnectTest` cover guarded-read handover, cancellation, waiter registration and cleanup. `Phase5ReferenceAdmissionTest.aSharedAdmissionLaneUsesTheSmallerConfiguredAndLaneLimitAndReleasesAfterExit` fills all 16 permits, proves refusal at capacity and release after worker exit; `configuredWaiterLimitCanLowerTheSixteenSlotLane` checks the smaller configured cap.
- **L9 capacity slice:** `Phase4RESTLongPollCapacityTest.blockedInitialReadUsesTheLaneAndDisconnectBeforeRegistrationPreservesWorkerContext` and `Phase5JSONRPCLongPollCapacityTest.blockedInitialReadRefusesWithinCapacityAndDisconnectCancelsBeforeWaiterRegistration` block initial authority reads, check occupied-lane refusal, progress an ordinary read, disconnect before waiter registration, validate request context through worker exit, and verify admission/waiter cleanup. `negativeGenerationKeepsInvalidParamsPrecedenceEvenWhenLaneIsOccupied` checks JSON-RPC invalid-parameter precedence. `restAndJsonRpcFrontDoorsShareTheSameProcessAdmissionLane` holds REST's initial read and proves JSON-RPC is refused by the same one-slot CDI lane while ordinary REST progresses. `Phase4GRPCLongPollCapacityTest` and `Phase4GRPCAuthenticatedLongPollTest` cover admission/refusal and release for gRPC, including authenticated calls.
- **A11 and A13:** this assignment only provides poll-capacity evidence for those rows. It does not close live-input behavior or multi-instance authority/topology evidence.

## Failure and retry history

All attempts were bounded and their logs are retained in `/tmp/p5-t04-run/`. No same-defect sequence reached the three-substantive-attempt diagnosis threshold.

1. `focused-reference.log` failed four common-module assertions: the tests assumed worker release was synchronous, expected deferred context state to disappear before response completion, and counted both the test-installed and replayed disconnect callbacks. The tests were corrected to await worker exit/context lifecycle and isolate callback replay.
2. `focused-reference-retry.log` failed two REST disconnect assertions because direct route unit invocation has no deferred context wrapper, so its close watcher must use the legacy unary watcher. `watchUnaryRequestDisconnect` now chooses the watcher according to context ownership.
3. `focused-reference-final1.log` passed the then-current reference set. It predates the later JSON-RPC prepare/dispatch change and was not treated as final evidence.
4. `focused-wire.log` had seven JSON-RPC failures: the worker repeated `preflight`, conflicting with the already attached effective Agent Card; this also prevented the blocked-read barrier from being reached. Prepared query parameters now carry validated tenant/card state into the worker without a second preflight.
5. `focused-reference-final2.log` stopped at compile time because `@Nullable` was placed before a fully qualified type. Importing `TaskQueryParams` fixed the declaration.
6. `focused-reference-final3.log` passed after the JSON-RPC prepared-query correction.
7. `focused-wire-final.log` had one incorrect test expectation: a string for an int64 field is rejected during JSON decoding as JSON-RPC Invalid Request (`-32600`), before method parameter validation. The precedence test now uses numeric `-1` and expects Invalid Params.
8. `focused-wire-final2.log` passed the then-current selected JSON-RPC, REST and gRPC suites.
9. `focused-reference-final4.log` passed after strengthening the common admission barrier to fill all 16 production slots.
10. `focused-wire-final3.log` had one mixed-route test failure: the new combined REST/JSON-RPC test app initially advertised only REST, so a JSON-RPC 1.1 request was rejected by the existing interface validator before admission. The test profile now selects a test-only card producer advertising both registered HTTP bindings; no production version exposure was broadened.
11. `focused-wire-final4.log` passed the final JSON-RPC, mixed REST/JSON-RPC, REST and gRPC suites.

## Deviations and remaining evidence

- The changed production call sites use the same CDI `@Singleton` admission bean, and the shared bean is tested at its full 16-slot limit. A mixed REST/JSON-RPC multiversion app verifies both HTTP front doors share one configured slot. gRPC uses the same singleton and has its own authenticated/capacity integration tests; a simultaneous three-binding saturation test was not added.
- Live processing saturation and packaged mixed-topology saturation are later **T06/T10** evidence, as scoped by the assignment. No multi-node or packaged topology is claimed here.
- The commands select focused tests only; this is not a full `mvn clean install`, a complete Phase 5 acceptance claim, or protocol certification.
- `git diff --check` passes. No commit was made. Stop here for independent review; commit remains subject to separate acceptance and explicit instruction.

## Finding 1 correction · continuation · 2026-12-04 15:45 UTC

The earlier 15:34 checkpoint saying implementation had not started is historical and superseded. The user clarified that this active session is using Luna and directed continuation. Settings are recorded separately: **requested** implementation model Luna, medium reasoning, normal speed; **observed telemetry** for exact serving identifier, reasoning and speed remains unavailable. The user directly confirmed Luna; this is not independent runtime telemetry. No Astra, delegation or model switch was used. Work began at 15:34 UTC and finished its final selector at 15:43:43 UTC, before the original 16:43:37 UTC correction deadline. The branch, base, merge-base and HEAD remain the assignment values above.

### Correction

The reference gRPC GetTask lease interceptor is now registered per service and implements `Prioritized` at MAX−49, between duplicated Vert.x context (MAX−5) and Quarkus request context (MAX−50). The terminal-delivery interceptor is per service at MAX−59, behind blocking replay (MAX−60) and ahead of security (MAX−100). Ownership is limited to the guarded reference GetTask service descriptor and the newly created Arc state. The listener preserves that same state through callbacks; terminal destruction waits until delegated `onCancel`/`onComplete` delivery and all accepted worker references finish.

The SDK half-close worker handoff and poll-lane handoff each retain the state before submission and release after invocation/context restoration. Capture, context installation and submission failures roll references back. Start gates prevent invocation after terminal delivery wins. The poll handoff fails visibly if a guarded wire call has no lease owner. Cleanup is synchronized and exactly once. The admission lane remains `min(configured waiter limit, 16)` with zero backlog. Existing auth, validated admission, ordinary requests and legacy dispatch remain covered by the focused selectors.

The original failing cancellation regression remains in `Phase5GRPCAuthenticatedCancellationTest`. It now has deterministic barriers after terminal delivery and at worker unwind, and captures Arc state identity, a request marker and authenticated principal on both sides of the held read. Added cases hold the worker tail through successful close, cancel before half-close, and refuse a second call while the one-slot lane is occupied. These check no early cleanup, no post-cancel read, and one context/permit cleanup. Direct executor tests cover context capture and context installation failures.

### Correction runs and module-owned reports

Commands followed the diagnosis selectors, sequentially, with `-B -ntp -Dmaven.test.failure.ignore=false`, `-Dsurefire.failIfNoSpecifiedTests=false`, socket-enabled gRPC/HTTP integration workspace and finite `timeout -k 30s 1200s` limits. Full output logs are retained under `/tmp/p5-t04-run/`.

| Run | Result | Actual selected reports by owning module |
| --- | --- | --- |
| `finding1-grpc-cancel-r4.log`, exact `Phase5GRPCAuthenticatedCancellationTest` selector | BUILD SUCCESS; 4/0/0/0 | `tests/multiversion/grpc`: 4 passed |
| `finding1-grpc-auth-legacy.log`, exact auth/legacy selector | BUILD SUCCESS; 19 total, 0 failed, 0 errors, 4 skipped | `tests/multiversion/grpc`: `Phase4GRPCLongPollTest` 11/0/0/0; `MultiVersionGrpcWithAuthTest` 4/0/0/2; `MultiVersion_v0_3_GrpcWithAuthTest` 4/0/0/2 |
| `finding1-focused-reference-r2.log` | BUILD SUCCESS; 69 passed, no failures/errors/skips | `reference/common`: admission 2, disconnect 10; `reference/jsonrpc`: disconnect 3; `reference/rest`: disconnect 3; `reference/grpc`: executor 3; `reference/multiversion-rest`: subscriptions 6; `server-common`: GetTask 14, waiters 28 |
| `finding1-focused-wire.log` | BUILD SUCCESS; 24 passed, no failures/errors/skips | `tests/multiversion/jsonrpc`: Phase 4 11, Phase 5 2; `tests/multiversion/rest`: Phase 4 3; `tests/multiversion/grpc`: Phase 4 authenticated 3, Phase 4 capacity 1, Phase 5 cancellation 4 |

Current module-owned Surefire XML reports for these selected classes were archived in `/tmp/p5-t04-run/finding1-module-reports/` with `SHA256SUMS`; the pass/fail/error/skip values above were read from those XML files and cross-checked against invocation logs. The auth and legacy skips are the two pre-existing disabled methods (`testGetAgentCardIsPublic` and `testBasicAuthWorksViaHttp`) in each auth suite. No selected run had an assertion failure or test error in its final invocation. An intentional simulated context-installation exception is printed by the passing executor cleanup fixture while its worker unwinds.

### Failed attempts and preservation

- `finding1-grpc-cancel-r1.log` stopped at compile time: annotation arguments referred to same-class priority fields. Replaced those annotation values with the numeric priorities.
- `finding1-grpc-cancel-r2.log` stopped at test compilation: `@Nullable` annotated a qualified nested ContextState type. Imported `ContextState` and used the simple type name.
- `finding1-grpc-cancel-r3.log` ran four tests but all four errored because the fixture's request-scoped probe also ran during unrelated task creation/persistence reads without a request context. Narrowed it to the selected snapshot barrier, preserving the failing cancellation assertion.
- `finding1-focused-reference.log` stopped at test compilation because Mockito is not a dependency of `reference/grpc`; replaced the mock with a JDK proxy. `finding1-focused-reference-r2.log` passed.
- `finding1-grpc-cancel-r4.log` passed all four regression cases. The final reference and wire selectors also passed as reported above. These were compile/fixture corrections with progress; no same-defect sequence reached the three-substantive-attempt diagnosis threshold.

The preserved original review and diagnosis files, original failure logs, and candidate correction patch remain under `/tmp/p5-t04-finding1.HVgq0S/` and `/tmp/p5-t04-run/`; the diagnosis's `original-evidence.sha256` entries for the original patch, review, logs and records still verify. The old `original-surefire.sha256` manifest is preserved unchanged, but its report hashes no longer verify because Maven's correction runs replaced/removed those generated report files. The original failure evidence remains in its preserved logs and review; do not treat the current Surefire XML as the original baseline. The prior HTTP and validation corrections remain in this full candidate diff.

### Remaining gaps and disposition

Separate-server gRPC cancellation/auth ordering remains unverified; the tests exercise the integrated Vert.x server only. The full reactor, packaged topology, three-binding simultaneous saturation, and later T06/T10 evidence were not run or claimed. Recheck the priority ordering if upgrading Quarkus from 3.40.1.2. No commit was made. Stop for independent re-review; commit only after acceptance and explicit approval.

## Five-finding correction attempt · stop checkpoint · 2026-12-04 16:12 UTC

The user assigned correction of all five findings on `p5-t04-reference-poll-admission`, base/HEAD `d438e72e8a218f81385407ef7d16eecfbf19f0b0`, using Luna, medium reasoning, normal speed, with the existing 16:43:37 UTC deadline. The user directly confirmed Luna in the session; exact serving model, reasoning and speed telemetry are unavailable. No Astra, delegation or commit was used. Start fingerprints supplied by the user were tracked `7048367fee4acf0413f16468ff2903a2dabbe5a746192bc4164209d8591023a6` and untracked manifest `933812596f40b66ac7428b4d176e67a96f2ab5e0eec3648ed57b416ed7cd179f`; the start-time untracked aggregate was not recomputed before editing.

### Work completed before the stop checkpoint

- gRPC terminal ownership was moved inside Quarkus blocking replay, with a distinct early-cancel signal gating invocation. The test terminal barrier is also inside replay. The installed-runtime priority probe reported `Duplicated=MAX−6 → Owner=MAX−49 → Arc=MAX−50 → EarlyCancellation=MAX−59 → Replay=MAX−60 → TerminalOwnership=MAX−61 → TestTerminalProbe=MAX−62 → SdkOffload=0`.
- Both accepted gRPC handoffs now have deterministic pre-worker barriers and cancellation tests. Context installation/restoration failures are caught outside contextual wrappers; poll failures complete a connected call with one terminal internal response and release retained ownership and admission.
- HTTP wrapper setup now installs/reconciles response close and end state before dispatch, suppresses writes after response close/end, and catches contextual handoff failures outside the wrapper. The REST malformed-history response preserves `bad historyLength`.
- Both multiversion HTTP fixtures use request-scoped call evidence and assert one initial authority read for the blocked call; REST also checks the mixed REST/JSON-RPC shared lane.
- The multiversion JSON-RPC route now preinstalls the lifecycle before its blocking handler and calls `ctx.next()` after registration.

### Verified commands and results

The focused reference selector, including the REST parser regression class, passed:

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl reference/common,reference/jsonrpc,reference/rest,reference/grpc,reference/multiversion-rest,reference/multiversion-jsonrpc,transport/rest,server-common -am -Dtest=A2AServerRoutesDisconnectTest,VertxSecurityHelperDisconnectTest,MultiVersionRestSubscriptionRouteTest,QuarkusGrpcHandlerLongPollExecutorTest,LongPollWaitersTest,LongPollGetTaskTest,Phase5ReferenceAdmissionTest,RestHandlerTest -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-run/finding-review-correction-reference-r3.log
```

Result: `BUILD SUCCESS`, 180 selected tests passed, zero failures/errors/skips. Owning-module reports: `reference/common` admission 2 and disconnect 12; `reference/jsonrpc` disconnect 3; `reference/rest` disconnect 3; `reference/grpc` executor 3; `reference/multiversion-rest` subscriptions 6; `server-common` GetTask 14 and waiters 28; `transport/rest` RestHandler 109. The multiversion JSON-RPC route change compiled in the later targeted run, but its wire disconnect assertion remains failing below.

The gRPC cancellation selector passed:

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am -Dtest=Phase5GRPCAuthenticatedCancellationTest -Dsurefire.failIfNoSpecifiedTests=false verify 2>&1 | tee /tmp/p5-t04-run/finding-review-correction-grpc-cancel-r2.log
```

Result: `BUILD SUCCESS`, `Phase5GRPCAuthenticatedCancellationTest` 8/0/0/0. The exact auth/legacy selector was not run before the required stop checkpoint.

The exact multiversion wire selector was run twice. `finding-review-correction-wire-r1.log` failed with 9 errors in JSON-RPC Phase 4 and 2 errors in JSON-RPC Phase 5 because the fixture accessed request scope outside an active request context; guards were added. `finding-review-correction-wire-r2.log` passed all 11 JSON-RPC Phase 4 tests but failed one of two JSON-RPC Phase 5 tests because the request-specific close signal remained unset. Targeted reruns `finding-review-correction-jsonrpc-targeted-r1.log` and `...-r3.log` reproduced the close assertion (2 tests, 1 failure, 0 errors, 0 skips). The intervening `...-r2.log` command was terminated after it stalled in the next test's `Client.sendMessage` following the failed assertion; it produced no Maven summary. No wire-selector invocation finished successfully after the findings correction.

Exact wire command:

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/jsonrpc,tests/multiversion/rest,tests/multiversion/grpc -am -Dtest=Phase4JSONRPCLongPollTest,Phase4RESTLongPollCapacityTest,Phase4GRPCLongPollCapacityTest,Phase4GRPCAuthenticatedLongPollTest,Phase5JSONRPCLongPollCapacityTest -Dsurefire.failIfNoSpecifiedTests=false verify 2>&1 | tee /tmp/p5-t04-run/finding-review-correction-wire-r2.log
```

The auth/legacy selector still required is:

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am -Dtest=Phase4GRPCLongPollTest,MultiVersionGrpcWithAuthTest,MultiVersion_v0_3_GrpcWithAuthTest -Dsurefire.failIfNoSpecifiedTests=false verify
```

### Stop reason and handoff

Three substantive HTTP close-evidence correction attempts (worker-entry handler reassertion, pre-dispatch lifecycle installation, and the route continuation correction) did not resolve the same assertion: `this request's retained request-scoped evidence records its response close` expected true, got false. The three-attempt limit is reached. Stop implementation and retries here; the next session needs the required focused diagnosis checkpoint before another fix attempt. The candidate is not ready for independent re-review.

HTTP capacity, ordinary-call, legacy, REST malformed-history and shared-cap checks remain represented in source/tests, but the full exact wire/auth selector set is incomplete. The full reactor and packaged topology were not run. No commit was made. Correction deadline remains 16:43:37 UTC.

## Bounded Terra HTTP recovery · 2026-12-04

**Status: implemented provisionally; TCP verification and independent re-review outstanding.** Requested `gpt-6.1-terra`, medium reasoning, normal speed for implementation. The current Codex session's turn-context metadata reports `model=gpt-6.1-terra` and `effort=medium`; speed is not exposed. No delegation, Astra, commit, import or automatic advance. Session started 16:24:14 UTC with the still-active 16:43:37 UTC correction deadline; this assignment did not reset it. At entry the branch, HEAD and all three requested hashes matched. Previous reports were archived before overwriting runs under `/tmp/p5-t04-terra-recovery/`; earlier logs and patches remain intact.

The two HTTP request fixtures now retain a worker-resolved concrete close probe, the actual call's cancellation state, its own read/destruction counters, and its marker before signaling the read barrier. Test-only HTTP handler decorators capture the exact `ServerCallContext` without changing production callback registration; they forward the interface's default companion methods. A test-only registration probe wraps the existing registry map under its lock to count even transient registration attempts for the task; the JSON-RPC suite includes a live-waiter positive control. Cleanup releases the barrier and waits for worker/permit cleanup even after an assertion fails. Standalone JSON-RPC lifecycle handlers now call `ctx.next()` at both root and tenant sites; `Phase5StandaloneJSONRPCDispatchTest` exercises both GetTask routes with the multiversion dispatcher excluded. The multiversion callback registration and existing gRPC correction were not changed in this recovery. A common unit test checks that completion after disconnect does not write a response.

### Execution and evidence

- Socket diagnostic: Python `socket.socket()` itself fails `PermissionError: [Errno 1] Operation not permitted`. The exact Sol JSON-RPC cancellation selector was attempted first as specified, but Maven could not write its home-directory lock. A copy of the existing Maven cache was placed in `/tmp/p5-t04-terra-recovery/maven-repository`; an offline retry with that cache compiled the target and failed during Quarkus startup with `java.net.SocketException: Operation not permitted`. Owning XML: `tests/multiversion/jsonrpc/target/surefire-reports/TEST-org.a2aproject.sdk.tests.multiversion.jsonrpc.Phase5JSONRPCLongPollCapacityTest.xml`, 1 test, 1 error, 0 skips. Logs: `jsonrpc-targeted.log`, `jsonrpc-targeted-offline.log` in the recovery directory.
- First focused reference attempt failed at Mockito dynamic agent attachment (server-common 42 tests, 41 errors); its reports were saved in `after-first-runs-reports.tar.gz`. Preloading the existing Byte Buddy agent fixed attachment but the ordinary Quarkus gRPC fixture then failed on socket creation (3 tests, 1 error, 2 skips; saved in `after-agent-run-reports.tar.gz`). With the startup agent and `-Dquarkus.http.host-enabled=false`, the focused selector reached all owning modules: **175 passed, zero skips** in server-common (GetTask 14, waiters 28), reference/common (admission 2, disconnect 13), reference/jsonrpc (3), reference/grpc (3), transport/rest (109), reference/rest (3). Its six `MultiVersionRestSubscriptionRouteTest` cases each errored on socket creation; the overall command failed, not passed. Their actual XML and the successful owning reports were inspected and saved in `after-no-socket-run-reports.tar.gz`. `tests/server-common` explicitly skips its own tests. Logs: `focused-reference.log`, `focused-reference-agent.log`, `focused-reference-no-socket.log`.
- `http-test-compile-final.log`: offline `test-compile` succeeded for both multiversion HTTP modules and dependencies; no tests executed.
- A fresh copy of the prior diagnostic harness, using final compiled candidate classes and synthetic Netty `channelInactive`, passed the JSON-RPC blocked-read check: actual same-call close and `ServerCallContext` cancellation while the worker and permit were held, one read, zero registrations, no outbound response, one destruction and permit count returned to zero. A positive control observed one actual waiter registration, and separate root and `/v1` runs reached the standalone handler and authority read. Each embedded run was 1/0/0/0. Evidence is under `/tmp/p5-t04-terra-recovery/embedded/embedded-{recovery-final,positive-control,standalone-root-final,standalone-tenant-final}.log`. These are **not TCP wire evidence**; REST's updated fixture has only been compiled. A live socket run must still check all required assertions and the standalone response bodies.
- `git diff --check` passed. No new report is used to claim a previous candidate's historical result; historical reports were preserved in the original and copied archives. The six reference subscription failures and targeted socket failure remain gaps, not successes.

### Host verification still required

Run on a socket-capable host using the same candidate and preserve each existing owning-module Surefire/Failsafe report before it is overwritten. These commands use 20-minute per-command limits; a developer must ensure they also fit the assignment's remaining authorization. The first command includes the positive-control and standalone regressions; the exact cancellation method is separately selected.

```bash
timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/jsonrpc -am '-Dtest=Phase5JSONRPCLongPollCapacityTest#blockedInitialReadRefusesWithinCapacityAndDisconnectCancelsBeforeWaiterRegistration' -Dsurefire.failIfNoSpecifiedTests=false test

timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/jsonrpc -am -Dtest=Phase5StandaloneJSONRPCDispatchTest,Phase5JSONRPCLongPollCapacityTest -Dsurefire.failIfNoSpecifiedTests=false test

timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl reference/common,reference/jsonrpc,reference/rest,reference/grpc,reference/multiversion-rest,reference/multiversion-jsonrpc,transport/rest,server-common -am -Dtest=A2AServerRoutesDisconnectTest,VertxSecurityHelperDisconnectTest,MultiVersionRestSubscriptionRouteTest,QuarkusGrpcHandlerLongPollExecutorTest,LongPollWaitersTest,LongPollGetTaskTest,Phase5ReferenceAdmissionTest,RestHandlerTest -Dsurefire.failIfNoSpecifiedTests=false test

timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/jsonrpc,tests/multiversion/rest,tests/multiversion/grpc -am -Dtest=Phase4JSONRPCLongPollTest,Phase4RESTLongPollCapacityTest,Phase4GRPCLongPollCapacityTest,Phase4GRPCAuthenticatedLongPollTest,Phase5JSONRPCLongPollCapacityTest,Phase5GRPCAuthenticatedCancellationTest -Dsurefire.failIfNoSpecifiedTests=false verify

timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am -Dtest=Phase4GRPCLongPollTest,MultiVersionGrpcWithAuthTest,MultiVersion_v0_3_GrpcWithAuthTest -Dsurefire.failIfNoSpecifiedTests=false verify
```

Inspect the owning XML reports, actual executed counts and skips for each command. Earlier auth/legacy reports had four disabled methods; do not assume the new run's skips match. Also inspect the cumulative probe's positive control and per-call no-late-write evidence; the embedded probe alone does not prove live TCP cancellation. Stop for independent Sol re-review; acceptance, full reactor and packaged topology remain open.

## Host verification and independent review handoff · 2026-12-07

The user resumed this correction and set a fresh two-hour bound at 11:03:14 UTC; this continuation's deadline is 13:03:14 UTC. Requested task settings remain Luna, medium reasoning, normal speed. Runtime model/effort/speed telemetry for this verification continuation is unavailable; the user had confirmed Luna earlier. The prior bounded implementation recovery records Terra as its requested setting. No Astra, delegation or commit was used. The run-limit applies per command; all Maven commands below used `timeout -k 30s 1200s`.

The local TCP bind check succeeded. The first live wire rerun then failed all three multiversion REST capacity tests because the newly added response-lifecycle route handler did not call `ctx.next()`, leaving the following blocking handler uninvoked. A focused diagnostic showed the first poll future was still pending when the waiter barrier timed out. Added `ctx.next()` after lifecycle installation in `MultiVersionRestRoutes`; removed the temporary diagnostic assertion text. The REST class and full wire/cancellation selector pass on the resulting source. This is a focused correction with a distinct diagnosed cause, not a retry of the previous JSON-RPC close-evidence failure.

### Final host selectors

The following final-state selectors all completed successfully with failure-ignore disabled:

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/jsonrpc -am '-Dtest=Phase5JSONRPCLongPollCapacityTest#blockedInitialReadRefusesWithinCapacityAndDisconnectCancelsBeforeWaiterRegistration' -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-terra-recovery/jsonrpc-targeted-20261207.log
```

Result: `BUILD SUCCESS`, 1/0/0/0.

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/jsonrpc -am -Dtest=Phase5StandaloneJSONRPCDispatchTest,Phase5JSONRPCLongPollCapacityTest -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-terra-recovery/jsonrpc-standalone-capacity-20261207.log
```

Result: `BUILD SUCCESS`, 5/0/0/0 (`Phase5JSONRPCLongPollCapacityTest` 3 and `Phase5StandaloneJSONRPCDispatchTest` 2).

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/rest -am -Dtest=Phase4RESTLongPollCapacityTest -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-terra-recovery/rest-capacity-after-next-20261207.log
```

Result: `BUILD SUCCESS`, `Phase4RESTLongPollCapacityTest` 3/0/0/0.

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl reference/common,reference/jsonrpc,reference/rest,reference/grpc,reference/multiversion-rest,reference/multiversion-jsonrpc,transport/rest,server-common -am -Dtest=A2AServerRoutesDisconnectTest,VertxSecurityHelperDisconnectTest,MultiVersionRestSubscriptionRouteTest,QuarkusGrpcHandlerLongPollExecutorTest,LongPollWaitersTest,LongPollGetTaskTest,Phase5ReferenceAdmissionTest,RestHandlerTest -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-terra-recovery/focused-reference-final-20261207.log
```

Result: `BUILD SUCCESS`, 181 selected tests, zero failures/errors/skips. Module-owned reports: `reference/common` admission 2 and disconnect 13; `reference/jsonrpc` disconnect 3; `reference/rest` disconnect 3; `reference/grpc` executor 3; `reference/multiversion-rest` subscription 6; `server-common` GetTask 14 and waiters 28; `transport/rest` RestHandler 109.

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/jsonrpc,tests/multiversion/rest,tests/multiversion/grpc -am -Dtest=Phase4JSONRPCLongPollTest,Phase4RESTLongPollCapacityTest,Phase4GRPCLongPollCapacityTest,Phase4GRPCAuthenticatedLongPollTest,Phase5JSONRPCLongPollCapacityTest,Phase5GRPCAuthenticatedCancellationTest -Dsurefire.failIfNoSpecifiedTests=false verify 2>&1 | tee /tmp/p5-t04-terra-recovery/focused-wire-cancel-after-next-20261207.log
```

Result: `BUILD SUCCESS`, 29 selected tests, zero failures/errors/skips: `tests/multiversion/jsonrpc` Phase 4 11 and Phase 5 3; REST Phase 4 3; gRPC Phase 4 authenticated 3 and capacity 1, Phase 5 cancellation 8.

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am -Dtest=Phase5GRPCAuthenticatedCancellationTest -Dsurefire.failIfNoSpecifiedTests=false verify 2>&1 | tee /tmp/p5-t04-terra-recovery/grpc-cancellation-final-20261207.log
```

Result: `BUILD SUCCESS`, 8/0/0/0.

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am -Dtest=Phase4GRPCLongPollTest,MultiVersionGrpcWithAuthTest,MultiVersion_v0_3_GrpcWithAuthTest -Dsurefire.failIfNoSpecifiedTests=false verify 2>&1 | tee /tmp/p5-t04-terra-recovery/grpc-auth-legacy-20261207.log
```

Result: `BUILD SUCCESS`, 19 tests, zero failures/errors, 4 skips: `Phase4GRPCLongPollTest` 11/0/0/0; `MultiVersionGrpcWithAuthTest` 4/0/0/2; `MultiVersion_v0_3_GrpcWithAuthTest` 4/0/0/2. The skips are the pre-existing disabled `testGetAgentCardIsPublic` and `testBasicAuthWorksViaHttp` methods in each auth suite. Dependency-module test execution is explicitly skipped by the focused Surefire selectors; no skipped dependency tests are counted as selected passes.

The failed pre-fix wire log remains `/tmp/p5-t04-terra-recovery/focused-wire-cancel-20261207.log` (JSON-RPC 14 passed; all 3 REST capacity tests failed before dispatch; gRPC module was skipped after REST failure). The focused diagnostic log `/tmp/p5-t04-terra-recovery/rest-capacity-diagnostic-20261207.log` failed 1/0/0/0 with `request=still pending`, which led to the missing route continuation. These failures are retained; the post-fix runs above are the final selected reports. Historical socket-restricted failures from the earlier recovery remain in their original logs/archives and were not reclassified.

### Disposition

Five findings are implemented in the current candidate. The gRPC terminal priority probe and handoff/cancellation tests, both HTTP call-specific disconnect/registration checks, connected-call error completion and retained cleanup, REST malformed-history detail, shared admission, ordinary behavior and legacy selector all have focused evidence above. `git diff --check HEAD` and current tracked/untracked/complete-patch fingerprints are recorded in `/tmp/p5-t04-terra-recovery/final-fingerprints-20261207.txt`; the complete patch is `/tmp/p5-t04-terra-recovery/final-candidate-20261207.patch`.

No full reactor, packaged topology, simultaneous three-binding saturation, or separate-server gRPC ordering run is claimed. Keep the accepted pinned RC scope. Stop here for independent Sol re-review; do not commit. The review assignment remains separate, and the two-hour correction deadline was 13:03:14 UTC.

## Static re-review correction continuation · 2026-12-07

This assignment started at 11:23:39 UTC with a two-hour deadline of 13:23:39 UTC. Requested settings are Luna, medium reasoning, normal speed. Runtime serving metadata is not available in this session, so observed model/effort/speed remain unverified. No Astra, delegation, or commit. The task-list edit was already present when this assignment began and is intentionally left for developer disposition.

Before editing, the candidate matched `/tmp/p5-t04-sol-dec07-static.N67b8Z/review.md`: branch `p5-t04-reference-poll-admission`, HEAD and merge-base `d438e72e8a218f81385407ef7d16eecfbf19f0b0`, tracked diff SHA-256 `4a1311f7371ceddc6dea1bdfbebce4cb8c536da4ce7782ee16d0a9095b3bed1b`, and untracked manifest SHA-256 `755246bbf392740a9b5214d29e6ce6d67f89a96d054623e162e5771fa9581844`. The four new findings are standalone REST route continuation/TCP coverage; deferred JSON-RPC serialization fallback and cleanup; gRPC replay-held cancellation plus leased ManagedExecutor install/restore failures; and awaiting permit release in the executor regression. All previously accepted fixes and evidence remain in place.


### Static re-review correction · final checkpoint · 2026-12-07 11:39 UTC

Requested settings remain Luna, medium reasoning, normal speed. Runtime model/effort/speed metadata is unavailable, so these are requested settings only. No Astra, delegation, or commit was used. This continuation began at 11:23:39 UTC with a 13:23:39 UTC backstop. The pre-existing task-list edit was not changed.

The four requested corrections are present in the candidate: standalone REST route continuation with ordinary and guarded GetTask exercised over live TCP; deferred JSON-RPC serialization fallback returning the same request id as InternalError and ending the request; gRPC terminal ownership and test barrier inside blocking replay while early cancellation remains distinct; and managed-context install/restoration failure tests on a retained leased call. The flaky executor test awaits admission reaching zero. Shared admission, ordinary/legacy behavior, existing malformed REST history detail, and accepted RC scope remain in the candidate.

The focused connected JSON-RPC serialization regression passes after the response handler was changed to count an actual parsed HTTP response head. Its assertions cover status 200, matching request id, JSON-RPC InternalError, exactly one response head, exactly one request-context destruction, and permit count returning to zero. The standalone REST TCP regression passes for both ordinary and guarded GetTask.

### Final-state selectors and owning reports

All Maven commands used `timeout -k 30s 1200s`, `-B -ntp`, and `-Dmaven.test.failure.ignore=false`.

| Selector | Result and owning reports |
| --- | --- |
| Focused reference | BUILD SUCCESS, 184 tests, 0 failures/errors/skips. `reference/common`: admission 2, disconnect 14; `reference/jsonrpc` routes 3; `reference/rest` routes 3; `reference/grpc` executor 5; `reference/multiversion-rest` subscriptions 6; `server-common` GetTask 14 and waiters 28; `transport/rest` RestHandler 109. |
| Standalone REST TCP | BUILD SUCCESS, `reference/rest/Only11RestPackagingTest`: 1/0/0/0. This sends ordinary and guarded GetTask to the live v1.1 REST server. |
| Deferred JSON-RPC serialization | BUILD SUCCESS, `tests/multiversion/jsonrpc/Phase5JSONRPCLongPollCapacityTest`: 1/0/0/0. |
| Combined wire selector | BUILD FAILURE in `tests/multiversion/jsonrpc`; 15 tests ran, 2 failed, 0 errors/skips. `Phase4JSONRPCLongPollTest`: 11 run, 1 failed; `Phase5JSONRPCLongPollCapacityTest`: 4 run, 1 failed. Maven skipped the REST and gRPC selected modules after the JSON-RPC failure. |
| Standalone REST capacity | BUILD FAILURE in `tests/multiversion/rest`; `Phase4RESTLongPollCapacityTest`: 3 run, 1 failed, 0 errors/skips. |
| gRPC cancellation | BUILD SUCCESS, `tests/multiversion/grpc/Phase5GRPCAuthenticatedCancellationTest`: 8/0/0/0. |
| gRPC auth/legacy | BUILD SUCCESS, 19 total: `Phase4GRPCLongPollTest` 11/0/0/0; each auth suite 4 run, 0 failed/errors, 2 skipped. The four skips are the existing disabled `testGetAgentCardIsPublic` and `testBasicAuthWorksViaHttp` in each auth class. |

The current combined wire run failed because call-specific HTTP disconnect evidence was not observed in both JSON-RPC and REST blocked-initial-read cases. In the JSON-RPC suite the existing cancellation test also did not release the waiter after cancellation. Three focused attempts on the JSON-RPC close observation did not resolve it: the combined wire selector, the isolated call-specific disconnect test, and that isolated test with a temporary connection-level close listener. The extra listener was removed. This meets the three-attempt diagnosis checkpoint; no further changes or retries were made for that defect. The separate REST run confirms the same close-evidence problem on the other multiversion binding. Earlier Dec 7 combined wire passes in the prior handoff are historical; the current reruns supersede them for this candidate.

### Exact commands and logs

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl reference/grpc -am -Dtest=QuarkusGrpcHandlerLongPollExecutorTest -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-static-correction/executor-managed-20261207-r3.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl reference/rest -am '-Dtest=Only11RestPackagingTest#testStandaloneOrdinaryAndGuardedGetTaskRoutesOverTcp' -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-static-correction/standalone-rest-tcp-20261207-r3.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/jsonrpc -am '-Dtest=Phase5JSONRPCLongPollCapacityTest#deferredSerializationFailureReturnsOneErrorAndCleansUpContextAndPermit' -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-static-correction/jsonrpc-deferred-serialization-20261207-r3.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl reference/common,reference/jsonrpc,reference/rest,reference/grpc,reference/multiversion-rest,reference/multiversion-jsonrpc,transport/rest,server-common -am -Dtest=A2AServerRoutesDisconnectTest,VertxSecurityHelperDisconnectTest,MultiVersionRestSubscriptionRouteTest,QuarkusGrpcHandlerLongPollExecutorTest,LongPollWaitersTest,LongPollGetTaskTest,Phase5ReferenceAdmissionTest,RestHandlerTest -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-static-correction/focused-reference-final-20261207.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/jsonrpc,tests/multiversion/rest,tests/multiversion/grpc -am -Dtest=Phase4JSONRPCLongPollTest,Phase4RESTLongPollCapacityTest,Phase4GRPCLongPollCapacityTest,Phase4GRPCAuthenticatedLongPollTest,Phase5JSONRPCLongPollCapacityTest,Phase5GRPCAuthenticatedCancellationTest -Dsurefire.failIfNoSpecifiedTests=false verify 2>&1 | tee /tmp/p5-t04-static-correction/focused-wire-final-20261207.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am -Dtest=Phase5GRPCAuthenticatedCancellationTest -Dsurefire.failIfNoSpecifiedTests=false verify 2>&1 | tee /tmp/p5-t04-static-correction/grpc-cancellation-final-20261207.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am -Dtest=Phase4GRPCLongPollTest,MultiVersionGrpcWithAuthTest,MultiVersion_v0_3_GrpcWithAuthTest -Dsurefire.failIfNoSpecifiedTests=false verify 2>&1 | tee /tmp/p5-t04-static-correction/grpc-auth-legacy-final-20261207.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/rest -am -Dtest=Phase4RESTLongPollCapacityTest -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-static-correction/rest-capacity-final-20261207.log
```

The initial JSON-RPC serialization test compilation failed on a missing fixture `Task` import and an invalid `HttpRequest.timeout` call (`jsonrpc-deferred-serialization-20261207.log`). Both were corrected; the final selector above passes. The earlier wrong-profile standalone TCP attempt returned v1.0-only 400 and is retained in the command history; the corrected `Only11RestPackagingTest` v1.1 run passes. A prior REST capacity attempt also failed its waiter timing assertion; the current independent REST rerun instead exposes the same missing per-call close observation.

`git diff --check HEAD` passed. No full reactor, packaged topology, three-binding saturation, remote-command capacity, cluster, or separate-server gRPC test is claimed. Keep the pinned RC scope. This checkpoint is not ready for independent acceptance review: the final wire selector and its standalone REST check fail on HTTP disconnect evidence. Resume with focused diagnosis of the Vert.x per-request close signal, then rerun the combined wire selector. The task-list edit remains for developer disposition.

## HTTP disconnect diagnosis correction · final checkpoint · 2026-12-07 12:07 UTC

Requested settings for this implementation continuation: Luna, medium reasoning, normal speed. Serving model, reasoning and speed telemetry were unavailable. The reviewer diagnosis in `P5-T04-http-disconnect-diagnosis.md` identified Vert.x 4.5.35's abort callback order (`end` before `close`, with `ended() == false`) and the retained CDI client proxy as the HTTP disconnect blockers. Both are corrected in `VertxSecurityHelper`: handlers classify notifications using current `closed()`/`ended()` state, preserve true response completion, and capture the concrete request-scoped call evidence while the request context is active.

The deterministic helper regression holds an accepted worker lease across abort-time end and close notifications. It observes one cancellation, one disconnect, retained context until the worker exits, no worker body entry after disconnect, and exactly-once destruction. The true-end regression observes no disconnect and one cleanup. Both multiversion HTTP disconnect paths now pass their focused and combined TCP selectors, with request-specific evidence and cancellation checked before barrier release. The prior four P5-T04 fixes and accepted pinned RC scope remain in place. `task-list.md` was left as found for developer disposition.

### Current-candidate verification

All Maven commands below used `timeout -k 30s 1200s`, `-B -ntp`, and `-Dmaven.test.failure.ignore=false`.

| Selector | Result and owning reports |
| --- | --- |
| HTTP lifecycle helper | 15 passed, zero failures/errors/skips; `reference/common/target/surefire-reports/TEST-org.a2aproject.sdk.server.common.quarkus.VertxSecurityHelperDisconnectTest.xml` |
| Focused JSON-RPC | 2 passed, zero failures/errors/skips; `tests/multiversion/jsonrpc/target/surefire-reports`, one selected method in each Phase 4 and Phase 5 class |
| Focused REST | 1 passed, zero failures/errors/skips; `tests/multiversion/rest/target/surefire-reports/TEST-org.a2aproject.sdk.tests.multiversion.rest.Phase4RESTLongPollCapacityTest.xml` |
| Focused reference | 185 passed, zero failures/errors/skips: server-common GetTask 14 + waiters 28; reference/common admission 2 + disconnect 15; JSON-RPC routes 3; REST routes 3; gRPC executor 5; multiversion REST subscriptions 6; REST handler 109. Owning reports are in each module's `target/surefire-reports`. |
| Combined wire | 30 passed, zero failures/errors/skips: JSON-RPC 11 + 4; REST 3; gRPC 1 + 3 + 8. Owning reports are in the three `tests/multiversion/*/target/surefire-reports` directories. |
| gRPC cancellation | 8 passed, zero failures/errors/skips; `tests/multiversion/grpc/target/surefire-reports/TEST-org.a2aproject.sdk.tests.multiversion.grpc.Phase5GRPCAuthenticatedCancellationTest.xml` |
| gRPC auth/legacy | 19 run, zero failures/errors, 4 skips: Phase 4 gRPC long poll 11 passed; each auth suite 4 run, 2 skipped. Owning reports are in `tests/multiversion/grpc/target/surefire-reports`. |
| Standalone REST TCP | 1 passed, zero failures/errors/skips; `reference/rest/target/surefire-reports/TEST-org.a2aproject.sdk.server.rest.quarkus.Only11RestPackagingTest.xml`; covers ordinary and guarded GetTask on the standalone v1.1 server. |

The four auth-suite skips are the pre-existing disabled `testGetAgentCardIsPublic` and `testBasicAuthWorksViaHttp` cases in both current and v0.3 auth classes. No new failures or skips occurred. The previous HTTP disconnect failures remain in the earlier logs and are superseded by these final passing results. `git diff --check HEAD` passes. The full reactor and packaged topology were not run. No commit was made. Stop here for independent re-review.

### Exact commands and logs

```bash
set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -Dsurefire.failIfNoSpecifiedTests=false -pl reference/common -am -Dtest=VertxSecurityHelperDisconnectTest test 2>&1 | tee /tmp/p5-t04-static-correction/diagnosis-helper-20261207-r1.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -Dsurefire.failIfNoSpecifiedTests=false -pl tests/multiversion/jsonrpc -am '-Dtest=Phase4JSONRPCLongPollTest#cancellingOrClosingThePollObservationReleasesTheWaiterWellBeforeTheMaximumWait,Phase5JSONRPCLongPollCapacityTest#blockedInitialReadRefusesWithinCapacityAndDisconnectCancelsBeforeWaiterRegistration' test 2>&1 | tee /tmp/p5-t04-static-correction/diagnosis-jsonrpc-20261207-r1.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -Dsurefire.failIfNoSpecifiedTests=false -pl tests/multiversion/rest -am '-Dtest=Phase4RESTLongPollCapacityTest#blockedInitialReadUsesTheLaneAndDisconnectBeforeRegistrationPreservesWorkerContext' test 2>&1 | tee /tmp/p5-t04-static-correction/diagnosis-rest-20261207-r1.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -Dsurefire.failIfNoSpecifiedTests=false -pl tests/multiversion/jsonrpc,tests/multiversion/rest,tests/multiversion/grpc -am -Dtest=Phase4JSONRPCLongPollTest,Phase4RESTLongPollCapacityTest,Phase4GRPCLongPollCapacityTest,Phase4GRPCAuthenticatedLongPollTest,Phase5JSONRPCLongPollCapacityTest,Phase5GRPCAuthenticatedCancellationTest verify 2>&1 | tee /tmp/p5-t04-static-correction/diagnosis-wire-20261207-r1.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl reference/common,reference/jsonrpc,reference/rest,reference/grpc,reference/multiversion-rest,reference/multiversion-jsonrpc,transport/rest,server-common -am -Dtest=A2AServerRoutesDisconnectTest,VertxSecurityHelperDisconnectTest,MultiVersionRestSubscriptionRouteTest,QuarkusGrpcHandlerLongPollExecutorTest,LongPollWaitersTest,LongPollGetTaskTest,Phase5ReferenceAdmissionTest,RestHandlerTest -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-static-correction/focused-reference-after-http-disconnect-20261207.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/jsonrpc,tests/multiversion/rest,tests/multiversion/grpc -am -Dtest=Phase4JSONRPCLongPollTest,Phase4RESTLongPollCapacityTest,Phase4GRPCLongPollCapacityTest,Phase4GRPCAuthenticatedLongPollTest,Phase5JSONRPCLongPollCapacityTest,Phase5GRPCAuthenticatedCancellationTest -Dsurefire.failIfNoSpecifiedTests=false verify 2>&1 | tee /tmp/p5-t04-static-correction/diagnosis-wire-20261207-r1.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am -Dtest=Phase5GRPCAuthenticatedCancellationTest -Dsurefire.failIfNoSpecifiedTests=false verify 2>&1 | tee /tmp/p5-t04-static-correction/grpc-cancellation-after-http-disconnect-20261207.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am -Dtest=Phase4GRPCLongPollTest,MultiVersionGrpcWithAuthTest,MultiVersion_v0_3_GrpcWithAuthTest -Dsurefire.failIfNoSpecifiedTests=false verify 2>&1 | tee /tmp/p5-t04-static-correction/grpc-auth-legacy-after-http-disconnect-20261207.log

set -o pipefail; timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl reference/rest -am '-Dtest=Only11RestPackagingTest#testStandaloneOrdinaryAndGuardedGetTaskRoutesOverTcp' -Dsurefire.failIfNoSpecifiedTests=false test 2>&1 | tee /tmp/p5-t04-static-correction/standalone-rest-tcp-after-http-disconnect-20261207.log
```

## gRPC findings 1 and 3 correction · 2026-12-08

The assignment began at 10:35:48 UTC with a 12:35:48 UTC backstop. Requested settings were GPT-6.2-Sol, medium reasoning, normal speed for the one-time implementation exception. The local turn metadata recorded `gpt-6.2-sol` and `medium` and omitted speed and service tier. Serving telemetry was unavailable.

The work used the `p5-t04` isx instance and a detached worktree pinned to `d438e72e8a218f81385407ef7d16eecfbf19f0b0`. Before editing, the applied review candidate matched both recorded SHA-256 fingerprints.

| Input | SHA-256 |
| --- | --- |
| Tracked binary diff | `74e8b870c825fa7cb5317ee78bb6075b5702d35bf856f83e91325f99c881420d` |
| Sorted untracked manifest | `af830fd14f06e4b5e924704ce64f4dad5f47249ec57219e022e0c5e1e9de5cdf` |
| Complete reviewed patch | `a9c6eaca58e7b23e2689bb4f91270221dc22743778ec3c6829ddeb8f2bad57e0` |

### Changes and regression evidence

- `BlockingOffloadInterceptor` bridges the managed invocation result through JDK `CompletableFuture.allOf`. A plain completion on the existing raw worker pool handles failure and releases the lease after SmallRye has returned from context restoration. The invocation still runs on the configured managed executor. `QuarkusGrpcHandlerLongPollExecutorTest` adapts the reviewer's SmallRye 2.3.0 provider and uses an Arc snapshot from a leased GetTask call. Installation failure produces a single `INTERNAL` close and destroys the lease after terminal delivery. The restoration cases hold the provider in restoration through terminal delivery, then observe destruction with the provider context inactive. Both cases see exactly one install and exactly one restore.
- `GrpcWorkerHandoffObserver` signals a skipped SDK invocation after the gate has declined it, its context has been restored, and its worker reference has been released. `Phase5GRPCHandoffBarrier` and `Phase5GRPCAuthenticatedCancellationTest` keep terminal replay held until that signal and assert the absence of an authority read. The cancellation test failed at the signal when the early-cancellation clause was temporarily bypassed. The gate source was restored byte for byte before the final selectors.
- The correction diff is limited to those five gRPC files and this handoff entry. The reviewed HTTP and admission changes are preserved byte for byte. The REST fixture issue in finding 2 remains open for a separate assignment.

### Exact verification commands

These commands ran from `/tmp/p5-t04-grpc-handoff.cZXP35/worktree`. Logs and archived owning-module Surefire reports are in its parent directory.

```bash
timeout -k 5s 60s bash ../reviewer-probe.sh ../reviewer-probe.log

timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl reference/grpc -am -Dtest=QuarkusGrpcHandlerLongPollExecutorTest -Dsurefire.failIfNoSpecifiedTests=false test > ../reference-red.log 2>&1
timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl reference/grpc -am -Dtest=QuarkusGrpcHandlerLongPollExecutorTest -Dsurefire.failIfNoSpecifiedTests=false test > ../reference.log 2>&1

# The control script temporarily bypasses the early-cancellation clause and restores the file on exit.
bash ../cancellation-negative-control.sh
timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am '-Dtest=Phase5GRPCAuthenticatedCancellationTest#cancellationAfterAcceptedSdkHandoffStopsBeforeGetTaskRuns' -Dsurefire.failIfNoSpecifiedTests=false verify > ../cancellation-negative-control.log 2>&1

# The following three Maven commands ran sequentially via bash ../run-final.sh.
timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am -Dtest=Phase5GRPCAuthenticatedCancellationTest -Dsurefire.failIfNoSpecifiedTests=false verify > ../cancellation.log 2>&1
timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am -Dtest=Phase4GRPCLongPollTest,MultiVersionGrpcWithAuthTest,MultiVersion_v0_3_GrpcWithAuthTest -Dsurefire.failIfNoSpecifiedTests=false verify > ../auth-legacy.log 2>&1
timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -pl tests/multiversion/grpc -am -Dtest=Phase4GRPCLongPollCapacityTest,Phase4GRPCAuthenticatedLongPollTest -Dsurefire.failIfNoSpecifiedTests=false verify > ../capacity.log 2>&1

bash ../fingerprint.sh > ../fingerprints.txt
```

| Run | Owning module | Suite counts (run / failed / errors / skipped) |
| --- | --- | --- |
| Reference regression on reviewed production code | `reference/grpc` | `QuarkusGrpcHandlerLongPollExecutorTest` 6 / 3 / 0 / 0 |
| Reference after correction | `reference/grpc` | `QuarkusGrpcHandlerLongPollExecutorTest` 6 / 0 / 0 / 0 |
| Cancellation negative control | `tests/multiversion/grpc` | One method from `Phase5GRPCAuthenticatedCancellationTest` 1 / 1 / 0 / 0 |
| Cancellation after correction | `tests/multiversion/grpc` | `Phase5GRPCAuthenticatedCancellationTest` 8 / 0 / 0 / 0 |
| Auth/legacy | `tests/multiversion/grpc` | `Phase4GRPCLongPollTest` 11 / 0 / 0 / 0. `MultiVersionGrpcWithAuthTest` and `MultiVersion_v0_3_GrpcWithAuthTest` each 4 / 0 / 0 / 2. |
| gRPC capacity | `tests/multiversion/grpc` | `Phase4GRPCLongPollCapacityTest` 1 / 0 / 0 / 0 and `Phase4GRPCAuthenticatedLongPollTest` 3 / 0 / 0 / 0 |

The independent probe reproduced two installations and a skipped cleanup on install failure. On success it observed cleanup during a second install, with one restoration before cleanup and two afterward. The reference baseline reproduced a missing `INTERNAL` close and cleanup under active context in both restoration cases. The negative control reproduced the cancellation assertion failure. The four final skips are the existing disabled `testGetAgentCardIsPublic` and `testBasicAuthWorksViaHttp` in both auth suites. A shell precheck attempted to use unavailable `cmp` before starting the final runs. SHA-256 verification confirmed the restored bytes before Maven executed. The expected failures did not trigger the three-attempt Sol diagnosis checkpoint.

`fingerprints.txt` records the new tracked, untracked, complete and correction-only hashes. `complete.patch` applies to the base. `correction.patch` applies to the reviewed candidate. Both reconstruct the same tree. The worktree remains uncommitted and awaits separate independent review. Full-reactor, HTTP and separate-server gRPC runs were outside this focused verification.
