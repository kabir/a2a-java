package org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance.common;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;

import org.a2aproject.sdk.extras.taskstore.database.jpa.JpaDatabaseTaskStore;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * Test-only CDI alternative that enables the durable JPA live cohort on the packaged Phase 5 fixture
 * nodes, exactly at the seam the T03b/T03a plan exercises.
 *
 * <p>The production {@link JpaDatabaseTaskStore} keeps {@code liveCohortEnabled() == false}: that method
 * gates every durable claim acquisition, and no production default changes here. This alternative is
 * selected only inside the packaged fixture apps, activates only under the explicit
 * {@code a2a.test.phase5-live-fixture} opt-in together with the production
 * {@code a2a.execution.live-cohort.enabled} property, and inherits everything else from the real JPA
 * store: both packaged nodes keep sharing the same PostgreSQL persistence unit, the same execution-owner
 * anchor rows and the same production JPA defaults. All durable claims still go through the production
 * {@code JpaTaskExecutionOwnerTransactions} seam of the parent implementation.
 */
@ApplicationScoped
@Alternative
@Priority(60)
public class Phase5LiveJpaTaskStore extends JpaDatabaseTaskStore {

    private final boolean liveCohortEnabled;

    /** CDI constructor: resolves the optional authorization provider exactly like the production store. */
    @Inject
    public Phase5LiveJpaTaskStore(@Any Instance<TaskAuthorizationProvider> authorizationProviderInstance) {
        super(authorizationProviderInstance);
        this.liveCohortEnabled = Phase5LiveProfile.enabled() && ConfigProvider.getConfig()
                .getOptionalValue("a2a.execution.live-cohort.enabled", Boolean.class).orElse(false);
    }

    /** Kept for the bean's no-arg proxy path; never selected for the fixture profile. */
    public Phase5LiveJpaTaskStore() {
        super();
        this.liveCohortEnabled = false;
    }

    /** The fixture opt-in is the only switch; the production store default stays disabled. */
    @Override
    public boolean liveCohortEnabled() {
        return liveCohortEnabled && super.executionOwnerGuardsEnabled();
    }

    /** Fixture evidence that the alternative (not the production store) backs this node's handler. */
    void onStartup(@Observes @jakarta.annotation.Priority(4000) StartupEvent event) {
        if (liveCohortEnabled) {
            Phase3Instrumentation.trace("phase5-live-store", "node=" + Phase5LiveProfile.nodeId()
                    + " store=" + getClass().getSimpleName() + " liveCohort=true");
        }
    }
}
