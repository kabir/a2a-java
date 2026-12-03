# Phase 4: deferred items and known limits (P4-T09)

Status: **collected list, proposed dispositions.** The developer decides. Sources: the "Deferred follow-up" list in
[implementation-plan.md](../implementation-plan.md), the independent reviews in [reviews/](../reviews/), and the
handoffs [P4-T01..T08](../handoffs/). "Blocks Phase 5?" is my reading of the Phase 4 plan, which says Phase 5 live input
and the G5 outcomes are out of scope for Phase 4. **I did not read a Phase 5 plan**, so a "No" means "no Phase 4
obligation is left open by this item", not a guarantee about Phase 5 design.

**ID note.** The entries A1 to A5, B1 to B4, C1 to C3 and K1 to K17 (section D) are this file's own IDs. They are not the IDs used inside the review files: `U1`, `U2`, `U3`, `U4`, `U6`, `U8`, `U9` come from the T01+T02 and T03 reviews (the T03 review's `U8` is the per-task waiter cap, entry C2; the T01+T02 review's `U8` is an unrelated review-file note), `F1` to `F19` come from [P4-T09-review.md](../reviews/P4-T09-review.md), and the reviews also have their own `D1`, `D2`, `D3` (unrelated to K1 to K17). The plan's `D1` is the mid-stream snapshot decision (entry A1). Sections were renamed from "D1 to D17" to "K1 to K17" on 2026-12-03 to avoid that collision.

## A. Plan's deferred list (after the 1.1 protocol work is complete)

| # | Item | What is missing | Blocks Phase 5? |
| --- | --- | --- | --- |
| A1 | Mid-stream replacement snapshot on an active stream (D1) | A live stream whose gap cannot be replayed is closed with `InternalError` at about 30 s instead of receiving a replacement snapshot. Decided as the cheaper bounded close (plan F14). Needs the G3 legality question per binding. | No for Phase 4. **Re-check at Phase 5 planning**: if live input needs to push a snapshot to an open stream, this becomes a dependency. |
| A2 | Durable replay log or outbox across restart | The log is node-local, in memory and bounded; it is empty after a restart and not shared across nodes, so a cursor on another node or after a restart gets a snapshot. | No. The fallback (snapshot) is correct, only less efficient. |
| A3 | A `TaskStore` waiter or notification SPI | A cross-node commit is found by the periodic authority read (about 10 s with the defaults), not by a push. | No, unless measurements show the latency is a problem. |
| A4 | Optional combined later review of the T01-T03 diff | T01+T02 and T03 were reviewed separately. | No. Optional. |
| A5 | N9: client input message role validation | Open normative question, deferred by the developer to the end of the whole 1.1 work. | No (developer decision). |

## B. T01 + T02 review items left open ([P4-T01-T02-review.md](../reviews/P4-T01-T02-review.md))

| # | Item | Detail | Blocks Phase 5? |
| --- | --- | --- | --- |
| B1 | **U1** replay events are canonical, not legacy-shaped | Gap replay on plain `onSubscribeToTask` and `observeSendStream` serves 0.3 and 1.0 observers too. The replayed events carry no `legacyTaskSummary`, `proposalBatchEventIndex` or committed snapshot, so a 0.3/1.0 observer sees raw canonical events in a different shape from the live items around them. Documented in `docs/content/dev/configuration.md`. No test covers a legacy observer with a gap replay on the wire. | No. Accepted limitation, documented. |
| B2 | **U2** the replay sizer runs under `Observation.lock` | `PublicationReconciler.holdReplayLocked` JSON-encodes up to 128 events (2 MiB) while holding the lock the event-bus thread's `admit` also takes. Bounded, no deadlock, latency only. Cheap fix noted in the review: reuse the log's tap-time `Entry.bytes`, or size before the lock. | No. Performance only. |
| B3 | **U3** the replay log is on by default | Every committed batch is JSON-encoded on the event-bus thread and up to 64 MiB of encoded size is retained, for every `DefaultRequestHandler`, even where nobody sends a cursor. The review suggested shipping it default-off until a transport used it. All three transports now do, and the default stayed on. Switch off with `a2a.committed-event-log.enabled=false`. No measurement of the cost was made in Phase 4. | No, but the **default-on decision stands on the developer's ruling** and should be re-confirmed at Phase 4 acceptance. |
| B4 | **U6** retention and ordering assumptions in the log | `trim` stops at the first unexpired entry, so an out-of-order tap can keep older entries past retention. A non-terminal batch tapped after the task's terminal batch recreates a log for a finished task until retention or LRU. Both bounded by the event, byte and task limits. | No. |

