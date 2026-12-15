package org.a2aproject.sdk.tests.multiversion.jsonrpc;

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

import jakarta.inject.Inject;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import org.a2aproject.sdk.client.ClientBuilder;
import org.a2aproject.sdk.client.http.vertx.VertxA2AHttpClient;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransport;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransportConfigBuilder;
import org.a2aproject.sdk.compat03.conversion.Convert_v0_3_To10RequestHandler;
import org.a2aproject.sdk.compat03.spec.Artifact_v0_3;
import org.a2aproject.sdk.compat03.spec.StreamingEventKind_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskArtifactUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskIdParams_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskStatusUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.Task_v0_3;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.apps.common.OldVersionObserver;
import org.a2aproject.sdk.server.apps.common.CursorPaginationScenarios;
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.version.VersionedOutputProjector;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * P4-T07 JSON-RPC slice: cursor observation scenarios against the reference server.
 */
@QuarkusTest
@TestProfile(JsonRpcScenarioTestProfile.class)
public class JsonRpcCursorPaginationTest extends CursorPaginationScenarios {

    @Inject
    TestUtilsBean testUtils;

    @Inject
    Vertx vertx;

    @Inject
    RequestHandler requestHandler;

    @Inject
    Convert_v0_3_To10RequestHandler convert03;

    @Override
    protected String transportProtocol() {
        return TransportProtocol.JSONRPC.asString();
    }

    @Override
    protected String transportUrl() {
        return "http://localhost:8081";
    }

    @Override
    protected void configureTransport(ClientBuilder builder) {
        builder.withTransport(JSONRPCTransport.class,
                new JSONRPCTransportConfigBuilder().httpClient(new VertxA2AHttpClient(vertx)));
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

    @Override
    protected OldVersionObserver<?> observeUnderFiniteDemand(String version, String taskId) throws Exception {
        if (version.equals("1.0")) {
            OldVersionObserver<StreamingEventKind> observer = new OldVersionObserver<>(JsonRpcCursorPaginationTest::frame10);
            ServerCallContext context = context("1.0");
            VersionedOutputProjector.projectStream(requestHandler.onSubscribeToTask(new TaskIdParams(taskId), context),
                    context.getVersionPolicy()).subscribe(observer);
            return observer;
        }
        OldVersionObserver<StreamingEventKind_v0_3> observer = new OldVersionObserver<>(JsonRpcCursorPaginationTest::frame03);
        convert03.onResubscribeToTask(new TaskIdParams_v0_3(taskId), context("0.3")).subscribe(observer);
        return observer;
    }

    // ---- JSON-RPC-specific: raw wire results of the cursor rules ------------------------------------------------

    @Test
    public void rawSelectedOneZeroRejectsAnyCursorWithUnsupportedOperation() throws Exception {
        Task base = createWorkingTask();

        for (long cursor : new long[] {0, base.generation(), 1000}) {
            JsonObject response = rawStream("1.0", "{\"id\":\"%s\",\"lastSeenGeneration\":%d}".formatted(base.id(), cursor));
            assertEquals(-32004, code(response), "selected 1.0 with cursor " + cursor + ": " + response);
        }
    }

    @Test
    public void rawSelectedOneOneRejectsNegativeCursorAsInvalidParams() throws Exception {
        Task base = createWorkingTask();

        JsonObject negative = rawStream("1.1", "{\"id\":\"%s\",\"lastSeenGeneration\":-1}".formatted(base.id()));

        assertEquals(-32602, code(negative), negative.toString());
        assertEquals(0, childQueueCount(base.id()), "a rejected observation leaves no child queue");
    }

    @Test
    public void rawSelectedOneOneCursorOnUnknownTaskIsTaskNotFound() throws Exception {
        JsonObject unknown = rawStream("1.1", "{\"id\":\"p4-unknown-%d\",\"lastSeenGeneration\":3}"
                .formatted(System.nanoTime()));

        assertEquals(-32001, code(unknown), unknown.toString());
    }

    @Test
    public void rawSelectedOneOneCursorOnTerminalTaskIsUnsupportedOperation() throws Exception {
        Task base = createWorkingTask();
        Outcome done = observe(open("1.1", false, false), input(base, "raw-done", "phase3:artifacts-complete", null));
        assertNull(done.failure(), String.valueOf(done.failure()));

        JsonObject terminal = rawStream("1.1", "{\"id\":\"%s\",\"lastSeenGeneration\":%d}"
                .formatted(base.id(), base.generation()));

        assertEquals(-32004, code(terminal), terminal.toString());
    }

    private static int code(JsonObject response) {
        assertTrue(response.has("error"), "an error response was expected: " + response);
        return response.getAsJsonObject("error").get("code").getAsInt();
    }

    /** Sends a {@code SubscribeToTask} that is expected to fail at once; the error is a plain or an SSE frame. */
    private JsonObject rawStream(String version, String params) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"p4-raw\",\"method\":\"SubscribeToTask\",\"params\":%s}".formatted(params);
        HttpRequest request = HttpRequest.newBuilder().uri(URI.create(transportUrl() + "/" + streamingTenant(version)))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .header("A2A-Version", version).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        String text = response.body().trim();
        assertFalse(text.isEmpty(), "the response must carry an error: HTTP " + response.statusCode());
        for (String line : text.split("\n")) {
            String json = line.startsWith("data:") ? line.substring(5).trim() : line.trim();
            if (json.startsWith("{")) {
                return JsonParser.parseString(json).getAsJsonObject();
            }
        }
        throw new AssertionError("no JSON in the response: " + text);
    }

    private static ServerCallContext context(String version) {
        HashMap<String, Object> state = new HashMap<>();
        state.put(ServerCallContext.TRANSPORT_KEY, TransportProtocol.JSONRPC);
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
