package org.a2aproject.sdk.extras.taskstore.database.jpa;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.quarkus.test.junit.QuarkusTestProfile;

import org.a2aproject.sdk.extras.pushnotificationconfigstore.database.jpa.JpaPushNotificationConfig;

/** PostgreSQL profile for durable execution-owner claim tests. */
public final class JpaTaskExecutionOwnerPostgresProfile implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> properties = new HashMap<>();
        properties.put("quarkus.hibernate-orm.persistence-xml.ignore", "true");
        properties.put("quarkus.datasource.\"a2a-java\".db-kind", "postgresql");
        properties.put("quarkus.datasource.\"a2a-java\".devservices.enabled", "false");
        properties.put("quarkus.datasource.\"a2a-java\".jdbc.max-size", "12");
        properties.put("quarkus.hibernate-orm.\"a2a-java\".datasource", "a2a-java");
        // The test suite's finalization observer reads push configuration after terminal commits.
        properties.put("quarkus.hibernate-orm.\"a2a-java\".packages",
                JpaTask.class.getPackageName() + "," + JpaPushNotificationConfig.class.getPackageName());
        properties.put("quarkus.hibernate-orm.\"a2a-java\".database.generation", "drop-and-create");
        properties.put("quarkus.hibernate-orm.log.sql", "false");
        properties.put("quarkus.hibernate-orm.\"a2a-java\".log.sql", "false");
        properties.put("a2a.authorization.required", "false");
        properties.put(JpaTaskMigration.NODE_EPOCH_PROPERTY, "2");
        properties.put("a2a.execution.live-cohort.enabled", "true");
        return properties;
    }

    @Override
    public List<TestResourceEntry> testResources() {
        return List.of(new TestResourceEntry(JpaTaskExecutionOwnerDatabaseResource.class));
    }
}
