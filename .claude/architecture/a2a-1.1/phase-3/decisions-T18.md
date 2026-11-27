# P3-T18 decisions (REST production end-to-end mutation slice)

For the developer's morning review. Each entry gives the options, the choice and the reason. None weakens acceptance
or invents a protocol contract.

## D1. `timelineLength` is rejected for every non-1.1 policy on REST
- Options: (a) reject only for selected 1.0 (JSON-RPC T17 rule); (b) reject whenever `!supportsPhase2Output()`.
- Chosen: (b), in `RestHandler.rejectUnsupportedTimeline`. For 1.0 and 0.3-era policies the result is identical to (a); (b)
  is the more conservative form and keeps 1.0 behaviour unchanged. Revisit if a third policy ever needs the option.

## D2. Cross-entry public-client matrix lives in `client/base`
- Chosen: `client/base/.../Phase3RestPublicClientTest` (REST port of `Phase3JSONRPCPublicClientTest`).
- Reason: the reliability registry and `Client` live in `client/base`; plan check 1 (`-pl transport/rest,client/transport/rest`)
  does not build `client/base`, so it is run separately and recorded separately.

## D3. Fixture hooks are implemented per binding
- `Phase3RestMutationTest` implements the abstract `Phase3MutationScenarios` hooks over REST (`HTTP_JSON`, VertxA2AHttpClient,
  `A2ATestRoutes.drainProtocolVersions`, `TestUtilsBean.saveTask` for the lost-publication hook, `RestHandler.subscribeToTask`
  projection and `convert03.onResubscribeToTask` for finite-demand observers). No production fault hook was added.
- Raw malformed final artifact element: POST `/message:send` with `A2A-Version: 1.1`; REST has no JSON-RPC id, so the
  expected result is HTTP 422 with `details[0].reason = INVALID_PARAMS` (observed server behaviour, not 400).

## D4. `RestTransport` callback subscription now attaches after the start attempt
- `subscribeToTaskOneOne` and `observe` share `startSubscription`. Side effect: a failure to *start* the SSE call now
  reaches the callback `errorConsumer`; before it was silently dropped. Judged a defect fix; recorded because it is a
  behaviour change on an existing entry point.

## D5. In-stream HTTP error envelopes are typed errors on the selected-1.1 REST SSE reader
- Finding (first end-to-end run): the REST server reports an in-stream failure (stale guard, rejected input after the stream
  started) with the HTTP error envelope `{"error":{"code":<number>,"status",...,"details":[...]}}`. The selected-1.1 reader
  decoded it as a `StreamError` frame and failed with `Cannot find field: status in message StreamError`, so no streaming
  rejection was typed.
- Options: (a) client discriminates the envelope from a `StreamError` and maps it with `RestErrorMapper`; (b) server emits
  `StreamError` frames for in-stream failures; (c) both.
- Chosen: (a). The two never overlap (`StreamError.code` is a string and it has no `details`; the envelope has a numeric
  `code` and/or `details`). Reason: the legacy reader already treats the envelope as the REST error shape, the server shape is
  shared with 1.0/0.3 clients, and (b) would change wire output for old clients. A `StreamError` string-code frame keeps its
  existing local-rejection behaviour (Phase2 test unchanged).

## D6. One transport per HTTP-error case in the controlled-peer observe test
- Observed once in a full `-am verify`: `Phase3ClientGenerationTest.httpErrorBodies...` failed with
  `IOException: fixed content-length: 188, bytes received: 0` on the second case, which reused the same transport (connection
  pool) after the client had cancelled the previous error response. Six isolated reruns and the other runs passed.
- Chosen: a fresh transport per case (test-only change). Not diagnosed to a production cause; recorded as a residual
  intermittent risk of connection reuse after a client-cancelled error response, not fixed.

---

## Pre-import correction (2026-11-27, session started 10:18 UTC, deadline 12:18 UTC; model: configured IBM Bob, ID unavailable)

Reference: `reviews/P3-T18-import-review.md` (preserved unchanged). The D3 sentence above about
`RestHandler.subscribeToTask` projection and `convert03.onResubscribeToTask` describes the superseded hook; see D7.

## D7. Finite filtered SSE demand now runs through the real REST handlers (review B1)
- Verification of the finding: confirmed by reading. The old hook rebuilt `VersionedOutputProjector.projectStream(...)` itself and
  subscribed `convert03.onResubscribeToTask` directly, so neither `RestHandler.subscribeToTask`,
  `RestHandler_v0_3.resubscribeTask`, their own `request(1)` subscription nor `HTTPRestStreamingResponse` was exercised.
