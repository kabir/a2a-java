package org.a2aproject.sdk.server.grpc.quarkus;

import java.util.HashMap;
import java.util.Map;

import io.quarkus.test.junit.QuarkusTestProfile;

public class Phase5GrpcLiveTestProfile implements QuarkusTestProfile {
    public Phase5GrpcLiveTestProfile() {
    }

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> settings = new HashMap<>();
        settings.put("test.identity.auto-auth", "false");
        settings.put("quarkus.test.security.auth.enabled", "false");
        settings.put("test.authorization.enabled", "true");
        settings.put("test.task-authorization.enabled", "true");
        settings.put("a2a.execution.live-cohort.enabled", "true");
        settings.put("quarkus.security.users.embedded.enabled", "true");
        settings.put("quarkus.security.users.embedded.plain-text", "true");
        settings.put("quarkus.security.users.embedded.users.testuser", "testpass");
        settings.put("quarkus.security.users.embedded.roles.testuser", "user");
        settings.put("quarkus.http.auth.basic", "true");
        settings.put("quarkus.http.auth.proactive", "true");
        settings.put("test.a2a.p5-live-fixture", "true");
        settings.put("a2a.grpc.live.fixture.enabled", "true");
        settings.put("a2a.grpc.live.fixture.endpoint", "grpc://p5-live-private");
        return Map.copyOf(settings);
    }

    @Override
    public String getConfigProfile() {
        return "test";
    }
}
