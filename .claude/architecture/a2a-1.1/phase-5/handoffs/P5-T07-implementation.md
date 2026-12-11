# P5-T07 gRPC public live client implementation checkpoint

This is implementation evidence only. The supplied design handoff remains at
[`P5-T07.md`](P5-T07.md) and is included unchanged in the candidate patch.

## Assignment and base

- Assignment: P5-T07 only; T09 proceeds independently. Do not begin T07a or T07b.
- Start: 2026-12-10 17:34 UTC (approximate from the session start).
- Two-hour backstop: 2026-12-10 19:34 UTC.
- Branch/base: `support/a2a-1.1.0` at
  `0017279b1957f5b88a1e87b0c45971707666b19d`.
- Requested implementation model and role: `gpt-6-luna`, Luna, medium
  reasoning, normal speed. Runtime model/settings metadata was unavailable and
  is not asserted as observed telemetry.
- Astra was not selected. No agents were spawned.
- The policy at `implementation-tasks.md#model-selection-and-token-cost-policy`
  and acceptance `Run limits` were read and followed. Work is within the
  two-hour backstop. After repeated integration failures, stop here for focused
  Sol diagnosis before continuing dependent work.

## Implementation

The gRPC client now has an explicit live-fixture opt-in. On a selected 1.1
transport it builds one generated `SendLiveMessage` call, applies the opener
interceptors once, validates the effective opener before call start, and freezes
endpoint, tenant, version and wire metadata. Later message-only input rejects
conflicting or new wire values locally as NOT_SENT and keeps the call usable.

`GrpcLiveSession` uses call-local response headers for transport readiness,
manual demand, readiness-gated and ordered uplink writes, half-close ordering,
dispatch permits, pre-dispatch encoding, exact evidence correlation and
session/transport cleanup. The scripted tests cover retained-cursor NO_BASELINE
with no uplink, cursorless Task baseline and fresh input, opener rejection,
delayed/missing references, replay/reuse exclusion, taint/permit races, lost
reply, one-call reuse and ordinary channel usability. Metadata tests cover exact
1.1, tenant, authentication, interceptor count and invalid selection without an
RPC.

The genuine duplex integration scenario and fixture profile are present. The
multiversion request-context decorator now explicitly forwards
`onOpenLiveExchange`, because CDI decorators do not forward interface default
methods automatically. The scenario checks task baseline, retained cursor,
cursorless reattach, fresh message update, committed result and one executor
delivery.

No shared SPI or server exchange contract was changed. The supplied design
handoff file was not edited.

## Verification

All Maven runs disabled failure-ignore. Isx uses the same local Maven repository
with the additional `-Dmaven.repo.local=/home/agentuser/.m2/repository` option.

Exact client selector:

```bash
timeout -k 30s 20m mvn -B -ntp -pl client/transport/grpc -am \
  -Dtest=GrpcTransportTest,GrpcChannelMetadataTest,EventStreamObserverTest,Phase3ClientGenerationTest,Phase5GrpcLiveTransportTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false \
  -Dmaven.repo.local=/home/agentuser/.m2/repository test
```

Exact multiversion selector:

```bash
timeout -k 30s 20m mvn -B -ntp -pl tests/multiversion/grpc -am \
  -Dtest=Phase4GRPCCursorTest,Phase3GrpcMutationTest,Phase5GrpcLiveTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false \
  -Dmaven.repo.local=/home/agentuser/.m2/repository verify
```

Focused T06 fixture cross-check:

```bash
timeout -k 30s 8m mvn -B -ntp -pl reference/grpc -am \
  -Dtest=Phase5GrpcLiveIntegrationTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false \
  -Dmaven.repo.local=/home/agentuser/.m2/repository test
```

The exact client gRPC selector passed: **54 tests, 0 failures, 0 errors,
0 skipped**, at approximately 2026-12-10 17:52 UTC. Owning Surefire results:

- `Phase5GrpcLiveTransportTest`: 8/8
- `GrpcChannelMetadataTest`: 6/6
- `GrpcTransportTest`: 25/25
- `EventStreamObserverTest`: 5/5
- `Phase3ClientGenerationTest`: 10/10

The exact multiversion gRPC `verify` selector was rerun against the current
candidate at 18:05:47 UTC. It **failed** with failure-ignore disabled. Surefire
ran all three selected classes (34 total, 1 failure, 1 error, 32 skipped):

- `Phase3GrpcMutationTest`: Quarkus startup error:
  `Streaming 1.1 is not enabled for discoverable tuple (GRPC, localhost:8081, null, 1.1)`.
- `Phase4GRPCCursorTest`: 10 tests skipped after the Quarkus profile startup
  failure.
- `Phase5GrpcLiveTest`: the diagnostic assertion reports that the injected
  `InMemoryTaskStore.liveCohortEnabled()` is false.

The server exchange received and rejected an opener during earlier integration
attempts. Its narrowed trace reached
`DefaultRequestHandler.planLiveInput()` and then
`LiveExecutorRegistry.reserve()`, which returned false with
`task lease reservation was rejected or shut down`. The P5 profile's injected
`A2AConfigProvider` does return `true` for
`a2a.execution.live-cohort.enabled`, while the injected store remains disabled.
Mirroring T06's standalone profile and explicitly selecting
`MicroProfileConfigProvider` did not change that result. A focused run of T06's
own `Phase5GrpcLiveIntegrationTest` passed 1/1 on the reference gRPC module.

The initial multiversion attempt exposed that `RequestContextProbeDecorator`
returned the interface default unsupported exchange. Forwarding was added, but
the authority mismatch remains. A prior bounded command hit an
`AccessDeniedException` in a generated `target` file because the directory had
root-owned build output; workspace ownership was repaired and subsequent Maven
runs executed as `agentuser`.

Owning reports are in:

- `client/transport/grpc/target/surefire-reports/`
- `tests/multiversion/grpc/target/surefire-reports/`
- `reference/grpc/target/surefire-reports/`

Socket tests did execute. They were not blocked by unavailable sockets.

## Stop and review request

The candidate remains uncommitted. Do not start T07a, T07b or T09. Request a
fresh Sol medium/normal diagnosis and independent review of this patch, focusing
on (1) why the multiversion integration CDI store is constructed with the live
cohort disabled while the config provider reports it enabled, and (2) whether
the Phase 3 startup failure is an unchanged-base profile incompatibility with
private 1.1 fixture exposure. Preserve both failures and their reports; do not
call the multiversion selector passing. After diagnosis, correct only the
assigned T07 integration issue, rerun the exact selectors and the owning
Surefire classes, then obtain a fresh independent Sol review.
