# Phase 3 verification record (P3-T20 evidence index)

Status: **evidence assembled; phase gate not closed.** This file reports what ran, with results and
limits. It does not claim Phase 3 completion. Open items are listed under "Gate status".

Run context: branch `support/a2a-1.1.0`, HEAD `22226270a` (rebased onto `origin/support/a2a-1.1.0`).
Java 17.0.20.1, Maven 3.10.2. Python 3.15.2 (installed with `dnf`, developer-approved).

## 1. Full build (Java 17, clean install)

Command: `mvn clean install` (Java 17). Log: [test.log](../../../../test.log) at the repo root,
SHA-256 `4479019cb1fe8c428dcfd93b0738ba4d5c8fd851b53040a154b46c332a1a2fbe`.

| Check | Result |
| --- | --- |
| Maven result | `BUILD SUCCESS`, 20:14 total, finished `2026-11-30T09:12:47Z` |
| Reactor | 83 modules `SUCCESS`, none failed or skipped |
| Tests (sum of per-module summaries) | 5,274 run, 0 failures, 0 errors, 121 skipped |
| T13 live multi-instance suite | `Phase3AuthorityMultiInstanceTest` 12/12, 0 failures/errors/skips (its test file is unchanged since `aee64459e`) |
| Docker-backed checks | Executed in the same log: JPA MySQL and PostgreSQL classes (`JpaAtomicTaskMutationMySqlTest`, `JpaTaskAuthorizationPostgresTest`, and related), and `MultiInstanceReplicationTest` 2/2. Their individual counts are in `test.log`, not restated here. Not silently skipped. |
| "Required Java version 21" lines | Maven ignoring newer Quarkus plugins it cannot run on Java 17. The pinned plugin version was used. |

The T13 requirement "re-run on final sources (T20)" is met by this run on HEAD `22226270a`.

## 2. Required test groups (command groups in P3-T20)

Results are recorded in [compat-evidence.md](evidence/compat-evidence.md#t20-command-groups-already-covered-by-the-full-build-testlog-head-22226270a).

| Group | Result |
| --- | --- |
| 1: `server-common`, `client/base`, JPA task store, JPA push store, replicated queue core | In the full build. Zero failures. |
| 2: multiversion JSON-RPC, REST, gRPC `verify` | In the full build. Zero failures. |
| 3: targeted compat/transport selectors (`VersionedOutputProjectorTest`, `ProjectingPublisherTest`, `PushNotificationSenderTest`, `PushNotificationPayloadFormatter_v0_3_Test`, `JSONRPCHandlerTest`, `RestHandlerTest`, `GrpcHandlerTest`) | Recorded as run: `PushNotificationSenderTest` 50/50, `RestHandlerTest` 104/104, `GrpcHandlerTest` 77/77, `JSONRPCHandlerTest` 80 with 1 pre-existing disabled skip. |

## 3. Legacy fixture harness (Phase 0, unchanged)

Evidence: [compat-evidence.md](evidence/compat-evidence.md).

| Check | Result |
| --- | --- |
| 0.3 `run.py --version 0.3 --classpath-file <candidate-0.3.cp>` | Exit 0: `PASS: 24 wire comparisons; 2 known-failure fingerprints`. Log `evidence/run-0.3.log`. |
| 1.0 candidate outputs vs Phase 2 recorded candidate hashes | All 8 JSON outputs byte-equal. |
| Protobuf fixtures 1.0 | 4/4 pass. |
| 1.0 candidate outputs vs checked-in `expected/1.0` events | 0/4 (`compare-1.0-event-vs-expected.log`) |
| 1.0 candidate outputs vs checked-in `expected/1.0` HTTP | 1/4 (`compare-1.0-http-vs-expected.log`) |

Disposition: the developer accepted the Phase 2 disposition on 2026-11-30. The four event and three HTTP
mismatches come from the frozen-runtime comparison that Phase 2 recorded, not from a Phase 3 regression.
The frozen Phase 0 runtime was not rebuilt. The candidate bytes are unchanged since Phase 2, so the
serializer behaviour is unchanged. This is not a positive 1.0 fixture pass.

Canonical Gson model output differences (Phase 2 accepted) are not counted as old-wire failures.

## 4. API probes (P1–P6)

Probe sources: `phase-3/api-probes/`. Probe POM copied unchanged from Phase 2 (artifactId still
`a2a-phase2-api-probes`). Details: [p1-p3-results.md](api-probes/p1-p3-results.md) and
[p4-p7-results.md](api-probes/p4-p7-results.md).

| ID | Check | Result |
| --- | --- | --- |
| P1 | Frozen 1.0 `LegacyCaller` compile and run | Pass, `Task record components=6` |
| P1 | Candidate `LegacyCaller` compile (NullAway on) and run | Pass, `components=8` |
| P1 | Candidate `LegacySwitch` compile | Fails with two non-exhaustive switch errors. This is the approved D1 break, not a regression. |
| P2 | Phase 1 `legacy-api-probes.jar` on candidate bytecode | Pass |
| P3 | NullAway on `params.message().parts()` | No diagnostic. Negative control confirms NullAway is active. |
| P4 | Legacy-only custom `TaskStore` | Pass, `atomic=false` |
| P5 | `AtomicTaskStore` opt-in via `InMemoryTaskStore` | Pass, `PROCESS_LOCAL` |
| P6 | Emitter: submit, status sink, delta, complete | Pass |
| P6 | Raw-queue example (`new AgentEmitter(context, queue)` over `InMemoryQueueManager`) | PASS, with the documented `addTask` boundary (`IllegalStateException`) |
| P6 | Refresh example (base-less creation, `refreshTask`, committed, stale `Rejected`, fresh commit) | PASS |
| P7 | Explicit 1.0 wrapper | Covered by Phase 2 evidence, not re-run. |

Harness deviation: the P4–P6 probes call `DefaultRequestHandler` with `authorizationRequired(false)`,
because the default `true` (present at the Phase 2 baseline) refuses creation before the store is touched.
The probes test the store and emitter, not authorization.

`AtomicStoreProbe.java` was modified outside this session. Its content was checked, and P4–P6 were re-run
afterwards, so the evidence reflects the current file.

Classpath deviation: `classpath.py` reads the `spec-grpc` Surefire report, which lacks server classes.
The probes use the `server-common` report (`candidate-1.0-server-common.cp`, 69 entries, SHA-256
`ba0468c45726f79527000e0f3ce1f4d587b48839ae13c639593c64cdd73a96a5`), read the same way.

## 5. Compatibility inventory

See [api-migration.md](api-migration.md). Three breaks (the `InMemoryTaskStore` public constructor, the
`PayloadAndHeaders` non-null contract and the `EventTypeAndInterrupt` record shape) were approved by the developer on 2026-11-30.

## Gate status

Not closed. The API/SPI breaks are approved (`api-migration.md`), but A04 for Phase 3 still depends on the items below. Also open:

- **API/SPI breaks**: all three approved by the developer on 2026-11-30 (`api-migration.md`, "Breaks and developer decisions").
- **Raw-queue and refresh examples** (P6): run and passing (`api-probes/p4-p7-results.md`).
- **Development docs**: `server.md` (custom stores, emitter patterns) and `client.md` (1.1 input/observation, `timelineLength`) are updated. `extra/storage.md` and
  `extra/replicated-queue-manager.md` already document the Phase 3 storage and replication behaviour.
- **N9** (input message role validation): open normative question, deferred by the developer to the end of the whole A2A 1.1 work.
- **Independent Sol phase audit** in a fresh session. Not started. Not Astra.
- **Commit**: none made. Commits need developer approval.
 developer approval.
