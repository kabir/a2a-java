# P4-T09 independent review (Phase 4, T01..T09)

- Branch `support/a2a-1.1.0`, HEAD `623b95bb` (T08), plus the uncommitted P4-T09 working tree.
- Phase 4 range reviewed: `9cfa003a..623b95bb` (116 files, +16552/-326) and the T09 working tree.
- Reviewer role: independent, read-only. I ran no build, test, Docker or Maven command.
- model identity: not verifiable in this sandbox
- I do not claim a Sol audit. I make no claim about which model produced the work under review.

## Verdict: ACCEPT WITH NOTES

No blocker found. P4-T09 contains no production change. The new tests assert what the handoff says, with the caveats in F5 to F8. The gate numbers are internally consistent but I could not reproduce them. There are 6 should-fix items. Fix or explicitly waive them before the Phase 4 checkpoint is treated as final. None of them needs a production change to be honest. Most need documentation, or one extra run.

## Findings

### F1 (note, check A: confirmed) T09 has no production change
- `git status` / `git diff HEAD --stat` show:
  - Modified: `P4-T08.md`, `docs/content/dev/{client,configuration,server}.md`, and 5 test files (`PushNotificationSenderTest`, `Phase4GRPCAuthenticatedLongPollTest`, `RequestContextProbeDecorator`, `Phase4ScenarioSupport`, `GrpcHandlerTest`).
  - Untracked: `QuarkusGrpcHandlerLongPollExecutorTest`, `Phase4GRPCLongPollCapacityTest`, `Phase4RESTLongPollCapacityTest`, and the evidence docs (`api-migration.md`, `verification.md`, `evidence/`, `checkpoints/`, `handoffs/P4-T09.md`).
- No file under `src/main` is modified or untracked. No `pom.xml` is changed. No released `docs/content/<version>` folder is touched. `docs/data/versions/dev.yml` is untouched.
- The mtimes of the T09 test files (16:11 to 16:25Z) are all before the full build started (16:35:57Z). The gate therefore ran on the final tests.
- Minor: the T09 edits to the already-accepted `handoffs/P4-T08.md` append a third cell `| *(P4-T09: ...)*` to two-column table rows, which breaks the table rendering (note). Editing an accepted handoff is allowed here, but put the addenda in a separate paragraph.

### F2 (should-fix) Header-less delivery version changed behaviour, and neither api-migration.md nor the docs say so
- Evidence:
  - `DefaultRequestHandler.deliveryRequestVersion` maps a missing or blank `A2A-Version` through `ServerVersionPolicy.resolveVersion`, which gives 0.3.
  - Before Phase 4 a null version produced `1.0` in the stores.
  - gRPC passes null (no header). Header-less gRPC webhook configs are now enrolled as 0.3. They need the compat-0.3 formatter module on the classpath (see `handoffs/P4-T04.md` around lines 193-198).
- `api-migration.md` row 3 describes the 0.3 rule but not this default change. It does not say who is affected: gRPC clients and header-less REST/JSON-RPC clients that register push configs.
- A silent change of the stored delivery payload shape is a migration item. Add a row and a docs sentence.

### F3 (should-fix) The "0.3 callers cannot send currentGeneration / delivery version" guard is asymmetric, and the docs claim is unproven
- Evidence:
  - REST and gRPC reject `currentGeneration` and the delivery version for every policy other than V1_1.
  - JSON-RPC rejects only when the policy is V1_0 (`transport/jsonrpc/.../JSONRPCHandler.java:954, 963, 976, 986, 993`).
  - The gRPC cursor rejection is V1_0 only, via the else-branch (`GrpcHandler.java` ~569-575). `api-migration.md` row 6 says "gRPC != V1_1", which is imprecise for the cursor.
  - `reference/jsonrpc/.../A2AServerRoutes.createCallContext` (~line 703) throws for V0_3 only when an interface registration is non-null. A header-less request on a server without registrations can therefore reach `JSONRPCHandler` with a V0_3 policy, where `currentGeneration` and the delivery version are not rejected.
- `docs/content/dev/server.md` says 0.3 callers cannot send these. I found no test of that, and by my reading the JSON-RPC code does not guarantee it.
- Either align JSON-RPC with REST/gRPC (a production change, so it needs a developer decision), or narrow the sentence and row 6 to what is tested.

