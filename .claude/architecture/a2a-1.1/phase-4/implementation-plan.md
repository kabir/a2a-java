# A2A 1.1 Phase 4 implementation plan — observation and per-version delivery

Status: **revised after [plan review](plan-review.md) (F1–F14 applied); awaiting
developer confirmation**. Planning only; no runtime change, task start or commit is
authorized by this file. Inputs: the
[Phase 4 brief](../implementation-tasks.md#phase-4-observation-and-per-version-delivery),
[discovery](discovery.md), [architecture](../architecture.md) (line ranges cited per
task), [acceptance](../acceptance.md) A06/A09/A12 (plus A03/A04/A07/A08/A13/A14 where
noted), [selected policies](../phase-0/selected-policies.md) (G3) and the accepted
[Phase 3 close-out](../phase-3/checkpoints/phase3-complete.md).

## Overview

On top of the accepted Phase 3 authority/publication/reducer work, Phase 4 adds:

1. **Cursor observation**: coordinated snapshot/replay/live handover with bounded
   retention, and gap recovery.
2. **Long-poll**: `TaskQueryParams.currentGeneration` honoured end to end, no lost
   wakeups, finite resources.
3. **Per-config webhook delivery version**: explicit version, else creating request's
   version, else fixed `1.0`; stable across persistence/restart.
4. **Public client + all three bindings** for the above, with mixed 0.3/1.0/1.1
   observers on one task, then one phase gate.

### Verified starting point (re-verify the lines a task touches)

- Server: `RequestHandler.onObserveTask` is a **default method** rejecting a non-null
  cursor (`RequestHandler.java:77–82`); `DefaultRequestHandler` has no override and
  `OpenTelemetryRequestHandlerDecorator` (extras/opentelemetry/server) overrides
  `onSubscribeToTask`/`onGetTask` but **not** `onObserveTask`.
  `JSONRPCHandler.onObserveTask` throws `UnsupportedOperationError` for a cursor
  (`:504`); `rejectUnsupportedQuery` rejects any `currentGeneration` (`:973`). REST
  (`RestHandler.java:499/557`) and gRPC (`GrpcHandler.java:509/807`) parse both then
  reject. All three call `rejectDeliveryVersion` on push-config create and on
  `sendMessage` configuration.
- Server core: the T14 `PublicationReconciler`/`ChildQueue` gate gives
  attach-before-snapshot, covered-event discard and coalesced authority reads. There
  is **no replay retention and no committed-event tap for waiters**.
- Client: `ClientInputPolicy.validateObserve/validateTaskQuery/
  validatePushNotificationConfig` (`:30/:56/:71`) reject cursor, `currentGeneration`
  and `protocolVersion` before I/O; `JSONRPCTransport:351`, `RestTransport` and
  `GrpcTransport` `observe` reject `lastSeenGeneration`. `Client` already exposes
  push-config create/get/list/delete (field blocked, not absent). Both OpenTelemetry
  client wrappers already pass `observe` and `getTaskAsync` through.
- Webhooks: `TaskPushNotificationConfig.protocolVersion`, store
  `setInfo(config, version)`, in-memory/JPA persistence and the
  `BasePushNotificationSender` default `"1.0"` exist. `AgentInterface.
  CURRENT_PROTOCOL_VERSION` is `"1.0"`, so null resolution already yields 1.0. The
  real gaps: `DefaultRequestHandler` passes `context.getRequestedProtocolVersion()`
  to `setInfo` (`:1094, :1317, :1545, :2070`) and ignores an explicit
  `config.protocolVersion()`; no conflict check; handlers/clients reject the field.
  Proto `protocol_version = 7` documents "request version, else 1.0".

## Agents and roles

All Phase 4 work runs in Bob sandboxes. No task depends on any other model, so the
Phase 3 Sol/Luna/Terra role split does not apply here.

| Role | Who |
| --- | --- |
| Implementation | One Bob sandbox per task, on its own branch |
| Independent review of a frozen candidate | A separate fresh-context Bob session (or subagent) given only the diff, the card and the unresolved-findings list; never the implementing session |
| Diagnosis checkpoint (3 failed attempts on one defect) | A fresh Bob session given the failing test, the attempts so far and the card |
| Phase gate review (T09) | A fresh Bob session or subagent on the actual diff and evidence |

- **Subagents are allowed** (developer permission for Phase 4, which overrides the
  default "no subagents" line in `AGENTS.md` for this phase only). Use them for
  read-only exploration or searching that would flood context, for running a long
  focused test and summarizing it, and for the independent review of a frozen
  candidate. Do **not** use them to edit code in parallel with the implementing
  session, and do not delegate the implementation of a card. Subagent use costs
  tokens, so skip them when one or two direct tool calls would do.
- Record the reviewer's identity as "fresh-context Bob session/subagent; model identity
  unverified". Do not present self-reported identity as telemetry.
- An accepted task stays accepted. After the phase, an optional combined review of the
  T01–T03 final diff (the concurrency-heavy code) may be run; its findings become
  ordinary corrections, never a phase restart.

## Cost controls (apply to every task)

1. **Self-contained cards.** Each card has `Load:` (exact architecture line ranges
   and 2–3 files to open), `Selector:` (focused Maven command) and its trace IDs.
   An implementor loads that, `AGENTS.md`, and the named predecessor handoffs only.
   It does not reload the whole architecture, the Phase 3 plan or review ledgers.
2. **Tests first** from the trace catalog (latches/barriers/injected clock, no
   sleeps). Expected RED runs are not failed attempts.
3. **Focused selectors only.** No reactor/`clean install` run before T09 without
   developer approval. If a task changes code its selector does not exercise, add the
   **named** extra test classes to that task's card; do not widen ad hoc.
4. **Real runtime wiring early.** The first binding slice (T06) runs through the
   Quarkus reference app, including the OpenTelemetry server decorator.
5. **One real cross-node check before the gate.** One focused T13
   multi-instance class runs once in T07 so T09 does not discover rework.
6. **Batch corrections.** One findings list against a frozen candidate; fix the whole
   list with a regression test per finding; re-review the **correction diff and
   unresolved list only**.
7. **Merged reviews.** T01+T02 reviewed once; the REST+gRPC mirror (T08) reviewed once.
8. **Short handoffs:** changed files, exact commands/results (incl. skips),
   unresolved findings, next action.
9. Existing limits: one assignment at a time, two-hour backstop, finite commands,
   diagnosis checkpoint after three substantive attempts without progress.

## Dependency and parallelism map

```
T01 replay log + committed-event tap + cursor attach ─ T02 gap recovery ──┐ (review T01+T02 once)
        │                                                                   │
        └─ T03 long-poll (consumes T01's tap)                               │
T04 webhook version (server/stores)  ← independent                          │
T05 client observation core + long-poll entry point ← independent           │
                                                                            ▼
T06 JSON-RPC unary (needs T03, T04, T05) → T07 JSON-RPC cursor (needs T02, T05, T06)
                                            → T08 REST+gRPC mirror (needs T07) → T09 gate
```

- **Genuinely parallel (separate sandboxes/branches): T01 ∥ T04 ∥ T05.** T04 edits
  `DefaultRequestHandler` push-config call sites; T01 edits
  `onSubscribeToTask`/new `onObserveTask` override. Different methods, so a textual
  conflict at integration should be small; the developer resolves it and re-runs both
  selectors once on the integrated branch.
- **T01 owns the committed-event tap** (replay-log feed and waiter notification, local
  and replicated events, one design). T03 consumes it, so T03 is based on a branch
  that already contains T01's tap (the tap is T01's first commit) and is not parallel
  to T01's start.
