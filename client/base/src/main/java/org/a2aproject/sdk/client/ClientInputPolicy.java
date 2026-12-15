package org.a2aproject.sdk.client;

import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.jspecify.annotations.Nullable;

/** Preflight checks for companion parameters whose semantics are not available on every selected path. */
final class ClientInputPolicy {
    private ClientInputPolicy() {
    }

    /**
     * Validates a send and, for selected 1.1, rejects locally (before any I/O) an explicit generation guard on a
     * task whose generation signal this client already found unreliable.
     */
    static void validateSend(String version, SendInputParams params, AgentCard card, GenerationReliability reliability)
            throws A2AClientException {
        validateSend(version, params, card, reliability, null);
    }

    static void validateSend(String version, SendInputParams params, AgentCard card, GenerationReliability reliability,
            @Nullable String boundTaskId) throws A2AClientException {
        validateSend(version, params, card);
        if (ProtocolVersions.V1_1.equals(version)) {
            reliability.requireGuardAllowed(params, boundTaskId);
        }
    }

    /**
     * A cursor needs selected 1.1 and a task whose generations this client still trusts; it is rejected before any
     * I/O otherwise. A no-cursor observation has no generation reliance.
     */
    static void validateObserve(String version, ObserveTaskParams params, GenerationReliability reliability)
            throws A2AClientException {
        if (params.lastSeenGeneration() == null) {
            return;
        }
        if (!ProtocolVersions.V1_1.equals(version)) {
            throw new A2AClientException("Cursor observation requires protocol version 1.1");
        }
        reliability.requireGenerationRelianceAllowed(params.id(), "Cursor observation");
    }

    static void validateSend(String version, SendInputParams params, AgentCard card) throws A2AClientException {
        boolean legacy = ProtocolVersions.V1_0.equals(version);
        if (!legacy && !ProtocolVersions.V1_1.equals(version)) {
            throw new A2AClientException("Unsupported selected protocol version: " + version);
        }
        if (legacy && !params.artifactUpdates().isEmpty()) {
            throw new A2AClientException("Artifact input requires protocol version 1.1");
        }
        if (!params.artifactUpdates().isEmpty() && !card.capabilities().userArtifacts()) {
            throw new A2AClientException("Agent does not advertise userArtifacts");
        }
        if (params.configuration() != null) {
            if (legacy && (params.configuration().ifGenerationMatch() != null
                    || params.configuration().timelineLength() != null)) {
                throw new A2AClientException("Input guards and timeline limits require protocol version 1.1");
            }
            if (legacy) {
                rejectDeliveryVersion(params.configuration().taskPushNotificationConfig());
            }
        }
    }

    static void validateTaskQuery(String version, TaskQueryParams params, GenerationReliability reliability)
            throws A2AClientException {
        if (params.currentGeneration() != null) {
            if (ProtocolVersions.V1_0.equals(version)) {
                throw new A2AClientException("Current-generation task queries require protocol version 1.1");
            }
            reliability.requireGenerationRelianceAllowed(params.id(), "Current-generation task query");
        }
        if (ProtocolVersions.V1_0.equals(version) && params.timelineLength() != null) {
            throw new A2AClientException("Timeline limits require protocol version 1.1");
        }
    }

    static void validateListTasks(String version, ListTasksParams params) throws A2AClientException {
        if (ProtocolVersions.V1_0.equals(version) && params.timelineLength() != null) {
            throw new A2AClientException("Timeline limits require protocol version 1.1");
        }
    }

    /** An explicit delivery version needs selected 1.1; selected 1.0 keeps rejecting it before any I/O. */
    static void validatePushNotificationConfig(String version, TaskPushNotificationConfig params)
            throws A2AClientException {
        if (ProtocolVersions.V1_0.equals(version) && params.protocolVersion() != null) {
            throw new A2AClientException("Push notification delivery-version selection requires protocol version 1.1");
        }
    }

    /** Selected 1.0 has no delivery-version field, for a send configuration as for a stand-alone config. */
    private static void rejectDeliveryVersion(@Nullable TaskPushNotificationConfig config) throws A2AClientException {
        if (config != null && config.protocolVersion() != null) {
            throw new A2AClientException("Push notification delivery-version selection requires protocol version 1.1");
        }
    }
}
