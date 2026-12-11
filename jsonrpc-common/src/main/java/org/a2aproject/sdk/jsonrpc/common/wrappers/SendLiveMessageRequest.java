package org.a2aproject.sdk.jsonrpc.common.wrappers;

import static org.a2aproject.sdk.spec.A2AMethods.SEND_LIVE_MESSAGE_METHOD;

import org.a2aproject.sdk.spec.StreamRequest;

/** JSON-RPC request envelope for the pinned SendLiveMessage method. */
public final class SendLiveMessageRequest extends StreamingJSONRPCRequest<StreamRequest> {

    public SendLiveMessageRequest(String jsonrpc, Object id, StreamRequest params) {
        super(jsonrpc, SEND_LIVE_MESSAGE_METHOD, id, params);
    }
}