- Assignment, integration and commits stay developer controlled.

## Sandbox and branch workflow

Each task runs in its own sandboxed agent on the branch it is given. The plan
assumes no shared working tree.

1. **Base branch.** A task's branch must be based on the integrated result of every
   task in its `Depends on:` line (for example T06 on T03+T04+T05; T07 on T02+T05+T06;
   T08 on T07). The developer provides that base. Do not start a dependent task from a
   base that lacks the predecessor's code **and** its handoff, because `Load:` lines
   cite predecessor handoffs.
2. **Independent tasks** (T01, T04, T05) may start from the same Phase 3 base. They
   never depend on each other's unmerged work.
3. **Do not edit shared status files from a sandbox.** This plan file and
   `task-list.md` are updated by the developer at integration. A sandbox writes only:
   its code/tests and its own `phase-4/handoffs/P4-Tnn.md` (and, for a reviewer,
   `phase-4/reviews/P4-Tnn-review.md`). Unique per-task paths avoid merge conflicts.
4. **Integration is a developer step**: merge accepted branches in dependency order and
   run the affected selectors once on the integrated branch (no per-sandbox cross-merge
   re-runs). Checkpoint commits follow the existing explicit-authorization rule.
5. **Environment.** The developer confirmed the sandboxes can run everything, including
   Maven, the Quarkus reference modules and Docker (JPA and multi-instance tests: T03 L6,
   T04 JPA restart, T07 cross-node, T09). Docker-dependent tests must therefore actually
   execute; a skipped Docker test is not evidence, so record executed and skipped counts
   in the handoff.
