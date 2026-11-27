# P3-T19 independent targeted review: shared-core and gRPC cancel corrections

**STATUS: CHECKPOINT (interim, not final).** Written at 12:42Z because context was running low. The final decision may only move
towards *Accepted* if the pending items at the end of this file pass. REVIEW-COMPLETE has NOT been emitted.

## Decision (interim)

**Changes required, small.** One Medium finding (F1, gRPC handler) and three Low findings. The shared-core change itself
(`EventConsumer` close on cancel and the `onSubscribeToTask` callback registration) is **accepted within scope**: it is correct and
minimal, and I found no break of the documented queue lifecycle. The gRPC cancel handler is incomplete: a cancel that arrives
before the handler is registered is lost (F1, proven). Nothing here is a regression introduced by T19; F1 leaves the original
leak open in a narrow window.

Legend: **PROVEN** = reproduced by my own run or probe. **HYPOTHESIS** = inferred from code, not executed.

## Provenance

- Reviewer: fresh-context Bob session. Requested model: the one configured for this assignment (Astra prohibited and not used).
  Observed model id: not observable from inside the session, so none is claimed.
- Start 2026-11-27 12:31:49Z (container clock). Checkpoint 12:42Z. Window 90 min, so the backstop is 14:01Z. This checkpoint does not reset it.
- Main tree: read only. The only file written is this one. Scratch worktrees `/tmp/p3-t19-cancelrev/wt` (baseline runs), `wt2`
  (mutations), `wt3` (probes), all at `583aa8437`. Private Maven repos `m2`, `m2b`, `m2c` (copies of `/tmp/p3-t19-m2`).
  The worktrees must still be removed, see "Pending".

## Scope read

Brief; `EVENTQUEUE.md`, `eventqueue/{LIFECYCLE,FLOWS,SCENARIOS}.md`; `decisions-T19.md` D12/D13; `P3-T19-cancel-diagnosis.md`; handoff.
The full diff `e9250bd95..583aa8437` excluding `.claude`. Production files read in full around the hunks: `EventConsumer`, `EventQueue`
(MainQueue/ChildQueue close paths), `DefaultRequestHandler` (`sendOrdinaryStream`, `onSubscribeToTask`, `onSendInputStream`),
`ServerCallContext`, `SseResponseWriter`, `GrpcHandler`, `BlockingOffloadInterceptor`, `InMemoryQueueManager.createOrTap`.
Bytecode of grpc-stub 1.81.0 `ServerCalls$ServerCallStreamObserverImpl` and its listener.

## Answers to the questions

### Q1. Is the shared change correct and minimal? Does `close(true)` break the lifecycle? (Accepted)

- Hunk 1, `EventConsumer.java:107-119`: after `tube.complete()` the cancelled branch calls `queue.close(true)` inside a `RuntimeException` catch.
  It copies the existing interrupt branch (`EventConsumer.java:143-153`, same file). It is minimal.
- Hunk 2, `DefaultRequestHandler.java:1646`: mirrors `DefaultRequestHandler.java:1344`. `onObserveTask` defaults to `onSubscribeToTask`
  (`RequestHandler.java:77-82`), and both `onSendInputStream` (`:994`) and `onMessageSendStream` (`:1249`) go through `sendOrdinaryStream`,
  so every streaming entry point now registers the callback.
- The queue passed to `EventConsumer` is always a `ChildQueue`: `InMemoryQueueManager.java:132` ("Always return ChildQueue") and `tap()` at `:83`.
  `ChildQueue.close(true)` (`EventQueue.java:1510-1522`) closes only that child, then `MainQueue.childClosing` (`:928-971`).
  Siblings are not touched; the force-close of all children exists only in `MainQueue.close(boolean)` (`:1138-1145`), which is not called here.
- Fire-and-forget and the two-level protection hold. `childClosing` keeps the MainQueue open while the task is not finalized (`:951-964`).
  Agent events keep flowing: `enqueueItemInternal` accepts items from a closed origin child (`:715-731`, comment "MainQueue must accept events even when closed").
  **PROVEN** by probes (wt3, `DefaultRequestHandlerTest#probe*`, all pass):
  - two subscribers, one cancelled: the count goes 2 to 1, the cancelled stream completes, the sibling still receives a later update;
  - after the last child is cancelled, a late `onSubscribeToTask` still returns a snapshot and holds one child (main queue stayed open);
  - after the task is finalized, a cancel is harmless and the main queue is closed (count -1);
  - a cancel before the transport subscribes still releases the child (the polling loop sees `cancelled` on its first iteration).
