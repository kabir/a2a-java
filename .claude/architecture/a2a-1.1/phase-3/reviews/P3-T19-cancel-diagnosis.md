# P3-T19 diagnosis: gRPC subscription cancel does not release the server child queue

Diagnostician: fresh-context session; model identity not observable from inside the session (not claimed; Astra not used).
Window: 2026-11-27 11:48Z – 12:03Z (container clock), well inside the 60-minute limit.
Scratch worktree `/tmp/p3-t19-diag/wt` (detached HEAD `e9250bd95` + the test from the main-tree diff), private repo
`/tmp/p3-t19-diag/m2`. The main tree was only read. The worktree is removed at the end.

## Verdict (short)

There are **two independent defects, and the failing test needs both fixed**:

1. **gRPC layer (in scope, already fixed by attempt 3):** on the Quarkus reference server the gRPC `Context` is never
   cancelled on a client disconnect, so the `Context.addListener` path never fires. The call-observer cancel handler
   (`ServerCallStreamObserver.setOnCancelHandler`, attempt 3) **does work**: it is installed, it fires, and it reaches
   the handler's cancel logic. Attempt 3 was correct but could not make the test pass on its own.
2. **Shared core (out of the gRPC modules' scope):** the cancel signal reaches nothing that can free the queue.
   * `DefaultRequestHandler.onSubscribeToTask` (and so `onObserveTask`, which defaults to it) never registers the
     `EventConsumer` cancel callback; only `onMessageSendStream` does (`DefaultRequestHandler.java:1344`).
     `context.invokeEventConsumerCancelCallback()` is therefore a no-op for every subscribe call.
   * Even when `EventConsumer.cancel()` is called, the polling loop only does `tube.complete(); return;`
     (`EventConsumer.java:107-113`). It never closes its `ChildQueue`, so the child stays in
     `MainQueue.children` (`EventQueue.java:1071`). `Flow.Subscription.cancel()` does not help either: the
     mutiny-zero tube does not stop the executor-run polling loop.

The fix is two small shared-core lines plus keeping attempt 3. It is verified below. Owning boundary for defect 2:
**server-common** (`EventConsumer` and `DefaultRequestHandler`), the queue/EventConsumer/RequestHandler boundary the brief
names. No hack inside the gRPC modules can free the child queue, because `GrpcHandler` has no reference to the
queue or consumer.

## 1. Root cause with evidence

Signal chain on client `close()` (own run, instrumented with stderr `DIAG` prints in the worktree; output in
`tests/multiversion/grpc/target/surefire-reports/*-output.txt`):

| Step | Observed | Evidence |
|---|---|---|
| Client close reaches the server | yes | previous probe `diag3-probe-preserved.log` (interceptor `onCancel()` fires); my run below |
| `responseObserver` in Quarkus | `io.grpc.stub.ServerCalls$ServerCallStreamObserverImpl`, `isSCSO=true` | `DIAG observer=... isSCSO=true` |
| `setOnCancelHandler` fires (attempt 3 code) | yes, with the upstream already bound (`ProjectingPublisher$ProjectingSubscriber`) | `DIAG onCancelHandler fired, upstream=...ProjectingSubscriber@...` |
| Context listener (pre-existing) | never fires | previous `diag1`/`diag3`; the reference `BlockingOffloadInterceptor` forks the Context and the Vert.x gRPC server does not create a cancellable Context at all |
| `EventConsumer.cancel()` reached | **no** (run with attempt 3 only): no `DIAG EventConsumer.cancel()` line | cause: `onSubscribeToTask` never sets the callback, so `invokeEventConsumerCancelCallback()` does nothing |
| After wiring the callback, `cancel()` reached and the polling loop sees `cancelled` | yes (`DIAG EventConsumer.cancel() queue=1069073643`, then `DIAG EventConsumer loop saw cancelled queue=1069073643`) | ablation B below |
| Child queue released | **still no** (count stays 1 for 20 s) | `EventConsumer.java:107-113` returns without `queue.close()`; `ChildQueue` is only removed through `close()` -> `parent.childClosing` (`EventQueue.java:928-946`) |

`childQueueCount` is `queueManager.getActiveChildQueueCount(taskId)` = `MainQueue.children.size()`
(`InMemoryQueueManager.java:156-167`, `EventQueue.java:1071`), or -1 if the main queue is absent/closed.

Where the child is normally released: only on a final event (`queue.close()` at `EventConsumer.java:~270`), on
`EventQueueClosedException`, on the interrupt branch, or when the agent completes and polling times out. A
non-final working task therefore keeps the child until the task ends.

## 2. Pre-existing and independent of T19

Confirmed **statically, not by a base-commit run**. `git diff 827102e1f HEAD --stat` over
`EventConsumer.java` and `DefaultRequestHandler.java` is empty; at `827102e1f`,
`setEventConsumerCancelCallback` appears only in the send-stream path (line 1344), and the `cancelled` branch of
`EventConsumer` has no `queue.close()`. `GrpcHandler.convertToStreamResponse` differs from base only by the
T19 handler change. The Context listener existed at base, and Quarkus never cancels that Context at base either. I did
not build `827102e1f` with a minimal test (time/benefit; the code evidence is exact).

## 3. Smallest correct fix and verification

Not possible inside the gRPC modules alone. Needed pieces:

**(a) gRPC (keep as-is): attempt 3.** The worktree `GrpcHandler.java` is byte-identical to the main-tree attempt 3
(`git diff` index hash `3f192e627` both). No change needed.

**(b) server-common, two lines:**

```diff
--- a/server-common/src/main/java/org/a2aproject/sdk/server/events/EventConsumer.java
+++ b/server-common/src/main/java/org/a2aproject/sdk/server/events/EventConsumer.java
@@ -107,6 +107,7 @@ (cancelled branch of the polling loop in consumeAll())
                         if (cancelled) {
                             LOGGER.debug("EventConsumer detected cancellation, exiting polling loop for queue {}", ...);
                             completed = true;
+                            queue.close(true);
                             tube.complete();
                             return;
                         }
--- a/server-common/src/main/java/org/a2aproject/sdk/server/requesthandlers/DefaultRequestHandler.java
+++ b/server-common/src/main/java/org/a2aproject/sdk/server/requesthandlers/DefaultRequestHandler.java
@@ -1643,6 +1643,7 @@ onSubscribeToTask
         EventConsumer consumer = new EventConsumer(queue, eventConsumerExecutor);
+        context.setEventConsumerCancelCallback(consumer::cancel);
         Flow.Publisher<EventQueueItem> results = resultAggregator.consumeAndEmit(consumer);
```

Results (all in the worktree, `-B -ntp -am`, private repo):

| Run | Config | Result |
|---|---|---|
| run1 | attempt 3 only (+DIAG) | FAIL, count=1 (DIAG: cancel handler fired; no `EventConsumer.cancel()`) |
| ablation A | (b) only, `GrpcHandler` at HEAD | FAIL, count=1 (nothing calls the callback on Quarkus) |
| ablation B | attempt 3 + callback wiring, **no** `queue.close(true)` | FAIL, count=1 (DIAG shows `cancel()` and loop exit, child still held) |
| run2 | attempt 3 + (b) | **PASS** `closingAPublicSubscriptionReleasesTheServerChildQueue`, 1.06 s |
| final | attempt 3 + (b), no DIAG, whole `Phase3GrpcMutationTest` | **23/23 PASS**, BUILD SUCCESS |
| unit | same, server-common `EventConsumerTest`, `DefaultRequestHandler*Test`, `StreamingSendPublicationRecoveryTest`, `PublicationGapRecoveryTest` | 226 tests, 0 failures |

So both (a) and (b) are necessary, and together they are sufficient for this test. The other piece (the `queue.close(true)`
vs `close()`): I used `close(true)` to match the existing interrupt branch (`EventConsumer.java:~125`); `close()`
(non-immediate) was not tried.

Risks:
* `queue.close(true)` on a child with no readers is correct (nobody consumes it). `MainQueue.childClosing`
  (`EventQueue.java:951-964`) keeps the main queue open while the task is not finalized, which is why the count goes to 0
  rather than -1. For a *finalized* task or a direct-Message-without-task queue it can close the main queue; that is
  the same behaviour as any other last-child close. Not exercised by a test here.
* This changes the behaviour of the existing `sendStreamingMessage` cancel path too (see 4): the child is now released on
  disconnect instead of lingering until the task ends. Run the server-common/`tests/server-common` streaming tests before
  merging (only the unit set above and the new gRPC class were run by me).
* A shared-core change needs the owner's acceptance; it is outside this slice's gRPC boundary.
* `GrpcHandlerTest` / `transport/grpc` tests were **not** run by me; attempt 3's `setOnCancelHandler` is guarded
  by `instanceof ServerCallStreamObserver`, so plain `StreamObserver` mocks are unaffected (inferred).

## 4. Other streams and transports (note only)

* `sendStreamingMessage` over gRPC: the callback is wired (`DefaultRequestHandler.java:1344`), so with attempt 3 the loop
  now exits on disconnect, but without (b) it still never closes its child (same leak until the task ends). Inferred from
  the code; ablation B demonstrates the identical loop-exit-without-close behaviour.
* JSON-RPC / REST: `reference/common/.../SseResponseWriter.java:86` calls `invokeEventConsumerCancelCallback()` on
  disconnect, but for subscribe/observe the callback is never set, so the same leak exists; the second line of (b)
  would fix those too. Not run.

## 5. Is the new test sound?

Yes, with two small notes.
* Close semantics are correct: `Client.close()` -> `GrpcTransport.close()` cancels the active observation and the
  SDK-owned channel shuts down, which is what produced the server-side `onCancel` / `onCancelHandler` I observed.
* `childQueueCount` is the live `MainQueue.children.size()`. The "1" before close is the subscription's own child: no
  baseline offset exists in this fixture (`createWorkingTask`, no `ensureQueue` child), and the count reached 0 (not -1)
  after the fix because the non-final task keeps the main queue.
* Notes: `awaitChildQueueCount(…, 1)` before the close is a good precondition. The test was not run against a
  gRPC-only fix, so its failure is attributable to the shared-core defect, as shown by ablations A/B.

## Verified vs inferred

Verified by my own runs: handler installed and fired on Quarkus; `EventConsumer.cancel()` not called without the
callback wiring; loop exit without close leaves count 1; the two-line fix (+ attempt 3) makes the test and the whole
`Phase3GrpcMutationTest` class pass; the unit sets above pass.
Inferred (not run): leak at base `827102e1f`, JSON-RPC/REST analogues, `GrpcHandlerTest` unaffected, behaviour of
`close()` vs `close(true)`, effect on other streaming tests.

DIAGNOSIS-COMPLETE
