# P3-T18-D6 independent review 1 (session `p3-t18-d6-review-1`)

Reviewer model: requested IBM Bob configured model; observed model ID: unavailable. No Astra, no subagents, no headless Bob.
Candidate: branch `work/p3-t18-d6`, HEAD `5fd3ac2a` (code `b9e1e2a4`, records `4920004b`, brief `5fd3ac2a`), base `26799fe7`.
Time: 2026-11-27T12:00Z to about 12:25Z (inside the shared 13:41:06Z deadline). Java 17.0.20.1 (Temurin). Own worktrees
`/tmp/p3-t18-d6-review-wt` (candidate) and `/tmp/p3-t18-d6-review-base-wt` (candidate with only `http-client/src/main` reverted to `26799fe7`),
own Maven repo `/tmp/p3-t18-d6-review-m2`, logs `/tmp/p3-t18-d6-review-logs/`, scratch harness `/tmp/p3-t18-d6-review-src/mid/`.
The implementer's tree was not edited. No production or test code was edited by me.

## Verdict: ACCEPTED (no Blocking finding; 6 Non-blocking findings)

## Diff scope
`git diff 26799fe7 b9e1e2a4 --stat`: 5 files only: `JdkA2AHttpClient.java` (37 lines changed), new `JdkA2AHttpClientConnectionReuseTest`, new
`Phase3HttpErrorFollowUpTest` (REST, JSON-RPC), `Phase3ClientGenerationTest` (REST). `4920004b` adds records only. No scope creep; `AbstractSSEEventListener`,
transports, Vert.x and Android are untouched.

## Q1. Is the fix correct and minimal? (read `JdkA2AHttpClient.asyncRequestCancellable` and the JDK 17 `src.zip`)
Yes. `responseBodyTerminated` is set in (a) outer `subscriber.onError/onComplete`, which is the end of both the `fromLineSubscriber` body and
`BoundedLineBodySubscriber` (SSE) body, and (b) `boundedStatusErrorBodySubscriber.onComplete/onError`, in each case before any consumer runs.
`cancel()` still cancels `completion` first, then skips only `source.cancel(true)` if the flag is set. Path by path:
- **401/403**: the refactor routes the body-never-read path through a new `notifyError` (same CAS and `isCancellation` check as before) instead of
  `subscriber.onError`, so the flag is deliberately *not* set; the exchange stays open until cancelled and the cancel still runs. Correct, and this is the
  subtle part of the change. Zero-length 401 body: the JDK runs `onFinished` only after `onSubscribe` returns (ResponseContent l.567), so a synchronous
  signal-then-cancel still closes before pool return (unchanged behaviour).
- **Oversize error body**: flag not set, cancel still runs. In the fixed-length parser the last `pusher.onNext` precedes `onFinished.run()`
  (ResponseContent ~l.620-631), so the consumer (and its follow-up) runs before the connection reaches the pool; a synchronous cancel is safe. Unchanged. Not tested.
- **`fromLineSubscriber` path**: `LineSubscriberAdapter.onComplete` runs `downstream.signalComplete()` (asynchronous scheduling) then `cf.complete(...)`; the body future
  can finish before our `onComplete` runs, so the exchange is either finished or the flag is set before the consumer. The adapter can also call our `onError`
  while the HTTP body is still live (downstream/decoder failure, l.405-410/448-452), which sets the flag; there the adapter first does
  `upstreamSubscription.cancel()` (l.452) and completes `cf` exceptionally, so no live connection is left uncancelled. Only reachable if our `onNext` throws; it only appends to a `StringBuilder`.
- **SSE path (`BoundedLineBodySubscriber`)**: `lineSubscriber.onError` is only called from the body `onError`, `onComplete` calls `lineSubscriber.onComplete()` then `result.complete(null)`.
  If a consumer throws inside `onComplete`, the JDK parser's catch calls `pusher.onError` -> `result.completeExceptionally`, so `source` still completes
  (reasoned from `ResponseContent`/`Http1Response`, not instrumented). I found no path where the flag is set, the exchange is not finishing and no later cleanup exists.
- **HTTP/2**: not exercised (the JDK `HttpServer` is HTTP/1.1 only, and there is no TLS/h2c fixture). By reading, an HTTP/2 stream is not pooled per connection, so skipping the
  late cancel of a finished stream is neutral. Not verified.
