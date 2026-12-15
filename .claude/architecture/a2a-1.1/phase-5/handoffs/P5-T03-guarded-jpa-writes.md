# P5-T03 guarded JPA Task writes

## Assignment

- Slice: owner-guarded mutation, joined transaction seam, raw writer audit, and PostgreSQL evidence. The larger T03 lifecycle remains open.
- Requested model/role: Luna medium/normal (`gpt-6-luna`). The developer identified this as a Luna session; runtime telemetry was not independently available.
- Astra was not selected. No workers or shared `server-common` contract changes were used.
- Assignment window: 2026-12-11 17:01 UTC to 19:01 UTC (two-hour backstop).
- Verified remote `support/a2a-1.1.0` at `833eedb2102ef3190f9d69b2c9b1516055ccdcc3`. The local `HEAD` remained `b427ab9891fbe6281c9c0c0fc64196cc3f3f2604`; its parent is `e8c05325277e379e8f5c5f6655299e2efac275fa` and its tree is identical to `833eedb`. The local commit pointer was preserved.

## Changes

- `JpaTaskMutationTransactions` now provides owner-aware REQUIRES_NEW and MANDATORY paths. They check the deployment writer epoch, lock/refresh the execution anchor, validate the exact task/owner/mode/epoch/deadline against PostgreSQL `clock_timestamp()`, and only then load/lock the Task and run the existing generation/revision planner. ORDINARY and LIVE tokens may submit normal mutations; RECOVERY tokens are refused from that path.
- The anchor stays locked through transaction completion, including absent-task creation. Existing revision allocation, generation checks, commit-slot reservation, confirmation after successful proxy return, and typed rollback versus unknown-outcome handling remain in place.
- `JpaDatabaseTaskStore` implements the existing `ExecutionClaimAuthority` contract and exposes `lockExecutionClaimInTransaction` plus an owner-aware joined mutation overload. The caller can hold the anchor before taking a Task/configuration lock. Joined calls return proposed state; the outer transaction owns commit and publication.
- With `a2a.execution.live-cohort.enabled=true`, raw `save` (including replicated saves), `delete`, plain mutation and joined unclaimed mutation take the anchor and refuse an occupied claim. Startup refuses the cohort unless the PostgreSQL owner schema exists and the node/storage writer epochs match with migration complete. The property stays false in the PostgreSQL test profile and JPA live admission remains disabled for this slice.
- Extended `Phase5JpaLiveOwnerPostgresTest` with independent transaction connections and latches for same-writer-epoch owner replacement against a held full-Task proposal, later stale delta rejection before planning/slot reservation, current-token refresh/delta commit, stale owner absent-task refusal and current-token creation, RECOVERY mode refusal, stale deployment writer epoch, and joined rollback after proposed mutation.
- Updated the JPA README with the guarded-write and joined-lock behavior. No mailbox handoff, managed renewal, automatic recovery, combined enrollment, or server-common changes were added.

## Verification

Production compile:

```sh
timeout -k 30s 20m mvn -B -ntp -pl extras/task-store-database-jpa -am -DskipTests compile
```

Exit code `0`.

Final requested bounded selector, Docker tests enabled and failure-ignore disabled:

```sh
timeout -k 30s 20m mvn -B -ntp -pl extras/task-store-database-jpa -am -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false -DskipDockerTests=false -Dtest=Phase5JpaLiveOwnerPostgresTest,JpaTaskMigrationTest,JpaWriterFencePostgresTest,JpaAtomicTaskMutationPostgresTest,JpaAtomicTaskMutationTest test
```

Exit code `0`; 46 tests, 0 failures, 0 errors, 0 skipped. Owning Surefire reports:

