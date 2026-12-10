# P5-T06 implementation progress

## Assignment record

- Base: `support/a2a-1.1.0` at `7414b18ab4d13f350f7911dea0c557dec1352460`.
- Requested model and role: `gpt-6-luna`, bounded implementation, medium reasoning, normal speed.
- Observable model metadata: the session identifies as `gpt-6-luna`; reasoning effort and serving speed are not exposed as telemetry.
- Started: 2026-12-10 15:34:30 UTC.
- Deadline: 2026-12-10 17:34:30 UTC (two-hour assignment backstop).
- Initial checkout: clean.
- Initial verification: none.

## Progress

- Read the P5-T06 implementation boundary and supplied implementation handoff.
- Implemented the shared interface exposure policy and applied it to registration
  validation, dispatch version checks, effective card resolution, and public and
  extended discovery views. Added mixed-binding/version and invalid-tuple tests.
- Added the opt-in, development/test-only gRPC fixture route with configured
  endpoint and exact tuple checks, early response headers, context leases, and a
  separate bounded live-control admission lane.
- Implemented serialized duplex lifecycle and flow control in `GrpcHandler`,
  including local stream errors, rejected-opener replacement, observation demand,
  readiness-gated bounded output, half-close, terminal delivery, and cancellation
  cleanup without task cancellation.
- Added disabled-route gate tests and real local gRPC duplex tests for opener
  replacement, retained/cursorless attach, terminal delivery, cancellation on
  both sides of invocation, admission saturation, and ordinary-call progress.

## Verification and failed approaches

- Passed the supplied gRPC selector:
  `timeout -k 30s 20m mvn -B -ntp -pl spec-grpc,transport/grpc,reference/grpc -am -Dtest=Phase2CodecTest,StreamResponseMapperTest,GrpcHandlerTest,QuarkusGrpcHandlerLongPollExecutorTest,Phase5GrpcLiveHandlerTest -Dsurefire.failIfNoSpecifiedTests=false test`
- Passed the supplied server-common/reference-common selector:
  `timeout -k 30s 20m mvn -B -ntp -pl server-common,reference/common -am -Dtest=AgentCardRequestPolicyTest,VersionRouterTest,Phase5ReferenceAdmissionTest,Phase5LiveExchangeTest -Dsurefire.failIfNoSpecifiedTests=false test`
- Surefire reports confirm all selected classes ran: 165 tests total, zero
  failures, errors, or skips. This includes the T04 long-poll and admission
  regressions and the T02 live-exchange regression.
- `git diff --check` passed. Spotless is configured to skip by default. An
  explicit formatter attempt with skipping disabled failed because the bundled
  formatter is incompatible with the available Java 17 runtime; generated-file
  formatting changes were reverted, retaining only the intended mapper change.
- No commit created. No subagents used. No changes made outside T06 scope.

## Review correction — 2026-12-10

- Assignment remained on the reviewed HEAD `7414b18ab4d13f350f7911dea0c557dec1352460`.
  Rechecked the supplied candidate patch SHA-256 as
  `f638f01ae5103f155f94110869f69e0c12fc4220ab66412321087e97c88add8f` and
  replayed it from HEAD; its tree matched the reviewed/live tree
  `326ec360b60f10591c66c485dc07618ca681e821`, including the untracked files.
- Review finding 1: the live gRPC fixture now has an exact private 1.1
  registration and a private card. Its tuple is omitted from public and
  authenticated extended discovery. Tests cover both resolver views, direct
  version validation, missing discoverable streaming tuples, disabled fixture
  dispatch, private dispatch, and eligible legacy/non-streaming 1.1 tuples.
- Review finding 2: opening registration, tenant, context, and exchange remain
  tentative until the T02 opener binds. Rejected exchanges close once. The
  authenticated synthetic duplex regression rejects tenant A's opener, accepts
  tenant B on the same call, rejects a later A frame, and delivers a later B
  frame to B's exchange.
- Review finding 3: unchecked drain callback failures enter terminal cleanup;
  the deterministic throwing-publisher test verifies exchange and observation
  cleanup and exactly-once release of admission and context resources.
- Review finding 4: a generated gRPC duplex client reaches the Quarkus fixture
  registration and `DefaultRequestHandler` T02 exchange. It uses Basic auth,
  verifies the authenticated extended card omits the fixture, accesses a
  request-scoped bean under the retained context, commits a later input through
  the T02 exchange, and verifies cancellation releases the context lease.
- The test-only `AgentExecutorProducer` exposes its `LiveAgentExecutor` bean
  type and keeps the live executor active while it reads, allowing the real T02
  lease to accept later frames. The integration profile enables the in-memory
  live-cohort authority required by T02.
- New regressions passed with failure-ignore disabled:
  `AgentCardRequestPolicyTest` (14), `VersionRouterTest` (12), `GrpcHandlerTest`
  (87), `Phase5GrpcLiveHandlerTest` (8), and
  `Phase5GrpcLiveIntegrationTest` (1). Run log:
  `/tmp/p5-t06-new-regressions.log`.
  The generated-client integration report is
  `reference/grpc/target/surefire-reports/org.a2aproject.sdk.server.grpc.quarkus.Phase5GrpcLiveIntegrationTest.txt`.
