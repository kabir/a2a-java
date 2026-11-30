# Phase 4 discovery — provisional handoff

Discovery started 2026-11-26 16:00 UTC; assignment backstop 18:00 UTC.
Requested role/model: discovery using Terra, explicitly selected by the developer;
reasoning and speed were not specified. The serving model and settings are not
exposed as verified telemetry in this session. The later final plan and its
independent review are intended for separate Sol sessions.

This is a read-only source and document investigation, not an approved
implementation plan, a phase-start authorization, or a resolution of a spec
gate. Inspected repository HEAD `d869e957b310e2585409ac3b3adb166d7823d36c`;
the worktree was clean at the initial status check. T17–T20 work is in flight
outside this discovery, so re-inspect the final accepted sources and handoffs.
No tests, builds, or upstream refresh were run. In particular, the upstream
status described by older gate records is historical, not a fresh lookup.

## Scope and prerequisites

The [Phase 4 brief](../implementation-tasks.md#phase-4-observation-and-per-version-delivery)
requires coordinated snapshot/replay/live handover, bounded recovery and
long-poll, public client support across bindings, and per-config webhook version
delivery. It is primarily A06/A09/A12, with A03/A04/A07/A08/A13/A14 and the
applicable detailed [acceptance scenarios](../acceptance.md) still relevant.
Phase 5 live input and its G5 association/outcome questions are separate.

- T17's accepted JSON-RPC shared fixture is the prerequisite for T18/T19;
  reuse their final public-client scenarios and binding paths. Check what
  actually landed, including null-cursor subscribe and wrapper behavior.
- T20 depends on all earlier Phase 3 rows, including T13's unchanged real
  multi-instance suite rerun on final affected sources, full Java 17 clean
  install, migration/frozen-peer checks and independent phase audit. Existing
  earlier green builds do not substitute for these gates. See
  [T20](../phase-3/implementation-plan.md#p3-t20--compatibility-migration-and-phase-3-evidence-gate).
- G3 remains a substantive blocker to final replay/recovery controller
  contracts. The pinned RC's ordinary first-Task prose conflicts with its
  retained-cursor request rule; same-generation recovery and interaction-reset
  boundaries also remain open. The selected experimental interpretation and
  its normative limits are in [selected policies](../phase-0/selected-policies.md)
  and the [gate record](../phase-0/spec-gates.md#3-cursor--ordinary-conflict-remains-live-baseline-and-terminal-behavior-separated).
  Recheck the authoritative target and record evidence before finalization;
  do not treat an unmerged proposal as the target. Already-terminal ordinary
  subscriptions are rejected in the pinned RC; recover final state with GetTask.
- G1 final-spec reconciliation and G4/G6 normative residuals remain relevant
  to final claims. Selected experimental bootstrap/origin policies are already
  recorded; do not reopen them as if no SDK policy exists.

## Existing seams and likely work boundaries

These are discovery groupings, not assigned tasks or final ordering. The Sol
planner should check exact APIs, files, test commands, compatibility and review
boundaries against accepted Phase 3 and the resolved target.

1. **Authority, replay and recovery.** `server-common/.../events/PublicationReconciler.java`
   and `OrderedTaskPublisher.java`, plus `DefaultRequestHandler.onSubscribeToTask`,
   provide an opt-in Phase 3 initial attach/snapshot handover and bounded
   close-on-gap path. The handler registers the queue before the authoritative
   snapshot when the reconciler is configured, filters covered delivery, and
   rejects terminal tasks. They do not establish retained replay or repeated
   replacement snapshots. Investigate an atomic watermark/replay contract,
   bounded retention/expiry and cross-node ordering against the accepted
   authority and queue implementation. Timeline is not an artifact-chunk log;
   durable replay/outbox is not a mandatory baseline. Reuse
   `PublicationGapRecoveryTest` and T13's real-infrastructure fixture, extending
   evidence where final source changes require it.
2. **Long-poll.** `TaskQueryParams.currentGeneration` already exists, but the
   current handlers guard it and inspected REST/gRPC clients reject it. Design
   check/register/recheck without lost wakeups, finite waiter/read deadlines,
   authorization and cleanup on cancellation, disconnect and terminal state.
   Examine in-memory and JPA/shared-authority notification and failure behavior;
   a process-local wakeup alone cannot establish the supported cluster contract.
   The SPI already declares `getTaskAsync` with an unsupported default; inspect
   actual implementations and wrapper propagation at final HEAD.
3. **Client observation.** `TaskObservation`, `OrdinaryInputObservation`,
   `ClientTaskReducer`, `TaskView`, and `GenerationReliability` provide Phase 3
   ordinary-send reduction and lifecycle. `VersionedClientTransport.observe`
   is additive with an unsupported default, while Phase 3 scopes built-ins to
   null cursors; `Client` has no public cursor observation entry point at the
   inspected revision. Build the later controller on established handles and
   preserve callbacks/wrappers rather than bypassing them. Check no-baseline
   replay, separate as-of synchronization and history/timeline coverage,
   unknown entries versus unknown whole frames, zero/equal-generation taint,
   replacement windows, cancellation/readiness and one terminal outcome. An
   independently fetched GET plus live stream is not a coordinated handover.
4. **Versioned webhooks.** `TaskPushNotificationConfig` already has an optional
   `protocolVersion`; `PushNotificationConfigStore` has a versioned `setInfo`
   companion; in-memory and JPA stores already retain version metadata, and
   `BasePushNotificationSender` projects by version before formatting. These
   are useful starting points, not evidence that A12 is complete. The inspected
   create handler passes the request version to the store, and the store's null
   resolution refers to the legacy `AgentInterface.CURRENT_PROTOCOL_VERSION`
   constant (currently `1.0`). Trace explicit config value versus request version,
   conflict validation, returned DTOs and legacy null metadata end to end;
   do not assume existing plumbing already meets the architecture's canonical
   per-config rule. Preserve enrollment ordering and the accepted cross-writer
   webhook dispatch/quiescence behavior from T11/T13.
5. **Binding integration and evidence.** Inspect JSON-RPC, REST and gRPC server
   handlers, routes, clients and both OpenTelemetry wrapper families after
   T17–T19. Preserve explicit 1.0/0.3 behavior and check capabilities through
   wrappers. Demonstrate real public clients observing the same task, plus raw
   malformed/unknown cases and unchanged historical peers. Existing types/codecs
   alone do not demonstrate the production path.

## Acceptance traces for the final planner

- Attach races with commits; retained, expired and unavailable cursor ranges;
  bounded retention, restart/node failure and terminal-subscription behavior.
- Lost final publication with no subsequent mutation; unavailable authority,
  missing generation, overflow, slow consumer and late arrivals. Recovery must
  not allocate a mutation, emit a webhook or silently duplicate chunks/history.
- Long-poll below/equal/above current generation, race during waiter registration,
  timeout/disconnect, authorization and resource cleanup, including the
  supported multi-instance authority.
- Partial replay without a baseline; zero/finite/unknown history and timeline
  windows; migrated gaps; known-generation unknown timeline entry versus an
  unknown whole frame; snapshot replacement and equal-generation reliability.
- Config create/get/list round-trip and persistence/restart for 0.3/1.0/1.1 on
  the same task, fixed 1.0 fallback for missing legacy metadata, invalid or
  conflicting versions, and old-version filtering before formatter invocation.
- All-binding public SDK tests plus raw wire and frozen independent peer layers;
  explicit selected versions, wrapper interception and no leaked handles.

## Phase 3 cost lessons for Phase 4 planning — 2026-11-26

The records do not provide a comparable token/time breakdown by cause, so the
following are evidence-based opportunities, not measured savings estimates.
Phase 3 included a genuinely large, interdependent job: atomic task authority,
legacy projections, publication, JPA, replication, cross-writer webhooks,
failure recovery, client reduction and three production bindings. Important
findings must not be dismissed as process noise.

- **Review-driven rework was substantial.** T05 required nine correction
  re-reviews, including repeated wrapper/provenance and legacy-summary cases;
  the [review](../phase-3/reviews/P3-T05-review.md) records concrete P1/P2
  defects. T11's [review](../phase-3/reviews/P3-T11-review.md) found real
  ordering, resource, epoch and recovery failures across eight versions.
  T12's [handoff](../phase-3/handoffs/P3-T12.md) also records multiple incomplete
  review contexts. These numbers describe recorded cycles, not their token cost.
- **Some tasks combined several independently difficult boundaries.** T05
  mixed proposal normalization, materialization, wrappers, legacy projection
  and response behavior. T11 coupled a gate/state machine, two stores,
  asynchronous dispatch, replication and compatibility wrappers. Splitting a
  task by reviewable contract can reduce candidate size and isolate defects,
  but excessive splitting adds sessions, handoffs and rework at seams.
- **Repeated large test runs are a concrete cost.** T12's handoff records four
  broad reactor runs on v2, v3, v5 and v6, in addition to focused checks. The
  v4 change was tests/docs and the v5/v6 deltas were narrower; whether each run
  was justified at the time is not established by this retrospective. Phase 4
  should plan affected selectors per change, and run the required broad gate at
  its designated boundary; repeat broader tests only when the change or
  unresolved risk warrants it. Never replace required final/real-infrastructure
  evidence with unit tests.
- **Prompt/context inflation is plausible, not proven.** The Phase 3 plan is
  about 1,347 lines, architecture 1,175, and T05's review 1,642. These sizes do
  not show what agents actually loaded or their token use. Do not repeatedly
  paste whole documents or correction histories by default. Give each assignee
  its task brief, exact acceptance/invariants, affected paths, current status,
  focused commands and links to relevant sections; let it fetch more as needed.
  An independent reviewer gets the actual diff, scope, invariants and prior
  unresolved findings, not a replacement for independent examination. Keep
  older evidence accessible rather than erasing it.

For the eventual Sol plan:

1. Define reviewable slices around stable contracts, not file-count targets.
   Candidates to investigate are replay/attachment authority, long-poll,
   client observation, webhook version selection and per-binding integration.
   Explicitly map shared files and invariants before splitting; retain one
   public end-to-end slice early and an all-binding phase gate. T17–T19's
   established fixture may make later slices cheaper.
2. Specify short adversarial traces *before* implementation, especially the
   commit/attach window, replay expiry, unknown entries, cross-node wakeup,
   cancellation/terminal races and versioned wrapper/projection paths. Test
   real runtime wiring early where needed: T11's later review found a Quarkus
   decorator issue despite unit construction, and T13 found a publication
   ordering window that its existing live test did not exercise. This aims to
   reduce successive narrow fixes, not remove independent review.
3. Batch related corrections and their targeted regression tests before one
   focused re-review; use a stable candidate and an explicit unresolved-findings
   list. Reuse unchanged evidence and avoid restarting a whole-phase audit for
   a narrow correction. Preserve separate implementation and independent review.
4. Use Luna medium/normal for bounded implementation, Sol medium/normal for
   necessary planning/review/diagnosis, as the existing policy states. The
   developer may explicitly select Terra for a bounded alternative. Do not
   promise savings without usage telemetry or implicitly change model policy.
5. The developer can assign independent slices concurrently when their contracts,
   prerequisites and files permit; use separate worktrees or otherwise avoid
   shared-file/build-output conflicts. Do not parallelize dependent work merely
   to increase utilization. Assignments, integration and review remain explicitly
   developer controlled.

These are planning recommendations, not changes to the approved architecture,
gates, phase acceptance, task bounds or review/commit permissions.

## Handoff

After Phase 3 is accepted, refresh the revision, task handoffs, gates and actual
source paths; then a Sol planning assignment can turn these groupings into
bounded, independently reviewable tasks with concrete commands and prerequisites.
The task list currently says to plan Phase 4 after prerequisites and gates are
resolved; this provisional discovery does not change that status. Do not begin
implementation or claim Phase 4 acceptance from this record.

One exploratory `rg` included a nonexistent `PushNotificationConfig.java` path
and returned an error; the actual type `TaskPushNotificationConfig.java` was
subsequently inspected. No runtime behavior was verified in this assignment.
