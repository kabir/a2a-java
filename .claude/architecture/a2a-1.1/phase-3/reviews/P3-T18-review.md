# P3-T18 independent review (REST production end-to-end mutation slice)

- Candidate: `f49893186` on `work/p3-t18` (base `827102e1f`), reviewed with `git diff 827102e1f..f49893186`.
- Reviewer: independent session, fresh context. Model identifier is not available to me; no telemetry is claimed and Astra
  was not used. No production or test code was edited; this file is the only write. No commit, push or other task.
- Governing text: AGENTS.md; implementation-plan.md T17 shared contract (~1129-1167) and T18 acceptance (1182-1214);
  decisions-T18.md D1-D6; progress-T18.md.

## Verdict: ACCEPT WITH NON-BLOCKING

No blocking finding. The handler guard split, the REST client refactor and the in-stream error discrimination are
correct and conservative. The REST fixture runs all 22 unchanged shared scenarios against the real reference server and
adds meaningful controlled-peer and public-client evidence. Seven non-blocking findings follow; two are worth a
conscious developer decision (N1, N3).

## Findings

1. **NON-BLOCKING: `StreamError` vs HTTP-envelope discrimination is heuristic, but no known loss.**
   `SSEEventListener.java:85-89,105-122`. A frame is treated as an HTTP error envelope when `error.details` exists or
   `error.code` is a JSON number. A legitimate `StreamError` (string `code`, no `details`; proto
   `a2a.proto:978-993` has no `details`) is unaffected, and `Phase2PublicClientTest.oneOneStreamInputFailsMalformedKnownFrameAndKeepsStreamErrorAsLocalRejection`
   (unchanged, string code `ABORTED`) still passes. A `StreamError`-shaped object that carries an unknown `details`
   field was already `Malformed` before (strict `JsonFormat` merge in `StreamDecoder.mergeJson`), and is now a typed or
   generic HTTP-error failure; both fail, so no frame is lost or turned into a fabricated event. Unknown top-level
   variants never contain an `error` key and still reach `StreamDecoder` (`Ignored`). Residual: the check parses each
   frame's JSON twice (`JsonParser.parseString` here, again in `decodeJson`). Acceptable. I did not verify how protobuf
   JSON handles a numeric `StreamError.code`; a server can never legitimately emit one because the field is a string.
2. **NON-BLOCKING: the in-stream envelope maps with status 500, discarding the envelope's own `code`.**
   `SSEEventListener.java:87` calls `RestErrorMapper.mapRestError(payload, 500)`. For a typed `details.reason` the result
   is correct (typed error wins, which is what the real-server streaming tests assert). For an in-stream envelope with
   no usable `reason` (status-only), the resulting `A2AClientHTTPError` reports 500 rather than the envelope's 409/etc.
   The legacy reader does the same, so it is consistent, and it does not invent a typed mismatch (the 409 rule holds).
   Optional: pass the envelope's numeric `code` when present.
3. **NON-BLOCKING: D6 is a hidden intermittent, not a diagnosed one.**
   `Phase3ClientGenerationTest.java:212-237`. The one-transport-per-case change only avoids reuse of a pooled connection
   after the client cancelled an HTTP error response (`fixed content-length: 188, bytes received: 0`). It was observed once
   in a full `-am verify` and is recorded in decisions-T18.md, which is the honest handling. The residual is real: a
   production client that issues a second request on the same `JdkA2AHttpClient` right after cancelling an SSE call whose
   response was an HTTP error could hit the same race. I did not reproduce it (one run each in this review: 12/12 of
   `Phase3ClientGenerationTest`, 22/22 of `Phase3RestMutationTest`; one run is not evidence of absence), and it is not in
   the plan's scope. Suggest keeping it on the open-risk list for T20/final review.
4. **NON-BLOCKING: finite filtered-demand hook bypasses `RestHandler` and the HTTP edge.**
   `Phase3RestMutationTest.java:128-139`. For 1.0 the hook re-creates the `RestHandler.subscribeToTask` projection
   (`VersionedOutputProjector.projectStream(requestHandler.onSubscribeToTask(..))`) instead of calling the handler, and
   for 0.3 subscribes to `Convert_v0_3_To10RequestHandler.onResubscribeToTask`. The class comment justifies this (the
   edge subscribes with unbounded demand), and the identical approach was accepted for T17, so this matches the frozen
   fixture contract. Consequence: REST "finite filtered SSE demand" is proven at the shared-core publisher level, not
   through `RestHandler`'s `HTTPRestStreamingResponse` or the Vert.x route. If `RestHandler` ever changed its 1.0
   projection, this scenario would not notice. The 1.0/0.3 co-writer scenarios themselves do go over real HTTP.
