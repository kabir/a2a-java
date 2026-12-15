package org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance.common;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;

import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;

/**
 * Test-only opt-in that boots this packaged fixture node in the Quarkus <em>test</em> launch profile.
 *
 * <p>The production gate in {@code QuarkusGrpcHandler} confines the process-local gRPC live fixture to
 * non-NORMAL launch modes; this starter never touches that gate. Any production app keeps the NORMAL
 * refusal. Only the packaged fixture containers of the Phase 5 live scenarios set
 * {@code a2a.test.phase5-live-fixture=true} through the environment, which is the explicit developer
 * decision of the packaged-node boot profile that the T03a plan left open. The starter observer runs at
 * the highest priority so the launch mode is declared before any startup validation reads it.
 */
@ApplicationScoped
public class LiveFixtureProfileStarter {

    void declareTestLaunchProfile(@Observes @Priority(1) StartupEvent event) {
        if (!LiveFixtureProfile.enabled()) {
            return;
        }
        if (LaunchMode.current() != LaunchMode.TEST) {
            LaunchMode.set(LaunchMode.TEST);
        }
        ClusterInstrumentation.trace("phase5-live-profile", "node=" + LiveFixtureProfile.nodeId()
                + " launch-mode=TEST (explicit fixture opt-in)");
    }
}
