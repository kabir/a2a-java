package org.a2aproject.sdk.server.command;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.a2aproject.sdk.server.auth.AuthenticatedUser;
import org.a2aproject.sdk.server.auth.TransferableUser;
import org.a2aproject.sdk.server.auth.User;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.Nullable;

/**
 * The faithful, credential-free wire form of an authenticated subject for a cluster live command.
 *
 * <p>An ingress node forwards this value so the owning node can re-run the deployment's task
 * authorization policy for the original caller. It carries only the authenticated principal
 * (username and simple attributes), never raw bearer credentials, headers, or other
 * transport-supplied material that must not be trusted across a hop.</p>
 *
 * <p>Attribute values must be <em>conveyable</em>: {@code null}, {@link String}, {@link Boolean},
 * {@link Number} of a Gson-supported concrete type, or finite {@link Map}/{@link List} values of
 * those types. Anything else cannot be faithfully conveyed and makes the subject non-transferable,
 * which must fail closed (no forwarding).</p>
 *
 * <p>Deployments whose {@link User} implementation carries state that cannot be reconstructed on
 * another node from these fields must not forward: {@link #fromUser} only accepts users that are
 * {@link TransferableUser} implementations, and a {@link TransferableUser} returns {@code null}
 * when it cannot faithfully convey itself.</p>
 */
public record TransferableSubject(String username, Map<String, Object> attributes) {

    public TransferableSubject {
        Assert.checkNotNullParam("username", username);
        Assert.checkNotNullParam("attributes", attributes);
        Map<String, Object> copied = new LinkedHashMap<>(attributes.size());
        for (Map.Entry<String, Object> entry : attributes.entrySet()) {
            requireConveyable(entry.getKey(), entry.getValue());
            copied.put(entry.getKey(), entry.getValue());
        }
        attributes = Map.copyOf(copied);
    }

    /**
     * Returns the faithful transfer form of the given user, or {@code null} when the profile has
     * no faithfully transferable subject. A {@code null} or unauthenticated user, or any user that
     * does not explicitly provide a transfer form, is not transferable: callers must fail closed.
     */
    public static @Nullable TransferableSubject fromUser(@Nullable User user) {
        if (user == null || !user.isAuthenticated()) {
            return null;
        }
        if (user instanceof TransferableUser transferable) {
            return transferable.toTransferableSubject();
        }
        return null;
    }

    /** The transfer form of a plain authenticated user, or {@code null} when an attribute is not conveyable. */
    public static @Nullable TransferableSubject ofAuthenticatedUser(AuthenticatedUser user) {
        for (Map.Entry<String, Object> entry : user.attributes().entrySet()) {
            try {
                requireConveyable(entry.getKey(), entry.getValue());
            } catch (IllegalArgumentException notConveyable) {
                return null;
            }
        }
        return new TransferableSubject(user.username(), user.attributes());
    }

    /** Rebuilds the deployment's plain authenticated user from this subject. */
    public AuthenticatedUser toUser() {
        return new AuthenticatedUser(username, attributes);
    }

    private static void requireConveyable(String key, @Nullable Object value) {
        Assert.checkNotNullParam("attribute key", key);
        if (value == null || value instanceof String || value instanceof Boolean) {
            return;
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Double
                || value instanceof Float || value instanceof Short || value instanceof Byte
                || value instanceof java.math.BigInteger || value instanceof java.math.BigDecimal) {
            return;
        }
        if (value instanceof Map<?, ?> nested) {
            for (Map.Entry<?, ?> entry : nested.entrySet()) {
                if (!(entry.getKey() instanceof String nestedKey)) {
                    throw new IllegalArgumentException(
                            "attribute '" + key + "' has a non-string map key that cannot be conveyed");
                }
                requireConveyable(nestedKey, entry.getValue());
            }
            return;
        }
        if (value instanceof List<?> nested) {
            for (Object item : nested) {
                requireConveyable(key, item);
            }
            return;
        }
        throw new IllegalArgumentException("attribute '" + key + "' of type "
                + value.getClass().getName() + " cannot be faithfully conveyed");
    }
}
