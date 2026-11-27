# P3-T18 progress — REST production end-to-end mutation slice

- Base commit: `827102e1f170d7ca5aa8d9aa8f72ee8045f4ca2e` (equals `origin/support/a2a-1.1.0` after fetch); branch `work/p3-t18`.
- Assignment start: 2026-11-26 23:13:49 UTC. Original backstop 2026-11-27 01:13:49 UTC; one extension to 03:13:49 UTC
  also elapsed while the session was idle (work stopped, nothing was run after the lapse until the developer resumed).
- **Resumed by the developer at 2026-11-27 08:49 UTC ("let's pick up from where we dropped off"). Treated as the one
  explicit extension: new backstop 2026-11-27 10:49:51 UTC.** `date -u` is authoritative.
- Status: in progress, no commit yet. No shared status file (`task-list.md`, `implementation-progress.md`, `bob-progress.md`,
  `codex-progress.md`) edited. T19 not touched, T20 not started, no push.
- Model: requested = Bob's configured model; observed = identifier unavailable, no telemetry. Sol/Terra/Luna not claimed, Astra not used.
- Environment: Java 17, Maven online, `-Dmaven.repo.local=/tmp/p3-t18-m2`, logs `/tmp/p3-t18-logs/`, no root `test.log`.

## Evidence log (commands and results appended as they run)

- check1-c (`-pl transport/rest,client/transport/rest -am -Dtest=RestHandlerTest,Phase2PublicClientTest,Phase3ClientGenerationTest`):
  BUILD SUCCESS; RestHandlerTest 104/0 fail/0 skip, REST Phase2PublicClientTest 22, REST Phase3ClientGenerationTest 11 (before D5 test),
  plus JSON-RPC Phase2PublicClientTest 19 and Phase3ClientGenerationTest 7 pulled in by `-am`.
- check2-a (`-pl tests/multiversion/rest -am -Dtest=Phase3RestMutationTest,Phase3RestNoUserArtifactsTest verify`): 26 run, 7 failed
  (6 = in-stream error envelope decoded as StreamError, see D5; 1 = raw malformed artifact status 422 not 400, see D3).
- check2-b (same, plus `Phase3RestNoUserArtifactsTest`, after D5 fix and 422 assertion): Phase3RestMutationTest 22/0/0,
  Phase3RestNoUserArtifactsTest 4/0/0, REST client Phase3ClientGenerationTest 12. BUILD SUCCESS.
- client/base (`clientbase-a.log`): Phase3RestPublicClientTest 18, Phase3JSONRPCPublicClientTest 18, Phase2RestPublicClientTest 8,
  ExistingOrdinaryEntryPointReductionTest 31; all pass, no skips. Full `-pl client/base -am test`: 219 run, 0 failures/skips.

## RED evidence (production reverted to HEAD one file at a time, then restored; logs in /tmp/p3-t18-logs/)
- `red1a-resthandler.log`: old `RestHandler`, `RestHandlerTest`: 104 run, 3 failures (artifact-only/guarded unary, streaming
  guards, timelineLength get/list all rejected with UNSUPPORTED_OPERATION).
- `red1b-e2e.log`: old `RestHandler`, e2e: Phase3RestMutationTest 22 run, 6 failures + 4 errors; NoUserArtifacts 4 run, 1 failure.
- `red2-sse.log`: old `SSEEventListener`: in-stream HTTP error envelope test fails (`Malformed known protocol content`);
  `check2-a.log` shows the same defect failing 6 streaming e2e tests.
- `red3-observe.log`: old `RestTransport`: `Phase3ClientGenerationTest` 12 run, 8 errors (`Transport does not support observe`).

## GREEN evidence (final code; `-Dmaven.repo.local=/tmp/p3-t18-m2`, logs in /tmp/p3-t18-logs/)
- Plan check 1 (`green-check1.log`): BUILD SUCCESS. RestHandlerTest 104/0/0 skip; REST Phase2PublicClientTest 22; REST
  Phase3ClientGenerationTest 12; (-am also ran JSON-RPC Phase2PublicClientTest 19 and Phase3ClientGenerationTest 7).
- Plan check 2 (`green-check2.log`): BUILD SUCCESS. Phase3RestMutationTest 22/0/0.
- Full `-pl tests/multiversion/rest,reference/rest -am verify` (`green-full-rest2.log`): BUILD SUCCESS, multiversion REST
  172 run, 0 failures, 18 skipped (T17 baseline 146/18 skipped + 22 + 4 new; skips are the pre-existing ones).
  A first full run (`green-full-rest.log`) failed once on the D6 intermittent; recorded, not hidden.
- Consumers `-pl tests/multiversion/jsonrpc,tests/multiversion/grpc -am test-compile`: BUILD SUCCESS.
- Android SSE intermittent failure remains deferred (not touched); N9 message-role validation remains T20.

## Independent review (fresh-context Bob, tmux session `p3t18-review`, 2026-11-27 ~09:30-09:50 UTC)
- Brief: `reviews/P3-T18-brief-1.md`; result: `reviews/P3-T18-review.md` — verdict **ACCEPT WITH NON-BLOCKING**, 0 blocking, 7 non-blocking.
  The reviewer re-ran plan check 1, plan check 2 (+NoUserArtifacts) and the client/base REST matrix: all green.
- Disposition of non-blocking findings: N6 (unused import, FQN imports) and N5 (int64 beyond 2^53) fixed test-only
  (new `int64GenerationsBeyondDoublePrecisionSurviveTheStringEncodingExactly`; REST client Phase3ClientGenerationTest now 13;
  `green-check1-final.log` BUILD SUCCESS, RestHandlerTest 104/0/0). N2 (envelope code) not changed: consistent with the legacy
  reader, typed reasons win, status-only never types. N1, N3, N4, N7 recorded as accepted limits (see handoff).
- No blocking finding existed, so no targeted re-review or fresh full review was triggered; the post-review change is test-only.
  The developer may still order a further review.
- Deadline: resumed backstop 2026-11-27 10:49:51 UTC; work completed before it.
