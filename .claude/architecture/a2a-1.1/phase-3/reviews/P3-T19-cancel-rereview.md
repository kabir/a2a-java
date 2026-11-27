# P3-T19 targeted re-review: F1 correction (cancel before handler registration) and shared-core acceptance

## Decision

**Accepted within scope.** No blocking finding. Legend: **PROVEN** = reproduced by my own run; **HYPOTHESIS** = inferred from code or bytecode, not executed.

- The F1 correction (`GrpcHandler.convertToStreamResponse`: `if (callObserver.isCancelled()) onClientCancel.run();` after `setOnCancelHandler`) is correct and complete for the window it targets. Disabling it fails exactly its test (PROVEN, M1).
- The shared-core change (`EventConsumer` cancelled branch closes its child; `DefaultRequestHandler.onSubscribeToTask` registers the cancel callback) is correct, minimal and consistent with the documented queue lifecycle. I read it at its own boundary (all callers, all transports) and re-ran the affected suites for every transport that reaches it, including compat-0.3 HTTP (see the evidence table). Of the shared-core test pins I re-ran only M2 (which the e2e kills); the earlier reviewer's mutations A-D were not repeated by me.
- D14's retained limits F2, F3 and F4 are recordable, not blocking. I add four Low/Info items below (L1-L4). None needs a code change before acceptance. Two small follow-ups are suggested (L1, F3 pin) and are optional.

## Provenance

- Session `p3-t19-cancel-rereview`, fresh context. Start 2026-11-27 12:54:09 UTC (container clock). Last evidence run finished 13:23:36 UTC; file finalized 13:25 UTC.
- Deadlines, recorded separately and none weakened: (a) the brief's 75-minute review window, ends 14:09 UTC; (b) the standing two-hour per-assignment backstop for this fresh review, ends 14:54 UTC (the developer clarified at 12:59 UTC that this is the standing backstop and not a new 75-minute limit); (c) the implementation assignment deadline of 14:06 UTC recorded in `handoffs/P3-T19.md` is retained and is not this review's deadline. Nothing was cut for time. Both (a) and (b) were met.
- Requested model: the brief names none except "not Astra" (prohibited, not used). Observed model identity: not observable from inside the session, so none is claimed.
- Candidate: `bca73112e` (HEAD of `work/p3-t19`; F1 fix `970fea85d`). Main tree: read only; the only file created is this one (`git status` shows only this file). No push, no shared status file touched, `/tmp/p3-t19-cancelrev` and `/tmp/p3-t19-logs` untouched.
- Scratch: worktree `/tmp/p3-t19-rereview2/wt` (left in place, clean at the end, detached at `bca73112e`), private repo `/tmp/p3-t19-rereview2/m2` (copy of `/tmp/p3-t19-m2`), logs and artifacts in `/tmp/p3-t19-rereview2/`. Maven jobs ran one at a time with `-B -ntp`, `timeout`, and `-am`.
- Housekeeping: an interrupted chained command of mine left a stale `index.lock` in my own worktree metadata (`.git/worktrees/wt1/index.lock`). I removed only that lock and verified the worktree clean (`git status` empty) before every clean run. Clean-run results are not affected: the plan check 2 and all `verify` runs started on a verified clean tree.
- Ordering: I formed my own findings from the code, bytecode and runs first, then read `reviews/P3-T19-cancel-review.md` (the earlier interim review). Its findings are checked in "Earlier review findings" below.

## Scope read

Brief; `handoffs/P3-T19.md`; `decisions-T19.md` D12-D14; `git diff e9250bd95 HEAD` (production and tests); `GrpcHandler` (`sendStreamingMessage`, `subscribeToTask`, `convertToStreamResponse`); `EventConsumer`; `EventQueue` (`doClose`, `MainQueue.childClosing/close`, `ChildQueue.onClose/close`); `DefaultRequestHandler` (`sendOrdinaryStream`, `onSendInputStream`, `onSubscribeToTask`, the wrapper cancel); `RequestHandler` defaults (`onObserveTask`); `ServerCallContext`; `SseResponseWriter`; `BlockingOffloadInterceptor`; `Convert_v0_3_To10RequestHandler.onResubscribeToTask`; `JpaDatabaseTaskStore.isTaskFinalized`; `EVENTQUEUE.md`, `eventqueue/LIFECYCLE.md`, `SCENARIOS.md` (Scenario 2). Bytecode (javap) of grpc-stub 1.81.0 `ServerCalls$UnaryServerCallHandler$UnaryServerCallListener` and `ServerCalls$ServerCallStreamObserverImpl`, and of vertx-grpc-server 4.5.35 `GrpcServiceBridgeImpl$ServerCallImpl`.

