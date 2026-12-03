# Phase 4 verification record (P4-T09 evidence index)

Status: **evidence assembled; phase gate not accepted.** This file reports what ran, what it proves and what it does
not prove. It does not claim Phase 4 completion. The acceptance decision needs the independent review and the developer.

Run context: branch `support/a2a-1.1.0`, HEAD `623b95bb0` (T08) plus the **uncommitted** P4-T09 changes listed in
[handoffs/P4-T09.md](handoffs/P4-T09.md). Java 17.0.20.1, Maven 3.10.2, 6 CPUs, 25 GB. Docker is a Podman emulation
(socket `/run/podman/podman.sock`). The logs are in `/tmp/p4t09/` of the sandbox and are not part of the repository; this
file and [evidence/gate-a-surefire-classes.tsv](evidence/gate-a-surefire-classes.tsv) carry the numbers.

## 1. Full build (Java 17, clean install)

Command: `mvn -B -ntp clean install` (whole reactor, run once). Log `/tmp/p4t09/gate-a-full.log`
(SHA-256 `5a370f6c4c87654e66107602524c26fb393ed7dc34f8d80d3a19cca4ebdb18e4`). The root `test.log` was not used and does not exist.

| Check | Result |
| --- | --- |
| Maven result | `BUILD SUCCESS`, total 26:14 min (wall 1575 s, `2026-12-03T16:35:57Z` to `17:02:12Z`), exit 0 |
| Reactor | 83 modules `SUCCESS` |
| Tests, sum of the 57 module summaries in the log (Surefire and the one Failsafe run) | **5,680 run, 0 failures, 0 errors, 121 skipped** |
| Same total from the 427 XML reports (426 Surefire + 1 Failsafe `OpenTelemetryA2AIT` 9) | 5,680 / 0 / 0 / 121. Per class: [evidence/gate-a-surefire-classes.tsv](evidence/gate-a-surefire-classes.tsv) |
| Docker-backed tests | **All executed, none skipped** (table below) |
| Phase 3 checkpoint for comparison | 5,274 run, 0 failures, 0 errors, 121 skipped |

The earlier environment fault and its fix are in section 6.

### 1.1 Docker-dependent classes (all executed in the same log)

| Module | Class | Run / failed / errors / skipped |
| --- | --- | --- |
| `extras/task-store-database-jpa` | `JpaLongPollAuthorityH2Test` | 2 / 0 / 0 / 0 |
| | `JpaLongPollAuthorityPostgresTest` | 2 / 0 / 0 / 0 |
| | `JpaLongPollBootstrapTest` | 1 / 0 / 0 / 0 |
| | `JpaAtomicTaskMutationMySqlTest`, `JpaAtomicTaskMutationPostgresTest` | 2 / 0 / 0 / 0 each |
| | `JpaTaskAuthorizationMySqlTest`, `JpaTaskAuthorizationPostgresTest` | 6 and 5, 0 / 0 / 0 |
| | `JpaWriterFencePostgresTest` | 3 / 0 / 0 / 0 |
| | `JpaDatabaseTaskStoreTest`, `JpaDatabaseTaskStoreIntegrationTest`, `JpaMaterializationEnrollmentTest`, `JpaWebhookDispatchGateTest` and the other `Jpa*` classes | all 0 skipped (see the TSV) |
| `extras/push-notification-config-store-database-jpa` | `JpaPushConfigDeliveryVersionPostgresRestartTest` | 1 / 0 / 0 / 0 |
| | `JpaPushConfigDeliveryVersionTest` | 8 / 0 / 0 / 0 |
| | `JpaDatabasePushNotificationConfigStoreIntegrationTest` | 21 / 0 / 0 / 0 |
| | `JpaPushNotificationConfigStoreTest` | 17 / 0 / 0 / **1** (pre-existing `@Disabled`, token auth; not Docker) |
| `extras/queue-manager-replicated/tests-multi-instance/tests` | `Phase3AuthorityMultiInstanceTest` | 12 / 0 / 0 / 0 |
| | `Phase4CrossNodeMultiInstanceTest` | 2 / 0 / 0 / 0 |
| | `MultiInstanceReplicationTest` | 2 / 0 / 0 / 0 |
| `extras/queue-manager-replicated/tests-single-instance` | `KafkaReplicationIntegrationTest` | 4 / 0 / 0 / 0 |