- Options: (a) real handler publisher with one-at-a-time demand; (b) real HTTP SSE read; (c) waive.
- Chosen: (a), for both versions. `Phase3RestMutationTest.observeUnderFiniteDemand` injects the production `RestHandler` and
  `RestHandler_v0_3` beans, calls `subscribeToTask(context("1.0"), "", id, null)` / `resubscribeTask(id, context("0.3"))` and
  subscribes `Phase3OldObserver<String>` to the `HTTPRestStreamingResponse` publisher (a non-200 or non-streaming response is an
  AssertionError). Each JSON frame is decoded as the older client would: `StreamDecoder.decodeJson(json, "1.0")` (strict: it
  rejects generations, artifact provenance/role and message updates on the wire) and the strict 0.3 `JsonFormat` parser with
  `ProtoUtils_v0_3.FromProto`. A frame that does not decode is recorded and an `@AfterEach` fails the test, so a decode failure
  cannot hide behind the unchanged scenario assertions.
- Why not (b): the reference SSE writer subscribes to the string publisher with unbounded demand, so a real socket would not
  apply finite demand to anything. The publisher the SSE writer subscribes to is exactly the one the observer now drives. What
  stays outside the test is SSE text framing (`SseFormatter`/`SseResponseWriter`) and the socket; the real-HTTP path for those is
  covered by the unbounded-demand scenarios of the same class. This is a limit, not a waiver.
- Unchanged: `Phase3MutationScenarios`, `Phase3OldObserver`, every scenario assertion, all production code. No stall or
  defect was found.
- Discrimination (temporary production edits, restored; logs `/tmp/p3-t18-fix-import-logs/probeA.log`, `probeB.log`):
  - probe A removed the projection in `RestHandler.createStreamingResponse`: `older10Observer...` FAILED (frames 19 not fewer
    than 18 generations); `older03` passed as expected. The old hook would not have noticed.
  - probe B removed `subscription.request(1)` after `tube.send` in `RestHandler` and `RestHandler_v0_3`: both older-observer
    tests FAILED ("observer must progress to the end", only the snapshot frame arrived).

## D6 (continued). Disposition chosen: bounded diagnosis; reproduced; handed off, not fixed in T18
- Option chosen: the recommended bounded diagnosis (option a in the review), then hand-off because the cause is in shared code.
- **Confirmed (empirical):** the failure reproduces at the `JdkA2AHttpClient` level with one shared client, without the REST
  transport. The `fixed content-length: 188, bytes received: 0` text matches the original record (188 = the length of
  `MISMATCH_BODY`, the second case; 140 = the 404 body). Repro: `evidence-T18-D6/D6Repro.java.txt` (single-file `java` program,
  classpath of `http-client`, `spec`, `common` classes), runs in `evidence-T18-D6/repro-runs.log`.
  | mode (same shared client, 404 then 409 error response, next request issued when the error callback signals) | iterations | failures |
  | --- | --- | --- |
  | error callback signals, **then** cancels the call (the `AbstractSSEEventListener.onError`/`failObservation` order) | 7300 (14 600 requests) | **7** (`fixed content-length: 140/188, bytes received: 0`) |
  | error callback cancels **before** signalling | 7300 | 0 |
  | error callback never cancels | 1601 | 0 |
  Failures are rare (about 0.05% of requests) and bounded by `new JdkA2AHttpClient()` per run. Environment: Java 17.0.20.1, 6 CPUs.
- **Supported by JDK source reading, not instrumented (hypothesis with strong support):** in JDK 17
  `ResponseContent.FixedLengthBodyParser` calls `onFinished.run()` (returns the HTTP/1.1 connection to the pool) *before*
  `pusher.onComplete()`. Our status-aware body subscriber runs `errorConsumer` inside `onComplete`, before `body.complete(null)`.
  The consumer signals the observation (waking the next request) and then cancels the call; `source.cancel(true)` reaches
  `Http1Exchange.cancelImpl`, whose early return needs `response.finished()` and that is not yet set, so it ends in
  `connection.close()`. A request that has meanwhile taken the pooled connection sees EOF. The ordering result above
  is consistent with this and was not explained by anything else I tried. I did not trace the interleaving with JDK debug logging.
- **Not a safe minimal fix in T18:** `JdkA2AHttpClient` (http-client) and `AbstractSSEEventListener` (client/transport/spi) are
  shared, pre-existing and unchanged by T18 (`git diff 827102e1f HEAD` is empty for both modules), and every transport that uses
  them is affected. Reordering to cancel before failing the observation is empirically clean in the repro but is **unverified
  as a fix**: by code reading the cancelled call's `completion` listener in `RestTransport.startSubscription` could then report
  a `CancellationException` before the typed error. No edit was made. Per the assignment this is checkpointed, not merged.
- Status: **OPEN RISK, owner T20 / owning shared-transport review**, not fixed, not weakened. The per-case transport in
  `Phase3ClientGenerationTest.httpErrorBodies...` is retained as test isolation and still only hides the symptom.
  Impact limited to a spurious I/O failure of a prompt follow-up request on the same JDK client after an HTTP-error SSE
  response; no wrong stamp, swallowed typed error or false success was observed. The Vert.x-based real-server fixtures never
  use this client. The deferred Android SSE intermittent is a distinct item and is still untouched.
