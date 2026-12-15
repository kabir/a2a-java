package org.a2aproject.sdk.tests.multiversion.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;

import jakarta.inject.Inject;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import org.a2aproject.sdk.client.ClientBuilder;
import org.a2aproject.sdk.client.http.vertx.VertxA2AHttpClient;
import org.a2aproject.sdk.client.transport.rest.RestTransport;
import org.a2aproject.sdk.client.transport.rest.RestTransportConfigBuilder;
import org.a2aproject.sdk.compat03.grpc.utils.ProtoUtils_v0_3;
import org.a2aproject.sdk.compat03.spec.Artifact_v0_3;
import org.a2aproject.sdk.compat03.spec.StreamingEventKind_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskArtifactUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskStatusUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.Task_v0_3;
import org.a2aproject.sdk.compat03.transport.rest.handler.RestHandler_v0_3;
import org.a2aproject.sdk.grpc.utils.StreamDecodeResult;
import org.a2aproject.sdk.grpc.utils.StreamDecoder;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.apps.common.OldVersionObserver;
import org.a2aproject.sdk.server.apps.common.CursorPaginationScenarios;
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.transport.rest.handler.RestHandler;
import org.a2aproject.sdk.transport.rest.handler.RestHandler.HTTPRestResponse;
import org.a2aproject.sdk.transport.rest.handler.RestHandler.HTTPRestStreamingResponse;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * P4-T08 REST slice: cursor observation scenarios against the reference server, plus the raw wire cases of the cursor
 * rules (HTTP status and error reason), which the public client can hide.
 */
@QuarkusTest
@TestProfile(RestScenarioTestProfile.class)
public class RestCursorPaginationTest extends CursorPaginationScenarios {

    @Inject
    TestUtilsBean testUtils;

    @Inject
    Vertx vertx;

    @Inject
    RequestHandler requestHandler;

    @Inject
    RestHandler restHandler;

    @Inject
    RestHandler_v0_3 restHandler03;

    private final List<String> undecodableOldFrames = new CopyOnWriteArrayList<>();

    @Override
    protected String transportProtocol() {
        return TransportProtocol.HTTP_JSON.asString();
    }

    @Override
    protected String transportUrl() {
        return "http://localhost:8081";
    }

    @Override
    protected void configureTransport(ClientBuilder builder) {
        builder.withTransport(RestTransport.class,
                new RestTransportConfigBuilder().httpClient(new VertxA2AHttpClient(vertx)));
    }

    @Override
    protected @Nullable Task storedTask(String taskId) {
        return testUtils.getTask(taskId);
    }

    @Override
    protected void deleteStoredTask(String taskId) {
        testUtils.deleteTask(taskId);
    }

    @Override
    protected int childQueueCount(String taskId) {
        return testUtils.getChildQueueCount(taskId);
    }

    @Override
    protected int longPollWaiterCount() {
        return waitersOf(requestHandler);
    }

    @Override
    protected void commitWithoutPublication(Task task) {
        testUtils.saveTask(task);
    }

    /** As {@code RestMutationTest}: finite demand on the publisher of the real streaming response. */
    @Override
    protected OldVersionObserver<?> observeUnderFiniteDemand(String version, String taskId) throws Exception {
        if (version.equals("1.0")) {
            HTTPRestResponse response = restHandler.subscribeToTask(context("1.0"), streamingTenant("1.0"), taskId, null);
            OldVersionObserver<String> observer = new OldVersionObserver<>(this::frame10Wire);
            streamingPublisher(response).subscribe(observer);
            return observer;
        }
        RestHandler_v0_3.HTTPRestResponse response = restHandler03.resubscribeTask(taskId, context("0.3"));
        OldVersionObserver<String> observer = new OldVersionObserver<>(this::frame03Wire);
        streamingPublisher(response).subscribe(observer);
        return observer;
    }

    @AfterEach
    void noFrameWasUndecodableByTheOlderClient() {
        assertTrue(undecodableOldFrames.isEmpty(),
                () -> "older-version clients could not decode these REST frames: " + undecodableOldFrames);
    }

