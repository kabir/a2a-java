# P3-T19 final full review 4 (session `p3-t19-full-review4`): gRPC production end-to-end mutation slice

Legend: **PROVEN** = my own run, probe or mutation in a scratch worktree. **HYPOTHESIS** = inferred from code reading, not executed.

## Decision

**Accepted within scope.** I found no High or Medium defect and no missing acceptance evidence that would justify holding the slice.

- T19 plan text and the T17 shared contract are satisfied for gRPC through the public `Client`, the SDK-owned managed channel, the real Quarkus gRPC server, core and store (PROVEN: 7b, 7e).
- Every behaviour change I mutated (21 mutants plus one probe, listed below) is caught by a test, except two shared-core choices that the handoff already records as unpinned limits (L1/D15 and D14 F3). For L1 I showed that an end-to-end test does catch it.
- The shared-core change is correct and minimal at its own boundary and does not break the documented queue lifecycle.
- The evidence quoted in `decisions-T19.md`, the handoff and `progress-T19.md` is truthful. Every number I re-ran matched. One progress sentence is stale (finding F6, Info).
- All earlier review findings (the 6 in `P3-T19-review.md`, the 2 open ones in `rereview`, the 6 in `final-review`, the cancel diagnosis, the 7 in `cancel-review`, `cancel-rereview`) are resolved or honestly recorded. Details in "Earlier findings".

The remaining items (F1 to F5) are Low or Info, none requires a change before integration. They are optional hardening, listed with concrete repros.

## Provenance

| Item | Value |
|---|---|
| Session | `p3-t19-full-review4`, fresh context, continued after two context checkpoints and one interrupted tool call |
| Start | 2026-11-27 13:27:00 UTC (container clock) |
| Final write | 2026-11-27 14:06 UTC (container clock). About 40 minutes of the two-hour backstop (deadline 15:27 UTC, never reset) |
| Requested model | Bob's configured model, no alias or Astra selected by me |
| Observed model | Not observable from inside the session. I make no identity claim. Astra was not used |
| Workspace | `/home/agentuser/a2a-java`, branch `work/p3-t19`. Checked-out HEAD `8600cd663` (adds only the review brief on top of docs `1d505a7fd` and code `970fea85d`). Base `827102e1f` |
| Main tree | No source or test file modified. This file is the only file I wrote there. No push. No shared status file edited. Nothing under `/tmp/p3-t19-logs`, `/tmp/p3-t19-cancelrev`, `/tmp/p3-t19-rereview2` touched |
| Scratch | `/tmp/p3-t19-full4/wt` (clean candidate, all plan runs and verifies), `/tmp/p3-t19-full4/wtm` (mutation scratch, restored by copy after each mutant, `git status` clean after every run, `dirty-after-restore=0` for all), private repo `/tmp/p3-t19-full4/m2` (copy of `/tmp/p3-t19-m2`). Logs `7a` to `7g.log`, `mut-*.log`, `mut-summary.txt`, scripts `mut.sh`, `mutv.sh`, `chain1-5.sh` |
| Housekeeping | A stale 0-byte `.git/worktrees/wtm/index.lock` from my own cancelled tool call was removed. Nothing else in git changed |
| Maven rules | `-B -ntp`, `-Dmaven.repo.local=/tmp/p3-t19-full4/m2`, always `-am`, one Maven job at a time, `timeout 1200`, background jobs via `setsid nohup` |
| Order | Own findings first (diff, code, runs, mutations). Then `decisions-T19.md`, handoff, `progress-T19.md`, then all six earlier reviews and the cancel diagnosis |

## Scope read

`AGENTS.md`; `acceptance.md` run limits; `implementation-plan.md` T17 shared contract and T19 (lines 1112-1260); `handoffs/P3-T19.md`; `decisions-T19.md` D1-D15; `progress-T19.md`; `.claude/architecture/EVENTQUEUE.md` and the queue lifecycle notes; the earlier reviews `P3-T19-review.md`, `P3-T19-rereview.md`, `P3-T19-final-review.md`, `P3-T19-cancel-diagnosis.md`, `P3-T19-cancel-review.md`, `P3-T19-cancel-rereview.md`.