- `extras/task-store-database-jpa/target/surefire-reports/org.a2aproject.sdk.extras.taskstore.database.jpa.Phase5JpaLiveOwnerPostgresTest.txt` — 14/14.
- `extras/task-store-database-jpa/target/surefire-reports/org.a2aproject.sdk.extras.taskstore.database.jpa.JpaAtomicTaskMutationPostgresTest.txt` — 2/2.
- `extras/task-store-database-jpa/target/surefire-reports/org.a2aproject.sdk.extras.taskstore.database.jpa.JpaTaskMigrationTest.txt` — 14/14.
- `extras/task-store-database-jpa/target/surefire-reports/org.a2aproject.sdk.extras.taskstore.database.jpa.JpaWriterFencePostgresTest.txt` — 3/3.
- `extras/task-store-database-jpa/target/surefire-reports/org.a2aproject.sdk.extras.taskstore.database.jpa.JpaAtomicTaskMutationTest.txt` — 13/13.

The Phase5 XML report records `skipDockerTests=false`, Testcontainers PostgreSQL 16, and JDBC URL `jdbc:postgresql://localhost:40919/test`; the PostgreSQL cases actually ran. The initial run of the same selector exited `1` (45 tests, one error): the stale-writer test attempted a snapshot read before restoring its deliberately stale fixture epoch. The fixture is now restored before the independent unchanged-state read, and the final rerun passed.

`git diff --check` exited `0` after implementation. The exact patch export and detached replay commands are saved in `/tmp/P5-T03-guarded-jpa-replay-20261211.sh`; run it with `bash /tmp/P5-T03-guarded-jpa-replay-20261211.sh`. It exports all nine changed paths (including this new handoff), writes `/tmp/P5-T03-guarded-jpa-writes-20261211.patch.sha256`, applies the patch in a clean detached worktree at `833eedb2102ef3190f9d69b2c9b1516055ccdcc3`, runs `git diff --check`, and byte-compares the replayed paths with the source worktree. The final patch SHA-256 is recorded in the sidecar.

## Handoff

Implementation is complete for this assigned slice and remains uncommitted. Stop for independent Sol review. JPA live admission remains disabled; managed lifecycle integration, recovery, T03a remote ingress, and T03b combined enrollment remain outside this handoff.

## Correction for Sol verdict 01a26625-ec7e-76b3-bd99-99910bdf5e8b

Correction assignment window 2026-12-11 17:34–19:34 UTC. Requested Luna medium/normal
(`gpt-6-luna`) for bounded correction under the standing policy. Runtime model and
reasoning telemetry were unavailable. No model selection or delegation occurred.
Read the verdict at `/tmp/p5-t03-guarded-write-review-20261211.md` and the acceptance
Run limits before editing.

Sandbox HEAD `b427ab9891fbe6281c9c0c0fc64196cc3f3f2604` and signed base
`833eedb2102ef3190f9d69b2c9b1516055ccdcc3` had the same tree
`269da9eb6c746e3bdd984013bf9bcdcfc0730719`. The signature is present and the
local public key was unavailable for verification. The supplied patch SHA-256
`66b1b597933ceb95ed63610219a641fc2c0370a9e800b8abec0c9fc35f1ea9cf` matched.
An isolated index staging the initial live candidate, including the untracked
handoff, and a second index replaying the supplied patch from the signed base
both produced `97d00d1cf0a068f5085d727c6a591057d30ad0ea`.

- `JpaDatabaseTaskStore` makes the property a write-guard switch and keeps live
  admission disabled independently. The PostgreSQL profile sets the property
  true, installs the production owner DDL and activates matching epoch 2.
  The live opener through `DefaultRequestHandler` reaches executor selection,
  fails with UnsupportedOperationError, and leaves no durable anchor or claim.
  The low-level claim and guarded write transactions remain available for testing.
- `DefaultRequestHandler` sends ordinary artifact-only input through the store's
  LIVE-excluding mutation path even while durable admission is disabled.
  `JpaTaskMutationTransactions` and `JpaTaskExecutionOwnerTransactions` arbitrate
  under the anchor. PostgreSQL controls accept artifact-only input with ORDINARY
  and refuse it with LIVE, including expired LIVE awaiting fencing. The raw
  save, replicated save, delete, plain mutation and joined mutation controls
  refuse occupied anchors in both modes.
