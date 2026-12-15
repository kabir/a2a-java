# Phase 6 consolidation manifest

Durable record of the Phase 6 documentation consolidation executed on the signed
base `406797b2dde3667d09d9ea1e8c87fdb76d950c98` (tree `f3d016dcceeee976c8eacda314cd2a42d54e0e15`). Every removed file
is recoverable verbatim via `git show` at that immutable base. Eligibility rule
(per the approved v2 design, per-file verified): a file was removed only if (a) it
belonged to an enumerated set, (b) the ledger (`implementation-progress.md`), the
phase `verification.md`, or the chain's final round records its findings/verdict, and
(c) it held no unresolved finding and no evidence absent from the consolidated
destination. Inbound references were checked per file for markdown links and
prose/backtick citations from retained docs; markdown links were repointed to this
manifest, prose mentions stay exact as historical text.

## Removed files (45)

| Removed path (immutable, at base) | Kind | Consolidated decision/proof | Recovery |
| --- | --- | --- | --- |
| `.claude/architecture/a2a-1.1/phase-3/progress-T13.md` | session/resume-coordination state | phase-3/handoffs/P3-T13.md + reviews/P3-T13-review-{A,B}.md + task-list.md row P3-T13 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/progress-T13.md` |
| `.claude/architecture/a2a-1.1/phase-3/progress-T14.md` | session/resume-coordination state | phase-3/handoffs/P3-T14.md + reviews/P3-T14-review-{A,B,C}.md + task-list.md row P3-T14 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/progress-T14.md` |
| `.claude/architecture/a2a-1.1/phase-3/progress-T16.md` | session/resume-coordination state | phase-3/handoffs/P3-T16.md + reviews/P3-T16-review-{A,B}.md + task-list.md row P3-T16 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/progress-T16.md` |
| `.claude/architecture/a2a-1.1/phase-1/resume-plan.md` | superseded resume-coordination plan | phase-1/verification.md (resume iteration records) + implementation-progress.md A02/A04 record | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-1/resume-plan.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T14-review-brief.md` | reviewer-instruction brief (completed chain) | phase-3/reviews/P3-T14-review-{A,B,C}.md + task-list.md row P3-T14 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T14-review-brief.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T18-brief-1.md` | reviewer-instruction brief (completed chain) | phase-3/reviews/P3-T18-{review,import-review,final-import-review}.md + task-list.md row P3-T18 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T18-brief-1.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T18-D6-brief.md` | reviewer-instruction brief (completed chain) | phase-3/reviews/P3-T18-D6-p3-t18-d6-review-1.md + phase-3/decisions-T18-D6.md | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T18-D6-brief.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-review-brief.md` | reviewer-instruction brief (completed chain) | phase-3/reviews/P3-T19-{review,final4-review,cancel-diagnosis}.md (final4 consolidates all rounds) + task-list.md row P3-T19 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-review-brief.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-rereview-brief.md` | reviewer-instruction brief (completed chain) | phase-3/reviews/P3-T19-{review,final4-review,cancel-diagnosis}.md (final4 consolidates all rounds) + task-list.md row P3-T19 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-rereview-brief.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-final-review-brief.md` | reviewer-instruction brief (completed chain) | phase-3/reviews/P3-T19-{review,final4-review,cancel-diagnosis}.md (final4 consolidates all rounds) + task-list.md row P3-T19 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-final-review-brief.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-final4-review-brief.md` | reviewer-instruction brief (completed chain) | phase-3/reviews/P3-T19-{review,final4-review,cancel-diagnosis}.md (final4 consolidates all rounds) + task-list.md row P3-T19 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-final4-review-brief.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-review-brief.md` | reviewer-instruction brief (completed chain) | phase-3/reviews/P3-T19-{review,final4-review,cancel-diagnosis}.md (final4 consolidates all rounds) + task-list.md row P3-T19 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-review-brief.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-rereview-brief.md` | reviewer-instruction brief (completed chain) | phase-3/reviews/P3-T19-{review,final4-review,cancel-diagnosis}.md (final4 consolidates all rounds) + task-list.md row P3-T19 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-rereview-brief.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-diagnosis-brief.md` | reviewer-instruction brief (completed chain) | phase-3/reviews/P3-T19-{review,final4-review,cancel-diagnosis}.md (final4 consolidates all rounds) + task-list.md row P3-T19 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-diagnosis-brief.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-A.md` | T12 review-chain intermediate | phase-3/reviews/P3-T12-review.md (chain ledger: per-round dispositions + final findings state) + P3-T12-review-H2.md (accepted) + task-list.md row P3-T12 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-A.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-A2.md` | T12 review-chain intermediate | phase-3/reviews/P3-T12-review.md (chain ledger: per-round dispositions + final findings state) + P3-T12-review-H2.md (accepted) + task-list.md row P3-T12 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-A2.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-B.md` | T12 review-chain intermediate | phase-3/reviews/P3-T12-review.md (chain ledger: per-round dispositions + final findings state) + P3-T12-review-H2.md (accepted) + task-list.md row P3-T12 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-B.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-B2.md` | T12 review-chain intermediate | phase-3/reviews/P3-T12-review.md (chain ledger: per-round dispositions + final findings state) + P3-T12-review-H2.md (accepted) + task-list.md row P3-T12 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-B2.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-C.md` | T12 review-chain intermediate | phase-3/reviews/P3-T12-review.md (chain ledger: per-round dispositions + final findings state) + P3-T12-review-H2.md (accepted) + task-list.md row P3-T12 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-C.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-D.md` | T12 review-chain intermediate | phase-3/reviews/P3-T12-review.md (chain ledger: per-round dispositions + final findings state) + P3-T12-review-H2.md (accepted) + task-list.md row P3-T12 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-D.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-E.md` | T12 review-chain intermediate | phase-3/reviews/P3-T12-review.md (chain ledger: per-round dispositions + final findings state) + P3-T12-review-H2.md (accepted) + task-list.md row P3-T12 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-E.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-F.md` | T12 review-chain intermediate | phase-3/reviews/P3-T12-review.md (chain ledger: per-round dispositions + final findings state) + P3-T12-review-H2.md (accepted) + task-list.md row P3-T12 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-F.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-G.md` | T12 review-chain intermediate | phase-3/reviews/P3-T12-review.md (chain ledger: per-round dispositions + final findings state) + P3-T12-review-H2.md (accepted) + task-list.md row P3-T12 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-G.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-H.md` | T12 review-chain intermediate | phase-3/reviews/P3-T12-review.md (chain ledger: per-round dispositions + final findings state) + P3-T12-review-H2.md (accepted) + task-list.md row P3-T12 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T12-review-H.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T17-fix2-review.md` | T17 fix-chain intermediate | phase-3/reviews/P3-T17-final2-review.md (final acceptance) + P3-T17-review.md (original) + task-list.md row P3-T17 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T17-fix2-review.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T17-fix3-review.md` | T17 fix-chain intermediate | phase-3/reviews/P3-T17-final2-review.md (final acceptance) + P3-T17-review.md (original) + task-list.md row P3-T17 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T17-fix3-review.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T17-fix4-review.md` | T17 fix-chain intermediate | phase-3/reviews/P3-T17-final2-review.md (final acceptance) + P3-T17-review.md (original) + task-list.md row P3-T17 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T17-fix4-review.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T17-final-review-rev1.md` | T17 final review, withdrawn acceptance (rev 1) | phase-3/reviews/P3-T17-final-review.md rev 2 withdrawal (removed below) and P3-T17-final2-review.md, which records the withdrawal and re-acceptance | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T17-final-review-rev1.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T17-final-review.md` | T17 final review intermediate (rev 2, CHANGES REQUIRED: F-2) | phase-3/reviews/P3-T17-final2-review.md: records F-2 closed by real production-path evidence and N9 open; task-list.md row P3-T17 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T17-final-review.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-rereview.md` | T19 re-review intermediate | phase-3/reviews/P3-T19-final4-review.md ('Earlier findings' consolidates every round) + kept P3-T19-review.md and P3-T19-cancel-diagnosis.md + task-list.md row P3-T19 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-rereview.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-final-review.md` | T19 re-review intermediate | phase-3/reviews/P3-T19-final4-review.md ('Earlier findings' consolidates every round) + kept P3-T19-review.md and P3-T19-cancel-diagnosis.md + task-list.md row P3-T19 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-final-review.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-review.md` | T19 re-review intermediate | phase-3/reviews/P3-T19-final4-review.md ('Earlier findings' consolidates every round) + kept P3-T19-review.md and P3-T19-cancel-diagnosis.md + task-list.md row P3-T19 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-review.md` |
| `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-rereview.md` | T19 re-review intermediate | phase-3/reviews/P3-T19-final4-review.md ('Earlier findings' consolidates every round) + kept P3-T19-review.md and P3-T19-cancel-diagnosis.md + task-list.md row P3-T19 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-rereview.md` |
| `.claude/architecture/a2a-1.1/phase-4/reviews/P4-T07-review-2.md` | P4-T07 intermediate review round | phase-4/reviews/P4-T07-review-3.md ('Status of the review-2 items') + P4-T07-review.md + handoffs/P4-T07.md | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-4/reviews/P4-T07-review-2.md` |
| `.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-1.md` | P3-T05 correction-round coordination | phase-3/reviews/P3-T05-review.md correction-1 re-review section (fresh execution evidence) + P3-T05-correction-9.md (last accepted) + task-list.md row P3-T05 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-1.md` |
| `.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-2.md` | P3-T05 correction-round coordination | phase-3/reviews/P3-T05-review.md correction-2 re-review section (fresh execution evidence) + P3-T05-correction-9.md (last accepted) + task-list.md row P3-T05 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-2.md` |
| `.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-3.md` | P3-T05 correction-round coordination | phase-3/reviews/P3-T05-review.md correction-3 re-review section (fresh execution evidence) + P3-T05-correction-9.md (last accepted) + task-list.md row P3-T05 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-3.md` |
| `.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-4.md` | P3-T05 correction-round coordination | phase-3/reviews/P3-T05-review.md correction-4 re-review section (fresh execution evidence) + P3-T05-correction-9.md (last accepted) + task-list.md row P3-T05 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-4.md` |
| `.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-5.md` | P3-T05 correction-round coordination | phase-3/reviews/P3-T05-review.md correction-5 re-review section (fresh execution evidence) + P3-T05-correction-9.md (last accepted) + task-list.md row P3-T05 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-5.md` |
| `.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-6.md` | P3-T05 correction-round coordination | phase-3/reviews/P3-T05-review.md correction-6 re-review section (fresh execution evidence) + P3-T05-correction-9.md (last accepted) + task-list.md row P3-T05 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-6.md` |
| `.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-7.md` | P3-T05 correction-round coordination | phase-3/reviews/P3-T05-review.md correction-7 re-review section (fresh execution evidence) + P3-T05-correction-9.md (last accepted) + task-list.md row P3-T05 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-7.md` |
| `.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-8.md` | P3-T05 correction-round coordination | phase-3/reviews/P3-T05-review.md correction-8 re-review section (fresh execution evidence) + P3-T05-correction-9.md (last accepted) + task-list.md row P3-T05 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T05-correction-8.md` |
| `.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T04-full-reactor-correction-followup.md` | P3-T04 follow-up coordination | phase-3/reviews/P3-T04-full-reactor-correction-review.md follow-up review section 1 + P3-T04-full-reactor-correction-followup-4.md (last) + task-list.md row P3-T04 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T04-full-reactor-correction-followup.md` |
| `.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T04-full-reactor-correction-followup-2.md` | P3-T04 follow-up coordination | phase-3/reviews/P3-T04-full-reactor-correction-review.md follow-up review section 2 + P3-T04-full-reactor-correction-followup-4.md (last) + task-list.md row P3-T04 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T04-full-reactor-correction-followup-2.md` |
| `.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T04-full-reactor-correction-followup-3.md` | P3-T04 follow-up coordination | phase-3/reviews/P3-T04-full-reactor-correction-review.md follow-up review section 3 + P3-T04-full-reactor-correction-followup-4.md (last) + task-list.md row P3-T04 | `git show 406797b2dde3667d09d9ea1e8c87fdb76d950c98:.claude/architecture/a2a-1.1/phase-3/handoffs/P3-T04-full-reactor-correction-followup-3.md` |

