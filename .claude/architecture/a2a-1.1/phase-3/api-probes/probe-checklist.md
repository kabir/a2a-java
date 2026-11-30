# P3-T20 API probe checklist

Scope source: `implementation-plan.md` P3-T20 (lines 1256–1269, 1282–1283). Probes are
evidence only. They do not change production code or frozen fixtures.

Classpaths: each probe compile/run uses a fresh candidate classpath recorded under
`phase-3/evidence/`. Frozen binaries come from the retained Phase 1/2 jars, never
from `/tmp` or the Phase 0 frozen runtime (not available on this machine).

Pattern to reuse: `phase-2/api-probes/pom.xml` (isolated javac via antrun,
Error Prone 2.42.0, NullAway 0.12.10, `--release 17`).

| ID | Probe | Expected result | Source of expectation |
| --- | --- | --- | --- |
| P1 | Old source linkage: a caller compiled against the frozen 1.0 classpath, run against the candidate | Compiles and runs. The only approved break is the non-exhaustive `switch` on `StreamResponse` (D1) | Phase 2 `LegacyCaller`/`LegacySwitch` |
| P2 | Old binary linkage: the retained Phase 1 `legacy-api-probes.jar` against candidate bytecode | Links, prints `Task record components=8` | Phase 2 record |
| P3 | NullAway non-null-message: caller dereferences `MessageSendParams.message()` with no null check | Documented behaviour under NullAway; result recorded, not assumed | Phase 2 `LegacyCaller` finding |
| P4 | Legacy-only custom `TaskStore` (no `AtomicTaskStore`) | Still accepted and used; ordinary flows work | Plan: "legacy-only custom TaskStore" |
| P5 | `AtomicTaskStore` opt-in | Selected only when the application provides it; behaves as the atomic path | Plan: "AtomicTaskStore opt-in" |
| P6 | Emitter migration examples: sink, refresh, delta, raw queue | Each example calls the public `AgentEmitter` methods (`updateStatus`, `addArtifact`, `complete`, `fail`, `submit`, `startWork`, `cancel`, `reject`, `requiresInput`) and gets the documented result | Plan: "emitter sink/refresh/delta/raw-queue migration examples" |
| P7 | Explicit-1.0 wrapper behaviour | Explicit 1.0 wrappers keep their Phase 2 output (the byte hashes in `phase-3/evidence/compat-evidence.md`) | Plan: "Preserve explicit-1.0 wrapper behavior" |

Run order: P1–P3 first (compile-time and binary checks). P4–P7 need the candidate
classpath and small in-process runs.

Stop rule: if a probe shows an unapproved break, stop and report it. Do not
change production code to make it pass.
