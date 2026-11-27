# Independent targeted re-review brief: P3-T19 F1 correction (cancel before handler registration) and shared-core acceptance evidence

You are a fresh-context independent reviewer (session `p3-t19-cancel-rereview`). You did not implement this and you have not seen
earlier reviews of it: form your own findings first, then read `reviews/P3-T19-cancel-review.md` (an interim checkpoint of an earlier
reviewer; its session ended before REVIEW-COMPLETE) and check each of its findings. Do NOT modify any source/test file, do NOT push,
do NOT edit shared status files (task-list.md, implementation-progress.md, codex-progress.md, bob-progress.md), do NOT start other tasks,
do NOT use the Astra model (prohibited). Do not claim a model identity you cannot observe. Record start/end times (container clock). Window: 75 minutes.
Do NOT delete anything under /tmp/p3-t19-cancelrev (evidence of the earlier reviewer) or /tmp/p3-t19-logs.

Workspace /home/agentuser/a2a-java, branch `work/p3-t19`. Candidate = HEAD after the F1-fix commit named in `handoffs/P3-T19.md` (run `git log --oneline -6`).
Earlier commits: `6fa940e84` (shared-core: `EventConsumer` cancelled branch closes its child; `DefaultRequestHandler.onSubscribeToTask` registers the cancel callback),
`1d3be6c7e` (gRPC `ServerCallStreamObserver` cancel handler + tests), `583aa8437` docs. Base for the T19 slice `827102e1f`; previous reviewed state `e9250bd95`.
Work in your OWN scratch worktree for anything that writes (`git worktree add /tmp/p3-t19-rereview2/wt HEAD`; leave it in place), private Maven repo
(`cp -a /tmp/p3-t19-m2 /tmp/p3-t19-rereview2/m2`, `-Dmaven.repo.local=...`), `-B -ntp`, `timeout 1200`, always `-am`. Long Maven runs need `nohup ... &` plus log polling
(tool calls time out at ~270 s). Run Maven jobs one at a time (the earlier reviewer saw a load-sensitive flake with parallel jobs). No `diff`/`python3`; use `git diff --no-index`, `perl`.

## What to review
1. The F1 correction in `transport/grpc/.../GrpcHandler.java` `convertToStreamResponse`: after `setOnCancelHandler(onClientCancel)`, `if (callObserver.isCancelled()) onClientCancel.run();`
   with its test `GrpcHandlerTest.aClientCancelThatArrivedBeforeTheCancelHandlerWasRegisteredStillCancelsTheUpstream`. Is the replay correct and complete? Races with the handler running concurrently
   (double run), `isCancelled()` on `ServerCallStreamObserver` semantics in grpc-stub (bytecode/source), idempotence of `invokeEventConsumerCancelCallback()` and `Flow.Subscription.cancel()`,
   ordering relative to the lazily-bound `upstream`, and whether the test would fail without the replay (mutate it in your worktree: `if (false && callObserver.isCancelled())`).
2. Shared-core acceptance and evidence (the user requires this to be reviewed at its own boundary, not as a gRPC-only fix): re-assess `git diff e9250bd95 HEAD -- server-common` and decisions
   `decisions-T19.md` D12/D14: blast radius (gRPC, JSON-RPC and REST SSE disconnect handling, compat-0.3 HTTP), queue lifecycle (`.claude/architecture/EVENTQUEUE.md`, `eventqueue/*.md`),
   the retained limits recorded in D14 (F2 `tube.complete()` before `close(true)`; F3 `close(true)` vs `close()` unpinned; F4 inline upstream cancel on the callback thread). Are any of them blocking
   rather than recordable? Is the evidence in the handoff sufficient and truthful (exact counts, skips, mutations)? Re-verify at least: plan check 1 and plan check 2 exactly as in `phase-3/implementation-plan.md` T19
   (`mvn -B -ntp -pl transport/grpc,client/transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test`
   and `mvn -B -ntp -pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest -Dsurefire.failIfNoSpecifiedTests=false verify`), and `mvn -B -ntp -pl server-common -am test`.
3. Anything else in the cancel path that is still lost or racy for gRPC streaming (sendStreamingMessage, sendInputStream, subscribeToTask) on the Quarkus reference server, e.g. a cancel that arrives
   between `invokeEventConsumerCancelCallback()` being registered by the core and the transport handler being registered; the `Context` listener; `BlockingOffloadInterceptor`.
   Classify gaps as blocking or recorded limit with a concrete repro or an explicit HYPOTHESIS label (PROVEN = reproduced by your own run).

## Output
Write `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-rereview.md` (the only file you may create or edit in the main tree) with: Decision (Accepted within scope / Changes required),
provenance (times, requested vs observed model), scope read, findings with severity (High/Medium/Low/Info) and PROVEN/HYPOTHESIS labels, evidence table (commands, counts, skips).
"Tests pass" is not a finding. Write the file incrementally so a checkpoint exists if context runs low; the final version must contain the Decision. When finished print the line REVIEW-COMPLETE and stop.