Diff `827102e1f..HEAD` excluding `.claude`: 15 files, +1909/-50. Production: `GrpcHandler` (+71 net), `GrpcTransport` (+25), `EventConsumer` (+7), `DefaultRequestHandler` (+1). The rest is tests. Production code read in full around the hunks: `GrpcHandler`, `GrpcTransport`, `EventStreamObserver`, `EventConsumer`, `EventQueue` (MainQueue/ChildQueue close paths), `InMemoryQueueManager.createOrTap`, `ReplicatedQueueManager.createOrTap`, `DefaultRequestHandler` (`onSubscribeToTask`, `onSendInputStream`, the send-stream wrapper), `ServerCallContext`, `SseResponseWriter`, `JSONRPCTransport.observe` (parity). Tests read: `GrpcHandlerTest`, `GrpcTransportTest`, `Phase3ClientGenerationTest`, `Phase3GrpcPublicClientTest`, `EventConsumerTest`, `DefaultRequestHandlerTest`, `Phase3GrpcMutationTest`, `Phase3GrpcNoUserArtifactsTest`, its profile, `Phase3GrpcTestProfile`, `Public03ClientSupport`.

## Answers to the questions

### Q1. Plan and T17 shared contract through real public clients (PROVEN)

Satisfied. Required items and where they are shown:

- **All 22 `Phase3MutationScenarios` scenarios run over gRPC.** `Phase3GrpcMutationTest` ran 23 tests, 0 failures, 0 skips (22 shared scenarios plus `closingAPublicSubscriptionReleasesTheServerChildQueue`). No T19 file has `@Disabled` or an assumption that skips. Runs 7b and 7e.
- **Shared T17 fixtures unchanged.** `git diff --name-only 827102e1f HEAD -- tests/server-common` is empty. Only five files under `tests/multiversion/grpc` were added.
- **Public clients, owned channel, real server.** `Phase3GrpcPublicClientTest` (22) and the multiversion test use the public `Client`; the SDK owns the managed channel; the server is the Quarkus gRPC reference server with the real core and store.
- **Observer cancellation.** Server: `GrpcHandlerTest.clientCancelHandlerCancelsTheUpstreamWhetherItRunsAfterOrBeforeTheSubscription` (:561-572) and `aClientCancelThatArrivedBeforeTheCancelHandlerWasRegisteredStillCancelsTheUpstream` (:611). Client: `Phase3ClientGenerationTest` held-open cancel and owner-close tests, `Phase3GrpcPublicClientTest` live-uncertain cancel.
- **Queue cleanup.** `Phase3GrpcMutationTest.closingAPublicSubscriptionReleasesTheServerChildQueue` (:260 asserts the child queue count drops), `EventConsumerTest.cancelledConsumerClosesItsChildQueue` (:397), `DefaultRequestHandlerTest.cancellingASubscribeToTaskStreamReleasesItsChildQueue` (:2088), plus the shared direct-Message cleanup scenarios.
- **Exactly-one completion.** Server: `GrpcHandlerTest.streamErrorTerminatesTheCallExactlyOnce` (:367). Client: the terminal counters in `Phase3ClientGenerationTest`.
- **Typed mismatch.** `taskGenerationMismatchIsTypedErrorInfoForUnaryAndStreaming` (handler, :320) and the shared scenarios.
- **Items without direct evidence** (both Info, F5 and F7): no test asserts `isShutdown()`/`isTerminated()` of the SDK-owned channel after `observe` and `close()`. The indirect evidence is: the server sees the disconnect in `closingAPublicSubscriptionReleasesTheServerChildQueue`; my probe (observe on an already-closed `GrpcTransport` ends non-COMPLETED and sends no request) and the Phase 1 `GrpcOwned*Test` classes cover the lifecycle. Second, JSON-RPC, REST SSE and compat-0.3 disconnect cleanup are not exercised end to end.