Carried-forward gap recorded with Set D: **N9** (input message role validation) is an
open normative question the T17 final acceptance explicitly does not resolve; it is
deferred by the developer to the end of the whole 1.1 work (see task-list.md row
P3-T20 and [rc-summary.md](rc-summary.md)).
## Kept exceptions (examined, retained, with reason)

| File | Reason retained |
| --- | --- |
| `phase-3/progress-T17.md`, `phase-3/progress-T18.md`, `phase-3/progress-T19.md` | Unique cited proof: retained reviews verify against their hash tables and correction-session records (8+, 5+, 4+ inbound citations from kept reviews/handoffs); deleting them would sever the accepted phase-3 review chains. |
| `phase-3/bob-progress.md`, `phase-3/codex-progress.md` | Unique checkpoint evidence (patch/file sha256 lists) cited by 15/11 retained docs. |
| `phase-3/progress-T18-D6.md` | Gate-referenced by `phase-3/decisions-T18-D6.md` (2 references). |
| `phase-1/follow-ups.md` | Linked from `phase-1/next-session.md` (frozen historical handoff) and referenced from the ledger; deleting would break a frozen inbound link. |
| `implementation-loop.md` | Self-described superseded stub kept because the frozen `phase-0/next-session.md` contains two markdown links to it (anchors `#phase-0-pin-semantics-and-baseline`, `#phase-commits-and-user-approval`); task workflow routes via `task-list.md` and this README instead. |
| `phase-5/progress-T06.md` | No phase-5 `verification.md` exists, no P5-T06 handoff exists, and the ledger records T06 only as cross-checks inside T07 records; this file is the only implementation + review-correction record for P5-T06 (interface exposure policy, private gRPC fixture route). |
| `phase-3/reviews/P3-T12-review.md`, `P3-T12-review-H2.md` | T12 chain ledger and final acceptance verdict. |
| `phase-3/reviews/P3-T17-review.md`, `P3-T17-final2-review.md` | T17 original review and actual final acceptance (the design v2 default kept pair was corrected per the independent review adjustment A1: `final-review-rev1.md` is a withdrawn acceptance and is removed). |
| `phase-3/reviews/P3-T19-review.md`, `P3-T19-final4-review.md`, `P3-T19-cancel-diagnosis.md` | T19 original review, final verdict, and unique root-cause diagnosis. |
| `phase-4/reviews/P4-T07-review.md`, `P4-T07-review-3.md` | P4-T07 original and final reviews. |
| `phase-3/handoffs/P3-T05.md`, `P3-T05-correction-9.md` | T05 original and last accepted correction. |
| `phase-3/handoffs/P3-T04.md`, `P3-T04-full-reactor-correction-followup-4.md`, `P3-T04-full-reactor-correction.md`, `P3-T04-full-reactor-diagnosis.md` | T04 original, last follow-up, correction, and unique diagnosis. |