6. **Shared fixture serialization.** The T17 public-client fixture is extended by T06,
   then T07, then T08. These are strictly sequential branches, never concurrent, to
   avoid fixture conflicts.
7. Each handoff states: base commit/branch, changed files, exact commands and results
   (incl. skips), unresolved findings, and which predecessor handoffs it read.

## Trace catalog (tasks cite IDs)

| ID | Trace | Layer | Acceptance |
| --- | --- | --- | --- |
| R1 | Commit races subscribe attach (before registration / between registration and snapshot / after): no gap or duplicate generation | server-common | A09 |
| R2 | Cursor retained: replay strictly after cursor, no opening Task, then live | server-common; public (T07) | A09 |
| R3 | Cursor expired/unavailable/after restart/above head: replacement snapshot at stored generation, then later events | server-common; public | A09 |
| R4 | Retention bound: deterministic eviction (injected clock/size); eviction during an attach | server-common | A09 |
| R5 | Already-terminal subscribe rejected (GetTask for final state); terminal during replay delivers terminal then closes | server-common; public | A09 |
| R6 | Replay/snapshot recovery never a mutation: no webhook, no replication, no new generation | server-common | A06 |
| R7 | Lost terminal publication, no later mutation: bounded recovery or close; unavailable authority, overflow, slow consumer, late arrival | server-common; public | A06/A09 |
| R8 | Old-version (0.3/1.0) observer on same task: filtered generations still advance accounting; replay/snapshot projected per version | server-common; public | A03/A09 |
| R9 | Cross-node: event committed on node A reaches node B's log/waiters; cursor retained on one node only falls back to snapshot | real infra (T07) | A06/A09 |
| L1 | Long-poll below / equal / above current generation | server-common; public | A09 |
| L2 | Commit between check and waiter registration: no lost wakeup | server-common | A09 |
| L3 | Timeout returns current state within the finite bound; disconnect/cancel/terminal remove the waiter; no leaked waiter/task | server-common; public | A09 |
| L4 | Authorization on register and wake | server-common | A09/A03 |
| L5 | Waiter capacity bound: bounded failure | server-common | A09 |
| L6 | Shared-authority (JPA) write on another node wakes/times out a waiter within the recheck bound | JPA store test; real infra (T07) | A09 |
| W1 | Create config: explicit valid version kept; absent → creating request version; invalid/unsupported rejected | server-common; public | A12 |
| W2 | Existing config: stored version preserved; no metadata → fixed `1.0`; conflicting explicit vs stored rejected | server-common | A12 |
| W3 | Round-trip create/get/list returns canonical version; persistence/restart (in-memory, JPA) | store; public | A12 |
| W4 | 0.3/1.0/1.1 configs on one task use own payload policy; user artifacts/new events suppressed **before formatter** | server-common | A12/A03 |
| W5 | Enrollment ordering and T11/T13 cross-writer dispatch/quiescence unchanged | regression | A06/A12 |
| C1 | Cursor with no baseline: `NO_BASELINE`, raw updates, partial Task; later snapshot establishes baseline | client fake transport | A09 |
| C2 | Zero/finite/unknown history and timeline windows; migrated gaps; snapshot never proves lifetime history | client | A09 |
| C3 | Known generation + unknown timeline entry → incomplete view, no sequence gap; unknown whole frame skipped, no fabricated cursor | client | A09 |
| C4 | Replacement snapshot replaces (not appends); no duplicate history/chunks; zero/equal-generation taint kept | client | A09 |
| C5 | Ready/cancel/deadline races; one terminal outcome; no `cancelTask`; no leaked handles/threads/channels; long-poll cancel | client; public | A09/A11 |
| C6 | New parameters (cursor, `currentGeneration`, config version) pass through both OpenTelemetry client wrappers; capabilities intersect; failing wrapper never bypassed | wrapper tests | A04/A14 |

