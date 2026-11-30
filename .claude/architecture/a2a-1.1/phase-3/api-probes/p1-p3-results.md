# P3-T20 API probes P1–P3: results

Runner: `run-p1-p3.sh` (recreates the Phase 2 javac flags: Error Prone 2.42.0, NullAway 0.12.10,
`--release 17`, `--enable-preview`, `--should-stop=ifError=FLOW`). Outputs and logs:
`phase-3/evidence/api-probes-p1-p3/`. Summary: `summary.txt`.

Deviation: the probe POM (`pom.xml`) and sources are copied unchanged from `phase-2/api-probes`.
Its `artifactId` still says `a2a-phase2-api-probes`. The Maven antrun wrapper was not run; javac was
invoked directly with the same flags. The processor classpath came from `dependency:build-classpath`
of the copied POM (`evidence/processor.cp`, 23 entries).

Classpaths (SHA-256 in the evidence directory):
- Candidate: `evidence/candidate-1.0-server-common.cp` (69 entries, server-common report).
- Frozen 1.0: the 11 Phase 1 archive jars (`phase-1/compatibility/legacy-compile-sdk.tar.gz`, all hashes match
  `legacy-compile-manifest.json`) followed by the non-repo external dependencies of the candidate classpath.

| ID | Check | Result |
| --- | --- | --- |
| P1 | Frozen `LegacyCaller` compile | exit 0 |
| P1 | Frozen `LegacyCaller` run | exit 0, `Task record components=6` |
| P1 | Frozen `LegacySwitch` compile | exit 0 |
| P1 | Candidate `LegacyCaller` compile (NullAway on) | exit 0 |
| P1 | Candidate `LegacyCaller` run | exit 0, `Task record components=8` |
| P1 | Candidate `LegacySwitch` compile | exit 1, two "switch expression does not cover all possible input values" errors (the approved D1 break; not a regression) |
| P2 | Phase 1/2 `legacy-api-probes.jar` `LegacyCaller` on candidate bytecode | exit 0, `Task record components=8` |
| P3 | NullAway on the candidate caller (`params.message().parts()`) | no NullAway diagnostic. `MessageSendParams.message` is a non-null record component, so the dereference is valid |

NullAway control (`negative-control/`): a file dereferencing a `@Nullable` value compiled with the same flags
fails with `[NullAway] dereferenced expression value() is @Nullable`, so the analysis was active.

P4–P6 are recorded in [p4-p7-results.md](p4-p7-results.md). P7 is covered by Phase 2 evidence.
