# Independent FULL review brief: P3-T19 (gRPC production end-to-end mutation slice), final candidate

You are a fresh-context independent reviewer (session `p3-t19-full-review4`). You did not implement this and have not seen earlier reviews:
form your own findings first, then read `reviews/P3-T19-review.md`, `P3-T19-rereview.md`, `P3-T19-final-review.md`, `P3-T19-cancel-diagnosis.md`,
`P3-T19-cancel-review.md` (interim checkpoint) and `P3-T19-cancel-rereview.md` and check each finding is really resolved or honestly recorded.
Do NOT modify any source/test file, do NOT push, do NOT edit shared status files (task-list.md, implementation-progress.md, codex-progress.md,
bob-progress.md), do NOT start other tasks (no T20), do NOT use the Astra model (prohibited). Do not claim a model identity you cannot observe.
Record start/end times (container clock) and requested vs observed model. No arbitrary review-round limit; the standing two-hour per-assignment backstop applies
(write the file incrementally with a checkpoint so a Decision exists if context runs low). Do NOT delete anything under /tmp/p3-t19-logs, /tmp/p3-t19-cancelrev or /tmp/p3-t19-rereview2.

Workspace /home/agentuser/a2a-java, branch `work/p3-t19`, candidate = HEAD (`git log --oneline -12`; code HEAD `970fea85d`, docs `1d505a7fd`), base `827102e1f170d7ca5aa8d9aa8f72ee8045f4ca2e`.
Full diff: `git diff 827102e1f HEAD -- . ":(exclude).claude"`. Parallel context: T18-D6 (shared HTTP) was imported on the host separately; T19 stays on its pinned base and is integrated by the coordinator.
Use your OWN scratch worktree (`git worktree add /tmp/p3-t19-full4/wt HEAD`; leave it in place) and private repo (`cp -a /tmp/p3-t19-m2 /tmp/p3-t19-full4/m2`, `-Dmaven.repo.local=...`),
`-B -ntp`, `timeout 1200`, always `-am`, one Maven job at a time. Long runs: `nohup ... &` plus log polling (tool calls time out at ~270 s). No `diff`/`python3` (use `git diff --no-index`, `perl`).

Read first: AGENTS.md; `.claude/architecture/a2a-1.1/acceptance.md` (Run limits); `phase-3/implementation-plan.md` (T17 shared contract ~1112-1180, T19 ~1216-1247); `handoffs/P3-T17.md` and
`reviews/P3-T17-*.md` (the accepted JSON-RPC analogue); `handoffs/P3-T19.md`, `decisions-T19.md` D1-D15, `progress-T19.md`; `.claude/architecture/EVENTQUEUE.md` and `eventqueue/*.md`.

## Questions (answer each with file:line evidence; label PROVEN = your own run, HYPOTHESIS = inferred)
1. Is the T19 plan text and the T17 shared scenario contract satisfied for gRPC through real public clients, services, core and store? Which required items lack evidence? (Plan acceptance names
   observer cancellation, queue/channel cleanup, exactly-one completion.)
2. `GrpcHandler`: the removed guards (selected-1.1 send), `timelineLength` rules (`!= V1_1`), `currentGeneration`/cursor/delivery-version gates, explicit-1.0 rejection of advanced input on unary AND streaming,
   stream `onError` terminates once, and the new cancel handling (`ServerCallStreamObserver.setOnCancelHandler`, the `isCancelled()` replay, lazy `upstream`, kept `Context` listener).
3. `GrpcTransport.observe`: lifecycle, cancellation, owned-channel close, cursor rejection before I/O, 1.0 behaviour, interceptor/metadata/tenant handling.
4. **Shared-core change** (`server-common` `EventConsumer` cancelled branch closes its child; `DefaultRequestHandler.onSubscribeToTask` registers the cancel callback): assess at its own boundary for all transports
   (gRPC, JSON-RPC and REST SSE via `SseResponseWriter`, compat-0.3 HTTP) and for the queue lifecycle; are the recorded limits (D14/D15) honestly non-blocking? Is the evidence truthful?
5. Phase 4/5/6 exclusions respected (no duplex/live, no cursor, no `currentGeneration` long-poll)? Overlap risk with T18 in shared core? Were shared T17 fixtures changed (`tests/server-common/.../Phase3*.java`)?
6. Test quality: do tests assert what their names claim? Any test-only changes weakening acceptance, skipped required tests, vacuous assertions, flaky waits? Mutation-check several claims yourself in your worktree
   (e.g. the `isCancelled()` replay, the observer cancel handler, `EventConsumer` close, `onSubscribeToTask` callback, the `currentGeneration` gate, `observe` selection, stream double-terminate).
7. Re-run, recording exact commands, counts, skips, failures (unchanged prior evidence may be reused with precise provenance; run focused checks for anything you did not review):
   a. plan check 1: `mvn -B -ntp -pl transport/grpc,client/transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test`
   b. plan check 2: `mvn -B -ntp -pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest -Dsurefire.failIfNoSpecifiedTests=false verify`
   c. `mvn -B -ntp -pl client/base -am -Dtest=Phase3GrpcPublicClientTest,ExistingOrdinaryEntryPointReductionTest -Dsurefire.failIfNoSpecifiedTests=false test`
   d. `mvn -B -ntp -pl server-common -am test` and one broader `verify` of your choice over gRPC/JSON-RPC/REST reference modules.
8. Known retained limits (not findings unless worse than described): message-role validation (N9) is T20; Android SSE intermittent failure deferred; finite filtered demand not on the wire (T17 F5);
   the limits in D14/D15 (tube.complete before close, close(true) vs close() unpinned, inline cancel on the event loop with JPA, plain-field visibility, no JSON-RPC/REST e2e disconnect test).

## Output
Write `.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-final4-review.md` (the only file you may create or edit in the main tree) with: Decision (Accepted within scope / Changes required),
provenance (times, requested vs observed model), scope read, findings with severity (High/Medium/Low/Info) and PROVEN/HYPOTHESIS labels and concrete repro, evidence table. "Tests pass" is not a finding.
When finished print the line REVIEW-COMPLETE and stop.