### Q2. `GrpcHandler` (PROVEN by mutation, each killed)

| Item | Where | Mutant and killing test |
|---|---|---|
| Removed selected-1.1 send guards | unary `GrpcHandler.java:233-246`, streaming `:468-480` | m13 (artifacts guard back on streaming) killed by `selected11StreamingArtifactsAndGuardsReachCompanionStreamBoundary:151`. m14 (timeline guard back on unary) killed by `selected11UnaryTimelineOptionReachesCompanionBoundary:172`. m15 (`ifGenerationMatch` guard back on streaming) killed by two tests: `taskGenerationMismatchIsTypedErrorInfoForUnaryAndStreaming:320` and the streaming boundary test |
| `timelineLength` rule `!= V1_1` | `:798-800` | m8 (`== V1_0`) killed by `unspecifiedVersionStillRejectsTimelineOnQueries:407` |
| `currentGeneration` gate | `:806-812` | m6 killed by `getTaskCurrentGenerationIsRejectedBeforeTheCoreAndNegativeIsInvalid:293` |
| Cursor gate | `:509-514` | m10 killed by `selected11CursorIsRejectedBeforeCustomHandler:435` |
| Delivery-version gate | `:776` and callers | m12 killed by `selected11DeliveryVersionIsRejectedBeforeCustomHandler:197` |
| Explicit 1.0 rejects advanced input, unary AND streaming | `:240-242`, `:477-479` | m9 (both removed) and m11 (streaming only) killed by `explicit10AdvancedInputIsRejectedBeforeLegacyDispatch` at :226 (unary) and :227 (streaming) |
| Stream `onError` terminates once | `:675` (`completed.set(true)`) | m7 (back to `completeStream()`) killed by `streamErrorTerminatesTheCallExactlyOnce:367` |
| Cancel handler registered | `:592` | m1 killed by `clientCancelHandlerCancelsTheUpstream...:561` |
| `isCancelled()` replay | `:595` | m2 killed only by `aClientCancelThatArrivedBefore...:611` |
| Lazy upstream gate | `onSubscribe` | m5 killed by both cancel tests |
| Upstream `cancel()` | cancel body | m4 killed (`:572`) |
| Event-consumer callback in the handler | `:586` | m3 **survives** in `GrpcHandlerTest` (77/77). Killed by the e2e test (e1, below). See F1 |

Code facts (code reading plus the grpc-stub 1.81.0 class files I extracted to `jx/`): `setOnCancelHandler` is called synchronously inside the service method (`:592`); the stub forbids registration after the method returns, and an `onNext` after a cancel only stops throwing `CANCELLED` once a handler is set. The kept `Context` listener (`:623`) is idempotent with the new handler, because the callback and `cancel()` are idempotent. The offloading interceptor argument from `cancel-review` F1 (cancel before registration is lost) is real and is closed by the replay at `:595` (m2).

### Q3. `GrpcTransport.observe` (PROVEN by runs and mutations, plus code reading)

`GrpcTransport.java:271-287`. It requires `protocolVersion == "1.1"` (selected 1.0 throws `UnsupportedOperationException`, callback-only subscription stays), rejects `lastSeenGeneration != null` (including 0) before any I/O, and builds the request with the resolved tenant. It runs the interceptors (`applyInterceptors(SUBSCRIBE_TO_TASK_METHOD ...)`), then uses `createAsyncStubWithMetadata` (`:843-846`), so context headers and interceptor headers are attached, and then the shared `startObservation` (`:431-454`) that cancels the observer on `close()`. It mirrors `JSONRPCTransport.observe`.