Fixed in T02 and not open: U4 (a caller-supplied reconciler log is kept), U5, U7, U8.

## C. T03 review items left open ([P4-T03-independent-review.md](../reviews/P4-T03-independent-review.md))

| # | Item | Detail | Blocks Phase 5? |
| --- | --- | --- | --- |
| C1 | **U4** a caller ahead of the head is not woken by a cross-node terminal commit | A waiter whose `currentGeneration` is at or above the head, on a task that goes terminal on **another** node, waits until `max-wait` (the node-local terminal wake does not fire). The caller is abnormal (ahead of the server). A fix changes `AuthorityHead`. | No. |
| C2 | **U8** no per-caller or per-task waiter cap | Only the node-wide `max-waiters` (1024) exists. One authorized caller can fill it for one task and make every other poll fail with `InternalError`. The capacity path itself is now proven on the wire for REST and gRPC (`Phase4*LongPollCapacityTest`), but the per-task cap is not implemented. | No, but it is a **fairness and abuse limit** that a deployment should know. |
| C3 | **U9** `LongPollWaiters.StoreAuthorityHead` duplicates the reader pool of the private class in `PublicationReconciler` | Deliberate in T03 because `PublicationReconciler` was out of scope. Two small bounded reader pools (max 4 threads each, queue 1024). | No. A tidy-up. |

## D. Decisions and limits recorded in the handoffs and reviews (IDs K1 to K17)

