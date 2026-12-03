# P4-T09 adjudication of open design questions (Phase 4 close)

- Branch `support/a2a-1.1.0`, HEAD `623b95bb` plus the uncommitted P4-T09 working tree (including the two-line `JSONRPCHandler` change).
- Role: independent adjudicator, read-only. I edited no file except this one. I ran no Maven, test, Docker or commit command.
- model identity: not verifiable in this sandbox. I do not claim a Sol audit. Astra was not used and no subagent was started.
- Scope: Q1 to Q7 as assigned. I did not start Phase 5.
- ID convention: entries A1 to K17 are the IDs of [deferred-and-known-limits.md](../evidence/deferred-and-known-limits.md) (see its "ID note"). `U3`, `U8`, `F3`, `F4`, `F18`, `M1` are cited by review file and line, not by bare ID.
- "Blocks Phase 5" is judged against [implementation-tasks.md](../../implementation-tasks.md) lines 475-510 (Phase 5 scope) and `task-list.md` line 191 ("5: live execution/bindings, Not assigned"). **There is no Phase 5 plan in the repo** (`glob .claude/architecture/a2a-1.1/phase-5/**` found nothing), so every "No" in the Phase 5 column means "nothing in the written Phase 5 scope depends on it", not a guarantee about a plan that does not exist yet.

## Summary table