### F4 (should-fix) `max-waiters` vs worker-pool sizing, and unbounded queued reads, are missing from the deferred and known-limits list
- Evidence:
  - `reference/grpc/.../QuarkusGrpcHandler.getLongPollExecutor()` runs gRPC long-poll reads on `Infrastructure.getDefaultWorkerPool()` wrapped in a `ThreadContext`.
  - A long-poll holds a worker thread for up to `max-wait` (30 s by default).
  - Only registered waiters count toward `a2a.long-poll.max-waiters` (default 1024). Reads that are queued in the executor and not yet registered are not counted, so they are unbounded.
  - To my knowledge the Quarkus default worker pool (about max(8 x cores, 200)) is smaller than 1024. I could not verify this. The repo sets no thread-pool property.
  - So authorised callers can occupy all worker threads that REST, JSON-RPC and gRPC `@Blocking` handlers share.
- `deferred-and-known-limits.md` and the docs only say to size `max-waiters` with the other blocking work in mind. D1/C2 do not describe starvation.
- Add an entry (C-section, "blocks Phase 5": No, but a production sizing risk). Add a docs warning that the safe `max-waiters` is well below the worker-pool size.

### F5 (should-fix) The R7 wire test accepts two outcomes, and verification.md states one as fact
- Evidence:
  - `tests/server-common/.../Phase4CursorScenarios.java:278` accepts either the COMPLETED branch or the FAILED/InternalError branch. Only stdout records which branch ran. This is the N-R7 residual from the T07 review.
  - T08 recorded InternalError mentioning GetTask (REST 744 ms, gRPC 805 ms). The T09 gate did not record the branch.
  - `verification.md` states the InternalError outcome as fact for all bindings.
- Say "observed in T08, not asserted", or tighten the test to one branch.

### F6 (should-fix) "Frozen-peer / migration checks" not run in T09, and no waiver recorded
- Plan T09(c) lists frozen-peer / migration checks. Phase 3 had compat and API-probe evidence.
- In T09 I found no TCK run, no Phase 0 legacy-fixture harness run and no API probe run. The in-tree `compat-0.3` module tests did run inside the full build, which helps, but they are not the same thing.
- Run them, or record a developer waiver in `verification.md`.

### F7 (should-fix) T09 evidence logs are outside the repository
- Raw test logs live only in `/tmp/p4t09`. The repo holds SHA-256 hashes and numbers. I could not read `/tmp` (outside the workspace), so the evidence cannot be audited, and `/tmp` will not survive.
- Commit trimmed logs (summary of failures, `surefire-reports` summary, the 20x and 200x flake loops) under `phase-4/evidence/`, or state clearly that the hashes are the only retained evidence.

### F8 (note, check B) The new waiting-path gRPC tests are genuine, but the claimed RED does not discriminate
- `Phase4GRPCAuthenticatedLongPollTest` waiting-path cases:
  - The wake test registers a waiter, wakes it with a second `sendMessage`, and asserts: newer generation, elapsed under 4 s, request context active, `active:testuser` after the wait, and waiters back to 0.
  - The max-wait test uses generation +1000 and asserts elapsed of at least 3.5 s, unchanged generation, and the same context assertions.
- Caveat 1: the claimed RED ("fails without the ThreadContext wrapper") is real but not specific to the waiting path. The same mutation also fails the pre-existing non-waiting test (1 failure and 2 errors out of 3). The T08 review had already shown by a probe that the context survives a wait.
- Caveat 2: `createWorkingTask` waits for state WORKING, not for a stable generation. A late agent event could advance the generation and make the poll return immediately, which would be a flake, not a vacuous pass.
- Caveat 3: the pre-existing `@BeforeEach` clears only `GET_TASK_CONTEXT_ACTIVE`. The new tests clear both lists explicitly, which is fine.

### F9 (note, check B) Other new tests: valid
- `GrpcHandlerTest` executor-rejection test (production branch `GrpcHandler.java:277-282`) asserts INTERNAL with the message "Internal error", no leak of the underlying detail, no handler interaction, and a callback count of 0 after cancel. It would fail without the branch.
- `QuarkusGrpcHandlerLongPollExecutorTest` uses a request-scoped marker plus a bare-worker-pool control, so it proves the wrapper is what carries the context. Valid.
- `Phase4RESTLongPollCapacityTest` and `Phase4GRPCLongPollCapacityTest` with `max-waiters=1`:
  - They would fail without the capacity check, because the second poll would wait about 4 s and then return the task instead of throwing.
  - They assert HTTP 500 `INTERNAL` (REST) or gRPC `INTERNAL`, waiter count 1, the held poll not done, a woken generation above the base, count back to 0, and slot reuse.
  - `elapsed < MAX_WAIT - 1000` (3 s) is a mild flake risk under load.
  - `Thread.sleep(25)` appears only inside bounded condition-polling loops (`awaitWaiters`, `createWorkingTask`). It is not used for synchronisation.