| # | Item | Detail | Blocks Phase 5? |
| --- | --- | --- | --- |
| K1 | Capacity error code | A long-poll over the cap fails with the transport's own `InternalError` (JSON-RPC `-32603`, HTTP 500 `INTERNAL`, gRPC `INTERNAL`), by decision (option b in T03). A client cannot tell it from another internal fault except by its message ("Too many concurrent long-poll requests"). Wire-verified for REST and gRPC in T09. It is **not driven over the JSON-RPC wire**; `-32603` is the generic `InternalError` mapping, and the registry-level cap is in `LongPollWaitersTest`. | No. A dedicated code would be an API decision. |
| K2 | Positive replicated-log cursor case | "Replay strictly after a retained cursor, across nodes" is **untested on every binding**. T07 proved the above-head cursor on a second node (R3 public level) and the cross-node long-poll. | No for Phase 4's stated cases. **Open as an evidence gap.** |
| K3 | gRPC long-poll threading and `max-waiters` sizing | The poll runs on the Quarkus default worker pool (`Infrastructure.getDefaultWorkerPool()`) with a propagated `ThreadContext`, and holds one worker thread for up to `max-wait` (30 s by default). Only **registered** waiters count against `a2a.long-poll.max-waiters` (default 1024); reads that are queued in the executor and not yet registered are not counted, so they are unbounded. The repo sets no thread-pool property and the default worker-pool size was not verified. If the pool is smaller than `max-waiters`, authorised callers can occupy every worker thread that the REST, JSON-RPC and gRPC `@Blocking` handlers share (starvation). Review T09 F4. A follow-up could count queued reads or give the gRPC long-poll its own executor. | No, but it is a **production sizing risk**: keep `max-waiters` well below the worker-pool size (documented in `configuration.md`). |
| K4 | Disconnect before the waiter registers | A client that disconnects before the wait registers is not seen; that wait ends at its own `max-wait` (documented). | No. |
| K5 | `getTaskDecoded` (the blocking read) has no local deadline on REST and gRPC | `Client.getTask(...currentGeneration...)` can last as long as the server holds it. `pollTask` is bounded at 90 s. Documented in `client.md` and `configuration.md`. | No. |
| K6 | Client 90 s deadline versus server `max-wait` above about 85 s | A server configured above that ends the client's poll with a deadline failure. Documented. | No. |
| K7 | L4 authorization on wake | Proven at `server-common` level only (`LongPollGetTaskTest`, `LongPollWaitersTest`). The wire suites assert the owner check on the initial read and, for gRPC, that the request context and identity survive a real wait. A revocation during a wait is not exercised on a wire. | No. |
| K8 | Selected-1.0 negative REST cursor changed from HTTP 422 to 400 | Deliberate (T08 review N2), documented. | No. |
| K9 | `RequestHandler.onObserveTask` default and decorators | A wrapper that does not forward `onObserveTask`, `onSendInput` or `onSendInputStream` loses the new behaviour. Fixed for the OpenTelemetry decorator in T01/T06. | No. |
| K10 | OpenTelemetry in `reference/rest` and `reference/grpc` | Neither module depends on the OpenTelemetry server extra, so the decorator is exercised only in the JSON-RPC reference and in unit tests (T06 B2). Optional. | No. |
| K11 | Version guard alignment (resolved in part, after the gate) | By developer decision on review F3, JSON-RPC now rejects `currentGeneration` and the create-configuration delivery version for every policy other than `V1_1`, as REST and gRPC do (two lines in `JSONRPCHandler`, one new test; see `api-migration.md` row 6). Left as is: the gRPC cursor is rejected for `V1_0` only (a `V0_3` policy on the shared gRPC service is refused earlier when interface registrations exist), and the delivery version inside a send or send-input request is `V1_0`-only on all three bindings. **The change was made after the 3a and 3b gate runs.** The changed module and its dependents were run afterwards (adjudication Q7; 0 failures; see `gate-run-summaries.md`); the full reactor build was not. | No. The Phase 4 record must say "full build 5,680 before the K11 change". The full build is mandatory in Phase 6. |
| K12 | R7 wire tests accept two outcomes | `Phase4CursorScenarios` accepts either a COMPLETED branch or a FAILED/`InternalError` branch for the lost terminal publication; only stdout records which ran (T07 review N-R7). T08 observed the `InternalError` with a `GetTask` hint on REST (744 ms) and gRPC (805 ms); the T09 gate did not record the branch. | No. A test tightening, optional. |
| K13 | R8 on the wire covers update kinds only; gap replay for legacy observers has no wire test | R8 is covered at server-common (`ObserveTaskReplayTest`) and on the wire for update kinds only (`mixedVersionObserversOnSameTask...`). The U1 shape (B1) is documented, not tested on a wire. | No. |
| K14 | Every `GetTask` installs a disconnect hook | REST `watchUnaryDisconnect` **replaces** any close handler on the unary response, and gRPC installs a cancel handler, on the ordinary read path and not only for long-polls. A behaviour change that is easy to miss (row 7 of `api-migration.md`). | No. |
| K15 | Frozen-peer and migration checks not run in T09 | The TCK, the Phase 0 legacy-fixture harness and the API probes were not run in T09. The in-tree `compat-0.3` module tests ran inside the full build, which is not the same evidence. | No. **Waived by the developer** on 2026-12-03 for the P4-T09 gate (instruction in the Bob session). |
| K16 | T09 raw logs | The raw gate, flake and mutation logs are copied to `evidence/logs/` (1.4 MB, 42 files; developer instruction on review F7). They are working-tree files and not committed. The `.orig` and `.fixed` source backups are not copied. | No. Commit them or not, as the developer decides (they are large and machine-specific). |
| K17 | `reference/grpc` uses MicroProfile `ThreadContext` through a transitive dependency | `QuarkusGrpcHandler` imports `org.eclipse.microprofile.context.ThreadContext`; `reference/grpc/pom.xml` has no direct dependency. It compiles (compile scope, confirmed with `dependency:tree` in the T08 review). Declaring it directly is a pom change outside T09's no-production-change rule. | No. A tidy-up for the next production task. |

## E. How to read this list at Phase 4 acceptance

Items that needed a **developer ruling** rather than more work: B3 (default-on log), C2 (accept the missing per-task
cap), K1 (capacity code stays `InternalError`), K2 (accept the evidence gap or add the positive cross-node cursor
test), and A1 (re-check at Phase 5 planning). Everything else is documented and bounded.

On 2026-12-03 the developer accepted the phase ([checkpoint](../checkpoints/phase4-complete.md)): B3, C2, K1 and A1 as
recommended, and K2 as a waiver (confirmed by the developer on 2026-12-03). The items to address after the whole plan are
collected in [post-phase-6-backlog.md](post-phase-6-backlog.md).
