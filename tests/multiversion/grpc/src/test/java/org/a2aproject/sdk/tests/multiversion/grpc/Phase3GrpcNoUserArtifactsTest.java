package org.a2aproject.sdk.tests.multiversion.grpc;

import jakarta.inject.Inject;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.a2aproject.sdk.client.ClientBuilder;
import org.a2aproject.sdk.client.transport.grpc.GrpcManagedChannelOptions;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransport;
import org.a2aproject.sdk.client.transport.grpc.GrpcTransportConfigBuilder;
import org.a2aproject.sdk.server.apps.common.Phase3CapabilityScenarios;
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.jspecify.annotations.Nullable;

/** P3-T19 capability scenarios against a gRPC server whose effective card has no client-artifact capability. */
@QuarkusTest
@TestProfile(Phase3GrpcNoUserArtifactsProfile.class)
public class Phase3GrpcNoUserArtifactsTest extends Phase3CapabilityScenarios {

    @Inject
    TestUtilsBean testUtils;

    @Override
    protected String transportProtocol() {
        return TransportProtocol.GRPC.asString();
    }

    @Override
    protected String transportUrl() {
        return "localhost:8081";
    }

    @Override
    protected void configureTransport(ClientBuilder builder) {
        builder.withTransport(GrpcTransport.class,
                new GrpcTransportConfigBuilder().managedChannel(GrpcManagedChannelOptions.builder().usePlaintext().build()));
    }

    @Override
    protected @Nullable Task storedTask(String taskId) {
        return testUtils.getTask(taskId);
    }

    @Override
    protected void deleteStoredTask(String taskId) {
        testUtils.deleteTask(taskId);
    }
}
