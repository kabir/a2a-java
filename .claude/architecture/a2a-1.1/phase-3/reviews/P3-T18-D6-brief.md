# P3-T18-D6 independent review brief (fresh context)

You are an independent reviewer. Do not trust the implementer's conclusions; verify them. Do **not** use Astra, do not claim any Sol/Terra/Luna model;
record "requested: IBM Bob configured model; observed model ID: unavailable" unless real telemetry proves otherwise. Do not spawn subagents or
headless Bob conversations.

## Scope
Candidate: branch `work/p3-t18-d6`, commits `b9e1e2a4` (code + tests) and `4920004b` (records) on base `26799fe7`.
Assignment deadline (shared with the implementer): **2026-11-27T13:41:06Z**; keep your own review within about 45 minutes.

## Working rules
- Read `AGENTS.md`, the run limits in `.claude/architecture/a2a-1.1/acceptance.md`, `phase-3/progress-T18-D6.md`, `phase-3/decisions-T18-D6.md`,
  `phase-3/handoffs/P3-T18-D6.md`, `phase-3/decisions-T18.md` D6, `phase-3/reviews/P3-T18-final-import-review.md` (D6 section) and
  `phase-3/evidence-T18-D6/`.
- The implementer's working tree must not be touched. Create your own worktree and Maven repository:
  `git -C /home/agentuser/a2a-java worktree add /tmp/p3-t18-d6-review-wt <commit>` and `-Dmaven.repo.local=/tmp/p3-t18-d6-review-m2`
  (network is available; the first build downloads). Do not edit production or test code.
- Write only your review file `reviews/P3-T18-D6-<your session name>.md` in your worktree **and copy it to
  `/home/agentuser/a2a-java/.claude/architecture/a2a-1.1/phase-3/reviews/`** (no commit, no push).
- Bound every test command by 20 minutes. Record exact UTC times, commands, exit codes, counts and skips.

## Questions to answer with evidence
1. Is the fix correct and minimal? Read `JdkA2AHttpClient.asyncRequestCancellable` and the diff. Does every terminal path that can reach a
   consumer set `responseBodyTerminated` before the consumer runs? Is there any path where the flag is set but the exchange is **not**
   finished (leak, hung `source`, connection never released), especially: 401/403 path, oversize error body, `fromLineSubscriber` path, SSE path, HTTP/2?
2. Does it preserve typed error delivery, callback order, `completion()` semantics and cancellation of live streams (REST, JSON-RPC consumers)?
3. Is the "demonstrated" vs "supported by source reading" vs "not shown" split in the records accurate? Verify the JDK source claims against
   the JDK 17 `src.zip` (`$JAVA_HOME/lib/src.zip`, `java.net.http/jdk/internal/net/http/ResponseContent.java`, `Http1Exchange.java`, `Exchange.java`, `Http1Response.java`).
4. Do the tests reliably exercise the race? Re-run `JdkA2AHttpClientConnectionReuseTest` against the **base** `jdkA2AHttpClient` (revert only
   `http-client/src/main` in your worktree, never in the implementer's tree) and confirm RED, then GREEN with the fix. Are the preconditions
   (same client port, follow-up reaching the peer before the cancel) really asserted? Are the REST/JSON-RPC consumer tests meaningful given their
   500 ms time-based release? Is the restored shared transport in `Phase3ClientGenerationTest` appropriate?
5. The **local mid-stream cancel** record: a fixed run failed once on an assertion that was then removed, base compared once. Judge whether that
   record is honest and whether a many-run base-versus-fix comparison is required; if you consider it necessary, do it in your own worktree and report.
6. Run: `-pl http-client,client/transport/spi,client/transport/jsonrpc,client/transport/rest,client/base -am test` and, if time permits,
   `-pl tests/multiversion/rest,tests/multiversion/jsonrpc -am verify`. Report counts and skips. A required skip, an empty result or a test-only
   change is not acceptance.
7. Anything else: scope creep, other users of `AsyncSSECall.cancel`, Vert.x/Android implications, missing documentation of architectural tradeoffs.

## Output
Verdict ACCEPTED / CHANGES REQUIRED, findings with severity (Blocking / Non-blocking), the commands/results you ran, and what you did not verify.
Do not accept automatically; an empty or unsupported review is not acceptance.
