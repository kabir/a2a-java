# P5-T07 independent review

**CHANGES REQUIRED** for the private 1.1 gRPC fixture's public SDK subscribe
and message-only slice. T07a, T07b and the wire gates remain open.

The independent review began at approximately 2026-12-11 12:20 UTC with a
14:20 UTC backstop. Requested role was Sol medium/normal. Runtime model and
settings telemetry was unavailable. This session used no model override or
workers.

## Findings for Luna

1. **High — The fixture races the authoritative update against a terminal
   direct reply.**
   In the exact combined selector, the fresh input reached the executor and
   committed at generation 2. The executor's
   [direct Message reply](../../../../../tests/server-common/src/test/java/org/a2aproject/sdk/server/apps/common/AgentExecutorProducer.java#L233)
   reached the cursorless child queue ahead of the input update.
   [EventConsumer.java](../../../../../server-common/src/main/java/org/a2aproject/sdk/server/events/EventConsumer.java#L257)
   treats direct Message as terminal, closed that child queue, and the
   authoritative update was skipped for that child. The public
   [test](../../../../../tests/multiversion/grpc/src/test/java/org/a2aproject/sdk/tests/multiversion/grpc/Phase5GrpcLiveTest.java#L195)
   received INDETERMINATE after the downlink ended. This is correct SDK
   uncertainty when the receipt is lost, and it breaks the required
   genuine-duplex success oracle.
   Keep the T07 test executor quiet after consuming the fresh input, or
   explicitly gate its direct reply behind the test observing the input
   update. Scope the fixture adjustment to T07 and preserve T06's exposure
   policy. Assert one executor delivery, one exact wire update and COMMITTED
   before permitting any competing terminal output. Rerun both isolated
   and combined selectors. Keep the captured race as lost-proof evidence.

2. **High — Opening timeout kills established duplex calls.**
   [GrpcLiveSession.java](../../../../../client/transport/grpc/src/main/java/org/a2aproject/sdk/client/transport/grpc/GrpcLiveSession.java#L175)
   puts the remaining opening budget into `withDeadlineAfter` on the
   bidirectional RPC. That deadline still expires after headers, Task baseline
   and binding. It can terminate an idle or active session and make a
   dispatched input indeterminate before its own deadline.
   Remove the opening budget from the RPC's call options. The transport
   observation already enforces a local header deadline and T05 enforces
   public readiness. Keep both local limits and per-input deadlines. Regress
   with a bounded socket test that binds before a short opening deadline,
   waits past it, then sends and observes a fresh `COMMITTED` input on the
   same RPC. Also assert an unopened peer still fails readiness locally.
   The review's socket probe reached readiness and independently reproduced
   premature completion after the opening deadline.

3. **High — Settled prepared input remains behind gRPC backpressure.**
   [GrpcLiveSession.java](../../../../../client/transport/grpc/src/main/java/org/a2aproject/sdk/client/transport/grpc/GrpcLiveSession.java#L244)
   hands prepared input an unused holder and no cancellation hook.
   [Retirement](../../../../../client/transport/grpc/src/main/java/org/a2aproject/sdk/client/transport/grpc/GrpcLiveSession.java#L576)
   clears the maps but leaves its encoded request in `writes`. The drain
   only tests the permit after `isReady()`. If an admitted input expires or
   is cancelled while unwritable, T05 releases its quota while the transport
   still retains that request. Repeated admissions can accumulate encoded
   frames despite T05's pending input and byte caps, and stale entries can
   block EOF behind an unwritable queue.
   Retire settled, not-yet-written entries under the write lock and register
   the prepared input's cancellation hook. Handle cancellation before and
   during enqueue. Wake the drain when removing the last pending entry
   enables EOF, with the pre-write permit still deciding whether an already
   dequeued entry can write. Regress with a held-unready stream and repeated
   payloads that expire or cancel. Require bounded retention and zero writes
   for denied inputs. Restore readiness and require one valid write before
   EOF. The review's deterministic unwritable stream showed the encoded
   request still queued after the result listener had removed its active entry.

4. **Medium — The opener interceptor can change the request into a gated batch.**
   [GrpcTransport.java](../../../../../client/transport/grpc/src/main/java/org/a2aproject/sdk/client/transport/grpc/GrpcTransport.java#L216)
   checks the original input for artifacts. After the interceptor returns,
   the effective payload checks preserve tenant, oneof and message identity,
   but accept a SendMessage that now includes artifact updates. The SDK can
   start a fixture RPC with an unsupported batch. Reapply the message-only
   shape check to the decoded effective Send before constructing or
   registering the call. Regress with an interceptor appending a valid
   artifact update while preserving the three message identity fields. Expect
   a local exception, one interceptor pass and zero RPCs. The review test
   reproduced the missing local exception.

5. **Medium — The adapter tests leave public evidence and taint regressions
   uncovered.**
   [Phase5GrpcLiveTransportTest.java](../../../../../client/transport/grpc/src/test/java/org/a2aproject/sdk/client/transport/grpc/Phase5GrpcLiveTransportTest.java#L246)
   directly prepares a permit that declares itself tainted. This does not
   exercise T05 rejecting a guarded public input when an ordinary or live
   frame taints shared state while the gRPC uplink is parked. The new-task
   scripted test checks decoded Task history, and the error test checks
   delayed and missing references. Neither exercises the public outcome for
   a truncated opening Task or replayed/reused update on this adapter.
   Add a public client test over a scripted socket that parks dispatch,
   drives live and ordinary taint in separate cases, and asserts NOT_SENT
   with no new frame. Include a reconnect check and a clean opposite permit
   winner. Assert a truncated opening Task cannot yield COMMITTED from a
   later unrelated snapshot. Replay a pre-dispatch ID, attempt reuse, then
   prove a fresh message reaches EXACT_MESSAGE_UPDATE once.

## Verified paths

- The provider offers LIVE for 1.1 and the selected instance still requires
  the explicit fixture flag. Public selection checks the card's streaming
  capability and the effective transport's exact version and capabilities.
  There is one SDK opener interceptor pass. The channel pins 1.1 and validates
  the selected endpoint; subsequent inputs use frozen effective tenant and
  case-insensitive wire metadata. A conflict is sealed locally before writing.
  The scripted conflict is followed by a valid frame on the same call. The
  pre-existing SDK-owned channel policy rejects opaque channels and prevents
  sharing. Closing a session cancels its RPC and the transport owns channel
  shutdown. The metadata test also checks ordinary RPC use after session close.
- Headers can satisfy T05 readiness with expected identity. The T05 binding
  gate remains closed until an accepted task-bearing frame. The drain checks
  `isReady()`, then consumes the T05 permit immediately before `onNext`.
  T05 checks task, reference, deadline and generation policy under the task
  lock. The observer starts with one credit and replenishes on bounded frame
  publication. T05 validates opening Task history and accepts a later
  message-update candidate only after reduction and an untainted generation
  check. Reference observations and used-reference history prevent reuse.
  Missing errors remain unassigned; an old ID cannot settle a new input.
  A dispatched input with missing evidence remains indeterminate. Normal
  half-close drains permitted frames ahead of EOF while retaining downlink.
- The genuine retained-cursor trace identifies the Subscribe opener by task
  and generation. Its attach latch fires only after delegated exchange open
  returns and reports bound. The test queues a distinct input in
  `NO_BASELINE`, waits for `NOT_SENT/PRE_DISPATCH` with `TimeoutException`,
  then verifies the opener-only trace through server-observed half-close.
  After detaching it explicitly subscribes without a cursor, awaits the
  Task baseline and verifies one fresh frame, one executor delivery, one
  authoritative update and `COMMITTED/EXACT_MESSAGE_UPDATE`. The rejection
  fixture holds the opener behind actual response headers, queues an input,
  releases the opener, then checks failed observation, NOT_SENT and zero
  subsequent frames through call release.
- `Phase5GRPCBarrierTaskStore` remains the priority-selected alternative.
  Its constructor forwards the provider, authorization and webhook gate to
  the base store. The two profiles exercise true and default-off respectively.
  The live authority default-off profile still provisions the private route
  for startup and omits the live-cohort property.
- The new `@PermitAll` applies to the protected
  `QuarkusGrpcHandler.executeLiveFixtureControl` hook called by
  `GrpcHandler.LiveGrpcCall.scheduleDrain` with an admitted
  `LiveControlPermit`. The public `sendLiveMessage` service method remains
  protected by class-level `@Authenticated`. Admission follows the fixture
  and exact ingress-version checks, captures gRPC and contextual executor
  state, and retains the CDI request-context lease. The worker reattaches that
  context and checks `beginInvocation()` before dispatch. Subscribe and
  input continue to run task authorization under the retained context.
  The production launch guard, private 1.1 registration, and public and
  extended discovery policy are unchanged by the internal annotation.

## Replay and test evidence

Verified HEAD `0017279b1957f5b88a1e87b0c45971707666b19d`. All three SHA-256
entries in `/tmp/p5-t07-correction-evidence/patch-manifest.txt` matched.
The supporting patch produced `e671e3b955b4272a89977c0e1eee21316fbb4fe5`,
its correction produced `d5976e609a32fb8d759b77635aa18ac4ab7aa642`, and
the complete patch alone produced the same final tree. The independently
indexed live worktree matched that final tree and the replay's staged path
list, including all untracked files, before these review records. All three
`git apply --check --index` operations and staged whitespace checks passed.
The full diff from HEAD was reviewed, with temporary probe changes confined
to the detached chain worktree.

Evidence is at `/tmp/p5-t07-review.sraZlh`. `verify.sh` and `verify.log`
record replay. `run.sh`, the five traced Maven logs and `exits` record the
exact bounded commands from [the correction](P5-T07-correction.md#exact-commands-and-results).
Each ran with failure-ignore disabled. `reports/` keeps separate copies of
the owning text, XML and output reports before the next run.

| Selector | Exit | Owning Surefire result |
| --- | --- | --- |
| Isolated multiversion verify | 0 | `reports/isolated`, `tests/multiversion/grpc`. Both T07 cases passed. |
| Store default-off | 0 | `reports/default-off`, `tests/multiversion/grpc`. 1 passed. |
| Client gRPC | 0 | `reports/client`, `client/transport/grpc`. 55 passed across the five selected classes. |
| Combined multiversion verify | 1 | `reports/combined`, `tests/multiversion/grpc`. 35 run, 1 assertion failure, 1 startup error, 32 skipped. Both T07 tests executed. Early-header rejection passed. Cursorless reattach returned INDETERMINATE instead of COMMITTED. Phase 3 independently reproduced the discoverable tuple error and skipped 22 cases. All 10 Phase 4 cases had `Boot failed`. |
| T06 cross-check | 0 | `reports/t06`, `reference/grpc`. 1 passed, including authenticated exchange and extended-card isolation. |

The cursorless race is in `reports/combined/org.a2aproject.sdk.tests.multiversion.grpc.Phase5GrpcLiveTest-output.txt`
and the owning XML and text report. Look for the fresh input ID's generation 2
update, the earlier dequeue of its executor reply from the cursorless child,
and the subsequent skipped closed child. The combined failure cannot be
attributed solely to the pinned-base Phase 3/4 startup problem.

The review-only client probes ran in the detached chain worktree with these
commands and returned exit 1. The deadline and write-queue class had 2
assertion failures. The opener method had 1 assertion failure. Patches, logs,
and owning reports are under `review-tests*`, `review-opener*`, and the
corresponding directories in `reports/`.

```bash
timeout -k 30s 8m mvn -B -ntp -pl client/transport/grpc -am \
  -Dtest=Phase5GrpcLiveReviewTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false \
  -Dmaven.repo.local=/home/agentuser/.m2/repository test
timeout -k 30s 8m mvn -B -ntp -pl client/transport/grpc -am \
  -Dtest=GrpcChannelMetadataTest#liveOpenerInterceptorCannotAddAnArtifact \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false \
  -Dmaven.repo.local=/home/agentuser/.m2/repository test
```

The temporary auth and bean-selection probes used the same detached chain.
The default-off run asserted the injected concrete barrier type. The live
run asserted the Arc bean class and the enabled flag. A raw call with an
explicit 1.1 header and no Basic auth returned PERMISSION_DENIED and left
zero live admissions. The first probe run expected UNAUTHENTICATED and
exited 1 on that status assertion. Its evidence is in
`review-auth-status-first.log` and `reports/review-auth-status-first`.
The corrected assertion and both exact store checks passed, exit 0, 3 tests.
See `review-auth-store.patch`, `review-auth-store.log` and
`reports/review-auth-store`.

```bash
timeout -k 30s 8m mvn -B -ntp -pl tests/multiversion/grpc -am \
  -Dtest=Phase5GrpcLiveTest,Phase5GrpcDefaultOffTaskStoreTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false \
  -Dmaven.repo.local=/home/agentuser/.m2/repository test
timeout -k 30s 8m mvn -B -ntp -pl tests/multiversion/grpc -am \
  -Dtest=Phase5GrpcLiveTest#unauthenticatedLiveCallCannotEnterDeferredControl+retainedCursorIsReadyWithoutBaselineThenCursorlessAttachDeliversFreshInputOnce,Phase5GrpcDefaultOffTaskStoreTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false \
  -Dmaven.repo.local=/home/agentuser/.m2/repository test
```

The candidate's runtime and test sources remain at the replayed snapshot.
Only this handoff and the task and progress records were updated in the live
worktree. No commit was created. Stop after review for a separate Luna
correction assignment and subsequent independent review.
