# P3-T18-D6 progress: shared HTTP transport follow-up (JDK client race after an SSE HTTP error)

Status: **Independent review 1 ACCEPTED (non-blocking findings N1-N6 retained below); awaiting coordinator import.** The text below is the
2026-11-27T11:59Z checkpoint, kept as written except where a "Superseded"/"Correction" note says otherwise. At that checkpoint the code was
uncommitted and no review had run; since then the code is committed (`b9e1e2a4`), the records are committed and review 1 has reported.

## Identity, time and model
- Base `26799fe724633b205a2d4a4f5f8c96114b47e31b`, branch `work/p3-t18-d6`. T19 not touched, T20 not started, no push/PR.
- **Start 2026-11-27T11:41:06Z. Deadline 2026-11-27T13:41:06Z** (two-hour backstop, no extension). A continuation keeps this deadline;
  a fresh session does not renew it. Checkpoint written 2026-11-27T11:59Z.
- Model: requested IBM Bob configured model. Observed model ID unavailable (no telemetry). No Sol/Terra/Luna claim; Astra not used.
- Private repo `/tmp/p3-t18-d6-m2` (empty at start, populated by the first build); logs `/tmp/p3-t18-d6-logs/`.
- tmux: session `p3-t18-d6` is the user's implementation session. Review session: `p3-t18-d6-review-1` (see "Reviews").

## What is demonstrated and what is not
- **Demonstrated (deterministic):** `JdkA2AHttpClientConnectionReuseTest` forces the interleaving: the terminal callback of call 1
  starts a follow-up on the same shared client, waits until the peer holds it **on the same TCP connection** (same client port is
  asserted), then cancels call 1. On the base this fails 15/15 variants (first call = GET/POST status-aware error fixed-length or
  chunked, or SSE completion; follow-up = unary POST, status-aware GET, status-aware POST) with the original signature
  `IOException: fixed content-length: 188, bytes received: 0` (also `...: 11, bytes received: 0` and
  `HTTP/1.1 header parser received no bytes`; GET follow-ups are silently retried by the JDK when no bytes were received, so the test
  also asserts the follow-up reaches the peer exactly once). The same test passes with the fix (at this checkpoint 16/16; the file later gained a mid-stream control and has 17 tests: 15 parameterized variants that fail on the base plus 2 controls). The REST and JSON-RPC consumer
  tests fail on the base (`A2AClientException: Failed to send input: java.io.IOException: fixed content-length: 188, bytes received: 0`;
  `Failed to get task: java.io.IOException: fixed content-length: 29, bytes received: 0`) and pass with the fix.
  A **mutating unary POST** follow-up is hit: the peer received it and the client surfaced an I/O error, so the outcome is indeterminate to the caller.
- **Supported by JDK 17.0.20.1 source reading (`src.zip`, not JDK debug-traced):** in all three HTTP/1.1 body parsers
  (`ResponseContent`: chunked l.218, until-EOF l.536, fixed-length l.567/630) `onFinished.run()` (return to pool) precedes
  `pusher.onComplete()`; `Exchange` calls `exchImpl.completed()` (which sets `Http1Response.finished`) only after the body future
  completes; `Http1Exchange.cancelImpl` returns early only if `response.finished()`, otherwise ends in `connection.close()`.
  The forced test shows this interleaving is **sufficient** for the signature and that skipping the late cancel removes it.
- **Not shown:** that every occurrence of the original rare random failures (~1 per 8000 requests here) is this exact interleaving.
  The evidence reproducer is probabilistic and underpowered for a "fixed" claim (see results). Vert.x and Android clients were not examined.

