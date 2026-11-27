# Independent review brief: P3-T19 (gRPC production end-to-end mutation slice)

You are a fresh-context independent reviewer. You did not implement this. Do NOT modify any source/test file, do NOT push,
do NOT edit shared status files (task-list.md, implementation-progress.md, codex-progress.md, bob-progress.md), do NOT start
other tasks, do NOT use the Astra model. Astra is prohibited. Do not claim a model identity you cannot observe.

Workspace: /home/agentuser/a2a-java, branch work/p3-t19. Final state: HEAD of work/p3-t19 (commits 6ae421d23, 191a300a5, 7c80e1599 and a docs commit), base 827102e1f170d7ca5aa8d9aa8f72ee8045f4ca2e.
Fresh, full, independent review (you have not seen earlier reviews; read reviews/P3-T19-review.md and P3-T19-rereview.md only AFTER forming your own findings, then check each of their findings is really resolved). Review window: 2 hours from your start; record start/end times.

Read first: AGENTS.md; .claude/architecture/a2a-1.1/acceptance.md (Run limits); .claude/architecture/a2a-1.1/phase-3/implementation-plan.md
(T17 shared contract ~1112-1180, T19 ~1216-1247); handoffs/P3-T17.md and reviews/P3-T17-*.md (the accepted JSON-RPC analogue).
Diff to review: `git diff 827102e1 HEAD -- . ":(exclude).claude"`.

Questions to answer with evidence (file:line):
1. Does the plan's T19 text and the T17 shared scenario contract get satisfied for gRPC through real public clients, services, core, store? Which required items lack evidence?
2. GrpcHandler changes: are the removed guards correct? Is explicit 1.0 still rejecting advanced input (artifact input, ifGenerationMatch, timelineLength) on unary AND streaming, getTask and listTasks? Are delivery-version, cursor, currentGeneration, tenant and version gates preserved? Is "unspecified version" (-> V1_0) still protected?
3. Typed mismatch: is TASK_GENERATION_MISMATCH carried as protocol ErrorInfo (not a generic status)? Client side mapping (GrpcErrorMapper)?
4. GrpcTransport.observe: lifecycle, cancellation, owned-channel close, cursor rejection before I/O, 1.0 behaviour, interceptor/metadata/tenant handling. Any raw-channel workaround or leaks?
5. Phase 4/5/6 exclusions respected (no duplex/live, no cursor, no currentGeneration long-poll)? Any overlap risk with T18 (REST) in shared core? Were shared fixtures changed?
6. Test quality: do tests assert what their names claim? Any test-only changes that weaken acceptance, skipped tests, vacuous assertions, flaky waits (sleeps)? Mutation-check a few claims yourself (e.g. temporarily reasoning/reading, do not edit the committed tree; if you must try a mutation, do it in `git worktree add /tmp/p3-t19-final/wt` and remove it afterward).
7. Re-run (your own private Maven repo, e.g. `-Dmaven.repo.local=/tmp/p3-t19-final/m2`; you may `cp -a /tmp/p3-t19-m2 /tmp/p3-t19-final/m2` first; bounded with `timeout 1200`; use `-B -ntp`; always `-am`):
   a. mvn -B -ntp -pl transport/grpc,client/transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test
   b. mvn -B -ntp -pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest -Dsurefire.failIfNoSpecifiedTests=false verify
   c. mvn -B -ntp -pl client/base -am -Dtest=Phase3GrpcPublicClientTest,ExistingOrdinaryEntryPointReductionTest -Dsurefire.failIfNoSpecifiedTests=false test
   Record exact commands, counts, skips, failures. Tools missing in container: no `diff`, no `python3` (use `git diff --no-index`, `perl`).
8. Known retained limits (not findings unless worse than described): message-role validation belongs to T20; Android SSE intermittent failure deferred.

Write your review to .claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-final-review.md (the only file you may create or edit) with: Decision (Accepted within scope / Changes required), provenance (times, requested vs observed model), scope read, findings with severity (High/Medium/Low/Info) and concrete repro, evidence table. Findings must be concrete; "tests pass" is not a finding. When finished, print the line REVIEW-COMPLETE and stop.