    // ---- REST-specific: raw wire results of the cursor rules ----------------------------------------------------

    @Test
    public void rawSelectedOneZeroRejectsAnyCursorWithUnsupportedOperation() throws Exception {
        Task base = createWorkingTask();

        for (long cursor : new long[] {0, base.generation(), 1000, -1}) {
            Raw response = subscribe("1.0", base.id(), String.valueOf(cursor));
            assertEquals("UNSUPPORTED_OPERATION", response.reason(), "selected 1.0 with cursor " + cursor + ": " + response);
            assertEquals(400, response.status(), "selected 1.0 with cursor " + cursor + ": " + response);
        }
        assertEquals(0, childQueueCount(base.id()), "a rejected observation leaves no child queue");
    }

    @Test
    public void rawSelectedOneOneRejectsNegativeAndNonNumericCursorAsInvalidParams() throws Exception {
        Task base = createWorkingTask();

        Raw negative = subscribe("1.1", base.id(), "-1");
        Raw nonNumeric = subscribe("1.1", base.id(), "abc");

        assertEquals(422, negative.status(), negative.toString());
        assertEquals("INVALID_PARAMS", negative.reason(), negative.toString());
        assertEquals(422, nonNumeric.status(), nonNumeric.toString());
        assertEquals("INVALID_PARAMS", nonNumeric.reason(), nonNumeric.toString());
        assertEquals(0, childQueueCount(base.id()), "a rejected observation leaves no child queue");
    }

    @Test
    public void rawSelectedOneOneCursorOnUnknownTaskIsTaskNotFound() throws Exception {
        Raw unknown = subscribe("1.1", "p4-unknown-" + System.nanoTime(), "3");

        assertEquals(404, unknown.status(), unknown.toString());
        assertEquals("TASK_NOT_FOUND", unknown.reason(), unknown.toString());
    }

    @Test
    public void rawSelectedOneOneCursorOnTerminalTaskIsUnsupportedOperation() throws Exception {
        Task base = createWorkingTask();
        Outcome done = observe(open("1.1", false, false), input(base, "raw-done", "phase3:artifacts-complete", null));
        assertNull(done.failure(), String.valueOf(done.failure()));

        Raw terminal = subscribe("1.1", base.id(), String.valueOf(base.generation()));

        assertEquals("UNSUPPORTED_OPERATION", terminal.reason(), terminal.toString());
    }

    private record Raw(int status, JsonObject body) {
        String reason() {
            if (!body.has("error")) {
                return "";
            }
            return body.getAsJsonObject("error").getAsJsonArray("details").get(0).getAsJsonObject()
                    .get("reason").getAsString();
        }

        @Override
        public String toString() {
            return "HTTP " + status + " " + body;
        }
    }

