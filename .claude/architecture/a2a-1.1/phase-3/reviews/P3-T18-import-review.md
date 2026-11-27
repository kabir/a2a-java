# P3-T18 pre-import review (targeted re-review, then fresh full review)

## Verdict: CHANGES REQUIRED

- Stage 1 (targeted affected-diff re-review of `f49893186..0c9c0ee52`): **no blocker.** The two Java edits are test-only,
  precise and not weakened.
- Stage 2 (fresh full review of `827102e1f..0c9c0ee52`): **one blocking acceptance-evidence finding (B1)** and one open
  production-path risk that needs an explicit developer decision (D6). No defect in the T18 production change was found or
  demonstrated. Stage 2 was run because Stage 1 required no fixes; it did not adopt the earlier review.

A blocking finding means the explicit T18 text "verify ... finite filtered SSE demand ... through actual REST routes" is not
yet met. It does not mean the behaviour is known to be broken. The correction is test-only unless it exposes a defect.

## Identity, state and provenance

| Item | Value |
| --- | --- |
| Repo / branch | `/home/agentuser/a2a-java`, `work/p3-t18` |
| Base | `827102e1f170d7ca5aa8d9aa8f72ee8045f4ca2e` (the accepted T17 import) |
| Previously reviewed candidate | `f498931867bee3b5a839210926e1302267a00de7` |
| **Final candidate** | `0c9c0ee527eecdf04336c5167b544b632977246f` |
| HEAD at start / end | `0c9c0ee52...` / `0c9c0ee52...` (unchanged); `git status --short` empty at start and at end |
| Model | Requested: the configured IBM Bob model. Observed ID: unavailable. No Sol, Terra, Luna or Astra claim; no nested agents, Serena or MCP. |
| Session start | 2026-11-27 10:07:55 UTC (user-confirmed). Original deadline 12:07:55 UTC. The authorized two-hour extension (to 14:07:55 UTC) was **not needed**. |
| Writes | Only this file (plus logs under `/tmp/p3-t18-import-review-logs/`). No edit to production, tests or shared status. No commit, push or other task. |
| Read | `AGENTS.md`; `acceptance.md` (run limits, A03/A05/A07/A10 and the scenario bullets); `implementation-plan.md` T17 shared contract (~1112-1180) and T18 (1182-1214); `handoffs/P3-T17.md` (accepted entry, N9 deferred to T20); `decisions-T18.md`; `progress-T18.md`; `handoffs/P3-T18.md`; `reviews/P3-T18-review.md`; `reviews/P3-T18-brief-1.md`. |

The `p3-t18` tmux session belongs to the user. I sent it no input.

## Stage 1: targeted re-review of `f49893186..0c9c0ee52`

`git diff --name-status f49893186 0c9c0ee52` lists six files. Four are T18 records (`handoffs/P3-T18.md` added,
`progress-T18.md` modified, `reviews/P3-T18-brief-1.md` and `reviews/P3-T18-review.md` added). Two are Java test files.
No production file, shared fixture or shared status file changed.

| File | Change | Check |
| --- | --- | --- |
| `Phase3ClientGenerationTest.java` (client/transport/rest) | removes unused `import ...spec.A2AClientException` | `grep` finds no other use in the file. The import block is still sorted and has no star import. |
| same | adds `int64GenerationsBeyondDoublePrecisionSurviveTheStringEncodingExactly` | see below |
| `RestHandlerTest.java` | adds imports `java.util.concurrent.CopyOnWriteArrayList` and `org.a2aproject.sdk.spec.SendInputParams`; replaces two fully-qualified names by them | pure rename. Every assertion line is identical. Both imports are in sorted position. |

The new int64 test (lines 195-210) uses `long beyondDouble = 9_007_199_254_740_993L` (2^53+1). The value is not exactly
representable as a double (it rounds to ...992), so a JSON-number or double path would fail the test. It builds two protobuf
`StreamResponse` frames with `JsonFormat` (int64 printed as a quoted string), serves them as SSE from the controlled JDK peer
and observes through the public `RestTransport.observe`. It then asserts:

- exactly 2 frames;
- `Task.generation() == beyondDouble`;
- `TaskStatusUpdateEvent.generation() == beyondDouble + 1`.

These are exact equalities. The test is non-vacuous and weakens nothing. Limit: it proves client decoding of large int64
stamps only. It does not assert the wire form of the guard or the server's emission beyond 2^53 (see finding 5).

