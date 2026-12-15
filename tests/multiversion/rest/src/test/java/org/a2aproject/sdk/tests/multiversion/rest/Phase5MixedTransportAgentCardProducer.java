package org.a2aproject.sdk.tests.multiversion.rest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;

import org.a2aproject.sdk.server.ExtendedAgentCard;
import org.a2aproject.sdk.server.PublicAgentCard;
import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.server.version.InterfaceRegistrationResolver;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.TransportProtocol;

/** Test-only card that advertises the two HTTP bindings mounted by the mixed-front-door fixture. */
@Alternative
@ApplicationScoped
public class Phase5MixedTransportAgentCardProducer {

    static final AtomicInteger RESOLUTIONS = new AtomicInteger();

    @Inject
    Instance<InterfaceRegistrationResolver> registrations;

    @Produces
    @PublicAgentCard
    @ExtendedAgentCard
    public AgentCard agentCard() {
        RESOLUTIONS.incrementAndGet();
        List<AgentInterface> supportedInterfaces = new ArrayList<>();
        addInterfaces(supportedInterfaces, TransportProtocol.HTTP_JSON);
        addInterfaces(supportedInterfaces, TransportProtocol.JSONRPC);
        return AgentCard.builder()
                .name("p5-mixed-http-test-card")
                .description("P5-T04 mixed HTTP binding fixture")
                .version("1.0")
                .documentationUrl("http://example.com/docs")
                .capabilities(AgentCapabilities.builder().streaming(false).pushNotifications(true)
                        .extendedAgentCard(true).userArtifacts(true).build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .supportedInterfaces(supportedInterfaces)
                .build();
    }

    private void addInterfaces(List<AgentInterface> destination, TransportProtocol binding) {
        InterfaceRegistration registration = registrations.get().resolve(binding, null);
        if (registration == null) {
            throw new IllegalStateException("No test registration for " + binding);
        }
        destination.addAll(registration.supportedInterfaces());
    }
}
