# P5-T07 public evidence continuation

This continuation implements the outstanding tests recorded in
[P5-T07 review correction checkpoint](P5-T07-review-correction-checkpoint.md).
It started 2026-12-11 approximately 15:22 UTC. The earlier 14:27 UTC backstop
had expired; the developer explicitly extended it by two hours from approval
(approximately 17:22 UTC). The observed model identifier was `gpt-6.1-terra`;
no agents were used and Astra was prohibited.

HEAD was `0017279b1957f5b88a1e87b0c45971707666b19d`. A temporary index
containing every tracked and untracked path gave the requested starting tree
`9e13e551e130dffb9d83b6236f58e08e407f1b84`. Its binary diff from HEAD and
`/tmp/p5-t07-rereview-complete.patch` both had SHA-256
`f64bddd9e92a5d74105f9d556ac1e35cdc1a4151192385c9f91bbabde7eeac4b`.
The prior implementation and its documentation remain in the candidate.

`Phase5GrpcPublicEvidenceTest` drives the public SDK against a Netty socket
peer. Its test-only gate replaces the active adapter's outbound observer after
its opener and baseline; it leaves the real SDK, T05 policy, decoder, RPC and
peer in the path, and resumes the original observer for dispatch. The test
waits for an actual queued write before introducing evidence. Its six cases
cover:

- A live generation-zero frame taints T05 before a parked guarded write. The
  public outcome is `NOT_SENT/PRE_DISPATCH`; the peer sees no input through
  server-observed half-close.
- An ordinary observation supplies the taint while a live input is parked;
  the guarded input remains off wire and a cursorless reconnect using the
  same client also rejects a guarded input.
- An update replayed after a cursor subscribe makes the ID known before
  dispatch; two reuse attempts are `NOT_SENT`. A different guarded message wins
  the released permit and produces one peer input and `COMMITTED` with
  `EXACT_MESSAGE_UPDATE`. Later taint preserves that definitive result.
- A message opener requesting zero history receives a Task with no opener
  history, then an unrelated Task snapshot. Its dispatched opening outcome is
  `INDETERMINATE` rather than `COMMITTED`.
- An unopened socket peer sends no response headers; the public opening
  readiness deadline fails locally and sends no input.
- With the adapter parked and the public pending limit set to one, 15 real
  input timers expire in turn as `NOT_SENT` with `TimeoutException`. Each
  encoded write leaves the queue, no denied frame crosses the socket, and a
  fresh admitted write commits before the server observes EOF.

No new production defect was observed; this continuation changes test code
and evidence only. The earlier lost-evidence test remains in the original
client selector and reports `INDETERMINATE` after peer acceptance. Socket
execution was available.

## Commands and results

Each Maven command was bounded and disabled failure-ignore. Full exact shell
traces, logs, and copies of the owning Surefire reports are under
`/tmp/p5-t07-public-evidence/`; `run-selectors.sh` records the full command
lines for the six final selector runs. The public socket suite ran separately:

```bash
timeout -k 30s 8m mvn -B -ntp -pl tests/multiversion/grpc -am -Dtest=Phase5GrpcPublicEvidenceTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false -Dmaven.repo.local=/home/agentuser/.m2/repository test
```

| Run | Exit | Owning Surefire result |
| --- | --- | --- |
| Public socket suite | 0 | 6 passed, 0 failed/errors/skipped; `public-reports/` |
| Review transport probes | 0 | 2 passed; `probes-reports/` |
| Exact client selector | 0 | 56 passed; `client-reports/` |
| Isolated T07 `verify` | 0 | 2 passed; `isolated-reports/` |
| Exact combined multiversion `verify` | 1 | 35 total: both T07 cases passed, Phase 3 startup error, 32 Phase 3/4 skips; `combined-reports/` |
| Non-live default-off | 0 | 1 passed; `default-off-reports/` |
| T06 fixture cross-check | 0 | 1 passed; `t06-reports/` |

The combined error remains `Streaming 1.1 is not enabled for discoverable tuple
(GRPC, localhost:8081, null, 1.1)`. Phase 3 reports one startup error and 22
skips; all 10 Phase 4 cases skipped. This established older profile migration
remains separate. The selector was not green and failure-ignore was disabled.

Exact patch artifact paths, SHA-256 values, candidate tree and replay results
are recorded in `/tmp/p5-t07-public-evidence/patch-manifest.txt`. The complete
patch includes all tracked and untracked files, including the design, review,
and correction handoffs. The candidate is uncommitted and requires independent
Sol re-review. T07a, T07b and the wire gates remain open.
