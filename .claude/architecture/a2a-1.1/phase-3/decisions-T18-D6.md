# P3-T18-D6 decisions (for the developer)

Model: requested IBM Bob configured model, observed ID unavailable. Reference: `decisions-T18.md` D6, preserved unchanged.

## D1. Fix at the call level in `JdkA2AHttpClient`: do not cancel the JDK exchange after the body has terminated
- Problem: terminal callbacks (error or completion) run inside the body subscriber's `onComplete`, after the JDK has already returned the
  HTTP/1.1 connection to its pool and before it marks the exchange finished. A consumer that wakes a follow-up request and then cancels
  (`AbstractSSEEventListener.onError`/`failObservation`/`handleEvent`) closes the connection the follow-up has taken.
- Options: (a) skip `source.cancel(true)` once the body has terminated; (b) reorder consumers to cancel before signalling; (c) invoke the
  terminal consumers after the body future completes; (d) remove cancel from `AbstractSSEEventListener`; (e) one client per request.
- Chosen: (a), recommended. It changes exactly the unsafe action (a cancel of an already finished exchange), keeps the callback order and
  typed error delivery, and fixes every consumer (REST, JSON-RPC, any `A2AHttpClient` user) at the owning boundary.
  (b) was previously flagged as unverified because the call's completion listener could then report a `CancellationException` before the
  typed error; (c) changes when `completion()` finishes relative to consumers and still leaves a window where the connection is pooled;
  (d) removes the needed cancel for live streams; (e) is the masking this task forbids.
- Unchanged semantics: `cancel()` still cancels `completion` first (so `completion` may report cancelled after a terminal callback, as
  before); a cancel before the body terminates still cancels the JDK exchange (held-open stream tests); 401/403 (body never read) and
  the oversize-error body path still cancel as before.

## D2. Retained architectural limits of D1
- A cancel issued from **another thread** in the microseconds between the JDK's `onFinished` (pool return) and our body subscriber's
  terminal callback can still close a pooled connection; only the JDK could close that window. Not observed, not testable here.
- Skipping the cancel relies on the JDK completing `source` itself after the body; this was true in all tested paths (no hung call,
  suite green) but the JDK source is 17.0.20.1; other JDK versions were not read.
- Vert.x and Android `A2AHttpClient` implementations were not examined for an analogue. The Android SSE intermittent stays separately deferred.
- Local mid-stream cancellation: the number of times the `errorConsumer` observes the JDK's "Request cancelled" after a local cancel is
  timing-dependent; the base was compared once only (see `progress-T18-D6.md`). Not claimed unchanged beyond that evidence.

## D3. Tests
- Strict regression: `JdkA2AHttpClientConnectionReuseTest` (forced interleaving using the peer's view of the client port and a latch; no sleep).
  It **reliably exercises the race**: RED on the base in each run (my three runs at 16 tests: 15 failures; the reviewer's three runs at 17 tests: 15 failures, the other 2 are controls), GREEN with the fix (the 17th test is the mid-stream cancel check).
- Consumer tests (`Phase3HttpErrorFollowUpTest`, REST and JSON-RPC): real transports and listeners, deterministic ordering except that the
  peer releases the follow-up body after a 500 ms margin (the cancel has no observable hook). On a slow machine the margin could be missed,
  which would make the base pass spuriously, never make the fixed code fail. Both were RED on the base once each.
- The evidence reproducer (`evidence-T18-D6/D6Repro.java.txt`, unchanged) is probabilistic; its 0/4628 fixed requests is not proof.
- `Phase3ClientGenerationTest.httpErrorBodies...` again shares one transport across its three cases (the per-case isolation was masking).
  That test alone is probabilistic.

## D4. Not done on purpose
No change to `AbstractSSEEventListener`, transports, protocol behaviour, Vert.x/Android, T19, or any shared status file. No retry added
(the JDK silently retries idempotent GETs when no response byte was received; mutating POSTs are never retried and the tests assert one send).

## D5. After independent review 1 (ACCEPTED, 2026-11-27)
- No code or test was changed in response to the review (non-blocking findings only); the accepted code is `b9e1e2a4`. Chosen: record, do not extend scope.
  Alternative offered to the developer: add a client-side latch to the mid-stream test (N1), tests for the 401/403 and oversize-error paths (N2), and a
  `finally`/`@AfterEach` close in the REST consumer test (N4); any such change would need a targeted re-review and a fresh full review.
- **Correction to D2, last bullet:** the claim that the local mid-stream error callback is "timing-dependent after the cancel" was wrong. Review 1's 1020 base-versus-fix runs
  showed identical behaviour: the JDK delivers `IOException("Request cancelled")` synchronously inside `cancel()` when the client already has the response headers, and nothing
  when the cancel precedes them; the single failed fixed run came from the test cancelling before the headers. The fix did not change this. The original failed run stays in `progress-T18-D6.md`.
- Retained, unverified limits (N1-N6): HTTP/2 and TLS (no fixture; reasoned neutral only), JDK versions other than 17.0.20.1, Vert.x/Android analogues, the cross-thread window,
  the 401/403 and oversize paths beyond reading, the time-based consumer tests (N4), and the probabilistic shared-transport test (N5).
