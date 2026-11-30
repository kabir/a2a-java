# Phase 3 common API migration inventory (P3-T20 draft)

Status: **inventory only, not an approval.** It records the public and SPI surface changes made
between the Phase 2 close-out (`b99a291524db1b60ab0c8c7dc74dd8497722b496`) and HEAD `22226270a`.
Phase 2's approved record and probe changes are in [phase-2/api-migration.md](../phase-2/api-migration.md).
The three breaks listed below were approved by the developer on 2026-11-30 (see "Breaks and developer decisions"). Phase 3 does not authorize any further API or SPI break.

Method: `git diff -U0 b99a291524db..HEAD -- '*src/main/java/*'` filtered to removed lines containing
`public` or `protected` (17 lines), then reading each changed signature in context. Additions were
inventoried from the T01–T19 handoffs and the changed `src/main` files.

## Removed or changed public declarations

| Type | Change | Source/binary effect | Status |
| --- | --- | --- | --- |
| `InMemoryTaskStore` | Public `@Inject` constructor `(Instance<TaskAuthorizationProvider>)` replaced by `(Instance<TaskAuthorizationProvider>, InMemoryWebhookDispatchGate)`. | Source and binary break for direct callers of the old constructor. CDI injection is unaffected. | **Approved 2026-11-30.** The T01 contract had said the existing constructors stay unchanged. See "Breaks and developer decisions". |
| `ClientCallInterceptor.intercept` | Parameter `payload` changes from `@Nullable Object` to `Object`. | Source and binary compatible. Subclasses that keep `@Nullable` still compile. Callers that pass null are now outside the contract. | Behaviour change, documented in Javadoc. Not separately approved. |
| `PayloadAndHeaders` | Constructor and `getPayload()` become non-null. The constructor now throws `IllegalArgumentException` for a null payload. | Source and binary compatible. A custom interceptor that passed null now fails at runtime. | **Approved 2026-11-30.** See "Breaks and developer decisions". |
| `JSONRPCUtils.parseError` | Parameter `id` becomes `@Nullable`. | Widening. Source and binary compatible. | Compatible. |
| `ResultAggregator.EventTypeAndInterrupt` (public record) | Adds component `@Nullable TaskSnapshot committedSnapshot`. The original three-argument constructor is kept and delegates with `null`. | Accessors are unchanged. The canonical constructor descriptor and component count change, which is the record-shape effect Phase 2 D1 described. Old constructor and accessor descriptors still link. | Record-shape change not in the Phase 2 approved list. **Approved 2026-11-30.** |

No other removed `public` or `protected` declaration was found in `src/main`. The `TaskStore`
interface, `TaskStateProvider`, `Client` base signatures and the existing `AbstractClient` descriptors
are unchanged in the removed-line check.

## Additive public and SPI surface (Phase 3)

| Area | Addition | Task | Compatibility |
| --- | --- | --- | --- |
| Storage SPI | `AtomicTaskStore` (new interface), `TaskAuthorityCapabilities`, `TaskAuthorityConfiguration`, `TaskMutation`, `TaskMutationAuthority`, `TaskMutationPlanner`, `TaskMutationNotCommittedException`, `TaskMutationOutcomeUnknownException`, `TaskSnapshot`, `TaskRevision`, `CommittedMutation`, `MutationOrigin`, `MutationPlan`, `ProposalResult`, `TaskProposal`, `TaskReadProjection`, `OpeningTaskInput`, `PendingTaskInput` | Phase 3 storage and mutation slices (T01–T05 per handoffs) | Additive. A legacy-only `TaskStore` remains valid. A store without an `AtomicTaskStore` companion is rejected for 1.1 only. |
| Commit slots | `TaskCommitSlot`, `TaskCommitSlotCallback` | T01 | Additive. Token lifecycle is public for external stores (T01 review P1 fixed). |
| Events | `EventEnqueueHook.onCommittedBatchPublished(CommittedTaskBatch)` default no-op; `CommittedTaskBatch`; `OrderedTaskPublisher`; `PublicationReconciler` | T13 (hook, per its handoff), reconciler per T14 handoff | Default method, source and binary compatible for existing implementations. |
| Webhooks | `WebhookDispatchGate`, `WebhookDispatchLaneStore`, `WebhookDispatchClaim`, `WebhookDispatchLoss`, `OrderedWebhookDispatcher`, `OrderedWebhookSender`, `InMemoryWebhookDispatchGate` | Phase 3 webhook slices (see handoffs) | Additive. Missing webhook version uses the fixed 1.0 fallback (A08 requirement). |
| Server wiring | `DefaultRequestHandler` builder: `PublicationReconciler` created for an `AtomicTaskStore` from `a2a.publication-recovery.*` keys; `authorizationRequired` default remains `true` (already in the Phase 2 baseline) | T17 | Additive configuration. |
| Client public API | `Client.observe`-style observation: `TaskObservation`, `ObservationUpdate`, `ObservationEnd`, `TaskView`, `ClientTaskReducer`, `HistoryCoverage`, `GenerationReliability`, `ViewSync`, `OrdinaryInputObservation`, `ClientInputPolicy` | T15–T19 | Additive. Explicit 1.0 clients keep the Phase 2 legacy read methods. |
| Transports | `observe` on JSON-RPC, REST and gRPC transports; `JsonRpcCorrelation`; `InterceptorPayloads` (common util) | T15, T17–T19 | Additive. |
| Server-side guards | Artifact-input, `ifGenerationMatch` and `timelineLength` guards removed for selected 1.1 on REST (T18), gRPC (T19) and JSON-RPC (T17). Selected 1.0 keeps its rejections. | T17–T19 | Behaviour change for selected 1.1 only. Not an API signature change. |
| Multi-instance and storage | `TaskAuthorityConfiguration`, `WriterEpochProperty` (`extras/common`), `JpaWriterEpoch`, `JpaTaskRevisionCounter`, `JpaWebhookDispatchLane` and related JPA entities, `JpaTaskMigration` | Phase 3 storage and cluster slices (see handoffs) | Additive. Requires new tables and a migration; see [storage docs](../../../../docs/content/dev/extra/storage.md). |

