package org.a2aproject.sdk.server.tasks;

import java.util.Set;

import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.jspecify.annotations.Nullable;

/**
 * Resolves the one canonical webhook delivery version of a push notification configuration.
 * <p>
 * A new configuration uses its explicit {@code protocolVersion} when present, otherwise the version of the
 * request that creates it, otherwise {@value #FALLBACK}. An existing configuration keeps its stored version;
 * a stored configuration without version metadata is {@value #FALLBACK}. An explicit version that differs from
 * the stored one is rejected rather than silently changing delivery. Only {@code 0.3}, {@code 1.0} and
 * {@code 1.1} are valid; patch levels are dropped to the canonical {@code major.minor}.
 */
public final class WebhookDeliveryVersion {

    /** The delivery version of a configuration that carries no version metadata. */
    public static final String FALLBACK = ProtocolVersions.V1_0;

    private static final Set<String> SUPPORTED = Set.of(ProtocolVersions.V0_3, ProtocolVersions.V1_0,
            ProtocolVersions.V1_1);

    private WebhookDeliveryVersion() {
    }

    /**
     * Returns the canonical form of a supported version.
     *
     * @param version the version text
     * @return {@code 0.3}, {@code 1.0} or {@code 1.1}
     * @throws InvalidParamsError if the version is malformed or not supported
     */
    public static String canonicalize(String version) {
        String[] parts = version.trim().split("\\.", -1);
        if (parts.length >= 2 && parts.length <= 3 && isNonNegativeNumber(parts[0]) && isNonNegativeNumber(parts[1])
                && (parts.length == 2 || isNonNegativeNumber(parts[2]))) {
            String canonical = Integer.parseInt(parts[0]) + "." + Integer.parseInt(parts[1]);
            if (SUPPORTED.contains(canonical)) {
                return canonical;
            }
        }
        throw new InvalidParamsError("Unsupported push notification delivery version '" + version
                + "'; supported versions are " + SUPPORTED.stream().sorted().toList());
    }

    /**
     * Validates an explicit configuration version without resolving it.
     *
     * @param explicit the configuration's {@code protocolVersion}, possibly absent
     * @throws InvalidParamsError if present but malformed or not supported
     */
    public static void validateExplicit(@Nullable String explicit) {
        if (explicit != null) {
            canonicalize(explicit);
        }
    }

    /**
     * Resolves the delivery version a write stores.
     *
     * @param explicit the configuration's own {@code protocolVersion}, possibly absent
     * @param requestVersion the creating request's version, possibly absent or blank
     * @param existing whether a configuration with the same task and ID is already stored
     * @param stored the existing configuration's stored version, absent when it has no version metadata
     * @return the canonical version to store
     * @throws InvalidParamsError if a version is invalid or unsupported, or the explicit version conflicts with
     *         the stored one
     */
    public static String resolve(@Nullable String explicit, @Nullable String requestVersion, boolean existing,
            @Nullable String stored) {
        String canonicalExplicit = explicit == null ? null : canonicalize(explicit);
        if (existing) {
            String base = canonicalStored(stored);
            if (canonicalExplicit != null && !canonicalExplicit.equals(base)) {
                throw new InvalidParamsError("Push notification delivery version " + canonicalExplicit
                        + " conflicts with the stored delivery version " + base
                        + "; delete the configuration to change it");
            }
            return base;
        }
        if (canonicalExplicit != null) {
            return canonicalExplicit;
        }
        return requestVersion == null || requestVersion.isBlank() ? FALLBACK : canonicalize(requestVersion);
    }

    /**
     * Normalizes a stored version, e.g. one written by older code as {@code 1.1.2}. Absent or blank is
     * {@value #FALLBACK}; unknown text is kept as is.
     *
     * @param stored the stored version, possibly absent
     * @return the canonical version
     */
    public static String canonicalStored(@Nullable String stored) {
        if (stored == null || stored.isBlank()) {
            return FALLBACK;
        }
        try {
            return canonicalize(stored);
        } catch (InvalidParamsError e) {
            return stored;
        }
    }

    private static boolean isNonNegativeNumber(String text) {
        if (text.isEmpty() || text.length() > 4) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < '0' || text.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }
}
