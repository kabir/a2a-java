# P5-T07 integration diagnosis and correction handoff

Assignment covers diagnosis only. The requested role was Sol medium/normal for
targeted diagnosis. Runtime model/settings telemetry was unavailable. This session used no model override or workers. This assignment began at approximately
2026-12-11 11:24 UTC, with a 13:24 UTC backstop. Luna medium/normal is the
requested model for the separate correction assignment.

## Reproduced snapshot

The live checkout and both detached worktrees started from
`0017279b1957f5b88a1e87b0c45971707666b19d`. The SHA-256 of
`/tmp/p5-t07-complete.patch` was
`da4b903ab469aac1fd8f106a3113321c3e407ab1d975ae9e16c6123279f31e61`.
Before writing this handoff, a temporary index populated with `git read-tree HEAD`
and `git add -A` captured all tracked and untracked candidate paths.
`git apply --index /tmp/p5-t07-complete.patch` in the detached candidate produced
the identical tree `aea3d6d42f447d7aaa2a6a997ea837f52dd97cc7`. The staged
name/status lists were also identical. The live Git index was untouched.

## Multiversion live authority

The Arc probe resolved `TaskStore` to `Phase5GRPCBarrierTaskStore` and
`A2AConfigProvider` to `MicroProfileConfigProvider`. The multiversion module contributes `Phase5GRPCBarrierTaskStore`, an
`@ApplicationScoped @Alternative @Priority(1)` subclass of
`InMemoryTaskStore`. The priority enables the alternative across the module's
profiles, independently of the list in `quarkus.arc.selected-alternatives`.
The subclass has an implicit no-arg constructor, so it calls
`InMemoryTaskStore()`, which fixes the final live-cohort flag to false. The
configured three-argument `@Inject` constructor belongs to the base class and
is never invoked for the alternative. Both observations in
`Phase5GrpcLiveTest` are therefore expected. The MicroProfile provider reads the
override, and the selected store never consults it.

In the reference gRPC module, `Phase5GrpcLiveIntegrationTest` opts in through
its local `Phase5GrpcLiveTestProfile`. That module has no multiversion barrier
alternative. Arc creates the ordinary `InMemoryTaskStore` bean using its
`@Inject` constructor, which reads the property from the MicroProfile
`A2AConfigProvider`. There is no task-store producer in either fixture path.
The shared `AgentExecutorProducer.agentExecutor()` produces the
`LiveAgentExecutor` used by both. Its `executeLive` calls `markReady()` and
waits on `session.read()`. It can only reach that point after the store grants
the executor claim.

The server uses the same unqualified CDI `TaskStore` selection as the test.
`DefaultRequestHandler` takes the store in its injected constructor,
recognizes it as `ExecutionClaimAuthority`, and builds the registry from the
store's flag. A false flag selects the registry's unsupported authority, whose
`reserve` returns false. `GrpcHandler.LiveGrpcCall.openAttempt` calls
`RequestContextProbeDecorator.onOpenLiveExchange`, which now forwards to
`DefaultRequestHandler.onOpenLiveExchange`. Its `DefaultLiveExchange.open`
uses `planLiveInput` and `reserveLiveExecutor` for a new task. The failed
lease reservation maps to the opener's unsupported-operation rejection. The
current diagnostic assertion fails before sending the opener. The earlier
exchange rejection is preserved in the
[implementation checkpoint](P5-T07-implementation.md).

### Smallest correction for Luna

In the multiversion gRPC test package, add an explicit `@Inject` constructor
to `Phase5GRPCBarrierTaskStore.java` and call the three-argument
`InMemoryTaskStore` constructor with `@Any Instance<TaskAuthorizationProvider>`,
`InMemoryWebhookDispatchGate` and `A2AConfigProvider`, matching the base
constructor. Keep the property override scoped to `Phase5GrpcLiveTestProfile`.
This preserves the application-scoped selected bean used by both the handler
and the barrier interceptor and uses the base store's default-off behavior for
the other profiles. Keep the decorator forwarding. Changing config alternatives
alone cannot alter the no-arg superclass call. Excluding only the barrier bean
would break `Phase5GRPCBarrierTerminalDeliveryInterceptor`'s concrete injection.
After the correction, check the flag in the live fixture and its default-off
value in a non-live profile when exercising the barrier's cancellation tests.

### Genuine duplex test oracle

Extend `Phase5GrpcLiveTest.retainedCursorIsReadyWithoutBaselineThenCursorlessAttachDeliversFreshInputOnce`
and reuse `Phase5LiveScenarios` and the shared executor producer. The current
test never actually queues the denied input and counts executor deliveries
only. `ReferenceLiveControlAdmission.activeCallCount()` measures admission,
which can precede successful exchange open.

1. Use the existing Basic auth, exact 1.1 metadata, synthetic card and fixture
   opt-in. Open the message-only call, get its authoritative Task and opener
   COMMITTED, and await the idle executor's ready marker. Use the Task
   generation as the retained cursor.
2. Instrument per-call inbound frames at the real `SendLiveMessage` boundary
   with a test-profile gRPC interceptor that wraps the server listener's
   `onMessage`. Distinguish the calls by their opener. Add a bounded server
   attach signal after the delegated `LiveRequestExchange.open` succeeds and
   `isBound()` is true for the retained subscribe. The existing
   `RequestContextProbeDecorator.onOpenLiveExchange` can wrap the exchange
   for this signal, forwarding its methods unchanged.
