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

## Pre-import correction: review B1 (fixed) and D6 (diagnosed, handed off)

- Assignment: 2026-11-27 10:18:32 UTC, original deadline 12:18:32 UTC; the authorized further two hours (to 14:18:32 UTC) were
  **not needed**. Finished about 10:40 UTC. Model: configured IBM Bob, observed ID unavailable; no Sol/Terra/Luna claim; Astra not
  used; no nested agents, Serena, push, PR, T19/T20 work. The `p3-t18` tmux session (user-owned) was not touched.
- Start state verified: HEAD `0c9c0ee527eecdf04336c5167b544b632977246f`, branch `work/p3-t18`, only untracked file
  `reviews/P3-T18-import-review.md` (sha256 `6bfd1c2aa13934a0d6a9c0acfa3c39377fd1a0312ea530b243844ca68044f03b`, preserved byte-for-byte).
- Environment: Java 17.0.20.1, private repo `-Dmaven.repo.local=/tmp/p3-t18-fix-import-m2`, logs `/tmp/p3-t18-fix-import-logs/`,
  every Maven command `timeout -k 30 1200`, serial, `-am`, no root `test.log`.

### Changes
- Only test code changed: `tests/multiversion/rest/.../Phase3RestMutationTest.java` (sha256
  `78396ec9cfcfc811557a01cbce6aaee363e3250dca0db3553b79044dae15f912`). Production, `Phase3MutationScenarios`
  (`7ca4ca10...19677a8`) and `Phase3OldObserver` (`009fe5ec...cbcf4`) are unchanged. See `decisions-T18.md` D7.
- Production sources at test time (identical to the reviewed candidate): `RestHandler.java` `cd5d11ed6e5d3782d7571b4ca466eff8cef165b8829bf4a075e50b44ef32d3d7`,
  `RestHandler_v0_3.java` `1e64b99fbb5fefa086d1e6e4e10fba0d2b4ef4b325e60c746d14ef3672baeb2b`.

### Commands and results
1. `check2-a.log`: plan check 2, **COMPILATION ERROR** (the 0.3 handler's nested `HTTPRestResponse` is a different type); routine
   repair, not a substantive failed attempt.
2. Plan check 2 (exact plan text plus private repo), `check2-b.log` 10:22:35-10:23:35Z:
   `timeout -k 30 1200 mvn -B -ntp -Dmaven.repo.local=/tmp/p3-t18-fix-import-m2 -pl tests/multiversion/rest -am -Dtest=Phase3RestMutationTest -Dsurefire.failIfNoSpecifiedTests=false verify`
   -> BUILD SUCCESS, `Phase3RestMutationTest` 22 run, 0 failures, 0 errors, **0 skipped**.
3. RED probes (temporary production edits, restored via `git checkout --`, hashes re-verified; same command with
   `-Dtest='Phase3RestMutationTest#older*Observer*'`): `probeA.log` (no projection in `RestHandler`) -> 2 run, **1 failure**
   (`older10`: "1.0 frames 19 must be fewer than the 18 committed generations"); `probeB.log` (no `request(1)` after `tube.send`
   in both handlers) -> 2 run, **2 failures** ("observer must progress to the end", snapshot frame only).
4. Final plan check 2 on the restored sources, `check2-final.log` 10:30:34-10:31:41Z, same command as 2: BUILD SUCCESS, 22/0/0/0.
   `older10Observer...` 20.16 s, `older03Observer...` 19.95 s (class total 54.8 s, the same as the pre-correction runs, 54-56 s).
5. `check2-both.log` 10:31:49-10:32:53Z: same with `-Dtest=Phase3RestMutationTest,Phase3RestNoUserArtifactsTest`: BUILD SUCCESS,
   22 + 4 = 26 run, 0 failures, 0 errors, 0 skipped.
6. D6 repro (non-Maven): `java -cp <classpath.txt> D6Repro.java <iterations> <budgetMs> [MODE]`; evidence in `evidence-T18-D6/`.
- **Not rerun, inputs unchanged** (no claim of a new execution): plan check 1 (`RestHandlerTest` 104, REST `Phase2PublicClientTest` 22,
  REST `Phase3ClientGenerationTest` 13; JSON-RPC 19 + 7), `client/base` matrix, the full `tests/multiversion/rest,reference/rest -am verify`
  (172 run, 18 skipped, pre-existing inherited skips; recorded earlier, not independently inspected), JSON-RPC/gRPC `test-compile`.
  The only changed file is a test of `tests/multiversion/rest`, so the full reactor was not mechanically repeated.

### Disposition
- B1: fixed test-only; real `RestHandler`/`RestHandler_v0_3` publishers with one-at-a-time demand and older-client wire decoding;
  discriminating probes RED. No production defect found. **Not claimed accepted**: a fresh independent affected-diff re-review and
  a fresh full review must precede import.
- D6: reproduced at `JdkA2AHttpClient` level (7 failures in 14 600 requests with signal-then-cancel; 0 in 14 600 cancel-then-signal;
  0 in 3 202 without cancel); mechanism supported by JDK source reading; fix is in shared code, so **open risk, owner T20**, not fixed.
  Details and the exact hedging are in `decisions-T18.md`.
- Still open (unchanged): N9 message-role validation (T20), Android SSE intermittent (user-deferred), N2 status in the envelope
  fallback, T13 live gate, Java 17 `mvn clean install`, T20 phase audit. SSE text framing/socket are outside the finite-demand
  observer (D7).
