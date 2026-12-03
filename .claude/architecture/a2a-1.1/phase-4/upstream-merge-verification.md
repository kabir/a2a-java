# Upstream merge verification

- Branch before merge — `support/a2a-1.1.0` at `0764730e`
- Upstream — `a2aproject/a2a-java` `main` at `2e258a9a5e2874b9bb9535b64a9131bef481e0fd`
- Assignment window — 2026-12-03 22:33–2026-12-04 00:33 UTC
- Environment — Java 17.0.20.1 and Maven 3.10.2, with Podman providing the Docker API
- Assignment model policy — Luna medium/normal for implementation and Sol medium/normal for targeted diagnosis. Session model settings were unavailable for verification. No delegated sessions were requested.

## Build attempts

1. `mvn clean install` reached JSON-RPC client transport and failed on three
   `ProtocolVersionTest` URL assertions. Upstream endpoint normalization
   explicitly adds the default port and strips an empty JSON-RPC root path.
   The assertions now expect the normalized URL and still verify tenant scope.
2. `mvn -B -ntp clean install -rf :a2a-java-sdk-client-transport-jsonrpc` resumed
   the reactor after the assertion updates. All three client transport modules
   passed. `ClientBuilderTest.rejectsInvalidAgentCardEndpointThroughClientException`
   failed during client transport selection. The test now explicitly selects
   the 1.0 interface it advertised so that it reaches endpoint validation.
3. `mvn -B -ntp clean install -rf :a2a-java-sdk-client` resumed from client base, which passed. Five tests in
   `BlockingSendMessageStaleStateTest` failed in server core because the shared
   client request used `ROLE_AGENT`. The fixture now uses `ROLE_USER`, as required
   by upstream validation.
4. `mvn -B -ntp clean install -rf :a2a-java-sdk-server-common` resumed from server core. All modules through the multitenancy router passed.
   Five JSON-RPC multiversion tests then failed because the public 0.3 client
   fixture sent an agent-role message. The JSON-RPC, REST and gRPC copies of
   the fixture now use the user role for the client request.
5. `mvn -B -ntp clean install -rf :a2a-java-sdk-tests-multiversion-jsonrpc` resumed from the multiversion tests and finished with `BUILD SUCCESS`
   for all seven remaining modules. Across the initial invocation and four
   resumes, all 83 modules passed.

## Intermittent failures

The merge verification observed no intermittent test failures. Every failure
above had a specific, corrected mismatch between the upstream changes and
the branch’s test expectations or fixtures. For historical Phase 4 flake
evidence, see [verification.md](verification.md#6-flake-investigation-and-environment-fault).
