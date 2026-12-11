package org.a2aproject.sdk.extras.taskstore.database.jpa;

import java.util.HashMap;
import java.util.Map;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** PostgreSQL test database whose connection settings also back an independent restart persistence unit. */
public final class JpaTaskExecutionOwnerDatabaseResource implements QuarkusTestResourceLifecycleManager {

    private static volatile PostgreSQLContainer database;

    @Override
    public Map<String, String> start() {
        PostgreSQLContainer container = new PostgreSQLContainer("postgres:16");
        container.start();
        database = container;
        Map<String, String> properties = new HashMap<>();
        properties.put("quarkus.datasource.\"a2a-java\".jdbc.url", container.getJdbcUrl());
        properties.put("quarkus.datasource.\"a2a-java\".username", container.getUsername());
        properties.put("quarkus.datasource.\"a2a-java\".password", container.getPassword());
        return properties;
    }

    @Override
    public void stop() {
        PostgreSQLContainer container = database;
        database = null;
        if (container != null) {
            container.stop();
        }
    }

    static String jdbcUrl() {
        return requireDatabase().getJdbcUrl();
    }

    static String username() {
        return requireDatabase().getUsername();
    }

    static String password() {
        return requireDatabase().getPassword();
    }

    private static PostgreSQLContainer requireDatabase() {
        PostgreSQLContainer container = database;
        if (container == null || !container.isRunning()) {
            throw new IllegalStateException("PostgreSQL test container is not running");
        }
        return container;
    }
}