5. **NON-BLOCKING: int64 evidence is small-value only.**
   `Phase3RestPublicClientTest.java:127-143` asserts the guard travels as the string `"3"`; `Phase3ClientGenerationTest`
   uses generations 0-3; `RestHandlerTest` uses `"0"`. No REST test uses a value beyond 2^53 (a value that would be
   corrupted by a JSON-number path). The string encoding comes from protobuf-JSON by construction, so the risk is low.
6. **NON-BLOCKING: style nits in new test code.**
   `Phase3ClientGenerationTest.java:37` imports `A2AClientException` and never uses it (unused import; project rule).
   `RestHandlerTest.java:90,129-136` use fully qualified `java.util.concurrent.CopyOnWriteArrayList` and
   `org.a2aproject.sdk.spec.SendInputParams` instead of imports. `RestHandlerTest.java:236-242` accepts either
   `"UNSUPPORTED_OPERATION"` or `"Unsupported"` for selected 1.0, which is looser than the 1.1 assertions (the 1.0 get/list
   assertions are exact). Pre-existing import-order and unused-import problems in `RestTransport.java`,
   `SSEEventListener.java` and `RestHandlerTest.java` were not introduced by this commit and are not counted. The commit also
   moves the `internalError` Javadoc back onto its method (`RestHandler.java:1006-1017`), which was a misplaced comment; harmless
   but outside the strict minimal-change scope.
7. **NON-BLOCKING: D1 is slightly stricter than JSON-RPC and has a negligible error-order change.**
   `RestHandler.java:983-998`. REST rejects `timelineLength` whenever `!supportsPhase2Output()` (1.0 and 0.3), JSON-RPC only
   for 1.0 (`JSONRPCHandler.java:965-971`). For 1.0 behaviour is unchanged, and `RestHandlerTest.selected10...` pins it. For
   get, a request with both `timelineLength` and a negative `currentGeneration` on 1.0 now returns UNSUPPORTED_OPERATION
   instead of INVALID_PARAMS; however the parser at `RestHandler.java:579-587` already rejects a negative value earlier, so
   the branch is unreachable from HTTP. No action needed beyond the D1 note.

## What I verified

**Handler guards (`RestHandler.java`).**
- Removed: the unary `rejectUnsupportedInputOptions`, the streaming `rejectUnsupportedStreamingInput` (artifact updates
  and advanced configuration) and the list/get timeline rejection for selected 1.1. Both send paths now call only
  `rejectDeliveryVersion(params.configuration())` (lines 257, 345), which rejects only
  `taskPushNotificationConfig.protocolVersion`.
- Retained: delivery version on send, stream and `createTaskPushNotificationConfig` (line 450); `currentGeneration`
  long-poll on get (lines 990-998, still `UnsupportedOperationError`); cursor on subscribe (lines 515-517); selected-1.0
  rejection of artifacts, `ifGenerationMatch`, `timelineLength` and delivery version via `rejectVersion10AdvancedInput`
  (lines 264-266, 358-360, unchanged); 0.3-era timeline rejection on get/list.
- `RestHandlerTest` pins each retained guard (`selected11DeliveryVersionLongPollAndCursorStayRejectedBeforeCustomHandler`,
  `selected10AdvancedInputAndTimelineLengthStayRejectedBeforeCustomHandler`) and checks that guarded/artifact-only/timeline
  inputs reach `onSendInput`/`onSendInputStream`/`onGetTask`/`onListTasks` with the parsed values unchanged (artifact id,
  `ifGenerationMatch==0L`, `timelineLength==5`); the legacy-only handler tests keep a core-level rejection. Not vacuous
  (red evidence in progress-T18.md matches the old-code failures).

**Client refactor.**
- `RestTransport.observe` (278-299): 1.1 only, cursor rejected before any request, interceptors applied once, an
  interceptor failure becomes a failed observation before I/O; `startSubscription` (845-890) is the former body of
  `subscribeToTaskOneOne` with the options parameterised. Terminal and frame semantics of `TransportObservation` are
  unchanged: a late subscriber still receives buffered frames and the terminal end (`TransportObservation.subscribe`
  then `drain`), so attaching the callback subscriber after the start attempt (D4) loses nothing. D4's side effect (a start
  failure now reaches `errorConsumer`) is real and correctly recorded.
