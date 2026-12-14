# T07b R6 implementation report — test-fixture-only follow-up

**Status:** Complete; committed on `phase5/T07b-fixture-r6`; branch staged in the local `a2a-phase5.git`.

## Assignment and base

- Scope: separate test-fixture-only T07b R6 follow-up for the Phase 5 draft. Fresh worktree
  `/home/agentuser/t07b-r6` created from exact local branch `phase5/T07b-draft-v2`.
- Base verified before any change: SHA `1fca387740e39677147c26b2e3d689098d32bced`,
  tree `100bb1a2b3e0b966b6d4010d1e25355322fd2daf`
  (`git rev-parse phase5/T07b-draft-v2` / `phase5/T07b-draft-v2^{tree}`), commit subject
  `fix(grpc): validate live opener artifact task identity before dispatch`.
- Runtime model: EnMaaS GLM 5.3 (`rits/zai-org/glm-5-3`, provider `enmaas`) for the whole
  assignment; no other model, subagent or worker was dispatched. Astra was not selected.
- Two-hour cap and three-attempt checkpoint tracked; no Sol diagnosis checkpoint was needed
  (the defect was fixed within the first substantive fix iteration; the two intermediate
  selector failures below are routine test corrections, not failed fix attempts).

## Verified affected paths

The reported concern was verified against actual code paths in `tests/multiversion/grpc`
(only; no other module was modified):

1. `Phase5GrpcLiveWireProbe.key(LiveOpenParams)` computed
   `opener.input().message().messageId()` unconditionally. `SendInputParams.message()` is
   `@Nullable` and artifact-only openers (message `null`, non-empty `artifactUpdates`
   targeting one consistent existing task) are supported by the client `GrpcTransport`
   and the server `GrpcHandler` since the R3 correction. Any artifact-only opener therefore
   dereferenced the missing message and threw `NullPointerException`.
   Affected callers:
   - `Phase5GrpcLiveWireProbe.expect(...)` — test-side trace registration;
   - `RequestContextProbeDecorator.open(...)` → `Phase5GrpcLiveWireProbe.attached(...)` and
     `RequestContextProbeDecorator` close → `exchangeReleased(...)` — the server-side
     decorator path of every artifact-only live open in the fixture app.
     The decorator itself performs no message dereference and needed no change; its
     affected paths route through the probe's `key`.
2. `Phase5GrpcLiveWireProbe.key(StreamRequest)` (SEND_MESSAGE case) read
   `frame.getSendMessage().getMessage().getMessageId()`. For an artifact-only wire opener
   `message` is unset and protobuf returns the default `Message`, so every artifact-only
   opener hashed to one shared empty key `send\u0000` (`claimTrace` cross-claim risk).
3. `Trace.recordSubsequent(StreamRequest)` added `""` to `subsequentMessageIds` for
   artifact-only subsequent frames (default proto `Message`), polluting the message-id
   control.

`RequestContextProbeDecorator`'s `onGetTask` probe lists and its forwarding of the input and
observe boundaries are unaffected; the subscribe (`subscribe\u0000<taskId>\u0000<generation>`)
and message (`send\u0000<messageId>`) key controls are preserved unchanged.

## Fix (test fixtures only)

`Phase5GrpcLiveWireProbe` only:

- `key(LiveOpenParams)`: artifact-only openers are keyed by their updates' target task
  (`artifact\u0000<taskId>`, consistent task and non-blank IDs already guaranteed by
  `SendInputParams` validation and the R3 raw-ingress rule). Message-bearing openers keep
  the `send\u0000<messageId>` key; subscribe openers keep the subscribe key.
- `key(StreamRequest)`: an unset proto message is detected with `hasMessage()`; the key is
  the first artifact update's task ID on the wire, matching the `LiveOpenParams`-side key so
  `claimTrace` matches the trace registered by `expect`. A wire opener with neither message
  nor updates (already rejected at raw ingress) hashes to a distinct
  `send\u0000malformed` bucket, mirroring the existing `PAYLOAD_NOT_SET` → `"unset"`
  handling instead of the shared empty key.
- `Trace.recordSubsequent`: message IDs are recorded only for message-bearing frames.

No protocol framing, no production code, no fabricated receipts, no public exposure; the
module's public-fixture registration, admission and message/subscribe controls are
untouched.

## Regression coverage

New focused test
`Phase5GrpcLiveTest#artifactOnlyOpenersBindTheirOwnTraceWithoutAMessageReference`
(public SDK duplex fixture against the T06 private tuple):

- opens a message opener, then registers a trace for an artifact-only opener via `expect`
  (the exact path that previously threw `NullPointerException`);