- The JPA write transactions surface detected malformed owner rows as definite
  non-commits ahead of planning and slot reservation. The existing proxy failure
  test still verifies the unknown outcome and cancelled slot.
- The PostgreSQL tests hold the writer after Task DML has flushed in both the
  update and creation cases. An anchor-only renewal from an independent
  PostgreSQL backend waits behind the writer in `pg_blocking_pids`, then
  succeeds after commit. The joined cases observe the same wait after the
  proposed mutation returns to its outer transaction, with and without explicit
  pre-locking. After outer rollback the contender proceeds and independent
  snapshots still show the original Task and revision.
- Updated the JPA README, task status, and phase progress for these behaviors.

The first exact selector run exited 1 with 52 tests, one failure and zero skips.
The positive artifact fixture compared absent part metadata with the empty map
produced by deserialization. The fixture now supplies an empty map explicitly.
The PostgreSQL profile also includes the push configuration entity queried by
the existing test-suite observer after terminal commits. The initial log is
`/tmp/p5-t03-guarded-write-correction-first-maven.log`.

```sh
timeout -k 30s 20m mvn -B -ntp -pl extras/task-store-database-jpa -am -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false -DskipDockerTests=false -Dtest=Phase5JpaLiveOwnerPostgresTest,JpaTaskMigrationTest,JpaWriterFencePostgresTest,JpaAtomicTaskMutationPostgresTest,JpaAtomicTaskMutationTest test
```

The rerun exited 0 with 53 tests, zero failures, errors or skips. The JPA
Surefire XML reports record both requested flags as false. The owner report
records PostgreSQL 16 at `jdbc:postgresql://localhost:41945/test` and contains
passing entries for all seven new cases plus the retained stale-write and
joined-visibility cases.

| Owning Surefire XML suite under `extras/task-store-database-jpa/target/surefire-reports` | Passed |
| --- | ---: |
| `Phase5JpaLiveOwnerPostgresTest` | 21 |
| `JpaTaskMigrationTest` | 14 |
| `JpaWriterFencePostgresTest` | 3 |
| `JpaAtomicTaskMutationPostgresTest` | 2 |
| `JpaAtomicTaskMutationTest` | 13 |

The rerun log is `/tmp/p5-t03-guarded-write-correction-maven.log`. The replay
script `/tmp/P5-T03-guarded-jpa-verify-correction-20261211.sh` checks whitespace,
exports both patches from isolated indexes, and compares both replay trees
with the full live tree including untracked paths. The correction patch is
`/tmp/P5-T03-guarded-jpa-correction-20261211.patch`. The refreshed complete
patch is `/tmp/P5-T03-guarded-jpa-complete-20261211.patch`. Their SHA-256
sidecars and the tree verification record are in `/tmp` alongside the
patches. The record is `/tmp/p5-t03-guarded-write-correction-replay-20261211.txt`.

The candidate is uncommitted and ready for independent Sol re-review of this
correction. Managed renewal, mailbox handoff, automatic recovery, T03a and
T03b remain open.

## Default-off artifact routing correction

Assignment window 2026-12-11 17:43–19:43 UTC. Requested Luna medium/normal
(`gpt-6-luna`) for bounded correction. Runtime model and reasoning telemetry
were unavailable. No model selection or delegation occurred. The Sol verdict
at `/tmp/p5-t03-guarded-write-rereview-20261211.md` found one T02 error in
`OrdinaryInputMutationTest.defaultOffCustomAuthorityUsesOrdinaryArtifactMutationWithoutClaimOperation`.
The failing Surefire report is preserved with the correction evidence.

Sandbox HEAD `b427ab9891fbe6281c9c0c0fc64196cc3f3f2604` and signed base
`833eedb2102ef3190f9d69b2c9b1516055ccdcc3` matched at tree
`269da9eb6c746e3bdd984013bf9bcdcfc0730719`. The signer's public key was unavailable
for local signature verification. The reviewed complete patch matched its supplied
SHA-256 `2b4c3cd16d84c1f9b2c80b7cc0dad69a2113f999f73f900f6897f70ac99bf07a`.
Its replay and the initial live tree, including untracked paths, both produced
`58b3d2d10bc63cca99e5de5e9bdff23aa8a6071a`.