**Imports.** Neither import change left an unused or star import. `RestHandlerTest` has no star imports and no unused
imports. Its non-static import order was already disordered at `827102e1f` (`jakarta.enterprise.inject.Instance` follows
`java.*`). The disorder is pre-existing, not introduced here, and this change added no new disorder.

**Provenance of `green-check1-final.log`** (`/tmp/p3-t18-logs/`, 25 523 bytes):

- It finished at 09:43:46Z, total 24.9 s. Both edited test files have an mtime of 09:43:20.73Z, so the build started after
  the last edit. The files are unchanged since (tree clean; `git rev-parse HEAD:<file>` equals the working blob, e.g.
  `Phase3ClientGenerationTest` blob `ae8bbb51e09d4831878e89dbae7d8494360309e6`).
- The log recompiles main and test sources of all 12 modules ("Recompiling the module because of changed dependency").
- Its counts: JSON-RPC `Phase2PublicClientTest` 19 and `Phase3ClientGenerationTest` 7 (26); REST `Phase2PublicClientTest` 22 and
  `Phase3ClientGenerationTest` 13 (35); `RestHandlerTest` 104. All have 0 failures, 0 errors, 0 skips. BUILD SUCCESS.
- The log does not record its command line. The command is the plan's check 1, inferred from the reactor and `Tests run`
  content. I independently reproduced the same counts below.
- The test files' sha256 at the candidate:

```
5cb623d66f1012a203b0f1b8e8c78030254f0c42f58f8b544f3a0c624c962d88  client/transport/rest/src/test/java/org/a2aproject/sdk/client/transport/rest/Phase3ClientGenerationTest.java
ab3b3ef73277aa37cba12392005d379470912225f888dd602869f1d180b7a431  transport/rest/src/test/java/org/a2aproject/sdk/transport/rest/handler/RestHandlerTest.java
```

- Production sources: `RestHandler.java`, `RestTransport.java` and `SSEEventListener.java` are byte-identical to
  `/tmp/p3-t18-logs/{RestHandler,RestTransport,SSE}.green` (sha256 `cd5d11ed...32d3d7`, `ce048045...4b775c`,
  `2c86111c...02352`). Their mtimes (08:59-09:00Z) precede the full-REST run `green-full-rest2.log` (started about 09:09:38Z,
  finished 09:15:14Z). That run therefore covers the final production code, and only the two test edits above are newer.

**Stage 1 findings (all non-blocking):**

- S1-1. The test name says "string encoding", but the test does not read the wire string. It proves exact round-tripping
  through the protobuf-JSON codec only.
- S1-2. The earlier N6 item about the loose selected-1.0 assertion
  (`"UNSUPPORTED_OPERATION" || "Unsupported"`, `RestHandlerTest.selected10AdvancedInputAndTimelineLengthStayRejectedBeforeCustomHandler`)
  was not changed. The get/list assertions in the same test are exact, and `verifyNoInteractions(customHandler)` protects the
  key behaviour. Low.
- S1-3. The handoff and progress records say the post-review change is test-only. That is correct (verified above).

**Stage 1 disposition: ACCEPTED, no blocker.** The review-record documents contain no shared status edits.

## Stage 1 new check (my own repo)

`timeout -k 30 1200 mvn -B -ntp -Dmaven.repo.local=/tmp/p3-t18-import-review-m2 -pl transport/rest,client/transport/rest -am -Dtest=RestHandlerTest,Phase2PublicClientTest,Phase3ClientGenerationTest -Dsurefire.failIfNoSpecifiedTests=false test`

- Log `/tmp/p3-t18-import-review-logs/check1.log` (sha256 `e108de46...add91b`), exit 0, 10:09:27Z-10:10:03Z (36 s).
- BUILD SUCCESS. JSON-RPC 19 + 7 = 26. REST `Phase2PublicClientTest` 22, `Phase3ClientGenerationTest` 13 (35).
  `RestHandlerTest` 104. 0 failures, 0 errors, 0 skips. The counts equal the implementer's log.
- I did **not** rerun the full REST reactor (172 run, 18 skipped), `Phase3RestMutationTest`, `Phase3RestNoUserArtifactsTest` or the
  client/base matrix. Their inputs are unchanged since the logs listed above and since the first reviewer's runs on `f49893186`
  (22/0/0, 4/0/0, 18/0/0). I claim no new execution of those.

## Stage 2: fresh full review of `827102e1f..0c9c0ee52`

### Production change inspected (3 main files; the full candidate changes 16 files, +1991/-125)