    /** A selected 1.1 caller subscribes with GET, a selected 1.0 caller with POST; the cursor is a query parameter. */
    private Raw subscribe(String version, String taskId, String cursor) throws Exception {
        URI uri = URI.create(transportUrl() + "/" + streamingTenant(version) + "/tasks/" + taskId
                + ":subscribe?lastSeenGeneration=" + cursor);
        HttpRequest.Builder request = HttpRequest.newBuilder().uri(uri).header("A2A-Version", version)
                .header("Accept", "text/event-stream, application/json");
        request = version.equals("1.0") ? request.POST(HttpRequest.BodyPublishers.noBody()) : request.GET();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request.build(),
                HttpResponse.BodyHandlers.ofString());
        assertFalse(response.body().isBlank(), "the response must carry an error: HTTP " + response.statusCode());
        return new Raw(response.statusCode(), JsonParser.parseString(response.body()).getAsJsonObject());
    }

    private static Flow.Publisher<String> streamingPublisher(HTTPRestResponse response) {
        if (response instanceof HTTPRestStreamingResponse streaming && response.getStatusCode() == 200) {
            return streaming.getPublisher();
        }
        throw new AssertionError("expected a streaming REST response but got " + response);
    }

    private static Flow.Publisher<String> streamingPublisher(RestHandler_v0_3.HTTPRestResponse response) {
        if (response instanceof RestHandler_v0_3.HTTPRestStreamingResponse streaming
                && response.getStatusCode() == 200) {
            return streaming.getPublisher();
        }
        throw new AssertionError("expected a streaming 0.3 REST response but got " + response);
    }

    private OldVersionObserver.Frame frame10Wire(String json) {
        StreamDecodeResult decoded = StreamDecoder.decodeJson(json, "1.0");
        if (decoded instanceof StreamDecodeResult.Known known) {
            return frame10(known.event());
        }
        undecodableOldFrames.add("1.0 " + decoded + " <- " + json);
        return new OldVersionObserver.Frame("undecodable", 0, null, null, List.of());
    }

    private OldVersionObserver.Frame frame03Wire(String json) {
        try {
            org.a2aproject.sdk.compat03.grpc.StreamResponse.Builder builder =
                    org.a2aproject.sdk.compat03.grpc.StreamResponse.newBuilder();
            JsonFormat.parser().merge(json, builder);
            StreamingEventKind_v0_3 event = switch (builder.getPayloadCase()) {
                case TASK -> ProtoUtils_v0_3.FromProto.task(builder.getTask());
                case STATUS_UPDATE -> ProtoUtils_v0_3.FromProto.taskStatusUpdateEvent(builder.getStatusUpdate());
                case ARTIFACT_UPDATE -> ProtoUtils_v0_3.FromProto.taskArtifactUpdateEvent(builder.getArtifactUpdate());
                default -> throw new IllegalArgumentException("no 0.3 stream payload: " + builder.getPayloadCase());
            };
            return frame03(event);
        } catch (InvalidProtocolBufferException | RuntimeException e) {
            undecodableOldFrames.add("0.3 " + e + " <- " + json);
            return new OldVersionObserver.Frame("undecodable", 0, null, null, List.of());
        }
    }

    private static ServerCallContext context(String version) {
        HashMap<String, Object> state = new HashMap<>();
        state.put(ServerCallContext.TRANSPORT_KEY, TransportProtocol.HTTP_JSON);
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, state, Set.of(), version);
    }

    private static OldVersionObserver.Frame frame10(StreamingEventKind event) {
        if (event instanceof Task task) {
            return new OldVersionObserver.Frame("task", task.generation(), null, state10(task.status().state()),
                    task.artifacts().stream().map(Artifact::artifactId).toList());
        }
        if (event instanceof TaskStatusUpdateEvent status) {
            return new OldVersionObserver.Frame("status", status.generation(), null, state10(status.status().state()),
                    List.of());
        }
        if (event instanceof TaskArtifactUpdateEvent artifact) {
            return new OldVersionObserver.Frame("artifact", artifact.generation(), artifact.artifact().artifactId(), null,
                    List.of());
        }
        if (event instanceof TaskMessageUpdateEvent message) {
            return new OldVersionObserver.Frame("message", message.generation(), null, null, List.of());
        }
        return new OldVersionObserver.Frame("other:" + event.getClass().getSimpleName(), 0, null, null, List.of());
    }

    private static @Nullable String state10(org.a2aproject.sdk.spec.TaskState state) {
        return state == org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED ? "completed" : state.name();
    }

    private static OldVersionObserver.Frame frame03(StreamingEventKind_v0_3 event) {
        if (event instanceof Task_v0_3 task) {
            return new OldVersionObserver.Frame("task", 0, null, task.status().state().asString(),
                    task.artifacts().stream().map(Artifact_v0_3::artifactId).toList());
        }
        if (event instanceof TaskStatusUpdateEvent_v0_3 status) {
            return new OldVersionObserver.Frame("status", 0, null, status.status().state().asString(), List.of());
        }
        if (event instanceof TaskArtifactUpdateEvent_v0_3 artifact) {
            return new OldVersionObserver.Frame("artifact", 0, artifact.artifact().artifactId(), null, List.of());
        }
        return new OldVersionObserver.Frame("other:" + event.getClass().getSimpleName(), 0, null, null, List.of());
    }
}
