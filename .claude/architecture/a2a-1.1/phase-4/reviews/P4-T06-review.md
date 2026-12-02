# P4-T06 Review: JSON-RPC Unary Slice (Long-Poll and Webhook Delivery Version)

## Verdict

**APPROVE**

The P4-T06 changes satisfy the requirements of the T06 card, preserve protocol version isolation (1.1 vs 1.0 vs 0.3), wire disconnect cleanup safely in the Quarkus reference server, correctly bound client long-poll deadlines, and establish robust, non-flaky test fixtures for downstream mirror tasks (T07 and T08).

---

## Findings

### Blocking Findings
*None.*

### Should-Fix Findings
*None.*

### Nits

1. [`Phase4JSONRPCLongPollTest.theReferenceRunDecoratesTheRequestHandlerWithOpenTelemetry`](tests/multiversion/jsonrpc/src/test/java/org/a2aproject/sdk/tests/multiversion/jsonrpc/Phase4JSONRPCLongPollTest.java:96)
   - **Why it matters:** The assertion relies on the ArC-generated class naming convention (`target.getClass().getSimpleName().endsWith("_Subclass")`) because `BeanManager.resolveDecorators` was not answering. While completely effective and reliable in Quarkus/ArC, it is a synthetic name check.
   - **Suggested fix:** Keep as-is for Phase 4; if needed during T09 gate review, consider verifying bean metadata or decorating type hierarchy if a cleaner programmatic ArC check is desired.

2. [`JSONRPCTransport.millisUntil(Instant deadline)`](client/transport/jsonrpc/src/main/java/org/a2aproject/sdk/client/transport/jsonrpc/JSONRPCTransport.java:731)
   - **Why it matters:** When `deadline` is in the past or instantaneous, `Math.max(1, Duration.between(Instant.now(), deadline).toMillis())` evaluates to 1 ms before scheduling `orTimeout(1, TimeUnit.MILLISECONDS)`. This correctly times out virtually immediately, but schedules a 1 ms timer on the Delayer scheduler.
   - **Suggested fix:** Clean as-is, but a check for `deadline.isBefore(now)` could directly fail the call synchronously if microsecond optimization were ever needed.

---

## Verification of Handoff Claims