- Supplied gRPC selector passed with failure-ignore disabled (125 tests):
  `/tmp/p5-t06-selector-grpc.log`. Owning Surefire reports:
  `spec-grpc/target/surefire-reports/org.a2aproject.sdk.grpc.utils.Phase2CodecTest.txt`,
  `spec-grpc/target/surefire-reports/org.a2aproject.sdk.grpc.mapper.StreamResponseMapperTest.txt`,
  `transport/grpc/target/surefire-reports/org.a2aproject.sdk.transport.grpc.handler.GrpcHandlerTest.txt`,
  `reference/grpc/target/surefire-reports/org.a2aproject.sdk.server.grpc.quarkus.QuarkusGrpcHandlerLongPollExecutorTest.txt`,
  and `reference/grpc/target/surefire-reports/org.a2aproject.sdk.server.grpc.quarkus.Phase5GrpcLiveHandlerTest.txt`.
- Supplied server-common/reference-common selector passed with failure-ignore
  disabled (38 tests): `/tmp/p5-t06-selector-server.log`. Owning Surefire reports:
  `server-common/target/surefire-reports/org.a2aproject.sdk.server.AgentCardRequestPolicyTest.txt`,
  `server-common/target/surefire-reports/org.a2aproject.sdk.server.requesthandlers.Phase5LiveExchangeTest.txt`,
  `reference/common/target/surefire-reports/org.a2aproject.sdk.server.common.quarkus.VersionRouterTest.txt`,
  and `reference/common/target/surefire-reports/org.a2aproject.sdk.server.common.quarkus.Phase5ReferenceAdmissionTest.txt`.
- Earlier unprivileged attempts could not bind local gRPC sockets in this
  sandbox. The authorized test path used passwordless `sudo`; the new local
  gRPC regressions and both selectors then passed. No required test remains
  blocked.
- The correction pass continued the recorded `gpt-6-luna` implementation role;
  separate model telemetry was not exposed in this session. Astra was not
  selected.
- Exact regression command:
  `sudo -n env JAVA_HOME=/home/agentuser/.sdkman/candidates/java/17.0.20.1+1-tem PATH=/opt/apache-maven-3.10.2/bin:/home/agentuser/.sdkman/candidates/java/17.0.20.1+1-tem/bin:/usr/bin:/bin timeout -k 30s 20m mvn -B -ntp -Dmaven.repo.local=/home/agentuser/.m2/repository -pl server-common,reference/common,spec-grpc,transport/grpc,reference/grpc -am -Dtest=AgentCardRequestPolicyTest,VersionRouterTest,GrpcHandlerTest,Phase5GrpcLiveHandlerTest,Phase5GrpcLiveIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false test`
- Exact gRPC selector command:
  `sudo -n env JAVA_HOME=/home/agentuser/.sdkman/candidates/java/17.0.20.1+1-tem PATH=/opt/apache-maven-3.10.2/bin:/home/agentuser/.sdkman/candidates/java/17.0.20.1+1-tem/bin:/usr/bin:/bin timeout -k 30s 20m mvn -B -ntp -Dmaven.repo.local=/home/agentuser/.m2/repository -pl spec-grpc,transport/grpc,reference/grpc -am -Dtest=Phase2CodecTest,StreamResponseMapperTest,GrpcHandlerTest,QuarkusGrpcHandlerLongPollExecutorTest,Phase5GrpcLiveHandlerTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false test`
- Exact server-common/reference-common selector command:
  `sudo -n env JAVA_HOME=/home/agentuser/.sdkman/candidates/java/17.0.20.1+1-tem PATH=/opt/apache-maven-3.10.2/bin:/home/agentuser/.sdkman/candidates/java/17.0.20.1+1-tem/bin:/usr/bin:/bin timeout -k 30s 20m mvn -B -ntp -Dmaven.repo.local=/home/agentuser/.m2/repository -pl server-common,reference/common -am -Dtest=AgentCardRequestPolicyTest,VersionRouterTest,Phase5ReferenceAdmissionTest,Phase5LiveExchangeTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=false test`
- Review-correction diagnosis retained the failed intermediate Quarkus attempts:
  `/tmp/p5-t06-correction-integration3.log` through
  `/tmp/p5-t06-correction-integration13.log`. Those failures exposed missing
  live-cohort test configuration and a test executor that returned before its
  live session ended; the final regression run passed after both were corrected.
- Final replay evidence includes untracked files. Candidate, correction, and
  complete-patch replay tree IDs, patch hashes, and artifact paths are recorded
  in `/tmp/p5-t06-review.sHbDCj/manifest.txt`; `git diff --check` passed.
- The two-hour assignment deadline remains 2026-12-10 17:34:30 UTC. Work is
  uncommitted. Stop here for the independent Sol re-review; no follow-on task
  has been started.
