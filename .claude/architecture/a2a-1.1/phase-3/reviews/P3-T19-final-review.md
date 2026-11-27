# P3-T19 final independent review

## Decision

**Changes required (narrow, test-evidence only).** I found no production-code defect in the T19 diff. Two acceptance items lack test evidence:

- **F1 (Medium):** there is no server-side observer-cancellation or queue-cleanup test on the gRPC slice. The plan names it in T19 acceptance.
- **F2 (Low/Medium):** the `currentGeneration` gate is not pinned by any gRPC test.

If the developer judges F1 and F2 non-blocking, the rest of the slice is acceptable. F3 records an unproven possible pre-existing cancel-propagation leak that sits outside the T19 diff.

## Provenance

| Item | Value |
|---|---|
| Review start | 2026-11-27T10:39:44Z (container clock) |
| Review end | 2026-11-27T11:22Z (container clock). This is inside the 2 h window. |
| Branch / HEAD | `work/p3-t19` / `e9250bd95` (docs commit). Code commits: `6ae421d23`, `191a300a5`, `7c80e1599`. Base: `827102e1f`. |
| Requested model | None selected for this session. |
| Observed model | Not observable by me. I make no identity claim. |
| Astra | Not used. |
| Method | A fresh-context reviewer ran every Maven command in a detached git worktree of HEAD (`/tmp/p3-t19-final/wt`) with a private repo (`/tmp/p3-t19-final/m2`), `-B -ntp -am` and `timeout 1200`. The worktree is removed (`git worktree list` shows only the main tree). The main-workspace `git status` shows only the untracked brief and this review. No source, test or status file was modified. |
| Prior reviews | `P3-T19-review.md` and `P3-T19-rereview.md` were read only after my own findings were formed. |

## Scope read

- The brief, `AGENTS.md`, the acceptance run limits, plan T17 and T19, and the T17 handoff.
- Grepped only: the T19 handoff and `decisions-T19.md`.
- The T19 diff against base: 11 non-`.claude` files, all in the gRPC slice.
  - Production: `GrpcHandler`, `GrpcTransport`.
  - Unit tests: `GrpcHandlerTest`, `GrpcTransportTest`, `Phase3ClientGenerationTest`.
  - Public-client and end-to-end tests: `Phase3GrpcPublicClientTest`, `Phase3GrpcMutationTest`, `Phase3GrpcNoUserArtifacts{Profile,Test}`, `Phase3GrpcTestProfile`, `Public03ClientSupport`.
- Also read: `EventStreamObserver`, `GrpcErrorMapper`, `ServerVersionPolicy`, `QuarkusGrpcHandler` (grepped), and the shared T17 fixtures `Phase3MutationScenarios`, `Phase3ScenarioSupport`, `Phase3OldObserver`.
- The docs commit only adds `.claude` documents.

## Answers to brief questions

1. **Scope and overlap.** There is no `server-common`, `spec`, REST, JSON-RPC or `tests/server-common` change. The T17 fixture `Phase3MutationScenarios` is reused unchanged, so there is no T18 overlap. There is no Phase 4/5/6 leakage:
   - A cursor is rejected in both the handler and the transport, including cursor 0.
   - The `currentGeneration` gate is retained.
   - There is no duplex code.
2. **Guard removals (`GrpcHandler`).**
   - `rejectUnsupportedInputOptions` and `rejectUnsupportedStreamingInput` are replaced on the 1.1 path by `rejectDeliveryVersion(configuration)`.
   - Explicit 1.0 keeps the unchanged `rejectVersion10AdvancedInput` on both unary and streaming.
   - `rejectLegacyTimeline` is `!= V1_1`, which equals base behaviour for non-1.1 versions.
   - `getTask` and `listTasks` reject `timelineLength` for non-1.1.
   - A negative `currentGeneration` gives `InvalidParams`.
   - Any `currentGeneration` gives `Unsupported`.
   - The subscribe cursor gates and the tenant/registration checks are retained.
   - The brief's premise "unspecified version → V1_0" is inaccurate. `ServerVersionPolicy.forRequest(null)` returns **V0_3**. On the production Quarkus service a registration is always supplied, so V0_3 yields `VersionNotSupportedError`. The V0_3 send branch without a registration was never guarded at base, and T19 does not change that.
3. **Typed mismatch.** `TaskGenerationMismatchError` goes through `handleError` as `ABORTED`.
   - `ErrorInfo` has reason `TASK_GENERATION_MISMATCH` and domain `a2a-protocol.org`.
   - This is the same on unary, streaming sync-throw and stream `onError`.
   - The client `GrpcErrorMapper` maps it.
   - `GrpcErrorMapperTest` (unchanged) pins both the typed case and the "ABORTED alone is not typed" case.
   - The stream `onError` double-termination fix (`completed.set(true)` instead of `completeStream()`) is correct and killed by mutation (see Evidence).
