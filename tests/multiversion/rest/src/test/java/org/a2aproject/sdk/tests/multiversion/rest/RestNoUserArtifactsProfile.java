package org.a2aproject.sdk.tests.multiversion.rest;

/** The Phase 3 REST profile for a server whose effective agent card does not advertise client-written artifacts. */
public class RestNoUserArtifactsProfile extends RestScenarioTestProfile {

    @Override
    protected boolean userArtifacts() {
        return false;
    }
}