## Change (production: `http-client` only)
`JdkA2AHttpClient.asyncRequestCancellable`: an `AtomicBoolean responseBodyTerminated`, set by the body-level terminal callbacks
(status-aware error body subscriber `onComplete`/`onError`; line subscriber `onComplete`/`onError`, i.e. SSE and plain bodies) **before**
any terminal consumer runs. `AsyncSSECall.cancel()` still cancels `completion` first, and calls `source.cancel(true)` only if the body has
not terminated. Not set for the 401/403 path (body never read, cancel still needed) or the oversize-error path (unchanged). The error
callback order (signal, then cancel) and `AbstractSSEEventListener` are unchanged. See `decisions-T18-D6.md`.
Tests: new `JdkA2AHttpClientConnectionReuseTest` (http-client, 17 tests), new `Phase3HttpErrorFollowUpTest` in client/transport/rest and
client/transport/jsonrpc (time-based 500 ms release, 1 test each), and `Phase3ClientGenerationTest.httpErrorBodies...` now uses one shared
transport for its three cases instead of one per case (the per-case isolation and its comment are removed).

## Commands and results (UTC; all with `-Dmaven.repo.local=/tmp/p3-t18-d6-m2`; logs in `/tmp/p3-t18-d6-logs/`)
| Time | Command (abridged) | Exit | Result |
| --- | --- | --- | --- |
| 11:41-11:44 | `-pl http-client -am -DskipTests install` (2nd attempt; the 1st was killed with its shell, no result) | 0 | built |
| 11:44:44 | baseline repro (`D6Repro 4000 100000 CANCEL_AFTER_SIGNAL`, base classes) `baseline-run1.log` | 0 | 4000 iter, first 0, **second 1** (`second#2593: fixed content-length: 188, bytes received: 0`) |
| 11:45:55 | `-o ... -Dtest=JdkA2AHttpClientConnectionReuseTest test` | 1 | offline mode lacks surefire; not a test result |
| 11:46:04 / 11:46:37 / 11:47:33 | reuse test on base code (`red-reuse*.log`; last one with the fix stashed) | 1 | 16 run, **15 failures**, 0 skipped (RED, expected); the 16th is a control |
| 11:47:22 | reuse test with fix (`green-reuse1.log`) | 0 | 16/0/0/0 |
| 11:47:50 | `-pl http-client test` (`green-http-client-module.log`) | 0 | 204/0/0/0 |
| 11:48:02-11:51:23 | repro on fixed classes, 2 x `D6Repro 6000 100000 CANCEL_AFTER_SIGNAL` (`fixed-run1.log`) | 0 | 1155 + 1159 iterations, 0 failures (4628 requests). Slow: reused connections (~85 ms/iteration, likely delayed ACK), unlike the base where most iterations used fresh connections. **Underpowered; not a proof.** |
| 11:53-11:55 | REST / JSON-RPC consumer test, fix vs base (`rest-followup-{green,red}.log`, `jsonrpc-followup-{green,red}.log`) | 0 / 1 | green 1/0/0/0 each; red 1 failure each, with the I/O signature above |
| 11:56 | `-pl http-client,client/transport/spi,client/transport/jsonrpc,client/transport/rest,client/base -am test` (`clients-test.log`) | 0 | BUILD SUCCESS; this run started **before** the mid-stream test below was added. Module counts include http-client 204, one module with 3 skipped (pre-existing, to be itemised in the final run) |

### Local mid-stream cancellation: baseline comparison and the failed run (kept visible)
I added `cancelMidStreamStillClosesTheOpenConnectionAndALaterRequestSucceeds`, first also asserting that the error callback count stays 0
after a local `cancel()`. Sequence:
1. 11:57 `-pl http-client test` **with the fix**: `JdkA2AHttpClientConnectionReuseTest` 17 run, **1 failure**
   (`a local cancel is not an error ==> expected: <0> but was: <1>`), module exit 1 (`green-http-client-module2.log`). **This failed run stands.**
2. Same single test on the **base** code (fix stashed, `midstream-base.log`): 1 run, 0 failures (a single run).
3. Same single test with the fix, 4 further runs (`midstream-fixed-1..4.log`): all passed.
Reading, stated cautiously: after a local cancel the JDK may deliver an `IOException("Request cancelled")` to the body subscriber, and
whether the `errorConsumer` observes it before the assertion is timing-dependent. One failure out of five fixed runs against one passing
base run does **not** show a behavioural regression, but it does **not** exclude one either: the base was sampled once. The assertion was
removed as flaky (the test keeps: call completes as cancelled, peer observes the closed connection, a later request succeeds), so the
callback behaviour after a local cancel is **not covered by a test and not rigorously compared**. Transports are unaffected by either
outcome because the first terminal signal wins (`TransportObservation.finish`, `AbstractSSEEventListener.signalTerminal`). Reviewers should
decide whether a many-run base-vs-fix comparison is required. The final run of the module is still to be recorded below.