- g1 (observe always throws) killed by `ordinarySubscribeToTaskUsesObserveSoAnUnknownVariantKeepsTheViewFromAdvancing:238`. This closes the review-1 F1 / rereview-1 F1 discriminator gap.
- f5a (observe uses the plain `asyncStub`, so metadata attach is dropped) killed by `GrpcTransportTest.observeAttachesContextAndInterceptorHeadersToTheRequestMetadata:244` (21 tests, 1 failure). This closes the review F5 partial item.
- Owned-channel close: `close()` cancels held observations and then shuts the owned channel (Phase 1 owned-channel tests and `closingTheOwningTransportCancelsAHeldObservation`). My probe showed `observe` on a closed transport fails with no request reaching the peer. There is no direct `isShutdown` assertion (F5).

### Q4. Shared-core change (PROVEN by runs and mutants; code reading for the rest)

The change is `EventConsumer.java:114` (cancelled branch, `queue.close(true)` after `tube.complete()`), the matching interrupt branch `:149`, and `DefaultRequestHandler.java:1646` (`context.setEventConsumerCancelCallback(consumer::cancel)` in `onSubscribeToTask`; the send path at `:1344` already had it).

- **It only ever closes a child.** `InMemoryQueueManager.createOrTap` ends with `main.tap()` and the comment "Always return ChildQueue" (`:132`). `ReplicatedQueueManager.createOrTap` (`:157-158`) delegates to it. So `close(true)` never closes the `MainQueue` or a sibling child.
- **Lifecycle.** `MainQueue.childClosing` (`EventQueue.java:928-946`) removes the child from `children` first, regardless of `immediate`, and keeps the main queue open for a non-finalized task. So the agent keeps publishing to the main bus, other subscribers continue, and a later resubscribe taps a fresh child. This also means the earlier reviewers' concern that a graceful `close()` could leave the child as a delivery target is overstated (HYPOTHESIS from code reading; s3 shows nothing pins the choice, F2).
- **Visibility.** `ServerCallContext.eventConsumerCancelCallback` is volatile.
- **All transports.** `SseResponseWriter` (JSON-RPC, REST and the compat-0.3 HTTP routes) calls the callback and then `subscription.cancel()`. For send streams the wrapper already did `queue.close(true)` (`DefaultRequestHandler.java:1400`), so the new close is idempotent there. For `subscribeToTask` it is a new release path, so it also fixes the SSE subscribe leak by inference (HYPOTHESIS, no e2e disconnect test on those transports, F7). The artifact-only `onSendInputStream` branch has no consumer, so the callback is a no-op there.
- **Mutants.** s1 (remove `queue.close(true)`) killed by `EventConsumerTest.cancelledConsumerClosesItsChildQueue:397` and by the `DefaultRequestHandlerTest` test. s2 (remove the callback registration) killed by `DefaultRequestHandlerTest...:2088`. s3 (`close(true)` to `close()`) survives 96/96 (F2).
- **Recorded limits D14/D15 are honest and non-blocking.** F1 to F4 below restate them with my own evidence, nothing was worse than described.
- **Replicated queue manager and JPA extras with the change:** see run 7f/7g. They pass.

### Q5. Exclusions and overlap (PROVEN/code)

No duplex or live code, the cursor is always rejected (client before any I/O, server `UnsupportedOperationError` at `GrpcHandler.java:512-514`), `currentGeneration` is rejected (`:810`). Shared T17 fixtures are untouched (empty diff above). T18-D6 (commit `7c2081f67`) is not present in this repo, so I cannot inspect the overlap directly. The T19 hunks in shared core are 7 lines in `EventConsumer` and 1 line in `DefaultRequestHandler`, which I judge a low textual conflict risk (HYPOTHESIS). The semantic interaction with T18's HTTP cancel handling must be re-checked by the coordinator after integration, which the handoff already requests.

### Q6. Test quality (PROVEN)