## Decisions

**D1 — mid-stream resynchronization: DECIDED (developer, easiest option).** On a gap,
replay the retained range if available; otherwise keep the existing bounded close
(T14 behaviour; the client uses GetTask or resubscribes with its last cursor). A
replacement snapshot is used **at attach** only (R3). No per-binding legality
research is needed in Phase 4. The fuller mid-stream snapshot is deferred, see
"Deferred follow-up" below. Record this in T02's handoff.

## Deferred follow-up (after the 1.1 protocol work is complete)

Not part of Phase 4. Revisit only if it proves a real problem, and handle these
together:

- Mid-stream replacement snapshot on an active stream (D1), once the G3 legality
  question is settled per binding.
- Durable replay log / outbox across restart (the default is node-local, bounded,
  snapshot on restart).
- Any `TaskStore` waiter/notification SPI, if the recheck-based cross-node wakeup
  proves too slow in practice.
- An optional combined later review of the T01–T03 diff.
- N9 (client input message role validation), already deferred by the developer.

## Sub-tasks

### P4-T01 — Committed-event tap, replay log and cursor attach (server-common)  *(concurrency-heavy)*

- **Intent:** Own the single committed-event tap; use it to feed a bounded replay log;
  make `onObserveTask` with a cursor replay strictly later events atomically with live
  handover, else snapshot.
- **Expected outcomes:** tap covers local and replicated commits; bounded per-node log,
  deterministic eviction; atomic cursor attach vs commits/eviction; terminal rejection
  unchanged; no-cursor behaviour identical; **the cursor works through the
  OpenTelemetry server decorator** (override `onObserveTask` in `DefaultRequestHandler`
  and in `OpenTelemetryRequestHandlerDecorator`, with one decorator-level test early).
  Traces R1–R6, R8.
- **Todo:**
  1. Land the tap first as a small, separately testable change (so T03 can start).
  2. Failing tests R1–R6/R8 using the `PublicationGapRecoveryTest` fixture pattern
     (extend or add a sibling fixture; do not fork).
  3. Replay log + cursor attach reusing the T14 attach/discard-covered gate; project
     replay per subscriber version; filtered generations still advance accounting.
  4. Remove the `RequestHandler` default cursor rejection path for the real handler;
     add the decorator override and test.
  5. Record finite defaults and the "node-local, restart ⇒ snapshot" limit.
- **Load:** architecture L942–1040; `selected-policies.md` G3 section; `events/EventQueue`
  (`ChildQueue` gate), `MainEventBusProcessor`, `PublicationReconciler`;
  `RequestHandler:77`, `OpenTelemetryRequestHandlerDecorator`; handoff `phase-3/handoffs/P3-T14.md`.
- **Selector:** `mvn -pl server-common,extras/opentelemetry/server -am test -Dtest='PublicationGapRecoveryTest,<new tap/replay tests>,OpenTelemetryRequestHandlerDecoratorTest' -Dsurefire.failIfNoSpecifiedTests=false` (confirm resolution; list extra named classes if the tap touches more).
- **Status:** `[ ] pending`