### 1.2 Every skipped test, grouped by reason (121)

| Reason | Count | Where |
| --- | --- | --- |
| Assumption failed: "JSONRPC-specific test" (`AbstractA2AServerTest` / `AbstractA2AServerServerTest_v0_3`, nine JSON-RPC wire cases that a REST or gRPC binding cannot run) | **108** | 9 each in `QuarkusA2ARest{Jdk,Vertx,Android}Test` (`reference/rest`, `compat-0.3/reference/rest`: 6 classes, 54), `QuarkusA2AGrpcTest` and `QuarkusA2AGrpc_v0_3_Test` (18), `MultiVersionGrpcTest` and `MultiVersion_v0_3_GrpcTest` (18), `MultiVersionRestTest` and `MultiVersion_v0_3_RestTest` (18) |
| Pre-existing `@Disabled` | **10** | `JSONRPCHandlerTest.testDefaultRequestHandlerWithCustomComponents` (1); `testGetAgentCardIsPublic` and `testBasicAuthWorksViaHttp` in the four gRPC `*WithAuthTest` classes (`QuarkusA2AGrpcWithAuthTest`, `QuarkusA2AGrpc_v0_3_WithAuthTest`, `MultiVersionGrpcWithAuthTest`, `MultiVersion_v0_3_GrpcWithAuthTest`) (8); `JpaPushNotificationConfigStoreTest.testSendNotificationWithToken` (1, "Token authentication is not yet implemented") |
| Assumption failed: "Implementation does not support SSEParserConfig" | **3** | `VertxA2AHttpClientSSETest` |
| Docker or Testcontainers unavailable | **0** | none |
| Missing runtime | **0** | none |

108 + 10 + 3 = 121.

**Comparison with Phase 3 (121 skipped):** the count is identical. Phase 3 did not record a per-class list, so the
comparison is by count and by reason. All 121 are assumption or `@Disabled` skips of tests that existed before Phase 4; no test
that Phase 4 added is skipped. The 406 additional tests (5,680 against 5,274) come from the Phase 4 work (only
documentation commits lie between the Phase 3 head and the Phase 4 base) plus the P4-T09 tests; I did not count them test
by test. I could not diff the two skipped lists test by test, because Phase 3 kept none.

### 1.3 Module totals