- 1.0 callback subscription and `postAsyncSSE` paths are not touched.

**HTTP 409 rule.** `RestErrorMapper` is unchanged and keys typed errors only on `details[0].reason`. Controlled tests
(`Phase3ClientGenerationTest.httpErrorBodies...`, `unarySendMapsHttp409ByProtocolDetailOnlyAndNeverRetries`,
`streamInputMapsAnHttp409Body...`) assert typed `TaskGenerationMismatchError` with details and `A2AClientHTTPError(409)`
without, with exactly one request per call.

**Fixture coverage against the plan bullets (all through public production `Client` and the real reference REST server unless noted).**
Race with ingress counted (unary and streaming, `drainIngress`), existing-task message+artifacts and artifact-only,
no-partial-mutation (7 rejection kinds plus tenant, plus raw malformed final element 422/INVALID_PARAMS with the stored
tasks, push configs and context lists unchanged), direct Message (no task/config/publication/replication/queue, with
non-vacuous task-bearing contrast), 1.0 and 0.3 writers with a 1.1 subscriber, old-observer finite demand (see finding 4),
terminal full proposal and inline config ordering, metadata-only status message count, lost publication on a
subscription and on a streaming send (typed `InternalError` "GetTask", closed under the bound, child queue released,
explicit GetTask is the single request and leaves the store unchanged), zero/equal taint through unary, streaming and
no-cursor subscribe followed by guarded `sendInput`, `sendInputObserved` and `sendMessage` with zero extra I/O and the
unguarded input still sent, strictly increasing control, unknown stream and timeline variants (view INCOMPLETE,
cancellation detaches only the observer, no task cancel request), malformed known generation and error bodies fail with
attribution, selected-1.0 advanced inputs rejected locally with no request, cleanup (`AfterEach` deletes tasks and closes
clients, child-queue counts asserted). I found no vacuous or weakened assertion; the shared `Phase3MutationScenarios`,
`Phase3CapabilityScenarios`, `TestUtilsBean` and every other T17 file are unchanged by this commit (diff stat), so the
frozen helper contract is intact. `Phase3RestNoUserArtifactsTest` covers the no-capability card (4 tests).

**Scope and rules.** Only `decisions-T18.md` and `progress-T18.md` among docs are changed; no shared status file
(`task-list.md`, `implementation-progress.md`, `bob-progress.md`, `codex-progress.md`) is edited; no HTTP live-exchange
code; no star imports; no new unused import in production code (one in a test, finding 6); new imports in
`RestTransport` and `RestHandler` are in sorted position.

**Commands I ran** (private repo `-Dmaven.repo.local=/tmp/p3-t18-review-m2`, logs `/tmp/p3-t18-review-*.log`, no root
`test.log`):
- Plan check 1: `mvn -B -ntp -pl transport/rest,client/transport/rest -am -Dtest=RestHandlerTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test`
  -> BUILD SUCCESS: RestHandlerTest 104/0/0, REST Phase2PublicClientTest 22/0/0, REST Phase3ClientGenerationTest 12/0/0
  (plus JSON-RPC 19 and 7 pulled in by `-am`).
- Plan check 2 plus the capability class: `mvn -B -ntp -pl tests/multiversion/rest -am -Dtest=Phase3RestMutationTest,Phase3RestNoUserArtifactsTest -Dsurefire.failIfNoSpecifiedTests=false verify`
  -> BUILD SUCCESS: Phase3RestMutationTest 22/0/0 (55 s), Phase3RestNoUserArtifactsTest 4/0/0.
- Client-base matrix: `mvn -B -ntp -pl client/base -am -Dtest=Phase3RestPublicClientTest -Dsurefire.failIfNoSpecifiedTests=false test`
  -> BUILD SUCCESS: 18/0/0.
- Static checks: per-file scripted scan of changed Java files for star imports, unused imports and sorted import blocks;
  the working tree was clean (other than this review and its brief) after the runs.

**Not done:** I did not re-run the full `tests/multiversion/rest,reference/rest` verify (172 tests), the consumer
`test-compile` of the JSON-RPC and gRPC multiversion modules, or the old-code RED reverts recorded in progress-T18.md; I rely on
that evidence as recorded and on the fact that the changed production surface is limited to the three files reviewed.
