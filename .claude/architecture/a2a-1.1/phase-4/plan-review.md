# Phase 4 plan review

Reviewer: fresh-context Bob session (read-only), not Sol; model identity unverified. Astra not used.
Reviewed: `phase-4/implementation-plan.md` against `discovery.md` (cost lessons), `implementation-tasks.md` Phase 4,
`acceptance.md` A06/A09/A12, `phase-0/selected-policies.md` G3, `architecture.md` L221–232 and L942–1040, and the code.

## Verdict: Accept with changes

The plan follows the architecture and the Phase 4 brief, and no task depends on Sol. The main cost risks are an
avoidable T00 session, task cards that are not yet self-contained, a hidden shared seam between T01 and T02, and real
cross-node evidence that first appears at T10.

## Findings

| ID | Sev | Task | Issue | Suggested edit |
|---|---|---|---|---|
| F1 | High | T00 | T00 mostly restates architecture L942–1040 and L221–232 and `selected-policies.md` G3. The five "decisions" are already there. The new content is only the ownership map, selectors and a G3 recheck. The plan's own shared-file table covers the ownership map. | Delete T00 as a session. Move the selectors and the G3 sentence into the cards and keep the trace catalog in this plan. If a short brief is still wanted, make it a ≤1-page appendix written by T01's implementor. |
| F2 | High | All | Cost control #3 refers to "the card's selector", but no card has one. Cards cite sections only through T00, and only T00 lists architecture lines. T03, T05–T09 cite none. An implementor would have to load `contracts.md` and probably architecture.md. | Give each card a `Selector:` line, the exact architecture line ranges, and the 2–3 files to open. Drop `contracts.md` from the load list. |
| F3 | High | T01/T02/T04 | The lanes are not independent. Both T01 and T02 need a committed-event tap (waiter notify for T01, replay-log feed for T02) in `MainEventBusProcessor` and `PublicationReconciler`. Decision 1 requires the tap to cover replicated events too. Two designs for one seam would cause conflicts and rework. T04 also edits `DefaultRequestHandler` (`setInfo` call sites at about :1094, :1317, :1545, :2070) alongside T01's `onGetTask` (:721) and T02's new override. | Have T02 own the tap, and have T01 consume it. Drop T01 from the "parallel" claim, or make the tap a first small commit. T04 and T05 are genuinely independent. |
| F4 | High | T02/T08 | `RequestHandler.onObserveTask` is a default method. `DefaultRequestHandler` has no override, and `OpenTelemetryRequestHandlerDecorator` overrides `onSubscribeToTask` and `onGetTask` but not `onObserveTask`. Overriding in `DefaultRequestHandler` alone may leave the Quarkus decorator path rejecting the cursor. Phase 3 hit a similar decorator issue. | Add this to the T02 card: override in `DefaultRequestHandler`, add the decorator method, and run one decorator-level test early. T08's reference-app run then checks it again. |
| F5 | Med | T10 | R9 and L6 real cross-node and Kafka/Postgres behaviour first run at T10. A failure there means rework plus a broad rerun, which is the Phase 3 T13 pattern. | Run one focused T13 multi-instance class once, on T03's frozen candidate or in T08. Keep the full reactor run at T10. |
| F6 | Med | T02/T03 | T03 is a thin extension of T02's files and fixture (`PublicationGapRecoveryTest`). Reviewing T02 alone and then T03 adds a seam. | Implement both in sequence but freeze and review once as "T02+T03". |
| F7 | Med | T08 | "R1–R9, C1–C5 at public level" duplicates the unit and fake-transport coverage in T02, T03 and T05. | Run only R2, R3, R5, R7 and R8 at public level. Keep R1, R4, R6, R9 and C1–C4 at their lower layers. |
| F8 | Med | T07/T09 | Mirror review sharing is optimistic. The unary and cursor mirrors are split in time, so there are two mirror reviews. REST (SSE and query parameters) and gRPC (stream and proto) are not a straight copy. The Phase 3 T17 handoff also says the fixture hooks are JSON-RPC-specific. | Merge T07 and T09 into one "REST+gRPC mirror" task after T08, with one review. Budget the fixture-hook work explicitly. |
| F9 | Med | T05 | The brief requires long-poll parameters and cancellation in the public client. T05 lists a cursor handle and `getTaskAsync` propagation but no long-poll entry point or cancellation. Both OpenTelemetry client wrappers already pass `observe` and `getTaskAsync` through (`OpenTelemetryClientTransport` :545–556, propagator :111–119). C6 may largely exist already. | Add a long-poll public entry point plus a cancel test. Shrink C6 to the new parameters only. |
| F10 | Med | Controls | The "shared code the selector does not cover" escape clause in cost control #3 invites repeated broad runs, since T01–T03 touch core event code. | Replace it with a named list of extra test classes. Allow no reactor run before T10 without developer approval. |
| F11 | Low | T04 | The "known mismatch" is only partly real. `AgentInterface.CURRENT_PROTOCOL_VERSION` is `"1.0"` today, so `resolveProtocolVersion(null)` already returns 1.0, and the sender defaults to the literal `"1.0"`. The real gap is that `DefaultRequestHandler` passes `getRequestedProtocolVersion()` to `setInfo` and does not use an explicit `config.protocolVersion()`. | Reword T04 around "explicit version ignored; conflict check missing" and replace the constant with a literal. |
| F12 | Low | Grounding | The plan says only `RestTransport` and `GrpcTransport` reject `lastSeenGeneration`. `JSONRPCTransport:351` does too. `RequestHandler` rejects at :80, not :78. | Fix both references. |
| F13 | Low | Sol | Re-reviewing T01–T03 later with Sol means three separate reviews. | Plan one combined Sol review of the T01–T03 final diff, optional, at or after T10. |
| F14 | Low | T03 | Decision 3 (mid-stream replacement snapshot) forces per-binding legality research. | Option for the developer: on an unavailable range, keep the existing bounded close, and use snapshot only at attach (R3). That saves T03 effort. |

