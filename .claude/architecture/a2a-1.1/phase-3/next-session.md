# Next session: Phase 3 T20 gate (handoff)

Read first: [verification.md](verification.md) (evidence index and gate status) and
[api-migration.md](api-migration.md) (inventory and approved breaks).

`checkpoints/phase3-complete.md` is **not** written. The plan allows it only when the evidence supports
Phase 3 completion, and the independent audit has not run yet (see below).

## Current state

- HEAD `22226270a` on `support/a2a-1.1.0`. The T20 changes are staged, not committed. Nothing is committed.
- Staged: `task-list.md`, `phase-3/api-migration.md`, `verification.md`, `next-session.md`, `api-probes/`
  (including the new `RawQueueProbe.java` and `RefreshProbe.java`), `evidence/` (without build output),
  and `docs/content/dev/server.md` and `client.md`. `git diff --cached` has 57 files and no build output.
- Not staged: repo-root `test.log` (kept untracked, cited by evidence), compiled probe classes
  (`classes-*`, `*/classes/`), and the extracted `frozen-1.0/` jars (derived from the tracked Phase 1 archive).

## Done in this session

1. Breaks approved by the developer (2026-11-30): `InMemoryTaskStore` constructor, `PayloadAndHeaders` non-null
   contract, and `EventTypeAndInterrupt` record shape. Recorded in `api-migration.md`.
2. P6 raw-queue and refresh examples run and pass: `run-p4-p6.sh` exits 0 for all five probes. Results in
   `api-probes/p4-p7-results.md`.
3. Dev docs updated: `docs/content/dev/server.md` (custom stores and emitter patterns) and
   `docs/content/dev/client.md` (1.1 input/observation, `timelineLength`).
4. N9 deferred by the developer to the end of the whole A2A 1.1 work.

## Remaining steps, in order

1. **Independent Sol phase audit** in a fresh session. Model: Sol, medium/normal. Not Astra. The auditor gets
   `verification.md`, `api-migration.md`, `api-probes/p1-p3-results.md`, `api-probes/p4-p7-results.md` and the
   evidence directory. Record requested model and role in the phase progress record. Do not record the model's
   own claim as verified telemetry. This could not be started from the current session: the available
   subagent tool cannot select Sol, and AGENTS.md requires an explicit Sol selection.
2. **Then write `checkpoints/phase3-complete.md`** only if the audit accepts the gate. Update
   `implementation-progress` to match.
3. **Re-run affected checks after any further change.** Changes to `src/main` need focused selectors and a
   Java 17 `mvn clean install`. Doc-only changes need no build. Probe changes need `run-p4-p6.sh`.
4. **N9 last, at the end of the whole A2A 1.1 work.** Client message-role validation (an input message's role
   is not validated) is an open normative question with no recorded approval
   ([P3-T17 final2 review, L-6b](reviews/P3-T17-final2-review.md)). If the developer rules that "role" includes
   the input message role, T17, T18 and T19 reopen with one validation change and one no-partial-mutation scenario.
5. **Commit only with developer approval.** Use Conventional Commits. Ask whether the commit relates to a
   GitHub issue.

## Rules for the next session

- Do not start the next task row or spawn workers without permission.
- Do not reopen accepted T17, T18, T19 or T18-D6 except for the N9 ruling in step 4.
- Do not rerun the full build just to replace the current log. Re-run only after `src/main` changes.
- Keep frozen Phase 0/1/2 inputs unchanged. Do not regenerate `expected/1.0`.
