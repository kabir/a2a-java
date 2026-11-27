package org.a2aproject.sdk.tests.multiversion.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import org.a2aproject.sdk.compat03.spec.Message_v0_3;
import org.a2aproject.sdk.compat03.spec.StreamingEventKind_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskArtifactUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskStatusUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.Task_v0_3;
import org.a2aproject.sdk.compat03.transport.rest.handler.RestHandler_v0_3;
import org.a2aproject.sdk.grpc.utils.StreamDecodeResult;
import org.a2aproject.sdk.grpc.utils.StreamDecoder;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.apps.common.Phase3MutationScenarios;
import org.a2aproject.sdk.server.apps.common.Phase3OldObserver;
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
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

/** P3-T18 REST production slice: the shared scenarios against the real reference server. */
@QuarkusTest
@TestProfile(Phase3RestTestProfile.class)
public class Phase3RestMutationTest extends Phase3MutationScenarios {

    @Inject
    A2ATestRoutes ingress;

    @Inject
    TestUtilsBean testUtils;

    @Inject
    Vertx vertx;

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
    protected List<String> drainIngress() {
        return ingress.drainProtocolVersions();
    }

    @Override
    protected void commitWithoutPublication(Task task) {
        testUtils.saveTask(task);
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
    protected int pushConfigCount(String taskId) {
        return testUtils.pushConfigCount(taskId);
    }

    @Override
    protected void send03Message(String taskId, String contextId, String text) throws Exception {
        Public03ClientSupport.sendToTask(transportUrl(), taskId, contextId, text);
    }

    /**
     * Finite demand is applied to the publisher of the real {@code HTTPRestStreamingResponse} that the reference
     * routes hand to the SSE writer: {@code RestHandler.subscribeToTask} for 1.0 and
     * {@code RestHandler_v0_3.resubscribeTask} for 0.3, both obtained from the injected production beans. The
     * observer requests one JSON frame at a time, exercising the handlers' projection, their own one-at-a-time
     * subscription to the event stream and the tube buffering. Every frame is decoded as the older client decodes
     * the REST wire payload: the strict 1.0 stream decoder (which rejects generations, user-artifact provenance and
     * message updates) and the strict 0.3 protobuf-JSON parser. Only the SSE text framing and the socket are left
     * out, because the SSE writer subscribes with unbounded demand.
     */
    @Override
    protected Phase3OldObserver<?> observeUnderFiniteDemand(String version, String taskId) throws Exception {
        if (version.equals("1.0")) {
            HTTPRestResponse response = restHandler.subscribeToTask(context("1.0"), "", taskId, null);
            Phase3OldObserver<String> observer = new Phase3OldObserver<>(this::frame10Wire);
            streamingPublisher(response).subscribe(observer);
            return observer;
        }
        RestHandler_v0_3.HTTPRestResponse response = restHandler03.resubscribeTask(taskId, context("0.3"));
        Phase3OldObserver<String> observer = new Phase3OldObserver<>(this::frame03Wire);
        streamingPublisher(response).subscribe(observer);
        return observer;
    }

    @AfterEach
    void noFrameWasUndecodableByTheOlderClient() {
        assertTrue(undecodableOldFrames.isEmpty(),
                () -> "older-version clients could not decode these REST frames: " + undecodableOldFrames);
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

    private Phase3OldObserver.Frame frame10Wire(String json) {
        StreamDecodeResult decoded = StreamDecoder.decodeJson(json, "1.0");
        if (decoded instanceof StreamDecodeResult.Known known) {
            return frame10(known.event());
        }
        undecodableOldFrames.add("1.0 " + decoded + " <- " + json);
        return new Phase3OldObserver.Frame("undecodable", 0, null, null, List.of());
    }

    private Phase3OldObserver.Frame frame03Wire(String json) {
        try {
            org.a2aproject.sdk.compat03.grpc.StreamResponse.Builder builder =
                    org.a2aproject.sdk.compat03.grpc.StreamResponse.newBuilder();
            JsonFormat.parser().merge(json, builder);
            StreamingEventKind_v0_3 event = switch (builder.getPayloadCase()) {
                case MSG -> ProtoUtils_v0_3.FromProto.message(builder.getMsg());
                case TASK -> ProtoUtils_v0_3.FromProto.task(builder.getTask());
                case STATUS_UPDATE -> ProtoUtils_v0_3.FromProto.taskStatusUpdateEvent(builder.getStatusUpdate());
                case ARTIFACT_UPDATE -> ProtoUtils_v0_3.FromProto.taskArtifactUpdateEvent(builder.getArtifactUpdate());
                default -> throw new IllegalArgumentException("no 0.3 stream payload: " + builder.getPayloadCase());
            };
            return frame03(event);
        } catch (InvalidProtocolBufferException | RuntimeException e) {
            undecodableOldFrames.add("0.3 " + e + " <- " + json);
            return new Phase3OldObserver.Frame("undecodable", 0, null, null, List.of());
        }
    }

    private static ServerCallContext context(String version) {
        HashMap<String, Object> state = new HashMap<>();
        state.put(ServerCallContext.TRANSPORT_KEY, TransportProtocol.HTTP_JSON);
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, state, Set.of(), version);
    }

    private static Phase3OldObserver.Frame frame10(StreamingEventKind event) {
        if (event instanceof Task task) {
            return new Phase3OldObserver.Frame("task", task.generation(), null, state10(task.status().state()),
                    task.artifacts().stream().map(Artifact::artifactId).toList());
        }
        if (event instanceof TaskStatusUpdateEvent status) {
            return new Phase3OldObserver.Frame("status", status.generation(), null, state10(status.status().state()),
                    List.of());
        }
        if (event instanceof TaskArtifactUpdateEvent artifact) {
            return new Phase3OldObserver.Frame("artifact", artifact.generation(), artifact.artifact().artifactId(), null,
                    List.of());
        }
        if (event instanceof TaskMessageUpdateEvent message) {
            return new Phase3OldObserver.Frame("message", message.generation(), null, null, List.of());
        }
        return new Phase3OldObserver.Frame("other:" + event.getClass().getSimpleName(), 0, null, null, List.of());
    }

    private static @Nullable String state10(org.a2aproject.sdk.spec.TaskState state) {
        return state == org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED ? "completed" : state.name();
    }

    private static Phase3OldObserver.Frame frame03(StreamingEventKind_v0_3 event) {
        if (event instanceof Task_v0_3 task) {
            return new Phase3OldObserver.Frame("task", 0, null, task.status().state().asString(),
                    task.artifacts().stream().map(Artifact_v0_3::artifactId).toList());
        }
        if (event instanceof TaskStatusUpdateEvent_v0_3 status) {
            return new Phase3OldObserver.Frame("status", 0, null, status.status().state().asString(), List.of());
        }
        if (event instanceof TaskArtifactUpdateEvent_v0_3 artifact) {
            return new Phase3OldObserver.Frame("artifact", 0, artifact.artifact().artifactId(), null, List.of());
        }
        if (event instanceof Message_v0_3) {
            return new Phase3OldObserver.Frame("message", 0, null, null, List.of());
        }
        return new Phase3OldObserver.Frame("other:" + event.getClass().getSimpleName(), 0, null, null, List.of());
    }

    @Override
    protected Phase3OldObserver.TaskRead read03Task(String taskId) throws Exception {
        Task_v0_3 task = Public03ClientSupport.getTask(transportUrl(), taskId);
        return new Phase3OldObserver.TaskRead(task.status().state().asString(), task.status().state().isFinal(),
                task.artifacts().stream().map(Artifact_v0_3::artifactId).toList(),
                task.history().stream().map(Message_v0_3::messageId).toList());
    }

    @Override
    protected void assertRawMalformedFinalArtifactRejected(String taskId, String contextId, String otherTaskId)
            throws Exception {
        for (String finalElement : List.of(
                "{\"taskId\":\"%1$s\",\"contextId\":\"%2$s\"}",
                "{\"taskId\":\"%1$s\",\"contextId\":\"%2$s\",\"artifact\":{\"artifactId\":\"\",\"parts\":[{\"text\":\"x\"}]}}",
                "{\"taskId\":\"%3$s\",\"contextId\":\"%2$s\",\"artifact\":{\"artifactId\":\"raw-other\","
                        + "\"parts\":[{\"text\":\"x\"}]}}")) {
            String body = """
                    {"message":{"messageId":"raw-malformed-msg","taskId":"%1$s","contextId":"%2$s","role":"ROLE_USER",
                        "parts":[{"text":"phase3:noop"}]},
                      "artifactUpdates":[
                        {"taskId":"%1$s","contextId":"%2$s","artifact":{"artifactId":"raw-ok","parts":[{"text":"ok"}]}},
                        %4$s]}
                    """.formatted(taskId, contextId, otherTaskId, finalElement.formatted(taskId, contextId, otherTaskId));
            HttpRequest request = HttpRequest.newBuilder().uri(URI.create(transportUrl() + "/message:send"))
                    .header("Content-Type", "application/json").header("A2A-Version", "1.1")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            JsonObject payload = JsonParser.parseString(response.body()).getAsJsonObject();
            assertEquals(422, response.statusCode(), response.body());
            assertTrue(payload.has("error"), "a malformed final artifact element must be rejected: " + response.body());
            assertEquals("INVALID_PARAMS", payload.getAsJsonObject("error").getAsJsonArray("details").get(0)
                    .getAsJsonObject().get("reason").getAsString(), response.body());
        }
    }
}
