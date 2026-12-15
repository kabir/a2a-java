package org.a2aproject.sdk.spec.util;

/** Compile-time constants for the A2A protocol wire versions handled by this SDK. */
public final class ProtocolVersions {

    /** A2A protocol version 0.3 (legacy wire form). */
    public static final String V0_3 = "0.3";

    /** A2A protocol version 1.0 (legacy model/server default). */
    public static final String V1_0 = "1.0";

    /** A2A protocol version 1.1 (current client default). */
    public static final String V1_1 = "1.1";

    private ProtocolVersions() {
    }
}