- Replicated queue manager (static, **HYPOTHESIS** for runtime): `ReplicatedQueueManager` delegates to `InMemoryQueueManager`; the poison pill
  (`QueueClosedEvent`) is sent on task finalization (`ReplicatedQueueManager.java:301-384`), not on a child close.
  `childClosing(..., true)` on the last child of a non-final task does not close the main queue, so no pill is produced. I did not run `extras/queue-manager-replicated`.
- `close(true)` vs `close()`: `close(true)` is right. `onClose(true)` (`EventQueue.java:1406-1423`) clears pending items and the awaiting-final counters, and
  `internalEnqueueItem` (`:1216-1225`) then skips distribution. A graceful close would keep draining and could keep awaiting final events
  for a reader that no longer exists. It also matches the existing wrapper cancel (`DefaultRequestHandler.java:1400`). See F3: the tests do not pin this choice.
- `onMessageSendStream`: the wrapper already did `queue.close(true)` on subscription cancel (`:1396-1402`), so for SSE the new close is a
  redundant, idempotent second close (`doClose` is guarded by `closed`, `childClosing` by `children.remove`, `EventQueue.java:552-562, 929-931`).

### Q2. Races

- `cancelled` is `volatile` (`EventConsumer.java:26`). Cancel while a final event is being handled: the loop breaks via `queue.close()` (`:286`) and never reaches the cancel branch. Double close is a no-op (above).
- Cancel after the consumer finished: `cancel()` only sets the flag (`:362-367`). **PROVEN** harmless by probe `probeCancelAfterTheConsumerFinishedIsHarmless` (EventConsumerTest, passes).
- Cancel before the first iteration: handled (see Q1 probe).
- Latency: the loop only checks `cancelled` at the top and polls for up to 500 ms (`:34, 138`), so release can lag by up to ~0.5 s. Not a defect.
- Ordering `tube.complete()` then `close(true)`: see F2.
- gRPC: `clientCancelled` and `upstream` are atomics. The handler sets the flag, then reads `upstream`; `onSubscribe` sets `upstream`, then reads the flag. At least one side sees the other, and a double `cancel()` is idempotent. Sound.

### Q3. Blast radius

- Callers of `invokeEventConsumerCancelCallback()` (grep over all `*.java`): only `GrpcHandler.java:586, 617` and `SseResponseWriter.java:86`. Both run on client disconnect only. No caller runs it on normal completion, so no queue can be closed too early on a healthy stream.
- `SseResponseWriter` is used by `reference/jsonrpc`, `reference/rest` and the compat-0.3 REST and JSON-RPC routes
  (`A2AServerRoutes_v0_3`). Compat-0.3 passes the same `ServerCallContext` through (`Convert_v0_3_To10RequestHandler.java:304`). So subscribe/resubscribe over
  JSON-RPC, REST and compat-0.3 HTTP now release their child on disconnect. Before, the callback was never set for subscribe (**HYPOTHESIS** for runtime, certain statically).
- Compat-0.3 gRPC (`GrpcHandler_v0_3`) never calls the callback, so its resubscribe cancel is unchanged (pre-existing, Info).
- gRPC `sendStreamingMessage`: with the new handler the cancel now actually fires on Quarkus, so a disconnect closes the sender's child immediately, as SSE already did (Info, F5).

### Q4. gRPC

- Legal window: gRPC's `setOnCancelHandler` throws if the observer is frozen (bytecode `checkState(!frozen, ...)`). The observer is frozen after the service method returns,
  and `convertToStreamResponse` is called synchronously from the three service methods (`GrpcHandler.java:484, 525`), inside the same `onHalfClose`
  that `BlockingOffloadInterceptor.java:62-78` offloads. Legal. (The e2e test passing on Quarkus is consistent with this.)