I found no weakened acceptance, no skipped required test and no vacuous assertion in the new tests. `Phase3GrpcMutationTest` uses T17's sleeps only (unchanged); the new e2e test and the cancel tests use bounded polling with explicit timeouts (the 300 ms negative wait in the public client test is deliberate and documented). 21 mutants run: 19 killed by the test named for the behaviour, 2 survive as recorded (m3 in the unit test only, s3), and e1 kills m3 end to end. Mutation table is in the evidence section.

### Q7. Re-runs (PROVEN, exact commands in the evidence table)

7a, 7b, 7c and 7d all passed as stated in the brief. 7e (broader verify over gRPC, JSON-RPC and REST reference modules plus the multiversion tests and compat modules) passed with BUILD SUCCESS. 7f (JPA extras) passed. 7g (replicated queue manager) result is in the table.

### Q8. Retained limits (all consistent with the handoff, none worse than described)

N9 belongs to T20. The Android SSE intermittent failure is deferred (I did not see it in 7e or 7f). Finite filtered demand is not on the wire (T17 F5, `observeUnderFiniteDemand` at core level, stated in the test comment). D14/D15 limits are F1 to F4 and F7 below.

## Earlier findings (all re-checked)

| Review | Finding | Status | My evidence |
|---|---|---|---|
| `review` F1 observe not discriminated | Resolved | g1 killed (`...UnknownVariantKeepsTheViewFromAdvancing:238`) |
| `review` F2 long stamps | Resolved | tests at `GrpcHandlerTest:345`, `Phase3GrpcPublicClientTest:159`, `Phase3ClientGenerationTest:164`; they ran green in 7a and 7c |
| `review` F3 double terminate | Resolved | m7 killed |
| `review` F4 timeline on V0_3 | Resolved | m8 killed. The difference from `JSONRPCHandler` is accepted in the rereview |
| `review` F5 observe in operations tests | Resolved | f5a killed (`GrpcTransportTest:244`) |
| `review` F6 / `final-review` F5 finite demand | Recorded T17 limit | decisions D11 |
| `final-review` F1 no server cancel test | Resolved | m1, m2, m4, m5, e1, s1, s2 |
| `final-review` F2 `currentGeneration` gate | Resolved | m6 killed |
| `final-review` F3 possible cancel non-propagation | Resolved by the diagnosis and the fix | handler cancel handler plus e1 e2e (child count falls) |
| `final-review` F4 streaming raw malformed final | Recorded (unary only, matches the T17 JSON-RPC analogue) | decisions D-note |
| `cancel-review` F1 cancel before registration lost | Resolved | m2 killed by the dedicated test |
| `cancel-review` F2 `tube.complete()` before close | Recorded | F3 here |
| `cancel-review` F3 `close(true)` unpinned | Recorded | s3 survives, F2 here |
| `cancel-review` F4 inline cancel and JPA | Recorded HYPOTHESIS | F4 here |
| `cancel-review` F5 to F7 | Info, recorded | F6 pre-existing limits unchanged; F7 flake not seen in my runs (7d 1050/1050) |
| `cancel-rereview` | Consistent with my runs | none contradicted |

## Findings

All are Low or Info. None blocks acceptance.

