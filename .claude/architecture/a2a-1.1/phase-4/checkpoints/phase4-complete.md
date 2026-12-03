# Phase 4 completion checkpoint — 2026-12-03

**Status:** Accepted by the developer on 2026-12-03, with the caveats below. The Phase 4 row of `task-list.md` was updated
the same day at the developer's request.

**Basis:** the evidence in P4-T09 ([handoff](../handoffs/P4-T09.md)), the independent review in
[P4-T09-review.md](../reviews/P4-T09-review.md) (ACCEPT WITH NOTES, no blocker), the adjudication
([P4-T09-adjudication.md](../reviews/P4-T09-adjudication.md)), and the developer instruction "let's complete the phase".
The reviewer ran no build or test, and its model identity is not verifiable in this sandbox. The review's should-fix items
were handled as listed in the handoff section "Disposition of the independent review".

**Model:** not verifiable in this sandbox. No Sol audit was run and none is claimed. As in Phase 3, the acceptance rests on
the developer's decision, not on a verified model audit.

**Evidence:** [verification](../verification.md), [API migration](../api-migration.md),
[deferred and known limits](../evidence/deferred-and-known-limits.md),
[post-Phase-6 backlog](../evidence/post-phase-6-backlog.md),
[per-class surefire table](../evidence/gate-a-surefire-classes.tsv), [trimmed run summaries](../evidence/gate-run-summaries.md),
[P4-T09 handoff](../handoffs/P4-T09.md).

**Gate numbers** (base HEAD `623b95bb0` plus the uncommitted P4-T09 working tree):

- Full build `mvn -B -ntp clean install` on Java 17: 83 modules SUCCESS, 5,680 tests run,
  0 failures, 0 errors, 121 skipped (the count includes the 9 `OpenTelemetryA2AIT` failsafe
  tests; Surefire XML alone gives 5,671). Wall time 26:14. Log `/tmp/p4t09/gate-a-full.log`,
  SHA-256 `5a370f6c4c87654e66107602524c26fb393ed7dc34f8d80d3a19cca4ebdb18e4`. No root
  `test.log` was written. The 121 skips are all explained: 108 JSON-RPC-only assumptions,
  10 pre-existing `@Disabled`, 3 Vert.x SSE parser-config. None are Docker or missing runtime.
- T13 multi-instance suite (`Phase3AuthorityMultiInstanceTest` + `Phase4CrossNodeMultiInstanceTest`):
  14 run, 0 failed, 0 skipped, first attempt. Log `/tmp/p4t09/gate-b-multi-instance.log`,
  SHA-256 `c853b2b7258d60cf75841ed00fcd7107aef4bd0c116a75956fcc87ee130f2409`.
- `PushNotificationSenderTest` flake: reproduced (a test timing assumption), fixed in the test
  only, and proven by repeated runs. Production is not at fault.
- Carry-over test gaps from the T08 review: closed except where the handoff lists a gap as
  not covered. No production hook was added.
- No production file changed in P4-T09 up to the gate runs. After the review, by developer decision (F3), two lines of `JSONRPCHandler` were changed (JSON-RPC rejects `currentGeneration` and the create-configuration delivery version for any policy but 1.1). Full build: 5,680 tests **before** that change. After it, the changed module and its dependents ran with 0 failures (transport/jsonrpc, reference/jsonrpc, tests/multiversion/jsonrpc, the two JPA store modules, OpenTelemetry integration, multitenancy JSON-RPC; `evidence/gate-run-summaries.md`). The Kafka single-instance tests and the multi-instance 14 were not re-run, and the full build is required again in Phase 6.

**Rulings and deferrals** (accepted with the phase, following the adjudication recommendations in
[P4-T09-adjudication.md](../reviews/P4-T09-adjudication.md)):

- Q1 no per-task or per-caller waiter cap (U8), Q2 `max-waiters` against the Quarkus worker pool (K3; review F4), Q3 the
  capacity error code (InternalError by decision), Q6 mid-stream snapshot (A1): accepted as they are.
- Q4 the committed-event-log default-on cost (U3): kept default-on; a test-only measurement task is deferred.
- Q5 the positive replicated-log cursor case is untested on every binding: the adjudication allows acceptance only with an
  explicit waiver. The developer confirmed on 2026-12-03 that "complete the phase" is that waiver. The test stays in the backlog.
- Everything deferred is listed, with timing, in [post-phase-6-backlog.md](../evidence/post-phase-6-backlog.md). The other
  limits are in the "Not proven" part of the verification and in the deferred list.

**Not run in P4-T09:** the TCK, the Phase 0 fixture harness and the API probes. The developer waived them for this gate (2026-12-03, review F6; deferred list K15).

**Not part of this gate:** N9 (client input message role validation) stays deferred by the
developer to the end of the whole A2A 1.1 work. Phase 5/6 obligations are not closed here.

**Commit:** none. Requires developer approval and the GitHub issue association answer.
