# P3-T19 decisions for developer review (gRPC production end-to-end mutation slice)

Made autonomously during the unattended T19 assignment. Where the plan gave no choice I took the most conservative compatible
option. Each entry: options, decision, rationale. Please review these first.

## D1. Remove the T17-era gRPC input guards instead of narrowing them

- Options: (a) remove `rejectUnsupportedInputOptions`/`rejectUnsupportedStreamingInput` on selected 1.1 and keep only the
  delivery-version gate; (b) keep a per-feature allow-list.
- Decision: (a). `GrpcHandler.sendMessage`/`sendStreamingMessage` on `supportsPhase2Output()` (selected 1.1) call only
  `rejectDeliveryVersion(params.configuration())`. This mirrors the accepted JSON-RPC T17 change. Explicit 1.0 is
  unchanged: `rejectVersion10AdvancedInput` still rejects artifact input, `ifGenerationMatch`, `timelineLength` and the delivery version.
- Rationale: the plan requires streaming artifacts, guards and `timelineLength` end to end for 1.1; an allow-list would be a second
  source of truth. The default `RequestHandler.onSendInput*` companions still refuse advanced input for handlers that do not opt in,
  so the removal does not widen third-party handlers (unit-tested with a `CALLS_REAL_METHODS` mock).

## D2. `timelineLength` on getTask/listTasks: allow only selected 1.1

- Options: (a) reject only for the V1_0 policy (what the accepted JSON-RPC T17 does); (b) reject for every policy other than V1_1.
- Decision: (b) via `rejectLegacyTimeline` (`policy != V1_1`). Correction after review F4: `ServerVersionPolicy.forRequest(null)`
  resolves to **V0_3**, not V1_0, so an `== V1_0` check would have newly allowed `timelineLength` for an unspecified-version call
  on a card that advertises a 0.3 gRPC interface (previously rejected). (b) preserves the pre-T19 behaviour for every non-1.1 policy.
  Pinned by `unspecifiedVersionStillRejectsTimelineOnQueries` (killed by the `== V1_0` mutation). This differs from `JSONRPCHandler`
  (`== V1_0`); I did not change JSON-RPC (out of T19 scope) – the developer may want to align it.
- `currentGeneration` stays unsupported (non-negative check kept, then `UnsupportedOperationError`): Phase 5 long-poll, excluded.

## D3. Typed mismatch status code

- `TaskGenerationMismatchError` is mapped by the existing `handleError`: gRPC status `ABORTED` with a `google.rpc.ErrorInfo`
  (`reason=TASK_GENERATION_MISMATCH`, `domain=a2a-protocol.org`). No handler change was needed; `GrpcHandlerTest` pins the code and
  reason for unary and streaming, and the client `GrpcErrorMapper` already maps the reason to `TaskGenerationMismatchError`
  (pinned by existing `Phase2PublicClientTest`, controlled peer, and by `Phase3GrpcMutationTest` end to end).

## D4. `GrpcTransport.observe` shape

- No-cursor only, selected 1.1 only (other versions `UnsupportedOperationException` before any request); a cursor, including 0,
  is rejected before any request (no cursor replay: Phase 5). It builds a `SubscribeToTaskRequest` with tenant resolved like other
  calls, goes through the existing interceptor chain (`SUBSCRIBE_TO_TASK_METHOD`) and the shared `startObservation`, so
  cancellation, unknown-variant skipping, finite-demand replenishment and owned-channel close behaviour are those already proven
  for `streamInput`. No raw channel path was added. Selected-1.0 keeps its callback-only `subscribeToTask`.

## D5. Reuse the T17 shared fixture; no fixture changes

- `Phase3MutationScenarios`, `Phase3CapabilityScenarios`, `Phase3ScenarioSupport`, `Phase3TestProfile` in `tests/server-common` are
  untouched. gRPC supplies only the abstract hooks (`Phase3GrpcMutationTest`), a profile, a no-user-artifacts profile/test and
  two helper methods in the gRPC `Public03ClientSupport`. This keeps T18 (REST) free of a merge conflict in shared test code.
- No production change outside `transport/grpc` and `client/transport/grpc`; in particular no change to `server-common`
  (`DefaultRequestHandler`, publication recovery) was needed, because T17 already made that wiring global.

