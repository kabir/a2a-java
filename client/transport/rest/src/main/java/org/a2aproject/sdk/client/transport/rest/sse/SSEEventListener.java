package org.a2aproject.sdk.client.transport.rest.sse;

import java.util.concurrent.CancellationException;
import java.util.concurrent.Future;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.logging.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.protobuf.InvalidProtocolBufferException;
import org.a2aproject.sdk.client.http.ServerSentEvent;
import org.a2aproject.sdk.client.transport.spi.ClientProtocolVersion;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.sse.AbstractSSEEventListener;
import org.a2aproject.sdk.client.transport.rest.RestErrorMapper;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.grpc.utils.ProtoJsonUtils;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.grpc.utils.StreamDecodeResult;
import org.a2aproject.sdk.grpc.utils.StreamDecoder;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.jspecify.annotations.Nullable;

/**
 * REST transport implementation of SSE event listener.
 * Handles parsing of JSON-formatted protobuf messages from REST SSE streams.
 */
public class SSEEventListener extends AbstractSSEEventListener {

    private static final Logger LOGGER = Logger.getLogger(SSEEventListener.class.getName());
    private final @Nullable String protocolVersion;

    public SSEEventListener(Consumer<StreamingEventKind> eventHandler,
            @Nullable Consumer<Throwable> errorHandler) {
        super(eventHandler, errorHandler);
        this.protocolVersion = null;
    }

    /** Creates a selected-1.1 reader that publishes raw decoded transport frames. */
    public SSEEventListener(String protocolVersion, TransportObservation observation) {
        super(observation);
        this.protocolVersion = ClientProtocolVersion.validate(protocolVersion);
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new IllegalArgumentException("Raw REST SSE observations require protocol version 1.1");
        }
    }

    public void onComplete() {
        LOGGER.fine("SSEEventListener.onComplete() called - signaling successful stream completion");
        completeObservation();
    }

    /** Signals cancellation by the transport. */
    public void onCancel() {
        signalTerminal(new CancellationException("REST transport closed"));
    }

    @Override
    public void onMessage(ServerSentEvent event, @Nullable Future<Void> completableFuture) {
        if (protocolVersion != null) {
            parseAndPublishFrame(event.data(), completableFuture);
            return;
        }
        try {
            LOGGER.fine("REST SSE raw data: " + event.data());
            org.a2aproject.sdk.grpc.StreamResponse.Builder builder = org.a2aproject.sdk.grpc.StreamResponse.newBuilder();
            ProtoJsonUtils.mergeIgnoringUnknownFields(event.data(), builder);
            StreamResponse.PayloadCase payload = builder.getPayloadCase();
            if (payload == StreamResponse.PayloadCase.ERROR
                    || (payload == StreamResponse.PayloadCase.PAYLOAD_NOT_SET && isErrorEvent(event.data()))) {
                // Legacy REST errors use the HTTP error envelope. The expanded proto also has an error field.
                signalTerminal(RestErrorMapper.mapRestError(event.data(), 500));
                return;
            }
            parseAndHandleMessage(builder.build(), completableFuture);
        } catch (InvalidProtocolBufferException e) {
            signalTerminal(RestErrorMapper.mapRestError(event.data(), 500));
        }
    }

    private void parseAndPublishFrame(String payload, @Nullable Future<Void> future) {
        String selectedVersion = protocolVersion;
        if (selectedVersion == null) {
            failObservation(new IllegalStateException("Versioned REST SSE reader has no selected protocol version"),
                    future);
            return;
        }
        if (isHttpErrorEnvelope(payload)) {
            // The REST server reports an in-stream failure with the HTTP error envelope, not a StreamError frame.
            failObservation(RestErrorMapper.mapRestError(payload, 500), future);
            return;
        }
        StreamDecodeResult decoded = StreamDecoder.decodeJson(payload, selectedVersion);
        long encodedSize = payload.getBytes(StandardCharsets.UTF_8).length;
        if (decoded instanceof StreamDecodeResult.Known known) {
            handleFrame(new TransportFrame(known.event(), known.notes().unknownSkipped(),
                    known.notes().skippedTimelineGenerations(), null, encodedSize), future);
        } else if (decoded instanceof StreamDecodeResult.Ignored ignored) {
            handleFrame(new TransportFrame(null, true, ignored.notes().skippedTimelineGenerations(), null, encodedSize),
                    future);
        } else if (decoded instanceof StreamDecodeResult.LocalRejection rejection) {
            handleFrame(new TransportFrame(null, false, java.util.List.of(), rejection.error(), encodedSize), future);
        } else if (decoded instanceof StreamDecodeResult.Malformed malformed) {
            failObservation(malformed.cause(), future);
        }
    }

    /**
     * An in-stream HTTP error envelope carries a numeric {@code code} or protocol {@code details}; a {@code StreamError}
     * frame carries a string {@code code} and neither of those, so the two never overlap.
     */
    private static boolean isHttpErrorEnvelope(String data) {
        try {
            JsonElement json = JsonParser.parseString(data);
            if (!json.isJsonObject() || !json.getAsJsonObject().has("error")
                    || !json.getAsJsonObject().get("error").isJsonObject()) {
                return false;
            }
            var error = json.getAsJsonObject().getAsJsonObject("error");
            return error.has("details")
                    || (error.has("code") && error.get("code").isJsonPrimitive() && error.get("code").getAsJsonPrimitive().isNumber());
        } catch (JsonParseException e) {
            return false;
        }
    }

    private static boolean isErrorEvent(String data) {
        try {
            JsonElement json = JsonParser.parseString(data);
            return json.isJsonObject() && json.getAsJsonObject().has("error");
        } catch (JsonParseException e) {
            return false;
        }
    }

    /**
     * Parses a StreamResponse protobuf message and delegates to the base class for event handling.
     *
     * @param response The parsed StreamResponse
     * @param future Optional future for controlling the SSE connection
     */
    private void parseAndHandleMessage(StreamResponse response, @Nullable Future<Void> future) {
        StreamingEventKind event;
        switch (response.getPayloadCase()) {
            case MESSAGE ->
                event = ProtoUtils.FromProto.message(response.getMessage());
            case TASK ->
                event = ProtoUtils.FromProto.task(response.getTask());
            case STATUS_UPDATE ->
                event = ProtoUtils.FromProto.taskStatusUpdateEvent(response.getStatusUpdate());
            case ARTIFACT_UPDATE ->
                event = ProtoUtils.FromProto.taskArtifactUpdateEvent(response.getArtifactUpdate());
            default -> {
                LOGGER.warning("Invalid stream response " + response.getPayloadCase());
                signalTerminal(new IllegalStateException("Invalid stream response from server: " + response.getPayloadCase()));
                return;
            }
        }
        
        // Delegate to base class for common event handling and auto-close logic
        handleEvent(event, future);
    }

}