## 1. The F1 correction

**Verdict: correct and complete for its window (Info).**

- `isCancelled()` semantics (bytecode, grpc-stub 1.81.0): `ServerCallStreamObserverImpl.isCancelled()` returns `ServerCall.isCancelled()`. The listener's `onCancel()` runs the handler only if one is already set; otherwise it sets the observer's own `cancelled` flag. `setOnCancelHandler` never replays a past cancel, and throws if the observer is frozen (after the service method returns). `convertToStreamResponse` is called synchronously inside the service method (`GrpcHandler.java:484, 525`), so the registration is legal and `isCancelled()` is the only way to see an earlier cancel. On the reference server the underlying call is the Vert.x `ServerCallImpl`, whose `cancelled` field is set before `listener.onCancel()` (bytecode, `lambda$init$0`).
- Why the window exists on the reference server: `BlockingOffloadInterceptor` offloads only `onHalfClose` (the service method) and forwards `onCancel` immediately on the event loop. A cancel can therefore run while the method is still executing, and `Context.current().fork()` means the `Context` listener cannot report it either.
- Double run: the handler can run twice (replay on the worker thread plus the real callback on the event loop, or plus the pre-existing `Context` listener). `clientCancelled.set(true)`, `ServerCallContext.invokeEventConsumerCancelCallback()` (volatile read of a `Runnable`, then `EventConsumer.cancel()`, which only sets a volatile flag) and `Flow.Subscription.cancel()` are idempotent. For `sendStreamingMessage` the wrapper cancel does `queue.close(true)` then `subscription.cancel()`: `EventQueue.doClose` is `synchronized` and guarded by `closed`, and `MainQueue.childClosing` is guarded by `children.remove(child)`, so a second close is a no-op. Idempotence was already relied on by `SseResponseWriter` (callback then `subscription.cancel()`).
- Ordering with the lazily bound `upstream`: the handler does `clientCancelled.set(true)` then `upstream.get()`; `onSubscribe` does `upstream.set(...)` then `clientCancelled.get()`. With sequentially consistent atomics at least one side sees the other, so the upstream is cancelled exactly once or twice, never zero times. A replay before the subscription leaves `upstream` null, and the later `onSubscribe` cancels and returns (skipping `request(1)`, the `Context` listener and the test hook, none of which are needed once cancelled). The polling loop then sees `cancelled` on its first iteration, completes the tube and closes the child (shown by the earlier reviewer's probes and by `DefaultRequestHandlerTest.cancellingASubscribeToTaskStreamReleasesItsChildQueue`).
- The callback is already registered when the handler is: for `sendStreamingMessage` and `sendInputStream` (`sendOrdinaryStream`, `DefaultRequestHandler.java:1344`) and for `subscribeToTask`/`onObserveTask` (default delegates to `onSubscribeToTask`, `RequestHandler.java:77-82`; `DefaultRequestHandler.java:1646`) the publisher is returned only after `setEventConsumerCancelCallback`. The artifact-only `onSendInputStream` branch has no consumer, so the callback is a no-op there and only the subscription is cancelled. So there is no window between the core registering the callback and the transport registering its handler that the replay does not cover.
- **M1 (PROVEN):** replacing the condition with `if (false && callObserver.isCancelled())` makes `GrpcHandlerTest.aClientCancelThatArrivedBeforeTheCancelHandlerWasRegisteredStillCancelsTheUpstream` fail (`:611 expected: <true> but was: <false>`), and only that test (77 run, 1 failure). Restored.
- The existing test `clientCancelHandlerCancelsTheUpstreamWhetherItRunsAfterOrBeforeTheSubscription` covers both orders of handler run versus subscription. A mock observer with `isCancelled()` true is a faithful stand-in: it exercises exactly the branch that is the only signal in that window (bytecode above).

### L1 (Low, PROVEN) The unit tests do not pin the callback invocation inside the handler

**M2 (PROVEN):** deleting `context.invokeEventConsumerCancelCallback()` from `onClientCancel` leaves `GrpcHandlerTest` at 77/77 (the tests use a mocked `RequestHandler` that never registers a callback). The e2e `Phase3GrpcMutationTest.closingAPublicSubscriptionReleasesTheServerChildQueue` kills it (`count=1` for 20 s), so the behaviour is pinned for `subscribeToTask` end to end, not at unit level. Non-blocking. Optional: have the replay test install a callback on the `ServerCallContext` and assert it ran.

### L2 (Low, HYPOTHESIS) Memory visibility of the plain fields involved

Vert.x `ServerCallImpl.cancelled` and gRPC's `onCancelHandler` field are plain (non-volatile) fields: the event loop writes `cancelled` then reads the handler; the worker writes the handler then reads `cancelled`. Under sequential consistency one side always sees the other; under the Java memory model with plain accesses (this container is arm64) both sides could in theory miss, losing the cancel. Not reproduced, not fixable in this code (the fields belong to gRPC and Vert.x), and the window is a few instructions wide. Recorded limit only.

## 2. Shared-core acceptance (own boundary)

**Verdict: accepted within scope; D12/D14 are consistent with what I found.**

- Callers: `invokeEventConsumerCancelCallback()` is called only by `GrpcHandler` (two sites) and `SseResponseWriter.java:86` (grep over all `*.java`), always on a client disconnect. `EventConsumer.cancel()` has no other caller. So no queue can be closed early on a healthy stream.
- Blast radius, all transports that reach the code: gRPC (send, send-input, subscribe/observe); JSON-RPC and REST SSE through `SseResponseWriter` (the writer calls the callback and then cancels the subscription); compat-0.3 HTTP, which uses the same `SseResponseWriter` in `A2AServerRoutes_v0_3` (jsonrpc and rest) and reaches `onSubscribeToTask` through `Convert_v0_3_To10RequestHandler.onResubscribeToTask` with the same `ServerCallContext`. **D12's blast-radius list and the handoff name gRPC, JSON-RPC and REST but not compat-0.3 HTTP (L3).** Compat-0.3 gRPC never calls the callback: unchanged.
- Lifecycle (`EVENTQUEUE.md`, `LIFECYCLE.md`, `SCENARIOS.md` Scenario 2): the documented behaviour on a disconnect is "ChildQueue closes; `MainQueue.childClosing` keeps the main queue open while the task is not finalized; a later `tap` succeeds". `close(true)` on a child affects only that child (`MainQueue.close(boolean)`, which force-closes all children, is not called here), `childClosing` keeps the main queue for non-final tasks, and a finalized task closes it as designed. The earlier reviewer's probes (sibling still receives events; late resubscribe works; harmless after finalize) are consistent with this reading; I did not re-run those probes.
- `onMessageSendStream`: the wrapper cancel already did `queue.close(true)` on subscription cancel (`DefaultRequestHandler.java:1400`), so for SSE the new close is a redundant idempotent second close. For subscribe there is no wrapper, so the consumer's close is the only release, which is the defect D12 fixed.
- **F2 (D14, `tube.complete()` before `close(true)`): recordable.** A throwing downstream `onComplete` would skip the close. Both transports cancel the subscription right after the callback, a cancelled tube ignores `complete()`, and the interrupt branch has the same order. A `try/finally` would remove the question; not required.
- **F3 (D14, `close(true)` versus `close()` unpinned): recordable, but the weakest pin of the three.** The choice matters: `ChildQueue.onClose(true)` clears pending items and the awaiting-final counters, and `MainQueue` keeps distributing to a gracefully closed child that is still awaiting a final event (`EventQueue.java` around 984-992). A graceful close of an unread child would therefore keep it as a delivery target and could recreate the backpressure the wrapper comment warns about. No test fails if someone changes it to `close()` (the earlier reviewer's mutation E, and the tests only assert `isClosed()` and the child count). Suggested pin, optional: one assertion that pending events are cleared or `isAwaitingFinalEvent()` is false after a cancel.
- **F4 (D14, inline upstream cancel on the callback thread): recordable.** On Quarkus the handler runs on the Vert.x event loop (the interceptor forwards `onCancel` there). For `sendStreamingMessage` the inline `subscription.cancel()` reaches the wrapper's `queue.close(true)`, whose `childClosing` calls `TaskStateProvider.isTaskFinalized`; `JpaDatabaseTaskStore.isTaskFinalized` is `@Transactional`, so with the JPA store this may be a blocking call on an I/O thread. **HYPOTHESIS:** I did not run the JPA store behind the Quarkus gRPC server, so I cannot say whether Quarkus rejects it. The same pattern already exists in `SseResponseWriter` (`closeHandler` calls `subscription.cancel()` inline on the event loop) for JSON-RPC and REST, so gRPC now matches the existing transports rather than introducing a new class of risk. Partial failure is bounded: `childClosing` removes the child before it reads the task store, and the callback has already set the consumer flag, so the polling loop still ends. Suggested follow-up, not a blocker: dispatch the cancel body through `getExecutor()` as the old `Context` listener did.

### L3 (Info) Handoff/decision text omits compat-0.3 HTTP from the blast radius

Covered by evidence below (the compat-0.3 reference jsonrpc and rest suites pass), so only the description needs the extra line. The handoff also states that JSON-RPC/REST end-to-end disconnect cleanup is not exercised by a test; I confirm that (no suite checks the child count after an SSE disconnect for subscribe). Recorded limit.

### Evidence truthfulness (handoff/decisions)

Spot checks against my runs: `GrpcHandlerTest` 77, `GrpcErrorMapperTest` 10, grpc `Phase2PublicClientTest` 5, grpc `Phase3ClientGenerationTest` 10 (+19+7 via `-am`) with 0 failures/skips; `Phase3GrpcMutationTest` 23/23 with 0 skips; the `reference/grpc,tests/multiversion/grpc -am verify` result "3222 tests, 0 failures/errors, 47 skips" (I got 3222, 0, 0, 47, with the same skipped classes); `f1mut` (the replay-disable mutation) fails its test as stated. The reference JSON-RPC/REST total (3311, 31 skips) matches the earlier reviewer's `d2` as quoted in the handoff. Not re-run by me and therefore not verified: `fullA`, `fullB`, `extrasf`, the `scmut*`, `ghmut1` and `f2mut` mutations, the RED/preserved logs. Skips were not compared with the base commit (the handoff states this limit; I did not compare either). The handoff reports counts and skips accurately for everything I re-ran.

## 3. Other gaps in the cancel path (gRPC streaming on the Quarkus reference server)

- **Cancel between core callback registration and handler registration:** closed by the replay (section 1); covered by the unit test, not reproduced end to end because the window is not deterministic (as D14 states).
- **`Context` listener:** unchanged. It does not fire on the reference server (diagnosis), still fires on servers that cancel the `Context`, and double running is idempotent.
- **`BlockingOffloadInterceptor`:** unchanged; the observer handler is the only cancel signal that reaches the service method on this server. A cancel that arrives before the offloaded service method starts still lets the method run, and so starts the agent for an already-cancelled call; the new code then cancels the stream and releases the child. That is fire-and-forget behaviour, pre-existing and consistent with the lifecycle documents (Info).
- **Behaviour change with a handler present (Info, HYPOTHESIS from bytecode):** `ServerCallStreamObserverImpl.onNext` throws `CANCELLED` after a cancel only when no cancel handler is set. With the handler set it no longer throws, so events that race with the upstream cancel are handed to `ServerCall.sendMessage` on a cancelled call instead of raising in the subscriber. I did not test what the Vert.x call does with them. The upstream cancel follows immediately, so the exposure is a few events at most.
- **L4 (Info, PROVEN) The send path has no discriminating e2e.** Probe P1 (worktree only, saved as `/tmp/p3-t19-rereview2/probe-send.diff`): a streaming `sendMessage` with `phase3:work`, then `client.close()`; the child count is 1 while open and 0 after the close. The probe also passes with the observer handler and the replay both disabled. So on the reference server a gRPC send stream releases its child on disconnect through some other route (mechanism not determined, HYPOTHESIS: not the observer handler), and the observer handler is demonstrably needed only for `subscribeToTask`/`observeTask`, where the e2e and M2 discriminate it. Not a defect; it means the handler's effect on the send path is covered by unit tests only.
- Pre-existing and unchanged (the earlier reviewer's F6, which I did not re-probe): a publisher that is never subscribed keeps its child; the polling loop's `error` and `Throwable` exits do not close the child.

## Earlier review findings (`reviews/P3-T19-cancel-review.md`, interim) checked

| Earlier finding | My check |
|---|---|
| F1 Medium: cancel before registration lost | Mechanism confirmed from bytecode; correction verified (M1). I did not rerun the earlier reviewer's standalone repro. Resolved. |
| F2 Low: `tube.complete()` before `close(true)` | Agree: recordable (above). I did not re-run the throwing-`onComplete` probe. |
| F3 Low: `close(true)` unpinned | Agree it is unpinned; I did not repeat mutation E; recordable, small pin suggested. |
| F4 Low (hypothesis): inline cancel on callback thread | Agree; additional context (same pattern in `SseResponseWriter`, JPA store `@Transactional`). Recordable. |
| F5/F6 Info | Agree; F5 (send path now releases on the observer cancel) is nuanced by L4. |
| F7: one `interruptedTerminalEnqueueStillReportsAgentFailure` failure under load | Not reproduced: `server-common` 1050/1050 in three of my runs (`-pl server-common -am test` and the two `verify` chains that include it). Consistent with a load flake; unrelated to the cancel path. I ran Maven jobs one at a time. |
| Shared-core "accepted within scope" | Agree, independently re-derived (section 2). |
| Mutations A-D killed | M1 and M2 are mine; the earlier A-D `server-common`/gRPC-unit mutations were not repeated by me, except that M2 shows the e2e kills the callback removal. |

## Evidence table

All runs `-B -ntp`, private repo `/tmp/p3-t19-rereview2/m2`, `-am`, worktree at `bca73112e` (clean unless a mutation is named), container clock. Logs are in `/tmp/p3-t19-rereview2/`.

| Run | Command (trimmed) | Result |
|---|---|---|
| Plan check 1 (exact) `check1.log`, 12:57 | `-pl transport/grpc,client/transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test` | BUILD SUCCESS, 25 s. `GrpcHandlerTest` 77, `GrpcErrorMapperTest` 10, grpc `Phase2PublicClientTest` 5, grpc `Phase3ClientGenerationTest` 10; JSON-RPC namesakes via `-am`: `Phase2PublicClientTest` 19, `Phase3ClientGenerationTest` 7. 0 failures, 0 errors, 0 skips |
| Plan check 2 (exact) `check2.log`, 12:59-13:01 | `-pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest -Dsurefire.failIfNoSpecifiedTests=false verify` | BUILD SUCCESS. `Phase3GrpcMutationTest` 23/23, 0 failures, 0 skips (56 s test time) |
| `server-common` `sc.log`, 13:02-13:06 | `-pl server-common -am test` | BUILD SUCCESS. server-common 1050 run, 0 failures/errors/skips. Upstream: common 19, spec 171, jsonrpc-common 114, spec-grpc 186, http-client 188, http-client-vertx 91 (3 skipped, `VertxA2AHttpClientSSETest`), client SPI 48, client jsonrpc 98 |
| Reference HTTP `ref-http.log`, 13:09:18-13:13:34 (4:15) | `-pl reference/jsonrpc,reference/rest -am verify` | BUILD SUCCESS. 3311 tests, 0 failures, 0 errors, 31 skipped. Per module: common 19, spec 171, jsonrpc-common 114, spec-grpc 186, http-client 188, http-client-vertx 91 (3 sk), client SPI 48, client jsonrpc 98, client grpc 87, client rest 85, client 223, server-common 1050, microprofile-config 10, reference-common 55, transport-jsonrpc 80 (1 sk, `JSONRPCHandlerTest`), http-client-android 147, reference-jsonrpc 249 (0 sk), transport-rest 101, reference-rest 309 (27 sk: `QuarkusA2ARestAndroidTest`, `QuarkusA2ARestJdkTest`, `QuarkusA2ARestVertxTest`, 65 run/9 skipped each) |
| compat-0.3 HTTP `ref-compat.log`, 13:14:26-13:17:57 (3:30) | `-pl compat-0.3/reference/jsonrpc,compat-0.3/reference/rest -am verify` | BUILD SUCCESS, 0 failures/errors. compat-0.3: spec 64, spec-grpc 25, client SPI 25, client jsonrpc 42, client grpc 21, client rest 28, client 28, server-conversion 27, transport-jsonrpc 46, transport-rest 44, reference-jsonrpc 196 (0 sk), reference-rest 200 (27 sk: `QuarkusA2ARest_v0_3_AndroidTest`, `_JdkTest`, `_VertxTest`, 40 run/9 skipped each). Shared upstream modules as above (Vert.x SSE 3 skipped) |
| Reference gRPC `ref-grpc.log`, 13:18:23-13:23:36 (5:12) | `-pl reference/grpc,tests/multiversion/grpc -am verify` | BUILD SUCCESS, 0 failures, 0 errors. Total 3222 tests, 47 skipped. Module counts: transport-grpc 81 (0 sk); reference-grpc 76 (11 sk: `QuarkusA2AGrpcTest` 60/9, `QuarkusA2AGrpcWithAuthTest` 4/2); compat-0.3 transport-grpc 22, reference-grpc 53 (11 sk: `QuarkusA2AGrpc_v0_3_Test` 38/9, `..._WithAuthTest` 4/2); tests/multiversion/grpc 158 (22 sk: `MultiVersionGrpcTest` 71/9, `MultiVersionGrpcWithAuthTest` 4/2, `MultiVersion_v0_3_GrpcWithAuthTest` 4/2, `MultiVersion_v0_3_GrpcTest` 38/9); Vert.x SSE 3 skipped. Includes `Phase3GrpcMutationTest` (not in the skipped list) |
| M1 `mut-f1.log` | `if (false && callObserver.isCancelled())`, `-pl transport/grpc -am -Dtest=GrpcHandlerTest test` | 77 run, 1 failure: `aClientCancelThatArrivedBeforeTheCancelHandlerWasRegisteredStillCancelsTheUpstream:611`. Killed (PROVEN). Restored |
| M2 unit `mut-cb.log` | delete `context.invokeEventConsumerCancelCallback()` in `onClientCancel`, `GrpcHandlerTest` | 77/77 pass. Survives at unit level (L1) |
| M2 e2e `mut-cb-e2e.log` | same mutation, `Phase3GrpcMutationTest#closingAPublicSubscriptionReleasesTheServerChildQueue` | FAILS `count=1` after 20 s. Killed (PROVEN). Restored |
| P1 `probe-send-head.log`, `probe-send-nohandler.log` | worktree-only e2e `probeClosingAStreamingSendReleasesTheServerChildQueue` | PASS at HEAD; PASS with `setOnCancelHandler` and the replay both disabled (L4). Test and mutation reverted (`git checkout`) |
| bytecode | `javap -p -c` on grpc-stub 1.81.0 and vertx-grpc-server 4.5.35 classes | `isCancelled`, `setOnCancelHandler` frozen check, `onCancel` ordering, `onNext` after cancel, Vert.x plain `cancelled` field |

## Findings summary

| ID | Severity | Label | Summary | Blocking |
|---|---|---|---|---|
| F1 (earlier) | Medium | PROVEN, fixed | Cancel before handler registration is replayed; M1 kills the test | resolved |
| L1 | Low | PROVEN | Handler tests do not pin the callback invocation; only the e2e does (M2) | no |
| L2 | Low | HYPOTHESIS | Plain-field visibility could in theory lose a cancel on weak memory models; unfixable here | no (recorded limit) |
| D14 F2 | Low | recordable | `tube.complete()` before `close(true)` | no |
| D14 F3 | Low | PROVEN gap | `close(true)` versus `close()` is unpinned; small optional pin suggested | no |
| D14 F4 | Low | HYPOTHESIS | Inline upstream cancel on the event loop; same pattern as `SseResponseWriter`; optional executor dispatch | no |
| L3 | Info | n/a | D12/handoff blast radius omits compat-0.3 HTTP; suites pass | no |
| L4 | Info | PROVEN | The send path has no discriminating e2e for the observer handler | no |
| other | Info | HYPOTHESIS | Handler present suppresses `onNext` CANCELLED; already-cancelled calls still run the service method | no |

## Not done / limits of this review

I did not run the standalone gRPC cancel repro, the throwing-`onComplete` probe, the replicated queue manager or JPA extras, any JSON-RPC/REST end-to-end disconnect test, or a base-commit build of the leak. I did not compare skip counts with the base commit. Memory-model concerns (L2) and the event-loop blocking concern (F4) are hypotheses only. T20 and the shared status files were not touched.

Ended 2026-11-27 13:25 UTC (container clock), within the 75-minute window and the two-hour backstop.

REVIEW-COMPLETE