3. Await that attach and public readiness, and assert `NO_BASELINE`. Call
   `sendInput` on the retained session with a distinct ID and a short
   `LiveSessionOptions.inputTimeout`. Require `NOT_SENT`, `PRE_DISPATCH` and a
   `TimeoutException` while the observation is still open. Half-close that
   uplink after expiry and await the server listener's `onHalfClose` so the
   frame count includes any prior uplink writes. Assert one Subscribe opener and
   zero subsequent frames, zero executor deliveries, and zero occurrences of
   the denied ID. Close that observation, await server release, and leave the
   original executor alive.
4. Explicitly open a fresh Subscribe with a null cursor for the same task.
   Await its authoritative Task and a `SYNCHRONIZED` view before sending a
   fresh message ID. Assert exactly one subsequent wire frame with that ID,
   exactly one committed message update with the same task and ID, exactly
   one executor delivery of that ID, and `COMMITTED` with
   `EXACT_MESSAGE_UPDATE`. Count through call cleanup to catch duplicates.
   Use the same wire probe for the design's early-headers/rejected-opener
   case and require an opener-only trace, failed readiness or observation
   completion, and pending input `NOT_SENT`.

## Phase 3 startup and Phase 4 coverage

`Phase3GrpcMutationTest` and `Phase4GRPCCursorTest` share
`Phase3GrpcTestProfile`. Its base `Phase3TestProfile` enables
`test.a2a.experimental`. The conditional `PairedVersionRegistrationResolver`
defaults to `0.3,1.0,1.1` and uses the five-argument
`InterfaceRegistration` constructor, which leaves `privateFixture=false`.
`AgentCardProducer` builds the streaming card. During
`QuarkusGrpcHandler.validateRegistrationAtStartup`, the effective-card
resolution applies the registration exposure filter. The T06
`InterfaceExposurePolicy.validateStreamingTuple` rejects that discoverable
1.1 registration at `(GRPC, localhost:8081, null, 1.1)`. T06 introduced this
policy before the pinned base. The skipped Phase 4 tests supply no cursor
behavior evidence.

Keep T06's ordinary 1.0 registration and separate exact private 1.1 live
registration. Leave startup validation and public and extended discovery
filtering in force. Track the Phase 3/4 profile migration separately. Simply
dropping 1.1 loses their coverage, and flipping `privateFixture` on the mixed
registration fails the constructor's exact-1.1 constraint. A migration needs
test-only registrations for the ordinary legacy route and private 1.1 route,
with the mixed-version tests still exercising both, before the full combined
selector can serve as evidence.

## Bounded commands and owning reports

Commands below ran as `agentuser` with Temurin 17.0.20.1 and Maven 3.10.2.
The evidence directory is `/tmp/p5-t07-diagnosis.kVNGzH`. It contains both
detached worktrees, `reproduce.sh`, shell-traced logs and copied Surefire XML,
text reports and captured output. Each invocation used failure-ignore=false.

```bash
cd /tmp/p5-t07-diagnosis.kVNGzH/candidate
timeout -k 30s 8m mvn -B -ntp -pl tests/multiversion/grpc -am -Dtest=Phase5GrpcLiveTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false \
  -Dmaven.repo.local=/home/agentuser/.m2/repository test

cd /tmp/p5-t07-diagnosis.kVNGzH/base
timeout -k 30s 8m mvn -B -ntp -pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false \
  -Dmaven.repo.local=/home/agentuser/.m2/repository test
timeout -k 30s 8m mvn -B -ntp -pl tests/multiversion/grpc -am \
  -Dtest=Phase3GrpcMutationTest,Phase4GRPCCursorTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false \
  -Dmaven.repo.local=/home/agentuser/.m2/repository test
timeout -k 30s 8m mvn -B -ntp -pl reference/grpc -am -Dtest=Phase5GrpcLiveIntegrationTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false \
  -Dmaven.repo.local=/home/agentuser/.m2/repository test
```

| Log | Exit | Owning Surefire evidence |
| --- | --- | --- |
| `t07.log` | 1 | `t07-reports/` from `tests/multiversion/grpc`. `Phase5GrpcLiveTest` ran 1 with 1 failure at its live-cohort assertion, after the config assertion passed. |
| `base-p3.log` | 1 | `base-p3-reports/` from `tests/multiversion/grpc`. `Phase3GrpcMutationTest` reported 23 cases, 1 startup error and 22 skips. |
| `base-p34.log` | 1 | `base-p34-reports/` from `tests/multiversion/grpc`. The Phase 3 result repeated. All 10 `Phase4GRPCCursorTest` cases were skipped with `TestAbortedException: Boot failed` in the owning XML. |
| `t06.log` | 0 | `t06-reports/` from `reference/grpc`. `Phase5GrpcLiveIntegrationTest` passed 1/1 with no failures, errors or skips. |

The targeted commands used the `test` lifecycle to reproduce the Surefire
failures. The original combined `verify` result remains red, and the
[design selectors](P5-T07.md#4-implementation-order-and-test-oracles) still
apply to the correction. The next assignment is the fixture constructor and
genuine duplex oracle, followed by independent acceptance on the corrected
candidate. T07a, T07b and the wire gates remain open. The candidate remains
uncommitted.

The temporary Arc probe was run with
`bash /tmp/p5-t07-diagnosis.kVNGzH/probe-v2.sh`, which applies
`arc-probe.patch`'s two metadata prints and repeats the first Maven command
above. The owning `Phase5GrpcLiveTest-output.txt` in `arc-probe-reports/`
contains both bean names. The original assertion still failed 1/1 and Maven
exited 1. A first probe setup stopped before Maven because `python3` was
unavailable. The AWK-based probe restored the source on exit. The replay tree
was verified again with no unstaged source changes and the base stayed clean.