- `RequestContextProbeDecorator` and `Phase4ScenarioSupport.waitersOf` are test support. They are used as intended.
- No sleeps in the server-common long-poll or replay tests.

### F10 (note, check C) The `PushNotificationSenderTest` flake fix is sound
- Root cause: a `SynchronousQueue.offer` race. After the occupying task is released, the pool worker may not yet be back in `poll`, so `offer` fails spuriously and the test counts a rejection. This is a test artefact.
- `BasePushNotificationSender` has no diff in the Phase 4 range, so the flake is pre-existing and not caused by Phase 4.
- The fix is test-only (`PushNotificationSenderTest.java:193-231`). It is a `SynchronousQueue` subclass whose `offer` waits up to 5 s once the `executorReleased` flag is set.
- It does not weaken the test. The 1,030 rejections before release are unchanged. A leaked shell capacity would still fail the final `assertTrue`.
- This is the only `SynchronousQueue` use in the server-common tests.
- Reported evidence (14/20 and 157/200 failures before; 20/20 and 200/200 after) is plausible. I could not reproduce it.

### F11 (note, check D) Gate numbers are consistent
- The TSV (`gate-a-surefire-classes.tsv`) sums to 5,680 run / 0 failures / 0 errors / 121 skipped over 427 rows. This matches the handoff, the checkpoint and `verification.md`.
- The 121 skips split into 108 + 10 + 3, consistent by module and class.
- Multi-instance: 12 + 2 = 14 in the gate-b run. The module total of 16 includes `MultiInstanceReplicationTest` (2).
- Phase 3 had 5,274 tests, so the delta is +406.
- Spot checks of the trace table: the class counts cited match the TSV (ObserveTaskReplay 25, LongPollWaiters 28, GrpcHandlerTest 85, each Phase4*Capacity 1).
- I cannot confirm any of these numbers by running.

### F12 (note, check D) Trace spot checks (12 of 25, all point to existing tests that cover the claim)
- R1 and R4: `ObserveTaskReplayTest`, `CommittedEventLogTest`.
- R6: `PublicationGapRecoveryTest:412`.
- R7: the wire scenario in `Phase4CursorScenarios` (but see F5).
- R9: `Phase4CrossNodeMultiInstanceTest` (R9a, R9b). The R9a bound of at most 10,250 ms wall clock is tight (note).
- L1, L2, L5: `LongPollWaitersTest`.
- L4: `LongPollGetTaskTest.anAuthorizationRevokedWhileWaitingIsEnforcedOnWake...`.
- L6: `JpaLongPollAuthorityDatabaseTest`.
- W1 to W3: `PushConfigDeliveryVersionStoreTest`, plus the PostgreSQL restart test.
- W4: `PushNotificationSenderTest:378` (all three versions with a positive control).
- C1 to C5: `ClientObservationCoreTest`.
- C6: both `VersionedWrapperTest` classes and `CustomProviderMigrationTest`.
- A12 wire: `Phase4LongPollScenarios` covers create, get and list.

### F13 (note, check D) "Not proven" list is incomplete
- Missing: R8 wire coverage is for update kinds only. It appears in the trace table but not in the "not proven" list.
- Missing: the wire behaviour for legacy observers with a gap replay (U1). The T01-T02 review said "Revisit before T07/T08". It was not revisited. It is accepted and documented only, with no wire test.
- Missing: F4 above.
- The A06/A09/A12 verdicts are otherwise honest, in my reading. A06 and A09 are partial by design, and the doc says so.

### F14 (note, check D/E) Test-count inconsistency
- `api-migration.md` cites `PushConfigDeliveryVersionStoreTest (23)` and `JpaPushConfigDeliveryVersionTest (7)`. The TSV says 24 and 8.

