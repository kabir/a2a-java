# Phase 4: items to address after the whole A2A 1.1 plan (through Phase 6)

Status: **collected 2026-12-03 when Phase 4 was closed.** The developer said there are many things to address even
after Phase 6 is done. This list is a pointer file: each row names its source. It is not a commitment and does not
change any acceptance row. IDs are the ones in [deferred-and-known-limits.md](deferred-and-known-limits.md) (see its
"ID note"); F-numbers are from [P4-T09-review.md](../reviews/P4-T09-review.md); Q-numbers are from
[P4-T09-adjudication.md](../reviews/P4-T09-adjudication.md).

Kind: **P** production change, **T** test or measurement only, **D** documentation, **R** developer decision.
Timing is a suggestion: **P5** = input to Phase 5 planning, **P6** = needed for the Phase 6 gate, **Later** = after Phase 6.

## Capacity, threading and cost

| # | Item | Source | Kind | Timing |
| --- | --- | --- | --- | --- |
| 1 | Decide a blocking-capacity budget for long-polls on all three bindings (REST and JSON-RPC also hold a worker thread). Verify the Quarkus default worker-pool size for the root pom's Quarkus version. Options: count queued reads, a bounded executor for long-polls, a lower default `max-waiters` | K3, F4, Q2 | R, P | P5 |
| 2 | Per-caller (not per-task) waiter cap, if abuse by one authorised caller matters | C2 (T03 U8), Q1 | P | Later |
| 3 | Distinct, retryable capacity error instead of the generic `InternalError`. Touches the three server and client error mappers | K1, Q3 | R, P | Later |
| 4 | Measure the replay log cost (micro benchmark of `CommittedEventLog`, macro run with the log on and off, pass criteria fixed before the run). Re-confirm the default-on decision | B3 (T01+T02 U3), Q4 | T, R | P6 |
| 5 | Replay sizer runs under `Observation.lock` (reuse the log's tap-time `Entry.bytes`, or size before the lock) | B2 (U2) | P | Later |
| 6 | Retention order in the log: `trim` stops at the first unexpired entry; an out-of-order tap can recreate a log for a finished task | B4 (U6) | P | Later |
| 7 | The log encode runs on the event-bus thread before observer distribution and delays long-poll wake-ups (adjudication Q4) | Q4 | P | Later |

## Evidence gaps (tests)

| # | Item | Source | Kind | Timing |
| --- | --- | --- | --- | --- |
| 8 | One multi-instance test for the positive cursor case: replay strictly after a retained cursor across nodes (the log sits below the transport, so one JSON-RPC test is enough) | K2, Q5 | T | P6 or Later |
| 9 | R3 expired and unknown cursors by a public-client test per binding | verification.md section 5 item 2 | T | Later |
| 10 | L4 authorization on wake over a wire (revocation during a wait) | K7 | T | Later |
| 11 | Wire test for a legacy (0.3 or 1.0) observer with a gap replay, and R8 beyond update kinds | B1 (U1), K13 | T | Later |
| 12 | Tighten the R7 wire scenario to one outcome, or record which branch ran | K12 | T | Later |
| 13 | Widen small time margins (capacity tests assert a wake in under 3 s; R9a at most 10,250 ms) | T09 review F8, F12 | T | Later |
| 14 | Capacity driven over the JSON-RPC wire (REST and gRPC are covered) | verification.md section 5 item 4 | T | Later |
| 15 | TCK, Phase 0 legacy-fixture harness and API probes, waived for the P4-T09 gate | K15 (F6) | T | P6 |
| 16 | A full `mvn clean install` on the final tree (the 5,680 figure predates the JSON-RPC guard change); re-run the Kafka single-instance and multi-instance suites | K11, Q7, acceptance A14 | T | P6 |

## Behaviour and design questions

| # | Item | Source | Kind | Timing |
| --- | --- | --- | --- | --- |
| 17 | Mid-stream replacement snapshot on an active stream (a live stream with an unreplayable gap currently closes with `InternalError` at about 30 s) | A1 (plan D1), Q6 | R | P5 planning |
| 18 | Gap-replay events are canonical, without legacy Task-summary shaping, for 0.3 and 1.0 observers | B1 (U1) | P | Later |
| 19 | A cross-node terminal commit does not wake a waiter whose `currentGeneration` is at or above the head; it waits until `max-wait` | C1 (U4) | P | Later |
| 20 | A disconnect before the waiter registers is not seen; the wait ends at `max-wait` | K4 | P | Later |
| 21 | `getTaskDecoded` has no local deadline on REST and gRPC; the client's 90 s deadline versus a server `max-wait` above about 85 s | K5, K6 | P | Later |
| 22 | Version guards not fully uniform: the gRPC cursor is rejected for 1.0 only, and a delivery version inside a send request is rejected for 1.0 only on all three bindings | K11 | R, P | Later |
| 23 | Header-less requests now enrol push configs as 0.3 (developer decision in T04). Put it in the release notes and revisit if clients complain | F2 | D, R | P6 |
| 24 | Every `GetTask` installs a disconnect hook (REST replaces the response close handler; gRPC installs a cancel handler) | K14 | D | Later |
| 25 | Durable replay log, or a `TaskStore` waiter or notification SPI (cross-node commits are found by the periodic read, about 10 s) | A2, A3 | P | Later |
| 26 | N9: client input message role validation, deferred by the developer to the end of the whole 1.1 work | A5 | R | end of plan |

## Tidy-ups

| # | Item | Source | Kind | Timing |
| --- | --- | --- | --- | --- |
| 27 | Share the reader pool of `LongPollWaiters.StoreAuthorityHead` with `PublicationReconciler` | C3 (U9) | P | Later |
| 28 | OpenTelemetry in `reference/rest` and `reference/grpc` | K10 | P | Later |
| 29 | Declare the MicroProfile Context Propagation dependency directly in `reference/grpc/pom.xml` (it is on the compile classpath today through the Quarkus gRPC extension) | K17 | P | Later |
| 30 | Reword the T08 and "Bookkeeping" commit messages before merging if the history is kept | F19 | D | before merge |
| 31 | Raw T09 logs in `evidence/logs/` are uncommitted working-tree files; decide whether to keep them in the repository | K16 | R | before commit |
| 32 | Phase 5 "No" calls in the deferred list were made without a Phase 5 plan; re-read them when that plan exists | deferred-and-known-limits.md header, Q6 | R | P5 |