## D6. Malformed-known-payload analogue for gRPC

- JSON-RPC malforms the int64 `generation` string. Protobuf cannot carry a non-numeric int64, so the gRPC public-client test
  uses a timeline entry whose `message` oneof is set to an empty `Message` (a known value that cannot be decoded) and asserts the
  call fails through unary send, streaming send and no-cursor subscribe with one ingress and a well-formed control that succeeds.
  The assertion is "fails", not a specific message text, because the decoder error text is not a contract.

## D7. Lost-publication hook

- As in T17, `commitWithoutPublication` commits to the task store directly (test-only), relying on the globally wired publication
  reconciler enabled by `Phase3GrpcTestProfile` (short bounds). Production defaults are unchanged.

## D8. Clock

- The container wall clock jumped from ~23:2x UTC to ~08:50 UTC between my work segments with no work in between; the user
  extended the 2-hour backstop at 2026-11-27T08:53Z (deadline2 10:53Z). Recorded in `/tmp/p3-t19-logs/deadlines.txt`.

## D9. Fix: a failed server stream no longer also completes (review F3)

- `GrpcHandler.convertToStreamResponse...onError` called `handleError` (which terminates with `onError`) and then `completeStream()`
  (`onCompleted`). On a real call the second terminal signal throws `IllegalStateException`. This is pre-existing code, but T19
  acceptance requires exactly-one completion, so the minimal fix is `completed.set(true)` instead of `completeStream()` in `onError`.
  Pinned by `streamErrorTerminatesTheCallExactlyOnce` (killed by reverting the fix).

## D10. Review F1 (public `subscribeToTask` -> `observe`): RESOLVED after re-review

- My first position (accepted limit: no public surface exposes the difference) was wrong; the re-review found the discriminator:
  the callback fallback silently drops an unknown stream frame and folds later updates into the task, while `observe` keeps the
  view uncertain and does not advance it, and that is visible in the public callback event's `getTask()`. Pinned by
  `Phase3GrpcPublicClientTest.ordinarySubscribeToTaskUsesObserveSoAnUnknownVariantKeepsTheViewFromAdvancing` (killed when `observe`
  is disabled: expected 1 but was 2). The transport-agnostic selection rule remains pinned in `ExistingOrdinaryEntryPointReductionTest`.
- Not changed (outside T19): the JSON-RPC `Phase3JSONRPCPublicClientTest` goes through `sendInputObserved` only for the unknown-variant case
  and may carry the same hole for ordinary `subscribeToTask`; the re-review did not test it.

## D11. Other review items

- F2 (long stamps): `generationsAboveIntRangeAreForwardedUnchanged` (handler), `generationsAboveIntRangeAreReportedUnchanged` (transport),
  `generationsAboveIntRangeAreReducedAndGuardedUnchanged` (public client, 3 routes, wire `ifGenerationMatch` checked).
- F5: `observe` added to `GrpcTransportTest.operations` (selected version, context conflict, interceptor conflict) and, after the re-review,
  `observeAttachesContextAndInterceptorHeadersToTheRequestMetadata` pins non-conflicting context and interceptor header attachment (killed
  when `observe` drops the metadata-attaching stub).
- F6 (finite demand not applied on the wire, `observeUnderFiniteDemand` subscribes at core level): same recorded T17 limit.
- I3 (bounded `Thread.sleep` polls in the new public-client test): left as is; one 300 ms negative wait is deliberate.

## D12. Third review (fresh full review, F1/F3): subscription cancel did not release the server child queue — SHARED-CORE prerequisite

**Provenance.** The final review (`reviews/P3-T19-final-review.md`, F1/F3) saw a server-side child queue stay at 1 after a public
`subscribeToTask` was closed, and found no gRPC test for observer-cancel/queue cleanup (a T19 acceptance item). The new e2e test
`Phase3GrpcMutationTest.closingAPublicSubscriptionReleasesTheServerChildQueue` reproduced it on **unmodified production code**
(`f1e2e2-RED-preserved.log`, count stays 1 for 20 s). The code is pre-existing (identical at base `827102e1f`; established statically,
no base-commit build with a minimal test was run). It is therefore not a T19 regression, but the plan requires real cleanup, so T19 cannot be accepted with the test skipped.

