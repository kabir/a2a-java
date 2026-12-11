# P5-T07 fixture correction and genuine-duplex evidence

This is the implementation evidence for the separate correction assignment.
The supplied [design handoff](P5-T07.md), original
[implementation evidence](P5-T07-implementation.md), and
[diagnosis handoff](P5-T07-diagnosis.md) are preserved as separate files.

## Assignment and snapshot provenance

- Scope: P5-T07 fixture correction and genuine-duplex tests only. T09
  proceeded independently. T07a, T07b, T08a, REST exposure, and wire gates
  remain open.
- Branch and base: `support/a2a-1.1.0`,
  `0017279b1957f5b88a1e87b0c45971707666b19d`.
- The post-diagnosis tracked-plus-untracked snapshot was verified as
  `e671e3b955b4272a89977c0e1eee21316fbb4fe5` using the saved temporary index
  `/tmp/p5-t07-correction-start.index`. This snapshot includes the three
  pre-existing documentation changes in `implementation-progress.md`,
  `task-list.md`, and `P5-T07-diagnosis.md`; they remain in the candidate.
- The earlier implementation snapshot was
  `aea3d6d42f447d7aaa2a6a997ea837f52dd97cc7`.
- Requested role: Luna medium/normal implementation. Runtime model metadata
  was unavailable; this is requested role, not verified telemetry. Astra was
  prohibited; no agents/workers were used.
- The acceptance Run limits were followed, including the two-hour assignment
  backstop and bounded Maven runs. The corrected candidate is uncommitted.

## Correction

`Phase5GRPCBarrierTaskStore` now declares an explicit `@Inject` constructor
that forwards `@Any Instance<TaskAuthorizationProvider>`,
`InMemoryWebhookDispatchGate`, and `A2AConfigProvider` to the three-argument
`InMemoryTaskStore` constructor. The live-cohort property is set only by
`Phase5GrpcLiveTestProfile`. The non-live
`Phase5GrpcDefaultOffTestProfile` omits it and its test confirms that Arc
selected the barrier store and that its final live-cohort flag is false. The
live fixture asserts both that the provider sees the enabled property and that
the selected store is live-enabled.

`RequestContextProbeDecorator.onOpenLiveExchange` continues to forward to the
delegate. Its wrapper forwards exchange operations and emits attach/release
signals around the real exchange. A global gRPC server interceptor counts the
actual `SendLiveMessage` opener and subsequent frames, holds the opener behind
an early-header barrier when requested, and signals server-side half-close and
release.

The public SDK integration first opens a message-only task and waits for its
Task baseline and executor readiness. On a retained-cursor Subscribe it waits
for the server attach signal and public readiness, asserts `NO_BASELINE`,
queues a distinct message with a bounded timeout, and requires `NOT_SENT`,
`PRE_DISPATCH`, and `TimeoutException` while observation remains open. After
half-close is observed by the server, it confirms one Subscribe opener, zero
subsequent frames, and zero executor deliveries. It closes that observation
without stopping the original executor, explicitly reattaches without a
cursor, waits for the authoritative Task baseline, and sends a different fresh
ID. Through half-close and release, the test confirms one message frame, one
executor delivery, one authoritative update for that task and ID, and
`COMMITTED` with `EXACT_MESSAGE_UPDATE`.

The same wire probe covers response headers arriving before a rejected
Subscribe opener. The test queues input while the server opener is held,
releases the opener into definitive rejection, and verifies `NOT_SENT`, failed
observation, and an opener-only wire trace. This exposed that the client did
not fail an unbound Subscribe observation after receiving its definitive
`StreamError`; `GrpcLiveSession` now publishes that decoded error and then
fails observation when no opening evidence bound the session. The scripted
peer test covers this ordering. The internal deferred fixture-control hook
uses a narrow `@PermitAll` so an authenticated stream's deferred callback can
resume without an active request context; public RPC entrypoints remain
authenticated. No SPI or exchange contract changed.

## Exact commands and results

All commands used Temurin 17.0.20.1, Maven 3.10.2, the shared local Maven
repository, and `-Dmaven.test.failure.ignore=false`. Exact report text/XML files
are archived under `/tmp/p5-t07-correction-evidence/surefire/`; the owning
module paths are also listed below.

Isolated genuine-duplex integration, required lifecycle `verify`:

```bash
timeout -k 30s 20m mvn -B -ntp -pl tests/multiversion/grpc -am -Dtest=Phase5GrpcLiveTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false -Dmaven.repo.local=/home/agentuser/.m2/repository verify
```

