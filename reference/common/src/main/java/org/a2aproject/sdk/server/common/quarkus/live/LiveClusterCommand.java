package org.a2aproject.sdk.server.common.quarkus.live;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.a2aproject.sdk.util.Assert;

/**
 * One immutable cluster command sent over the private point-to-point HTTPS command route.
 *
 * <p>The command carries the intended owner/epoch, the authorized ingress identity, tenant/version/task/context,
 * the normalized input, an internal unique command ID minted once by ingress and an immutable absolute UTC expiry.
 * The digest covers every field so a duplicate carrying the same ID with any changed payload is detectable as
 * invalid reuse instead of a silent re-execution.</p>
 *
 * <p>This is an internal reference-implementation type: it is not part of the public A2A protocol and never appears
 * on a public A2A route.</p>
 */
public record LiveClusterCommand(String commandId, String senderNodeId, String intendedOwnerNodeId, long ownerEpoch,
        String tenant, String version, String taskId, String contextId, String subject, String inputJson,
        long expiresAtEpochMs, String digest) {

    static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();

    public LiveClusterCommand {
        Assert.checkNotNullParam("commandId", commandId);
        Assert.checkNotNullParam("senderNodeId", senderNodeId);
        Assert.checkNotNullParam("intendedOwnerNodeId", intendedOwnerNodeId);
        Assert.checkNotNullParam("tenant", tenant);
        Assert.checkNotNullParam("version", version);
        Assert.checkNotNullParam("taskId", taskId);
        Assert.checkNotNullParam("subject", subject);
        Assert.checkNotNullParam("inputJson", inputJson);
        Assert.checkNotNullParam("digest", digest);
        if (contextId == null) {
            contextId = "";
        }
    }

    /** Creates the command and computes its identity digest. */
    public static LiveClusterCommand mint(String commandId, String senderNodeId, String intendedOwnerNodeId,
            long ownerEpoch, String tenant, String version, String taskId, String contextId, String subject,
            String inputJson, long expiresAtEpochMs) {
        String canonical = canonical(commandId, senderNodeId, intendedOwnerNodeId, ownerEpoch, tenant, version,
                taskId, contextId == null ? "" : contextId, subject, inputJson, expiresAtEpochMs);
        return new LiveClusterCommand(commandId, senderNodeId, intendedOwnerNodeId, ownerEpoch, tenant, version,
                taskId, contextId, subject, inputJson, expiresAtEpochMs, sha256Hex(canonical));
    }

    /** Recomputes the digest over the received fields; {@code true} only when the payload is internally consistent. */
    public boolean digestMatches() {
        return Objects.equals(digest, sha256Hex(canonical(commandId, senderNodeId, intendedOwnerNodeId, ownerEpoch,
                tenant, version, taskId, contextId, subject, inputJson, expiresAtEpochMs)));
    }

    private static String canonical(String commandId, String senderNodeId, String intendedOwnerNodeId,
            long ownerEpoch, String tenant, String version, String taskId, String contextId, String subject,
            String inputJson, long expiresAtEpochMs) {
        // Unambiguous length-prefixed canonical encoding: every field is framed by its UTF-8 byte length, so no
        // field value can impersonate a field boundary and distinct field tuples never share a canonical form.
        StringBuilder canonical = new StringBuilder(
                commandId.length() + senderNodeId.length() + intendedOwnerNodeId.length() + taskId.length()
                        + subject.length() + inputJson.length() + 96);
        appendField(canonical, commandId);
        appendField(canonical, senderNodeId);
        appendField(canonical, intendedOwnerNodeId);
        appendField(canonical, ownerEpoch);
        appendField(canonical, tenant);
        appendField(canonical, version);
        appendField(canonical, taskId);
        appendField(canonical, contextId);
        appendField(canonical, subject);
        appendField(canonical, inputJson);
        appendField(canonical, expiresAtEpochMs);
        return canonical.toString();
    }

    /** Appends one field as {@code utf8ByteLength ':' value}, the injective netstring-style framing. */
    private static void appendField(StringBuilder canonical, Object field) {
        String value = field.toString();
        canonical.append(value.getBytes(StandardCharsets.UTF_8).length).append(':').append(value);
    }

    static String sha256Hex(byte[] value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(value);
            StringBuilder out = new StringBuilder(hashed.length * 2);
            for (byte item : hashed) {
                out.append(Character.forDigit((item >> 4) & 0xF, 16)).append(Character.forDigit(item & 0xF, 16));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }

    static String sha256Hex(String value) {
        return sha256Hex(value.getBytes(StandardCharsets.UTF_8));
    }

    /** Serializes this command for the wire. */
    public String toJson() {
        return JSON.toJson(this);
    }

    /** Parses a received command; {@code null} when the body is not a well-formed command. */
    public static LiveClusterCommand fromJson(String body) {
        try {
            LiveClusterCommand parsed = JSON.fromJson(Assert.checkNotNullParam("body", body),
                    LiveClusterCommand.class);
            return parsed != null && parsed.digestMatches() ? parsed : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }
}
