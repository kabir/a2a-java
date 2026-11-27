# Targeted re-review brief: P3-T19 corrections

You are a fresh-context independent reviewer (not the implementer, not the first reviewer). Do NOT modify any source/test file, do NOT push,
do NOT edit shared status files (task-list.md, implementation-progress.md, codex-progress.md, bob-progress.md), do NOT start other tasks.
Astra is prohibited. Do not claim a model identity you cannot observe. You may create/edit only
`.claude/architecture/a2a-1.1/phase-3/reviews/P3-T19-rereview.md`. Scratch work (private Maven repo, worktrees) goes under /tmp/p3-t19-rereview/ via shell commands; remove any worktree afterwards.

Workspace: /home/agentuser/a2a-java, branch work/p3-t19. Base 827102e1f170d7ca5aa8d9aa8f72ee8045f4ca2e; candidate 6ae421d23; correction commit 191a300a5 (`git show 191a300a5`).
Review window: 2 hours from your start; record start/end.

Read: AGENTS.md; reviews/P3-T19-review.md (the first review, findings F1-F6, I1-I5); decisions-T19.md (D2, D9, D10, D11); progress-T19.md.

For each first-review finding decide Resolved / Accepted-limit (is the stated rationale sound?) / Not resolved, with file:line evidence:
- F1 (no gRPC public-client test fails if GrpcTransport.observe is disabled). The implementer recorded this as accepted limit D10. Independently judge: is there a feasible black-box discriminator the implementer missed? Try disabling `observe` in a scratch worktree and look at which tests fail.
- F2 long generations (>Integer.MAX_VALUE): do the new tests really exercise a long (mutation: narrow to int in a scratch worktree if feasible).
- F3 exactly-one termination: GrpcHandler stream onError change; check no other terminal path double-terminates and the old behaviour was not relied on by the 22 e2e scenarios.
- F4 timeline reject now `!= V1_1`: any regression for 1.1 or reachable behaviour change versus base for 0.3/1.0/unspecified? Compare with JSONRPCHandler (not changed) and judge whether leaving the difference is acceptable.
- F5 observe added to GrpcTransportTest.operations: do those tests really exercise observe's version/context/interceptor handling?
Also review the correction diff itself (`git diff 6ae421d23 191a300a5`) for new defects, flaky waits or vacuous assertions.

Re-run (private Maven repo `cp -a /tmp/p3-t19-m2 /tmp/p3-t19-rereview/m2`; `timeout 1200`; `-B -ntp`; always `-am`):
 a. mvn -B -ntp -pl transport/grpc,client/transport/grpc -am -Dtest=GrpcHandlerTest,GrpcErrorMapperTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test
 b. mvn -B -ntp -pl tests/multiversion/grpc -am -Dtest=Phase3GrpcMutationTest -Dsurefire.failIfNoSpecifiedTests=false verify
 c. mvn -B -ntp -pl client/base -am -Dtest=Phase3GrpcPublicClientTest,ExistingOrdinaryEntryPointReductionTest -Dsurefire.failIfNoSpecifiedTests=false test
 d. mvn -B -ntp -pl client/transport/grpc -am -Dtest=GrpcTransportTest -Dsurefire.failIfNoSpecifiedTests=false test
No `diff`/`python3` in the container (use `git diff --no-index`, `perl`).

Output: Decision (Accepted within scope / Changes required), provenance, per-finding table, any new findings with severity, evidence table. End by printing REVIEW-COMPLETE.
