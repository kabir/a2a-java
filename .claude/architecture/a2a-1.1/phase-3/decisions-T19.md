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