| # | Severity | Label | Finding | Repro / evidence | Suggested follow-up |
|---|---|---|---|---|---|
| F1 | Low | PROVEN (recorded L1/D15) | `GrpcHandlerTest` does not pin `context.invokeEventConsumerCancelCallback()` in the cancel handler. | m3: delete the call at `GrpcHandler.java:586`, `GrpcHandlerTest` stays 77/77. The e2e test kills it: e1, `Phase3GrpcMutationTest...closingAPublicSubscriptionReleasesTheServerChildQueue:260`, `count=1`, the only failing test of 23. | Optional: a handler test with a `ServerCallContext` mock verifying the callback ran. The e2e pin already exists, so the gap is only in speed of feedback |
| F2 | Low | PROVEN (recorded D14 F3) | `queue.close(true)` versus `close()` is not pinned. | s3: change to `close()` in `EventConsumer.java:114`, 96/96 pass (`EventConsumerTest`, `DefaultRequestHandlerTest`). By `childClosing` (`EventQueue.java:928-946`) the child leaves `children` either way, so the practical difference is clearing pending events (HYPOTHESIS). | Optional: assert a pending event is cleared or `isAwaitingFinalEvent()` is false after cancel |
| F3 | Low | PROVEN as ordering, reachability HYPOTHESIS (recorded D14 F2) | `tube.complete()` runs before `queue.close(true)` in `EventConsumer` (`:110` then `:114`; interrupt branch `:149`). A throwing downstream `onComplete` would skip the close. | Reachability is low: both transports cancel the subscription right after the callback, and a cancelled tube ignores `complete()`. gRPC `onCompleted` after a cancel does not throw once a cancel handler is set. | Optional: `try/finally` or close first |
| F4 | Low | HYPOTHESIS (recorded D14 F4) | The cancel handler runs inline on the gRPC callback thread. For `sendStreamingMessage` this reaches the wrapper's `queue.close(true)` (`DefaultRequestHandler.java:1400`), then `isTaskFinalized`, which for the JPA store is `@Transactional`. On Quarkus this callback may be an event loop thread. | Not measured. 7f (JPA extras) passes, but no test makes a real client disconnect over the JPA store. `SseResponseWriter` has the same pattern, so this is not new | Optional: dispatch via `getExecutor()` if a blocked-thread warning is ever observed |
| F5 | Info | PROVEN gap | No T19 test asserts `isShutdown()`/`isTerminated()` of the SDK-owned channel after `observe` or `close()`. The plan names "queue/channel cleanup". | `grep` of the five new gRPC test files for `isShutdown`/`isTerminated`: none. Indirect evidence in Q1 | Optional: one controlled-peer assertion |
| F6 | Info | PROVEN | `progress-T19.md:54` still says "No mutation probes on the new production lines beyond the RED run", which is stale against the handoff's mutation list. The progress evidence table has no post-D12 rows (they are in the handoff). | Read of `progress-T19.md` and `handoffs/P3-T19.md` | Documentation only |
| F7 | Info | PROVEN gap, recorded | JSON-RPC, REST SSE and compat-0.3 HTTP disconnect cleanup, and the replicated queue manager in a real disconnect, are not covered by an end-to-end test with the new close. | The new `close(true)` on those routes is reached through `SseResponseWriter`; only the shared unit tests and the gRPC e2e test pin it | T18 integration check |

## Evidence

### Runs (all `mvn -B -ntp -Dmaven.repo.local=/tmp/p3-t19-full4/m2`, in `/tmp/p3-t19-full4/wt`, clean candidate)

