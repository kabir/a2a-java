package org.a2aproject.sdk.client.transport.spi.interceptors;

import java.util.Map;

/**
 * A context passed with each client call, allowing for call-specific.
 * configuration and data passing. Such as authentication details or
 * request deadlines.
 */
public class ClientCallContext {

    /** Reserved state key for the complete context active during one selected-wrapper invocation. */
    public static final String ACTIVE_CALL_CONTEXT_STATE_KEY = ClientCallContext.class.getName()
            + ".activeCallContext";

    private final Map<String, Object> state;
    private final Map<String, String> headers;

    public ClientCallContext(Map<String, Object> state, Map<String, String> headers) {
        this.state = state;
        this.headers = headers;
    }

    public Map<String, Object> getState() {
        return state;
    }

    public Map<String, String> getHeaders() {
        return headers;
    }
}