4. **`GrpcTransport.observe`.**
   - It requires 1.1 and rejects any cursor, including 0, before any I/O.
   - It uses `resolveTenant`, `applyInterceptors`, `createAsyncStubWithMetadata` and the shared `startObservation`.
   - `close()` cancels `activeObservations`, then closes the owned channel.
   - No raw channel is used. The only raw `ManagedChannel` is in `assertRawMalformedFinalArtifactRejected`: unary `sendMessage` only, shut down in `finally`.
5. **Test quality.**
   - There is no `@Disabled`, no `Assumptions` and no vacuous assertion in the new classes.
   - Sleeps are bounded polls (50 ms), stability polling (100 ms) and negative waits (300 ms). They cannot fail spuriously, but they could miss a very late event (Info).
   - The three renamed `GrpcHandlerTest` tests prove only that the transport no longer refuses. The default `RequestHandler` then answers `UNSUPPORTED_OPERATION`. Real acceptance sits in the end-to-end class.
6. **Plan T19 mapping.**
   - Covered: race, atomic artifacts, direct-message spies, 1.0/0.3 writers, final artifact before closure, lost publication then GetTask, zero/equal/unknown-variant taint, 1.0 local rejection, typed ErrorInfo, tenant not provisioned.
   - Partial or missing: server-side observer cancel and queue cleanup (F1), the `currentGeneration` pin (F2). An end-to-end long stamp is absent. That is acceptable, because long stamps are covered at unit and client level by `generationsAboveIntRange*`.
7. **Previous review findings.** F1 (observe not discriminated), F2 (long stamps), F3 (exactly-one termination), F4 (`!= V1_1`) and F5 (interceptor/metadata) are resolved. I confirmed this by mutation for F1, F3, F4 and F5, and by test inspection for F2. I did not re-run the prior reviewer's long-stamp mutations. F6 is an accepted limit.
8. **Retained limits.** Message-role validation belongs to T20 and the Android SSE intermittent failure is deferred. Neither is raised as a finding.

## Findings

### F1. No server-side cancel or queue-cleanup test on gRPC (Medium)

- **Evidence.** Plan T19 says "Test observer cancellation, queue/channel cleanup and exactly-one completion".
  - Exactly-one completion is covered (`streamErrorTerminatesTheCallExactlyOnce`).
  - Client-side cancel is covered only against controlled peers in `Phase3ClientGenerationTest` and `Phase3GrpcPublicClientTest`.
  - No test closes a real `subscribeToTask` and then asserts server-side release.
- **Repro.** In the scratch worktree, empty the cancellation-listener body in `GrpcHandler.convertToStreamResponse.onSubscribe` (`context.invokeEventConsumerCancelCallback(); subscription.cancel();`). `GrpcHandlerTest` (74 tests), `Phase3GrpcMutationTest` (22) and `Phase3GrpcNoUserArtifactsTest` (4) all stay green.
- **Fix.** Add an end-to-end test against the production gRPC server. Subscribe through the public client, wait for the child queue (`childQueueCount == 1`), close the subscription, then assert the count drops. This pairs with F3, because the assertion may fail if the leak there is real.

### F2. `currentGeneration` gate is not pinned (Low/Medium)

- **Evidence.** T19 rewrote `rejectUnsupportedQuery`. The plan says to retain the `currentGeneration` gate.
- **Repro.** Remove the `currentGeneration != null → Unsupported` check in `GrpcHandler.rejectUnsupportedQuery`. All 74 `GrpcHandlerTest` tests pass. No gRPC test sends a negative or positive `currentGeneration`.
- **Fix.** Add one positive and one negative handler test. Negative gives `InvalidParams`. Any value gives `Unsupported`.

### F3. Possible server-side cancel non-propagation (Info, unproven, outside the T19 diff)

- **Observation.** A scratch probe did the following:
  - It created a working task and opened `open("1.1", true, false).subscribeToTask`.
  - It waited for `childQueueCount == 1`, then called `sub.close()`.
  - The child queue count stayed at 1 for 10 s, and again for over 40 s in a second run.
  - This happened with unmutated production code.
