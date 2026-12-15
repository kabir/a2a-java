# Phase 6 evidence index — where the canonical details live

Reader routing from the [RC summary](rc-summary.md) to the remaining canonical
design/reference records in this repository, plus the named external source-of-record
for each Phase 6 relay evidence artifact (2026-12-15). Nothing in this index replaces
those records; it only locates them.

## Current architecture and decisions

| Area | Canonical record |
| --- | --- |
| Proposed architecture (provisioning, protocol policies, storage/replication, migration, live execution, specification gates, production client) | [../architecture.md](../architecture.md) |
| Compatibility design assessment (0.3 → newer core boundaries) | [../compatibility.md](../compatibility.md) |
| Specification changes (server research, client consequences, 1.0.1 inherited corrections) | [../spec-delta.md](../spec-delta.md) |
| Evidence-based acceptance criteria A01–A14 | [../acceptance.md](../acceptance.md) |
| Validation scenarios (version matrix, client usability, server scenarios, open decisions) | [../validation.md](../validation.md) |
| Authoritative task ledger (all phase implementation/review dispositions) | [../implementation-progress.md](../implementation-progress.md) |
| Task workflow, current statuses, dependencies | [../task-list.md](../task-list.md) |
| Implementation guide and model/token-cost policy | [../implementation-tasks.md](../implementation-tasks.md), incl. [model-selection-and-token-cost-policy](../implementation-tasks.md#model-selection-and-token-cost-policy) |
| Task bounds, run limits | [../acceptance.md#run-limits](../acceptance.md#run-limits) |

## Open protocol gates (G5-D / G5-H / G5-O)

| Area | Canonical record |
| --- | --- |
| Gate definitions and evidence matrix | [../phase-5/implementation-plan.md](../phase-5/implementation-plan.md) (gate table and request-to-commit evidence matrix) |
| Settled negatives and RC facts | [../phase-0/spec-gates.md](../phase-0/spec-gates.md), [../phase-0/decisions.md](../phase-0/decisions.md), [../phase-0/http-live-ambiguity.md](../phase-0/http-live-ambiguity.md) |
- The authoritative open-gate status record (settled vs evidenced vs remaining
  questions per gate, upstream #2415 context) is the scoped relay evidence
  `G5-D-H-O-status.md` (2026-12-14/15); its settled statements trace to the pinned
  prose/proto and in-repo plan/matrix above. The gates are retained open; see
  [rc-summary.md](rc-summary.md#open-protocol-gates-g5-d--g5-h--g5-o--retained-not-closed).

## Per-phase historical proof (frozen; gate records)

Each phase directory stays in place as frozen history; its gate record is the
`verification.md` (+ `checkpoints/`) inside it:

| Phase | Settled | Gate record |
| --- | --- | --- |
| [phase-0](../phase-0/README.md) | Pin semantics, baseline, spec gates, decisions | [../phase-0/exit-review.md](../phase-0/exit-review.md); fixtures are build-load-bearing and never edited |
| [phase-1](../phase-1/verification.md) | Wire/transport evidence incl. provider isolation | [../phase-1/verification.md](../phase-1/verification.md) |
| [phase-2](../phase-2/verification.md) | Model/binding phase | [../phase-2/verification.md](../phase-2/verification.md) |
| [phase-3](../phase-3/verification.md) | Mutation/observation, T01–T20 | [../phase-3/verification.md](../phase-3/verification.md), [checkpoints/phase3-complete.md](../phase-3/checkpoints/phase3-complete.md) |
| [phase-4](../phase-4/verification.md) | Cursor/long-poll | [../phase-4/verification.md](../phase-4/verification.md) |
| [phase-5](../phase-5/implementation-plan.md) | Live execution (gates open) | handoffs under [../phase-5/handoffs/](../phase-5/handoffs/); [enmaas coordinator runbook](../phase-5/enmaas-coordinator-runbook.md) |

Note: phase-5 has no `verification.md`; its per-task records are the
[ledger](../implementation-progress.md) sections and the phase-5 handoffs.
`phase-5/progress-T06.md` is retained as the only implementation + review-correction
record for P5-T06.

## Phase 6 relay evidence (source-of-record, outside this repository)

The RC summary's figures trace to these scoped relay evidence artifacts (2026-12-15;
byte-identical originals retained in the relay evidence directory, not imported here
because they embed private worktree/relay provenance metadata):

| Artifact | Content (canonical for) |
| --- | --- |
| `final-integrated-review.md` | Final verdict (PASS for the exact integrated content); git-identity verification; skip accounting |
| `final-rc-evidence-map.md` | A01–A14 and validation-row annotations at the integrated SHA; wire fingerprints; known gaps; P6-F01 repeat checks |
| `final-architecture-guide.md` | Six-section architecture at the integrated SHA (discovery/validation split, JPA profile fix, pinned runtime scope) |
| `integrated-full-build-corrected.md` | Canonical full-reactor build reference (83/83; 6,281/0/0/121 single-traversal count) |
| `integrated-topology.md` | Packaged two-node / opt-in public / JPA topology rerun (36 executed) |
| `integrated-compat-protocol.md` | 21-cell matrix, selector runs, Layer 2/3 probes, TCK re-check |
| `G5-D-H-O-status.md` | Open-gate authoritative status (upstream #2415) |
| `signed-import-verification.json` | Signed import record (reviewed draft `2799ae7b48`, signed `ce1da5a19`/`406797b2`, tree `f3d016dc`, signature verification PASS both) |

## RC pin and evidence baseline

The pinned spec revisions (`v1.0.0` `17369575…`, `v1.0.1` `33035925…`,
`v1.1.0-rc` `78e1d6a1f7f118c8e9bc830b04a8579c1119cb78`) and the SDK base commit are
recorded in the [README evidence baseline](../README.md#evidence-baseline) and
[spec-delta.md](../spec-delta.md).

## Consolidation record

Interim coordination files removed by the Phase 6 documentation consolidation are
mapped — with per-file recovery at the immutable base
`406797b2dde3667d09d9ea1e8c87fdb76d950c98` — in
[consolidation-manifest.md](consolidation-manifest.md).