- Other registrations: none in production (grep). Tests register their own handlers only on their own fake servers. Mocks that are not `ServerCallStreamObserver` skip the branch (`instanceof`).
- Double invocation with the Context listener: both may run on a server that cancels the Context; the callback only sets a flag and `Flow.Subscription.cancel()` is idempotent. Fine.
- `onSubscribe` early return after `clientCancelled` (`:602-605`): correct, it skips `request(1)`, the Context listener and the test hook, none of which are needed once cancelled. The consumer's polling loop closes the child because the callback already set `cancelled`.
- `upstream` reference: held only by the handler lambda, which lives with the call. No leak.
- NullAway/JSpecify: the code compiles in my runs of `transport/grpc` (b, mutations C and D, Error Prone enabled). `AtomicReference<Flow.Subscription>` returns a possibly-null value that is null-checked; `Flow.@Nullable Subscription` would be more precise (Info).
- **Gap: cancel before registration is lost (F1).**

### Q5. Tests: do they assert what their names claim?

Mutation checks I ran myself in `wt2` (`-B -ntp`, private repo):

| Mutation | Result |
|---|---|
| A: remove `queue.close(true)` in `EventConsumer` | `EventConsumerTest.cancelledConsumerClosesItsChildQueue:397` FAILS and `DefaultRequestHandlerTest.cancellingASubscribeToTaskStreamReleasesItsChildQueue:2088` FAILS (96 run, 2 failures) |
| B: remove `setEventConsumerCancelCallback` in `onSubscribeToTask` | only the `DefaultRequestHandlerTest` test fails (`expected 0 but was 1`); `EventConsumerTest` 22/22 pass, as expected |
| C: remove the `clientCancelled` early return | `GrpcHandlerTest.clientCancelHandler...:572` FAILS only in the `cancelBeforeSubscribe=true` iteration |
| D: disable `setOnCancelHandler` registration | the same test FAILS at `:561` (verify of the handler registration) |
| E: replace `close(true)` with graceful `close()` | **all 96 pass** (see F3) |

- The implementer's mutations A to D are reproduced independently. The names match what the tests assert, and I found no vacuous assertion.
- Not run by me: the `getTaskCurrentGeneration...` mutation and the e2e mutation of `Phase3GrpcMutationTest` (only the e2e positive run, see evidence). The handoff records them; I did not verify them.
- Flake risk: the new tests use bounded deadline polls (5 s, 10 ms steps) and no fixed sleeps that gate the assertion, except the existing `Thread.sleep`-style waits. The `releaseSubscribe.await(5 s)` in the gRPC test only costs time if the code is broken. No flake seen in my runs.
- e2e test: `subscriber.close()` closes the whole client and channel, not just the subscription, so it proves the disconnect path (which is what the server sees on Quarkus) rather than a bare subscription cancel. `awaitChildQueueCount(..., 0)` requires exactly 0, not -1, which is right because the task is non-final (probe confirms the main queue stays). Close semantics are sound.

### Q6. Existing coverage and reruns

See the evidence table. The changed paths are exercised by the shared `AbstractA2AServerTest` scenarios `testMainQueueStaysOpenForNonFinalTasks` and
`testMainQueueClosesForFinalizedTasks` (`AbstractA2AServerTest.java:3017, 3129`), which run in the reference jsonrpc, rest and grpc modules. The `Phase3MutationScenarios`
child-queue checks (`:969, :1025`) release through the recovery failure path, not a client disconnect.

### Q7. Missing at the shared boundary

- No JSON-RPC or REST end-to-end disconnect test that checks the child queue count after a subscribe disconnect. **Recorded limit, non-blocking**:
  the shared hunk is covered by unit tests and the gRPC e2e, and `SseResponseWriter.java:84-88` calls the same callback.
- No replicated-queue-manager run on the combined change. **Recorded limit**; static evidence above says no interaction.
- No test of `close()` versus `close(true)` (F3). Recorded.

### Q8. Retained limits

None found worse than described.

## Findings

### F1 (Medium) PROVEN: a client cancel that arrives before `setOnCancelHandler` is registered is lost