## Stays historical (never repointed or rewritten)

- `phase-1/evidence/pre-correction/` and `pre-resume/` frozen snapshot copies keep their
  broken sibling links untouched (written for their original location).
- All `:line`/`:range`-suffixed code references in reviews are stale-by-design historical
  review context; they stay byte-exact.
- Pre-existing mis-prefixed repo-relative links in retained phase-4/phase-5 docs and
  reviews (e.g. `phase-4/handoffs/P4-T03.md` → `spec/src/main/java/org/a2aproject/sdk/spec/A2AErrorCodes.java`
  missing the `../../../` prefix) are baseline broken navigation, not renames:
  `spec/src/main/java/org/a2aproject/sdk/spec/A2AErrorCodes.java` exists at the base and
  at this tree. They are left as historical text pending any separate link-fix decision;
  this consolidation introduced no new broken link.
- `test.log` references (`task-list.md`, `phase-2/verification.md`,
  `phase-3/verification.md`, and prose mentions across phase-3/4/5 records) are untracked
  run artifacts of their own phase's run. They are **not** repointed to the Phase 6 build
  evidence, which is a different, later run; the `task-list.md` link is annotated in place
  and the phase `verification.md` links are left untouched as gate records.
- Prose/backtick mentions of removed files inside retained docs (e.g. the T12 chain
  ledger's per-round citations, `phase-3/handoffs/P3-T14.md` → `../progress-T14.md`,
  `phase-3/handoffs/server-common-flaky-tests.md` → `progress-T14.md`,
  `phase-3/reviews/P3-T13-review-B.md` → `progress-T13.md`,
  `implementation-progress.md` → `phase-1/resume-plan.md`) stay exact as historical text;
  the files they name are recoverable via the table above.