| Module | Classes | Run | Failed | Errors | Skipped |
| --- | --- | --- | --- | --- | --- |
| `client/base` | 22 | 276 | 0 | 0 | 0 |
| `client/transport/grpc` | 13 | 96 | 0 | 0 | 0 |
| `client/transport/jsonrpc` | 15 | 109 | 0 | 0 | 0 |
| `client/transport/rest` | 8 | 107 | 0 | 0 | 0 |
| `client/transport/spi` | 5 | 48 | 0 | 0 | 0 |
| `common` | 3 | 19 | 0 | 0 | 0 |
| `compat-0.3/client/base` | 4 | 28 | 0 | 0 | 0 |
| `compat-0.3/client/transport/grpc` | 2 | 21 | 0 | 0 | 0 |
| `compat-0.3/client/transport/jsonrpc` | 6 | 42 | 0 | 0 | 0 |
| `compat-0.3/client/transport/rest` | 3 | 28 | 0 | 0 | 0 |
| `compat-0.3/client/transport/spi` | 2 | 25 | 0 | 0 | 0 |
| `compat-0.3/reference/grpc` | 5 | 53 | 0 | 0 | 11 |
| `compat-0.3/reference/jsonrpc` | 8 | 196 | 0 | 0 | 0 |
| `compat-0.3/reference/rest` | 8 | 200 | 0 | 0 | 27 |
| `compat-0.3/server-conversion` | 6 | 27 | 0 | 0 | 0 |
| `compat-0.3/spec-grpc` | 3 | 25 | 0 | 0 | 0 |
| `compat-0.3/spec` | 6 | 64 | 0 | 0 | 0 |
| `compat-0.3/transport/grpc` | 1 | 22 | 0 | 0 | 0 |
| `compat-0.3/transport/jsonrpc` | 2 | 46 | 0 | 0 | 0 |
| `compat-0.3/transport/rest` | 1 | 44 | 0 | 0 | 0 |
| `examples/stream-lifecycle/server` | 1 | 3 | 0 | 0 | 0 |
| `extras/http-client-android` | 12 | 147 | 0 | 0 | 0 |
| `extras/http-client-cdi` | 2 | 13 | 0 | 0 | 0 |
| `extras/http-client-vertx` | 8 | 91 | 0 | 0 | 3 |
| `extras/multitenancy/tests/grpc` | 1 | 11 | 0 | 0 | 0 |
| `extras/multitenancy/tests/jsonrpc` | 1 | 15 | 0 | 0 | 0 |
| `extras/multitenancy/tests/rest` | 1 | 15 | 0 | 0 | 0 |
| `extras/multitenancy/tests/router-unit` | 2 | 23 | 0 | 0 | 0 |
| `extras/opentelemetry/client-propagation` | 2 | 10 | 0 | 0 | 0 |
| `extras/opentelemetry/client` | 2 | 35 | 0 | 0 | 0 |
| `extras/opentelemetry/common` | 1 | 4 | 0 | 0 | 0 |
| `extras/opentelemetry/integration-tests (failsafe)` | 1 | 9 | 0 | 0 | 0 |
| `extras/opentelemetry/integration-tests` | 3 | 13 | 0 | 0 | 0 |
| `extras/opentelemetry/server` | 4 | 64 | 0 | 0 | 0 |
| `extras/push-notification-config-store-database-jpa` | 4 | 47 | 0 | 0 | 1 |
| `extras/queue-manager-replicated/core` | 3 | 58 | 0 | 0 | 0 |
| `extras/queue-manager-replicated/replication-mp-reactive` | 1 | 7 | 0 | 0 | 0 |
| `extras/queue-manager-replicated/tests-multi-instance/tests` | 3 | 16 | 0 | 0 | 0 |
| `extras/queue-manager-replicated/tests-single-instance` | 2 | 5 | 0 | 0 | 0 |
| `extras/task-store-database-jpa` | 20 | 111 | 0 | 0 | 0 |
| `http-client` | 10 | 205 | 0 | 0 | 0 |
| `integrations/microprofile-config` | 1 | 10 | 0 | 0 | 0 |
| `jsonrpc-common` | 10 | 114 | 0 | 0 | 0 |
| `reference/common` | 6 | 61 | 0 | 0 | 0 |
| `reference/grpc` | 7 | 77 | 0 | 0 | 11 |
| `reference/jsonrpc` | 11 | 254 | 0 | 0 | 0 |
| `reference/multiversion-rest` | 1 | 6 | 0 | 0 | 0 |
| `reference/rest` | 13 | 312 | 0 | 0 | 27 |
| `server-common` | 74 | 1264 | 0 | 0 | 0 |
| `spec-grpc` | 12 | 186 | 0 | 0 | 0 |
| `spec` | 25 | 171 | 0 | 0 | 0 |
| `tests/multiversion/grpc` | 18 | 183 | 0 | 0 | 22 |
| `tests/multiversion/jsonrpc` | 17 | 186 | 0 | 0 | 0 |
| `tests/multiversion/rest` | 20 | 194 | 0 | 0 | 18 |
| `transport/grpc` | 2 | 89 | 0 | 0 | 0 |
| `transport/jsonrpc` | 1 | 87 | 0 | 0 | 1 |
| `transport/rest` | 2 | 108 | 0 | 0 | 0 |

The OpenTelemetry integration module reports through Failsafe (`failsafe-reports`), so it has no Surefire XML.

## 2. T13 multi-instance suite, re-run unchanged on the final sources

Command: `mvn -B -ntp -pl extras/queue-manager-replicated/tests-multi-instance/tests -am -Dtest='Phase3AuthorityMultiInstanceTest,Phase4CrossNodeMultiInstanceTest' -Dsurefire.failIfNoSpecifiedTests=false verify`.
The quarkus-app modules were packaged by the full build of section 1 in the same sandbox, so no separate `package` ran.
Log `/tmp/p4t09/gate-b-multi-instance.log` (SHA-256 `c853b2b7258d60cf75841ed00fcd7107aef4bd0c116a75956fcc87ee130f2409`),
wall 250 s (`17:05:36Z` to `17:09:46Z`), exit 0.