## Remaining work (in order)
1. Wait for `fixed-run2.log` (repro, 3 modes on the fixed build) and record it.
2. Optional bounded base-vs-fix comparison of the local-cancel error callback count (N runs each).
3. Final verification on the final tree: `-pl http-client,client/transport/spi,client/transport/jsonrpc,client/transport/rest,client/base -am test`, then
   `-pl tests/multiversion/rest,tests/multiversion/jsonrpc -am verify` if time permits (bounded 20 min); record counts/skips.
4. Commit (code + tests; then records) with conventional messages; no issue reference.
5. Fresh interactive Bob review in a new named tmux session (brief in `reviews/P3-T18-D6-brief.md`), targeted re-review of any correction,
   fresh full review of the final candidate. Not accepted until a non-empty review with no blocking finding.
6. Handoff `handoffs/P3-T18-D6.md` final disposition; coordinator imports only after independent acceptance.

## Reviews
- **Review 1 (fresh full review): tmux session `p3-t18-d6-review-1`**, started 2026-11-27T12:00Z in `/tmp/p3-t18-d6-review-1`, interactive Bob, candidate `5fd3ac2a` (HEAD: code `b9e1e2a4`, records `4920004b`, brief `5fd3ac2a`), brief `reviews/P3-T18-D6-brief.md`. Expected output `reviews/P3-T18-D6-p3-t18-d6-review-1.md`. Not yet complete; its command approvals are given interactively by the implementer for read-only/build commands only.

---

# Update after independent review 1 (2026-11-27T12:22Z; same deadline 13:41:06Z)

Review: [`reviews/P3-T18-D6-p3-t18-d6-review-1.md`](reviews/P3-T18-D6-p3-t18-d6-review-1.md), tmux `p3-t18-d6-review-1`, candidate `5fd3ac2a`
(code `b9e1e2a4`), verdict **ACCEPTED**, no blocking finding, six non-blocking findings. The reviewer used its own worktrees and Maven repo, and did not edit
the implementer's tree. Reviewer model: requested IBM Bob configured model, observed ID unavailable. **No test or production code was changed in
response to the review**, so no targeted re-review or second full review was run; the reviewed code is the final code (`b9e1e2a4`).

## Reproducer on the fixed build, second run (`/tmp/p3-t18-d6-logs/fixed-run2.log`, 11:58:15-12:02:46Z, exit 0)
`D6Repro` on the fixed classes: CANCEL_AFTER_SIGNAL 1750 iterations, 0 first and 0 second failures; NO_CANCEL 691, 0/0; CANCEL_BEFORE_SIGNAL 686, 0/0.
Together with run 1 (1155 + 1159), the fixed build shows 0 failures in 4064 CANCEL_AFTER_SIGNAL iterations. This is a consistency check, not proof: the base rate on this
instance was 1 failure in 8000 requests, so this sample is small and slow (connection reuse, about 85 ms per iteration).

## N1 corrected: the earlier local mid-stream explanation was wrong
**Superseded:** my "Reading, stated cautiously" paragraph above attributed the one failed fixed run (`expected 0 but was 1`) to a timing-dependent late delivery of the
JDK's "Request cancelled" error after `cancel()`. Review 1's harness (`/tmp/p3-t18-d6-review-src/mid/`, own base and fix classes) contradicts that:
- cancel 20 ms after the peer opened the stream, 520 runs each: **base 520/520 and fix 520/520** had exactly one error callback (`IOException: Request cancelled`),
  always delivered **synchronously inside `cancel()`**, `completion().isCancelled()` always true, no `completeRunnable`, no failure of a later request on the same client;