- asserts the wire opener frame is claimed by its own per-task trace (`awaitOpener`,
  `openerFrames == 1`) rather than a shared empty bucket;
- asserts the server exchange binds the existing task through the decorator
  (`awaitAttached`, `attachedTaskId == baseline.id()`), with the opening handle left
  uncorrelated (`isDone() == false`) as the artifact opener has no message reference;
- sends an artifact-only subsequent batch and asserts exactly one subsequent frame, no
  empty entry in `subsequentMessageIds`, and that no wire frame of the exchange carries a
  proto message;
- closes the session and asserts `awaitReleased` (the decorator release path).

## Verification (exact commands and results)

Working directory `/home/agentuser/t07b-r6`; all selectors finite; test output redirected to
files by the build (Surefire reports under `tests/multiversion/grpc/target/surefire-reports/`).

1. Worktree creation and base verification:

   ```
   git -C /home/agentuser/a2a-java worktree add /home/agentuser/t07b-r6 \
       -b phase5/T07b-fixture-r6 1fca387740e39677147c26b2e3d689098d32bced
   git rev-parse HEAD            -> 1fca387740e39677147c26b2e3d689098d32bced
   git rev-parse HEAD^{tree}     -> 100bb1a2b3e0b966b6d4010d1e25355322fd2daf
   ```

2. Reactor test-compile of the module and its dependencies (exit 0):

   ```
   mvn -q -pl tests/multiversion/grpc -am test-compile -DskipTests -Dmaven.test.skip=false
   ```

3. RED evidence — probe fix reverted (`git checkout HEAD -- Phase5GrpcLiveWireProbe.java`),
   new test run (1 error, exit 1), then the fix restored via the saved patch:

   ```
   mvn -q -pl tests/multiversion/grpc -am test \
       -Dtest='Phase5GrpcLiveTest#artifactOnlyOpenersBindTheirOwnTraceWithoutAMessageReference' \
       -Dsurefire.failIfNoSpecifiedTests=false
   ```

   ```
   Tests run: 1, Failures: 0, Errors: 1, Skipped: 0
   java.lang.NullPointerException: Cannot invoke "org.a2aproject.sdk.spec.Message.messageId()"
       because the return value of "org.a2aproject.sdk.spec.SendInputParams.message()" is null
       at ...Phase5GrpcLiveTest.artifactOnlyOpenersBindTheirOwnTraceWithoutAMessageReference:755
   ```

4. GREEN — same selector with the fix (exit 0):
   `Tests run: 1, Failures: 0, Errors: 0, Skipped: 0`.

5. Finite module selector — the full public-fixture class, covering the existing message and
   subscribe controls (exit 0):

   ```
   mvn -q -pl tests/multiversion/grpc -am test -Dtest='Phase5GrpcLiveTest' \
       -Dsurefire.failIfNoSpecifiedTests=false
   ```

   ```
   Tests run: 5, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 20.39 s
     -- in org.a2aproject.sdk.tests.multiversion.grpc.Phase5GrpcLiveTest
   ```

Intermediate selector failures during development (retained here as evidence, routine test
corrections rather than separate failed attempts): the first run rejected the opener with
wire evidence `INVALID_ARGUMENT: Cannot append to an artifact that does not exist` (the
opening update must create the artifact, `append=false`), and the second returned
`NOT_SENT` for the follow-up batch (`maxPendingInputs(1)` is permanently occupied by the
uncorrelated artifact-only opening handle; raised to 2).

## Skips and limits

- One finite relevant selector was run per instructions; the raw-wire handler evidence for
  the R3 opener-identity rules already exists in `reference/grpc` and
  `client/transport/grpc` and was not rerun from this assignment.
- Other selectors in the module (public evidence, cancellation, long-poll, Phase 3/4
  subsets, docker-gated tests) were not run; nothing in this change reaches them
  (their probe usage is limited to the decorator's `onGetTask` lists, which are unchanged).
- Runtime model telemetry was not observed and is not claimed; the session's configured
  model is recorded above instead.

## Result

- Branch `phase5/T07b-fixture-r6`, commit
  `fix(test): key artifact-only live openers in the multiversion gRPC probe`
  (Conventional Commit, authorized, no issue reference).
- Files changed: `Phase5GrpcLiveWireProbe.java` (fixture), `Phase5GrpcLiveTest.java`
  (focused regression coverage), this report.
- Staged only the same branch in the local bare repository
  `/home/agentuser/a2a-phase5.git`; no GitHub or external push, no bundles, no other
  worker dispatch.
