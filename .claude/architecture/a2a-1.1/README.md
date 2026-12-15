# A2A 1.1 client and server architecture

Current entry point for the A2A 1.1 work on this branch. Status: the reviewed Phase 6
RC candidate is integrated and verified against the pinned `v1.1.0-rc`; open protocol
gates and the final-tag/TCK limitation remain, and **no final 1.1 conformance claim is
made**. Reading path (≤3 hops to RC state):

1. **Current RC state** → [phase-6/rc-summary.md](phase-6/rc-summary.md): verified
   identity/pin, canonical build and test counts, exposure boundaries, open gates.
2. **Where each record lives** → [phase-6/evidence-index.md](phase-6/evidence-index.md):
   routing to the canonical architecture, acceptance, validation, ledger and per-phase
   gate records, plus the Phase 6 relay evidence source-of-record.
3. **Authoritative workflow & ledger** → [task list](task-list.md),
   [implementation guide](implementation-tasks.md) (incl. the
   [model and token-cost policy](implementation-tasks.md#model-selection-and-token-cost-policy)),
   [task bounds](acceptance.md#run-limits), and the
   [progress ledger](implementation-progress.md).

Removed interim coordination files are mapped with exact recovery in
[phase-6/consolidation-manifest.md](phase-6/consolidation-manifest.md).

## Current architecture

- [Proposed architecture](architecture.md): provisioning, protocol policies,
  storage/replication, migration, live execution, specification gates, and the
  production client architecture.
- [Compatibility design assessment](compatibility.md) and
  [specification changes](spec-delta.md): 0.3 → newer core boundaries and the RC
  spec deltas.
- [Acceptance criteria A01–A14](acceptance.md) and
  [validation scenarios](validation.md).
- RC-verified summary of what is actually implemented and tested:
  [phase-6/rc-summary.md](phase-6/rc-summary.md). Key boundaries it records: no
  public HTTP live binding (G5-H), production JPA live admission disabled, public
  live ingress only under opt-in `-Pphase5-live-fixture` packaging.
- Open protocol decisions (G5-D/H/O, upstream #2415, N9, final-tag/TCK limitation):
  [phase-6/rc-summary.md](phase-6/rc-summary.md) and the gate definitions in
  [phase-5/implementation-plan.md](phase-5/implementation-plan.md) /
  [phase-0/spec-gates.md](phase-0/spec-gates.md).

## Historical phases (frozen; do not edit)

| Phase | Settled | Gate record |
| --- | --- | --- |
| [phase-0](phase-0/README.md) | Pin semantics, baseline, spec gates, decisions; build-load-bearing fixtures | [exit review](phase-0/exit-review.md) |
| [phase-1](phase-1/verification.md) | Wire/transport evidence incl. gRPC provider isolation | [verification](phase-1/verification.md) |
| [phase-2](phase-2/verification.md) | Model/binding phase | [verification](phase-2/verification.md) |
| [phase-3](phase-3/verification.md) | Mutation/observation, T01–T20 | [verification](phase-3/verification.md), [checkpoint](phase-3/checkpoints/phase3-complete.md) |
| [phase-4](phase-4/verification.md) | Cursor/long-poll | [verification](phase-4/verification.md) |
| [phase-5](phase-5/implementation-plan.md) | Live execution (G5 gates open) | handoffs; [coordinator runbook](phase-5/enmaas-coordinator-runbook.md) |

The per-phase `implementation-plan.md`, `verification.md`, `checkpoints/`, `evidence/`,
`api-probes/` and frozen fixtures are historical proof and stay in place. The
`implementation-loop.md` stub remains only so historical evidence links resolve.

## Historical scope record

The sections below preserve the original scope revisions and review history; use the
task list for current status.

### Outcome and handoff (2026-11-09 / 2026-11-16)

The user asked for a reviewed architecture and a concrete implementation handoff, then
replaced coordinator loops with developer-selected tasks and separate
implementation/review sessions (2026-11-16). One instance must serve the distinct 0.3,
1.0 and 1.1 server interfaces when provisioned; explicit requests must not silently
select another version. Common Java APIs are preserved, allowing documented
custom-store/executor changes required by 1.1.

### Client scope revision (2026-11-10)

The handoff was expanded to production public SDK client support alongside each server
capability, over all three bindings. The client default is **1.1**; explicit 1.0 clients
keep 1.0 semantics. Rebuilt applications using an implicit default intentionally change
selection and can pin 1.0 before upgrading. The 0.3 client stays separate in its
existing optional modules. Automatic version negotiation/fallback remains outside
scope. The follow-up contract review added recommended public observation/live/input
handles, raw SPI companion interfaces and provider/wrapper capability checks; the
legacy constant stays 1.0 independently of the 1.1 client default.

### Scope and conclusion

Deliver a production 1.1 SDK client using a 1.1 server interface alongside explicit 1.0
clients and the existing optional 0.3 clients on one server instance. The recommended
direction — evolve `spec/`, `server-common/`, `transport/` to a 1.1-capable internal
model, extend existing `client/` modules, retain the 0.3 translation boundary, and
implement explicit 1.0/1.1 policies in the shared server transport pipeline — was an
architectural recommendation from code inspection, not a claim of tested
compatibility. The 1.0 compatibility responsibility (method/parameter semantics, event
filtering, history, response projection, error mapping, webhook formatting) is
unaffected by class sharing.

## Evidence baseline

The branch was created from upstream `main`, not the fork's `main`:

- SDK commit: `b96e0b3f21927eb551881232c69acf077ebdcbc4`.
- Spec `v1.0.0`: `173695755607e884aa9acf8ce4feed90e32727a1`.
- Spec `v1.0.1`: `3303592588e388e62e0f69f701af531d2f4e3991`.
- Spec `v1.1.0-rc`: `78e1d6a1f7f118c8e9bc830b04a8579c1119cb78`.

Both `docs/specification.md` and `specification/a2a.proto` were compared directly at
those spec revisions. Primary sources:

- [1.0.0 specification](https://github.com/a2aproject/A2A/blob/173695755607e884aa9acf8ce4feed90e32727a1/docs/specification.md)
- [1.0.1 specification](https://github.com/a2aproject/A2A/blob/3303592588e388e62e0f69f701af531d2f4e3991/docs/specification.md)
- [1.1 RC specification](https://github.com/a2aproject/A2A/blob/78e1d6a1f7f118c8e9bc830b04a8579c1119cb78/docs/specification.md)
- [1.1 RC protobuf](https://github.com/a2aproject/A2A/blob/78e1d6a1f7f118c8e9bc830b04a8579c1119cb78/specification/a2a.proto)
- [Existing 0.3 architecture](../compatibility_0.3.md)
- [Existing event pipeline](../EVENTQUEUE.md)

Protocol versions here are `0.3`, `1.0`, and `1.1`. SDK release numbers and spec patch
numbers are separate. These notes describe the RC and need reconciliation with the
final 1.1 specification before release; the repeat checks for that are listed in
[phase-6/rc-summary.md](phase-6/rc-summary.md).