- cancel immediately after the peer opened, no delay, 500 runs each: base 442 no callback / 58 callback; fix 452 / 48 (same distribution).
Accurate reading: the mid-stream test waits for the **peer** to open the stream (`streamOpened`), not for the **client** to have received the response, so the cancel can
precede the response headers. A cancel before the headers goes through the suppressed `CancellationException` path (no callback); after them, the synchronous
`IOException` callback. That explains the single failed fixed run and the removed assertion. **No behavioural difference between base and fix was found** in
1020 comparison runs, and the original failed run and the one-sample base run above remain in the record unchanged. Retained limit (N1): the current
`cancelMidStreamStillClosesTheOpenConnectionAndALaterRequestSucceeds` can still cancel before the client has the headers, so it does not always exercise the live-stream
branch (flag false, `source.cancel(true)`); the held-open REST and JSON-RPC suites (`cancellingAHeldOpenObservationClosesItWithoutAnotherRequest`) and the reviewer's harness cover it. Not
changed (a latch on the client event consumer would fix it; the developer may request it).

## Verification recorded by the reviewer (not rerun by me; unchanged code, per the instruction not to rerun unchanged broad checks)
- Reuse test on base `http-client/src/main`, 3 runs (12:08:00, 12:20:02, 12:20:08): exit 1, 17 run, **15 failures**, 0 skipped each; with the fix 5 runs, exit 0, 17/0/0/0.
  (My earlier "15/16" counted before the 17th test existed; correct statement: 15 of 17 fail on the base, the 2 non-parameterized tests are controls.)
- Consumer tests on base: REST 1 failure, JSON-RPC 1 failure; green with the fix.
- `-pl http-client,client/transport/spi,client/transport/jsonrpc,client/transport/rest,client/base -am test` (12:04-12:09Z): exit 0; http-client 205/0/0/0, JSON-RPC 99, REST 99, client base 219, http-client-vertx 91 with **3 skips** (Vert.x `Assumption failed: Implementation does not support SSEParserConfig`).
- `-pl tests/multiversion/rest,tests/multiversion/jsonrpc -am verify` (12:09:28-12:19:02Z, 39 modules): exit 0; multiversion-rest 172/0/0/18, multiversion-jsonrpc 165/0/0/0, reference rest 309/0/0/27, compat03 reference rest 200/0/0/27, transport/jsonrpc 80/0/0/1 (`@Disabled`). All skips pre-existing, none in a changed or new test.
- My own runs: the module runs recorded in the table above (http-client 204 before the 17th test; the 11:56 reactor run predates the mid-stream test) were **not repeated** on the final tree by me; the reviewer's runs are the evidence for the final code.

## Retained limits N1-N6 and "not verified" (all kept)
- **N1** mid-stream test may cancel before the headers (above); explanation corrected.
- **N2** no test covers the 401/403 path (flag deliberately unset, cancel still releases the open exchange) or the oversize-error path; those decisions rest on reading only.
- **N3** the residual cross-thread window (D2), JDK 17.0.20.1-only source reading, and **HTTP/2 and TLS not tested and not analysed in the records** (the reviewer reasoned HTTP/2 neutral by reading; the test servers are HTTP/1.1 cleartext only). **Unverified.**
- **N4** consumer tests use a 500 ms time margin (can only false-pass on the base, never fail the fixed code); the REST consumer test calls `selected.close()` outside a `finally`/`@AfterEach` and would leak a transport if an assertion fails.
- **N5** `Phase3ClientGenerationTest.httpErrorBodies...` with a shared transport is probabilistic (about 1 in 8000 requests); the deterministic reuse test is the proof.
- **N6** the checkpoint wording "uncommitted / IN PROGRESS / no review" is superseded by this section and the handoff; "15/16" is corrected above.
- Not verified by anyone: HTTP/2 or TLS behaviour; any JDK other than 17.0.20.1; JDK debug tracing of the interleaving; Vert.x and Android analogues; the original random failure rate with the fix at scale; a loop of `Phase3ClientGenerationTest`; a cancel from another thread inside the pool-return window; the 401/403 and oversize paths beyond reading.

## Reviews (updated)
- `p3-t18-d6-review-1`: fresh full review of `5fd3ac2a`, 12:00-~12:25Z, **ACCEPTED**, 6 non-blocking findings. No correction made, therefore no targeted re-review or second full review is outstanding.
