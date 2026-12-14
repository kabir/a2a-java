# ISX EnMaaS coordinator runbook (reusable)

Reusable procedure for running a reviewed A2A draft in ISX with an EnMaaS
coordinator. Applies to any named run; substitute the run's own identifiers
everywhere. Worked examples from the Phase 5 draft run are labelled with the
local artifacts they depend on — do not reuse those paths for a new run without
re-deriving them.

Architecture and report scope is deliberately concise: this runbook covers
coordination mechanics only. Product architecture deep-dives, conformance
gates and the plan's independent audit stay in their own tracked documents.

## 1. Establish the run

1. **Record the starting point.** Note the original worktree branch, the exact
   base commit SHA and its tree SHA before any work. Keep the original
   checkout and signing outside the relay repository.
2. **Carry forward accepted evidence.** Copy accepted uncommitted handoff
   evidence by content and verify its hashes; do not move the originals.
3. **Provision two separated roles.** One Pi/Git coordinator instance and a
   separate JDK/Maven/Podman worker template. The coordinator never performs
   implementation; workers never approve their own work.
4. **Pin the model per assignment.** Intersect the coordinator's control-over
   set with the host MCP template allowlist and check the live values. Give
   each assignment an explicit allowed model, and record observed provider and
   model from runtime metadata — a model's own claim is not verified
   telemetry.
5. **Distinguish two cost controls.** Zero cost *observed for a session* and
   an *enforced account-level model allowlist* are different controls; record
   both independently. Observing no spend on one session does not establish
   the account-level restriction, and vice versa.
6. **Set up the integration lane.** Use a private integration branch and a
   dedicated bare Git relay repository. Record draft commit authorization and
   issue association once, up front. A signed import is a separate operation
   and never blocks the draft.

## 2. Prove the relay before dispatch

1. Run the synthetic pilot with an old worker template and an explicit newer
   base, before any real work is dispatched.
2. Use the Mac's ISX Git helper to stage: the newer base, the implementation
   candidate at review and integration refs, and the independently reviewed
   result back on the Mac.
3. Compare the final commit and tree with the review target.
4. Confirm negative controls: a wrong SHA and an out-of-inventory instance
   are both refused.
5. Restart the coordinator and confirm prior transfer receipts are
   recognized.
6. Retain the checkpoint, the exact launch command and its output.

## 3. Request routing and the single relay daemon

- The coordinator places structured requests in its fixed run directory. Each
  route specifies approved instances and templates, repository paths, refs,
  direction, operation, expected SHA, and required ancestry.
- The host helper reads only that run directory, validates against its
  inventory, uses explicit Git argument arrays (no shell string building), and
  writes restartable receipts.
- **Run exactly one relay daemon per run.** Inventory changes are operator
  actions: stop the daemon, change the inventory, restart — never edit under a
  live daemon.
- Verify the receipt status and the destination SHA before consuming any ref.
- Transfer Git objects only through the helper. Keep raw Git object bytes out
  of model prompts, reports and logs; reference objects by SHA.

### Error recovery (single daemon / receipts)

- On any transfer failure, first check the receipt for the request ID: a
  completed receipt means the transfer already finished — do not re-send;
  resume from the persisted receipt.
- A request with a mismatched source SHA is refused by design. Preserve old
  receipts and issue a **new request ID** when retrying a corrected request;
  never overwrite or reuse a consumed receipt ID.
- If the fixed relay is unavailable, retain the lane checkpoint and diagnose
  the helper. Do not improvise alternate transports: **neither model sessions
  nor their logs are a Git transport.** (In the Phase 5 run, a coordinator
  retry tried a Git bundle fallback and bundle output reached the model
  session before interruption; no integration used that output.)

## 4. Implement and review (worker separation)

- Give each worker a source ref, exact base SHA, expected scope and finite
  command limits.
- Use a fresh implementation session and a fresh independent review session.
  The reviewer verifies candidate SHA, tree and ancestry; approval always
  lives in a session separate from the one that produced the work.
- Assign shared paths explicitly. Run dependency-ready work in parallel;
  reserve capacity for packaged two-node checks.
- A mixed result calls for checking test counts, failures and skips in
  addition to the process exit code.
- Route corrections back to implementation, then independently review the
  resulting candidate again.

## 5. Integrate, resume and close

- Advance integration serially after reviewing the disposition. When
  cherry-picking, record candidate and integrated SHAs and trees separately.
- Refresh evidence for affected paths against the integrated tree.
- Record implementation and review instance/session IDs, requested and
  observed model, exact commands and results, open concerns, and receipts.
- Close idle workers once their refs and evidence are retained and their
  assignment is finished.
- On resume: start from the checkpoint, persistent receipts and the actual
  integration branch and tree. Verify running sessions before starting
  replacements. Preserve the original assignment deadline and diagnosis
  history. Continue from the first incomplete step.

## 6. Close-out record

Close with the local draft ref, final commit and tree, the evidence map,
architecture review paths, and the exact gaps for the approved pin. Label
upstream-informed draft assumptions, the remaining exposure, and the formal
acceptance gates. Keep formal conformance and the plan's independent audit as
separate tracked work.

## 7. Worked examples (Phase 5 run — local artifacts, not reusable as-is)

These commands succeeded in the Phase 5 run. Each depends on local artifacts
that exist only on that Mac; substitute a fresh inventory for a new run.

- **Synthetic pilot launch** (depends on
  `/private/tmp/a2a-p5-one-command-smoke.py`, pinned to the run's named pilot
  instances and fixed paths):
  `python3 /private/tmp/a2a-p5-one-command-smoke.py`
  Checkpoint and host command record under
  `/private/tmp/a2a-p5-relay-smoke-20261214-r7`.
- **Phase 5 relay daemon** (depends on `/private/tmp/a2a-p5-relay.py` and the
  run directory `/private/tmp/a2a-p5-phase5-draft`). To load an updated
  inventory: stop the current relay process, then start
  `python3 /private/tmp/a2a-p5-relay.py /private/tmp/a2a-p5-phase5-draft serve --seconds 7200 --poll 2`
  from the Mac, and inspect the receipt for each request.
- **Observed quirk:** an integration branch in the coordinator worktree had
  to be mirrored to its scoped bare repo before the host's outbound fetch
  could see that branch.

## 8. Inspecting approved snapshots via isolated Mac Git

To inspect an approved snapshot without exposing it to any model session, use
the isolated Mac Git environment directly — never a coordinator or worker
instance:

1. On the Mac, in a dedicated scratch checkout (never the relay repository
   and never a session worktree), fetch the exact approved ref and SHA from
   the scoped bare repo.
2. Verify the commit SHA, tree SHA and ancestry with `git log`,
   `git show` and `git diff <base>..<candidate>` against the recorded base.
3. Confirm the snapshot matches the review disposition recorded in the run's
   reports before treating it as approved.
4. Keep all output in Mac-local files; only the derived conclusions (SHAs,
   trees, dispositions) — not raw object bytes — enter the run record.

## Restrictions (always in force)

- Exact refs and SHAs only: every transfer names an expected SHA and required
  ancestry; mismatches are refused, not repaired.
- No private credentials in any run artifact; credentials are host-proxied
  and never enter instances.
- No raw Git object bytes in prompts, reports or logs.
- No product code, integration branch, Maven, tests, GitHub, worker dispatch
  or network changes from the coordinator runbook lane.