## Checks that held

- The `JSONRPCHandler` claims hold: `onObserveTask` rejects the cursor (:504–505) and `rejectUnsupportedQuery` rejects `currentGeneration` (:973–980).
- The REST and gRPC parsing lines hold: `RestHandler` 499/557 and `GrpcHandler` 509/807.
- The `ClientInputPolicy` claims hold (:30, :56, :71).
- The push-config claims hold: the `setInfo(config, version)` companion, per-config versions in the in-memory and JPA stores, and the `BasePushNotificationSender` default of `"1.0"`.
- Proto `protocol_version = 7` is present.
- The brief, A06, A09 and A12 are covered. No invented requirements except the optional T00 G3 re-read; the G3 policy in `selected-policies.md` is already adopted.
- Sol fallback: no task needs Sol, and the fallback roles are workable.

## Re-check

Sub-agent re-check (read-only) and developer-side verification, after F1–F14 were applied:

- **F1–F14:** all applied. The sub-agent's claims that F3 and F8 were not applied were
  wrong: it read the review's old numbering against the renumbered plan. F3 (the tap)
  is owned by the replay-log task, now T01, with T03 consuming it. F8 is applied: REST
  and gRPC are the single T08 task.
- **Stale references:** none after the renumbering (T01–T09 consistent).
- **Load and Selector lines:** present on T01–T08; the gate (T09) omits Selector. Some
  selectors carry placeholders for test classes created by the task, or for fixture
  classes named at task start. These are intended.
- **Sandbox assumption (valid):** the plan assumed a shared tree ("merge in order and
  re-run both selectors"). Fixed: added a "Sandbox and branch workflow" section
  (per-task base branches, no shared status-file edits, unique handoff paths,
  developer-run integration, Docker availability, sequential fixture tasks).

## Cost-saving changes, by expected impact

1. Delete T00 and put selectors, line ranges and traces into the cards (F1, F2).
2. Review T02 and T03 as one frozen candidate, and merge T07 and T09 into one mirror review (F6, F8).
3. Have T02 own the committed-event tap and sequence T01 after it (F3).
4. Run one focused real-infrastructure cross-node check before T10, so the gate does not discover rework (F5).
5. Cut duplicate public-level traces and shrink the C6 wrappers work (F7, F9).
6. Replace the open-ended "selector doesn't cover it" clause with a named list (F10).
7. Defer Sol's re-review to a single optional combined review (F13).
