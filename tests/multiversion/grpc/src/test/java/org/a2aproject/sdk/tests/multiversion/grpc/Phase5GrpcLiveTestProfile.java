package org.a2aproject.sdk.tests.multiversion.grpc;

import java.util.HashMap;
import java.util.Map;

import io.quarkus.test.junit.QuarkusTestProfile;

/** Private authenticated P5 live fixture setup, matching the owning T06 reference test. */
public final class Phase5GrpcLiveTestProfile implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
        return fixtureOverrides(true);
    }

    static Map<String, String> fixtureOverrides(boolean enableLiveCohort) {
        Map<String, String> settings = new HashMap<>();
        settings.put("test.identity.auto-auth", "false");
        settings.put("test.authorization.enabled", "true");
        settings.put("test.task-authorization.enabled", "true");
        if (enableLiveCohort) {
            settings.put("a2a.execution.live-cohort.enabled", "true");
        }
        settings.put("quarkus.security.users.embedded.enabled", "true");
        settings.put("quarkus.security.users.embedded.plain-text", "true");
        settings.put("quarkus.security.users.embedded.users.testuser", "testpass");
        settings.put("quarkus.security.users.embedded.roles.testuser", "user");
        settings.put("quarkus.http.auth.basic", "true");
        settings.put("quarkus.http.auth.proactive", "true");
        settings.put("test.a2a.p5-live-fixture", "true");
        settings.put("a2a.grpc.live.fixture.enabled", "true");
        settings.put("a2a.grpc.live.fixture.endpoint", "grpc://p5-live-private");
        settings.put("quarkus.arc.selected-alternatives",
                "org.a2aproject.sdk.server.apps.common.TestHttpClient,"
                        + "org.a2aproject.sdk.compat03.conversion.TestHttpClient_v0_3,"
                        + "org.a2aproject.sdk.integrations.microprofile.MicroProfileConfigProvider,"
                        + Phase5GrpcLiveRegistrationResolver.class.getName());
        return Map.copyOf(settings);
    }

    @Override
    public String getConfigProfile() {
        return "test";
    }
}