1. `RestHandler`. For selected 1.1 the unary and streaming send paths now call only
   `rejectDeliveryVersion(configuration)` and then route to `onSendInput` / `onSendInputStream`. Retained: delivery-version
   rejection (send, stream, create-config), the `currentGeneration` long-poll gate, the cursor gate on subscribe, the selected-1.0
   `rejectVersion10AdvancedInput` gate (artifacts, `ifGenerationMatch`, `timelineLength`, delivery version), and
   `timelineLength` rejection for every non-1.1 policy on get/list (D1). The parser already rejects negative values before the
   guard. The `internalError` Javadoc moves back to its method.
2. `RestTransport`. New `observe` (1.1 only; cursor and selected 1.0 raise `UnsupportedOperationException` before any request;
   interceptors applied once). `startSubscription` is the former `subscribeToTaskOneOne` body with the options parameterised.
   The callback subscriber now attaches after the start attempt (D4). A start failure now reaches `errorConsumer`, and a frame
   that arrives before attachment is buffered by `TransportObservation` and drained.
3. `SSEEventListener`. The selected-1.1 reader maps an in-stream HTTP error envelope with `RestErrorMapper.mapRestError(payload, 500)`
   (D5). `RestErrorMapper` and `AbstractSSEEventListener` are unchanged.

The server's in-stream error shape was verified: `RestHandler.convertToSendStreamingMessageResponse.onError` and the
pre-stream `A2AError` catches emit `HTTPRestErrorResponse` JSON with a numeric `code`, `status`, `message` and one `details`
entry, always. Streams therefore carry the HTTP envelope, not `StreamError`. `a2a.proto` `StreamError` (978-993) has a string
`code`, no `details` and no `status`.

### Acceptance matrix

Evidence abbreviations: **E2E** = `Phase3RestMutationTest` (22 shared scenarios, unchanged `Phase3MutationScenarios` /
`Phase3CapabilityScenarios`, real Quarkus reference server, real `RestHandler`, core, store; public production `Client` with
`VertxA2AHttpClient`). **NoUA** = `Phase3RestNoUserArtifactsTest` (4). **CT** = `Phase3ClientGenerationTest` (13, controlled
peer). **PC** = `Phase3RestPublicClientTest` (18). **HT** = `RestHandlerTest` (104).

