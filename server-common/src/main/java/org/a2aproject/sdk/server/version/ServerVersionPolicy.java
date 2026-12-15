package org.a2aproject.sdk.server.version;

import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.jspecify.annotations.Nullable;

/** Immutable request policy; 1.1 registrations are experimental until the full contract is implemented. */
public enum ServerVersionPolicy {
    V0_3(ProtocolVersions.V0_3), V1_0(ProtocolVersions.V1_0), V1_1(ProtocolVersions.V1_1);

    private final String protocolVersion;

    ServerVersionPolicy(String protocolVersion) {
        this.protocolVersion = protocolVersion;
    }

    public String protocolVersion() {
        return protocolVersion;
    }

    /** Whether this contract carries the Phase 2 task provenance and message-update fields. */
    public boolean supportsPhase2Output() {
        return this == V1_1;
    }

    /** Resolves the binding default without inferring a version from the SDK or service name. */
    public static String resolveVersion(@Nullable String requested) {
        return requested == null || requested.isBlank() ? ProtocolVersions.V0_3 : requested.trim();
    }

    /** Unknown requests retain the legacy error envelope while version validation rejects them. */
    public static ServerVersionPolicy forRequest(@Nullable String requested) {
        return switch (resolveVersion(requested)) {
            case ProtocolVersions.V0_3 -> V0_3;
            case ProtocolVersions.V1_1 -> V1_1;
            default -> V1_0;
        };
    }

    public int httpStatus(int code) {
        A2AErrorCodes error = A2AErrorCodes.fromCode(code);
        if (error == null) {
            return 500;
        }
        if (this == V1_1) {
            return switch (error) {
                case TASK_NOT_CANCELABLE, CONTENT_TYPE_NOT_SUPPORTED -> 400;
                case INVALID_AGENT_RESPONSE -> 500;
                default -> error.httpCode();
            };
        }
        return error.httpCode();
    }

    public String grpcStatus(int code) {
        A2AErrorCodes error = A2AErrorCodes.fromCode(code);
        if (error == null) {
            return "UNKNOWN";
        }
        if (this == V1_1) {
            return switch (error) {
                case PUSH_NOTIFICATION_NOT_SUPPORTED, UNSUPPORTED_OPERATION, VERSION_NOT_SUPPORTED -> "FAILED_PRECONDITION";
                default -> error.grpcStatus();
            };
        }
        return error.grpcStatus();
    }
}
