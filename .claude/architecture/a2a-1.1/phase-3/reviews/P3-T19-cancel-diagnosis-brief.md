# Focused diagnosis brief: gRPC streaming subscription cancel does not release the server child queue (P3-T19)

You are a fresh-context diagnostician. You did not implement this. Do NOT edit any file in /home/agentuser/a2a-java except
the one output file named below. Do NOT push, do NOT edit shared status files, do NOT start other tasks, do NOT use the Astra
model (prohibited). Do not claim a model identity you cannot observe. Time limit: 60 minutes; record start/end times.

Do any experiments in your OWN scratch worktree: `git worktree add /tmp/p3-t19-diag/wt HEAD` (remove it when done), with a
private Maven repo (`cp -a /tmp/p3-t19-m2 /tmp/p3-t19-diag/m2`, then `-Dmaven.repo.local=/tmp/p3-t19-diag/m2`), `-B -ntp`, `timeout 1200`,
always `-am`. Long Maven runs need `nohup ... &` and polling of the log (tool calls time out at ~270 s). No `diff`/`python3` in the container.
The main tree has uncommitted changes you can read read-only: `git -C /home/agentuser/a2a-java diff` (new tests + the failed attempt 3).

## Defect
New test `Phase3GrpcMutationTest.closingAPublicSubscriptionReleasesTheServerChildQueue`
(tests/multiversion/grpc, Quarkus reference gRPC server, `@QuarkusTest`): a public `Client.subscribeToTask` on a working task
(1.1, SDK-owned channel) shows 1 server child queue (`TestUtilsBean.getChildQueueCount(taskId)`); after `client.close()`
(`GrpcTransport.close()` cancels active observations, then `OwnedGrpcChannel.close()` = `shutdown()`, wait timeout/2, `shutdownNow()`)
the child queue count stays 1 for the whole 20 s wait. Expected 0. The code path (`GrpcHandler.convertToStreamResponse`, its
`Context.addListener` cancel listener) is pre-existing at base `827102e1f`, outside the T19 diff, and only a Quarkus end-to-end test exposes it.
Run the single test: `mvn -B -ntp -pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest#closingAPublicSubscriptionReleasesTheServerChildQueue -Dsurefire.failIfNoSpecifiedTests=false verify`
(test code is in the main tree diff; copy it into your worktree).

## Evidence so far (logs in /tmp/p3-t19-logs, see deadlines.txt ledger at the end)
- `f1e2e2-RED-preserved.log`: baseline failure (count=1) on unmodified production code.
- Probe `diag1` (stderr DIAG prints in GrpcHandler): `convertToStreamResponse` entry on executor-thread-1 sees a non-ROOT, not-cancelled Context;
  `onSubscribe` runs on executor-thread-2 with a non-ROOT current Context; the "cancelled" listener never fires.
- Probe `diag3-probe-preserved.log` (prints in `reference/grpc/.../BlockingOffloadInterceptor`): the interceptor's `onCancel()` DOES fire when the client closes;
  the handler's `Context.current()` is the SAME object as the interceptor's `interceptCall` start context (not the `fork()` the interceptor attaches),
  and that context still has `isCancelled()==false` 500 ms after `onCancel`. So in this server the grpc `Context` is not cancelled on client cancel.
- Attempt 1 (`f1fix-attempt1-FAIL-preserved.log`): capture `Context.current()` on the calling thread before `CompletableFuture.runAsync` -> same failure.
- Attempt 2 (`fix2-attempt2-FAIL-preserved.log`): interceptor publishes the original call context under a new `GrpcContextKeys.CALL_CONTEXT_KEY`; handler listens on it -> same failure
  (the key was absent in the handler: its context is not the interceptor's fork).
- Attempt 3 (`fix3-attempt3-FAIL-preserved.log`, currently uncommitted in the main tree): register `ServerCallStreamObserver.setOnCancelHandler` synchronously in `convertToStreamResponse`
  (calls `context.invokeEventConsumerCancelCallback()` and cancels the upstream `Flow.Subscription`, lazily bound) -> same failure. Whether the handler is even installed
  (is `responseObserver` a `ServerCallStreamObserver` in Quarkus?) and whether it fires is NOT yet verified. Not verified either: whether `invokeEventConsumerCancelCallback`
  or `Subscription.cancel()` actually closes the child queue for `onObserveTask` (1.1) publishers.
- Unknown: the child queue may be held for a reason other than the missing cancel signal (e.g. the 1.1 `onObserveTask` publisher/`EventConsumer` not releasing on cancel, or the
  count measured by `TestUtilsBean`). The first reviewer probe saw the same on an ordinary callback `subscribeToTask`, so it is not specific to `observe`.

## Questions
1. Exact root cause with evidence (file:line, and your own run output): which signal reaches the server on client close, does `GrpcHandler` receive it, and where does the chain to queue release break?
2. Is the leak pre-existing at base and independent of T19 (also reproducible at `827102e1f` with a minimal test)? Confirm.
3. The smallest correct in-scope fix inside gRPC modules (transport/grpc, reference/grpc, client/transport/grpc) — no shared-core (server-common/spec) change. If the real fix needs shared-core
   (queue/EventConsumer/RequestHandler), say so and name the owning boundary instead of proposing a hack. Verify the proposed fix in your worktree with the failing test and report the result.
4. Does the same defect affect `sendStreamingMessage` streams and the JSON-RPC/REST analogues (note only; no fix needed)?
5. Is the new test itself sound (correct close semantics, `childQueueCount` meaning, no baseline offset)?

Write your findings to `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-diagnosis.md` (the only file you may create or edit in the main tree):
root cause, evidence, recommended fix as a unified diff or precise description, risk, and what you actually verified versus inferred. When finished print DIAGNOSIS-COMPLETE and stop.