- Where: `GrpcHandler.java:583-592` registers the handler at the end of the service method, after `onSubscribeToTask`/`onSendInputStream` have run
  (authorization, task store reads, `createOrTap`, `reconciler.attach`).
- Mechanism (bytecode of grpc-stub 1.81.0): `ServerCalls...UnaryServerCallListener.onCancel` runs the handler only if one is already set; otherwise it just sets
  `ServerCallStreamObserverImpl.cancelled = true`. `setOnCancelHandler` does not replay a past cancel. `observer.isCancelled()` is the only way to see it.
- Why it is reachable on the reference server: the server-side calls of one call are serialized by gRPC only when the listener runs on the call executor.
  `BlockingOffloadInterceptor.java:62-78` moves `onHalfClose` (the service method) to another executor, so `onCancel` can run while the method is still executing.
- Repro (standalone, `/tmp/p3-t19-cancelrev/repro/CancelRepro.java`): in-process gRPC server with an interceptor that offloads `onHalfClose` like `BlockingOffloadInterceptor`;
  the client cancels while the method is running; the method then calls `setOnCancelHandler`.
  Output: `server onCancel (handler registered=false)` then `REPRO cancelHandlerRan=false isCancelled()AfterRegistration=true`.
  Without the offload the cancel is serialized behind the method and the handler does run, so this is specific to offloaded servers.
- Consequence (**HYPOTHESIS**, not reproduced on Quarkus): the child queue created by `onSubscribeToTask` stays registered until the task ends, which is the original defect.
  The Context listener does not help because Quarkus never cancels the Context (diagnosis, `P3-T19-cancel-diagnosis.md` section 1).
- Fix (small): right after `setOnCancelHandler`, `if (callObserver.isCancelled())` run the same body (set `clientCancelled`, call `invokeEventConsumerCancelCallback()`).
  Add a `GrpcHandlerTest` case with a mock whose `isCancelled()` returns true. I did not apply it (review only).
- Same class, pre-existing, not part of this diff: `SseResponseWriter.java:84` registers `closeHandler` in `onSubscribe`, after which a connection that already closed is not reported (Info, HYPOTHESIS).

### F2 (Low) PROVEN, reachability HYPOTHESIS: a throwing downstream `onComplete` skips the close

- `EventConsumer.java:110` calls `tube.complete()` before `queue.close(true)` (`:114`). Probe `EventConsumerTest#probeCancelWithThrowingOnCompleteStillClosesTheQueue`
  (wt3): a subscriber whose `onComplete` throws `IllegalStateException` leaves the queue open (`expected true but was false`).
- In both transports the subscription is cancelled right after the callback (`GrpcHandler.java:586-590`, `SseResponseWriter.java:86-87`), and a cancelled tube ignores `complete()`,
  so the throw is unlikely in practice. Cheap hardening: close first, or `try/finally`. The interrupt branch has the same order.

### F3 (Low) PROVEN: tests do not pin `close(true)` against `close()`

Mutation E passes all 96 tests. The unit tests only check `isClosed()` and the child count, which both variants satisfy. The immediate semantics (events cleared, awaiting-final counters reset) are unpinned. Suggest one assertion that a pending event is cleared or that `isAwaitingFinalEvent()` is false after a cancel.

### F4 (Low) HYPOTHESIS: the new cancel handler cancels the upstream inline on the gRPC callback thread

`GrpcHandler.java:584-591` calls `current.cancel()` directly. For `onMessageSendStream` the wrapper cancel does `queue.close(true)` (`DefaultRequestHandler.java:1400`), which reads the task
store in `childClosing` (`EventQueue.java:951-952`); `JpaDatabaseTaskStore.isTaskFinalized` is `@Transactional` (`:403-405`). The old Context listener ran on `getExecutor()` (`GrpcHandler.java:620`).
On Quarkus this callback may be an event loop thread. I did not measure it or observe a blocked-thread warning. Consider dispatching the cancel body through `getExecutor()`.

### F5 (Info) behaviour change to note

gRPC streaming send on the reference server now releases the sender's child on disconnect (callback now fires), like SSE already did. Static reading plus the unchanged agent path (events still go to the main bus).
The regression check for this is `reference/grpc` `verify`, which I have not re-run (the implementer reports `fullA`, 3467 tests, 0 failures).

