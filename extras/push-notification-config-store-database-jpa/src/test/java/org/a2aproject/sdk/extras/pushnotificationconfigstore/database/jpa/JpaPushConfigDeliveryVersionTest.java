package org.a2aproject.sdk.extras.pushnotificationconfigstore.database.jpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import org.a2aproject.sdk.client.http.A2AHttpClient;
import org.a2aproject.sdk.client.http.A2AHttpResponse;
import org.a2aproject.sdk.server.tasks.BasePushNotificationSender;
import org.a2aproject.sdk.server.tasks.PushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.PushNotificationUrlValidator;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** W1-W4 against the JPA store: one canonical, persisted delivery version per configuration. */
@QuarkusTest
class JpaPushConfigDeliveryVersionTest {

    @Inject
    PushNotificationConfigStore store;

    @PersistenceContext(unitName = "a2a-java")
    EntityManager em;

    private static String newTaskId() {
        return "task-" + UUID.randomUUID();
    }

    private static TaskPushNotificationConfig config(String taskId, String id, String url,
            @Nullable String explicitVersion) {
        return TaskPushNotificationConfig.builder().taskId(taskId).id(id).url(url)
                .protocolVersion(explicitVersion).build();
    }

    private Map<String, String> listedVersions(String taskId) {
        Map<String, String> versions = new HashMap<>();
        store.getInfo(new ListTaskPushNotificationConfigsParams(taskId)).configs()
                .forEach(config -> versions.put(config.id(), config.protocolVersion()));
        return versions;
    }

    private void clearStoredVersion(String taskId) {
        QuarkusTransaction.requiringNew().run(() -> em.createQuery(
                "UPDATE JpaPushNotificationConfig c SET c.protocolVersion = NULL WHERE c.id.taskId = :taskId")
                .setParameter("taskId", taskId).executeUpdate());
    }

    @Test
    void explicitValidVersionIsKeptOverTheRequestVersion() {
        String task = newTaskId();

        TaskPushNotificationConfig written = store.setInfo(config(task, "c", "http://a", "1.1"), "1.0");

        assertEquals("1.1", written.protocolVersion());
        assertEquals("1.1", store.getProtocolVersion(task, "c"));
        assertEquals(Map.of("c", "1.1"), store.getProtocolVersions(task));
        assertEquals(Map.of("c", "1.1"), listedVersions(task));
    }

    @Test
    void absentExplicitVersionUsesTheCreatingRequestVersionThenLiteralOnePointZero() {
        String task = newTaskId();

        assertEquals("0.3", store.setInfo(config(task, "a", "http://a", null), "0.3").protocolVersion());
        assertEquals("1.1", store.setInfo(config(task, "b", "http://b", null), "1.1").protocolVersion());
        assertEquals("1.0", store.setInfo(config(task, "c", "http://c", null), null).protocolVersion());

        assertEquals(Map.of("a", "0.3", "b", "1.1", "c", "1.0"), store.getProtocolVersions(task));
        assertEquals(Map.of("a", "0.3", "b", "1.1", "c", "1.0"), listedVersions(task));
    }

    @Test
    void invalidOrUnsupportedVersionsAreRejectedWithoutStoring() {
        String task = newTaskId();

        for (String invalid : List.of("", "banana", "2.0", "1.2", "1")) {
            assertThrows(InvalidParamsError.class,
                    () -> store.setInfo(config(task, "c", "http://a", invalid), "1.1"));
        }
        assertThrows(InvalidParamsError.class, () -> store.setInfo(config(task, "c", "http://a", null), "2.0"));

        assertEquals(Map.of(), listedVersions(task));
    }

    @Test
    void existingConfigKeepsItsStoredVersionAndRejectsAConflictingExplicitOne() {
        String task = newTaskId();
        store.setInfo(config(task, "c", "http://a", null), "1.1");

        TaskPushNotificationConfig updated = store.setInfo(config(task, "c", "http://b", null), "0.3");
        assertEquals("1.1", updated.protocolVersion());
        assertEquals("1.1", store.setInfo(config(task, "c", "http://c", "1.1"), "1.0").protocolVersion());

        assertThrows(InvalidParamsError.class, () -> store.setInfo(config(task, "c", "http://d", "1.0"), "1.0"));

        assertEquals("1.1", store.getProtocolVersion(task, "c"));
        assertEquals("http://c", store.getInfo(new ListTaskPushNotificationConfigsParams(task)).configs()
                .get(0).url());
    }

