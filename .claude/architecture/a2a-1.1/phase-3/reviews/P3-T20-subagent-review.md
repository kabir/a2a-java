# P3-T20 independent review (subagent, read-only) — 2026-11-30

Requested reviewer: independent read-only review in a subagent, because Sol is unavailable
(developer's OpenAI credits exhausted for the month). The subagent tool cannot select a model;
it was spawned with the read-only `explore` type. Runtime model identity is **not verified**,
and this is not the Sol independent audit that AGENTS.md requires. The Sol audit remains
pending for a session where Sol can be selected explicitly.

## Verdict

ACCEPT WITH NOTES (subagent verdict, pending the Sol audit).

## Findings

| ID | Severity | Location | Finding | Disposition |
| --- | --- | --- | --- | --- |
| F1 | important | `api-migration.md` line 48 | Refresh row said "Not run", but P6 `RefreshProbe` ran and passed (`p4-p7-results.md`). | **Fixed** in this session: row now records the PASS. |

## Verified by the reviewer and by the coordinator

- `test.log` SHA-256 is `4479019cb1fe8c428dcfd93b0738ba4d5c8fd851b53040a154b46c332a1a2fbe`, as recorded.
- Build summary: 83 modules SUCCESS; `Phase3AuthorityMultiInstanceTest` 12/12; `MultiInstanceReplicationTest` 2/2.
- 0.3 harness: `PASS: 24 wire comparisons; 2 known-failure fingerprints`.
- 1.0 comparison: 0/4 event and 1/4 HTTP, as documented and accepted as carried over from Phase 2.
- Probes P1–P6 match their result files and run logs.
- Frozen Phase 0/1/2 paths have no diff against the Phase 0 baseline (`b99a291524db`).
- The three approved breaks are present in source.
- Dev docs contain the Phase 3 sections.

## Not verified

- The reviewer did not check the external edits to `verification.md` and `task-list.md` line by line for conflicts with the T20 claims. Those files were modified outside this session.
- The aggregate 5,274 test count was not re-summed from per-module reports.