### F6 (Info) pre-existing, probe-confirmed limits (not caused by this change)

- A publisher returned by `onSubscribeToTask` that is never subscribed keeps its child (probe `probeNeverSubscribedPublisherLeaksTheChild`, count stays 1 after cancel).
- The `error != null` and `Throwable` event exits of the polling loop (`EventConsumer.java:121-125, 245-250`) do not close the child.

### F7 (Info) unrelated flake observed once

During my first reference run (d), executed while three other Maven jobs were running, `DefaultRequestHandlerTest.interruptedTerminalEnqueueStillReportsAgentFailure`
(`:2568 -> :2715`, `Expected InternalError ... nothing was thrown`) failed in `server-common`; the reactor stopped and the reference modules were SKIPPED. The same class passed in run (a) (1050/1050)
and in every later run. The path is non-streaming `onMessageSend` with worker-thread interrupts and never uses the cancel callback. **HYPOTHESIS**: load-sensitive pre-existing flake; I have not shown it fails at the base commit. A clean rerun (d2) is pending.

## Evidence table

All runs `-B -ntp`, `timeout`, private repo, `-am`, container clock. `wt` = unmodified `583aa8437`.

| Run | Command (trimmed) | Result |
|---|---|---|
| a (6a) | `-pl server-common -am test` | BUILD SUCCESS. server-common 1050 run, 0 failures, 0 errors, 0 skipped (`EventConsumerTest` 22). Upstream `-am` modules: common 19, spec 171, jsonrpc-common 114, spec-grpc 186, http-client 188, http-client-vertx 91 (**3 skipped**, pre-existing Vert.x SSE), client SPI 48, client jsonrpc 98; 0 failures |
| b (6b) | `-pl transport/grpc,client/transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test` | BUILD SUCCESS. `GrpcHandlerTest` 76, `GrpcErrorMapperTest` 10, grpc `Phase2PublicClientTest` 5, grpc `Phase3ClientGenerationTest` 10; JSON-RPC namesakes via `-am` 19 + 7; 0 failures, 0 skips. Matches handoff |
| c (6c) | `-pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest -Dsurefire.failIfNoSpecifiedTests=false verify` | BUILD SUCCESS, `Phase3GrpcMutationTest` 23/23, 0 failures, 0 skips (includes `closingAPublicSubscriptionReleasesTheServerChildQueue`) |
| d (6d, first) | `-pl reference/jsonrpc,reference/rest -am verify` | **Not a valid result**: stopped at `server-common` with 1 unrelated failure (F7), reference modules SKIPPED. It ran concurrently with my mutation and probe jobs |
| d2 (6d, rerun) | same, with nothing else running, started 12:41:58Z | **PENDING**, log `/tmp/p3-t19-cancelrev/d2.log` |
| mutations A to E | see Q5 | A, B, C, D killed as described; E survives |
| probes (wt3) | `EventConsumerTest#probe*,DefaultRequestHandlerTest#probe*` | 6 run, 5 pass, 1 intentional failure (F2). DefaultRequestHandler probes: 4/4 pass |
| repro | `CancelRepro` with in-process gRPC 1.81.0 | handler not run, `isCancelled()` true (F1) |

## Pending before the final decision (checkpointed state)

1. Read `d2.log`: record per-module counts and skips for `reference/jsonrpc` and `reference/rest`. If `interruptedTerminalEnqueueStillReportsAgentFailure` fails again with no load, re-run it alone a few times and decide whether it is a base flake (does not change the shared-core verdict unless it reproduces only with this diff).
2. Optional if time permits: `reference/grpc` `verify` (the one module where the gRPC cancel handler now actually fires on Quarkus), and the compat-0.3 reference jsonrpc/rest SSE tests (they now take the subscribe close path).
3. Remove the scratch worktrees (`git worktree remove --force /tmp/p3-t19-cancelrev/wt /tmp/p3-t19-cancelrev/wt2 /tmp/p3-t19-cancelrev/wt3`, then `git worktree prune`) and the private repos.
4. Final decision: Accepted within scope only if F1 is fixed (or the developer explicitly records it as a limit) and d2 is green. F2 to F4 are not blocking.
