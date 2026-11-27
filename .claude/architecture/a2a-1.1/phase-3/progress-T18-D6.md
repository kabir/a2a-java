# P3-T18-D6 progress: shared HTTP transport follow-up (JDK client race after an SSE HTTP error)

Status: **CHECKPOINT, not accepted.** Implementation and tests are written and locally green; the code is **not yet committed**,
no independent review has run, and the final full verification is still to be repeated on the final tree.

## Identity, time and model
- Base `26799fe724633b205a2d4a4f5f8c96114b47e31b`, branch `work/p3-t18-d6`. T19 not touched, T20 not started, no push/PR.
- **Start 2026-11-27T11:41:06Z. Deadline 2026-11-27T13:41:06Z** (two-hour backstop, no extension). A continuation keeps this deadline;
  a fresh session does not renew it. Checkpoint written 2026-11-27T11:59Z.
- Model: requested IBM Bob configured model. Observed model ID unavailable (no telemetry). No Sol/Terra/Luna claim; Astra not used.
- Private repo `/tmp/p3-t18-d6-m2` (empty at start, populated by the first build); logs `/tmp/p3-t18-d6-logs/`.
- tmux: session `p3-t18-d6` is the user's implementation session. Review sessions: none started yet (see "Reviews").

## What is demonstrated and what is not
- **Demonstrated (deterministic):** `JdkA2AHttpClientConnectionReuseTest` forces the interleaving: the terminal callback of call 1
  starts a follow-up on the same shared client, waits until the peer holds it **on the same TCP connection** (same client port is
  asserted), then cancels call 1. On the base this fails 15/15 variants (first call = GET/POST status-aware error fixed-length or
  chunked, or SSE completion; follow-up = unary POST, status-aware GET, status-aware POST) with the original signature
  `IOException: fixed content-length: 188, bytes received: 0` (also `...: 11, bytes received: 0` and
  `HTTP/1.1 header parser received no bytes`; GET follow-ups are silently retried by the JDK when no bytes were received, so the test
  also asserts the follow-up reaches the peer exactly once). The same test passes 16/16 with the fix. The REST and JSON-RPC consumer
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
