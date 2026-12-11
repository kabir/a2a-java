package org.a2aproject.sdk.tests.multiversion.grpc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import jakarta.inject.Inject;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.a2aproject.sdk.server.PublicAgentCard;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.Test;

/** Checks the selected multiversion barrier authority honors the default-off live-cohort setting. */
@QuarkusTest
@TestProfile(Phase5GrpcDefaultOffTestProfile.class)
class Phase5GrpcDefaultOffTaskStoreTest {
    @Inject
    TaskStore taskStore;

    @Inject
    @PublicAgentCard
    AgentCard publicAgentCard;

    @Test
    void selectedBarrierStoreLeavesLiveCohortDisabledWhenNoOverrideIsPresent() {
        assertInstanceOf(InMemoryTaskStore.class, taskStore);
        assertFalse(((InMemoryTaskStore) taskStore).liveCohortEnabled());
        AgentCard privateFixtureCard;
        try {
            privateFixtureCard = Phase5GrpcFixtureCards.resolve(publicAgentCard,
                    ((InMemoryTaskStore) taskStore).liveCohortEnabled());
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("could not inspect the effective private fixture card", failure);
        }
        assertFalse(privateFixtureCard.capabilities().userArtifacts());
        assertFalse(publicAgentCard.capabilities().userArtifacts(),
                "default-off leaves ordinary discovery capability disabled too");
    }
}
