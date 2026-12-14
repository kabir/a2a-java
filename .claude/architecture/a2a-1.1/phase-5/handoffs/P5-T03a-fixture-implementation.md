# P5-T03a packaged two-node authority fixture slice

## Assignment and boundary

- Fresh worktree `/home/agentuser/t03a-fixture` from local bare `/home/agentuser/a2a-phase5.git`,
  ref `refs/relay/a2a-p5-phase5-draft/integrated/T03a-fixture-base`, verified
  commit `e669365ca9d533b74da40faf59034eae48f909c4`, tree
  `9fb6f51c5296d52ac4e0c6134651c7488bee7859`. Branch `phase5/T03a-fixture-v1`.
- Assignment window: started 2026-12-14 ~17:39 UTC; two-hour deadline ~19:39 UTC.
- Requested role/model: implementation on EnMaaS GLM 5.3 (`rits/zai-org/glm-5-3`); the
  session runs that model. No separate model telemetry was captured and none is asserted.
  Astra was not selected.
- Scope per assignment: own changes only in
  `extras/queue-manager-replicated/tests-multi-instance` (not `reference/common` private
  route, not public gRPC implementation, not production JPA admission). Build the two real
  existing apps first; shared real PostgreSQL/Kafka plus a fixture-only CDI alternative for
  authority proof; production JPA `liveCohortEnabled()` stays `false`. Both
  transaction-barrier winner orders and ordinary control where possible in the fixture;
  verify no side effects and stale release. No test admin route acts as public input
  delivery. Investigate genuine gRPC ingress under the existing mode gate without weakening
  it or inventing a profile selector. Do not assume T03b enables durable public admission.
  First route slice is reviewed in parallel; a separate wiring task consumes it.

## What was implemented

All changes are confined to `extras/queue-manager-replicated/tests-multi-instance`:

- `quarkus-common/.../Phase5AuthorityDriver.java` (new, fixture-only CDI): calls the
  production JPA claim seam `JpaTaskExecutionOwnerTransactions` (the real authority) from
  inside each packaged node: `contendAsync`/`contend` (acquire, optionally holding at a
  `Phase3Instrumentation` barrier *inside* the still-open claim transaction, so the durable
  anchor row lock is held across the barrier), `current`, `validate`, `renew`, `release`,
  `schemaInstalled`. Contenders run on a dedicated fixture executor thread, not an HTTP
  request thread. The driver never mutates a Task, never delivers input and never launches
  the executor; it is the plan-allowed authority seam control, not public acquisition.
- `quarkus-common/.../Phase5AuthorityRoutes.java` (new, fixture-only): node-internal routes
  under `/phase5/authority/*` next to the existing `/phase3` admin surface. Every route is
  an authority-seam driver; none substitutes for public input delivery.
