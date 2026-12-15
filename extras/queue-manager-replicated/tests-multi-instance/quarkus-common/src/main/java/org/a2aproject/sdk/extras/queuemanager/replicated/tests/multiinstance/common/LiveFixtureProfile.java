package org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance.common;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.eclipse.microprofile.config.ConfigProvider;

/**
 * The explicit test-only Phase 5 live fixture profile of a packaged multi-instance node.
 *
 * <p>Every knob is inert unless the test run sets {@code a2a.test.phase5-live-fixture=true} through the
 * environment. Nothing here is production configuration: production apps boot with the property absent
 * and keep the NORMAL production gate, the disabled live cohort and the unmodified JPA defaults.
 */
public final class LiveFixtureProfile {

    public static final String LIVE_FIXTURE_ENABLED = "a2a.test.phase5-live-fixture";
    public static final String COMMAND_ENABLED = "a2a.test.live-command.enabled";
    public static final String COMMAND_NODE_ID = "a2a.test.live-command.node-id";
    public static final String COMMAND_PORT = "a2a.test.live-command.port";
    public static final String COMMAND_KEYSTORE = "a2a.test.live-command.keystore";
    public static final String COMMAND_KEYSTORE_PASSWORD = "a2a.test.live-command.keystore-password";
    public static final String COMMAND_TRUSTSTORE = "a2a.test.live-command.truststore";
    public static final String COMMAND_TRUSTSTORE_PASSWORD = "a2a.test.live-command.truststore-password";
    public static final String COMMAND_PEERS = "a2a.test.live-command.peers";
    public static final String COMMAND_FINGERPRINTS = "a2a.test.live-command.fingerprints";
    public static final String COMMAND_INBOUND_LANE = "a2a.test.live-command.inbound-lane";
    public static final String COMMAND_CACHE_CAPACITY = "a2a.test.live-command.cache-capacity";
    public static final String COMMAND_REPLY_WAIT_SECONDS = "a2a.test.live-command.reply-wait-seconds";

    private LiveFixtureProfile() {
    }

    /** Whether this node was explicitly booted in the Phase 5 live fixture profile. */
    public static boolean enabled() {
        return ConfigProvider.getConfig().getOptionalValue(LIVE_FIXTURE_ENABLED, Boolean.class).orElse(false);
    }

    /** This node's cluster identity for the private command lane. */
    public static String nodeId() {
        return ConfigProvider.getConfig().getOptionalValue(COMMAND_NODE_ID, String.class)
                .orElseGet(() -> ConfigProvider.getConfig().getOptionalValue("a2a.test.node-id", String.class)
                        .orElse("node"));
    }

    /** Whether the private mutual-TLS command lane was explicitly enabled. */
    public static boolean commandEnabled() {
        return enabled() && ConfigProvider.getConfig()
                .getOptionalValue(COMMAND_ENABLED, Boolean.class).orElse(false);
    }

    /** The private listener configuration; only valid when {@link #commandEnabled()}. */
    public static CommandConfig commandConfig() {
        var config = ConfigProvider.getConfig();
        return new CommandConfig(nodeId(), "0.0.0.0",
                config.getOptionalValue(COMMAND_PORT, Integer.class).orElseThrow(),
                Path.of(config.getOptionalValue(COMMAND_KEYSTORE, String.class).orElseThrow()),
                config.getOptionalValue(COMMAND_KEYSTORE_PASSWORD, String.class).orElseThrow(),
                Path.of(config.getOptionalValue(COMMAND_TRUSTSTORE, String.class).orElseThrow()),
                config.getOptionalValue(COMMAND_TRUSTSTORE_PASSWORD, String.class).orElseThrow(),
                parseAssignments(config.getOptionalValue(COMMAND_FINGERPRINTS, String.class).orElse("")),
                parseAddresses(config.getOptionalValue(COMMAND_PEERS, String.class).orElse("")),
                config.getOptionalValue(COMMAND_INBOUND_LANE, Integer.class).orElse(8),
                config.getOptionalValue(COMMAND_CACHE_CAPACITY, Integer.class).orElse(64),
                Duration.ofSeconds(config.getOptionalValue(COMMAND_REPLY_WAIT_SECONDS, Long.class).orElse(60L)));
    }

    /** {@code fingerprint=nodeId} pairs of the allowlisted cluster peers. */
    private static Map<String, String> parseAssignments(String value) {
        Map<String, String> parsed = new LinkedHashMap<>();
        for (String entry : value.split(",")) {
            entry = entry.trim();
            if (entry.isEmpty()) {
                continue;
            }
            int separator = entry.indexOf('=');
            if (separator <= 0 || separator == entry.length() - 1) {
                throw new IllegalArgumentException("Invalid fingerprint allowlist entry: " + entry);
            }
            parsed.put(entry.substring(0, separator).trim(), entry.substring(separator + 1).trim());
        }
        return parsed;
    }

    /** {@code nodeId=https://host:port} dispatch addresses of the cluster peers. */
    private static Map<String, URI> parseAddresses(String value) {
        Map<String, URI> parsed = new LinkedHashMap<>();
        for (String entry : value.split(",")) {
            entry = entry.trim();
            if (entry.isEmpty()) {
                continue;
            }
            int separator = entry.indexOf('=');
            if (separator <= 0 || separator == entry.length() - 1) {
                throw new IllegalArgumentException("Invalid peer address entry: " + entry);
            }
            parsed.put(entry.substring(0, separator).trim(), URI.create(entry.substring(separator + 1).trim()));
        }
        return parsed;
    }

    /** One node's private command lane configuration, as the reviewed route adapter consumes it. */
    public record CommandConfig(String localNodeId, String host, int port, java.nio.file.Path keystore,
            String keystorePassword, java.nio.file.Path truststore, String truststorePassword,
            Map<String, String> allowlistedFingerprints, Map<String, URI> peerAddresses, int inboundLanePermits,
            int cacheCapacity, Duration ownerReplyWait) {
    }
}
