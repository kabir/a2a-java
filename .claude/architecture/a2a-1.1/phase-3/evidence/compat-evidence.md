# P3-T20 compatibility evidence (step 1 of the gate)

Workspace: `support/a2a-1.1.0` at HEAD `22226270a` (rebased onto `origin/support/a2a-1.1.0`).
Machine: Java 17.0.20.1, Maven 3.10.2. Python: Python 3.15.2 installed from the Fedora `updates` repo with `dnf` (the machine had no Python; this was approved by the developer).

## 0.3 fixture harness (unchanged `phase-0/fixtures/run.py`)

| Command | Exit | Result |
| --- | ---: | --- |
| `classpath.py "$PWD" --version 0.3 --output phase-3/evidence/candidate-0.3.cp` | 0 | Classpath from `compat-0.3/spec-grpc` Surefire report; SHA-256 `ee45ef0684d33363ed3ec782a4bde122c9487fa8e1e4c4e4c1022c645df58b42` |
| `run.py --version 0.3 --classpath-file <abs>/candidate-0.3.cp` | 0 | `PASS: 24 wire comparisons; 2 known-failure fingerprints` (same as the Phase 2 record). Log: `run-0.3.log` |

The two known-failure fingerprints are the historical REST send-params and REST task-kind fingerprints.

## 1.0 endpoint and protobuf comparison

The 1.0 `classpath.py` read the `spec-grpc` report, which lacks the server classes, so the probes did not compile against it (Phase 2 hit the same problem). The probe classpath was therefore read from the `server-common` Surefire report (same `java.class.path` property, same report-reading method), SHA-256 `ba0468c45726f79527000e0f3ce1f4d587b48839ae13c639593c64cdd73a96a5`, 69 entries. The harness script itself was not modified.

Candidate probes (phase-2 sources, unchanged) were compiled and run against that classpath. Outputs are in new Phase 3 directories.

| Check | Result |
| --- | --- |
| `SelectedVersionProtoFixtureProbe` (protobuf payloads) | 4/4 pass (JSON and binary). Hashes equal Phase 2 |
| `SelectedVersionProtoHttpProbe` + `SelectedVersionEventHttpProbe` run | exit 0 each; outputs in `candidate-1.0-http-output/` and `candidate-1.0-event-output/` |
| Candidate output hashes vs Phase 2 recorded candidate hashes | all 8 JSON outputs (4 event, rest-task, cancel, get, send) equal the Phase 2 hashes, so the bytes are unchanged since Phase 2 |
| `compare-json-outputs.py` vs checked-in `phase-0/fixtures/expected/1.0` (events) | **0/4 pass** (logged in `compare-1.0-event-vs-expected.log`) |
| `compare-json-outputs.py` vs checked-in `phase-0/fixtures/expected/1.0` (HTTP) | **1/4 pass** (cancel passes; rest-task, get, send fail) (`compare-1.0-http-vs-expected.log`) |

Interpretation, not yet resolved: Phase 2 did not compare these outputs to the checked-in `expected/1.0` `.json` files as a pass. Its accepted comparison was against outputs from an isolated frozen Phase 0 runtime (8/8 serializer-body parity, 4 event files and 4 HTTP bodies), and that frozen runtime and its classpath (`/var/folders/...`) no longer exist on this machine. The four event and three HTTP mismatches against `expected/1.0` are therefore carried over from Phase 2, not new in Phase 3. The frozen-runtime parity cannot be re-run here without rebuilding the frozen runtime from source revision `2817ed78d02d9a6e609dafdf7f5129484edef017`. Whether to do that, or to accept the Phase 2 disposition, needs a developer decision.

## Not run

- The Phase 2 frozen-runtime serializer parity (see above).
- Phase 0 0.3 frozen-runtime comparisons beyond what `run.py` reports.

## Developer disposition (2026-11-30)

The developer accepted the Phase 2 disposition for the frozen-runtime parity. The
frozen Phase 0 runtime is not rebuilt. The 1.0 `expected/1.0` mismatches above are
carried from Phase 2, not new in Phase 3. The candidate outputs are byte-equal to the
Phase 2 candidate outputs, so the serializer behaviour is unchanged.

## T20 command groups already covered by the full build (test.log, HEAD 22226270a)

- Group 1 (server-common, client/base, JPA task store, JPA push store, replicated core): all in the full build. Zero failures.
- Group 2 (multiversion jsonrpc, rest, grpc verify): all in the full build. Zero failures.
- Group 3 (targeted compat/transport selectors): `VersionedOutputProjectorTest` 3/3, `ProjectingPublisherTest` 4/4, `PushNotificationSenderTest` 50/50, `PushNotificationPayloadFormatter_v0_3_Test` 7/7, `JSONRPCHandlerTest` 80 (1 pre-existing disabled skip), `RestHandlerTest` 104/104, `GrpcHandlerTest` 77/77, `Phase2ProjectionTest` 2/2.

## Java 17 clean install

`test.log` shows `clean` for every module, Java 17.0.20.1, 175 artifact installs, `BUILD SUCCESS` finished 2026-11-30T09:12:47Z (20:14 total). The "Required Java version 21" lines are Maven ignoring newer Quarkus plugin versions it cannot run on Java 17. The pinned plugin version was used.
