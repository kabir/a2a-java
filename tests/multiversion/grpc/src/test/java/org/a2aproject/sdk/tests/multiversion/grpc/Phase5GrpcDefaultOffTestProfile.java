package org.a2aproject.sdk.tests.multiversion.grpc;

import java.util.Map;

import io.quarkus.test.junit.QuarkusTestProfile;

/** Uses the isolated private registration fixture while leaving live-cohort authority at its default-off value. */
public final class Phase5GrpcDefaultOffTestProfile implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
        return Phase5GrpcLiveTestProfile.fixtureOverrides(false);
    }

    @Override
    public String getConfigProfile() {
        return "test";
    }
}