- Residual window (cancel from another thread between `onFinished` and our terminal callback) is documented honestly as D2 in the decisions. Agreed: it cannot be closed from this layer.
JDK claims verified against `src.zip` (17.0.20.1): `ResponseContent` `onFinished.run()` precedes `pusher.onComplete()` at l.218-219, 536-537, 567-568, 630-631;
`Exchange.readBodyAsync` calls `exchImpl.completed()` in `.whenComplete` of the body future (l.217); `Http1Exchange.cancelImpl` returns early only if both `requestAction.finished()`
and `response.finished()` and otherwise ends in `connection.close()` (l.529, 589); `Http1Response.finished` is set by `completed()` (l.228). `MultiExchange.cancel(true)` forwards to `exchange.cancel()` (l.275-293). The records' source claims are accurate.

## Q2. Typed errors, callback order, `completion()`, live-stream cancel
Preserved. The error callback still fires before the cancel (the reuse test asserts typed `A2AClientHTTPError` 404/409 with the body, exactly one terminal callback, and the follow-up typed 409 intact).
`completion.cancel(true)` is still first, so `completion` may report cancelled after a terminal callback, exactly as on the base. Live-stream cancel: flag false, `source.cancel(true)` is called;
my harness (below) shows the JDK delivering a synchronous `IOException("Request cancelled")` to the error consumer on both base and fix, the later request on the same client succeeds, and the existing
REST/JSON-RPC held-open suites are green. `AsyncSSECall.cancel` users: `RestTransport`, `JSONRPCTransport` and the call object only; Vert.x/Android have their own `AsyncSSECall` and are unaffected by the flag.

## Q3. Accuracy of "demonstrated / supported by source / not shown"
Accurate. Reproduced: base RED, fix GREEN (Q4). "Supported by source" claims check out against `src.zip` (Q1). "Not shown" is correctly stated (original random failures not proven to be
only this interleaving; reproducer is underpowered; Vert.x/Android and non-17 JDKs unexamined; I also read only JDK 17). Note: handoff/progress still read "uncommitted / IN PROGRESS"; see N6.

## Q4. Do the tests reliably exercise the race?
Commands (all with `-Dmaven.repo.local=/tmp/p3-t18-d6-review-m2 -B -q -pl http-client -am -Dtest=JdkA2AHttpClientConnectionReuseTest -Dsurefire.failIfNoSpecifiedTests=false test`):
| UTC | Tree | Result |
| --- | --- | --- |
| 12:08:00 | base `http-client/src/main` (reverted in my 2nd worktree) | exit 1, 17 run, **15 failures**, 0 skipped. Signatures `fixed content-length: 188/11, bytes received: 0`, `ClosedChannelException`, and one `follow-up must be sent exactly once ==> expected 1 but was 2` (JDK silent GET retry) |
| 12:20:02, 12:20:08 | base again x2 | exit 1, 17 run, 15 failures each |
| 12:19:28-12:19:55 | fix x5 | exit 0 each, 17 run, 0 failures, 0 skipped |
Failing on base: all 15 parameterized variants (5 first-call kinds x 3 follow-ups); the 2 non-parameterized tests are controls that pass on both (not discriminating by design; they guard "second cancel, no second callback" and live-stream cancel).
Consumer tests on base (12:20:10): REST `Phase3HttpErrorFollowUpTest` exit 1, 1 failure (`typed mismatch replaced by: A2AClientException: Failed to send input: java.io.IOException: fixed ...`); JSON-RPC exit 1, 1 failure (`no A2AClientHTTPError in A2AClientException: Failed to get task: java.io.IOException`). Both green with the fix.
Preconditions are asserted, not assumed: `followUpArrivedBeforeCancel` (peer holds the follow-up before the cancel), same client port (`sameFollowUpConnection`), exactly one follow-up request, exactly one terminal callback. No sleeps in the strict test.
Consumer tests use a 500 ms time margin; a stall longer than that can only turn a base failure into a false pass, never fail the fixed code (agreed with D3). Restoring the shared transport in `Phase3ClientGenerationTest.httpErrorBodies...` is appropriate (the per-case transport was masking the defect), but that single test remains probabilistic and is not the proof; the deterministic test is.

