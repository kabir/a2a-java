package org.a2aproject.sdk.tests.multiversion.grpc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import jakarta.inject.Inject;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.junit.jupiter.api.Test;

/** Checks the selected multiversion barrier authority honors the default-off live-cohort setting. */
@QuarkusTest
@TestProfile(Phase5GrpcDefaultOffTestProfile.class)
class Phase5GrpcDefaultOffTaskStoreTest {
    @Inject
    TaskStore taskStore;

    @Test
    void selectedBarrierStoreLeavesLiveCohortDisabledWhenNoOverrideIsPresent() {
        assertInstanceOf(InMemoryTaskStore.class, taskStore);
        assertFalse(((InMemoryTaskStore) taskStore).liveCohortEnabled());
    }
}
