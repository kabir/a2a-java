package org.a2aproject.sdk.tests.multiversion.rest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Field;

import jakarta.inject.Inject;

import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.InMemoryWebhookDispatchGate;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.junit.jupiter.api.Test;

/**
 * Checks the selected multiversion barrier authority keeps the production store semantics: the default-off live
 * cohort and the app-scoped webhook dispatch gate that {@code OrderedWebhookDispatcher} reads. The previous no-arg
 * wiring of the barrier alternative initialized webhook lanes on a private raw gate, so every ordered webhook batch
 * was silently dropped; sharing the CDI gate bean is what restores terminal webhook delivery on this fixture.
 */
@QuarkusTest
@TestProfile(Phase3RestTestProfile.class)
class Phase5RestDefaultOffTaskStoreTest {

    @Inject
    TaskStore taskStore;

    @Inject
    InMemoryWebhookDispatchGate cdiGate;

    @Test
    void selectedBarrierStoreSharesTheCdiGateAndLeavesLiveCohortDisabled() throws Exception {
        assertInstanceOf(Phase5BarrierTaskStore.class, taskStore);
        assertFalse(((InMemoryTaskStore) taskStore).liveCohortEnabled(),
                "the barrier alternative must keep the live cohort default-off");
        Object store = ClientProxy.unwrap(taskStore);
        Field gate = InMemoryTaskStore.class.getDeclaredField("webhookDispatchGate");
        gate.setAccessible(true);
        assertSame(cdiGate, gate.get(store),
                "the barrier store's commits must initialize webhook lanes on the app-scoped gate bean");
    }
}
