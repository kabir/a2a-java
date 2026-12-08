# P5-T04 HTTP disconnect diagnosis

Diagnosis checkpoint for branch `p5-t04-reference-poll-admission` at base and HEAD `d438e72e8a218f81385407ef7d16eecfbf19f0b0`. Preserve the existing candidate, the task-list edit for developer disposition, all prior fixes and evidence, and the accepted pinned `v1.1.0-rc` scope. Independent re-review remains gated on the HTTP disconnect selectors passing. The [existing handoff](P5-T04-handoff.md#static-re-review-correction--final-checkpoint--2026-12-07-1139-utc) records the failed runs and prior acceptance evidence.

## Root cause and event ordering

The shared HTTP lifecycle treats Vert.x's abort-time end callback as successful response completion, which suppresses disconnect delivery in both multiversion bindings. The local Vert.x 4.5.35 bytecode shows that `Http1xServerResponse.handleClosed()` sets `closed = true` and dispatches the end handler before the close handler when the response was never written. In this case `response.ended()` still returns false. `Http2ServerResponse.handleClose()` has the same callback order for an unfinished response.

1. JSON-RPC installs the lifecycle after body handling, and REST installs it before version dispatch. Both call `ctx.next()`. The blocking handler reasserts the callbacks, activates or captures the CDI state, and attaches the `DeferredRequestContext` actions before dispatch. The route arms the `ServerCallContext` cancellation hook and submits the retained worker. The tests wait until the worker enters the initial authority read before closing the socket, so the failing close occurs after attachment. See `MultiVersionJSONRPCRoutes.java:46`, `MultiVersionRestRoutes.java:76`, and `VertxSecurityHelper.java:199`.
2. On peer close, the first callback calls `ResponseLifecycle.end()`, which unconditionally sets the lifecycle's `ended` flag and calls `finish()`. The worker lease still keeps the CDI state alive. The next callback sets `closed`, sees `ended`, and skips the close action. That action would set the deferred disconnect flag, mark `ReferenceHttpPollCall`, and call `fireDisconnect()` to reach the request's cancellation hook. This also explains the JSON-RPC waiter-release failure. See `VertxSecurityHelper.java:234`, `:377`, `:604`, and `:652`.
3. Both blocked-read probes wait for the retained evidence flag **and** the call cancellation flag before releasing their barrier. The failure message alone does not identify which flag stayed false. See `Phase5JSONRPCLongPollCapacityTest.java:260` and `Phase4RESTLongPollCapacityTest.java:300`.

The earlier Dec 7 candidate allowed the close action to run after the lifecycle end flag was set. Comparing the saved candidate patches shows that the later correction added the end guard to protect the legitimate case where the response completes and the connection subsequently closes. The changed guard explains the earlier passes and current failures without relying on test flakiness. The earlier passing logs do not record which Arc context was active during callback delivery.

A second, independently evidenced defect affects the close action. `Instance.get()` supplies a `@RequestScoped` client proxy, which the wrapper retains at `VertxSecurityHelper.java:225`. The wrong-profile standalone REST log contains a `ContextNotActiveException` from the proxy's `markDisconnected()` on an HTTP/2 close callback. The evidence write precedes `fireDisconnect()`, so the exception can skip cancellation even though the `finally` block cleans up. This stack establishes the proxy defect separately from the three current compound assertion failures.

## Connection-level listener experiment

A connection callback feeding the same lifecycle still encounters the false `ended` state. In the local HTTP/1 implementation, `Http1xServerConnection.handleClosed()` processes the in-progress request and response before superclass connection-close handling. Calling `fireDisconnect()` directly would reach only the cancellation hook and leave the retained evidence flag unset. The reverted experiment's saved output records the compound timeout and does not show whether its listener fired or which flag it reached.

## Smallest safe correction

In both lifecycle installations in `VertxSecurityHelper.java:278`, classify response notifications by actual response state. Record normal completion when `response.ended()` is true. Route a notification with `closed() == true` and `ended() == false` through the existing idempotent disconnect path. Preserve the guard for genuinely completed responses. While the request context is active, capture the actual `ReferenceHttpPollCall` instance with `ClientProxy.unwrap()`, following the wire fixtures. The close callback can then update the atomic evidence flag without resolving a CDI delegate.

Add a deterministic helper regression that delivers `endHandler` followed by `closeHandler` with `closed() == true` and `ended() == false` while the worker lease is held. Assert one disconnect and one cancellation, with context destruction deferred until lease release. Model `ended() == true` in the existing normal-end-then-close test and retain its zero-disconnect and one-cleanup assertion. The two TCP regressions must observe both call-specific flags before releasing the initial read. On exit they must observe zero waiter registrations, one authority read, one context destruction, and admission returning to zero.

## Bounded verification

Run from the reactor root. Use the smaller of 20 minutes and the remaining assignment time for each Maven command, with 30 seconds for controlled cleanup. Review the owning Surefire XML reports and preserve the existing logs.

```bash
timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -Dsurefire.failIfNoSpecifiedTests=false -pl reference/common -am -Dtest=VertxSecurityHelperDisconnectTest test

timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -Dsurefire.failIfNoSpecifiedTests=false -pl tests/multiversion/jsonrpc -am '-Dtest=Phase4JSONRPCLongPollTest#cancellingOrClosingThePollObservationReleasesTheWaiterWellBeforeTheMaximumWait,Phase5JSONRPCLongPollCapacityTest#blockedInitialReadRefusesWithinCapacityAndDisconnectCancelsBeforeWaiterRegistration' test

timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -Dsurefire.failIfNoSpecifiedTests=false -pl tests/multiversion/rest -am '-Dtest=Phase4RESTLongPollCapacityTest#blockedInitialReadUsesTheLaneAndDisconnectBeforeRegistrationPreservesWorkerContext' test

timeout -k 30s 1200s mvn -B -ntp -Dmaven.test.failure.ignore=false -Dsurefire.failIfNoSpecifiedTests=false -pl tests/multiversion/jsonrpc,tests/multiversion/rest,tests/multiversion/grpc -am -Dtest=Phase4JSONRPCLongPollTest,Phase4RESTLongPollCapacityTest,Phase4GRPCLongPollCapacityTest,Phase4GRPCAuthenticatedLongPollTest,Phase5JSONRPCLongPollCapacityTest,Phase5GRPCAuthenticatedCancellationTest verify
```

| Selector | Owning Surefire report and expected result |
| --- | --- |
| Helper | `reference/common/target/surefire-reports`, `VertxSecurityHelperDisconnectTest`, including abort and normal completion |
| Focused JSON-RPC | `tests/multiversion/jsonrpc/target/surefire-reports`, one passing method each in `Phase4JSONRPCLongPollTest` and `Phase5JSONRPCLongPollCapacityTest` |
| Focused REST | `tests/multiversion/rest/target/surefire-reports`, one passing method in `Phase4RESTLongPollCapacityTest` |
| Combined wire | Each binding's `target/surefire-reports`. JSON-RPC Phase 4 long poll and Phase 5 capacity **11 + 4**, REST Phase 4 capacity **3**, gRPC Phase 4 capacity, Phase 4 authenticated long poll and Phase 5 authenticated cancellation **1 + 3 + 8**. Zero failures, errors, or skips. |

## Preserved evidence and model settings

- Current failures in `/tmp/p5-t04-static-correction/` are `focused-wire-final-20261207.log`, `jsonrpc-disconnect-diagnosis-20261207-r1.log`, `jsonrpc-disconnect-diagnosis-20261207-r2.log`, and `rest-capacity-final-20261207.log`.
- The proxy exception starts at line 493 of `/tmp/p5-t04-static-correction/standalone-rest-tcp-20261207.log`.
- Compare `/tmp/p5-t04-terra-recovery/final-candidate-20261207.patch` with `/tmp/p5-t04-static-correction/final-candidate-20261207.patch`. The earlier passing logs include `focused-wire-cancel-after-next-20261207.log` and `rest-capacity-after-next-20261207.log` under `/tmp/p5-t04-terra-recovery/`.
- Requested GPT-6.2-Sol, medium reasoning, normal speed. Observed serving-model, reasoning, and speed telemetry were unavailable. No selectors were rerun during diagnosis. This note records the diagnosis without applying the proposed correction.

## Correction outcome · 2026-12-07 12:06 UTC

The proposed correction is now applied in the candidate; the preceding status is historical. The shared lifecycle classifies each callback from the live `RoutingContext` response state. An abort-time end notification with `closed() == true` and `ended() == false` follows the idempotent disconnect path, while a response whose `ended()` is true retains normal completion semantics. The request-scoped call evidence is unwrapped while the request context is active, so the callback updates the retained bean instance without resolving a CDI client proxy later.

`VertxSecurityHelperDisconnectTest.abortEndNotificationBeforeCloseStillCancelsAndRetainsContextUntilWorkerExit` explicitly delivers end then close while the worker lease remains held. It observes one cancellation and disconnect, no early context destruction, no worker body entry after disconnect, and exactly one destruction after lease release. The normal-end-then-close test reports no disconnect and one cleanup. The current wire selector passes the call-specific disconnect checks for JSON-RPC and REST, including cancellation and release before waiter registration.

Requested implementation settings: Luna, medium reasoning, normal speed. Serving model, reasoning and speed telemetry were unavailable. No Astra, delegation or commit was used. The existing task-list edit was left for developer disposition. The earlier failure logs remain unchanged and are superseded for current-candidate status by the passing reruns.

| Selector | Current result | Owning report |
| --- | --- | --- |
| Helper | 15 passed; zero failures, errors or skips | `reference/common/target/surefire-reports/TEST-org.a2aproject.sdk.server.common.quarkus.VertxSecurityHelperDisconnectTest.xml` |
| Focused JSON-RPC | 2 passed; zero failures, errors or skips | `tests/multiversion/jsonrpc/target/surefire-reports`, selected Phase 4 and Phase 5 methods |
| Focused REST | 1 passed; zero failures, errors or skips | `tests/multiversion/rest/target/surefire-reports/TEST-org.a2aproject.sdk.tests.multiversion.rest.Phase4RESTLongPollCapacityTest.xml` |
| Combined wire | 30 passed; zero failures, errors or skips | JSON-RPC: 11 + 4; REST: 3; gRPC: 1 + 3 + 8 |
| Focused reference | 185 passed; zero failures, errors or skips | Reference/common: 2 + 15; JSON-RPC routes: 3; REST routes: 3; gRPC executor: 5; multiversion REST routes: 6; server-common: 14 + 28; REST handler: 109 |
| gRPC auth/legacy | 19 run, 15 passed and 4 skipped; zero failures or errors | `tests/multiversion/grpc/target/surefire-reports`; two pre-existing skips in each auth suite |
| Standalone REST TCP | 1 passed; zero failures, errors or skips | `reference/rest/target/surefire-reports/TEST-org.a2aproject.sdk.server.rest.quarkus.Only11RestPackagingTest.xml` |

Exact command logs are under `/tmp/p5-t04-static-correction/`: `diagnosis-helper-20261207-r1.log`, `diagnosis-jsonrpc-20261207-r1.log`, `diagnosis-rest-20261207-r1.log`, `diagnosis-wire-20261207-r1.log`, `focused-reference-after-http-disconnect-20261207.log`, `grpc-auth-legacy-after-http-disconnect-20261207.log`, and `standalone-rest-tcp-after-http-disconnect-20261207.log`. Each command used `timeout -k 30s 1200s`; the selector commands are recorded in the correction handoff section.

The earlier HTTP disconnect failures are retained as historical evidence; all required focused and final selectors now pass. The full reactor and packaged topology were not run. The accepted pinned RC scope is preserved. The candidate is ready for independent re-review. No commit was made.