## Migration examples and probe mapping

| Requirement | Evidence |
| --- | --- |
| Legacy-only custom `TaskStore` (no `AtomicTaskStore`) | P4 in [p4-p7-results.md](api-probes/p4-p7-results.md): PASS, `atomic=false` |
| `AtomicTaskStore` opt-in via shipped `InMemoryTaskStore` | P5: PASS, scope `PROCESS_LOCAL` |
| Emitter status sink, delta and complete | P6: PASS |
| Raw-queue migration example | PASS (P6, [p4-p7-results.md](api-probes/p4-p7-results.md)): `new AgentEmitter(context, queue)` over a public `InMemoryQueueManager` queue emits status, artifact and completion. Full-Task `addTask` is a documented boundary that needs the three-argument constructor. |
| Refresh example as a separate case | PASS (P6, [p4-p7-results.md](api-probes/p4-p7-results.md)): base-less Task, `refreshTask()`, committed proposal, stale `Rejected`, final `TASK_STATE_COMPLETED`. |
| Custom external-package `AtomicTaskStore` reserve/commit/cancel | Not re-probed in T20. The T01 review (P1) found that `TaskCommitSlot` lifecycle was package-private; whether the later correction closed that is not re-verified here. The JPA store in `extras/task-store-database-jpa` is the shipped external-package implementation, covered by the full build. |

## Breaks and developer decisions

1. **APPROVED by the developer (2026-11-30): `InMemoryTaskStore` constructor.** The public
   `InMemoryTaskStore(Instance<TaskAuthorizationProvider>)` was replaced by
   `InMemoryTaskStore(Instance<TaskAuthorizationProvider>, InMemoryWebhookDispatchGate)`. Direct callers of the
   removed constructor must pass a gate, or use CDI injection or the no-arg/`TaskAuthorizationProvider`
   constructors. The no-arg and `TaskAuthorizationProvider` constructors are unchanged.
2. **APPROVED by the developer (2026-11-30): `PayloadAndHeaders` non-null contract.** `PayloadAndHeaders`
   and `ClientCallInterceptor.intercept` treat the payload as non-null. The constructor throws
   `IllegalArgumentException` for a null payload. A custom interceptor that passed null must supply a payload.
3. **APPROVED by the developer (2026-11-30): `EventTypeAndInterrupt` record shape.** The public record
   `ResultAggregator.EventTypeAndInterrupt` gains a nullable `committedSnapshot` component. The three-argument
   constructor and the existing accessors are kept. This change is not in the Phase 2 approved list.

Items 1–3 are approved, so the A04 decisions for these breaks are recorded. A04 for Phase 3 still
depends on the remaining gate items in [verification.md](verification.md).

## Open normative question carried into this inventory

N9 (an input message's role is not validated) is still open. See
[P3-T17 final2 review, L-6b](reviews/P3-T17-final2-review.md). The developer deferred it to the end of
the whole A2A 1.1 work, not only Phase 3. It is not decided here.