| Criterion (plan / A-ID) | Evidence inspected | Result |
| --- | --- | --- |
| Public Clients race one guard; one accepted, one typed mismatch; ingress counted; stamps read through send/get/list/observe (A05) | E2E unary and streaming race scenarios. `A2ATestRoutes.drainProtocolVersions` counts every non-`/test/` HTTP request at the router, so a retry or rebase would show as an extra ingress. `unaryStreamingAndNoCursorSubscribeReduceTheSameCommittedStamps`; `timelineLength` get/list/send over the real server | pass |
| Message + multiple artifacts, artifact-only existing task; no partial mutation for 7 rejection kinds, tenant, raw malformed final element (A10) | E2E unary/streaming mutate-atomically and rejected-inputs scenarios (1 ingress per rejection, stored tasks, push configs and context list unchanged); `assertRawMalformedFinalArtifactRejected` is real HTTP POST `/message:send` with 3 malformed variants, each HTTP 422 with `details[0].reason == INVALID_PARAMS` (D3) | pass |
| Direct Message: no task, config, publication, replication; queue cleanup; contrast with task-bearing and existing-task reply (A03/A05/A08/A10) | E2E direct-message scenario with spies and the three contrast scenarios | pass |
| Unary + streaming, both `returnImmediately` values | shared scenarios (unchanged, run under REST) | pass (as per T17 shared fixture) |
| 1.0 and 0.3 writers with a 1.1 subscriber; old clients omit new fields/USER artifacts (A03/A07) | E2E `older10Writer...` over explicit-1.0 public Client; `older03Writer...` over unchanged public 0.3 SDK (`Public03ClientSupport`) over HTTP | pass |
| Old observers make progress under finite filtered demand (A07) | E2E `older10Observer...` and `older03Observer...` | **evidence gap, see B1** |
| Terminal full proposal delivers final artifacts before closure; inline config precedes eligibility; metadata-only status keeps message count | E2E scenarios 643, 692, 728, 749 (unchanged fixture) | pass |
| Lost final publication closes the stream; explicit GetTask returns committed state; no mutation or auto resend | E2E `lostFinalPublication...` (subscription and streaming send). The test commits via `TestUtilsBean.saveTask`; the closing error is the real REST in-stream envelope mapped by D5 | pass (store-only fault hook, no production hook, as in T17) |
| Zero/equal generations disable reliability, stop next guarded ingress | PC `zeroAndEqualGenerationsFromEveryEntryPointDisableGuardedInputBeforeIo` over {unary, streaming send, no-cursor subscribe}; CT `invalidGenerationPeersAreReported...` | pass (controlled peer only, as T17) |
| Unknown stream/timeline variants keep uncertainty and cancellability; malformed known payloads and error bodies fail | PC unknown variant, unknown timeline, cancel; CT unknown frame skipped evidence, malformed known frame fails, error bodies | pass |
| HTTP 409 typed only with protocol details; no retry | CT `httpErrorBodies...` (404 typed, 409+details typed, 409 status-only generic `A2AClientHTTPError(409)`, exactly 3 requests), `unarySendMapsHttp409...NeverRetries`, `streamInputMapsAnHttp409Body...`. `RestErrorMapper` unchanged and keys on `details[0].reason` | pass |
| Version/tenant | E2E tenant `phase1-2` -> `VersionNotSupportedError`; CT tenant path; `A2A-Version` per request | pass |
| int64 stamps | CT new beyond-2^53 test; PC asserts guard travels as string `"3"`; HT `ifGenerationMatch:"0"` | pass for client decode; server/guard beyond 2^53 untested (finding 5) |
| Selected-1.0 advanced input rejected locally, no request, no version switch | PC `selected10AdvancedInputsAreRejectedLocally...`; HT selected-1.0 test | pass |
| Deferred protections retained | HT `selected11DeliveryVersionLongPollAndCursorStayRejectedBeforeCustomHandler` (verifyNoInteractions), selected-1.0 test; client `observe` cursor rejected before I/O (CT) | pass |
| Existing-entry-point matrix incl. cross-entry taint -> local rejection before I/O, with both input APIs | PC matrix over {unary, streaming, subscribe} x {zero, equal}, `sendInput` and `sendInputObserved` | pass |
| Frozen 1.0/0.3 shapes and USER-artifact hiding | E2E reads (get/list/stream) by 1.0 and 0.3; unchanged public 0.3 SDK; `Phase3RestNoUserArtifactsTest` (card without `userArtifacts`) | pass |
| No HTTP live-exchange work; no Phase 4/5/6 or T13 live gate | production diff has no live, cursor, replay or long-poll code | pass |
| Scope/rules | docs changed only `decisions-T18`, `progress-T18`, `handoffs/P3-T18`, reviews; no shared status file; no star or new unused imports; sorted new imports; Java 17 | pass |

Full-reactor evidence reused, not rerun: `green-full-rest2.log` (`-pl tests/multiversion/rest,reference/rest -am verify`)
BUILD SUCCESS, multiversion REST 172 run, 0 failures, **18 skipped**. The skips are in the pre-existing inherited classes
`MultiVersionRestTest` (9) and `MultiVersion_v0_3_RestTest` (9), the same total as the T17 baseline. `tests/server-common` is
unchanged, and `Phase3RestMutationTest` 22/0/0 and `Phase3RestNoUserArtifactsTest` 4/0/0 had no skips.
The skip reasons in the inherited classes were **not independently inspected** (they come from tests this task did not touch).
The implementer also recorded a JSON-RPC and gRPC multiversion consumer `test-compile` (`green-consumers-compile.log`); I did not open or rerun it.

### Findings

**B1 (BLOCKING, acceptance-evidence gap, no defect demonstrated): finite filtered SSE demand never reaches `RestHandler` or the HTTP edge.**
File: `tests/multiversion/rest/.../Phase3RestMutationTest.java:128-139` (`observeUnderFiniteDemand`), exercised by
`Phase3MutationScenarios.older10ObserverMakesProgressUnder...` and `older03Observer...`.

- T18 acceptance says "Verify ... finite filtered SSE demand ..." and "Execute the shared contract through production public
  Client and actual REST routes." The T17 review boundary says controlled peers or shortcuts do not prove server integration.
- For 1.0 the hook rebuilds `VersionedOutputProjector.projectStream(requestHandler.onSubscribeToTask(...))`, which copies
  `RestHandler.subscribeToTask`'s projection instead of calling it. For 0.3 it subscribes straight to
  `Convert_v0_3_To10RequestHandler.onResubscribeToTask`, so `RestHandler_v0_3.resubscribeTask` is skipped. Neither path touches
  `HTTPRestStreamingResponse`, `ZeroPublisher`/tube buffering, `SseResponseWriter` or any SSE serialization or HTTP I/O. The
  scenario would not notice a change to `RestHandler`'s projection or subscriber.
