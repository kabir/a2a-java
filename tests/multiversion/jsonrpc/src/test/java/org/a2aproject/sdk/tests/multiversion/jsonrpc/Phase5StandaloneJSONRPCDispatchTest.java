package org.a2aproject.sdk.tests.multiversion.jsonrpc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import jakarta.inject.Inject;

import com.google.gson.JsonParser;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.a2aproject.sdk.server.apps.common.TestUtilsBean;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.Test;

/** Exercises standalone routes with the multiversion dispatcher absent. */
@QuarkusTest
@TestProfile(Phase5StandaloneJSONRPCDispatchTest.StandaloneProfile.class)
class Phase5StandaloneJSONRPCDispatchTest {
    public static class StandaloneProfile extends Phase3JSONRPCTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("quarkus.arc.exclude-types",
                    "org.a2aproject.sdk.compat03.conversion.AgentExecutorProducer_v0_3,"
                    + "org.a2aproject.sdk.server.multiversion.jsonrpc.MultiVersionJSONRPCRoutes");
            return overrides;
        }
    }

    @Inject
    TestUtilsBean tasks;

    @Test
    void rootReachesGetTaskDispatch() throws Exception {
        assertGetTask("/");
    }

    @Test
    void tenantReachesGetTaskDispatch() throws Exception {
        assertGetTask("/v1");
    }

    private void assertGetTask(String path) throws Exception {
        String id = "standalone-dispatch-task";
        tasks.saveTask(new Task(id, "standalone-dispatch-context",
                new TaskStatus(TaskState.TASK_STATE_WORKING, null, null), null, null, null));
        try {
            String body = "{\"jsonrpc\":\"2.0\",\"id\":\"standalone\",\"method\":\"GetTask\","
                    + "\"params\":{\"id\":\"" + id + "\"}}";
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:8081" + path))
                    .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                    .header("A2A-Version", "1.1").POST(HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            assertEquals(id, JsonParser.parseString(response.body()).getAsJsonObject()
                    .getAsJsonObject("result").get("id").getAsString(), response.body());
        } finally {
            tasks.deleteTask(id);
        }
    }
}
