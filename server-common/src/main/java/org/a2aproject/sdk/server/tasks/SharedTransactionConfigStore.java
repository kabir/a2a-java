package org.a2aproject.sdk.server.tasks;

import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.jspecify.annotations.Nullable;

/**
 * A push notification configuration store that can enroll its writes in a caller-owned transaction.
 *
 * <p>Implementations share their persistence unit with a task store and join the caller's transaction
 * for {@link #setInfoInTransaction}: nothing is visible to other transactions until that transaction
 * commits, and a failure rolls the staged write back with it. Stores that cannot participate in the
 * caller's transaction (for example the in-memory store, or a store on a separate persistence unit)
 * must not implement this interface; combined inline enrollment refuses them.</p>
 */
public interface SharedTransactionConfigStore extends PushNotificationConfigStore {

    /** The persistence unit this store joins for in-transaction enrollment. */
    String persistenceUnitName();

    /**
     * Stages the configuration write in the caller's transaction (mandatory participation). The write is
     * part of that transaction's outcome: it becomes visible only when the caller commits and rolls back
     * with any failure of that transaction.
     *
     * @param config the configuration to stage, with its task ID set
     * @param protocolVersion the creating request's version, possibly absent
     * @return the exact stored value (ID defaulted, delivery version resolved)
     */
    TaskPushNotificationConfig setInfoInTransaction(TaskPushNotificationConfig config,
            @Nullable String protocolVersion);
}
