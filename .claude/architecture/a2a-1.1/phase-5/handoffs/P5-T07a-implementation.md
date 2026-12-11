# P5-T07a implementation handoff

**Status:** Corrected candidate complete; uncommitted. Stop for independent Sol re-review.

## Assignment and base

- Scope: corrections to findings in Sol review `01a265eb-b398-7341-819b-64c846bc4c54` only. Base branch `support/a2a-1.1.0`, HEAD `e8c05325277e379e8f5c5f6655299e2efac275fa`.
- Before correction, the supplied complete patch had SHA-256 `938529af0b7e195a0e9e37269e5be0362f8675c998ea70f867d2c79112fea952`; its replay tree, including the untracked implementation handoff, was verified against the then-live tree `09dada5f0fbb015542326f2de50e8bc43bb43428`. The correction replay and final tree evidence are in `/tmp/p5-t07a-correction/manifest.txt`.
- Read the review record, design handoff, this implementation handoff, acceptance Run limits and model/token-cost policy. Astra was not selected and no agents were spawned. Requested implementation role: Luna, medium/normal. Runtime model telemetry was unavailable and is not claimed as observed.
- T02 planning, atomic acceptance, and publication paths are unchanged. T07 remains message-only for exact client outcome correlation; mixed and artifact-only outcomes stay `INDETERMINATE`. The gated opener checks are unchanged.

## Review corrections

- `GrpcLiveSession` retains a bounded set of dispatched artifact IDs for the whole exchange, including after artifact handles settle. At 4096 distinct IDs it marks tracking overflow; from then on, every reference-bearing stream error is treated as ambiguous for correlation. The error remains on the published frame. `LiveSessionImpl` skips downstream message rejection for that annotated frame, preventing a colliding delayed artifact error from falsely rejecting a message.
- Added a scripted transport regression and a genuine Netty socket regression: artifact `shared` is dispatched, its handle expires, message `shared` is sent, the delayed artifact error arrives before the exact message update, and the pending message remains pending until the update commits it. Each input request is observed once.
- `userArtifacts` is derived from the live-cohort authority only when producing the effective private fixture card. Public and authenticated extended cards retain `false` and omit the private tuple. Default-off asserts both public and private fixture cards are disabled. A bound public-SDK artifact input succeeds against the enabled private fixture card.
- The genuine duplex race captures both guarded requests and the losing reference-less `ABORTED`. The invalid mixed tail includes an initial valid user artifact and ends with a `ROLE_USER` append to an existing agent-created artifact; it receives reference-less `INVALID_ARGUMENT`. A later committed message is the publication barrier. Task history/generation, mailbox, observer events and webhook lane show no rejected-batch effect. Two bound calls send identical appends and receive distinct authority ranges while both handles expire as deadline-based `INDETERMINATE`.
- Public SDK generation mapping clears caller stamps. A raw proto integration test therefore submits forged generations directly over the wire for user-artifact create and append, and verifies the authority assigns the adjacent canonical generations.

## Verification

All commands use `-Dmaven.test.failure.ignore=false` and a 20-minute timeout. Full commands, logs, Surefire reports and patch replay evidence are in `/tmp/p5-t07a-correction/manifest.txt`.

Focused regressions passed before the manifest selectors:

- Reference gRPC handler, transport, and integration selector: 21 tests, 0 failures/errors/skips. This includes the raw forged-generation socket case.
- Multiversion live, public evidence, and default-off selector: 13 tests, 0 failures/errors/skips.

The three requested manifest selectors were then rerun against the final source:

1. gRPC bounded selector: passed. Owning reports: `Phase2CodecTest` 12, `StreamResponseMapperTest` 13, `GrpcHandlerTest` 87, `GrpcTransportTest` 25, `Phase5GrpcLiveHandlerTest` 9, `Phase5GrpcLiveTransportTest` 11; zero failures/errors/skips.
2. Isolated Phase 5 selector: passed, 12 tests, zero failures/errors/skips (`Phase5GrpcLiveTest` 4, `Phase5GrpcPublicEvidenceTest` 8).
3. Combined Phase 3/4/5 selector: Phase 5 passed 4/4. Phase 3 has the established Quarkus startup error: `Streaming 1.1 is not enabled for discoverable tuple (GRPC, localhost:8081, null, 1.1)`. The report has 32 skips separately: 22 Phase 3 tests skipped and 10 Phase 4 tests skipped. Aggregate: 37 tests, one error, 32 skips, zero assertion failures. This startup issue and the Phase 3/4 skips are not attributed to T07a.

Historical failed attempts and intermediate harness/compiler failures are retained in `/tmp/p5-t07a-correction/` and `/tmp/p5-t07a/`; they are not counted as passes. `git diff --check` passes. No commit was created.
