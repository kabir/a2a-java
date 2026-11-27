# P3-T19 progress — gRPC production end-to-end mutation slice

Branch `work/p3-t19` from `827102e1f170d7ca5aa8d9aa8f72ee8045f4ca2e` (== `origin/support/a2a-1.1.0` at start). Started
2026-11-26 23:14 UTC (container clock); first backstop 2026-11-27 01:14 UTC; the container clock then read 08:50 UTC with no work in
between, and the user extended the backstop at 08:53 UTC (deadline 10:53 UTC). Shared status files not touched. T20 not started.
Implementer: Bob's configured model (id/telemetry not observable; no Sol claim; Astra not used).
Maven: `-B -ntp -Dmaven.repo.local=/tmp/p3-t19-m2` (online, private), logs in `/tmp/p3-t19-logs/`.

## Evidence

| Run | Command (after `mvn -B -ntp -Dmaven.repo.local=/tmp/p3-t19-m2`) | Result |
|---|---|---|
| red-e2e-1 (RED at base production) | `-pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest,Phase3GrpcNoUserArtifactsTest -Dsurefire.failIfNoSpecifiedTests=false verify` | exit 1: 26 run, 7 failures, 4 errors, 15 pass (log preserved: `red-e2e-1-preserved.log`) |
| e2e-2 (GREEN) | same | exit 0: Mutation 22/22, NoUserArtifacts 4/4, 0 skips |
| unit-handler | `-pl transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest ... test` | exit 0: `GrpcHandlerTest` 71/71 (0 skips; 74 after corrections) |
| **req1 (plan check 1)** | `-pl transport/grpc,client/transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test` | exit 0: `GrpcHandlerTest` 71, `GrpcErrorMapperTest` 10, grpc `Phase2PublicClientTest` 5, grpc `Phase3ClientGenerationTest` 9 (plus the JSON-RPC namesakes pulled in by `-am`: 19 + 7); 0 failures/skips |
| base1 | `-pl client/base -am -Dtest=Phase3GrpcPublicClientTest ... test` | exit 0: 18/18 |
| **req2 (plan check 2)** | `-pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest -Dsurefire.failIfNoSpecifiedTests=false verify` | exit 0: 22/22, 0 skips, BUILD SUCCESS |
| full-mv | `-pl transport/grpc,client/transport/grpc,client/base,tests/multiversion/grpc,tests/multiversion/jsonrpc -am verify` | BUILD SUCCESS (09:06:19Z, 3943 tests, 0 failures, 0 errors; wrapper exit file missing because the tool timed out the foreground call, the Maven process itself finished). Skips (48, all pre-existing classes): Vert.x SSE 3, `JSONRPCHandlerTest` 1, gRPC Quarkus/multiversion gRPC 9+2 per v1/v0.3 class (reference gRPC, compat-0.3 gRPC, multiversion gRPC). T17 `Phase3JSONRPCMutationTest` 22/22, `Phase3JSONRPCNoUserArtifactsTest` 4/4, `Phase3JSONRPCPublicClientTest` 18/18, JSON-RPC `Phase3ClientGenerationTest` 7/7 still pass. |

Skip attribution: all skipped classes are untouched by this task (`Quarkus*Grpc*Test`, `MultiVersion*GrpcTest`, Vert.x SSE,
`JSONRPCHandlerTest`); I did not re-run them at base to compare counts (same limit as T17).

## Review round 1 corrections (commit `191a300a5`)

First independent review (`reviews/P3-T19-review.md`, candidate `6ae421d23`): Changes required (F1-F3 Medium, F4-F6 Low). Corrections and
evidence (all `-B -ntp -Dmaven.repo.local=/tmp/p3-t19-m2`):

| Run | Command | Result |
|---|---|---|
| unit-handler2 | `-pl transport/grpc -am -Dtest=GrpcHandlerTest ... test` | exit 0, 74/74 |
| mut1 (mutation) | reverted `completed.set(true)` to `completeStream()` and `!= V1_1` to `== V1_0`, same command | 2 failures as intended (`streamErrorTerminatesTheCallExactlyOnce`, `unspecifiedVersionStillRejectsTimelineOnQueries`); source restored |
| req1b | `-pl transport/grpc,client/transport/grpc,client/base -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest,GrpcTransportTest,Phase3GrpcPublicClientTest ... test` | exit 0: GrpcHandlerTest 74, GrpcTransportTest 20, grpc Phase2PublicClientTest 5, grpc Phase3ClientGenerationTest 10, Phase3GrpcPublicClientTest 21; 0 failures/skips |
| full2 | `-pl transport/grpc,client/transport/grpc,client/base,reference/grpc,tests/multiversion/grpc,tests/multiversion/jsonrpc -am verify` | BUILD SUCCESS 10:13:54Z, 3950 tests, 0 failures, 0 errors, 48 skips (same pre-existing skipped classes as before) |
| **req1c (plan check 1, on `191a300a5`)** | exact plan command 1 | exit 0: GrpcHandlerTest 74, GrpcErrorMapperTest 10, grpc Phase2PublicClientTest 5, grpc Phase3ClientGenerationTest 10 (+19+7 JSON-RPC namesakes via `-am`), 0 failures/skips |
| **req2c (plan check 2, on `191a300a5`)** | exact plan command 2 | exit 0: `Phase3GrpcMutationTest` 22/22, 0 skips |

Backstop: user extensions 08:53, 10:06 and 11:33Z (deadline 14:06Z); final full review accepted 14:06Z. At 14:06Z the user added two more hours (extension 4, deadline 16:06Z) to finish the handoff; no check was weakened. Recorded in `/tmp/p3-t19-logs/deadlines.txt`.

## Scenario coverage (gRPC)

`Phase3GrpcMutationTest` runs all 22 `Phase3MutationScenarios` + hooks against the real Quarkus gRPC server, core and in-memory
store through the real public `Client` with an owned managed channel; `Phase3GrpcNoUserArtifactsTest` runs the 4
`Phase3CapabilityScenarios` (user artifacts disabled). Client-only matrices: `Phase3ClientGenerationTest` (grpc, 10, controlled peer,
incl. owned-channel close cancelling a held observation) and `Phase3GrpcPublicClientTest` (client/base, 21).

## Third-review follow-up (D12/D13)

See `decisions-T19.md` D12/D13 and `handoffs/P3-T19.md` (evidence table after HEAD `1d3be6c7e`: req1f, req2f, fullA 3467/0F/42S, fullB 4763/0F/120S, extrasf 3045/0F/5S, five mutation probes, preserved failed attempts). Deadline 14:06Z (extension 11:33Z).

## Not covered / limits (see handoff)

- Message-role validation (N9) is T20; the Android SSE intermittent failure is deferred (both retained from T17).
- Mutation probes: the RED run at base production (RED e2e 11/26 failing tests) plus the probes listed in `handoffs/P3-T19.md` (evidence after D12) and the 21 mutants of the final full review (`reviews/P3-T19-final4-review.md`); two survive as recorded limits (handler unit test does not pin the cancel-callback call, `close(true)` vs `close()`).
- REST and JSON-RPC modules were not changed; the full run above exercises JSON-RPC only as regression.