| Class | Run | Failed | Errors | Skipped | Time |
| --- | --- | --- | --- | --- | --- |
| `Phase3AuthorityMultiInstanceTest` | 12 | 0 | 0 | 0 | 216.5 s |
| `Phase4CrossNodeMultiInstanceTest` | 2 | 0 | 0 | 0 | 31.4 s |
| Total | **14** | 0 | 0 | **0** | |

`Phase4CrossNodeMultiInstanceTest` passed on its first run in this sandbox; no rerun was needed. The same two tests also
ran inside the full build (section 1, 12 and 2 again, 0 failures). Two runs of a concurrency test in two sandboxes are not
proof against a rare flake.

## 3. Trace to test map (latest executed counts: section 1, `gate-a-surefire-classes.tsv`)

Counts are the class totals from the full build (all methods of the class, not only the trace). "Wire" means the suite
drives a real JSON-RPC, REST or gRPC server through the public client.

| Trace | Test classes (executed) | Layer | Task |
| --- | --- | --- | --- |
| R1 commit races subscribe attach | `ObserveTaskReplayTest` (25), `CommittedBatchTapTest` (7) | server-common | T01 |
| R2 cursor retained: strictly after, no opening Task | `ObserveTaskReplayTest` (25); wire: `Phase4JSONRPCCursorTest` (10), `Phase4RESTCursorTest` (10), `Phase4GRPCCursorTest` (10); transport: `JSONRPCCursorTransportTest` (3), `Phase3ClientGenerationTest` in the JSON-RPC (7), REST (13) and gRPC (10) client transports (cursor sent, 0 included) | server-common; wire | T01, T06, T08 |
| R3 expired, unavailable, restart, above head: snapshot | `ObserveTaskReplayTest`, `PublicationGapRecoveryTest` (49, active stream); wire: the three `Phase4*CursorTest` (above-head only); node level: `Phase4CrossNodeMultiInstanceTest` R9b (2) | server-common; wire; real infra | T01, T02, T07, T08 |
| R4 retention bound, eviction during attach | `CommittedEventLogTest` (21), `ObserveTaskReplayTest` | server-common | T01 |
| R5 terminal subscribe rejected; terminal during replay | `ObserveTaskReplayTest`; wire: the three `Phase4*CursorTest` | server-common; wire | T01, T06, T08 |
| R6 replay is never a mutation | `ObserveTaskReplayTest`, `PublicationGapRecoveryTest` (`gapRecoveryCreatesNoMutationTaskFailureWebhookOrReplication`) | server-common | T01, T02 |
| R7 lost terminal publication: bounded close | `PublicationGapRecoveryTest` (49); wire: the three `Phase4*CursorTest` (`lostTerminalPublicationEndsObservationWithinBound...`, bounded close asserted; the wire scenario accepts a COMPLETED or a FAILED/`InternalError` outcome, see section 5, item 13) | server-common; wire | T02, T06, T08 |
| R8 0.3/1.0 observer on the same task | `ObserveTaskReplayTest`; wire: the three `Phase4*CursorTest` (`mixedVersionObserversOnSameTask...`, update kinds only) | server-common; wire | T01, T06, T08 |
| R9 cross node | `Phase4CrossNodeMultiInstanceTest` (2: R9a node A commit wakes node B's waiter; R9b cursor retained on one node only) | real infra (Kafka, PostgreSQL, two Quarkus apps) | T07 |
| L1 below, equal, above | `LongPollWaitersTest` (28), `LongPollGetTaskTest` (14); wire: `Phase4JSONRPCLongPollTest` (11), `Phase4RESTLongPollTest` (11), `Phase4GRPCLongPollTest` (11) | server-common; wire | T03, T06, T08 |
| L2 no lost wakeup | `LongPollWaitersTest` | server-common | T03 |
| L3 timeout, disconnect, cancel, terminal, no leak | `LongPollWaitersTest`, `LongPollGetTaskTest`; wire: the three `Phase4*LongPollTest`; disconnect: `A2AServerRoutesDisconnectTest` (REST 3, JSON-RPC 3), `VertxSecurityHelperDisconnectTest` (6), `GrpcHandlerTest` (85, cancel and rejection cases); gRPC wait and context: `Phase4GRPCAuthenticatedLongPollTest` (3), `QuarkusGrpcHandlerLongPollExecutorTest` (1) | server-common; wire; handler | T03, T06, T08, T09 |
| L4 authorization on register and wake | `LongPollWaitersTest`, `LongPollGetTaskTest` (denied first read, recheck, revoked on wake); wire: unknown task and (gRPC) owner and non-owner in `Phase4GRPCAuthenticatedLongPollTest` | server-common only for the wake | T03, T08 |
| L5 capacity | `LongPollWaitersTest`, `LongPollGetTaskTest`; wire: `Phase4RESTLongPollCapacityTest` (1), `Phase4GRPCLongPollCapacityTest` (1) | server-common; wire (REST, gRPC) | T03, T09 |
| L6 shared authority wakes or times out a waiter | `JpaLongPollAuthorityH2Test` (2), `JpaLongPollAuthorityPostgresTest` (2), `JpaLongPollBootstrapTest` (1), `LongPollWaitersTest`; real infra: `Phase4CrossNodeMultiInstanceTest` R9a (2) | JPA store; real infra | T03, T07 |
| W1 create: explicit kept, request version, invalid rejected | `PushConfigDeliveryVersionStoreTest` (24), `DefaultRequestHandlerDeliveryVersionTest` (41), `JpaPushConfigDeliveryVersionTest` (8); wire: the three `Phase4*LongPollTest` (create-config scenarios) | server-common; JPA; wire | T04, T06, T08 |
| W2 existing config keeps its version; conflicts rejected | the same classes, plus `JpaPushConfigDeliveryVersionPostgresRestartTest` (1) | server-common; JPA | T04 |
| W3 round trip and restart | the same classes; `JpaPushConfigDeliveryVersionPostgresRestartTest` (1, PostgreSQL restart); wire: `Phase4*LongPollTest` | store; wire | T04, T06, T08 |
| W4 mixed versions, suppression before the formatter | `PushNotificationSenderTest` (51), `WebhookDeliveryVersionTest` (30), `JpaPushConfigDeliveryVersionTest` (sender case) | server-common; JPA | T04 |
| W5 enrollment ordering and cross-writer dispatch unchanged | `TaskEnrollmentCoordinatorTest` (15), `OrderedWebhookDispatcherTest` (31), `MainEventBusProcessorPushNotificationOrderTest` (8), `JpaWebhookDispatchGateTest` (6), `JpaMaterializationEnrollmentTest` (8), `Phase3AuthorityMultiInstanceTest` (12) | regression | T04, T07 |
| C1 cursor with no baseline | `ClientObservationCoreTest` (24) | client, fake transport | T05 |
| C2 history and timeline windows | `ClientObservationCoreTest` | client | T05 |
| C3 unknown timeline entry or frame | `ClientObservationCoreTest` | client | T05 |
| C4 replacement snapshot replaces; taint kept | `ClientObservationCoreTest`; wire: `Phase4*CursorTest` (replacement snapshot at attach) | client; wire | T05, T06, T08 |
| C5 races, cancel, deadline, no `cancelTask`, long-poll cancel | `ClientObservationCoreTest`, `ClientInputPolicyTest` (6); transports: `JSONRPCLongPollTransportTest` (7), `RestLongPollTransportTest` (8), `GrpcLongPollTransportTest` (9); wire: `Phase4*LongPollTest` (cancel and close) | client; wire | T05, T06, T08 |
| C6 OpenTelemetry client wrappers and custom providers | `VersionedWrapperTest` in `extras/opentelemetry/client` (7) and `client-propagation` (8); `CustomProviderMigrationTest` (5); server side: `OpenTelemetryRequestHandlerDecoratorTest` (44) | wrapper | T05, T01 |

## 4. Acceptance rows A06, A09 and A12

### A06 Persistence and publication under concurrency and failure (Phase 4 part: R6, R7, R9, W5)

**Verdict: supported for the Phase 4 scope; not claimed for the whole row.** Replay and gap recovery are reads (R6 proves
no mutation, no webhook, no replication and no new generation), and a lost terminal publication ends in a bounded close
with `InternalError` and a `GetTask` hint on the server-common path (asserted) and, on the wire, with a bounded close (asserted) whose `InternalError` outcome was observed in T08 for REST and gRPC but is not asserted by the wire scenario, which accepts either outcome (R7). The cross-node
check on two real Quarkus nodes with Kafka and PostgreSQL passed (R9, 2 of 2, 14 of 14 with Phase 3), and the Phase 3
authority suite still passes unchanged. The durable-recovery profile is not promised and is not tested (A2 in the deferred
list). A06 as a whole also belongs to Phase 3 evidence and is not re-argued here.

### A09 Subscription and long-poll observation without handover races

**Verdict: supported at server-common, JSON-RPC, REST and gRPC for the listed cases, with the gaps in section 5.** The
deterministic server-common tests cover R1 to R5, L1 to L5 and the generation below, equal and above cases. The three wire
bindings repeat the public-client cases (cursor, long-poll, cancel, timeout, terminal, lost publication), and the real
two-node suite covers the cross-node wake and the cursor retained on one node only. Public client APIs carry the cursor and
`currentGeneration` and expose cancellation (C1 to C5). **Not proven:** the positive replicated-log cursor case, L4 on a
wake over a wire, and the mid-stream snapshot (D1, a deliberate bounded close instead).

### A12 Webhook delivery version is stable per configuration

**Verdict: supported.** W1 to W4 are covered at the store, handler, sender and JPA levels (H2 and PostgreSQL, with a real
PostgreSQL restart), W5 as regression, and the three wire bindings round-trip create, get and list under the selected
contract. Selected 1.0 still rejects the field before any write. Two limits: a custom `PushNotificationConfigStore`
that implements only the 1-argument `setInfo` never persists a non-1.0 version (documented, see
[api-migration.md](api-migration.md) row 3), and the stored version of a configuration cannot be changed in place (a
conflicting explicit version is rejected; delete and recreate).

## 5. What is NOT proven

1. **Positive replicated-log cursor case.** Replay strictly after a retained cursor **across nodes** is untested on
   JSON-RPC, REST and gRPC. R2 is proven on one node. R9b proves only that a cursor retained on one node falls back to a
   snapshot on the other.
2. **R3 is above-head only at the public level.** The wire suites assert the above-head cursor. Expired and unknown
   cursors are covered at server-common and at node level (R9b), not by a public-client test per binding.
3. **L4 on a wake is proven at server-common only.** A revocation during a wait is not exercised through any wire. The
   wires show the owner and non-owner read on the initial call (gRPC) and the unknown-task error.
4. **Capacity.** The capacity `InternalError` is wire-verified for REST (HTTP 500) and gRPC (`INTERNAL`), not for
   JSON-RPC. There is **no per-task or per-caller waiter cap** (T03 U8); one caller can fill the node-wide cap.
5. **gRPC threading.** The gRPC long-poll runs on the Quarkus worker pool with a propagated `ThreadContext`, and
   `max-waiters` bounds blocked worker threads that the REST and JSON-RPC blocking routes also use (T08 review note).
   Only registered waiters count against `max-waiters` (default 1024); reads queued in the executor and not yet
   registered are not counted. The default worker-pool size was not verified and the repo sets no thread-pool property,
   so if the pool is smaller than `max-waiters` the long-polls can starve the other blocking routes. Keep
   `max-waiters` well below the pool size (deferred list K3; T09 review F4).
6. **A disconnect before the waiter registers** is not seen; that wait ends at `max-wait`.
7. **`getTaskDecoded`** (the blocking read behind `Client.getTask` with `currentGeneration`) has no local deadline on REST and gRPC.
8. **Client 90 s deadline versus a server `max-wait` above about 85 s** ends the client's poll with a deadline failure.
9. **Gap-replay events are canonical** for 0.3 and 1.0 observers, without the legacy Task-summary shaping (T01+T02
   review U1); no wire test covers a legacy observer with a gap replay.
10. **The log is node-local, in memory and on by default** (review U3). Its cost (a JSON encoding of every committed
    batch on the event-bus thread, up to 64 MiB retained) was not measured.
11. **Not run in T09:** the TCK, the Phase 0 legacy fixture harness and the API probes. The full Maven build was run; the
    other Phase 3 evidence groups were not repeated. **Waived by the developer** (instruction in the Bob session of 2026-12-03: "We can waive F6"; the waiver covers the P4-T09 gate only, and no run was made). Re-run them if a later phase needs the evidence
    (deferred list K15; T09 review F6).
12. **Model identity** of the sessions that wrote and reviewed T01 to T09 is not verifiable in this sandbox. No Sol
    audit is claimed.
13. **R7 on the wire accepts two outcomes** (COMPLETED or FAILED with `InternalError`, `Phase4CursorScenarios`; T07
    review N-R7). Only stdout records the branch. T08 observed the `InternalError` with a `GetTask` hint (REST 744 ms,
    gRPC 805 ms); the T09 gate did not record the branch, so the `InternalError` outcome on the wire is observed, not asserted.
14. **R8 on the wire covers update kinds only**; a legacy observer with a gap replay has no wire test (item 9).
15. **The version guards are aligned after the gate, but not re-gated.** By developer decision on review F3, JSON-RPC now rejects `currentGeneration` and a create-configuration delivery version for any policy other than V1_1, like REST and gRPC (`JSONRPCHandler` 2 lines; new test `selected03PolicyCurrentGenerationAndCreateConfigDeliveryVersionAreRejectedBeforeCustomHandler`; transport and JSON-RPC wire modules re-run: 88, 254 and 186 tests, 0 failures). **This production change was made after the 3a and 3b gate runs, so "5,680 passed on the final tree" is not true.** The changed module and its dependents were run after it (adjudication Q7): `transport/jsonrpc` 88, `reference/jsonrpc` 254, `tests/multiversion/jsonrpc` 186, the two JPA store modules 47 and 111, OpenTelemetry integration 13 + 9, multitenancy JSON-RPC 15; 0 failures (`evidence/gate-run-summaries.md`). Not re-run: the Kafka single-instance tests and the multi-instance 14. The full build is required again in Phase 6. Still not uniform: the gRPC cursor is rejected for V1_0 only, and the delivery version inside a send request is V1_0-only on all three (deferred list K11).
16. **Evidence retention.** The raw T09 logs are copied to `evidence/logs/` (uncommitted working-tree files). The repo also holds hashes, counts and
    the trimmed summaries in `evidence/` (deferred list K16). Test classes with a time bound have small flake margins:
    the capacity tests assert a wake in under 3 s, and R9a asserts at most 10,250 ms.

## 6. Flake investigation and environment fault

### 6.1 `PushNotificationSenderTest.standardAbortPolicyRejectionsReleaseShellCapacityForLaterHealthyDispatch`

Reproduced, cause is a **test timing assumption**, not production. Logs `s2-*.log` in `/tmp/p4t09/`.

| Attempt | Command shape | Result |
| --- | --- | --- |
| RED, before the fix | `@RepeatedTest(20)` on that one method (temporary), `-pl server-common -am`, focused selector | **14 of 20 failed** at `:211` (`expected: <true> but was: <false>`). Repetitions 1 and 2 passed. `s2-isolation-repeat20.log` |
| RED under load | the same with `@RepeatedTest(200)` and 8 busy processes on 6 CPUs | **157 of 200 failed**. `s2-unfixed-repeat200-load.log` |
| GREEN after the fix | `@RepeatedTest(20)` | 20 of 20 pass. `s2-fixed-repeat20.log` |
| GREEN under load | `@RepeatedTest(200)`, 8 busy processes | 200 of 200 pass. `s2-fixed-repeat200-load.log` |
| Whole module under load | 5 runs of every `org/a2aproject/sdk/server/**/*Test` class (1,264 tests each) with 6 busy processes, fixed test | 5 of 5 `BUILD SUCCESS`, 1,264 run, 0 failures; `PushNotificationSenderTest` 51 of 51 each time. `s2-module-load-1..5.log` |

Cause: the test builds a one-thread `ThreadPoolExecutor` on a `SynchronousQueue` (no buffering) and occupies it, then
calls `releaseExecutor.countDown()` and **immediately** submits a healthy dispatch. `SynchronousQueue.offer` succeeds
only if the pool thread is already parked on the queue. In the window between the occupant returning and the thread
parking, `offer` fails and the pool, as `AbortPolicy` demands, rejects; the sender correctly reports `false`, and the
assertion expecting `true` fails. A fresh JVM usually wins the race on its first call (which is why three isolated
single runs passed), a warmed-up JVM or a loaded machine loses it. The 1,030 rejected calls before the release are
correct and unchanged.

Fix (test only): the test's queue is a `SynchronousQueue` subclass whose `offer(task)` waits up to 5 s for the worker
once a flag, set just before the release, says the occupant is let go. Before the flag it behaves as before, so the 1,030
rejections are unchanged. No production file changed. The new wait is a bounded hand-off, not a sleep.

### 6.2 Environment fault before the full build

The first attempt to pull `postgres:16` failed with `short-name resolution enforced but cannot prompt without a TTY`
(Podman refuses unqualified image names). A user-level `~/.config/containers/registries.conf` (added, and left in place)
did not change the result. Fix: the images the tests reference were pulled with their fully qualified names and tagged
with the short names
(`postgres:16`, `postgres:16-alpine`, `mysql:8.0`), and `mirror.gcr.io/apache/kafka:4.2.0` and
`mirror.gcr.io/eclipse-temurin:17-jre-jammy` were pulled. A single focused Docker test
(`JpaPushConfigDeliveryVersionPostgresRestartTest`, 1 of 1, 0 skipped) confirmed that Docker executes before the full build was started.
After that the full build ran once and passed; no part of it was rerun.

## 7. Tests added or changed in P4-T09 (tests only up to the gate; one production change after it, see section 5 item 15)

| Test | Fails without the code it covers? | Mutation probe |
| --- | --- | --- |
| `Phase4GRPCAuthenticatedLongPollTest` two waiting-path cases (a poll woken by a second call; a poll that waits the full `max-wait`) | Yes | `return workers;` instead of the `ThreadContext` wrapper in `QuarkusGrpcHandler.getLongPollExecutor`: all 3 tests of the class failed or errored |
| `GrpcHandlerTest.anExecutorThatRejectsTheLongPollReadFailsTheCallAndDisarmsTheDisconnectWatch` | Yes | removing `disarmDisconnectWatch.run()` in the rejection branch: exactly that test failed ("expected 0 but was 1") |
| `QuarkusGrpcHandlerLongPollExecutorTest` (new) | Yes | the same `ThreadContext` mutation: "expected call-... but was inactive" |
| `Phase4RESTLongPollCapacityTest`, `Phase4GRPCLongPollCapacityTest` (new, profile `a2a.long-poll.max-waiters=1`) | Yes | capacity check replaced by `false` in `LongPollWaiters.poll`: both failed |
| `PushNotificationSenderTest` (fix of a test timing assumption) | RED 14 of 20 before the fix | n/a |
| `JSONRPCHandlerTest.selected03PolicyCurrentGenerationAndCreateConfigDeliveryVersionAreRejectedBeforeCustomHandler` (after the review, with the F3 guard change) | Yes | RED with the guard at `V1_0`: the 0.3 call reached the custom handler (`InternalError` from its default); GREEN after the change (log `s6-jsonrpc-guard-red.log`, `s6-jsonrpc-guard-green.log`) |

Test-hook changes: `Phase4ScenarioSupport.waitersOf` is now `public static`, and `RequestContextProbeDecorator` records the
context when `onGetTask` returns. Neither adds production behaviour. No production hook was needed, so item 1e of the task
("not covered") is empty. All mutations were restored and verified by `md5sum` and a `TEMP-MUTATION` count of 0.

## Gate status

Not closed by this file. Open, by design:

- **Independent review** by a fresh-context reviewer who reads the real diff of T01 to T09 and these evidence files.
- **Developer decisions** listed in [evidence/deferred-and-known-limits.md](evidence/deferred-and-known-limits.md), section E
  (default-on log, the missing per-task cap, the capacity error code, the cross-node cursor evidence gap).
- **Commit:** none made. Commits need developer approval and the GitHub issue association answer.
 [evidence/deferred-and-known-limits.md](evidence/deferred-and-known-limits.md), section E
  (default-on log, the missing per-task cap, the capacity error code, the cross-node cursor evidence gap).
- **Commit:** none made. Commits need developer approval and the GitHub issue association answer.