| Q | Topic (entry) | Recommendation | Blocks Phase 4 acceptance | Blocks Phase 5 | Production change |
| --- | --- | --- | --- | --- | --- |
| Q1 | No per-task / per-caller waiter cap (C2; T03 review U8, line 106) | **Accept as is.** Document it as an availability limit. Per-task cap not needed. If a cap is ever wanted, a per-caller cap, fix later | No | No | No (a later fix would be: yes, `LongPollWaiters` + property) |
| Q2 | `max-waiters` vs Quarkus worker pool (K3; T09 review F4, line 40) | **Accept for Phase 4 with the existing documentation. Fix in Phase 5 planning** (decide a blocking-capacity budget there). Do not count queued reads, do not add a gRPC-only executor now | No | No, but it is an **input to Phase 5 planning** | No now |
| Q3 | Capacity error code (K1) | **Accept as is** (`InternalError`). Do not add a code | No | No | No |
| Q4 | Replay log default-on (B3; T01+T02 review U3, line 86) | **Keep default-on, and add a measurement task** (test-only, before the Phase 6 audit; not a gate for Phase 4 or 5). Developer re-confirms the default at acceptance | No (needs the developer's re-confirmation, which is a ruling not work) | No | No (measurement is test-only; any tuning that follows may be) |
| Q5 | Positive cross-node cursor case untested (K2) | **The gap is real, not by design. Accept it for Phase 4 with an explicit waiver; add one test later** (fix in Phase 5 or Phase 6 evidence) | No (waiver must be recorded) | No | No (test-only) |
| Q6 | Mid-stream snapshot (A1; plan D1) | **Accept as is.** Re-check at Phase 5 planning, as already recorded. I found no dependency in the written Phase 5 scope | No | No (provisional, no Phase 5 plan exists) | No |
| Q7 | Gate coverage of the JSON-RPC change (K11) | **Fix before Phase 4 acceptance, by running a bounded set of dependent-module test runs, not necessarily the full reactor.** Details below | **Yes**, until the extra runs are done and recorded (or the full build is re-run) | No | No |

---

## Q1. No per-task or per-caller waiter cap (C2, T03 review U8)

**Recommendation: accept as is for Phase 4. A per-task cap is not needed. Fix later (if ever) as a per-caller cap.**

Evidence:

- The only cap is node-wide: `LongPollWaiters.register` throws `InternalError("Too many concurrent long-poll requests; ...")` when `waiterCount >= limits.maxWaiters()` (`server-common/.../LongPollWaiters.java:342-345`; default 1024 at `:86-87`). The T03 review states the same thing (`P4-T03-independent-review.md:106-108`: "It meets 'no unbounded growth', not 'fair'").
- Authorization runs before registration: `DefaultRequestHandler.onGetTask` passes `readTaskForGet` (which calls `enforceRead`) as the reader (`DefaultRequestHandler.java:931, 943-945`), and `LongPollWaiters.poll` reads once before `register` (`LongPollWaiters.java:202-206`). So only a caller who may read the task can register. But with no `TaskAuthorizationProvider` and `authorizationRequired=false`, `enforceRead` returns without a check (`DefaultRequestHandler.java:956-960`). In that default setup, "authorised" means "can reach the endpoint and knows a non-final task id".
- A waiter exists only while `task.generation() <= currentGeneration && !final` (`LongPollWaiters.java:233-235`). A caller passes a large `currentGeneration` on a non-final task and holds a slot for `max-wait` (30 s). 1024 slots over 30 s is about 34 requests/s from one client. The caller can create its own tasks with `sendMessage`.

Why a per-task cap does not help: the same caller can use many tasks, so a per-task cap does not bound what one caller holds. A per-caller cap needs an identity. `UnauthenticatedUser.INSTANCE` is one shared identity (`reference/jsonrpc/.../A2AServerRoutes.java:712-718`), so on an unauthenticated server a per-caller cap is a per-everyone cap. The real defence against a hostile caller is edge rate/connection limiting, not this registry.

Impact when the cap is hit: only long-polls are refused; the error message tells the client to retry or call GetTask without `currentGeneration`, which is unaffected by the registry (`DefaultRequestHandler.java:926-928`). The separate cost is worker-thread occupation (see Q2).

Cheapest safe fix if the developer wants one later: a per-caller cap in `LongPollWaiters.register`, keyed on `context.getUser().getUsername()` from the `ServerCallContext` that `poll` already receives (`LongPollWaiters.java:185`), counted in the existing `tasks` map under the existing `lock`; a new optional property read by `DefaultRequestHandler.longPollLimits()` (`:535-543`), default "off" (equal to `max-waiters`). `Limits` is a public record, so add a second canonical-compatible constructor instead of changing the 4-argument one. About 15 lines plus tests. It would be a production change and an API addition to `Limits`; it is only useful with authentication. Not recommended now.

Phase 5: no dependency. A deployment note belongs in `docs/content/dev/configuration.md` (already documents `max-waiters`, lines 236-248); the current text does not say "one caller can fill it". Adding that sentence is a documentation edit, not a gate.

---

## Q2. `max-waiters` versus the Quarkus worker pool (K3, T09 review F4)

**Recommendation: accept for Phase 4 (documentation already exists and is accurate). Decide the blocking-capacity budget in Phase 5 planning. Do not count queued reads and do not add a gRPC-only executor now.**

Evidence:

- `QuarkusGrpcHandler.getLongPollExecutor()` returns `Infrastructure.getDefaultWorkerPool()` wrapped with `threadContext.contextualRunnable` (`reference/grpc/.../QuarkusGrpcHandler.java:213-217`). `GrpcHandler.getTask` runs `readTask` on it only when `currentGeneration != null` (`transport/grpc/.../GrpcHandler.java:273-284`); the default `getLongPollExecutor()` is `getExecutor()` (`:348-351`).
- Each waiting call holds one thread for up to `max-wait` (`LongPollWaiters.poll` blocks in `waiter.await`, `:211-218`). Only registered waiters count (`:342`). A read that is queued for a thread, or is still in its first `reader.read()`, is not counted. The first read is a `TaskStore` call, which can itself block.
- **The risk is not gRPC-specific.** REST and JSON-RPC call `requestHandler.onGetTask` on the caller thread (`RestHandler.java:593`, `JSONRPCHandler.java:643-644`), and the T08 review states those routes run on the Quarkus blocking route (`P4-T08-review.md:34-35, 50-51`: "the same exposure as those bindings"). So all three bindings hold a Quarkus worker thread for a long-poll. A gRPC-only executor would move one of three consumers and leave the same shape on the other two.
- The repo sets no `quarkus.thread-pool.*` property (grep of `*.properties|yml|yaml|xml` found none). `configuration.md:240-248` already says: a waiting call holds a worker thread, queued reads are not counted, and `max-waiters` should be kept well below the worker pool size. That text is accurate.
- **Pool size: I cannot verify it.** The root pom pins `quarkus.platform.version` 3.40.1.1 (`pom.xml:78`). The Quarkus config model (`quarkus-core-3.40.1.1.jar`, `META-INF/quarkus-config-doc/quarkus-config-model.json`) exists in the local Maven repository outside the workspace, which my file tools cannot read (a grep there was refused by the tool and I did not work around it). From memory only, not verified here: Quarkus documents `quarkus.thread-pool.max-threads` as "the greatest of 8 x available processors and 200" and the queue as unbounded unless `queue-size` is set. If that is right, the default pool is 200 on up to 25 cores and the default `max-waiters` of 1024 is above it. Treat both numbers as unverified.

Is it a real starvation risk? Conditionally yes. If the pool default is below 1024, then with default settings an authorised or unauthenticated caller (Q1) can occupy every worker thread with 30 s long-polls, and every other blocking route (REST/JSON-RPC send, blocking send, gRPC long-poll) queues behind them. The cap that is meant to bound the damage (1024) is larger than the thing it protects (the pool), so by default it bounds nothing. The queue in front of the pool is not counted either, so even a cap below the pool size does not bound queued reads. This is the same class of risk as any slow blocking route (a blocking `sendMessage` also holds a worker thread), but long-polls make the hold time long and caller-controlled.

Why not fix it in Phase 4:

- Counting queued reads would need a permit taken in `GrpcHandler.getTask` before `execute` and released in `readTask`, and a matching change on REST and JSON-RPC, where the queue is Vert.x/Quarkus, not the SDK. That is a transport-wide design change.
- A dedicated bounded executor for gRPC only changes the failure mode from "starve the shared pool" to "reject or queue inside a private pool" and needs a new rejection mapping; `GrpcHandlerTest` covers only the existing `RejectedExecutionException` branch (`GrpcHandler.java:280-283`).
- Phase 4 asks for finite waiter resources, and the node-wide waiter cap, finite `max-wait` and documented sizing meet it. The shortfall is the default value, not a missing mechanism.

What to do (Phase 5 planning, because Phase 5 adds more long-lived blocking handlers: gRPC duplex and HTTP uplink/downlink, `implementation-tasks.md:477-482, 500-504`): decide one blocking-capacity budget for all long-held request threads and set the long-poll default from it. Cheapest options, all production changes and none recommended before acceptance: (a) lower the default `max-waiters` to a value that is safely under the default pool (this changes `Limits.DEFAULTS`, the docs and the tests that pin 1024); (b) a startup warning in `reference/common` when `max-waiters` is at or above `quarkus.thread-pool.max-threads`. Until then, the documented advice stands, and the documentation sentence "the default is 1024" next to "keep it well below the pool size" should be reworded so the default does not read as safe. That is a doc edit under `docs/content/dev/` only.

Blocks Phase 5: no. Phase 5 planning must take it as an input.

---

## Q3. Capacity error code (K1)

**Recommendation: accept as is (`InternalError`: JSON-RPC -32603, HTTP 500, gRPC `INTERNAL`). Do not add a new code.**

Evidence:

- The single error table `spec/.../A2AErrorCodes.java:17-64` has no busy or resource-exhausted entry. The T03 handoff records the developer's constraint of 2026-11-30 that the codes are spec-mandated and cannot be invented (`handoffs/P4-T03.md:121-126`, option (b), "Until decided, behaviour is (b)"). I could not check the upstream A2A spec from this sandbox, so I cannot say whether the 1.1 spec defines a busy code. The repo has none.
- A new code is not local: it needs a row in `A2AErrorCodes`, the server mappers for all three bindings, and the client mappers. The REST client maps by a closed reason table (`RestErrorMapper.java:39-54`) and a reason it does not know falls to `A2AClientHTTPError` with the HTTP status and headers (`:79-81`, `:148-152`), so older and non-updated clients would get an untyped HTTP error, and a 0.3 or 1.0 projection would have to decide what to do with an unknown code. That is an API and protocol decision, not a Phase 4 fix.
- The Java client has no retry logic keyed on `InternalError` (grep for `catch (InternalError` and `instanceof InternalError` under `client/` found nothing), so a distinct code would not change client behaviour by itself. Today a caller sees an `A2AClientException` with an `InternalError` cause, and the message "Too many concurrent long-poll requests; retry later or call GetTask without currentGeneration" (`LongPollWaiters.java:343-344`) tells it what to do.
- The cost of keeping it: an operator cannot tell a capacity refusal from other internal faults without reading the message, and a 500 can trip generic 5xx alerting. That is an observability cost, acceptable for a limit that is configurable and logged nowhere else.

Cheapest alternative if the developer wants a signal without a new code: put a non-normative hint in the `InternalError` details map (T03 handoff item 2 notes the map exists, "not checked against the 1.1 spec"). I did not check that the details survive all three bindings, so I do not recommend it without a test.

Phase 5: no dependency. Wire evidence is REST and gRPC only (`Phase4RESTLongPollCapacityTest`, `Phase4GRPCLongPollCapacityTest`); JSON-RPC is unit-level (`LongPollWaitersTest`). `JSONRPCHandler.onGetTask` passes an `A2AError` through unchanged (`:647-648`), so I see no reason it differs, but that is reading, not a run.

---

## Q4. Replay log default-on (B3, T01+T02 review U3)

**Recommendation: keep default-on, and add a measurement task. Developer re-confirms the default at acceptance.**

Evidence:

- Default is on: `committedEventLogEnabled()` returns `true` when the key is absent (`DefaultRequestHandler.java:513-518`), and the builder default is `new CommittedEventLog()` (`:696`). Off needs `a2a.committed-event-log.enabled=false`.
- Cost: `CommittedEventLog.onCommittedBatch` JSON-encodes every event of every non-terminal batch with `JsonUtil.toJson` just to size it (`CommittedEventLog.java:104-109, 242-248`), on the event-bus thread inside `tapCommittedBatch` (`MainEventBusProcessor.java:239-249, 863-864`). The tap runs "before every distribution to this node's observers" (`:863`). The log listener is registered before the long-poll listener (`DefaultRequestHandler.java:478-480`; copy-on-write list order), so the encoding delays both observer distribution and long-poll wake-ups. Large artifact chunks cost proportionally to their size.
- Retention: up to 128 events and 2 MiB per task, 64 MiB and 1024 tasks in total, 10 minutes (`CommittedEventLog.java:56-58`). The 64 MiB is encoded size; the retained objects can be larger (T01+T02 review U3, `:86-92`). A terminal batch drops the task's log (`:98-102`), so short tasks hold little.
- Nobody measured it (deferred list B3; `verification.md:231-232`).
- Why not default-off now: all three bindings pass a cursor now, and A09 requires "retained/unavailable cursors" to work (`acceptance.md:27`). With the log off, every cursor request falls back to a snapshot, so the documented replay would not happen in a default deployment, and the T07 and T08 wire tests assume it is on. The T01+T02 reviewer's reason to ship off ("until a transport uses it") no longer holds. The fallback is correct but is not what the plan sells.
- Why not "on, no measurement ever": the encode sits on the commit-to-publish path for every task on every node, including deployments that never send a cursor.

Minimal measurement (test-only, no production change; a non-default test class or a `main` in `server-common/src/test`, run by hand):

1. Micro: feed `CommittedEventLog.onCommittedBatch` with N = 100,000 non-terminal batches on one thread, with `Limits.DEFAULTS`, for three event shapes: a status update (about 1 KB), an artifact chunk (64 KB), and one 1 MiB chunk. Record ns per event at p50 and p99, `retainedBytes()` and `retainedTasks()`, and used heap after a forced GC with 1024 tasks x 128 events retained.
2. Macro: drive the in-memory store through `MainEventBusProcessor` with the log on and off (`a2a.committed-event-log.enabled`), for 10,000 tasks x 20 events, and compare commit-to-first-observer-delivery latency p50 and p99 and total throughput.
3. Before running, the developer fixes the pass criterion (for example "p99 added latency under X ms and heap under Y MiB at the default limits"), so the result is a decision and not a number.

Phase 5: no dependency. If the measurement fails, the cheapest levers are: size from the already-encoded form or skip the JSON step for small events (production), lower the default 64 MiB, or default-off.

---

## Q5. Evidence gap: positive cross-node cursor case (K2)

**Recommendation: the gap is real and not by design. Accept it for Phase 4 with an explicit recorded waiver. Add one multi-instance test later (Phase 5 or the Phase 6 evidence pass).**

What "by design" covers: a cursor that is **not retained on the observing node** falls back to a snapshot (`CommittedEventLog.java:26-29`). That is proven by R9b (`Phase4CrossNodeMultiInstanceTest.java:222-263`, node B restarted so its log is empty, snapshot on B, replay on A).

What is not covered: the log is also fed by replicated commits. `MainEventBusProcessor.addCommittedBatchListener` is documented as "every task batch this node sees committed, local or replicated" (`:227`), and the tap is called for replicated batches (`:374-380`, `:863-864`). `CommittedBatchTapTest.aReplicatedCommitIsReportedWithoutAWebhook` (`:56`) proves the tap fires for a replicated commit. So the design promises: events committed on node A, received by node B through replication, are in B's log, and a cursor on B replays strictly after it. No test composes that. R9b restarts B, which empties its log and so proves only the fallback. R2 (`Phase4CursorScenarios.java:143`) proves the replay on one node.

Why accepting is defensible: every piece is tested separately (replicated tap, log replay and eviction in `CommittedEventLogTest` and `ObserveTaskReplayTest`, strict-after replay on one node on all bindings). The wrong answer when the composition fails is a snapshot, which is a valid answer. The risk is a feature that silently never works across nodes, not a wrong result.

Why it is a real gap: the claim "replay across nodes" is part of the design text, and A09 (`acceptance.md:27`) says "Deterministic tests cover retained/unavailable cursors". The retained case across nodes is the one case that exercises the replicated envelope path.

Cheapest fix (test-only): in `Phase4CrossNodeMultiInstanceTest`, create a task on A, read the cursor from B, mutate on A, wait until B has the head, then `observeTask` on B with that cursor **without restarting B**, and assert no opening `Task` and strictly-after generations. One JSON-RPC test is enough: the log is below the transport, and the multi-instance harness is JSON-RPC only. Per-binding wire repeats add no information. It needs Docker (Kafka, PostgreSQL), which I did not run and the assignment forbids.

Phase 5: the cross-node live-input topology (`implementation-tasks.md:484-487`) will need a real two-node harness anyway; the test fits there.

---

## Q6. Mid-stream snapshot (A1, plan D1)

**Recommendation: accept as is. Re-check at Phase 5 planning. No dependency found in the written scope.**

Evidence:

- The plan decided a bounded close on an unreplayable gap and a replacement snapshot at attach only (`implementation-plan.md:190-195`); the fuller version is a deferred follow-up needing the G3 legality answer per binding (`:197-203`).
- Written Phase 5 scope (`implementation-tasks.md:475-510`): task-bound input/session contract, readiness, bounded reservation/acceptance, gRPC duplex and HTTP uplink/downlink, owner epochs and stale-owner fencing, `LiveSession`/`InputHandle` outcomes `NOT_SENT/REJECTED/COMMITTED/INDETERMINATE`, a "separate downlink", bounded pending/receive resources, drain/half-close. Nothing there asks for a snapshot to be pushed into an open stream. A downlink that ends on a gap yields an `INDETERMINATE` outcome, which the contract already has, and the client reads with `GetTask` or resubscribes with its last cursor.
- Phase 5 text also says "Do not start another executor for every uplink" and requires cross-node input delivery; neither needs the observation stream to resynchronise itself.
- Caveat: no Phase 5 plan exists. If planning concludes that a live downlink must survive a gap without the client reconnecting, it becomes a dependency. A09's wording "replacement snapshots ... do not duplicate or fabricate state" (`acceptance.md:27`) is already met for the at-attach case.

---

## Q7. Gate coverage of the two-line JSON-RPC change (K11)

**Recommendation: fix before Phase 4 acceptance, by running the dependents of `transport/jsonrpc` that execute JSON-RPC requests. A full reactor re-run is not required for this change, but then the record must not say "5,680 passed on the final tree".**

The change: `rejectUnsupportedQuery` and `rejectDeliveryVersion(TaskPushNotificationConfig, ...)` now reject for `!= V1_1` instead of `== V1_0` (`JSONRPCHandler.java:986, 993`; diff `git diff HEAD -- transport/jsonrpc`). Behaviour changes only for a `V0_3` policy that reaches this handler. A header-less request resolves to 0.3 (`ServerVersionPolicy.java`, `resolveVersion`/`forRequest`; `VersionRouter.resolveVersion` returns 0.3 for no header). It reaches `JSONRPCHandler` when the server has no interface registration (`A2AServerRoutes.java:698-708` throws only when a registration exists). So the affected callers are header-less or explicit-0.3 requests that carry `currentGeneration` or a create-config `protocolVersion`. Requests with `A2A-Version: 1.1` (the client default) and `1.0` are unchanged.

Modules that depend on `transport-jsonrpc` (from `grep` of the pom files, scopes read from each pom):

| Module | How | Status |
| --- | --- | --- |
| `transport/jsonrpc` | itself | **Run after the change (88 tests, 0 failures).** |
| `reference/jsonrpc` | compile dep (`reference/jsonrpc/pom.xml:27`) | **Run (254).** Runs the shared `AbstractA2AServerTest` over Vert.x/JDK/Android clients. |
| `tests/multiversion/jsonrpc` | via `reference/multiversion-jsonrpc` | **Run (186).** |
| `reference/multiversion-jsonrpc` | depends on `reference-jsonrpc` | No `src/test` directory, nothing to run. |
| `extras/multitenancy/tests/jsonrpc` | `reference-jsonrpc`, test scope; `MultiTenantJSONRPCTest` | **Not run after the change** |
| `extras/opentelemetry/integration-tests` | `reference-jsonrpc`; `OpenTelemetryA2ABaseTest` | **Not run after the change** |
| `extras/task-store-database-jpa` | `reference-jsonrpc`, test scope; `JpaDatabaseTaskStoreIntegrationTest` | **Not run after the change** |
| `extras/push-notification-config-store-database-jpa` | `reference-jsonrpc`, test scope; `JpaDatabasePushNotificationConfigStoreIntegrationTest` | **Not run after the change** (this one exercises push-config delivery version, the second changed guard) |
| `extras/queue-manager-replicated/tests-single-instance` | `reference-jsonrpc` and `transport-jsonrpc`; Kafka, Docker | **Not run after the change** |
| `extras/queue-manager-replicated/tests-multi-instance/tests` (+ `quarkus-app-1/2`) | `transport-jsonrpc` test scope; Docker | The 14 ran **before** the change |
| `tck`, `compat-0.3/tck`, `itk`, `examples/*`, `boms/*/src/it` | server apps or usage ITs, not unit-test gates | Not unit-test relevant; the TCK was waived for T09 (K15) |

Why a bounded set is enough:

- The change cannot widen anything: it only turns a former acceptance into `UnsupportedOperationError` for `V0_3`. A test fails only if it sends `currentGeneration` or a delivery version header-less or as 0.3 through JSON-RPC. The multi-instance harness builds its client with `setProtocolVersion("1.1")` (`Phase3Cluster.java:357-361`), so its long-poll goes out as 1.1 and does not take the changed branch; that is a reading of the code, not a run.
- The three module runs already done cover the transport itself, the Quarkus wire with all three client HTTP stacks, and the multi-version routing where 0.3 and 1.x meet. Those are where a header-less 0.3 request would show up.

Smallest sufficient additional runs (no Docker needed except the last):

1. `extras/push-notification-config-store-database-jpa` and `extras/task-store-database-jpa` (H2 or Testcontainers as their poms decide; check for skips).
2. `extras/multitenancy/tests/jsonrpc`.
3. `extras/opentelemetry/integration-tests`.
4. Optional, Docker: `extras/queue-manager-replicated/tests-single-instance`, and a re-run of the multi-instance 14.

A single command that selects exactly this set is the reverse-dependency closure of `transport/jsonrpc` (`mvn -pl transport/jsonrpc -amd test`, then compare the module list with the table). I could not run it, so I have not checked that it works with the Docker-skipping setup, how long it takes, or that the changed `transport-jsonrpc` jar is used by downstream modules without an `install`. Whoever runs it must confirm the reactor really used the changed source.

If the developer wants to say "the full build passed on the final tree", only a full `mvn clean install` supports that sentence. Phase 6 requires it anyway (`acceptance.md` A14, `implementation-tasks.md:536-540`), so deferring the full run to Phase 6 is consistent as long as the Phase 4 record says plainly: "full build 5,680 before the K11 change; the changed module and the dependents listed above ran after it".

Also noted, not a gate: the new test in `JSONRPCHandlerTest` has no blank line between `}` and its Javadoc (diff, line 380-383); cosmetic.

---

## What I could not verify

- **The Quarkus default worker-pool size and queue size** (Q2). The relevant config model is in a jar in the local Maven repository outside the workspace, and the tool refused the read. The figures "greatest of 8 x processors and 200" and "unbounded queue" are from memory and unverified. The risk statement in Q2 is conditional on them.
- **Whether the A2A 1.1 specification defines a busy or resource-exhausted error** (Q3). I only read the repo's `A2AErrorCodes` and the T03 handoff. I did not check upstream.
- **Any measurement** (Q4): the cost of the log encode and the retained heap are unknown to me. My statements are from reading the code.
- **Whether `mvn -pl transport/jsonrpc -amd test` works in this setup**, how long it takes, and what it skips (Q7). I ran no Maven.
- **That the dependent modules' tests would pass** after the change (Q7). I only showed which ones can reach the changed branch.
- **The 5,680 / 14 / 88 / 254 / 186 test numbers** are the developer's figures from the assignment. I reproduced none.
- **Behaviour of the REST and JSON-RPC blocking routes on the Quarkus worker pool** (Q2): taken from the T08 review text and the handler code; I did not read the route registrations in `reference/rest` and `reference/jsonrpc` to confirm `BLOCKING`.
- **JSON-RPC capacity behaviour on the wire** (Q3): not driven by any test, as the deferred list says.
- **Model identity** of the sessions that produced the reviewed work: not verifiable in this sandbox. No Sol audit is claimed.
- **A Phase 5 plan**: none exists, so Phase 5 columns are provisional.

## Commands I ran

All read-only. Tool calls:

- `read_file`: `AGENTS.md`; `deferred-and-known-limits.md`; `P4-T09-review.md`; `P4-T03-independent-review.md` (lines 95-135); `P4-T08-review.md` (1-60); `P4-T01-T02-review.md` (80-125); `LongPollWaiters.java` (1-360); `DefaultRequestHandler.java` (455-560, 560-645, 915-990); `CommittedEventLog.java` (1-180, 236-252); `QuarkusGrpcHandler.java` (195-235); `GrpcHandler.java` (255-360); `JSONRPCHandler.java` (625-665, 940-1003); `RestHandler.java` (553-625); `A2AErrorCodes.java`; `RestErrorMapper.java` (60-185); `MainEventBusProcessor.java` (236-256); `A2AServerRoutes.java` (695-770); `Phase4CrossNodeMultiInstanceTest.java` (150-200); `task-list.md`; `acceptance.md` (20-35, 155-200); `implementation-plan.md` (180-215); `implementation-tasks.md` (400-540); `verification.md` (178-240).
- `grep` over: the `reviews/` directory (U8/U3/threading/M1 patterns); `DefaultRequestHandler.java` (long-poll and log symbols, `onGetTask`); `GrpcHandler.java`; `reference/grpc`; `transport/` (`currentGeneration|longPoll`); `JSONRPCHandler.java`; `RestHandler.java`; `spec/.../InternalError.java`; `A2AClientHTTPError.java`; the whole repo for `RESOURCE_EXHAUSTED|TOO_MANY|429|-32603|retryable`, for `RESOURCE_EXHAUSTED|resource.exhausted|Too many concurrent long-poll`, and for `thread-pool|max-threads|queue-size|...` in properties/yml/xml; `client/` for `catch (InternalError|instanceof InternalError`; `P4-T03.md` (capacity and cap notes); `acceptance.md` and `task-list.md` and `implementation-tasks.md` (Phase 5 and A06/A09/A12); `pom.xml` (quarkus); `docs/content/dev/configuration.md`; `transport/jsonrpc/pom.xml`; `ServerCallContext.java`; `CommittedEventLog.java`; `MainEventBusProcessor.java`; `Phase4CursorScenarios.java`; `Phase4CrossNodeMultiInstanceTest.java`; `CommittedBatchTapTest.java`; `P4-T09-review.md`; the `~/.m2` quarkus-bom pom (**refused by the tool: outside the workspace; I did not retry**).
- `glob`: `**/LongPollWaiters.java`, `**/CommittedEventLog.java`, `spec/.../*Error*.java`, `.claude/architecture/a2a-1.1/phase-5/**` (no result).
- `execute_command` (read-only shell), in order:
  1. `ls ~/.m2/repository/io/quarkus/quarkus-core/ ...` (lists versions 3.40.1.1 and 3.40.2; this listing was made before the tool refused the outside-workspace `grep`)
  2. `unzip -l quarkus-core-3.40.1.1.jar | grep -i -E "ThreadPool|quarkus-config-doc|config-doc"` (file listing only, no extraction, no content read)
  3. `grep -rl --include=pom.xml "<artifactId>a2a-java-sdk-transport-jsonrpc</artifactId>" . | sort`
  4. `grep -n "artifactId>a2a-java-sdk-reference-jsonrpc ..." reference/jsonrpc/pom.xml`, `grep -rl --include=pom.xml -E "<artifactId>a2a-java-sdk-(reference-jsonrpc|...)" . | grep -v /target/ | sort`, `grep -n "<artifactId>" reference/multiversion-jsonrpc/pom.xml`
  5. A `for` loop of `grep -n -A3 ...` over nine module `pom.xml` files to read the dependency scopes; `ls extras/multitenancy`
  6. `git status --short | head -40`; `git log --oneline | head -5`; `git diff HEAD -- transport/jsonrpc | head -150`
  7. `grep -n ... ServerCallContext.java`, `sed -n` on `ServerVersionPolicy.java`; `grep -rn "enum ServerVersionPolicy"`, `grep -n ... JSONRPCHandler.java`
  8. `grep -rln --include=*.java -E "currentGeneration|protocolVersion|..."` over the extras, tck, itk, examples and test modules; `grep -rn "Client client()" -A14 ...tests-multi-instance...`; `grep -rn "resolveVersion" ... VersionRouter.java`; `grep -rln "class VersionRouter"`
  9. `grep -rl --include=*.java -E "extends AbstractA2AServerTest|extends AbstractOnly11ServerTest|JSONRPCTransport" extras reference tck itk`; `ls reference/multiversion-jsonrpc/src/test`
  10. `grep -rn --include=*.java -E "fromCode|A2AErrorCodes|case 429|..."` over the client transport modules

I ran no Maven, test, Docker or commit command, started no subagent, and edited only this file.
