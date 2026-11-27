# P3-T18 final pre-import review (Stage 1 targeted re-review, then Stage 2 fresh full review)

## Verdict: ACCEPTED (for import, with the non-blocking findings and open risks below)

- **Stage 1** (targeted re-review of `0c9c0ee52..b26ba381c`, the B1 correction): **no correction needed.** B1 is closed by the
  test-only change; the literal T18 finite-filtered-demand bullet is met with one documented limit (see S1-L1).
- **Stage 2** (fresh full review of `827102e1f..b26ba381c`): **no blocking defect, no missing evidence for a T18 acceptance
  bullet.** One shared-transport risk (D6) is open, reproduced, not fixed and not claimed fixed. It may legitimately stay
  non-blocking for T18, on the conditions in "D6 evaluation". The developer should still name an owner and slot for it.
- This review did not adopt the earlier reviews' conclusions. Where it reuses an earlier independent run, it says so.

## Identity, state and provenance

| Item | Value |
| --- | --- |
| Repo / branch | `/home/agentuser/a2a-java`, `work/p3-t18` |
| Original host base | `827102e1f170d7ca5aa8d9aa8f72ee8045f4ca2e` (accepted T17 import) |
| Previously reviewed candidate | `0c9c0ee527eecdf04336c5167b544b632977246f` (CHANGES REQUIRED: B1, D6) |
| Correction | `925294ad1a2551eca8edc13ff7786030e82e0ac0` (test-only) |
| **Final candidate** | `b26ba381c84880930225b8bcbb57d9b2a0b3ef8f` |
| HEAD / `git status --porcelain` | `b26ba381c...`, empty at the start, after the evidence reads and again just before writing this file (10:42:05Z). No change occurred. |
| Model | Requested: the configured IBM Bob model. Observed model ID: unavailable, no telemetry. No Sol, Terra or Luna claim. Astra not used. |
| Session | Started 2026-11-27 10:36 UTC; original deadline 12:36 UTC; the authorized two-hour extension was not needed. Finished about 10:45 UTC. |
| Writes | Only this file. No test, production, earlier record or shared status edit. No commit, push, Serena or nested agent. The user's `p3-t18` tmux session was not touched. |
| Commands run | `git` (rev-parse, status, diff, log, show, stat), `sha256sum`, `grep`/`sed`/`ls`/`date` and file reads of source, logs and surefire XML. **No Maven or test command was run.** No private `/tmp/p3-t18-review-final-*` directory was created. |
| Read | `AGENTS.md`; `acceptance.md` (A03/A05/A07/A10, scenario bullets, run limits); `implementation-plan.md` T17 shared contract (1129-1167) and T18 (1182-1214); `handoffs/P3-T18.md`; `decisions-T18.md`; `progress-T18.md`; `reviews/P3-T18-review.md`; `reviews/P3-T18-import-review.md` (sha256 `6bfd1c2a...f03b`, equals the value recorded in `progress-T18.md`); the production diff `827102e1f..b26ba381c` (3 main files); `Phase3RestMutationTest`; the shared `Phase3MutationScenarios` (lines 84-640), `Phase3OldObserver`, `Phase3ScenarioSupport` cleanup; the REST/0.3 handler publishers and routes; `SseResponseWriter`; `StreamDecoder`; `AbstractSSEEventListener`; the D6 repro and logs. |

Not read line by line (relied on the unchanged inputs plus earlier independent runs, stated as such): scenario bodies after line
640 of `Phase3MutationScenarios` (lost publication, zero/equal taint in the e2e class, terminal/inline-config scenarios),
`Phase3RestPublicClientTest`, `Phase3ClientGenerationTest` apart from lines 195-256 and 414-427, `RestHandlerTest` bodies.

## Diff shape

`git diff --stat 827102e1f b26ba381c`: 19 files, +2584/-125. Production: `RestHandler`, `RestTransport`, `SSEEventListener`
(3 files). Tests: 8 files. Records: 8 files under `phase-3/` (decisions, progress, handoff, brief, two reviews, D6 evidence).
**No change** to `Phase3MutationScenarios`, `Phase3OldObserver`, `Phase3ScenarioSupport`, `Phase3CapabilityScenarios`,
`tests/server-common`, `compat-0.3`, `http-client`, `client/transport/spi`, `extras`, `reference` (all `git diff` empty).
No shared status file (`task-list.md`, `implementation-progress.md`, `bob-progress.md`, `codex-progress.md`) changed.
`0c9c0ee52..b26ba381c` changes exactly: `Phase3RestMutationTest.java` (+79/-17) and records.

## Stage 1: targeted re-review of the B1 correction

### Source and log identity