### F15 (note, check E) Other api-migration.md imprecisions
- The builder path (`DefaultRequestHandler.Builder.committedEventLog` / `longPoll` defaults) uses `new CommittedEventLog()` and `Limits.DEFAULTS`. It ignores `a2a.committed-event-log.enabled` and the `a2a.long-poll.*` properties. Only CDI `initConfig` reads them. The doc should say so for non-CDI users.
- `JpaPushNotificationConfig.getProtocolVersion()` now normalises the stored version via `canonicalStored` ("1.1.2" becomes "1.1", unknown text is kept). This is not called out.
- `QuarkusGrpcHandler` imports `org.eclipse.microprofile.context.ThreadContext`, but `reference/grpc/pom.xml` has no direct dependency. It compiles through a transitive one (the T08 review confirmed compile scope with `dependency:tree`). Declare it directly.
- Rows I verified as correct against the code: row 1 default, row 2 `onGetTask`, row 5 defaults (30 s / 5 s / 5 s / 1024; log 128 events, 2 MiB, 64 MiB, 1024 tasks, 10 min), row 7 disconnect hooks, row 9 visibility, row 11 no-new-method.
- My removed-declaration check over `src/main` in the range found only package-private `ClientInputPolicy.validate*` signatures, private constructors and private guards changed. All public additions (`PublicationReconciler` overloads, `MainEventBusProcessor` listeners, `Client.pollTask` / `observeTask`, `SpiCallOptions.longPoll()`, `VertxSecurityHelper` watch methods, `GrpcHandler.getLongPollExecutor`, `DefaultRequestHandler.Builder` methods, `WebhookDeliveryVersion`, the OpenTelemetry decorator overrides) are listed. No removed or renamed public declaration found.

### F16 (note, check F) deferred-and-known-limits.md covers every requested item, with one gap
| Requested | Entry | "Blocks Phase 5" |
|---|---|---|
| U2 | B2 | No |
| U3 | B3 | No |
| U6 | B4 | No |
| U4 (cross-node terminal for a caller ahead of the head) | C1 | No |
| U8 (no per-task/per-caller cap) | C2 | No |
| capacity error code | D1 | No |
| D1 mid-stream snapshot | A1 | No, re-check at Phase 5 planning |
| durable log | A2 | No |
| TaskStore waiter SPI | A3 | No |
| reader-pool duplication | C3 | No |
| OpenTelemetry in reference/rest and reference/grpc | D10 | No |
| N9 | A5 | No |

- The "No" calls are reasonable. The doc itself admits no Phase 5 plan was read when the calls were made, so "No" is provisional, not verified.
- Gap: F4 (not listed).

### F17 (note, check G) Docs are accurate, with the two exceptions above
- Property names and defaults match the code: `a2a.committed-event-log.enabled` accepts only true/false (case-insensitive, trimmed), and the `a2a.long-poll.*` keys and defaults match.
- The cross-node wake bound of about 10 s (5 s + 5 s + 250 ms) and the 90 s client deadline (`SpiCallOptions.DEFAULT_LONG_POLL_TIMEOUT`) match the code.
- The Java examples in `client.md` match the real signatures (`pollTask`, `observeTask`, `ObserveTaskParams(String, Long, String)`, the `TaskQueryParams` builder `currentGeneration`, one-argument `getTask`).
- The per-binding cursor rules match `RestHandler` and `GrpcHandler`:
  - REST negative cursor: 1.1 gives InvalidParams; 1.0 gives Unsupported with HTTP 400 (it was 422 before).
  - REST non-numeric cursor: InvalidParams, 422.
  - REST verbs: GET for 1.1, POST for 1.0.
- The capacity statement (`-32603` / HTTP 500 `INTERNAL` / gRPC `INTERNAL`) matches `LongPollWaiters`.
- Exceptions: F2 (header-less 0.3 default not documented) and F3 (the "0.3 callers cannot send them" sentence).
- No released version folder was touched.

### F18 (note, check H) Production risks the handoffs understate
1. **gRPC worker-pool sharing**: see F4.
2. **Default-on node-local in-memory log**: every committed batch is JSON-encoded on the event-bus thread, with up to 64 MiB retained. The cost was never measured. The builder path is always on. The replay sizer runs under `Observation.lock` (U2).
3. **Gap-replay events** are canonical, without legacy shaping (U1), and are served to 0.3 and 1.0 observers as well. There is no wire test.
4. **No per-task or per-caller waiter cap (U8)**: one caller can fill the node-wide cap, and every other poll then fails with `InternalError`. That is distinguishable from other internal faults only by message text.
5. **Cross-node terminal for a caller ahead of the head (U4)**: such a waiter waits until `max-wait`.
6. **Disconnect before waiter registration**: not observed, and the wait ends at `max-wait`. The T08 review fixed only the cancelled-while-queued case via the `isCancelled()` check in `readTask`.
7. **`getTaskDecoded`** has no local deadline on REST and gRPC.
8. **Every GetTask** (not only long-polls) now installs a response close handler (REST, `watchUnaryDisconnect` replaces any existing handler) or a gRPC cancel handler. This is a behaviour change on the ordinary read path, and it is easy to miss.

