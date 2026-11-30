package org.a2aproject.sdk.extras.pushnotificationconfigstore.database.jpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.Transaction;
import org.hibernate.cfg.Configuration;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * W1-W3 restart persistence on PostgreSQL: the delivery version stored for a configuration survives a
 * closed and re-opened persistence unit, and still wins over a later request or conflicting explicit version.
 */
@DisabledIfSystemProperty(named = "skipDockerTests", matches = "true")
class JpaPushConfigDeliveryVersionPostgresRestartTest {

    private static PostgreSQLContainer database;

    @BeforeAll
    static void startDatabase() {
        database = new PostgreSQLContainer("postgres:16");
        database.start();
    }

    @AfterAll
    static void stopDatabase() {
        if (database != null) {
            database.stop();
        }
    }

    private static SessionFactory openFactory(String schemaAction) {
        return new Configuration()
                .addAnnotatedClass(JpaPushNotificationConfig.class)
                .setProperty("hibernate.connection.driver_class", "org.postgresql.Driver")
                .setProperty("hibernate.connection.url", database.getJdbcUrl())
                .setProperty("hibernate.connection.username", database.getUsername())
                .setProperty("hibernate.connection.password", database.getPassword())
                .setProperty("hibernate.hbm2ddl.auto", schemaAction)
                .buildSessionFactory();
    }

    private static <T> T inTransaction(SessionFactory factory, Function<JpaDatabasePushNotificationConfigStore, T> work) {
        try (Session session = factory.openSession()) {
            JpaDatabasePushNotificationConfigStore store = new JpaDatabasePushNotificationConfigStore();
            store.em = session;
            Transaction transaction = session.beginTransaction();
            try {
                T result = work.apply(store);
                transaction.commit();
                return result;
            } catch (RuntimeException e) {
                transaction.rollback();
                throw e;
            }
        }
    }

    private static TaskPushNotificationConfig config(String taskId, String id, @Nullable String explicitVersion) {
        return TaskPushNotificationConfig.builder().taskId(taskId).id(id).url("http://example.test/" + id)
                .protocolVersion(explicitVersion).build();
    }

    private static Map<String, String> listedVersions(SessionFactory factory, String taskId) {
        Map<String, String> versions = new HashMap<>();
        inTransaction(factory, store -> store.getInfo(new ListTaskPushNotificationConfigsParams(taskId)))
                .configs().forEach(config -> versions.put(config.id(), config.protocolVersion()));
        return versions;
    }

    @Test
    void storedDeliveryVersionsSurviveRestartAndKeepWinningOverLaterRequests() {
        String task = "restart-task";
        SessionFactory first = openFactory("create");
        try {
            inTransaction(first, store -> store.setInfo(config(task, "explicit", "1.1"), "1.0"));
            inTransaction(first, store -> store.setInfo(config(task, "request-03", null), "0.3"));
            inTransaction(first, store -> store.setInfo(config(task, "request-10", null), "1.0"));
            inTransaction(first, store -> store.setInfo(config(task, "legacy-null", null), "1.1"));
            first.inTransaction(session -> session.createMutationQuery(
                    "UPDATE JpaPushNotificationConfig c SET c.protocolVersion = NULL WHERE c.id.configId = 'legacy-null'")
                    .executeUpdate());
            assertEquals(Map.of("explicit", "1.1", "request-03", "0.3", "request-10", "1.0", "legacy-null", "1.0"),
                    listedVersions(first, task));
        } finally {
            first.close();
        }

        SessionFactory second = openFactory("none");
        try {
            assertEquals(Map.of("explicit", "1.1", "request-03", "0.3", "request-10", "1.0", "legacy-null", "1.0"),
                    listedVersions(second, task));
            // The map documents "configs with a version set"; a null column is omitted and read as 1.0 by consumers.
            assertEquals(Map.of("explicit", "1.1", "request-03", "0.3", "request-10", "1.0"),
                    inTransaction(second, store -> store.getProtocolVersions(task)));
            assertEquals("1.1", inTransaction(second, store -> store.getProtocolVersion(task, "explicit")));
            assertEquals("1.0", inTransaction(second, store -> store.getProtocolVersion(task, "legacy-null")));

            // An update after restart keeps the stored version, whatever the new request says.
            TaskPushNotificationConfig updated = inTransaction(second,
                    store -> store.setInfo(config(task, "explicit", null), "0.3"));
            assertEquals("1.1", updated.protocolVersion());

            // A conflicting explicit version is rejected and leaves delivery unchanged.
            assertThrows(InvalidParamsError.class, () -> inTransaction(second,
                    store -> store.setInfo(config(task, "explicit", "0.3"), "1.1")));
            assertThrows(InvalidParamsError.class, () -> inTransaction(second,
                    store -> store.setInfo(config(task, "fresh", "2.0"), "1.1")));
            assertEquals("1.1", inTransaction(second, store -> store.getProtocolVersion(task, "explicit")));
            assertEquals(Map.of("explicit", "1.1", "request-03", "0.3", "request-10", "1.0", "legacy-null", "1.0"),
                    listedVersions(second, task));
        } finally {
            second.close();
        }
    }
}