| Artifact | sha256 (first 16) | Matches |
| --- | --- | --- |
| `Phase3RestMutationTest.java` | `78396ec9cfcfc811` | `/tmp/p3-t18-fix-import-logs/sources.sha256`, `progress-T18.md` |
| `RestHandler.java` | `cd5d11ed6e5d3782` | `sources.sha256`; also the `f49893186` production hash recorded by the first import review |
| `RestHandler_v0_3.java` | `1e64b99fbb5fefa0` | `sources.sha256`; unchanged since the base (`git diff 827102e1f` for `compat-0.3` empty) |
| `Phase3MutationScenarios.java` / `Phase3OldObserver.java` | `7ca4ca10a20da3bc` / `009fe5ec3a186c26` | `progress-T18.md`; unchanged since base |
| `D6Repro.java` vs `evidence-T18-D6/D6Repro.java.txt` | `2285d4abe7ea0280...` both | identical |

Production did not drift because of the probes: the working tree is clean, the three hashes above equal the pre-probe values, and
`git diff 0c9c0ee52 b26ba381c` has no production path.

### Logs inspected (`/tmp/p3-t18-fix-import-logs/`)

| Log | Window (UTC) | Exit | Result |
| --- | --- | --- | --- |
| `check2-both.log` | 10:31:49-10:32:53 | 0 | BUILD SUCCESS. `Phase3RestMutationTest` 22 run/0 fail/0 err/**0 skipped** (54.72 s); `Phase3RestNoUserArtifactsTest` 4/0/0/**0 skipped** (3.44 s); total 26. |
| `check2-final.log` | 10:30:34-10:31:41 | 0 | BUILD SUCCESS. `Phase3RestMutationTest` 22/0/0/0 (54.84 s). This is plan check 2 on the restored sources. |
| `check2-b.log` | 10:22:35-10:23:35 | 0 | BUILD SUCCESS, 22/0/0/0 (before the probes). |
| `check2-a.log` | 10:21:19-10:22:08 | 1 | Compilation error (0.3 handler's nested `HTTPRestResponse` is a different type). Routine repair, recorded honestly. |
| `probeA.log` | 10:24:21-~10:25 | 1 | 2 run, 1 failure (see below). |
| `probeB.log` | ~10:25-10:26 | 1 | 2 run, 2 failures (see below). |

The surefire XML left by the last run (`tests/multiversion/rest/target/surefire-reports`, 10:32) lists all 22 test cases with
no `<skipped>` element, including `older10Observer...` (20.1 s) and `older03Observer...` (20.0 s). Both tests take about 20 s
in every recorded run, passing or failing, and the class total (54-55 s) equals the pre-correction runs (54-56 s). The origin of
the 20 s is **not instrumented and not explained** by me: the other tests in the class take 0.01-3 s. The scenario asserts
`awaitCompleted(20)` true after sending 14 inputs, and the passing runs report no failure, so completion did arrive inside the
bound; but a total this close to 20 s means the margin of that bound is unknown (it could be input latency or a completion
delay). It is inherited from T17 (S1-N4).

### Is the test-only edit a genuine, non-weakened fix of B1?

1. **Real handler publishers.** `observeUnderFiniteDemand` injects the CDI beans `RestHandler` and `RestHandler_v0_3` and calls
   `restHandler.subscribeToTask(context("1.0"), "", taskId, null)` and `restHandler03.resubscribeTask(taskId, context("0.3"))`.
   A non-200 or non-streaming response is an `AssertionError`. I confirmed that the reference routes call the very same methods:
   `A2AServerRoutes.subscribeToTask` delegates to `jsonRestHandler` (a `RestHandler`), `MultiVersionRestRoutes` dispatches to
   those routes, and `A2AServerRoutes_v0_3.resubscribeTask` calls `jsonRestHandler.resubscribeTask(taskId, context)` and hands
   `streamingResponse.getPublisher()` to `SseResponseWriter`. The observer therefore subscribes to the exact publisher the route
   uses.
2. **Handler code that is exercised.** 1.0: `RestHandler.subscribeToTask` (preflight, authorization,
   `onSubscribeToTask` for selected 1.0), `createStreamingResponse` (`VersionedOutputProjector.projectStream`), and
   `convertToSendStreamingMessageResponse` with its own `subscription.request(1)` after each `tube.send` (lines 1022-1090).
   0.3: `resubscribeTask` and the 0.3 `convertToSendStreamingMessageResponse` with its own `request(1)` (lines 362-413). The
   0.3 projection and filtering live in the shared `Convert_v0_3_To10RequestHandler`, which both observers reach through the
   handler.
3. **One-at-a-time demand.** The unchanged `Phase3OldObserver` requests 1 in `onSubscribe` and 1 per `onNext`; the mapper runs in
   `onNext`. Unchanged.
4. **Version-specific decoding.** 1.0: `StreamDecoder.decodeJson(json, "1.0")`. I read it: it rejects `messageUpdate`, `error`,
   task `generation`/`timeline`, artifact provenance (`startGeneration`, `endGeneration`, `role`) and event `generation`, and
   merges with the strict `JsonFormat` parser (no unknown fields). 0.3: `JsonFormat.parser().merge` into the compat03
   `StreamResponse` builder, then `ProtoUtils_v0_3.FromProto`; the unchanged 0.3 client (`RestTransport_v0_3`) uses the same
   strict `JsonFormat.parser().merge`. Anything not `Known`/not decodable is recorded as `undecodable` and the new
   `@AfterEach noFrameWasUndecodableByTheOlderClient` fails the test, so a bad frame cannot hide behind unchanged assertions.
   Note: the updated explicit-1.0 client's own REST reader is the lenient `mergeIgnoringUnknownFields` one, so the oracle is
   **stricter** than that reader (it can raise false failures, not false passes).
5. **Genuine progress under filtered events.** The unchanged scenario sends 12 inputs the old version must not see, then a
   completing input, and asserts: `awaitCompleted(20)`, no failure, `frames.size() < committedGenerations`, first frame is a task
   snapshot without USER artifacts, no `message` frame, no USER artifact update or task artifact, generation 0 on every frame, agent
   artifacts `p3-a1`/`p3-a2` present, last frame `completed`, and `demandSignals() >= frames.size()`. It then checks the 1.0/0.3
   reads and that the authoritative 1.1 task keeps both USER artifacts. Finality is carried both by the completed last frame and by
   publisher completion.
6. **Queue cleanup.** The scenario waits for the child queue to appear (`awaitChildQueues(id, 1)`) and the observer is closed by
   try-with-resources, but the **frozen** scenario does not assert that the older observer's child queue is released after
   finality (other scenarios do assert release, lines 968 and 1024). This is inherited from the accepted T17 fixture, is not
   a T18 bullet for older observers, and no leak was shown. Non-blocking (S1-N2).
7. **Frozen fixture intact.** `Phase3MutationScenarios` and `Phase3OldObserver` are byte-identical to the base. The only added
   assertion is stricter (the `@AfterEach` decode check). No fake publisher, no re-implemented projection, no production hook.

### Mutation probes (the implementer's, inspected, not re-executed)

| Probe | Production edit (temporary, restored) | Observed | Targets the right handler? Intended reason? |
| --- | --- | --- | --- |
| A | removed the projection in `RestHandler.createStreamingResponse` | `older10Observer...` FAILED: `1.0 frames 19 must be fewer than the 18 committed generations`; the frame list shows 14 `undecodable` entries and the first snapshot still carrying `p3-uearly`. `older03` was not part of the failure (1 failure of 2 run). | Yes, the 1.0 handler. Failure is the projection oracle (unfiltered frames; message updates rejected by the strict decoder). |
| B | removed `subscription.request(1)` after `tube.send` in `RestHandler` **and** `RestHandler_v0_3` | both older observers FAILED: `observer must progress to the end`, only the snapshot frame arrived (1.0 and 0.3). | Yes, both handlers' own demand replenishment. The failure is the progress assertion, the intended property. |

Judgment: the probes discriminate. The pre-correction hook would have passed both, which the earlier review inferred by reading and
the probe logs now demonstrate for the new hook. Limit: **no probe mutates the 0.3 projection** (it lives in shared
`Convert_v0_3_To10RequestHandler`, outside the T18 production slice); probe B is the only 0.3-handler discrimination. A one-sided
0.3 mutation would need a production edit, which this review may not make. Non-blocking (S1-N1).

### Does the test-only edit meet the literal acceptance?

T18 says "Verify ... finite filtered SSE demand ... through actual REST routes". The finite-demand property of the REST slice is
that the handler publisher chain makes progress when the projector drops events and the consumer requests one item at a time.
That chain is `HTTPRestStreamingResponse.getPublisher()`, which is what the correction drives. The reference edge
(`SseResponseWriter`) requests `Long.MAX_VALUE` on the string publisher (line 82), so a real socket/route has no finite demand
to apply; a real-HTTP SSE read would not have tested more of this property. What stays outside the observer is `formatSseEvent`,
the SSE text framing, the Vert.x route and the socket (S1-L1). Those are exercised, with unbounded demand, by the same class's
HTTP scenarios (old writers and the 1.1 subscriber). **I conclude the literal bullet is met, with that documented limit.** It is
not accepted merely because the change is test-only: the assertions were checked above and the probes fail for the intended
reasons.

### Stage 1 findings (all non-blocking)

- **S1-L1 (Low).** Limit, not a waiver: SSE framing/socket/Vert.x route are outside the finite-demand observer. If the route ever
  switched to bounded demand, this scenario would not notice.
- **S1-N1 (Low).** No mutation probe on the 0.3 projection; 0.3 discrimination is only the handler's own demand loop and the strict
  decode.
- **S1-N2 (Low).** The older-observer scenarios do not assert release of the observer's child queue after finality (frozen T17
  fixture, same in JSON-RPC).
- **S1-N3 (Info).** The 1.0 oracle (`StreamDecoder`, strict) is stricter than the updated explicit-1.0 client's lenient reader.
  No false-pass risk.
- **S1-N4 (Low).** Both older-observer tests take about 20 s in all recorded runs (including before the correction) and the
  20 s origin is unexplained. The passing runs complete inside the `awaitCompleted(20)` bound, but its margin is unknown, so a
  slow machine could make this a flake source. The bound is inherited from the frozen T17 fixture; if a flake appears, it
  needs a timing diagnosis rather than a rerun-until-green.

**Stage 1 disposition: ACCEPTED. No correction needed. Stage 2 therefore ran.**

## Stage 2: fresh full review of `827102e1f..b26ba381c`

### Production change, read in full

1. `RestHandler`. Selected-1.1 unary and streaming send call only `rejectDeliveryVersion(params.configuration())`, which rejects
   `taskPushNotificationConfig.protocolVersion` only (deferred delivery-version gate retained). Artifact updates, `ifGenerationMatch`
   and `timelineLength` now flow to `onSendInput` / `onSendInputStream`. Get and list use `rejectUnsupportedTimeline`
   (rejects `timelineLength` for every policy where `!supportsPhase2Output()`, D1) and get still rejects any non-null
   `currentGeneration` long-poll (`UnsupportedOperationError`). `subscribeToTask` still rejects a cursor before any
   preflight. The selected-1.0 gate (`rejectVersion10AdvancedInput`) is not touched. The branch where a negative
   `currentGeneration` and `timelineLength` meet on 1.0 changes error order, but the parser (lines 565-587) rejects negatives
   first, so it is unreachable from HTTP. The relocated `internalError` Javadoc is cosmetic.
2. `RestTransport`. `observe` is selected-1.1 only; a cursor and selected 1.0 raise `UnsupportedOperationException` before any
   request; interceptors apply once; an interceptor failure is a failed observation before I/O. `startSubscription` is the former
   `subscribeToTaskOneOne` body; the callback subscriber attaches after the start attempt (D4), so a start failure now reaches
   `errorConsumer` (recorded behaviour change on an existing entry point). Buffered frames are not lost
   (`TransportObservation` buffers). No retry loop exists in the file.
3. `SSEEventListener`. In the selected-1.1 reader an HTTP error envelope (`error.details` present or numeric `error.code`) is mapped by
   `RestErrorMapper.mapRestError(payload, 500)`; `StreamError` frames (string code, no details) still reach `StreamDecoder`. I
   verified the server shapes: `RestHandler.convertToSendStreamingMessageResponse.onError` and the pre-stream `A2AError` catches emit
   `HTTPRestErrorResponse` JSON. `TASK_GENERATION_MISMATCH` is HTTP 409 (`A2AErrorCodes`), and `RestErrorMapper` keys typed errors on
   the ErrorInfo `reason` only.

No production file outside these three changed.

### Acceptance matrix (T18 + shared T17 contract + A03/A05/A07/A10)

Evidence keys: **E2E** `Phase3RestMutationTest` (22, public production `Client` over the real Quarkus reference server with the
Vert.x HTTP client); **NoUA** `Phase3RestNoUserArtifactsTest` (4); **CT** REST `Phase3ClientGenerationTest` (13, controlled
peer); **PC** `Phase3RestPublicClientTest` (18, client/base); **HT** `RestHandlerTest` (104).

| # | Requirement | Evidence | Result |
| --- | --- | --- | --- |
| 1 | Public Clients race one guard (unary and streaming); exactly one accepted, one typed `TaskGenerationMismatchError`; ingress counted so no retry/rebase; stamps via send/get/list/observe (A05) | E2E `twoUnary...`, `twoStreaming...` (read: `drainIngress` is 2, accepted 1, typed mismatch 1, stored head equals winner stamp, get/list timeline equal, one `race-` timeline message); `A2ATestRoutes.drainProtocolVersions` counts every non-`/test/` HTTP request | pass |
| 2 | Message + several artifacts and artifact-only existing-task input; timeline window | E2E `unaryMessagePlus...`, `streamingMessagePlus...` (read: USER origin, stored head equals stamp, artifact-only adds no history, `timelineLength(2)` equals last two stored entries, 1.0 reader hides prefix artifacts) | pass |
| 3 | No partial mutation: malformed final element, capability, role, ID, tenant/context; raw malformed cases supplement DTO-valid ones (A10) | E2E `unaryRejected...`, `streamingRejected...` (read: 7 rejection kinds + tenant `phase1-2` -> `VersionNotSupportedError`; one ingress each; target and other task, push configs and context list unchanged); `assertRawMalformedFinalArtifactRejected` real POST with 3 malformed variants, HTTP 422 + `details[0].reason=INVALID_PARAMS` (D3, observed server shape); NoUA for the no-capability card | pass |
| 4 | Direct Message: unary and streaming, both `returnImmediately`, with and without opening artifacts; no task, config, publication, replication; queue cleanup; contrast with task-bearing and existing-task reply | E2E `directMessageCreatesNo...` (read: 2x2x2 loop, public `sendInput`, store/config/total-size/`queueWasCreated`/`awaitQueueClosed`/replicated/published/webhook asserted), `taskBearingInput...`, `openingMessagePlus...`, `existingTaskDirectReply...` | pass |
| 5 | 1.0 and retained 0.3 writers share a task with a 1.1 subscriber; new fields hidden from old clients, USER artifacts hidden, history/finality kept | E2E `older10Writer...` (explicit-1.0 public Client), `older03Writer...` (unchanged public 0.3 SDK over HTTP, `Public03ClientSupport`); reads by 1.0 and 0.3 | pass |
| 6 | Old observers make progress under finite filtered demand | E2E `older10Observer...`, `older03Observer...` through the real handler publishers (Stage 1) | pass, limit S1-L1 |
| 7 | Terminal full proposal delivers final artifacts before closure; inline config before eligibility; metadata-only status keeps message count | E2E `terminalFullProposal...`, `legacyOldClients...Terminal...`, `metadataOnlyFullTaskProposal...`, `metadataOnlyStatus...` (names confirmed in the 10:32 surefire XML, unchanged shared scenarios, passing, 0 skipped) | pass (bodies not re-read) |
| 8 | Lost final publication closes the stream within the documented bound; explicit GetTask returns committed state with no mutation and no resend | E2E `lostFinalPublication...` and `...OnAStreamingSend...` via `TestUtilsBean.saveTask` store-only hook (no production fault hook); in-stream envelope typed by D5 | pass (bodies not re-read; hook is store-only as in T17) |
| 9 | Zero/equal generations disable reliability and stop the next guarded ingress | PC `zeroAndEqualGenerationsFromEveryEntryPointDisableGuardedInputBeforeIo`; CT `invalidGenerationPeersAreReported...` | pass (controlled peer, as T17) |
| 10 | Unknown stream/timeline variants stay usable and cancellable; malformed known payloads and error bodies fail | PC `unknownStreamVariant...`, `unknownTimelineVariant...`, `cancellingALiveUncertainStream...`, `malformedKnownPayloads...`, `errorBodiesStayTyped...`; CT malformed/unknown tests | pass |
| 11 | HTTP 409 + protocol details -> typed mismatch; status alone not typed; no retry | CT `httpErrorBodies...` (read: 404 typed, 409+details typed, 409 status-only gives `A2AClientHTTPError(409)` and no typed mismatch, exactly 3 requests), `unarySendMapsHttp409...NeverRetries`, `streamInputMapsAnHttp409Body...`; `RestErrorMapper` unchanged | pass |
| 12 | Version and tenant | E2E tenant rejection; CT tenant path; per-request `A2A-Version`; raw POST sends `A2A-Version: 1.1` | pass |
| 13 | int64 stamps | CT `int64GenerationsBeyondDoublePrecision...` (2^53+1, exact equality on `Task` and status update); PC guard travels as string `"3"`; HT `ifGenerationMatch:"0"` | pass for client decode; server emission beyond 2^53 untested (N5, protobuf-JSON string encoding by construction) |
| 14 | Artifact-only routing | HT (artifact-only reaches `onSendInput`/`onSendInputStream` with parsed values), E2E artifact-only input | pass |
| 15 | Selected-1.0 advanced inputs rejected locally with no request and no version switch; frozen 1.0 shape; USER-artifact hiding | PC `selected10AdvancedInputs...`; HT selected-1.0 test; E2E/NoUA hiding | pass |
| 16 | Deferred gates retained (live, cursor, `currentGeneration` long poll, delivery version); no general guard removal | HT `selected11DeliveryVersionLongPollAndCursorStayRejectedBeforeCustomHandler` (`verifyNoInteractions`); code read of `rejectDeliveryVersion`, long-poll gate, cursor gate; client `observe` cursor rejected before I/O (CT) | pass |
| 17 | Existing-entry-point matrix: unary, streaming, no-cursor subscribe; cross-entry taint -> local rejection before I/O; both `sendInput` and `sendInputObserved` | PC matrix; E2E `unaryStreamingAndNoCursorSubscribeReduceTheSameCommittedStamps` | pass |
| 18 | Ordinary entry points and finality | E2E unary/streaming/subscribe scenarios; stream closes on final state (older observers complete on `completed`) | pass |
| 19 | No HTTP live-exchange work; no Phase 4/5/6 or T13 claim | production diff has no live, replay, cursor or long-poll code | pass |
| 20 | Scope and rules | no shared status file edited; no star imports; no new unused import (Stage-1 import-review check, unchanged tests apart from `Phase3RestMutationTest` whose new imports are all used); Java 17 syntax | pass |
| 21 | Plan checks reproducible | see "Evidence" | pass (reuse, not re-run) |

### Evidence reused, with provenance

I ran no Maven command. Per the instruction I inspected existing logs and hashes.

| Check | Source | Result | Independent? |
| --- | --- | --- | --- |
| Plan check 2 + NoUA on final test source | `check2-both.log`, `check2-final.log` (implementer, 10:30-10:32Z) | 22/0/0/0 and 4/0/0/0; surefire XML shows 22 cases, no `<skipped>` | implementer; hashes match the candidate |
| Plan check 1 on the candidate production | `/tmp/p3-t18-import-review-logs/check1.log` (previous reviewer, 10:09-10:10Z, exit 0): `RestHandlerTest` 104, REST `Phase2PublicClientTest` 22, REST `Phase3ClientGenerationTest` 13, JSON-RPC 19 + 7; 0 failures/errors/skips | previous reviewer, own private repo | independent of the implementer; inputs unchanged since (`git diff 0c9c0ee52 b26ba381c` has no such path) |
| Plan check 1 (earlier) | `green-check1-final.log` (implementer 09:43Z), first reviewer's run, same counts | yes | reused |
| Full `tests/multiversion/rest,reference/rest -am verify` | `/tmp/p3-t18-logs/green-full-rest2.log` (implementer, ~09:09-09:15Z) | BUILD SUCCESS. multiversion REST **172 run, 0 failures, 18 skipped**; reference/rest 309/0/0/27 skipped; compat03 reference/rest 200/0/0/27 skipped; `extras/http-client-vertx` 91/0/0/3 skipped | implementer only; the later `0c9c0ee52..b26ba381c` change affects only `Phase3RestMutationTest`, whose results are in the 10:30-10:32 logs; production hashes equal the pre-run values (import review mtime check). I did not independently re-run it. |
| `client/base` | `clientbase-a.log`, `green-clientbase-all.log` | `Phase3RestPublicClientTest` 18, `Phase3JSONRPCPublicClientTest` 18; full 219/0/0/0 | implementer; first reviewer re-ran `Phase3RestPublicClientTest` 18/0/0 |
| JSON-RPC/gRPC multiversion `test-compile` | `green-consumers-compile.log` | BUILD SUCCESS | implementer; the two consumer modules do not change (`git diff` empty) |
| RED provenance | `red1a`, `red1b`, `red2`, `red3` logs | not opened | provenance of the implementer's claims only |

**All recorded skips, inspected (none counted as passes):**

- `MultiVersionRestTest` 9 and `MultiVersion_v0_3_RestTest` 9 (the 18): surefire XML shows `TestAbortedException: Assumption failed:
  JSONRPC-specific test` for nine named JSON-RPC malformed-request/Accept-header tests in each class. They are inapplicable on REST,
  unchanged since the T17 baseline (146 run, 18 skipped), and exist in classes this task does not touch.
- Reference/rest `QuarkusA2ARest{Android,Jdk,Vertx}Test` 3x9 = 27 and compat03 reference/rest 3x9 = 27: same reason
  (`JSONRPC-specific test`), read from the surefire XML.
- `VertxA2AHttpClientSSETest` 3: `Assumption failed: Implementation does not support SSEParserConfig` (three named tests).
  Unrelated to T18.
- The earlier records said only "18 skipped". The whole reactor skipped 18 + 27 + 27 + 3 = 75, all assumption-based as above.
- `Phase3RestMutationTest`, `Phase3RestNoUserArtifactsTest`, REST client tests, `RestHandlerTest`: **0 skipped**.
- Nothing in T18 depends on a skipped test. A14 live Docker/T13 evidence is not part of these runs and is not claimed.

### D6 evaluation (separately; not called fixed)

**What the record says.** `decisions-T18.md` D6: the failure `IOException: fixed content-length: N, bytes received: 0` was seen once in
a full `-am verify`; a non-Maven repro at the `JdkA2AHttpClient` level shows it when the error callback signals and then cancels
(`AbstractSSEEventListener.onError`/`failObservation` order) and the next request is issued on the same client; the cause is in
shared pre-existing code; no fix was made; owner "T20 / shared-transport review"; the per-case transport in
`Phase3ClientGenerationTest` is isolation only.

**What I verified.**

- The repro source in the evidence folder is byte-identical to the one that produced the logs (sha256 above) and does what the
  record says: one shared `JdkA2AHttpClient`, a status-aware SSE call that receives a 404 or 409 error body, an error callback that
  releases a waiter and then (mode `CANCEL_AFTER_SIGNAL`) cancels, and the waiter issuing the next request. Modes `NO_CANCEL` and
  `CANCEL_BEFORE_SIGNAL` are controls. The order it models equals `AbstractSSEEventListener.onError` and `failObservation`
  (`observation.fail(...)` first, then `future.cancel(true)`, lines 88-100 and 162-170).
- The three modes' totals in `repro-runs.log` add up as claimed for the controls: `CANCEL_BEFORE_SIGNAL` 1500+1500+4000+300 = 7300
  with 0 failures; `NO_CANCEL` 295+294+712+300 = 1601 with 0. `CANCEL_AFTER_SIGNAL` is 1500+1500+4000+300 = 7300 iterations (14 600
  requests).
- **Recorded discrepancy (Low):** the per-run counters for `CANCEL_AFTER_SIGNAL` sum to **8** failures (0 + 1 + (2+1) + (2+2)), but
  `decisions-T18.md` and `progress-T18.md` say **7**. The 300-iteration run is also not file-backed: the log reproduces it "from
  console" with a truncated sample list. The file-backed runs alone give 4 failures in 7000 iterations. The conclusion does not
  depend on the exact count (about 0.05% of requests versus 0 of about 17 800 control requests; the chance of 0 in 14 600 control
  requests at that rate is roughly 3 in 10 000), but the record should be corrected.
- The mechanism (JDK `FixedLengthBodyParser` returns the connection before `onComplete`, and our consumer runs inside `onComplete`)
  is a hypothesis from JDK source reading and is labelled as such by the record. `/tmp/p3-t18-fix-import-logs/jdksrc/` holds the
  source copy; no JDK debug trace was taken. I did not independently validate the JDK interleaving.
- **Unchanged shared code:** `git diff 827102e1f b26ba381c` is empty for `http-client` and `client/transport/spi`. T18 did not
  introduce the cause. T18 does add an entry (`observe`) and a test that reach it, and it changed D4 (a start failure now reaches
  `errorConsumer`), which does not alter the ordering.
- **Isolation:** each case uses `new JdkA2AHttpClient()`, which builds its own `HttpClient`, so a late cancel in one case cannot
  reach another transport. The test comment in `Phase3ClientGenerationTest` ("raced with the peer closing it") is stale relative to
  the diagnosis (client-side late cancel); it should read as the client-cancel explanation. Cosmetic.

**Impact, stated more carefully than the record.** The record says "no wrong stamp, swallowed typed error or false success was observed".
That holds for the REST fixtures. In the repro, `second#222` is a **409 typed-mismatch answer replaced by an I/O failure** (response
headers had arrived: the server processed the request). For a follow-up *mutating* request that would be an indeterminate outcome
surfaced as an I/O error, not a typed mismatch. It is not silent, the SDK never retries, and no stamp is fabricated, but the typed
error is lost. The repro only exercises SSE follow-up requests; a unary follow-up on the same client was not tested. The default
public REST client uses the JDK client, so this is an exposed existing path. The Vert.x client used by the reference fixtures
never sees it.

**Can it legitimately stay non-blocking for T18? Yes, on these conditions:**

1. The T18 acceptance text does not name it, and nothing in the T18 slice changes the cause; it is rare, bounded and in shared
   pre-existing transport code that the T18 review boundary says must return to its owning review ("shared-core corrections return to
   their owning review boundary"). A fix would change every HTTP-error SSE path; the proposed reorder (cancel before signal) is
   empirically clean in the repro but unverified as a fix because the cancelled call's completion listener in
   `RestTransport.startSubscription` could then report a `CancellationException` before the typed error. Making that change inside
   T18 would be an unsafe shared change. Declining it is correct.
2. It is recorded as OPEN, reproduced, not fixed, distinct from the Android SSE intermittent. The user authorized the recommended
   choice, which was bounded diagnosis; that is documented in `decisions-T18.md`.
3. Required follow-ups (not import blockers): (a) the developer names the owning slot. "T20" is the phase gate and verification
   task (`implementation-plan.md` T20 has no transport-fix scope), so it is not by itself a fix owner. An existing-slot decision or a
   dedicated shared-transport task is needed; (b) correct the 7-vs-8 tally and note the 409-replaced-by-IOException sample; (c)
   until fixed, a full-reactor or `clean install` flake of this signature must not be waved away or reported as a pass without
   rerun evidence, and the T20 gate must say so; (d) optionally add a unary follow-up case to the repro.

I did not find a concrete blocker, missing evidence for a T18 acceptance bullet, or an unsafe shared change in D6's handling.

### Findings, with severity

No blocking finding.

| ID | Severity | Where | Finding | Disposition |
| --- | --- | --- | --- | --- |
| F1 | Medium (risk, non-blocking) | `decisions-T18.md` D6; `JdkA2AHttpClient`/`AbstractSSEEventListener` | Open shared-transport risk: late cancel after an HTTP-error SSE response can break a prompt follow-up request on the same JDK client (409 -> I/O failure). Reproduced, not fixed, no owner slot named beyond "T20". | Accept for T18 import; developer to name the owner/slot; keep on the open-risk list. |
| F2 | Low | `evidence-T18-D6/repro-runs.log`, `decisions-T18.md`, `progress-T18.md`, handoff | Tally 7 stated vs 8 by the recorded counters; 300-iteration run only "from console"; impact sentence omits the replaced-typed-error sample and the untested unary follow-up. | Correct the record when next touched; do not rewrite this review's evidence. |
| F3 | Low | `Phase3ClientGenerationTest.java:230-232` | Test comment explains the flake as a peer-close race, contrary to the diagnosis. | Cosmetic; optional follow-up. |
| F4 | Low | `Phase3RestMutationTest` finite-demand hook | SSE framing, route and socket are outside the finite-demand observer (S1-L1); no 0.3 projection probe (S1-N1); older-observer queue release not asserted (S1-N2). | Accepted limits. |
| F5 | Low | `SSEEventListener.java:87` (N2 of the first review) | A status-only in-stream envelope maps with status 500 and reports 500 instead of the envelope's code. Never invents a typed error. | Accepted; optional follow-up (pass the numeric `code`). |
| F6 | Low | `SSEEventListener.isHttpErrorEnvelope` (N1) | Heuristic discriminator (numeric `code` or `details`); an unknown future variant carrying an `error` object with `details` would be treated as an envelope; frames are parsed twice. `StreamError` string-code frames unaffected (`Phase2PublicClientTest...KeepsStreamErrorAsLocalRejection` unchanged). | Accepted. |
| F7 | Low | `RestHandlerTest` selected-1.0 assertion | `"UNSUPPORTED_OPERATION" or "Unsupported"` is looser than the get/list assertions; `verifyNoInteractions` protects the key behaviour. | Accepted (N6 remainder). |
| F8 | Info | `Phase3RestPublicClientTest`, `RestHandlerTest` | int64 beyond 2^53 is covered for client decode only. | Accepted (N5). |
| F9 | Info | shared fixture | Sleep-based negative observations inherited from T17. | Accepted. |

### Retained limitations (none claimed as passed)

- **N9** (client message-role validation of the input message role) stays with T20; no role validation is claimed. The "role"
  rejection exercised here is the artifact origin/role rejection, not N9.
- The Android SSE cancellation intermittent is user-deferred and untouched; no passing run proves anything about it. D6 is a
  different item and is not conflated with it.
- No HTTP live exchange, cursor or replay, long poll, or delivery-version support; deferred gates are retained and tested.
- No T13 live PostgreSQL/Kafka gate, no Java 17 `mvn clean install`, no Phase 4/5/6 claim; T20 phase audit outstanding. The
  publication-recovery path is opt-in and the JPA/extras modules are not covered by this slice.
- The lost-publication hook is store-only (`TestUtilsBean.saveTask`) and zero/equal taint is controlled-peer only, as accepted for T17.
- Full-reactor, client/base and consumer compile evidence is the implementer's earlier run plus earlier reviewers' re-runs; I did not
  repeat it.

### Decisions for the developer (morning)

1. **Import T18 as `b26ba381c`?** Review says yes: ACCEPTED with F1-F9 non-blocking. The shared status rows and
   `implementation-progress.md` still need the developer's separate update; this review changes none.
2. **D6 owner/slot:** pick one (an existing shared-transport owner, a new small task, or T20 with an explicit scope). T20 as written is a
   gate, not a fix task. Until then keep D6 on the open-risk list.
3. **Record corrections (optional, any time):** D6 tally 8 not 7, the 409 -> I/O-failure sample and the untested unary follow-up;
   the stale test comment (F3). Past reviews and logs stay untouched.
4. **Optional hardening, not required for T18:** a 0.3 projection probe, a queue-release assertion for older observers, and
   passing the envelope's numeric `code` in `SSEEventListener` (F5).

## Time

Start 2026-11-27 10:36 UTC; original deadline 12:36 UTC; the authorized extension (to 14:36 UTC) was not used. Final HEAD and a
clean tree were re-checked at 10:42:05Z, immediately before this file was written.

## Final disposition

**ACCEPTED** for import of `b26ba381c84880930225b8bcbb57d9b2a0b3ef8f`, with the non-blocking findings and the open D6 risk recorded
above. Stage 1: ACCEPTED, no correction needed. Stage 2: ACCEPTED, no blocking defect or evidence gap.