`ExecutionClaimAuthority.artifactOnlyClaimArbitrationEnabled()` defaults to
`liveCohortEnabled()`. `DefaultRequestHandler` checks the capability before
selecting the claim-specific mutation, so a default-off custom authority uses
its ordinary atomic mutation. `JpaDatabaseTaskStore` opts into LIVE-only
artifact arbitration with its write-guard configuration. JPA live admission
remains disabled independently.

The isolated T02 method ran first and passed 1/1. Both exact review selectors
then passed with failure-ignore disabled and Docker tests enabled. The owning
T02 reports show 22/22 ordinary input cases and 12/12 live-exchange cases. The
owning JPA reports show 53/53, including 21/21 PostgreSQL owner cases. PostgreSQL
16 at `jdbc:postgresql://localhost:37621/test` confirmed ORDINARY artifact
success, current and expired LIVE refusal, raw writer exclusion, and disabled
handler admission. All runs exited 0 with zero failures, errors or skips.

Exact commands, Maven logs, copied Surefire XML and text reports, and the
case verification summary are under `/tmp/p5-t03-artifact-routing-20261211/`.
The correction patch from the reviewed tree is
`/tmp/P5-T03-artifact-routing-correction-20261211.patch`. The refreshed patch
from the signed base is `/tmp/P5-T03-artifact-routing-complete-20261211.patch`.
The SHA-256 sidecars accompany the patches, and the replay evidence is in
`/tmp/p5-t03-artifact-routing-20261211/replays.txt`.

At this checkpoint the candidate awaited independent Sol re-review of artifact
routing. Managed renewal, mailbox handoff, and automatic recovery were outside
the guarded-write slice.

## Accepted checkpoint and remaining work

Both T03 slices were independently accepted and imported onto
`support/a2a-1.1.0`. The durable owner-record and claim transactions are at
`833eedb2102ef3190f9d69b2c9b1516055ccdcc3`. The guarded JPA task writes and
default-off artifact routing fix are at `e13ad482e677246f957a7a7e5ebbd3c902055d71`,
which also includes the accepted T07a import in its history. The final guarded
write review in Sol session `01a26625-ec7e-76b3-bd99-99910bdf5e8b` passed 53 JPA
tests, including 21 PostgreSQL owner cases, and 34 T02 ordinary-input and
live-exchange tests. The sandbox review record is
`/tmp/p5-t03-artifact-sol-review.Q6z9eF/review.md` in `P5-T03`.

The developer initially deferred the rest of T03 on 2026-12-14. The subsequent
Phase 5 RC draft resumed step 3 of the
[T03 design](P5-T03-design.md#implementation-order-and-verification). The signed
import at `22052c343827ce20f9bdd47f378b0862379e17a9` includes managed lease
renewal, exact-claim mailbox handoff after confirmed commit, and expired-owner
recovery (`03ab06443`). It also starts the recovery scanner in the guarded JPA
cohort (`1d738156b`). The scanner handles already-recorded expired owners using
PostgreSQL authority time. Production JPA live admission remains disabled.

T03a includes the private command route and its default-off adapter. T03b
includes the shared-transaction JPA enrollment seam. The opt-in two-node
fixture proved authenticated remote delivery of a message-only input and
durable combined enrollment at the opener through the first eligible webhook.
All five default authority tests and four opt-in public tests passed on the
reviewed tree `37084372b2a137f50223fbed2a9e3a8395314a44`, which the signed
import preserves.

Subsequent remote combined enrollment, public stale-owner recovery,
ingress-side observation of the remote executor's reply, deployment clock
attestation, and production failover still need evidence. A11, A13, and formal
Phase 5 acceptance remain open within the limits of the
[Phase 5 plan](../implementation-plan.md).
