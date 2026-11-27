package org.a2aproject.sdk.tests.multiversion.grpc;

/** The Phase 3 gRPC profile for a server whose effective agent card does not advertise client-written artifacts. */
public class Phase3GrpcNoUserArtifactsProfile extends Phase3GrpcTestProfile {

    @Override
    protected boolean userArtifacts() {
        return false;
    }
}
