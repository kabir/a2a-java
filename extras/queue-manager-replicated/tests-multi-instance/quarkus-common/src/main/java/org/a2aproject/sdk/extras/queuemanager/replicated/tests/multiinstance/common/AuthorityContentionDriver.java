package org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance.common;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import org.a2aproject.sdk.extras.taskstore.database.jpa.JpaTaskExecutionOwnerTransactions;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.jspecify.annotations.Nullable;

/**
 * Fixture-only in-process driver for the Phase 5 (T03a) authority contention evidence. It calls the production JPA
 * claim seam ({@link JpaTaskExecutionOwnerTransactions}) directly from inside each real packaged node, exactly as the
 * T03a plan allows for a test-only control. The driver never mutates a Task, never delivers public input and never
 * launches the executor: it only arbitrates the mutually exclusive execution claims in the shared PostgreSQL
 * authority. The production store keeps {@code liveCohortEnabled() == false}; this control is not public
 * acquisition.
 *
 * <p>Contenders run on a dedicated fixture executor, not on an HTTP request thread: a barrier hold inside an open
 * claim transaction can last minutes, and the command lane must not consume the node's request-serving capacity
 * while the test establishes the winner.
 */
@ApplicationScoped
public class AuthorityContentionDriver {

    private static final AtomicLong CALL_SEQ = new AtomicLong();
    private static final ConcurrentHashMap<String, CompletableFuture<String>> CALLS = new ConcurrentHashMap<>();
    private static final ExecutorService CONTENDERS = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "phase5-authority-contender");
        thread.setDaemon(true);
        return thread;
    });

    @Inject
    JpaTaskExecutionOwnerTransactions owners;

    /** Wire shape of one execution claim token. */
    record ClaimJson(String taskId, String owner, String mode, long epoch, String expiresAt) {

        static ClaimJson of(ExecutionClaim claim) {
            return new ClaimJson(claim.taskId(), claim.owner(), claim.mode().name(), claim.epoch(),
                    claim.expiresAt().toString());
        }

        ExecutionClaim toClaim() {
            return new ExecutionClaim(taskId, owner, ExecutionClaim.Mode.valueOf(mode), epoch,
                    Instant.parse(expiresAt));
        }

        String json() {
            return "{\"taskId\":\"" + taskId + "\",\"owner\":\"" + owner + "\",\"mode\":\"" + mode
                    + "\",\"epoch\":" + epoch + ",\"expiresAt\":\"" + expiresAt + "\"}";
        }
    }

    /**
     * Starts one contender on the fixture executor. The HTTP request returns immediately with a call handle; the
     * claim transaction runs (and, with a {@code holdBarrier}, blocks at the barrier) on the contender thread.
     */
    public String contendAsync(String taskId, String owner, String mode, long leaseSeconds,
            @Nullable String holdBarrier) {
        String call = "call-" + CALL_SEQ.incrementAndGet();
        CALLS.put(call, CompletableFuture.supplyAsync(
                () -> contend(taskId, owner, mode, leaseSeconds, holdBarrier), CONTENDERS));
        ClusterInstrumentation.trace("authority-contend-started", "call=" + call + " task=" + taskId + " owner="
                + owner + " mode=" + mode + (holdBarrier == null ? "" : " hold=" + holdBarrier));
        return "{\"started\":true,\"call\":\"" + call + "\"}";
    }

    /** The contender's result, or its completion failure; {@code done=false} while it is still running. */
    public String result(String call) {
        CompletableFuture<String> future = CALLS.get(call);
        if (future == null) {
            return "{\"done\":false,\"unknown\":true}";
        }
        if (!future.isDone()) {
            return "{\"done\":false}";
        }
        try {
            return "{\"done\":true,\"result\":" + future.join() + "}";
        } catch (RuntimeException | Error e) {
            return "{\"done\":true,\"error\":\"" + String.valueOf(e).replace('"', '\'').replace('\n', ' ') + "\"}";
        }
    }

    /**
     * Acquires a claim in a new transaction. When {@code holdBarrier} is armed and the acquisition wins, the
     * contender blocks inside the still-open transaction while the barrier is armed, so the durable anchor row lock
     * is held across the barrier and a competing authority request on the other node verifiably contends on it.
     * The loser observes the occupied anchor after the winner commits and receives a definitive refusal.
     */
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public String contend(String taskId, String owner, String mode, long leaseSeconds,
            @Nullable String holdBarrier) {
        ClusterInstrumentation.trace("authority-contend", "task=" + taskId + " owner=" + owner + " mode=" + mode
                + " lease=" + leaseSeconds + "s" + (holdBarrier == null ? "" : " hold=" + holdBarrier));
        Optional<ExecutionClaim> acquired = owners.acquireInCurrentTransaction(taskId, owner,
                ExecutionClaim.Mode.valueOf(mode), Duration.ofSeconds(leaseSeconds));
        if (acquired.isEmpty()) {
            ClusterInstrumentation.trace("authority-contend-refused", "task=" + taskId + " owner=" + owner
                    + " mode=" + mode);
            return "{\"acquired\":false}";
        }
        if (holdBarrier != null && !holdBarrier.isBlank()) {
            ClusterInstrumentation.trace("authority-contend-holding", "task=" + taskId + " barrier=" + holdBarrier);
            ClusterInstrumentation.pass(holdBarrier, taskId);
        }
        ClusterInstrumentation.trace("authority-contend-won", "task=" + taskId + " owner=" + owner + " mode=" + mode
                + " epoch=" + acquired.get().epoch());
        return "{\"acquired\":true,\"claim\":" + ClaimJson.of(acquired.get()).json() + "}";
    }

    /** The current claim token as this node reads it from the shared authority. */
    public String current(String taskId) {
        Optional<ExecutionClaim> current = owners.current(taskId);
        ClusterInstrumentation.trace("authority-current", "task=" + taskId + " present=" + current.isPresent());
        if (current.isEmpty()) {
            return "{\"present\":false}";
        }
        return "{\"present\":true,\"claim\":" + ClaimJson.of(current.get()).json() + "}";
    }

    /** Validates the exact token against the shared authority from this node. */
    public String validate(ClaimJson claim) {
        boolean valid = owners.validate(claim.toClaim());
        ClusterInstrumentation.trace("authority-validate", "task=" + claim.taskId() + " owner=" + claim.owner()
                + " epoch=" + claim.epoch() + " valid=" + valid);
        return "{\"valid\":" + valid + "}";
    }

    /** Renews the exact token; a stale token (superseded epoch or expiry) renews nothing. */
    public String renew(ClaimJson claim, long leaseSeconds) {
        Optional<ExecutionClaim> renewed = owners.renew(claim.toClaim(), Duration.ofSeconds(leaseSeconds));
        ClusterInstrumentation.trace("authority-renew", "task=" + claim.taskId() + " owner=" + claim.owner()
                + " epoch=" + claim.epoch() + " renewed=" + renewed.isPresent());
        if (renewed.isEmpty()) {
            return "{\"renewed\":false}";
        }
        return "{\"renewed\":true,\"claim\":" + ClaimJson.of(renewed.get()).json() + "}";
    }

    /** Releases only the exact token; any stale variation must return {@code false} and leave the winner intact. */
    public String release(ClaimJson claim) {
        boolean released = owners.release(claim.toClaim());
        ClusterInstrumentation.trace("authority-release", "task=" + claim.taskId() + " owner=" + claim.owner()
                + " epoch=" + claim.epoch() + " released=" + released);
        return "{\"released\":" + released + "}";
    }

    /** Whether the durable execution-owner schema is installed in this packaged node's database. */
    public String schemaInstalled() {
        return "{\"installed\":" + owners.postgresSchemaInstalled() + "}";
    }
}