- The class comment says the edge subscribes with unbounded demand. That is true of `SseResponseWriter` (it requests
  `Long.MAX_VALUE` on the string publisher), but it misses that `RestHandler.convertToSendStreamingMessageResponse` itself
  subscribes to the projected `StreamingEventKind` publisher with `request(1)` after each `tube.send`. Finite filtered demand
  is therefore a real production property of the REST handler, which is the T18 slice. The T17 precedent (JSON-RPC, where no
  such stage exists) does not transfer.
- It is feasible without a production hook. `RestHandler` is an injectable CDI bean (`A2AServerRoutes` injects it). The hook can
  call `restHandler.subscribeToTask(context1_0, "", taskId, null)` and subscribe `Phase3OldObserver` to
  `((HTTPRestStreamingResponse) response).getPublisher()` with one-at-a-time demand, mapping the JSON strings to `Frame`. It
  can do the same for `RestHandler_v0_3.resubscribeTask`, or read a real HTTP SSE connection (`POST /tasks/{id}:subscribe`,
  `A2A-Version: 1.0`) and feed the observer. Either keeps the frozen `Phase3MutationScenarios`.
- I tried a throwaway experiment in a scratch copy, but the workspace tool refused edits outside the workspace and I did not
  work around it. **No evidence either way** whether the real REST path stalls under filtered demand; I only claim the test
  does not exercise it.
- Required correction (test-only unless it exposes a stall): drive both hooks through the real `RestHandler` / `RestHandler_v0_3`
  publisher (preferably real HTTP), keeping the existing assertions (progress, fewer frames than generations, no USER
  artifacts or message updates, final `completed`). Alternatively the developer may explicitly waive it as a documented limit;
  this review cannot waive an explicit acceptance bullet.

**D6 (OPEN RISK, needs explicit developer disposition; not independently blocking T18): intermittent pooled-connection failure is hidden, not explained.**
Files: `Phase3ClientGenerationTest.java:230-255` (one `transport(...)` per case), `decisions-T18.md` D6.

- The record: once in a full `-am verify`, the second case failed with
  `IOException: fixed content-length: 188, bytes received: 0` after the client cancelled the previous HTTP-error response on a
  reused JDK connection. It then passed 6 isolated reruns and later runs. Each case now uses a fresh `JdkA2AHttpClient`.
- Test-only isolation does hide the symptom; it does not remove a cause that lives in production code. Code reading gives a
  plausible mechanism, **unverified and not reproduced** by me: the status-aware error subscriber in `JdkA2AHttpClient`
  (`boundedStatusErrorBodySubscriber`) reports the failure; `AbstractSSEEventListener.onError` / `failObservation` calls
  `observation.fail(...)` (which completes the observation and so releases any waiter) and **afterwards** `future.cancel(true)`,
  which becomes `completion.cancel(true); source.cancel(true)`. If the JDK has already returned the fully-read connection to
  the pool, a subsequent request on the same `HttpClient` can take it and then have it closed by the late cancel.
- Relevance: the path is shared and pre-existing (`AbstractSSEEventListener`, `JdkA2AHttpClient` and `RestErrorMapper` are
  unchanged by T18, and `subscribeToTaskOneOne` had the same shape). T18 adds a public `observe` entry that reaches it and a test
  that exposed it. The real-server REST fixtures use the Vert.x client and never saw it. The T18 acceptance text does not name it,
  and I did not find evidence of an incorrect stamp, a swallowed typed error or a false success; the exposure is a spurious I/O
  failure of a prompt follow-up request on the same JDK client.
- It is not covered by the user's earlier deferral of the different Android SSE intermittent. I do not accept it as benign.
  Recommended disposition: either (a) a bounded diagnosis (deterministic repro with a shared transport, loop and thread
  order, then decide whether a cancel after full body consumption is needed), or (b) the developer records it as an open
  risk with an owner (T20 / final review) and accepts the test isolation. I chose not to make it a second blocker because the T18
  slice does not alter the cause and no acceptance bullet depends on it, but the decision must be the developer's.

**N-list from the prior review, independently evaluated**