- **Debug output.** `Context.current()` in `convertToStreamResponse.onSubscribe` was not ROOT (thread `executor-thread-2`). The "gRPC call cancelled" listener never fired.
- **Not isolated.** I did not determine whether the cause is the forked context from `installForkedContextWrapper`, the shared Vert.x gRPC server (`quarkus.grpc.server.use-separate-server=false`), or the probe's own timing. I could not rule out a probe artefact.
- **Scope.** The git diff against base for `transport/grpc/src/main` contains no change to `invokeEventConsumerCancelCallback`, `Context.current` or `addListener`. The code is pre-existing.
- **Recommendation.** Resolve this together with F1. The new end-to-end test will confirm or refute a leak. If it is real, treat it as a separate defect and do not fold it silently into T19.

### F4. Raw malformed final-element test covers unary only (Low)

`assertRawMalformedFinalArtifactRejected` covers `sendMessage` only, not `sendStreamingMessage`. This matches JSON-RPC T17 parity (only `SendMessage`), so it is not a regression. A streaming variant would close the gap.

### F5. `observeUnderFiniteDemand` bypasses `GrpcHandler.subscribeToTask` (Low, accepted T17 limit)

- The handler's own subscriber requests 1 at a time (`onSubscribe` request(1), `onNext` request(1)). By code reading only, a real gRPC subscriber could therefore exercise a finite-demand pattern.
- The test comment "a real client cannot make a filtered stream observable at finite demand" is HTTP-specific.
- This is judged by reading only. I did not try it.

### F6. Style and info items (Info)

- Fully qualified names are used in places in the new tests.
- The Javadoc for `createRawCallContext` sits above `rejectDeliveryVersion` (pre-existing misplacement).
- `Phase3GrpcPublicClientTest` takes about 23 s. The two older-observer end-to-end tests take about 20 s each, which is not a timeout.

## Evidence

All commands were run in the scratch worktree at HEAD with `-Dmaven.repo.local=/tmp/p3-t19-final/m2`. `-B -ntp` and `timeout 1200` were used throughout.

| # | Command (trimmed) | Result |
|---|---|---|
| a | `-pl transport/grpc,client/transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test` | BUILD SUCCESS, 0 failures, 0 skips. gRPC: `GrpcHandlerTest` 74, `GrpcErrorMapperTest` 10, `Phase2PublicClientTest` 5, `Phase3ClientGenerationTest` 10. `-am` also ran the JSON-RPC namesakes: 19 and 7. |
| b | `-pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest ... verify` | BUILD SUCCESS, exit 0. 22 tests, 0 failures, 0 skips, 54.6 s. |
| c | `-pl client/base -am -Dtest=Phase3GrpcPublicClientTest,ExistingOrdinaryEntryPointReductionTest ... test` | BUILD SUCCESS. 22 + 31 = 53, 0 skips. |
| d (extra) | `Phase3GrpcNoUserArtifactsTest`, `MultiVersionGrpcTest`, `MultiVersion_v0_3_GrpcTest`, `MultiVersionGrpcWithTaskAuthorizationTest`, `GrpcProvisioningSubset*Test` | 127 run, 0 failures, 18 skipped. The skips are 9 + 9 JSON-RPC-specific "Assumption failed" tests and are pre-existing, with the same counts at base. `Phase3GrpcNoUserArtifactsTest` is 4/4. The plan command does not run it. |

Mutations were applied in the scratch worktree and each was reverted.

| Mutation | Outcome |
|---|---|
| Delivery-version gate removed on streaming | Killed by `selected11DeliveryVersionIsRejectedBeforeCustomHandler` |
| 1.0 streaming advanced-input gate removed | Killed by `explicit10AdvancedInputIsRejectedBeforeLegacyDispatch` |
| 1.1 cursor gate removed | Killed by `selected11CursorIsRejectedBeforeCustomHandler` |
| `rejectLegacyTimeline` always false | Killed by `timelineLengthOnQueriesIsForwardedFor11AndRejectedForExplicit10` and `unspecifiedVersionStillRejectsTimelineOnQueries` |
| `completed.set(true)` fix reverted | Killed by `streamErrorTerminatesTheCallExactlyOnce` |
| `observe`: cursor check, 1.0 check, close-cancel removed | Three `Phase3ClientGenerationTest` tests kill them |
| `observe` disabled | Killed by `ordinarySubscribeToTaskUsesObserveSoAnUnknownVariantKeepsTheViewFromAdvancing` |
| `observe` using plain `asyncStub` | Killed by `observeAttachesContextAndInterceptorHeadersToTheRequestMetadata` |
| `currentGeneration` gate removed | **Survived** (F2) |
| Cancellation-listener body emptied | **Survived** (F1) |

## Required follow-up

1. Add the server-side cancel and queue-cleanup end-to-end test (F1). If it fails, escalate F3 as a separate defect.
2. Add the `currentGeneration` handler tests (F2).
3. Optional: add a streaming raw malformed-final test (F4).

No production change is required by this review.