Result: exit 0; `Phase5GrpcLiveTest` 2 run, 0 failures, 0 errors, 0 skipped.
Owner: `tests/multiversion/grpc/target/surefire-reports/`.

Default-off verification for the non-live fixture:

```bash
timeout -k 30s 8m mvn -B -ntp -pl tests/multiversion/grpc -am -Dtest=Phase5GrpcDefaultOffTaskStoreTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false -Dmaven.repo.local=/home/agentuser/.m2/repository test
```

Result: exit 0; 1 run, 0 failures, 0 errors, 0 skipped. Owner:
`tests/multiversion/grpc/target/surefire-reports/`.

Exact client selector from the design handoff:

```bash
timeout -k 30s 20m mvn -B -ntp -pl client/transport/grpc -am -Dtest=GrpcTransportTest,GrpcChannelMetadataTest,EventStreamObserverTest,Phase3ClientGenerationTest,Phase5GrpcLiveTransportTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false -Dmaven.repo.local=/home/agentuser/.m2/repository test
```

Result: exit 0; 55 run, 0 failures, 0 errors, 0 skipped. Owning reports:
`client/transport/grpc/target/surefire-reports/`; selected counts are 25
`GrpcTransportTest`, 6 `GrpcChannelMetadataTest`, 5 `EventStreamObserverTest`,
10 `Phase3ClientGenerationTest`, and 9 `Phase5GrpcLiveTransportTest`.

Exact combined multiversion selector from the design handoff (required
`verify`):

```bash
timeout -k 30s 20m mvn -B -ntp -pl tests/multiversion/grpc -am -Dtest=Phase4GRPCCursorTest,Phase3GrpcMutationTest,Phase5GrpcLiveTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false -Dmaven.repo.local=/home/agentuser/.m2/repository verify
```

Result: exit 1 with failure-ignore disabled. `Phase5GrpcLiveTest` passed 2/2;
`Phase3GrpcMutationTest` had the confirmed startup error `Streaming 1.1 is not
enabled for discoverable tuple (GRPC, localhost:8081, null, 1.1)` and skipped
22 cases; all 10 `Phase4GRPCCursorTest` cases were skipped after that profile
startup failure. Aggregate: 35 run, 0 assertion failures, 1 error, 32 skipped.
Owning reports: `tests/multiversion/grpc/target/surefire-reports/`. This is the
same Phase 3 exposure rejection and Phase 4 coverage loss reproduced on the
pinned base in the diagnosis handoff. The older Phase 3/4 profile migration is
separate; T06 private fixture isolation and discovery behavior remain in
force.

Focused T06 private fixture cross-check after the internal handler annotation
change:

```bash
timeout -k 30s 8m mvn -B -ntp -pl reference/grpc -am -Dtest=Phase5GrpcLiveIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false -Dmaven.repo.local=/home/agentuser/.m2/repository test
```

Result: exit 0; 1 run, 0 failures, 0 errors, 0 skipped. Owner:
`reference/grpc/target/surefire-reports/`.

Earlier bounded correction attempts are retained in the diagnostic history:
the generated proto accessor typo was corrected (`lastSeenGeneration`), an
unsupported Quarkus test-security property was removed, and the real
early-header rejection test drove the unbound-Subscribe observation failure
handling above. These were implementation corrections; no profile migration
or shared contract expansion was made.

## Patch artifacts and replay

The correction patch is a binary-capable Git diff from the post-diagnosis tree
`e671e3b955b4272a89977c0e1eee21316fbb4fe5` to the corrected candidate. The
complete patch is a Git diff from the requested HEAD and includes the supplied
design handoff and prior implementation evidence. Both patch files and the
supporting post-diagnosis patch are saved in `/tmp`:

- Correction: `/tmp/p5-t07-correction-verified.patch`.
- Complete from HEAD: `/tmp/p5-t07-complete-verified.patch`.
- Supporting HEAD-to-post-diagnosis patch:
  `/tmp/p5-t07-postdiagnosis-verified.patch`.

The exact SHA-256 values and tracked-plus-untracked candidate tree hash are in
`/tmp/p5-t07-correction-evidence/patch-manifest.txt`. Replay checks in clean
detached worktrees succeeded: HEAD plus the supporting patch produced the
exact post-diagnosis tree; applying the correction patch produced the
candidate tree; applying the complete patch directly to HEAD also produced
the candidate tree. `git diff --check` passed. Exact Surefire text/XML files
and commands are archived under `/tmp/p5-t07-correction-evidence/`. No commit
was created.

Stop here for independent Sol review. T07a, T07b, and the wire gates remain
open.
