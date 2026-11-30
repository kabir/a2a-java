package org.a2aproject.sdk.server.tasks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** W1-W3 for the in-memory store: one canonical, stable delivery version per configuration. */
class PushConfigDeliveryVersionStoreTest {

    private static final String TASK = "task-1";

    private InMemoryPushNotificationConfigStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryPushNotificationConfigStore();
    }

    private static TaskPushNotificationConfig config(String id, String url, @Nullable String explicitVersion) {
        return TaskPushNotificationConfig.builder().id(id).taskId(TASK).url(url)
                .protocolVersion(explicitVersion).build();
    }

    private List<TaskPushNotificationConfig> listed() {
        return store.getInfo(new ListTaskPushNotificationConfigsParams(TASK)).configs();
    }

    @Test
    void explicitValidVersionIsKeptOverTheRequestVersion() {
        TaskPushNotificationConfig written = store.setInfo(config("c", "http://a", "1.1"), "1.0");

        assertEquals("1.1", written.protocolVersion());
        assertEquals("1.1", store.getProtocolVersion(TASK, "c"));
        assertEquals(Map.of("c", "1.1"), store.getProtocolVersions(TASK));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3", "1.0", "1.1"})
    void absentExplicitVersionUsesTheCreatingRequestVersion(String requestVersion) {
        TaskPushNotificationConfig written = store.setInfo(config("c", "http://a", null), requestVersion);

        assertEquals(requestVersion, written.protocolVersion());
        assertEquals(requestVersion, store.getProtocolVersion(TASK, "c"));
    }

    @Test
    void absentExplicitAndRequestVersionUseLiteralOnePointZero() {
        TaskPushNotificationConfig written = store.setInfo(config("c", "http://a", null), null);

        assertEquals("1.0", written.protocolVersion());
        assertEquals("1.0", store.getProtocolVersion(TASK, "c"));
    }

    @Test
    void patchLevelVersionsAreStoredCanonically() {
        assertEquals("1.0", store.setInfo(config("a", "http://a", "1.0.2"), "1.1").protocolVersion());
        assertEquals("1.1", store.setInfo(config("b", "http://b", null), "1.1.0").protocolVersion());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "banana", "2.0", "1", "1.x", "0.2", "1.2", "-1.0"})
    void invalidOrUnsupportedExplicitVersionIsRejectedWithoutStoring(String explicit) {
        assertThrows(InvalidParamsError.class, () -> store.setInfo(config("c", "http://a", explicit), "1.1"));

        assertEquals(List.of(), listed());
        assertEquals(Map.of(), store.getProtocolVersions(TASK));
    }

    @Test
    void unsupportedRequestVersionIsRejectedWithoutStoring() {
        assertThrows(InvalidParamsError.class, () -> store.setInfo(config("c", "http://a", null), "2.0"));

        assertEquals(List.of(), listed());
        assertEquals(Map.of(), store.getProtocolVersions(TASK));
    }

    @Test
    void existingConfigKeepsItsStoredVersionWhenUpdatedWithoutAnExplicitVersion() {
        store.setInfo(config("c", "http://a", "1.1"), "1.1");

        TaskPushNotificationConfig updated = store.setInfo(config("c", "http://b", null), "0.3");

        assertEquals("1.1", updated.protocolVersion());
        assertEquals("1.1", store.getProtocolVersion(TASK, "c"));
        assertEquals("http://b", listed().get(0).url());
    }

    @Test
    void existingConfigAcceptsAnExplicitVersionEqualToTheStoredOne() {
        store.setInfo(config("c", "http://a", null), "1.0");

        TaskPushNotificationConfig updated = store.setInfo(config("c", "http://b", "1.0"), "1.1");

        assertEquals("1.0", updated.protocolVersion());
        assertEquals("http://b", listed().get(0).url());
    }

    @Test
    void conflictingExplicitVersionIsRejectedAndLeavesDeliveryUnchanged() {
        store.setInfo(config("c", "http://a", null), "1.0");

        assertThrows(InvalidParamsError.class, () -> store.setInfo(config("c", "http://b", "1.1"), "1.1"));

        assertEquals("1.0", store.getProtocolVersion(TASK, "c"));
        assertEquals(Map.of("c", "1.0"), store.getProtocolVersions(TASK));
        assertEquals("http://a", listed().get(0).url());
        assertEquals("1.0", listed().get(0).protocolVersion());
    }

    @Test
    void singleArgumentSetInfoAlsoHonoursAnExplicitVersionAndPreservesAStoredOne() {
        store.setInfo(config("c", "http://a", "1.1"));
        assertEquals("1.1", store.getProtocolVersion(TASK, "c"));

        store.setInfo(config("c", "http://b", null));
        assertEquals("1.1", store.getProtocolVersion(TASK, "c"));
        assertThrows(InvalidParamsError.class, () -> store.setInfo(config("c", "http://c", "0.3")));
    }

    @Test
    void getAndListRoundTripTheCanonicalVersionPerConfig() {
        store.setInfo(config("a", "http://a", "0.3"), "1.1");
        store.setInfo(config("b", "http://b", null), "1.1");
        store.setInfo(config("c", "http://c", null), null);

        Map<String, String> byId = new java.util.HashMap<>();
        listed().forEach(listedConfig -> byId.put(listedConfig.id(), listedConfig.protocolVersion()));
        assertEquals(Map.of("a", "0.3", "b", "1.1", "c", "1.0"), byId);
    }

    @Test
    void deletedConfigDoesNotLeakItsVersionIntoARecreatedConfig() {
        store.setInfo(config("c", "http://a", "1.1"), "1.1");
        store.deleteInfo(TASK, "c");

        TaskPushNotificationConfig recreated = store.setInfo(config("c", "http://b", null), "0.3");

        assertEquals("0.3", recreated.protocolVersion());
        assertEquals("0.3", store.getProtocolVersion(TASK, "c"));
    }

    @Test
    void rejectedWriteDoesNotConsumeCapacityOrChangeVersions() {
        store.setInfo(config("c", "http://a", "1.1"), "1.1");

        assertThrows(InvalidParamsError.class, () -> store.setInfo(config("d", "http://d", "9.9"), "1.1"));

        assertEquals(Map.of("c", "1.1"), store.getProtocolVersions(TASK));
        assertEquals(1, listed().size());
    }

    @Test
    void concurrentDeleteAndRecreateNeverLeavesAConfigWithoutItsVersion() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> deleter = pool.submit(() -> {
                start.await();
                for (int i = 0; i < 20_000; i++) {
                    store.deleteInfo(TASK, "c");
                }
                return null;
            });
            Future<?> writer = pool.submit(() -> {
                start.await();
                for (int i = 0; i < 20_000; i++) {
                    store.setInfo(config("c", "http://a", null), "0.3");
                }
                return null;
            });
            start.countDown();
            deleter.get(60, TimeUnit.SECONDS);
            writer.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        if (!listed().isEmpty()) {
            assertEquals(Map.of("c", "0.3"), store.getProtocolVersions(TASK));
        }
    }
}