**Attempt ledger (no substantive progress after three; focused fresh Bob diagnosis was then obtained, as required).**
1. `f1fix`: capture `Context.current()` on the calling thread before `CompletableFuture.runAsync` -> same failure.
2. `fix2`: `BlockingOffloadInterceptor` publishes the original call `Context` under a new `GrpcContextKeys.CALL_CONTEXT_KEY` -> same failure
   (the key was absent in the handler: the handler's `Context.current()` is the interceptor's *start* context, not its fork).
3. `fix3`: `ServerCallStreamObserver.setOnCancelHandler` registered synchronously in `convertToStreamResponse` -> same failure.
Probes (not attempts): `diag1` (listener never fires), `diag2`/`diag3` (interceptor `onCancel()` fires, the call `Context` stays uncancelled 500 ms later).
Attempts 1 and 2 were reverted; attempt 3 is kept. All failed logs are preserved in `/tmp/p3-t19-logs/*-preserved.log`.

**Diagnosis** (`reviews/P3-T19-cancel-diagnosis.md`, fresh-context Bob, 11:48-12:03Z, model not observable): two independent defects, **both required**:
1. *gRPC layer (in scope, attempt 3):* on the Quarkus reference server the gRPC `Context` is never cancelled on a client disconnect, so the
   pre-existing `Context.addListener` path never fires. The call-observer cancel handler is installed (`ServerCalls$ServerCallStreamObserverImpl`)
   and fires. On its own it changes nothing observable, because:
2. *Shared core (`server-common`):* (a) `DefaultRequestHandler.onSubscribeToTask` (and so `onObserveTask`) never registered the
   `EventConsumer` cancel callback (only `onMessageSendStream` did), so `invokeEventConsumerCancelCallback()` was a no-op for every
   subscribe call; (b) even when `EventConsumer.cancel()` ran, the polling loop only completed the tube and returned without closing its
   `ChildQueue`, which stayed registered in `MainQueue.children` until the task ended.