| Claim from [`P4-T06.md`](.claude/architecture/a2a-1.1/phase-4/handoffs/P4-T06.md) | Verification Status | Notes |
| :--- | :--- | :--- |
| **Branch & working tree:** Uncommitted working tree on `support/a2a-1.1.0`. | **VERIFIED** | Clean diff on top of `support/a2a-1.1.0`, no shared files (`task-list.md`, plan) modified. |
| **Full registry error code:** Full registry keeps `InternalError` (-32603); documented in `configuration.md`. | **VERIFIED** | Matches P4-T03 decision (b) and spec constraint; documented in [`configuration.md`](docs/content/dev/configuration.md:221). |
| **Client opening deadline:** `SpiCallOptions.DEFAULT_LONG_POLL_TIMEOUT` (90 s), `SpiCallOptions.longPoll()`, `getTaskAsync` deadline enforcement with `orTimeout` and `A2AClientException`. | **VERIFIED** | Implemented cleanly in [`Client.java`](client/base/src/main/java/org/a2aproject/sdk/client/Client.java:805), [`SpiCallOptions.java`](client/transport/spi/src/main/java/org/a2aproject/sdk/client/transport/spi/SpiCallOptions.java:18), and [`JSONRPCTransport.java`](client/transport/jsonrpc/src/main/java/org/a2aproject/sdk/client/transport/jsonrpc/JSONRPCTransport.java:242). Cancels HTTP request on timeout. |
| **Disconnect wiring:** `VertxSecurityHelper.watchDisconnect` installed before non-streaming request, disarmed in `finally`, runs at most once, and preserves CDI request context cleanup. | **VERIFIED** | Verified in [`VertxSecurityHelper.java`](reference/common/src/main/java/org/a2aproject/sdk/server/common/quarkus/VertxSecurityHelper.java:291), [`A2AServerRoutes.java`](reference/jsonrpc/src/main/java/org/a2aproject/sdk/server/apps/quarkus/A2AServerRoutes.java:395), and unit tests [`VertxSecurityHelperDisconnectTest`](reference/common/src/test/java/org/a2aproject/sdk/server/common/quarkus/VertxSecurityHelperDisconnectTest.java:110) and [`A2AServerRoutesDisconnectTest`](reference/jsonrpc/src/test/java/org/a2aproject/sdk/server/apps/quarkus/A2AServerRoutesDisconnectTest.java:83). |
| **Version gating in `JSONRPCHandler`:** 1.1 allows `currentGeneration` and delivery version; negative `currentGeneration` is `InvalidParamsError`; 1.0 rejects with `UnsupportedOperationError`. | **VERIFIED** | Verified in [`JSONRPCHandler.java`](transport/jsonrpc/src/main/java/org/a2aproject/sdk/transport/jsonrpc/handler/JSONRPCHandler.java:947) and unit tests in [`JSONRPCHandlerTest.java`](transport/jsonrpc/src/test/java/org/a2aproject/sdk/transport/jsonrpc/handler/JSONRPCHandlerTest.java:218). |
| **Route delivery-version check:** `A2AServerRoutes.rejectUnsupportedDeliveryVersion` only rejects for 1.0 callers. | **VERIFIED** | Fixed in [`A2AServerRoutes.java`](reference/jsonrpc/src/main/java/org/a2aproject/sdk/server/apps/quarkus/A2AServerRoutes.java:640). Unblocked streaming send with delivery version. |
| **Config protocolVersion pass-through:** `JSONRPCHandler.setPushNotificationConfig` forwards explicit `protocolVersion` instead of dropping it on rebuild. | **VERIFIED** | Verified in [`JSONRPCHandler.java`](transport/jsonrpc/src/main/java/org/a2aproject/sdk/transport/jsonrpc/handler/JSONRPCHandler.java:595) and tested in [`JSONRPCHandlerTest.java`](transport/jsonrpc/src/test/java/org/a2aproject/sdk/transport/jsonrpc/handler/JSONRPCHandlerTest.java:256). |
| **Untouched modules:** 0.3 handler, `onObserveTask`, cursor path, REST, gRPC, `PublicationReconciler`, `CommittedEventLog`, `LongPollWaiters` untouched. | **VERIFIED** | Verified across all modules via working tree diff. |
| **OpenTelemetry decorator fix (B2):** `OpenTelemetryRequestHandlerDecorator` overrides `onSendInput` and `onSendInputStream`; shared helpers handle message-less inputs; tests pass. | **VERIFIED** | Verified in [`OpenTelemetryRequestHandlerDecorator.java`](extras/opentelemetry/server/src/main/java/org/a2aproject/sdk/extras/opentelemetry/server/OpenTelemetryRequestHandlerDecorator.java:264) and [`OpenTelemetryRequestHandlerDecoratorTest.java`](extras/opentelemetry/server/src/test/java/org/a2aproject/sdk/extras/opentelemetry/server/OpenTelemetryRequestHandlerDecoratorTest.java:780) (44 tests pass). |
| **Test execution evidence:** Zero failures, zero unexpected skips across all targeted modules. | **VERIFIED** | Re-run commands confirmed 84 tests in `JSONRPCHandlerTest` (1 pre-existing `@Disabled`), 42 tests in client modules, 44 tests in OTel server, and 37 multiversion JSON-RPC tests with 0 failures and 0 skips. |
| **Docs changes:** Only `docs/content/dev/configuration.md` modified under `docs/`. | **VERIFIED** | All factual claims in docs match implementation and no external version folders modified. |

---

## Items Deferred to T07 / T08

1. **P4-T07 (JSON-RPC cursor slice & cross-node check):**
   - Enable cursor support (`lastSeenGeneration`) in `JSONRPCHandler.onObserveTask`.
   - Implement public cursor scenarios copying the hook pattern from `Phase4LongPollScenarios`.
   - Run the focused T13 multi-instance suite once covering cross-node wake (L6) and replication (R9).
2. **P4-T08 (REST & gRPC mirrors):**
   - Pass `currentGeneration` through in `RestHandler` and `GrpcHandler`.
   - Pass delivery version through in REST/gRPC routes and handlers.
   - Pass `protocolVersion` through on push config rebuilds in REST/gRPC.
   - Wire unary disconnect handling to `ServerCallContext.invokeEventConsumerCancelCallback()` in REST and gRPC servers.
   - Add OpenTelemetry test-scope dependencies and disable exporters in REST and gRPC multiversion test modules.
3. **Public-level Authorization on Wake (L4):**
   - Remained at server-common level (`LongPollWaitersTest`, `LongPollGetTaskTest`) since test profile uses unified credentials.
