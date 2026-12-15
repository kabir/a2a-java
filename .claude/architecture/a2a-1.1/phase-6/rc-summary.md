# Phase 6 RC summary — portable verified state

One-place summary of the verified v1.1.0-RC state of this SDK branch, consolidated from
the scoped Phase 6 relay evidence (2026-12-15): `final-integrated-review.md`,
`final-rc-evidence-map.md`, `final-architecture-guide.md`, `integrated-full-build-corrected.md`,
`integrated-topology.md`, `integrated-compat-protocol.md`, `G5-D-H-O-status.md` and
`signed-import-verification.json` (not imported verbatim; this summary is the portable,
scrubbed record). This document cites those sources; it does not re-run them.
For where each claim's canonical detail lives in this repository, see
[evidence-index.md](evidence-index.md). Removed interim coordination files are mapped in
[consolidation-manifest.md](consolidation-manifest.md).

## Identity and pin

- **Integrated RC candidate:** `2799ae7b489e30d0c085c52aae3115962e67a364`, tree
  `f3d016dcceeee976c8eacda314cd2a42d54e0e15`, parents `b62670f68…` (RC01 suite) and
  `2604186c70…` (RC03 docs) on common base `a8e8e1a6f…`. The combined diff vs base is
  exactly the 33-path disjoint union of the two reviewed parent scopes (25 test/fixture
  +217/−53; 8 dev-docs +327/−4), blob-identical per parent, no extra path.
- **Signed import:** both parent scopes were signature-verified on import
  (`ce1da5a19…` and `406797b2dde3667d09d9ea1e8c87fdb76d950c98`; verification PASS
  both; the tip of this branch is `406797b2d…`).
- **Protocol pin:** upstream `a2aproject/A2A` tag `v1.1.0-rc` =
  `78e1d6a1f7f118c8e9bc830b04a8579c1119cb78` (prose SHA-256 `25a940c3…56783c63`,
  proto SHA-256 `8d9c363f…deab127`, per the recorded rc04 §1 digest verification).
  Pin-locality caveat: the pin is not a local Git object here and no Mac-side fetch was
  performed or claimed; its authority rests on the recorded digest verification and the
  checked-in proto provenance comment. A fresh fetch at the final tag is a repeat check.

## Full strict reactor (canonical counts)

Command: `timeout -k 30s 35m mvn -B -ntp -Dmaven.test.failure.ignore=false clean install`
(Java 17 Temurin 17.0.20.1, fresh detached worktree, no suppression flags, no docker-skip).

- **Exit 0, BUILD SUCCESS, 30:22 min.**
- **83/83 reactor summary rows SUCCESS** (83 is the authoritative module count).
- **6,281 tests / 0 failures / 0 errors / 121 skips** across 469 test-suite XMLs
  (6,160 passed) — the canonical single-traversal count. Earlier reported figures
  (12,562/242/89 modules) were inflated by double counting console `Tests run:` lines
  and are superseded; raw records were preserved unmodified.
- **All 121 skips accounted for:** 108 JSON-RPC-specific transport-variant assumptions,
  9 `@Disabled` (8 auth-via-HTTP gRPC fixture pairs + 1 JSON-RPC handler custom-component
  test), 3 Vert.x SSE parser-configuration assumptions, 1 token-auth test awaiting the
  base push sender implementation. Zero Docker-availability skips; zero suppressed modules.

## Focused verified slices (do not mix with other runs' counts)

- **Provisioning matrix:** 21/21 same-instance version cells green (7 provisioned
  subsets × JSON-RPC/REST/gRPC), including all 1.1-bearing subsets. Closed by the
  reviewed opt-in private-streaming fixture tenant with non-streaming 1.1 cards and the
  request/discovery card-view split — not a gate weakening (discovery still hides the
  private tuple).
- **Real JPA, full reactor (PostgreSQL 16 Testcontainers; MySQL 8.0 also exercised):**
  enrollment 8 + owner 27 = **35 cases, zero skips**, running together — the baseline
  duplicate `a2a_writer_epoch_pkey` defect is fixed by the reviewed test-profile split
  (test-only change; production JPA live admission still disabled). Supporting suites
  green: migration 14, writer fence 3, ownership 6, store 24, webhook dispatch gate 6.
- **Kafka two-node, full reactor (real `apache/kafka:4.2.0`):** **21 default packaged
  reactor cases** — replication 2, authority 12, cross-node long-poll 2, live
  multi-instance 5 — green with genuine per-node consumer groups/epochs.