### F19 (note) Process
- The T08 commit message has no task tag, and the commit also contains its own handoff and review files. The `f2cb3b39` commit is titled "Bookkeeping". Reword them before merging if the history is kept.

## Known limits
- All items in `evidence/deferred-and-known-limits.md` (A1-A5, B2-B4, C1-C3, D1, D10, and the rest), plus:
  - F4 (worker-pool sharing, unbounded queued reads).
  - F13 (R8 update kinds only, U1 wire test absent).
  - F18 items 2 to 8.
- Skips (121) are explained in the TSV and `verification.md` by module and class. I have not verified their reasons.
- No TCK, legacy-fixture harness or API probe run was done in T09 (F6).

## Recommendations for the developer
1. Add the header-less 0.3 default and its effect on gRPC webhooks to `api-migration.md` and `server.md` (F2).
2. Decide on the JSON-RPC V0_3 guard. Either align it with REST/gRPC, or narrow the docs sentence and row 6, and say that the gRPC cursor rejection is V1_0 only (F3).
3. Add the `max-waiters` vs worker-pool sizing entry and a docs warning. Consider counting queued reads, or giving the gRPC long-poll its own executor, in a follow-up (F4).
4. Tighten the R7 test to one branch, or reword `verification.md` to "observed in T08, not asserted" (F5).
5. Run the TCK, fixture harness and API probes, or record a developer waiver (F6).
6. Commit trimmed evidence logs, or state that the hashes are the only retained evidence (F7).
7. Add R8 and U1 to the "not proven" list. Fix the test counts 23/24 and 7/8 (F13, F14).
8. Note in `api-migration.md` that the builder path ignores the properties, and that JPA normalises the stored version (F15). Declare the MicroProfile Context Propagation dependency in `reference/grpc/pom.xml`.
9. Make `createWorkingTask` wait for a stable generation, or let the tests re-read the base generation just before the poll, to remove the small flake risk in the gRPC waiting-path tests (F8). Consider widening the 3 s and 10.25 s bounds.
10. Fix the broken table cells in `handoffs/P4-T08.md` (F1).

## What I could not verify because I did not run anything
- The gate numbers: 5,680 run, 0 failures, 0 errors, 121 skipped, and 14 of 14 multi-instance. I checked only that the TSV, handoff, checkpoint and `verification.md` agree with each other.
- The RED/mutation evidence for the T09 tests, and the 20x and 200x `PushNotificationSenderTest` flake loops (14/20, 157/200 before; 20/20, 200/200 after).
- The `/tmp/p4t09` logs and their SHA-256 values (outside the workspace, not readable).
- The reasons behind the 121 skips (for example the "JSONRPC-specific" assumption text). I took them from the doc and TSV only.
- The Quarkus default worker-pool size (F4), and the real JSON-RPC behaviour for a V0_3 policy on a server without registrations (F3). These come from code reading only.
- Which R7 branch the T09 gate took.
- That the examples in `docs/content/dev` compile. I compared them to signatures by reading.

## Commands run (all read-only)
- `git status --short`, `git branch --show-current`, `git log --oneline`
- `git diff --stat`, `git diff HEAD --stat`, `git diff --stat 9cfa003a..HEAD` (plus `src/main` and `src/test` variants)
- `git diff -U0 9cfa003a..HEAD -- '*src/main/*'` with a removed-line filter
- `git diff 9cfa003a..HEAD` on: server-common (`DefaultRequestHandler`, `PushNotificationConfigStore`, `InMemoryPushNotificationConfigStore`, `a2a-defaults.properties`), client SPI, JPA push store, reference common/jsonrpc/rest, transport jsonrpc/rest/grpc
- `git diff -U0 9cfa003a..HEAD` on `PublicationReconciler`, `MainEventBusProcessor`, `client/base`, `reference/*`, `extras/opentelemetry` (public-signature filter)
- `git diff` on `docs/`, the `P4-T08` handoff, `transport/grpc`, `tests/`, `server-common/src/test`
- `git show --stat f2cb3b39`, `git show --stat 623b95bb`
- `git ls-files | grep test.log`, `git diff --stat 9cfa003a..HEAD -- '*pom.xml'`
- `grep`, `awk`, `wc`, `sed -n` over the TSV and the source, test and doc files
- `find` for `*Test.java`, `src/main`, `pom.xml` and docs by mtime
- `stat -c '%y %n'` on the T09 test files, and `date -u`
- `ls` of directories
- An attempted `glob` of `/tmp/p4t09`, which was blocked (outside the workspace)