- Historical proofs keep historic selectors (test-class names such as
  `Phase2ProjectionTest`, `Phase5GrpcLiveTest`). The names lane of this combined
  post-RC cleanup candidate renamed 120 phase-numbered test/fixture classes
  (including those examples); historical references stay byte-exact, and the
  "Renamed identifiers" table below maps the selectors cited in retained docs
  to their current names.

## Renamed identifiers (names lane, combined candidate)

Historical selectors stay byte-exact in retained docs; this table maps the
selectors cited there to the current classes in this tree. The full 120-entry
rename list is recoverable from the cleanup diff against the signed base
(`git diff --name-status -M 406797b2dde3667d09d9ea1e8c87fdb76d950c98 | grep '^R'`).

| Historical selector | Current class | Current source |
| --- | --- | --- |
| `Phase2ProjectionTest` | `VersionProjectionTest` | [VersionProjectionTest.java](../../../../compat-0.3/server-conversion/src/test/java/org/a2aproject/sdk/compat03/conversion/VersionProjectionTest.java) |
| `Phase5GrpcLiveTest` | `GrpcLiveTest` | [GrpcLiveTest.java](../../../../tests/multiversion/grpc/src/test/java/org/a2aproject/sdk/tests/multiversion/grpc/GrpcLiveTest.java) |
| `Phase5GrpcLiveTransportTest` | `GrpcLiveTransportTest` | [GrpcLiveTransportTest.java](../../../../client/transport/grpc/src/test/java/org/a2aproject/sdk/client/transport/grpc/GrpcLiveTransportTest.java) |
| `Phase5LiveSessionTest` | `LiveSessionTest` | [LiveSessionTest.java](../../../../client/base/src/test/java/org/a2aproject/sdk/client/LiveSessionTest.java) |
| `Phase3Instrumentation` | `ClusterInstrumentation` | [ClusterInstrumentation.java](../../../../extras/queue-manager-replicated/tests-multi-instance/quarkus-common/src/main/java/org/a2aproject/sdk/extras/queuemanager/replicated/tests/multiinstance/common/ClusterInstrumentation.java) |
| `Phase3Cluster` | `MultiInstanceCluster` | [MultiInstanceCluster.java](../../../../extras/queue-manager-replicated/tests-multi-instance/tests/src/test/java/org/a2aproject/sdk/extras/queuemanager/replicated/tests/multiinstance/MultiInstanceCluster.java) |
| `Phase5LiveProfile` | `LiveFixtureProfile` | [LiveFixtureProfile.java](../../../../extras/queue-manager-replicated/tests-multi-instance/quarkus-common/src/main/java/org/a2aproject/sdk/extras/queuemanager/replicated/tests/multiinstance/common/LiveFixtureProfile.java) |
| `Phase5LivePublicMultiInstanceTest` | `LivePublicMultiInstanceTest` | [LivePublicMultiInstanceTest.java](../../../../extras/queue-manager-replicated/tests-multi-instance/tests/src/test/java/org/a2aproject/sdk/extras/queuemanager/replicated/tests/multiinstance/LivePublicMultiInstanceTest.java) |

## Link repoints performed (retained docs)

Markdown links that pointed at removed files were repointed here (a link fix, not a
history rewrite; prose mentions were left exact):

- `task-list.md` rows P3-T05 (corrections 1–8), P3-T14/P3-T16 (progress), P3-T19 (targeted
  cancel-rereview).
- `phase-3/handoffs/P3-T17.md` (fix4 targeted review).
- `phase-3/handoffs/P3-T19.md` (cancel-rereview targeted review).
- `phase-3/reviews/P3-T05-review.md` (correction 1–8 handoff links).
- `phase-4/handoffs/P4-T07.md` (second review).