Ablations (diagnostician's worktree): attempt 3 alone FAIL; callback wiring alone FAIL; attempt 3 + wiring, no `queue.close(true)` FAIL
(loop exits, child still held); attempt 3 + wiring + close PASS (23/23 `Phase3GrpcMutationTest`, 226 server-common unit tests).

**Decision (user-authorized as the required T19 prerequisite; explicitly a shared-core change, NOT a gRPC-only fix).** Options considered:
(A) skip/weaken the new test — rejected (acceptance names cleanup); (B) gRPC-only workarounds — impossible, `GrpcHandler` has no reference to
the queue/consumer; (C) minimal `server-common` change at its owning boundary — chosen:
- `EventConsumer` polling loop, `cancelled` branch: after `tube.complete()`, `queue.close(true)` guarded like the existing interrupt branch
  (a `RuntimeException` from the close is logged, not propagated).
- `DefaultRequestHandler.onSubscribeToTask`: `context.setEventConsumerCancelCallback(consumer::cancel)`, mirroring `onMessageSendStream`.
- gRPC: `GrpcHandler.convertToStreamResponse` registers a `ServerCallStreamObserver` cancel handler synchronously (the upstream
  subscription is bound lazily; a cancel arriving before subscription cancels it at `onSubscribe`). The pre-existing `Context` listener is kept
  for servers that do cancel the Context.

**Blast radius (documented, to be reviewed at the server-common boundary).** Every transport that calls
`ServerCallContext.invokeEventConsumerCancelCallback()` on disconnect now releases its child queue: gRPC send-stream and subscribe/observe,
and the JSON-RPC/REST SSE writers (`reference/common` `SseResponseWriter` already calls it; subscribe previously had no callback). It also changes the
cancelled `onMessageSendStream` path (child now released instead of lingering until the task ends). `close(true)` on a childless-reader queue is
the same operation the interrupt branch performs; `MainQueue.childClosing` keeps the main queue open while the task is not finalized.
Not tested: the effect of `close()` vs `close(true)`; a finalized task / task-less Message queue on cancel; JSON-RPC/REST e2e cancel (analogues inferred).

**Pins.** `EventConsumerTest.cancelledConsumerClosesItsChildQueue` (killed by removing the close), `DefaultRequestHandlerTest.cancellingASubscribeToTaskStreamReleasesItsChildQueue`
(killed by removing the close and by removing the callback), `GrpcHandlerTest.clientCancelHandlerCancelsTheUpstreamWhetherItRunsAfterOrBeforeTheSubscription`
(killed by disabling the observer handler), and the e2e test above.

## D13. Other third-review items

- F2 (`currentGeneration` gate unpinned): `GrpcHandlerTest.getTaskCurrentGenerationIsRejectedBeforeTheCoreAndNegativeIsInvalid` (0 and 7 -> `FAILED_PRECONDITION`/`UNSUPPORTED_OPERATION`
  on selected 1.1, -1 -> `INVALID_ARGUMENT`/`INVALID_PARAMS`, core never reached); killed by removing the gate (`f2mut`: got `NOT_FOUND`).
- F4 (streaming raw malformed-final test): not added; matches the accepted T17 JSON-RPC parity (unary only). Recorded limit.
- F5 (finite demand not on the wire) and F6 (style): unchanged, recorded T17 limits.

## D14. Targeted review of the D12 corrections (`reviews/P3-T19-cancel-review.md`, checkpoint 12:42Z)

The shared-core change (`EventConsumer` close on cancel, `onSubscribeToTask` callback) was **accepted within scope** by the targeted reviewer
(correct, minimal, fire-and-forget and two-level protection preserved; no caller invokes the callback outside a client disconnect; mutations A-D independently killed).

- **F1 (Medium, PROVEN, blocking) — a client cancel that arrives before `setOnCancelHandler` is registered is lost.** gRPC does not replay a past cancel to a
  later handler, and `BlockingOffloadInterceptor` offloads the service method so `onCancel` can run while it is still executing (reviewer's standalone repro:
  handler not run, `isCancelled()` true). Fixed in `GrpcHandler.convertToStreamResponse`: after registering the handler, `if (callObserver.isCancelled())` runs the same
  cancel body. Pinned by `GrpcHandlerTest.aClientCancelThatArrivedBeforeTheCancelHandlerWasRegisteredStillCancelsTheUpstream` (killed by disabling the replay:
  `f1mut`, expected true but was false; passes with the fix, `f1fixA`, 77/77). Not reproduced end to end on Quarkus (the window is not deterministic), so the
  unit test with a pre-cancelled observer is the discriminator.
- F2 (Low) `tube.complete()` runs before `queue.close(true)`, so a throwing downstream `onComplete` would skip the close; both transports cancel the subscription right after the
  callback, so it is unlikely. **Recorded limit**, not changed (the interrupt branch has the same order).
- F3 (Low) no test pins `close(true)` against graceful `close()` (reviewer mutation E survives). **Recorded limit.** Behaviour kept: `close(true)` matches the interrupt branch and the
  existing `onMessageSendStream` wrapper cancel.
- F4 (Low, hypothesis) the new observer cancel handler cancels the upstream inline on the gRPC callback thread (the old Context listener used `getExecutor()`); on Quarkus this may be an
  event-loop thread and `childClosing` can read the task store. **Recorded limit**; not measured.
- F5/F6 (Info): behaviour change on gRPC `sendStreamingMessage` disconnect (child released immediately, like SSE); pre-existing never-subscribed-publisher leak and non-closing error exits of the polling loop.
- F7 (Info): one `DefaultRequestHandlerTest.interruptedTerminalEnqueueStillReportsAgentFailure` failure under heavy parallel load in the reviewer's first reference run, not reproduced in later runs; non-streaming path, unrelated to the callback.

## D15. Targeted re-review of D12/D14 (`reviews/P3-T19-cancel-rereview.md`, fresh session `p3-t19-cancel-rereview`, 12:54-13:25Z): ACCEPTED within scope

No blocking finding. The F1 correction is correct and complete for its window (mutation M1 killed by its test); the shared-core change is accepted at its own boundary. Recorded non-blocking limits (none changed in code):
- **L1 (Low, proven)** the handler unit tests do not pin the `invokeEventConsumerCancelCallback()` call (mutation M2 survives at unit level); the e2e `closingAPublicSubscriptionReleasesTheServerChildQueue` kills it.
- **L2 (Low, HYPOTHESIS) cancellation visibility:** gRPC's `onCancelHandler` and Vert.x `ServerCallImpl.cancelled` are plain fields; under the Java memory model both the replay and the callback could in theory miss each other. Not reproduced, not fixable in this code.
- **F4 (Low, HYPOTHESIS) JPA callback thread:** the observer cancel handler cancels the upstream inline on the Vert.x event loop; for `sendStreamingMessage` the wrapper's `queue.close(true)` reaches `childClosing` -> `TaskStateProvider.isTaskFinalized`, which is `@Transactional` in `JpaDatabaseTaskStore` and may block an I/O thread. Same pattern already exists in `SseResponseWriter`. Not run with the JPA store behind the Quarkus gRPC server.
- **F2 / F3 (Low):** `tube.complete()` before `close(true)`; `close(true)` vs `close()` not pinned by a test (optional pin: pending events/awaiting-final counters cleared after cancel).
- **L3 (Info)** the D12 blast radius also includes compat-0.3 HTTP (`A2AServerRoutes_v0_3` through `SseResponseWriter`, `Convert_v0_3_To10RequestHandler.onResubscribeToTask`); compat-0.3 gRPC never invokes the callback (unchanged). Reviewer re-ran compat-0.3 reference jsonrpc/rest (BUILD SUCCESS, 0 failures; 27 skips each in the REST Android/Jdk/Vertx classes).
- **L4 (Info, proven)** a streaming `sendMessage` releases its child on disconnect even with the observer handler and the replay disabled (mechanism not determined), so the handler is demonstrably needed only for subscribe/observe; no discriminating e2e for the send path.
- Other (Info, HYPOTHESIS): with a cancel handler set, grpc-stub's `onNext` no longer throws `CANCELLED` after a cancel; an already-cancelled call still starts the service method (fire-and-forget, pre-existing); JSON-RPC/REST end-to-end disconnect cleanup, replicated queue manager and JPA extras with the change are not exercised by a test.

## D16. Final fresh full review (`reviews/P3-T19-final4-review.md`, session `p3-t19-full-review4`, 13:27-14:06Z): ACCEPTED within scope

Reviewer observed model id: **not observable from inside the session** (no identity claimed; Astra not used). It found no High/Medium defect, re-ran plan checks 1 and 2 (`GrpcHandlerTest` 77, `GrpcErrorMapperTest` 10, grpc `Phase2PublicClientTest` 5, `Phase3ClientGenerationTest` 10; `Phase3GrpcMutationTest` 23/23), `Phase3GrpcPublicClientTest` 22 + `ExistingOrdinaryEntryPointReductionTest` 31, `server-common` 1050/0/0, a broader gRPC/JSON-RPC/REST reference verify (BUILD SUCCESS, 40 modules), JPA extras and replicated-queue-manager runs (real Postgres/Kafka containers, 0 aborts), and 21 mutants (19 killed, 2 survive as recorded) plus one probe. The shared T17 fixtures are unchanged (empty diff). Retained non-blocking findings, all recorded here and in the handoff:
- **F1 (Low, PROVEN)** handler unit tests do not pin `invokeEventConsumerCancelCallback()` (the e2e does): same as D15 L1.
- **F2 (Low, PROVEN)** `close(true)` vs `close()` unpinned (D14 F3); reviewer's code reading: `childClosing` removes the child either way, so the practical difference is clearing pending events (HYPOTHESIS).
- **F3 (Low)** `tube.complete()` before `close(true)` (D14 F2).
- **F4 (Low, HYPOTHESIS)** inline cancel on the gRPC callback thread with the `@Transactional` JPA `isTaskFinalized` (D14 F4); not measured.
- **F5 (Info)** no direct `isShutdown()/isTerminated()` assertion on the SDK-owned channel after `observe`/`close()` (indirect evidence only).
- **F6 (Info)** a stale progress sentence about mutation probes — corrected in `progress-T19.md`.
- **F7 (Info)** no JSON-RPC/REST SSE/compat-0.3 end-to-end disconnect test of the new close, and no real-disconnect replicated-queue-manager test; **the coordinator must re-check the T19 shared-core hunks (7 lines in `EventConsumer`, 1 in `DefaultRequestHandler.onSubscribeToTask`) against T18-D6's HTTP cancel handling when integrating** (T18-D6 is not present on this branch, overlap judged low textually, not verified semantically).