## Q5. Local mid-stream cancel record: honest, and the many-run comparison I performed
The record is honest (the failed run stands, the assertion removal is disclosed, the base was admittedly sampled once). The *explanation* in `progress-T18-D6.md` is not quite right, though.
Harness `/tmp/p3-t18-d6-review-src/mid/MidStream*.java` (JDK client, SSE peer held open, status-aware GET, `cancel()`, count error callbacks, then a later POST on the same client), base classes vs fix classes:
- cancel 20 ms after the peer opened the stream, 520 runs each (20 + 250 + 250): **base 520/520 and fix 520/520 had exactly one error callback** (`IOException: Request cancelled`), always delivered *synchronously inside `cancel()`* (`errorArrivedAfterCancelReturned=0`), `completion().isCancelled()` always true, `completeRunnable` 0, later request failures 0.
- cancel immediately after the peer opened (no sleep), 500 runs each: base 442 no-callback / 58 callback; fix 452 / 48. Same distribution (a cancel before the client has the response headers goes through the suppressed `CancellationException` path; after, the synchronous `IOException`).
Conclusion: no behavioural difference between base and fix; the earlier flaky `expected 0 but was 1` came from the test cancelling possibly before the client received the headers (it waits for the peer's `streamOpened`, not for the client), not from a timing delivery after cancel. No further comparison is needed. See N1.

## Q6. Required runs
- 12:04-12:09Z (my log `clients-test.log`, exit 0 BUILD SUCCESS): `-pl http-client,client/transport/spi,client/transport/jsonrpc,client/transport/rest,client/base -am test`. Counts: common 19, spec 171, jsonrpc-common 114, spec-grpc 186, **http-client 205/0/0/0** (reuse test 17/0/0/0), http-client-vertx 91/0/0/**3 skipped**, client SPI 48, **JSON-RPC 99/0/0/0** (follow-up 1/0/0/0, generation 7), gRPC 76, **REST 99/0/0/0** (follow-up 1/0/0/0, generation 13), client base 219.
- 12:09:28-12:19:02Z (`multiversion-verify.log`, exit 0 BUILD SUCCESS, 39 modules): `-pl tests/multiversion/rest,tests/multiversion/jsonrpc -am verify`. Highlights: http-client 205, core 1048, transport/jsonrpc 80/0/0/1, reference jsonrpc 249, reference rest 309/0/0/27, compat03 reference rest 200/0/0/27, multiversion-jsonrpc 165/0/0/0, multiversion-rest 172/0/0/18, all others 0 failures/errors.
- Every skip, by reason (read from the surefire XML): Vert.x 3 = `Assumption failed: Implementation does not support SSEParserConfig` (`VertxA2AHttpClientSSETest`, abstract base test); `JSONRPCHandlerTest.testDefaultRequestHandlerWithCustomComponents` = `@Disabled` (1); reference REST 27, compat03 reference REST 27 and multiversion REST 18 = `Assumption failed: JSONRPC-specific test`. All are pre-existing, outside the changed code, and none is in a changed or new test (reuse 17/0 skipped, follow-up tests 1/0 skipped each). None is a required skip for this change.

## Findings
- **N1 (Non-blocking)** `cancelMidStreamStillClosesTheOpenConnection...` waits for the peer to open the stream, not for the client to have received it, so the cancel may precede the response headers and the live-stream path (flag false -> `source.cancel`) may not always be exercised; its comment/records attribute the earlier flake to a delivery-after-cancel race, which my harness contradicts. Suggest a latch on the client event consumer and a corrected sentence in `progress-T18-D6.md`.
- **N2 (Non-blocking)** No test covers the 401/403 path (flag deliberately unset, cancel still required to release the open exchange) or the oversize-error-body path. The change's most delicate decision (not setting the flag there) therefore rests on reading only. A hung-call/connection-closed assertion would pin it.
- **N3 (Non-blocking)** D2 residual window and JDK-17-only source reading are disclosed correctly; HTTP/2 was neither tested nor analysed in the records (I only reasoned it neutral).
- **N4 (Non-blocking)** REST/JSON-RPC consumer tests are time-based (500 ms); they can only false-pass. The REST consumer test calls `selected.close()` outside a `finally`/`@AfterEach`, leaking a transport if an assertion fails.
- **N5 (Non-blocking)** `Phase3ClientGenerationTest.httpErrorBodies...` is again only probabilistic (about 1 in 8000 requests per the records); the records already say so.
- **N6 (Non-blocking)** `handoffs/P3-T18-D6.md` and `progress-T18-D6.md` still describe the work as uncommitted / no review; they should be updated with the final disposition and this review before import. The wording "15/16 ... 16th a control" is consistent with 15 variants + 2 controls = 17 but is easy to misread.

## Not verified
HTTP/2 or TLS behaviour; any JDK other than 17.0.20.1; JDK-level debug tracing of the interleaving (my confidence rests on the forced test plus source reading); Vert.x and Android analogues; the original random ~1/8000 failure rate with the fix (not re-run); a repeated `Phase3ClientGenerationTest` loop; a cancel from another thread inside the pool-return window (D2); 401/403 and oversize paths beyond reading (N2).