| Run | Command | Result |
|---|---|---|
| 7a plan check 1 | `-pl transport/grpc,client/transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test` | BUILD SUCCESS. `GrpcHandlerTest` 77, `GrpcErrorMapperTest` 10, grpc `Phase2PublicClientTest` 5, grpc `Phase3ClientGenerationTest` 10, plus 19 and 7 JSON-RPC namesakes via `-am`. 0 failures, 0 skips |
| 7b plan check 2 | `-pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest -Dsurefire.failIfNoSpecifiedTests=false verify` | BUILD SUCCESS. 23/23, 0 skips, 56 s |
| 7c | `-pl client/base -am -Dtest=Phase3GrpcPublicClientTest,ExistingOrdinaryEntryPointReductionTest -Dsurefire.failIfNoSpecifiedTests=false test` | BUILD SUCCESS. 22 and 31, 0 failures, 0 skips |
| 7d | `-pl server-common -am test` | BUILD SUCCESS. server-common 1050, 0 failures, 0 skips (`EventConsumerTest` 22, `DefaultRequestHandlerTest` 74). Upstream: common 19, spec 171, jsonrpc-common 114, spec-grpc 186, http-client 188, http-client-vertx 91 (3 pre-existing skips), client SPI 48, client jsonrpc 98 |
| 7e broader verify | `-pl reference/grpc,tests/multiversion/grpc,tests/multiversion/jsonrpc,reference/jsonrpc,reference/rest -am verify` (13:44 to 13:53, 40 modules) | BUILD SUCCESS, 0 failures, 0 errors. `Phase3GrpcMutationTest` 23, `Phase3GrpcNoUserArtifactsTest` 4, `Phase3JSONRPCMutationTest` 22, all with 0 skips. See the skip list below |
| 7f extras | `-pl extras/queue-manager-replicated,extras/task-store-database-jpa -am verify` (13:55 to 13:59) | BUILD SUCCESS. JPA task store 106 (0 skips; the MySQL and Postgres container tests ran), JPA push-notification store 38 (1 skip), reference JSON-RPC pass. The queue-manager-replicated entry resolved only to its parent POM (0 tests), so I ran its submodules separately in 7g |
| 7g replicated queue manager | `-pl extras/queue-manager-replicated/core,extras/queue-manager-replicated/tests-single-instance -am verify` | BUILD SUCCESS (14:04). `-am` re-ran the whole chain, including the JPA task store, again. Replicated core: `CommittedReplicationTest` 31, `EventSerializationTest` 9, `ReplicatedQueueManagerTest` 18, 0 skips. `ReactiveMessagingReplicationStrategyTest` 7, 0 skips. Single-instance: `KafkaReplicationIntegrationTest` 4 (real Kafka container, 13.95 s) and `ReplicatedQueueManagerTest` 1, 0 skips. Skips in this run are only the already-listed pre-existing ones (`VertxA2AHttpClientSSETest` 3, `JSONRPCHandlerTest` 1, JPA push-notification store 1) |

### Real database and broker executions (PROVEN)

The JPA tests were real container runs, not skipped assumptions (`DockerRequiredExtension` aborts the test when Docker or Podman is unavailable and skips it only with `-DskipDockerTests=true`; here Docker is emulated by podman, the flag was not set, and all of these classes report 0 skips and 0 aborts). In 7f and again in 7g: `JpaAtomicTaskMutationPostgresTest` 2, `JpaTaskAuthorizationPostgresTest` 5, `JpaWriterFencePostgresTest` 3 (all 0 skips). Evidence from the surefire output files: `tc.postgres:16 ... Container is started (JDBC URL: jdbc:postgresql://localhost:41647/test)` at 14:03:32 and `Authorization database: PostgreSQL 16.16 (Debian 16.16-1.pgdg13+1)`. MySQL: `JpaAtomicTaskMutationMySqlTest` 2 and `JpaTaskAuthorizationMySqlTest` 6, 0 skips. H2-based JPA classes (`JpaDatabaseTaskStoreTest` 23, `JpaAtomicTaskMutationTest` 13 and others) also pass; the task-store module total is 106 with 0 skips. The only skip in the JPA family is 1 test in `JpaPushNotificationConfigStoreTest` (17 run), which this slice does not touch. None of these runs disconnects a real streaming client, so they show that the shared-core change does not break the extras, not that the cancel path works against a JPA store (F4, F7).

