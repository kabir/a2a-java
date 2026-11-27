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