### P4-T02 — Gap recovery upgrade (server-common)  *(concurrency-heavy; reviewed with T01)*

- **Intent:** On a detected gap or lost terminal publication, replay the retained range;
  otherwise apply D1 (default: bounded close).
- **Expected outcomes:** R7 plus R3/R6 during an active stream; recovery creates no
  mutation/webhook/replication; overflow/unavailable authority/slow consumer still end
  only that observation; terminal state reaches the client or `GetTask` path within the
  documented bound; existing 28 `PublicationGapRecoveryTest` tests stay green.
- **Todo:** failing R7 tests; integrate with T01's log; update the documented bound.
- **Load:** architecture L942–975; `P3-T14` handoff "The bound" section;
  `PublicationReconciler`, `EventQueue.ChildQueue`.
- **Selector:** same as T01 (`PublicationGapRecoveryTest` + new tests).
- **Review:** one frozen candidate covering T01+T02. **Depends on:** T01. **Status:** `[ ] pending`

### P4-T03 — Long-poll core (server-common)  *(concurrency-heavy)*

- **Intent:** `onGetTask` with `currentGeneration` waits for a newer generation with no
  lost wakeups and finite cleaned-up resources.
- **Expected outcomes:** immediate return when unset or task is newer; otherwise
  register → recheck → wait until newer generation, deadline, cancel, disconnect or
  terminal; bounded waiter count; authorization on register and wake; cluster bound via
  periodic authority recheck (reuse reconciler read coalescing). No `TaskStore` SPI
  change; if truly unavoidable, an additive default method plus a migration example
  and a developer decision. Traces L1–L6.
- **Todo:** failing L1–L5 with injected clock and a barrier between check and
  registration (L2); waiter registry notified by T01's tap and by the periodic recheck;
  wire `DefaultRequestHandler.onGetTask` (add the decorator override if missing, with a
  test); keep 0.3/1.0 behaviour untouched; L6 against in-memory and JPA stores (real
  multi-node run is T07).
- **Load:** architecture L1035–1039 and L942–975; `DefaultRequestHandler.onGetTask`
  (~`:721`); `TaskStore`/`InMemoryTaskStore`/`JpaDatabaseTaskStore`; T01 handoff.
- **Selector:** `mvn -pl server-common,extras/task-store-database-jpa,extras/opentelemetry/server -am test -Dtest='<long-poll tests>,OpenTelemetryRequestHandlerDecoratorTest' -Dsurefire.failIfNoSpecifiedTests=false`.
- **Depends on:** T01 tap landed. **Status:** `[ ] pending`

### P4-T04 — Webhook delivery version: server and stores

- **Intent:** One canonical, stable delivery version per config below the bindings.
- **Expected outcomes:** W1–W5 for in-memory and JPA stores. Fix: honour an explicit
  `config.protocolVersion()` instead of always passing the request version to `setInfo`
  (call sites `:1094, :1317, :1545, :2070`); reject invalid/unsupported and conflicting
  explicit-vs-stored versions; use a literal `1.0` fallback rather than the legacy
  constant; round-trip in returned DTOs; suppress unsupported events before formatter
  invocation; JPA restart persistence.
- **Todo:** failing W1–W3 first; fix resolution at the handler and store; run the
  mixed-version sender test (W4) and W5 regression selectors; JPA push-config module.
- **Does not touch:** the transport handlers' `rejectDeliveryVersion` guards (T06/T08).
- **Load:** architecture L221–285 (webhooks/enrollment); `DefaultRequestHandler` call
  sites above; `PushNotificationConfigStore`, in-memory and JPA stores,
  `BasePushNotificationSender`, `TaskPushNotificationConfig`.
- **Selector:** `mvn -pl server-common,extras/push-notification-config-store-database-jpa -am test -Dtest='<config/store/sender tests>,<T11 dispatch regression named in P3-T11 handoff>' -Dsurefire.failIfNoSpecifiedTests=false`.
- **Status:** `[ ] pending`

