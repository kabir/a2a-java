package org.a2aproject.sdk.server.requesthandlers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.google.gson.Gson;

import org.a2aproject.sdk.server.command.LiveCommand;
import org.a2aproject.sdk.server.command.LiveCommandReply;
import org.jspecify.annotations.Nullable;

/**
 * The bounded, process-local duplicate cache for cluster live commands. It keys in-flight and
 * completed commands by authenticated sender and command ID, suppresses duplicate execution, and
 * preserves results until the safe eviction horizon ({@code ownerUtcNow - S >= expiresAt}). It
 * supplies no restart-safe deduplication and never proves noncommit of the original command.
 */
final class LiveCommandCache {

    private static final Gson GSON = new Gson();

    private final int capacity;
    private final Map<String, Entry> entries = new HashMap<>();

    LiveCommandCache(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("cache capacity must be positive");
        }
        this.capacity = capacity;
    }

    private record Entry(String payloadDigest, CompletableFuture<LiveCommandReply> outcome, Instant expiresAt) {
    }

    /** The result of one admission attempt. */
    sealed interface Admission {

        /** A newly admitted command: the caller must execute it and complete the recorded outcome. */
        record Executing(CompletableFuture<LiveCommandReply> outcome) implements Admission {
        }

        /** A duplicate with identical payload: observe the original in-flight or completed record. */
        record Observing(CompletableFuture<LiveCommandReply> outcome) implements Admission {
        }

        /** The same sender reused a command ID with a different payload. */
        record InvalidDuplicate() implements Admission {
        }

        /** The retention budget is full; new commands are declined before reservation. */
        record Full() implements Admission {
        }
    }

    synchronized Admission admit(String authenticatedSender, LiveCommand command, Instant now, Duration skewBound) {
        evictExpired(now, true, skewBound);
        String key = key(authenticatedSender, command.commandId());
        String digest = payloadDigest(command);
        Entry existing = entries.get(key);
        if (existing != null) {
            if (!existing.payloadDigest.equals(digest)) {
                return new Admission.InvalidDuplicate();
            }
            return new Admission.Observing(existing.outcome());
        }
        if (entries.size() >= capacity) {
            return new Admission.Full();
        }
        CompletableFuture<LiveCommandReply> outcome = new CompletableFuture<>();
        entries.put(key, new Entry(digest, outcome, command.expiresAt()));
        return new Admission.Executing(outcome);
    }

    /**
     * Evicts completed records only at the safe horizon {@code ownerUtcNow - S >= expiresAt};
     * eviction is suspended while clock synchronization health is unavailable.
     */
    synchronized void evictExpired(Instant now, boolean clockSynchronized, Duration skewBound) {
        if (!clockSynchronized) {
            return;
        }
        Instant horizon = now.minus(skewBound);
        entries.entrySet().removeIf(entry -> entry.getValue().outcome().isDone()
                && !horizon.isBefore(entry.getValue().expiresAt()));
    }

    synchronized int size() {
        return entries.size();
    }

    private static String key(String authenticatedSender, String commandId) {
        return authenticatedSender + "\u0000" + commandId;
    }

    /** A stable digest of everything that defines the command except its command ID. */
    private static String payloadDigest(LiveCommand command) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("claimOwner", command.claimOwner());
        payload.put("claimEpoch", command.claimEpoch());
        payload.put("taskId", command.taskId());
        payload.put("contextId", command.contextId());
        payload.put("tenant", command.tenant());
        payload.put("requestedProtocolVersion", command.requestedProtocolVersion());
        payload.put("username", command.subject().username());
        payload.put("attributes", command.subject().attributes());
        payload.put("input", GSON.toJson(command.input()));
        payload.put("expiresAtEpochMillis", command.expiresAt().toEpochMilli());
        return sha256(GSON.toJson(payload));
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return new String(java.util.Base64.getEncoder()
                    .encode(digest.digest(text.getBytes(StandardCharsets.UTF_8))), StandardCharsets.UTF_8);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }
}