- `quarkus-app-1/pom.xml`, `quarkus-app-2/pom.xml`: add the existing
  `a2a-java-sdk-reference-grpc` artifact per the T03a plan instruction ("add reference/grpc
  on both nodes") so the packaged apps carry the gRPC reference route and its live-fixture
  mode gate. No registration is enabled by default; startup validation stays silent without
  a resolver, so packaged boots are unchanged.
- `tests/.../Phase5LiveMultiInstanceTest.java` (new): the T03a two-node evidence class.
  Scenarios (all against real PostgreSQL 16.16, real SASL/ACL Kafka 4.2.0, two packaged
  Quarkus runners, one shared deployment writer epoch 1):
  1. `bothPackagedNodesShareTheDurableAuthorityAndOneEpoch` — distinct boots/PIDs, one
     epoch, durable execution-owner schema installed in both packaged apps.
  2. `liveClaimOnAWinsAgainstOrdinaryClaimOnB` — LIVE on A acquires inside an open
     transaction and holds at the barrier; ORDINARY on B verifiably blocks on the anchor row
     lock (`pg_stat_activity`); after commit the loser gets a definitive
     `acquired=false`. Asserts one winning token (epoch 1), no side effects (revision,
     generation, broker records, enrollment, webhook lane, executor traces, webhook
     deliveries), cross-node read agreement, cross-node validate, stale-token release
     refusal (wrong owner, wrong expiry, superseded-after-renew), exact cross-node release
     and no replay release.
  3. `ordinaryClaimWinsAgainstLiveClaimOnFreshTask` — same battery with the reversed winner
     order on a fresh task (ORDINARY on B wins, LIVE on A refused).
  4. `ordinaryControlIsExclusiveAndTheTaskStaysPubliclyUsable` — uncontended ORDINARY
     control through the seam, mutual exclusion of a second ordinary contender, exact
     cross-node release, no stale replay release, then a genuine ordinary public success
     control through the JSON-RPC front door (generation advance) with the anchor idle
     afterwards.
  5. `packagedNormalModeCannotRunTheGrpcLiveFixture` — boots a third packaged container
     with `A2A_GRPC_LIVE_FIXTURE_ENABLED=true`; the existing gate refuses startup.

## gRPC ingress investigation and diagnosis

- Code-level: `QuarkusGrpcHandler.isLiveFixtureEnabled()` is
  `liveFixtureEnabled && LaunchMode.current() != NORMAL`, and
  `validateLiveFixtureAtStartup()` throws for `LaunchMode.NORMAL` when the property is set.
  Packaged runners boot `Profile prod` (NORMAL, confirmed in the packaged app's own logs),
  so genuine live gRPC ingress cannot run in the packaged fixture without weakening the
  gate — which this slice does not do. No profile selector was invented. Additionally the
  fixture card requires `liveCohortEnabled()` from the authority, which the production JPA
  store returns `false` unconditionally; durable public admission is not enabled by this or
  by T03b (which is not assumed here).
- Empirical probe (scenario 5): packaged container with the fixture property set failed
  startup with the exact gate refusal
  (`IllegalStateException: The process-local gRPC live fixture is available only in test or
  dev mode`), captured in `PHASE5-EVIDENCE grpc gate probe refusal`. Observation: the
  refused process had not exited on its own within the 60 s probe window (Quarkus shutdown
  of Kafka/gRPC/DB resources), so the test stops the container; the refusal itself is the
  gate evidence. Genuine public gRPC ingress therefore remains for the parallel first route
  slice / later wiring task; this slice continues with the authority fixture as instructed.

## Production admission stays disabled

`JpaDatabaseTaskStore.liveCohortEnabled()` is untouched and returns `false`; the fixture
drives the JPA claim seam directly (`acquireInCurrentTransaction`/`renew`/`release`), which
is exactly the plan-allowed test-only control. The ordinary public launches in scenario 4
run through the unchanged production path (no durable claim created, anchor idle after
quiescence). `a2a.execution.live-cohort.enabled` is not set anywhere in the fixture.

## Fixture-construction note (failed approaches retained)

The first design held the contender's barrier wait inside the HTTP request thread of the
`/phase5/authority/contend` route. In the two-node cluster this intermittently wedged the
node's request serving (the in-memory `/phase3/barrier` GET itself timed out); a single-node
manual repro with the same packaged image worked, isolating the long-held forwarded request
as the trigger. The contender was moved to a dedicated fixture executor thread with a
polled result handle, which keeps the transaction/lock hold off the request-serving path
and made the fixture deterministic across repeated runs. Two further cycles fixed a compile
error and an over-strict webhook-lane assertion (an unclaimed lane row legitimately exists
after materialization; the assertion now compares the lane row before/after).

## Verification

Packaging (candidate base `e669365ca9d533b74da40faf59034eae48f909c4`, before test runs;
same command as the baseline build of the two unmodified apps, which was run first and
succeeded):

```sh
mvn -B -ntp -pl extras/queue-manager-replicated/tests-multi-instance/quarkus-app-1,extras/queue-manager-replicated/tests-multi-instance/quarkus-app-2 \
  -am -DskipTests clean package
```

Exit 0, `BUILD SUCCESS`. Both fresh trees contain non-empty `quarkus-run.jar` plus `app/`,
`lib/boot`, `lib/main`, `quarkus/`; both contain `Phase5AuthorityDriver`/`Routes` classes
(in the multi-instance-common jar under `lib/main`) and
`a2a-java-sdk-reference-grpc` in `lib/main` and `quarkus-app-dependencies.txt`.

Focused T03a proof (T10 packaged command; failure-ignore explicitly disabled):

```sh
timeout -k 30s 20m mvn -B -ntp -Dmaven.test.failure.ignore=false \
  -pl extras/queue-manager-replicated/tests-multi-instance/tests -am \
  -Dtest=Phase5LiveMultiInstanceTest \
  -Dsurefire.failIfNoSpecifiedTests=false verify
```

Exit `0`. Final run: `Tests run: 5, Failures: 0, Errors: 0, Skipped: 0` (116.7 s). Owning
report
`.../tests-multi-instance/tests/target/surefire-reports/TEST-...Phase5LiveMultiInstanceTest.xml`
records `tests="5" errors="0" skipped="0" failures="0" flakes="0"` with all five named
cases executed. The same selector was green twice (117.9 s and 116.7 s) after the fixture
corrections; the intermediate invocations that failed during construction are listed above.

Identity evidence from the final run (also in the surefire `-output.txt` as
`PHASE5-EVIDENCE` lines): both app containers, their image IDs, both boot IDs/PIDs,
PostgreSQL 16.16, the consumer assignment of both nodes, the exact winner tokens of both
races, the loser refusals, the pg_stat_activity lock-contention observations, the ordinary
control's public generation advance (2 -> 4), and the gRPC gate probe container, image and
refusal line.

Key evidence lines:

```
PHASE5-EVIDENCE live-hold: winner app1 (live-owner-a, LIVE) acquired inside its open transaction and holds the anchor row lock
PHASE5-EVIDENCE live-hold: loser app2 (ordinary-owner-b, ORDINARY) is blocked on the execution-owner anchor row lock (pg_stat_activity)
PHASE5-EVIDENCE live-hold: winner-result={"acquired":true,"claim":{...,"mode":"LIVE","epoch":1,...}} loser-result={"acquired":false}
PHASE5-EVIDENCE app1(A,LIVE) won the LIVE token and app2(B,ORDINARY) was refused with no side effects and no stale release
PHASE5-EVIDENCE ordinary-hold: winner app2 (ordinary-owner-b, ORDINARY) acquired inside its open transaction and holds the anchor row lock
PHASE5-EVIDENCE ordinary-hold: loser app1 (live-owner-a, LIVE) is blocked on the execution-owner anchor row lock (pg_stat_activity)
PHASE5-EVIDENCE app2(B,ORDINARY) won the ORDINARY token and app1(A,LIVE) was refused with no side effects and no stale release
PHASE5-EVIDENCE ordinary control: exclusive claim, exact release, public generation 2 -> 4
PHASE5-EVIDENCE grpc gate probe refusal: Caused by: java.lang.IllegalStateException: The process-local gRPC live fixture is available only in test or dev mode
```

Manifests: `/tmp/t03a-final-manifest.txt` holds the candidate SHA, the sorted source
manifest (all tracked + untracked build inputs under `tests-multi-instance`, sha256 per
file, build outputs excluded), both Dockerfile hashes and the aggregate
`target/quarkus-app` tree hashes
(`quarkus-app-1: 9284401241046642aac16a23c66d84f020d2217059136cdeb54a119d591a66c2`,
`quarkus-app-2: 6665890032dba2483f4bab6de63294d51b71f89eef084289b268b93f7491de42`);
`/tmp/t03a-final-evidence.txt` holds the final run's `PHASE5-EVIDENCE` lines.

## Limitations

- The authority control calls the production claim seam directly; it does not exercise the
  public live acquisition path (which the mode gate and disabled cohort deliberately
  refuse) and delivers no input. The remote-command route, private TLS listener, public
  gRPC opening/ownership cases and multiversion legacy profiles are the separate wiring
  task after the parallel first-route review.
- The existing multi-instance regression classes (`MultiInstanceReplicationTest`,
  `Phase3AuthorityMultiInstanceTest`, `Phase4CrossNodeMultiInstanceTest`) were not rerun in
  this slice; the plan's T03a selector runs only the new class. The app POMs gained the
  gRPC reference route on both nodes (boots verified in the new class's runs); the next
  candidate refresh should rerun the packaged regressions against this profile.
- The gRPC gate probe's refused process lingered (did not self-exit within 60 s); the test
  stops the container. The refusal line, not the exit, is the gate evidence.
- T03b is not assumed or exercised: combined live enrollment stays disabled everywhere.
- `a2a_task_execution_owners` is created by Hibernate `generation=update` from the existing
  T03 entity in this fixture; no production migration path changed.
