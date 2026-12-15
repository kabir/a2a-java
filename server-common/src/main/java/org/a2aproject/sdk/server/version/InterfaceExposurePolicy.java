package org.a2aproject.sdk.server.version;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.a2aproject.sdk.server.AgentCardResolver;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.spec.util.ProtocolVersions;

/** Shared tuple checks for registration validation, discovery and request dispatch. */
public final class InterfaceExposurePolicy {

    private InterfaceExposurePolicy() {
    }

    public static boolean matches(InterfaceRegistration registration, AgentInterface descriptor,
            String configuredEndpoint, String tenant, String version) {
        return registration.matches(descriptor, configuredEndpoint, tenant, version);
    }

    /**
     * Keeps only registered descriptors for one binding. Descriptors for other bindings remain available on a
     * mixed card. A streaming 1.1 registration must have its complete descriptor tuple before it can be exposed.
     */
    public static AgentCard filterCard(AgentCard card, TransportProtocol binding,
            InterfaceRegistration registration, String configuredEndpoint, String tenant) {
        return filterCard(card, binding, registration, configuredEndpoint, tenant, false);
    }

    /** Retains exact private fixture descriptors for request validation. Discovery uses {@link #filterCard}. */
    public static AgentCard filterRequestCard(AgentCard card, TransportProtocol binding,
            InterfaceRegistration registration, String configuredEndpoint, String tenant) {
        return filterCard(card, binding, registration, configuredEndpoint, tenant, true);
    }

    private static AgentCard filterCard(AgentCard card, TransportProtocol binding,
            InterfaceRegistration registration, String configuredEndpoint, String tenant, boolean requestView) {
        String normalizedTenant = AgentCardResolver.normalizeTenantForResolution(tenant);
        if (registration != null) {
            validateRegistrationTuple(registration, binding, configuredEndpoint, normalizedTenant);
            validateStreamingTuple(card, registration, configuredEndpoint, normalizedTenant);
        }

        List<AgentInterface> exposed = new ArrayList<>();
        for (AgentInterface descriptor : card.supportedInterfaces()) {
            if (!binding.asString().equals(descriptor.protocolBinding())) {
                exposed.add(descriptor);
                continue;
            }
            // Experimental 1.1 registrations are private fixture routes. The descriptor may be
            // used to validate that route, but is never part of either discovery card.
            if (!requestView && registration != null && registration.privateFixture()
                    && ProtocolVersions.V1_1.equals(descriptor.protocolVersion())) {
                continue;
            }
            if (registration != null && registration.versions().contains(descriptor.protocolVersion())
                    && matches(registration, descriptor, configuredEndpoint, normalizedTenant,
                            descriptor.protocolVersion())) {
                exposed.add(descriptor);
            }
        }
        if (exposed.equals(card.supportedInterfaces())) {
            return card;
        }
        return AgentCard.builder(card).supportedInterfaces(exposed).build();
    }

    /** Fails configuration or dynamic tenant resolution with the missing tuple in the diagnostic. */
    public static void validateStreamingTuple(AgentCard card, InterfaceRegistration registration,
            String configuredEndpoint, String tenant) {
        if (!card.capabilities().streaming() || !registration.versions().contains(ProtocolVersions.V1_1)) {
            return;
        }
        if (!registration.privateFixture()) {
            throw new IllegalStateException("Streaming 1.1 is not enabled for discoverable tuple ("
                    + registration.binding().asString() + ", " + configuredEndpoint + ", "
                    + AgentCardResolver.normalizeTenantForResolution(tenant) + ", 1.1)");
        }
        boolean present = card.supportedInterfaces().stream()
                .anyMatch(descriptor -> matches(registration, descriptor, configuredEndpoint, tenant,
                        ProtocolVersions.V1_1));
        if (!present) {
            String tuple = "(" + registration.binding().asString() + ", " + configuredEndpoint + ", "
                    + AgentCardResolver.normalizeTenantForResolution(tenant) + ", 1.1)";
            throw new IllegalStateException("Incomplete streaming 1.1 interface tuple " + tuple);
        }
    }

    private static void validateRegistrationTuple(InterfaceRegistration registration, TransportProtocol binding,
            String configuredEndpoint, String tenant) {
        if (registration.binding() != binding
                || !registration.endpoint().equals(configuredEndpoint)
                || !Objects.equals(registration.tenant(), tenant)) {
            throw new IllegalStateException("Interface registration does not match configured tuple ("
                    + binding.asString() + ", " + configuredEndpoint + ", " + tenant + ", "
                    + registration.versions() + ")");
        }
    }
}