### P4-T05 — Client observation core and long-poll entry point

- **Intent:** Client side of cursor observation and long-poll, tested against fake
  transports independent of the server.
- **Expected outcomes:** public cursor observation entry point returning a cancellable
  handle; **a public long-poll entry point (`currentGeneration`) with cancellation**;
  `ClientInputPolicy` stops rejecting cursor/`currentGeneration`/delivery version for
  selected 1.1 (1.0 still rejects locally); reducer handles no-baseline replay,
  replacement snapshots, unknown entries vs frames, reliability taint; both
  OpenTelemetry wrapper families pass the **new parameters** (existing
  `observe`/`getTaskAsync` pass-through already present). Traces C1–C6; old callbacks
  stay callable.
- **Todo:** failing C1–C5 in `client/base` with a fake `VersionedClientTransport`
  (extend `OrdinaryInputObservation`/`ClientTaskReducer` tests); public overloads
  routed through `TaskObservation`/wrappers; C6 parameter pass-through tests in both
  wrapper modules; migration example for custom transports/wrappers.
- **Load:** architecture L499–650; `client/base` `TaskObservation`,
  `OrdinaryInputObservation`, `ClientTaskReducer`, `TaskView`, `GenerationReliability`,
  `ClientInputPolicy`; `extras/opentelemetry/client` and `client-propagation`;
  `P3-T15`/`P3-T16` handoffs.
- **Selector:** `mvn -pl client/base,extras/opentelemetry/client,extras/opentelemetry/client-propagation -am test`.
- **Status:** `[ ] pending`

### P4-T06 — JSON-RPC unary slice: long-poll + config version (first end-to-end)

- **Intent:** Prove the production path once, through the Quarkus reference app, and
  establish the fixture the mirror copies.
- **Expected outcomes:** JSON-RPC handler stops rejecting `currentGeneration` and
  delivery version for selected 1.1; explicit-1.1 public client long-polls and
  round-trips a config version; explicit 1.0 unchanged; raw malformed cases and frozen
  peers unchanged; reference-app run includes the decorator. Traces L1–L4, W1–W3 public.
- **Todo:** extend the T17 shared fixture (no parallel fixture); handler +
  `JSONRPCTransport` changes; reference-module test; frozen-fixture comparison for 1.0/0.3.
- **Load:** the T17 handoff (`phase-3/handoffs/P3-T17.md`) for fixture hooks;
  `JSONRPCHandler:945–987`; `JSONRPCTransport`; `reference/jsonrpc`.
- **Selector:** JSON-RPC client transport + `transport/jsonrpc` + `reference/jsonrpc` + the
  public-client fixture class(es) (named in the card when T06 starts).
- **Depends on:** T03, T04, T05. **Status:** `[ ] pending`

### P4-T07 — JSON-RPC cursor-subscribe slice and one real cross-node check

- **Intent:** Cursor observation through the production JSON-RPC path with mixed versions
  on one task, plus the one focused real-infrastructure check.
- **Expected outcomes:** handler accepts the cursor; public 1.1 client replays/falls
  back; 1.0 and 0.3 clients observe the same task reduced. Public-level traces **only**:
  R2, R3, R5, R7, R8 (plus L1 re-use from T06). R1/R4/R6/R9 and C1–C4 stay at their
  lower layers. **Runs one focused T13 multi-instance class once** covering R9 and L6
  (executed, not skipped); a failure here is fixed before T08.
- **Todo:** extend the fixture; handler/transport changes; reference-app run; frozen
  peers unchanged; record executed/skipped counts for the multi-instance class.
- **Load:** T06 handoff; architecture L1022–1033; `phase-3/handoffs/P3-T13.md` (how to run);
  `extras/queue-manager-replicated/tests-multi-instance`.
- **Depends on:** T02, T05, T06. **Status:** `[x] done` (commit `e158c6298`; three independent reviews, last APPROVE; [handoff](handoffs/P4-T07.md))