    @Test
    void configWithoutVersionMetadataIsLiteralOnePointZeroAndConflictsWithAnExplicitOtherVersion() {
        String task = newTaskId();
        store.setInfo(config(task, "c", "http://a", null), "1.1");
        clearStoredVersion(task);

        assertEquals("1.0", store.getProtocolVersion(task, "c"));
        assertEquals(Map.of(), store.getProtocolVersions(task));
        assertEquals(Map.of("c", "1.0"), listedVersions(task));
        assertThrows(InvalidParamsError.class, () -> store.setInfo(config(task, "c", "http://b", "1.1"), "1.1"));
        assertEquals("1.0", store.setInfo(config(task, "c", "http://b", null), "1.1").protocolVersion());
        assertEquals("1.0", store.getProtocolVersion(task, "c"));
    }

    @Test
    void legacyColumnWrittenWithAPatchVersionIsReadAndComparedCanonically() {
        String task = newTaskId();
        store.setInfo(config(task, "c", "http://a", null), "1.1");
        QuarkusTransaction.requiringNew().run(() -> em.createQuery(
                "UPDATE JpaPushNotificationConfig c SET c.protocolVersion = '1.1.2' WHERE c.id.taskId = :taskId")
                .setParameter("taskId", task).executeUpdate());

        assertEquals("1.1", store.getProtocolVersion(task, "c"));
        assertEquals(Map.of("c", "1.1"), store.getProtocolVersions(task));
        assertEquals(Map.of("c", "1.1"), listedVersions(task));
        assertEquals("1.1", store.setInfo(config(task, "c", "http://b", "1.1"), "0.3").protocolVersion());
        assertThrows(InvalidParamsError.class, () -> store.setInfo(config(task, "c", "http://b", "1.0"), "0.3"));
    }

    @Test
    void deletedConfigDoesNotLeakItsVersionIntoARecreatedConfig() {
        String task = newTaskId();
        store.setInfo(config(task, "c", "http://a", "1.1"), "1.1");
        store.deleteInfo(task, "c");

        assertEquals("0.3", store.setInfo(config(task, "c", "http://b", null), "0.3").protocolVersion());
    }

    @Test
    void storedVersionsSelectEachConfigsPayloadPolicyAndSuppressUnsupportedEventsBeforeHttp() throws Exception {
        String task = newTaskId();
        store.setInfo(config(task, "v03", "http://notify.me/v03", null), "0.3");
        store.setInfo(config(task, "v10", "http://notify.me/v10", null), "1.0");
        store.setInfo(config(task, "v11", "http://notify.me/v11", null), "1.1");
        A2AHttpClient httpClient = Mockito.mock(A2AHttpClient.class);
        A2AHttpClient.PostBuilder postBuilder = Mockito.mock(A2AHttpClient.PostBuilder.class);
        A2AHttpResponse response = Mockito.mock(A2AHttpResponse.class);
        when(httpClient.createPost()).thenReturn(postBuilder);
        when(postBuilder.followRedirects(false)).thenReturn(postBuilder);
        when(postBuilder.url(any(String.class))).thenReturn(postBuilder);
        when(postBuilder.addHeader(any(String.class), any(String.class))).thenReturn(postBuilder);
        when(postBuilder.body(any(String.class))).thenReturn(postBuilder);
        when(postBuilder.post()).thenReturn(response);
        when(response.success()).thenReturn(true);
        BasePushNotificationSender sender = new BasePushNotificationSender(store, httpClient,
                PushNotificationUrlValidator.ALLOW_ALL);
        Task snapshot = new Task(task, "context", new TaskStatus(TaskState.TASK_STATE_WORKING), List.of(),
                List.of(), null, 4, List.of());
        Message message = Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("update"))
                .messageId("m").build();
        Artifact userArtifact = new Artifact("user", null, null, List.of(new TextPart("private")), null, null,
                1, 4, Message.Role.ROLE_USER);

        sender.sendNotification(new TaskMessageUpdateEvent(task, "context", message, null, 4), snapshot);
        sender.sendNotification(new TaskArtifactUpdateEvent(task, userArtifact, "context", false, true, null, 4),
                snapshot);

        verify(postBuilder, times(2)).url("http://notify.me/v11");
        verify(postBuilder, never()).url("http://notify.me/v03");
        verify(postBuilder, never()).url("http://notify.me/v10");
    }
}