- **Separate packaged topology rerun (not counted in reactor totals):** 5 default
  two-node + 4 opt-in public = 9 topology cases (36 executed incl. the JPA owner 27
  rerun), both winner orders, real PostgreSQL 16.16 + Kafka 4.2.0; auth-vs-default
  packaging manifests preserved (18 elytron jars auth / 0 default; identical 22-file
  delta vs baseline).
- **Frozen wire replays (not regenerated):** 0.3 replay exact (the two known
  fingerprints); 1.0 replay reproduces the same 9-file additive T2/D1 delta
  (`generation`/`startGeneration`/`endGeneration` only) — the accepted intentional
  Gson mismatch. Layer 2 legacy probes reproduce all recorded outcomes.
- **Live gRPC:** handler 12/12, transport 13/13, public live 5/5, scripted-peer 9/9,
  `Phase5LiveSessionTest` (now `LiveSessionTest`) 85/85; REST/JSON-RPC controlled legs 17+14 and 13+12.

## Exposure boundaries (recorded RC gates, not conformance claims)

- **No public HTTP live binding** is advertised (`ClientFeature.LIVE` absent) — blocked
  on G5-H, upstream issue #2415.
- **Production JPA durable live admission remains disabled**; only the guarded JPA
  cohort is exercised.
- Packaged public live ingress exists only under the opt-in **`-Pphase5-live-fixture`**
  packaging; process-local gRPC live fixtures are refused in packaged mode.
- Discovery (`InterfaceExposurePolicy.filterCard`) omits private-fixture 1.1 streaming
  tuples; request validation (`filterRequestCard`) retains the exact private-fixture
  descriptors so provisioned private tenants validate.

## Open protocol gates (G5-D / G5-H / G5-O — retained, not closed)

- **G5-D (duplex whole-input evidence):** no per-request-to-batch or per-update receipt
  at the pin; `StreamError.referenceId` is optional correlation only; exact
  COMMITTED/REJECTED proven only for message-only shapes; mixed/artifact/chunk inputs
  stay bounded-INDETERMINATE (max 4096 tracked references). Concurrent same-ID writer,
  repeated-ID/chunk and lost-reply combination tests absent.
- **G5-H (HTTP association):** opener/uplink discrimination and per-exchange
  association undefined by the RC; upstream issue #2415 open; HTTP live legs
  deliberately non-public.
- **G5-O (openers/silent attach):** whole-batch opening receipt, existing-task
  artifact-only opening, no-task direct-Message live success (the post-RC dev-head
  exception is excluded), first uplink on a silent retained-cursor attach, and the
  cursor/snapshot tension. Cursorless-reattach workaround in force.
- **N9 (input message role validation)** remains an open normative question carried
  forward from the phase-3 T17 acceptance; deferred by the developer to the end of the
  whole 1.1 work.

## Final-tag and TCK limitation

- **Certification unclaimed.** `a2a-tck` main vendors v1.0.1; newest tag
  `1.0.0.alpha3`; no final 1.1 tag exists upstream (`v1.1.0-rc` newest, `v1.0.1`
  Latest). Package/existing-TCK evidence ≢ RC certification; RC-only verification is
  not a final-1.1 conformance claim.
- Repeat checks reserved for a separate final-1.1 assignment: fresh HTTPS fetch of the
  pin (including the Mac-side fetch not performed here), `StreamRequest`/`StreamError`
  re-audit, TCK target re-check, G5-D/H/O and upstream #2415 / post-RC PR #2411
  carry-forward resolution, re-run of the 21-cell matrix (target 21/21), the full JPA
  module (enrollment+owner together) and the frozen wire replays, and refreshing the
  evidence map at the final revision.

## Recorded deviations (as-is, not failures)

- Candidate packaging `lib/main` carries 22 fewer common files than the baseline tree
  with now-identical per-app manifests (differentiation lives in runner/app layers).
- `A2ACommonFieldMapperTest` observed count is 7 (a prior record said 9/9; corrected by
  the integrated audit).

## Provenance

All counts above are the canonical figures from the scoped Phase 6 relay evidence
(2026-12-15): the full-reactor totals from `integrated-full-build-corrected.md`
(single traversal of the copied XML archive; build log exit 0), the topology and JPA
splits from `integrated-topology.md` and `final-rc-evidence-map.md`, the A01–A14 and
validation-row annotations from `final-rc-evidence-map.md`, the verdict from
`final-integrated-review.md` (**PASS** for the exact integrated content, coverage gaps
listed separately), the architecture state from `final-architecture-guide.md`, the open
gates from `G5-D-H-O-status.md`, and the import/signature record from
`signed-import-verification.json`. The in-repo routing for each area is in
[evidence-index.md](evidence-index.md).
