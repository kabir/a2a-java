# P3-T20 API probes P4–P7: results

Runner: `run-p4-p6.sh` (javac `--release 17` against the candidate server-common classpath,
`evidence/candidate-1.0-server-common.cp`). Each probe runs in its own JVM. Outputs:
`phase-3/evidence/api-probes-p4-p6/` (`summary.txt`, `compile.log`, per-probe logs). The latest run exited 0
for every probe.

Sources: `src/main/java/phase3probe/` (`ProbeHarness`, `LegacyStoreProbe`, `AtomicStoreProbe`,
`EmitterProbe`, `RawQueueProbe`, `RefreshProbe`).

Harness deviation: the probes call `DefaultRequestHandler` in-process with `authorizationRequired(false)`.
Without this, the handler's fail-closed default returns `TaskNotFoundError` for task creation before
any store is touched (first run, recorded in the logs). The probes test the store and emitter, not
authorization. The probes also use a `MainEventBusProcessor`, `InMemoryQueueManager` and a cached thread pool,
like the server-common test base.

| ID | Check | Result |
| --- | --- | --- |
| P4 | Legacy-only custom `TaskStore` + `TaskStateProvider` (not `AtomicTaskStore`), ordinary send | PASS: task persisted `TASK_STATE_COMPLETED`, `atomic=false` |
| P5 | `AtomicTaskStore` opt-in via shipped `InMemoryTaskStore` | PASS: `TASK_STATE_COMPLETED`, `authorityScope=PROCESS_LOCAL` |
| P6 | Emitter: `submit`, `updateStatus` (sink), `addArtifact` (delta), `complete` through the public `AgentExecutor` | PASS: `TASK_STATE_COMPLETED`, one artifact `artifact-1` |
| P6 | Raw-queue migration: `new AgentEmitter(context, queue)` over `InMemoryQueueManager.createOrTap(taskId)`, `submit`/`updateStatus`/`addArtifact`/`complete` | PASS: `TASK_STATE_COMPLETED`, one artifact `raw-artifact`. Uses only public classes; no internal wiring. |
| P6 | Raw-queue boundary: `addTask` on that raw-queue emitter | PASS as a boundary: rejected with `IllegalStateException` ("full Task emission requires execution-local proposal provenance"). Full-Task emission needs the three-argument constructor. |
| P6 | Refresh: create with a base-less `TaskProposal`, `refreshTask()`, a proposal on the captured base (committed), a proposal on the stale original base, then a fresh refresh and proposal | PASS: first `Committed`, stale `Rejected` (local conflict, task not failed), final `TASK_STATE_COMPLETED` |
| P7 | Explicit 1.0 wrapper behaviour | Covered by the earlier Phase 2 evidence in `phase-3/evidence/compat-evidence.md`: the selected-1.0 probes use `ServerVersionPolicy.V1_0`, and their candidate outputs are byte-equal to the Phase 2 hashes. Not re-run here |

Notes on the refresh probe: an earlier version called `submit()` and then `refreshTask()`. That failed with
`IllegalStateException: no authoritative Task exists`, because `submit()` is queued and the Task is not yet
authoritative when the executor reads it. The probe now creates the Task with a base-less full-Task proposal
first, so the refresh reads a committed Task. This is a probe-ordering fix, not a production change.

Limits:
- P4's `list()` throws `UnsupportedOperationException`; it is not exercised.
- P5 declares no `authorityCapabilities()` beyond the shipped store's own `PROCESS_LOCAL`, so this probe does not show a 1.1 shared-authority opt-in.
- Each probe runs one ordinary send. Concurrency and failure paths are not covered here; those are covered by the full build.