1. N1 (heuristic envelope vs `StreamError`): agree, non-blocking. The discriminator (`error.details` present or `error.code` is a
   JSON number) cannot match a legitimate `StreamError` (string `code`, no `details`). Both server error shapes always carry a
   numeric `code` and `details`. A former malformed `StreamError`-with-`details` already failed and still fails. Unknown top-level
   variants have no `error` key and still reach `StreamDecoder`. Residuals: an unknown future variant containing an `error` object
   with `details` would be treated as an envelope; frames are parsed twice. Covered by CT `anInStreamHttpErrorEnvelope...` and the
   unchanged `Phase2PublicClientTest...KeepsStreamErrorAsLocalRejection`.
2. N2 (envelope mapped with status 500): agree, non-blocking, with a correction to the earlier wording: when the envelope has no
   usable reason, the resulting `A2AClientHTTPError` reports **500 although the envelope says 409** (or another status). It never
   invents a typed error, so the 409 rule holds, but the reported status is wrong. Optional follow-up: pass the numeric `code`.
3. N3: see D6; I do not adopt "non-blocking, recorded" as a blanket disposition.
4. N4: **disagree with non-blocking**; see B1.
5. N5: client-side decode beyond 2^53 is now proven (Stage 1). The REST server's emission and the guard's wire encoding
   beyond 2^53 are still untested (PC asserts only `"3"`, HT `"0"`). Low; protobuf-JSON encodes int64 as a string by construction.
6. N6: unused import and fully-qualified names fixed. The loose "Unsupported" alternative remains (S1-2). Pre-existing import
   disorder in `RestHandlerTest`, `RestTransport` (unused `StreamDecodeResult`) and `SSEEventListener` is unchanged and not counted.
7. N7 (D1 stricter than JSON-RPC): agree, no action. REST rejects `timelineLength` for every non-1.1 policy, JSON-RPC only for
   1.0. The one reordered branch (negative `currentGeneration` + `timelineLength` on 1.0) is unreachable from HTTP because the
   parser rejects negatives first.

**Other observations (non-blocking, recorded)**

- O1. D4 side effect (a start failure of the callback subscription now reaches `errorConsumer`) is a behaviour change on an existing
  entry point, correctly recorded in `decisions-T18.md`. I found no case where buffered frames are lost, because
  `TransportObservation` buffers until the late subscriber attaches; a failure inside that window drops buffered frames,
  as it did before.
- O2. The lost-publication scenario still uses a store-only commit hook, and zero/equal-generation taint is controlled-peer only
  (both as accepted for T17).
- O3. No mutation or RED probes were run by me. I reuse the implementer's recorded REDs (`red1a`, `red1b`, `red2`, `red3` logs) as
  provenance of their claims only; I did not open those logs.
- O4. No documentation change was required by the T18 text; `docs/content/dev` was not inspected for REST behaviour changes.

### Retained limitations (unchanged; none claimed as passed)

- N9 (client message-role validation) stays with T20. No role validation is claimed.
- The earlier Android SSE cancellation intermittent is deferred by the user and untouched; a passing run proves nothing.
- Publication recovery is opt-in (default off); CDI + JPA enabled path and extras modules are not covered.
- No HTTP live exchange, cursor or replay, long-poll, or delivery-version support. No Phase 4/5/6 claim. T13 live PostgreSQL/Kafka
  gate, compatibility gate, Java 17 `mvn clean install` and the T20 phase audit remain outstanding.
- The finite-demand evidence is at the shared-core publisher level until B1 is corrected.
- Sleep-based negative observations in the shared fixture are inherited from T17.

## Required before import

1. **B1:** run the two finite-demand scenarios through the real `RestHandler.subscribeToTask` / `RestHandler_v0_3.resubscribeTask`
   publisher (or real HTTP SSE), then rerun `Phase3RestMutationTest` and the unchanged check 2, and record exact counts and skips.
   Any stall found is a production defect to fix in the owning file.
2. **D6:** the developer decides between a bounded diagnosis and an explicit open-risk record with an owner; do not leave it
   implicit.
3. Update `progress-T18.md` / `handoffs/P3-T18.md` for the correction, and keep this file and `P3-T18-review.md` unchanged.

Not required: any change to production code for B1 unless it exposes a defect; any change to the shared `Phase3MutationScenarios`
helper.

## Time

Start 2026-11-27 10:07:55 UTC; original deadline 12:07:55 UTC; authorized extension to 14:07:55 UTC not used. Finished before
10:30 UTC. HEAD `0c9c0ee52...` and a clean tree were verified at the start and again before writing this file.
