# Independent targeted review brief: P3-T19 shared-core and gRPC cancel corrections

You are a fresh-context independent reviewer. You did not implement this. Do NOT modify any source/test file, do NOT push, do NOT edit
shared status files (task-list.md, implementation-progress.md, codex-progress.md, bob-progress.md), do NOT start other tasks, do NOT use
the Astra model (prohibited). Do not claim a model identity you cannot observe. Record start/end times (container clock). Window: 90 minutes.

Workspace /home/agentuser/a2a-java, branch `work/p3-t19`, HEAD `583aa8437` (code commits `6fa940e84` shared-core and `1d3be6c7e` gRPC; base for the
diff is `e9250bd95`). Work in your OWN scratch worktree for anything that writes (`git worktree add /tmp/p3-t19-cancelrev/wt 583aa8437`, remove it
when done), private Maven repo (`cp -a /tmp/p3-t19-m2 /tmp/p3-t19-cancelrev/m2`, `-Dmaven.repo.local=...`), `-B -ntp`, `timeout 1200`, always `-am`.
Long Maven runs need `nohup ... &` plus log polling (tool calls time out at ~270 s). No `diff`/`python3` in the container (use `git diff --no-index`, `perl`).

## What changed and why (read first)
- `.claude/architecture/a2a-1.1/phase-3/decisions-T19.md` D12/D13; `reviews/P3-T19-cancel-diagnosis.md` (diagnosis incl. ablations);
  `reviews/P3-T19-final-review.md` F1/F3 (the earlier review that found the gap); `handoffs/P3-T19.md`.
- Diff under review: `git diff e9250bd95 583aa8437 -- . ":(exclude).claude"`. Only these production hunks:
  1. `server-common/.../events/EventConsumer.java`: in the polling loop's `cancelled` branch, after `tube.complete()`, `queue.close(true)` guarded by a `RuntimeException` catch.
  2. `server-common/.../requesthandlers/DefaultRequestHandler.java` `onSubscribeToTask`: `context.setEventConsumerCancelCallback(consumer::cancel)`.
  3. `transport/grpc/.../handler/GrpcHandler.java` `convertToStreamResponse`: a `ServerCallStreamObserver.setOnCancelHandler` registered synchronously, upstream `Flow.Subscription` bound lazily
     via `AtomicReference`, `clientCancelled` flag so a cancel arriving before `onSubscribe` cancels at `onSubscribe`; the old `Context` listener is kept.
- This is a **shared-core** change that affects gRPC, JSON-RPC and REST streaming disconnect handling. Review it at the server-common boundary, not as a gRPC-only fix.

## Questions (answer each with file:line evidence)
1. Is the shared change correct and minimal? Read `.claude/architecture/EVENTQUEUE.md` and `eventqueue/{LIFECYCLE,FLOWS,SCENARIOS}.md` first. Does closing the child with `close(true)` on
   cancel break the documented lifecycle: fire-and-forget (agent keeps running after client disconnect), late reconnection, "two-level protection", `MainQueue.childClosing` / main-queue
   closing when the last child closes, tasks that are not yet finalized, replicated queue manager, `onMessageSendStream` with a non-streaming/blocking first event? Is `close(true)` vs `close()` right?
2. Races: cancel vs a concurrent final-event close (`queue.close()` at the end of the loop, `closeIfNotAwaitingFinalEvent`), double close, cancel before the polling loop's first iteration, `cancelled`
   visibility (volatile?), a cancel callback invoked after the consumer already finished, `tube.complete()` ordering vs close.
3. Blast radius: which callers invoke `invokeEventConsumerCancelCallback()` (grep `reference/common` `SseResponseWriter`, REST, JSON-RPC, gRPC)? What changes for each transport and for `onMessageSendStream`
   streams (now the callback does more)? Any caller that invokes it other than on client disconnect (e.g. on normal completion) that would now close a queue too early?
4. gRPC: is `setOnCancelHandler` registered in a legal window (before the service method returns)? Are there other registrations of an on-cancel handler (interceptors, `QuarkusGrpcHandler`, tests
   with mocks that are not `ServerCallStreamObserver`)? Double invocation with the Context listener? `onSubscribe` early-return after `clientCancelled` (skips request(1) and listener): correct? Memory/leak of the
   `upstream` reference? NullAway/JSpecify compliance of the new code?
5. Tests: do `EventConsumerTest.cancelledConsumerClosesItsChildQueue`, `DefaultRequestHandlerTest.cancellingASubscribeToTaskStreamReleasesItsChildQueue`,
   `GrpcHandlerTest.clientCancelHandlerCancelsTheUpstreamWhetherItRunsAfterOrBeforeTheSubscription`, `GrpcHandlerTest.getTaskCurrentGenerationIsRejectedBeforeTheCoreAndNegativeIsInvalid` and
   `Phase3GrpcMutationTest.closingAPublicSubscriptionReleasesTheServerChildQueue` assert what their names claim (mutation-check at least two of them in your worktree; the implementer's mutation results
   are in the handoff, verify independently)? Any vacuous assertions or sleeps that could flake? Is the e2e test's close semantics sound?
6. Existing coverage: which existing server-common / reference / tests-multiversion streaming tests exercise the changed paths? Re-run and record exact counts/skips:
   a. `mvn -B -ntp -pl server-common -am test` (whole module);
   b. `mvn -B -ntp -pl transport/grpc,client/transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test`;
   c. `mvn -B -ntp -pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest -Dsurefire.failIfNoSpecifiedTests=false verify`;
   d. at least one JSON-RPC and one REST reference module streaming run of your choice (e.g. `-pl reference/jsonrpc,reference/rest -am verify`), recording skips.
7. Is anything missing at the shared boundary (e.g. a JSON-RPC/REST end-to-end disconnect test, replicated queue manager behaviour, `extras/queue-manager-replicated`)? Classify each gap as blocking or a recorded limit.
8. Retained limits that are not findings unless worse than described: no base-commit build of the leak (static evidence), message-role validation N9 is T20, Android SSE intermittent failure, finite filtered demand (T17 F5).

## Output
Write `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-cancel-review.md` (the only file you may create or edit in the main tree) with: Decision (Accepted within scope / Changes required),
provenance (times, requested vs observed model), scope read, findings with severity (High/Medium/Low/Info) and concrete repro, evidence table (commands, counts, skips). "Tests pass" is not a finding.
When finished print the line REVIEW-COMPLETE and stop.