Skips in 7e, preserved as logged (all in classes and abstract suites that this slice does not modify; the diff has no change under `reference/` or `tests/server-common`): `VertxA2AHttpClientSSETest` 3 of 18 (http-client-vertx, 91 total with 3 skips); `JSONRPCHandlerTest` 1 of 80; `QuarkusA2AGrpcTest` 9 of 60 and `QuarkusA2AGrpcWithAuthTest` 2 of 4 (reference gRPC total 76 with 11 skips); `QuarkusA2ARestAndroidTest`, `QuarkusA2ARestJdkTest`, `QuarkusA2ARestVertxTest` 9 of 65 each (reference REST total 309 with 27 skips); compat-0.3 gRPC `QuarkusA2AGrpc_v0_3_Test` 9 of 38 and its auth test 2 of 4 (53 total, 11 skips); multiversion gRPC `MultiVersionGrpcTest` 9 of 71, `MultiVersionGrpcWithAuthTest` 2 of 4, `MultiVersion_v0_3_GrpcWithAuthTest` 2 of 4, `MultiVersion_v0_3_GrpcTest` 9 of 38 (158 total, 22 skips). The new T19 classes show 0 skips. I did not trace the reason for each pre-existing skip (inherited abstract-suite assumptions, HYPOTHESIS); I verified only that no T19 change creates them.

### Mutation and probe runs (PROVEN, `/tmp/p3-t19-full4/wtm`, one change each, restored by copy, `dirty-after-restore=0` for every run)

| Id | Mutation | Test scope | Result |
|---|---|---|---|
| m1 | remove `setOnCancelHandler` | `GrpcHandlerTest` | killed `:561` |
| m2 | replay `isCancelled()` to `if (false)` | `GrpcHandlerTest` | killed `:611` |
| m3 | remove `invokeEventConsumerCancelCallback()` in the handler | `GrpcHandlerTest` | **survives** 77/77 (F1) |
| e1 | same as m3 | `Phase3GrpcMutationTest` (verify) | killed `:260`, `count=1` |
| m4 | remove upstream `cancel()` | `GrpcHandlerTest` | killed `:572` |
| m5 | disable the lazy `clientCancelled` gate | `GrpcHandlerTest` | killed (both cancel tests) |
| m6 | remove the `currentGeneration` gate | `GrpcHandlerTest` | killed `:293` |
| m7 | `onError` calls `completeStream()` | `GrpcHandlerTest` | killed `:367` |
| m8 | `!= V1_1` to `== V1_0` | `GrpcHandlerTest` | killed `:407` |
| m9 | both explicit-1.0 rejects removed | `GrpcHandlerTest` | killed `:226` |
| m11 | streaming explicit-1.0 reject only | `GrpcHandlerTest` | killed `:227` |
| m12 | streaming delivery-version reject removed | `GrpcHandlerTest` | killed `:197` |
| m10 | cursor reject removed in `subscribeToTask` | `GrpcHandlerTest` | killed `:435` |
| m13 | artifacts guard back on selected-1.1 streaming | `GrpcHandlerTest` | killed `:151` |
| m14 | timeline guard back on selected-1.1 unary | `GrpcHandlerTest` | killed `:172` |
| m15 | `ifGenerationMatch` guard back on selected-1.1 streaming | `GrpcHandlerTest` | killed (2 tests, `:151` and `:320`) |
| s1 | remove `queue.close(true)` in `EventConsumer` | `EventConsumerTest,DefaultRequestHandlerTest` | killed `:397` and `:2088` |
| s2 | remove the `onSubscribeToTask` callback registration | same | killed `:2088` |
| s3 | `close(true)` to `close()` | same | **survives** 96/96 (F2) |
| g1 | `GrpcTransport.observe` always throws | `Phase3GrpcPublicClientTest` | killed `:238` (expected 1 but was 2) |
| f5a | `observe` drops the metadata-attaching stub | `GrpcTransportTest` | killed `:244` (21 tests, 1 failure) |
| probe1 | scratch test: `observe` on a closed `GrpcTransport` | `Phase3ClientGenerationTest#probe*` | PASS, non-COMPLETED end and no request reaches the peer (reverted) |

m13 to m15 were first written with the wrong replacement text, so the first chain4 never started; I rewrote it and ran it at 13:55 to 13:57. The three results above are from the rewritten script (`mut-m13..m15_*.log`).

## Result

Decision: **Accepted within scope.** No required change. F1 to F5 are optional hardening; F6 is a documentation nit; F7 is a coordinator check at T18 integration.