### P4-T08 — REST and gRPC mirror (unary + cursor)

- **Intent:** The same behaviour on REST (query parameters/SSE) and gRPC (proto/stream),
  as a single task with one review. The accepted JSON-RPC slices are the template; the
  T17 fixture hooks are JSON-RPC-specific, so budget the fixture-hook work here
  explicitly.
- **Expected outcomes:** per binding: long-poll, config version (`protocol_version = 7`
  mapping verified), cursor observation, mixed-version observers, wrappers intact,
  frozen peers unchanged, no leaked handles/channels. Public traces as in T06/T07.
- **Todo:** REST then gRPC, each copying the slice shape; add affected HTTP/gRPC
  regression classes by name if shared code changes (named in the card at start).
- **Load:** T06/T07 handoffs; `RestHandler`/`GrpcHandler` ranges cited above;
  `RestTransport`/`GrpcTransport`; `P3-T18`/`P3-T19` handoffs.
- **Depends on:** T07. **Status:** `[ ] pending`

### P4-T09 — Phase gate

- **Intent:** Required broad and real-infrastructure evidence once.
- **Expected outcomes:** (a) T13 real multi-instance suite re-run unchanged on final
  sources plus the R9/L6 cases (executed, not skipped); (b) full Java 17
  `mvn clean install`, executed/skipped counts recorded, Docker-dependent JPA and
  multi-instance tests actually run; (c) frozen-peer/migration checks and API/SPI
  migration notes updated; (d) acceptance mapping for A06/A09/A12; (e) docs under
  `docs/content/dev/` and `docs/data/versions/dev.yml` if pages change; (f) independent
  phase review by a fresh-context Bob session or subagent of the actual diff and evidence.
- **Todo:** evidence under `phase-4/` (verification, handoff, checkpoint); never
  overwrite root `test.log`.
- **Depends on:** T08. **Status:** `[ ] pending`

## Shared-file and invariant map

| Area | Primary owner | Also touched by |
| --- | --- | --- |
| Committed-event tap, `EventQueue`, `MainEventBusProcessor`, `PublicationReconciler` | T01 | T02, T03 (consume) |
| `DefaultRequestHandler` (`onSubscribeToTask`/`onObserveTask`, `onGetTask`, push-config `setInfo` sites) | T01 / T03 / T04 (different methods) | — |
| `OpenTelemetryRequestHandlerDecorator` | T01 | T03 |
| Push-config stores + sender | T04 | — |
| `client/base` observation + policy, wrapper parameter tests | T05 | T06–T08 (call sites) |
| Transport handlers and client transports | T06 JSON-RPC, T07 JSON-RPC cursor, T08 REST/gRPC | — |
| Shared public-client fixture (T17) | T06 | T07, T08 extend |

Invariants for every task: replay, long-poll and recovery never create a mutation,
webhook or replication; explicit 1.0/0.3 behaviour unchanged; authorization on every
leg; all resources finite and cleaned up on cancel/disconnect/terminal; no new
production module; no unavoidable common-API/SPI break without a developer decision.

## Open items (do not block start)

- G3 cursor/ordinary conflict stays an experimental interpretation per
  `selected-policies.md`; the implementor of T01 records any newly found evidence in the
  handoff rather than running a separate re-read session.
- D1 is decided (cheaper option); deferred items are listed under "Deferred follow-up".
- Phase 5 live input and G5 outcomes are out of scope.

## Review-finding disposition

All of F1–F14 in [plan-review.md](plan-review.md) are applied: T00 removed and its
content folded into cards (F1, F2); tap ownership moved to T01 and T03 sequenced after
it (F3); decorator override added (F4); T02 reviewed with T01 (F6); real cross-node check
moved to T07 (F5); public traces trimmed (F7); REST/gRPC merged into T08 (F8); long-poll
entry point added and C6 shrunk (F9); escape clause replaced by named classes (F10); T04
reworded and constant dropped (F11); references corrected (F12); optional combined later
review of T01–T03 (F13); D1 decided as the cheaper bounded close (F14).
