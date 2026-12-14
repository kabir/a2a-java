package org.a2aproject.sdk.server.requesthandlers;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.google.gson.Gson;

import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveInputSession;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.ExecutionClaimAuthority;
import org.a2aproject.sdk.server.tasks.PendingTaskInput;
import org.jspecify.annotations.Nullable;

/** Process-local, task-bound executor leases and bounded committed-input mailboxes. */
final class LiveExecutorRegistry implements AutoCloseable {
    private static final Gson GSON = new Gson();
    /** Managed live leases: 30-second lease renewed on a 10-second cadence, stopped on drain/fence/close. */
    static final java.time.Duration MANAGED_LEASE_DURATION = java.time.Duration.ofSeconds(30);
    private static final long RENEWAL_PERIOD_MILLIS = 10_000L;
    private static final java.time.Duration UNMANAGED_LEASE_DURATION = java.time.Duration.ofMinutes(10);

    /** Scheduling seam for the managed renewal cadence; the default keeps registry-only construction unmanaged. */
    @FunctionalInterface
    interface RenewalScheduler {
        Cancellable scheduleAtFixedRate(Runnable task, long periodMillis);

        interface Cancellable {
            void cancel();
        }

        RenewalScheduler NONE = (task, periodMillis) -> () -> { };

        /** Shared single-thread daemon scheduler used by handler-managed registries. */
        RenewalScheduler MANAGED = new RenewalScheduler() {
            private final java.util.concurrent.ScheduledExecutorService executor =
                    java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
                        Thread thread = new Thread(runnable, "a2a-live-lease-renewal");
                        thread.setDaemon(true);
                        return thread;
                    });

            @Override
            public Cancellable scheduleAtFixedRate(Runnable task, long periodMillis) {
                java.util.concurrent.ScheduledFuture<?> scheduled = executor.scheduleAtFixedRate(
                        task, periodMillis, periodMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
                return () -> scheduled.cancel(false);
            }
        };
    }

    private final Object lifecycleLock = new Object();
    private final Map<String, Entry> entries = new java.util.HashMap<>();
    private final Authority authority;
    private final Limits limits;
    private final Consumer<Runnable> completionDispatcher;
    private final RenewalScheduler renewalScheduler;
    private final java.time.Duration leaseDuration;
    private boolean closed;

    private static final Authority UNSUPPORTED_AUTHORITY = new Authority() {
        @Override
        public boolean reserve(String taskId, Object leaseIdentity) {
            return false;
        }

        @Override
        public void release(String taskId, Object leaseIdentity) {
        }
    };

    LiveExecutorRegistry() {
        this(UNSUPPORTED_AUTHORITY);
    }

    static Authority authorityFor(ExecutionClaimAuthority authority, MainEventBusProcessor processor) {
        return new StoreAuthority(authority, processor, UNMANAGED_LEASE_DURATION, null);
    }

    static Authority authorityFor(ExecutionClaimAuthority authority, MainEventBusProcessor processor,
            java.time.Duration leaseDuration) {
        return new StoreAuthority(authority, processor, leaseDuration, null);
    }

    /** Claims mint their owner identity through the given supplier when a command adapter is configured. */
    static Authority authorityFor(ExecutionClaimAuthority authority, MainEventBusProcessor processor,
            java.time.Duration leaseDuration, java.util.function.@Nullable Supplier<String> claimOwnerMinter) {
        return new StoreAuthority(authority, processor, leaseDuration, claimOwnerMinter);
    }

    static Authority authorityFor(ExecutionClaimAuthority authority) {
        return new StoreAuthority(authority, null, UNMANAGED_LEASE_DURATION, null);
    }

    LiveExecutorRegistry(Authority authority) {
        this(authority, new Limits(64, 1_048_576));
    }

    LiveExecutorRegistry(Authority authority, Limits limits) {
        this(authority, limits, Runnable::run);
    }

    LiveExecutorRegistry(Authority authority, Limits limits, Consumer<Runnable> completionDispatcher) {
        this(authority, limits, completionDispatcher, RenewalScheduler.NONE);
    }

    LiveExecutorRegistry(Authority authority, Limits limits, Consumer<Runnable> completionDispatcher,
            RenewalScheduler renewalScheduler) {
        this.authority = Objects.requireNonNull(authority);
        this.limits = Objects.requireNonNull(limits);
        this.completionDispatcher = Objects.requireNonNull(completionDispatcher);
        this.renewalScheduler = Objects.requireNonNull(renewalScheduler);
        this.leaseDuration = renewalScheduler == RenewalScheduler.NONE
                ? UNMANAGED_LEASE_DURATION : MANAGED_LEASE_DURATION;
    }

    Lease reserve(String taskId, LiveAgentExecutor executor, RequestContext context) {
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(executor);
        Objects.requireNonNull(context);
        if (!taskId.equals(context.getTaskId())) {
            throw new IllegalArgumentException("lease task must match its request context");
        }
        Entry entry = new Entry(new Lease(this, taskId, executor, context, limits));
        synchronized (lifecycleLock) {
            if (closed || entries.containsKey(taskId)) {
                throw new IllegalStateException("task already has a live executor lease or registry is closed");
            }
            entries.put(taskId, entry);
        }

        boolean reserved;
        try {
            reserved = authority.reserve(taskId, entry.lease, () -> revokeForRecovery(entry.lease));
        } catch (RuntimeException failure) {
            dispatch(entry.mailbox.forceClose());
            removeEntry(entry);
            throw failure;
        }

        boolean usable;
        synchronized (lifecycleLock) {
            usable = reserved && !closed && entries.get(taskId) == entry && entry.state == State.RESERVING;
            if (usable) {
                entry.state = State.ACTIVE;
                entry.authorityOwned = true;
            } else {
                entry.state = State.CLOSING;
            }
        }
        if (usable) {
            startManagedRenewal(entry);
        } else {
            dispatch(entry.mailbox.forceClose());
            if (reserved) {
                try {
                    authority.release(taskId, entry.lease);
                } finally {
                    removeEntry(entry);
                }
            } else {
                removeEntry(entry);
            }
            throw new IllegalStateException("task lease reservation was rejected or shut down");
        }

        return entry.lease;
    }

    /** Managed renewal tick: extends the exact lease from the local handle of the same incarnation only. */
    private void renewManaged(Lease lease) {
        if (!authority.renew(lease.taskId, lease, leaseDuration).isPresent()) {
            // Keep the old token on the failed renewal and stop this incarnation's admission.
            authorityLost(lease);
        }
    }

    private void startManagedRenewal(Entry entry) {
        if (renewalScheduler == RenewalScheduler.NONE) {
            return;
        }
        synchronized (lifecycleLock) {
            if (entry.state != State.ACTIVE || entry.renewalHandle != null) {
                return;
            }
            entry.renewalHandle = renewalScheduler.scheduleAtFixedRate(
                    () -> renewManaged(entry.lease), RENEWAL_PERIOD_MILLIS);
        }
    }

    /** Stops local renewal; called on drain, fence, close and before a clean release. */
    private void stopManagedRenewal(Entry entry) {
        RenewalScheduler.Cancellable handle;
        synchronized (lifecycleLock) {
            handle = entry.renewalHandle;
            entry.renewalHandle = null;
        }
        if (handle != null) {
            handle.cancel();
        }
    }

    @Nullable InputReservation tryReserveInput(Lease lease, PendingTaskInput input, String commandId) {
        return reserveInput(lease, input, commandId, false);
    }

    @Nullable ExecutionClaim executionClaim(Lease lease) {
        return authority.claimFor(lease.taskId, lease);
    }

    boolean isReadyOwner(String taskId) {
        return readyOwner(taskId) != null;
    }

    @Nullable Lease readyOwner(String taskId) {
        Lease lease;
        synchronized (lifecycleLock) {
            Entry entry = entries.get(taskId);
            if (entry == null) {
                return null;
            }
            lease = entry.lease;
        }
        return authority.withLease(taskId, lease, () -> {
            synchronized (lifecycleLock) {
                Entry entry = findActive(lease);
                return entry != null && entry.lease.session.isAccepting() ? lease : null;
            }
        }).orElse(null);
    }

    private void authorityLost(Lease lease) {
        if (authority.isExpiredCurrent(lease.taskId, lease)) {
            expireLease(lease);
        } else {
            // A completed fence can discard unread delivery because the replacement claim is
            // already authoritative. A started worker retains cleanup ownership until exit.
            closeLease(lease, false);
        }
    }

    private void expireLease(Lease lease) {
        List<Runnable> completions = List.of();
        synchronized (lifecycleLock) {
            Entry entry = entries.get(lease.taskId);
            if (entry != null && entry.lease == lease && entry.state != State.CLOSING) {
                entry.state = State.EXPIRED;
                entry.expired = true;
                completions = entry.mailbox.pauseDelivery();
                stopManagedRenewal(entry);
            }
        }
        dispatch(completions);
    }

    @Nullable InputReservation tryReserveOpeningInput(Lease lease, PendingTaskInput input, String commandId) {
        return reserveInput(lease, input, commandId, true);
    }

    private @Nullable InputReservation reserveInput(Lease lease, PendingTaskInput input, String commandId,
            boolean opening) {
        Objects.requireNonNull(input);
        Objects.requireNonNull(commandId);
        return authority.withLease(lease.taskId, lease, () -> {
            synchronized (lifecycleLock) {
                Entry entry = findActive(lease);
                if (entry == null || !admissionMatches(lease, input) || commandId.isBlank()) {
                    return null;
                }
                if (opening) {
                    if (entry.submitted || entry.lease.openingReservationUsed || entry.lease.openingCommandId != null) {
                        return null;
                    }
                    entry.lease.openingReservationUsed = true;
                    entry.lease.openingCommandId = commandId;
                } else {
                    if (entry.lease.openingCommandId != null && entry.lease.openingCommandId.equals(commandId)) {
                        return null;
                    }
                    if (!entry.mailbox.isReadyAndAccepting()) {
                        return null;
                    }
                }
                Mailbox.Slot slot = entry.mailbox.reserve(input, commandId, opening);
                if (slot == null) {
                    if (opening) {
                        entry.lease.openingReservationUsed = false;
                        entry.lease.openingCommandId = null;
                    }
                    return null;
                }
                return new InputReservation(this, entry, slot);
            }
        }).orElse(null);
    }

    private boolean admissionMatches(Lease lease, PendingTaskInput input) {
        PendingTaskInput.Admission admission = input.admission();
        return admission.authorized() && lease.taskId.equals(admission.taskId())
                && lease.baseContext.getContextId().equals(admission.contextId())
                && Objects.equals(lease.baseContext.getTenant(), admission.tenant());
    }

    private InputHandoff commitDeferred(InputReservation reservation, @Nullable PendingTaskInput committedInput,
            LiveInput.BatchRange range) {
        List<Runnable> completions = new ArrayList<>();
        // Dedicated locked authority operation for the short mailbox state transfer: the exact owner is rechecked
        // after the confirmed commit and the transition performs no nested database write, executor invocation or
        // user completion.
        Optional<Boolean> result = authority.transfer(reservation.entry.lease.taskId, reservation.entry.lease, () -> {
            synchronized (lifecycleLock) {
                Entry entry = reservation.entry;
                boolean accepted = entries.get(entry.lease.taskId) == entry && entry.state == State.ACTIVE
                        && reservation.slot.state == Mailbox.SlotState.RESERVED;
                if (accepted) {
                    PendingTaskInput delivered = committedInput != null
                            ? committedInput : Objects.requireNonNull(reservation.slot.input);
                    LiveInput input = new LiveInput(delivered,
                            Objects.requireNonNull(reservation.slot.commandId), range);
                    completions.addAll(entry.mailbox.commit(reservation.slot, input));
                    if (reservation.slot.opening) {
                        entry.lease.openingInput = input;
                        entry.lease.executionContext = entry.lease.baseContext.withOpeningLiveInput(input);
                        entry.lease.openingSlot = reservation.slot;
                        reservation.slot.clearPayload();
                    }
                }
                return accepted;
            }
        });
        boolean committed = result.orElse(false);
        return new InputHandoff(committed, () -> dispatch(completions));
    }

    private boolean commit(InputReservation reservation, LiveInput.BatchRange range) {
        InputHandoff handoff = commitDeferred(reservation, null, range);
        handoff.dispatch().run();
        return handoff.committed();
    }

    private void release(InputReservation reservation) {
        List<Runnable> completions = new ArrayList<>();
        authority.withLease(reservation.entry.lease.taskId, reservation.entry.lease, () -> {
            synchronized (lifecycleLock) {
                if (reservation.slot.state == Mailbox.SlotState.RESERVED) {
                    completions.addAll(reservation.entry.mailbox.release(reservation.slot));
                }
                if (reservation.slot.opening) {
                    Lease lease = reservation.entry.lease;
                    lease.openingReservationUsed = true;
                }
            }
            return true;
        });
        dispatch(completions);
    }

    Submission claimSubmission(Lease lease) {
        List<Runnable> completions = new ArrayList<>();
        Optional<Submission> result = authority.withLease(lease.taskId, lease, () -> {
            synchronized (lifecycleLock) {
                Entry entry = findActive(lease);
                if (entry == null || entry.submitted) {
                    throw new IllegalStateException("live executor lease is unavailable or already submitted");
                }
                if (lease.openingInput == null) {
                    throw new IllegalStateException("new-task live submission requires committed opening input");
                }
                entry.submitted = true;
                Mailbox.Slot openingSlot = lease.openingSlot;
                if (lease.openingInput != null && openingSlot != null) {
                    completions.addAll(entry.mailbox.releaseOpeningCharge(openingSlot));
                    lease.openingSlot = null;
                }
                return new Submission(lease, lease.executor, lease.executionContext, lease.session);
            }
        });
        dispatch(completions);
        return result.orElseThrow(() -> new IllegalStateException("live executor claim was fenced"));
    }

    boolean startExecution(Lease lease) {
        boolean started = authority.start(lease.taskId, lease, () -> {
            synchronized (lifecycleLock) {
                Entry entry = findActive(lease);
                if (entry == null || !entry.submitted || entry.started) {
                    return false;
                }
                entry.started = true;
                return true;
            }
        });
        if (!started) {
            authorityLost(lease);
        }
        return started;
    }

    void executorExited(Lease lease) {
        closeLease(lease, true);
    }

    void removeTerminal(Lease lease) {
        closeLease(lease, false);
    }

    void release(Lease lease) {
        closeLease(lease, false);
    }

    /** Publishes the handler's tracking entry while the exact submitted lease is still active. */
    boolean installTracking(Lease lease, ConcurrentMap<String, CompletableFuture<Void>> tracking,
            CompletableFuture<Void> trackingFuture) {
        return authority.withLease(lease.taskId, lease, () -> {
            synchronized (lifecycleLock) {
                Entry entry = findActive(lease);
                if (entry == null || !entry.submitted) {
                    return false;
                }
                tracking.put(lease.taskId, trackingFuture);
                return true;
            }
        }).orElse(false);
    }

    private void closeLease(Lease lease, boolean workerExited) {
        Entry entry;
        boolean releaseAuthority;
        boolean removeEntry;
        boolean preserveExpiredMailbox;
        List<Runnable> completions;
        synchronized (lifecycleLock) {
            entry = entries.get(lease.taskId);
            if (entry == null || entry.lease != lease || (entry.state == State.CLOSING && !workerExited)) {
                return;
            }
            stopManagedRenewal(entry);
            boolean alreadyFenced = entry.state == State.CLOSING && !entry.authorityOwned;
            if (alreadyFenced && workerExited) {
                // Recovery already revoked this exact lease and closed its mailbox. Its started
                // worker still owns registry teardown, but must not restore the entry to EXPIRED.
                entry.workerExited = true;
                completions = List.of();
                removeEntry = true;
                releaseAuthority = false;
                preserveExpiredMailbox = false;
            } else if (entry.expired && workerExited) {
                // Keep the exact expired claim and its accepted unread inputs for the scanner's
                // subsequent store fence. The revoker clears the mailbox after that fence.
                entry.workerExited = true;
                entry.state = State.EXPIRED;
                completions = List.of();
                removeEntry = false;
                releaseAuthority = false;
                preserveExpiredMailbox = true;
            } else {
                entry.state = State.CLOSING;
                completions = entry.mailbox.forceClose();
                removeEntry = workerExited || !entry.started;
                releaseAuthority = removeEntry && entry.authorityOwned && !entry.expired;
                if (removeEntry) {
                    entry.authorityOwned = false;
                }
                preserveExpiredMailbox = false;
            }
        }
        dispatch(completions);
        if (releaseAuthority) {
            try {
                authority.release(lease.taskId, lease);
            } finally {
                removeEntry(entry);
            }
        } else if (removeEntry) {
            removeEntry(entry);
        }
    }

    /** Called under task authority exclusion; it fences lifecycle/mailbox state and defers completions. */
    private Runnable revokeForRecovery(Lease lease) {
        Entry entry;
        List<Runnable> completions;
        boolean remove;
        synchronized (lifecycleLock) {
            entry = entries.get(lease.taskId);
            if (entry == null || entry.lease != lease) {
                return () -> { };
            }
            stopManagedRenewal(entry);
            entry.state = State.CLOSING;
            entry.authorityOwned = false;
            completions = entry.mailbox.forceClose();
            remove = !entry.started || entry.workerExited;
        }
        return () -> {
            dispatch(completions);
            if (remove) {
                removeEntry(entry);
            }
        };
    }

    @Override
    public void close() {
        List<Runnable> completions = new ArrayList<>();
        List<Entry> releasing = new ArrayList<>();
        List<Entry> removing = new ArrayList<>();
        synchronized (lifecycleLock) {
            if (closed) {
                return;
            }
            closed = true;
            for (Entry entry : entries.values()) {
                stopManagedRenewal(entry);
                if (entry.state == State.CLOSING) {
                    continue;
                }
                if (entry.started) {
                    entry.state = State.DRAINING;
                    completions.addAll(entry.mailbox.stopAccepting());
                } else {
                    entry.state = State.CLOSING;
                    completions.addAll(entry.mailbox.forceClose());
                }
                if (!entry.started) {
                    if (entry.authorityOwned) {
                        entry.authorityOwned = false;
                        releasing.add(entry);
                    } else {
                        removing.add(entry);
                    }
                }
            }
            for (Entry entry : removing) {
                entries.remove(entry.lease.taskId, entry);
            }
        }
        dispatch(completions);
        for (Entry entry : releasing) {
            try {
                authority.release(entry.lease.taskId, entry.lease);
            } finally {
                removeEntry(entry);
            }
        }
    }

    private @Nullable Entry findActive(Lease lease) {
        Entry entry = entries.get(lease.taskId);
        return entry != null && entry.lease == lease && entry.state == State.ACTIVE ? entry : null;
    }

    private void removeEntry(Entry entry) {
        synchronized (lifecycleLock) {
            entries.remove(entry.lease.taskId, entry);
        }
    }

    private void dispatch(List<Runnable> completions) {
        completions.forEach(completionDispatcher);
    }

    private List<Runnable> markReady(Lease lease) {
        List<Runnable> actions = new ArrayList<>();
        boolean active = authority.withLease(lease.taskId, lease, () -> {
            synchronized (lifecycleLock) {
                if (findActive(lease) == null) {
                    return false;
                }
                actions.addAll(lease.mailbox.markReady());
                return true;
            }
        }).orElse(false);
        if (!active) {
            actions.addAll(lease.mailbox.forceClose());
            dispatch(actions);
            throw new IllegalStateException("executor lease ended before readiness");
        }
        return actions;
    }

    private List<Runnable> stopAccepting(Lease lease) {
        List<Runnable> actions = new ArrayList<>();
        authority.withLease(lease.taskId, lease, () -> {
            synchronized (lifecycleLock) {
                actions.addAll(lease.mailbox.stopAccepting());
            }
            return true;
        });
        return actions;
    }

    private CompletionStage<Optional<LiveInput>> read(Lease lease) {
        Optional<Mailbox.ReadOperation> requested = authority.withLease(lease.taskId, lease, () -> {
            synchronized (lifecycleLock) {
                Entry entry = entries.get(lease.taskId);
                if (entry == null || entry.lease != lease
                        || (entry.state != State.ACTIVE && entry.state != State.DRAINING)) {
                    return null;
                }
                return entry.mailbox.readDeferred();
            }
        });
        if (requested.isEmpty()) {
            authorityLost(lease);
            return CompletableFuture.completedFuture(Optional.empty());
        }
        Mailbox.ReadOperation operation = requested.get();
        dispatch(operation.completions());
        return operation.result().thenApply(input -> {
            if (input.isEmpty()) {
                return input;
            }
            Optional<Optional<LiveInput>> delivered = authority.withLease(lease.taskId, lease, () -> {
                synchronized (lifecycleLock) {
                    Entry entry = entries.get(lease.taskId);
                    return entry != null && entry.lease == lease
                            && (entry.state == State.ACTIVE || entry.state == State.DRAINING)
                                    ? input : Optional.<LiveInput>empty();
                }
            });
            if (delivered.isEmpty()) {
                authorityLost(lease);
                return Optional.empty();
            }
            return delivered.get();
        });
    }

    interface Authority {
        boolean reserve(String taskId, Object leaseIdentity);

        default boolean reserve(String taskId, Object leaseIdentity, Supplier<Runnable> revoker) {
            return reserve(taskId, leaseIdentity);
        }

        void release(String taskId, Object leaseIdentity);

        default @Nullable ExecutionClaim claimFor(String taskId, Object leaseIdentity) {
            return null;
        }

        default boolean validate(String taskId, Object leaseIdentity) {
            return true;
        }

        default boolean isExpiredCurrent(String taskId, Object leaseIdentity) {
            return false;
        }

        default <T> Optional<T> withLease(String taskId, Object leaseIdentity, Supplier<T> action) {
            return validate(taskId, leaseIdentity) ? Optional.ofNullable(action.get()) : Optional.empty();
        }

        /** Dedicated locked mailbox state transfer after a confirmed commit. */
        default <T> Optional<T> transfer(String taskId, Object leaseIdentity, Supplier<T> action) {
            return withLease(taskId, leaseIdentity, action);
        }

        /** Managed renewal of the exact local claim handle; empty when the incarnation lost its authority. */
        default Optional<ExecutionClaim> renew(String taskId, Object leaseIdentity, java.time.Duration leaseDuration) {
            return Optional.empty();
        }

        default boolean start(String taskId, Object leaseIdentity, Supplier<Boolean> transition) {
            return withLease(taskId, leaseIdentity, transition).orElse(false);
        }
    }

    private static final class StoreAuthority implements Authority {
        private final ExecutionClaimAuthority authority;
        private final @Nullable MainEventBusProcessor processor;
        private final java.time.Duration leaseDuration;
        private final java.util.function.Supplier<String> claimOwnerMinter;
        private final Map<Object, ExecutionClaim> claims = new java.util.IdentityHashMap<>();

        private StoreAuthority(ExecutionClaimAuthority authority, @Nullable MainEventBusProcessor processor,
                java.time.Duration leaseDuration,
                java.util.function.@Nullable Supplier<String> claimOwnerMinter) {
            this.authority = Objects.requireNonNull(authority);
            this.processor = processor;
            this.leaseDuration = Objects.requireNonNull(leaseDuration);
            this.claimOwnerMinter = claimOwnerMinter != null ? claimOwnerMinter
                    : () -> java.util.UUID.randomUUID().toString();
        }

        @Override
        public boolean reserve(String taskId, Object leaseIdentity) {
            ExecutionClaim claim = authority.acquireExecutionClaim(taskId, claimOwnerMinter.get(),
                    ExecutionClaim.Mode.LIVE, leaseDuration, processor, leaseIdentity, null).orElse(null);
            if (claim == null) {
                return false;
            }
            synchronized (claims) {
                claims.put(leaseIdentity, claim);
            }
            return true;
        }

        @Override
        public boolean reserve(String taskId, Object leaseIdentity, Supplier<Runnable> revoker) {
            ExecutionClaim claim = authority.acquireExecutionClaim(taskId, claimOwnerMinter.get(),
                    ExecutionClaim.Mode.LIVE, leaseDuration, processor, leaseIdentity, revoker).orElse(null);
            if (claim == null) {
                return false;
            }
            synchronized (claims) {
                claims.put(leaseIdentity, claim);
            }
            return true;
        }

        @Override
        public void release(String taskId, Object leaseIdentity) {
            ExecutionClaim claim;
            synchronized (claims) {
                claim = claims.remove(leaseIdentity);
            }
            if (claim != null && taskId.equals(claim.taskId())) {
                authority.compareAndReleaseExecutionClaim(claim);
            }
        }

        @Override
        public @Nullable ExecutionClaim claimFor(String taskId, Object leaseIdentity) {
            synchronized (claims) {
                ExecutionClaim claim = claims.get(leaseIdentity);
                return claim != null && taskId.equals(claim.taskId()) ? claim : null;
            }
        }

        @Override
        public boolean validate(String taskId, Object leaseIdentity) {
            ExecutionClaim claim = claimFor(taskId, leaseIdentity);
            return claim != null && authority.validateExecutionClaim(claim);
        }

        @Override
        public boolean isExpiredCurrent(String taskId, Object leaseIdentity) {
            ExecutionClaim claim = claimFor(taskId, leaseIdentity);
            return claim != null && claim.equals(authority.currentExecutionClaim(taskId))
                    && !authority.validateExecutionClaim(claim);
        }

        @Override
        public <T> Optional<T> withLease(String taskId, Object leaseIdentity, Supplier<T> action) {
            ExecutionClaim claim = claimFor(taskId, leaseIdentity);
            return claim == null ? Optional.empty() : authority.underExecutionClaim(claim, action);
        }

        @Override
        public <T> Optional<T> transfer(String taskId, Object leaseIdentity, Supplier<T> action) {
            ExecutionClaim claim = claimFor(taskId, leaseIdentity);
            return claim == null ? Optional.empty() : authority.transferLiveMailbox(claim, action);
        }

        @Override
        public Optional<ExecutionClaim> renew(String taskId, Object leaseIdentity, java.time.Duration leaseDuration) {
            // Renewal resolves the renewed deadline only from the local handle of this exact incarnation; it never
            // adopts a replacement owner from an authority lookup.
            ExecutionClaim claim = claimFor(taskId, leaseIdentity);
            if (claim == null) {
                return Optional.empty();
            }
            Optional<ExecutionClaim> renewed = authority.renewExecutionClaim(claim, leaseDuration);
            if (renewed.isPresent()) {
                synchronized (claims) {
                    claims.put(leaseIdentity, renewed.get());
                }
            }
            return renewed;
        }

        @Override
        public boolean start(String taskId, Object leaseIdentity, Supplier<Boolean> transition) {
            ExecutionClaim claim = claimFor(taskId, leaseIdentity);
            return claim != null && authority.startExecutionClaim(claim, transition);
        }
    }

    record Limits(int inputCount, long inputBytes) {
        Limits {
            if (inputCount < 1 || inputBytes < 1) {
                throw new IllegalArgumentException("mailbox limits must be positive");
            }
        }
    }

    static final class Lease {
        private final String taskId;
        private final LiveAgentExecutor executor;
        private final RequestContext baseContext;
        private final Mailbox mailbox;
        private final Session session;
        private final ReentrantLock acceptanceLock = new ReentrantLock();
        private volatile RequestContext executionContext;
        private volatile @Nullable LiveInput openingInput;
        private @Nullable String openingCommandId;
        private boolean openingReservationUsed;
        private Mailbox.@Nullable Slot openingSlot;

        private Lease(LiveExecutorRegistry registry, String taskId, LiveAgentExecutor executor, RequestContext context,
                Limits limits) {
            this.taskId = taskId;
            this.executor = executor;
            this.baseContext = context;
            this.executionContext = context;
            this.mailbox = new Mailbox(limits, registry.completionDispatcher);
            this.session = new Session(registry, this, taskId, mailbox);
        }

        String taskId() {
            return taskId;
        }

        LiveAgentExecutor executor() {
            return executor;
        }

        RequestContext openingContext() {
            return executionContext;
        }

        LiveInputSession session() {
            return session;
        }

        ReentrantLock acceptanceLock() {
            return acceptanceLock;
        }

        int reservedCount() {
            return mailbox.reservedCount();
        }

        int queuedInputCount() {
            return mailbox.queuedInputCount();
        }

        int fifoSlotCount() {
            return mailbox.fifoSlotCount();
        }

        int releasedPayloadFreeSlotCount() {
            return mailbox.releasedPayloadFreeSlotCount();
        }
    }

    record Submission(Lease lease, LiveAgentExecutor executor, RequestContext context, LiveInputSession session) {
    }

    final class InputReservation {
        private final LiveExecutorRegistry registry;
        private final Entry entry;
        private final Mailbox.Slot slot;

        private InputReservation(LiveExecutorRegistry registry, Entry entry, Mailbox.Slot slot) {
            this.registry = registry;
            this.entry = entry;
            this.slot = slot;
        }

        boolean commit(LiveInput.BatchRange authoritativeRange) {
            return registry.commit(this, Objects.requireNonNull(authoritativeRange));
        }

        InputHandoff commitDeferred(PendingTaskInput committedInput, LiveInput.BatchRange authoritativeRange) {
            return registry.commitDeferred(this, Objects.requireNonNull(committedInput),
                    Objects.requireNonNull(authoritativeRange));
        }

        void release() {
            registry.release(this);
        }
    }

    record InputHandoff(boolean committed, Runnable dispatch) {
    }

    private enum State {
        RESERVING,
        ACTIVE,
        DRAINING,
        EXPIRED,
        CLOSING
    }

    private static final class Entry {
        private final Lease lease;
        private final Mailbox mailbox;
        private State state = State.RESERVING;
        private boolean authorityOwned;
        private boolean expired;
        private boolean submitted;
        private boolean started;
        private boolean workerExited;
        private RenewalScheduler.@Nullable Cancellable renewalHandle;

        private Entry(Lease lease) {
            this.lease = lease;
            this.mailbox = lease.mailbox;
        }
    }

    private static final class Session implements LiveInputSession {
        private final LiveExecutorRegistry registry;
        private final Lease lease;
        private final String taskId;
        private final Mailbox mailbox;

        private Session(LiveExecutorRegistry registry, Lease lease, String taskId, Mailbox mailbox) {
            this.registry = registry;
            this.lease = lease;
            this.taskId = taskId;
            this.mailbox = mailbox;
        }

        @Override
        public String taskId() {
            return taskId;
        }

        @Override
        public CompletionStage<Optional<LiveInput>> read() {
            return registry.read(lease);
        }

        @Override
        public void markReady() {
            registry.dispatch(registry.markReady(lease));
        }

        @Override
        public CompletionStage<Void> readiness() {
            return mailbox.readiness.copy();
        }

        @Override
        public void stopAccepting() {
            registry.dispatch(registry.stopAccepting(lease));
        }

        @Override
        public boolean isAccepting() {
            return mailbox.isReadyAndAccepting();
        }
    }

    private static final class Mailbox {
        private final Object lock = new Object();
        private final Limits limits;
        private final Consumer<Runnable> completionDispatcher;
        private final TreeMap<Long, Slot> slots = new TreeMap<>();
        private final Map<Long, Slot> pendingReservations = new HashMap<>();
        private final AtomicLong sequence = new AtomicLong();
        private final CompletableFuture<Void> readiness = new CompletableFuture<>();
        private int count;
        private long bytes;
        private boolean ready;
        private boolean accepting = true;
        private boolean ended;
        private boolean deliveryPaused;
        private @Nullable ReadClaim readClaim;
        private @Nullable Slot openingSlot;

        private Mailbox(Limits limits, Consumer<Runnable> completionDispatcher) {
            this.limits = limits;
            this.completionDispatcher = completionDispatcher;
        }

        private @Nullable Slot reserve(PendingTaskInput input, String commandId, boolean opening) {
            long charge = byteCharge(input, commandId);
            synchronized (lock) {
                if (!accepting || count >= limits.inputCount || charge > limits.inputBytes - bytes) {
                    return null;
                }
                Slot slot = new Slot(sequence.incrementAndGet(), input, commandId, charge, opening);
                count++;
                bytes += charge;
                if (!opening) {
                    slots.put(slot.sequence, slot);
                } else {
                    openingSlot = slot;
                }
                pendingReservations.put(slot.sequence, slot);
                return slot;
            }
        }

        private static long byteCharge(PendingTaskInput input, String commandId) {
            String envelope = GSON.toJson(new ChargeEnvelope(input, commandId, Long.MAX_VALUE, Long.MAX_VALUE));
            return envelope.getBytes(StandardCharsets.UTF_8).length;
        }

        private boolean isReadyAndAccepting() {
            synchronized (lock) {
                return ready && accepting && !ended;
            }
        }

        private List<Runnable> commit(Slot slot, LiveInput value) {
            synchronized (lock) {
                if (slot.state != SlotState.RESERVED || ended || !accepting) {
                    return List.of();
                }
                slot.value = value;
                slot.state = SlotState.COMMITTED;
                pendingReservations.remove(slot.sequence);
                if (slot.opening) {
                    slot.value = null;
                }
                return drainLocked();
            }
        }

        private List<Runnable> release(Slot slot) {
            synchronized (lock) {
                if (slot.state != SlotState.RESERVED) {
                    return List.of();
                }
                slot.clearPayload();
                bytes -= slot.byteCharge;
                slot.byteCharge = 0;
                pendingReservations.remove(slot.sequence);
                if (slot.opening) {
                    slot.state = SlotState.RELEASED;
                    count--;
                } else {
                    slot.state = SlotState.RELEASED;
                }
                compactReleasedHeadLocked();
                return drainLocked();
            }
        }

        private List<Runnable> releaseOpeningCharge(Slot openingSlot) {
            synchronized (lock) {
                // Opening inputs are context-delivered and never enter the FIFO mailbox.
                if (openingSlot.byteCharge > 0) {
                    count--;
                    bytes -= openingSlot.byteCharge;
                    openingSlot.byteCharge = 0;
                }
                pendingReservations.remove(openingSlot.sequence);
                if (this.openingSlot == openingSlot) {
                    this.openingSlot = null;
                }
                return List.of();
            }
        }

        private List<Runnable> markReady() {
            List<Runnable> completions;
            synchronized (lock) {
                if (ended || !accepting) {
                    throw new IllegalStateException("executor session is no longer available");
                }
                if (ready) {
                    throw new IllegalStateException("executor session was already marked ready");
                }
                ready = true;
                completions = new ArrayList<>(drainLocked());
                completions.add(() -> readiness.complete(null));
            }
            return completions;
        }

        private List<Runnable> stopAccepting() {
            synchronized (lock) {
                if (!accepting) {
                    return drainLocked();
                }
                accepting = false;
                for (Slot slot : pendingReservations.values()) {
                    if (slot.state == SlotState.RESERVED) {
                        slot.clearPayload();
                        bytes -= slot.byteCharge;
                        slot.byteCharge = 0;
                        slot.state = SlotState.RELEASED;
                        if (slot.opening) {
                            count--;
                        }
                    }
                }
                pendingReservations.clear();
                Slot committedOpening = openingSlot;
                if (committedOpening != null && committedOpening.state == SlotState.COMMITTED
                        && committedOpening.byteCharge > 0) {
                    count--;
                    bytes -= committedOpening.byteCharge;
                    committedOpening.byteCharge = 0;
                    openingSlot = null;
                }
                if (!ready) {
                    ended = true;
                    List<Runnable> actions = new ArrayList<>(drainLocked());
                    actions.add(() -> readiness.completeExceptionally(
                            new IllegalStateException("executor stopped before readiness")));
                    return actions;
                }
                return drainLocked();
            }
        }

        private List<Runnable> forceClose() {
            synchronized (lock) {
                accepting = false;
                ended = true;
                for (Slot slot : slots.values()) {
                    slot.clearPayload();
                    slot.state = SlotState.RELEASED;
                    slot.byteCharge = 0;
                }
                for (Slot slot : pendingReservations.values()) {
                    slot.clearPayload();
                    slot.state = SlotState.RELEASED;
                    slot.byteCharge = 0;
                }
                slots.clear();
                pendingReservations.clear();
                openingSlot = null;
                count = 0;
                bytes = 0;
                List<Runnable> actions = new ArrayList<>(drainLocked());
                if (!ready) {
                    actions.add(() -> readiness.completeExceptionally(
                            new IllegalStateException("executor stopped before readiness")));
                }
                return actions;
            }
        }

        private List<Runnable> pauseDelivery() {
            synchronized (lock) {
                accepting = false;
                deliveryPaused = true;
                ReadClaim claim = readClaim;
                if (claim == null || claim.assigned || claim.completion.isDone()) {
                    return List.of();
                }
                claim.assigned = true;
                return List.of(() -> claim.completion.complete(Optional.empty()));
            }
        }

        private ReadOperation readDeferred() {
            ReadClaim claim;
            List<Runnable> actions;
            synchronized (lock) {
                if (readClaim != null && !readClaim.completion.isDone()) {
                    return new ReadOperation(CompletableFuture.failedFuture(
                            new IllegalStateException("only one mailbox read may be outstanding")), List.of());
                }
                claim = new ReadClaim();
                readClaim = claim;
                actions = drainLocked();
            }
            return new ReadOperation(claim.observer(), actions);
        }

        private record ReadOperation(CompletionStage<Optional<LiveInput>> result, List<Runnable> completions) {
        }

        private List<Runnable> drainLocked() {
            List<Runnable> actions = new ArrayList<>();
            if (deliveryPaused) {
                return actions;
            }
            compactReleasedHeadLocked();
            ReadClaim claim = readClaim;
            while (claim != null && !claim.assigned && !claim.completion.isDone()) {
                if (!ready && !ended) {
                    break;
                }
                Map.Entry<Long, Slot> head = slots.firstEntry();
                if (head != null) {
                    Slot slot = head.getValue();
                    if (slot.state == SlotState.RESERVED) {
                        break;
                    }
                    slots.pollFirstEntry();
                    if (slot.state == SlotState.RELEASED) {
                        count--;
                        continue;
                    }
                    LiveInput value = Objects.requireNonNull(slot.value);
                    count--;
                    bytes -= slot.byteCharge;
                    slot.clearPayload();
                    claim.assigned = true;
                    actions.add(() -> claim.completion.complete(Optional.of(value)));
                    break;
                }
                if (!accepting || ended) {
                    claim.assigned = true;
                    actions.add(() -> claim.completion.complete(Optional.empty()));
                }
                break;
            }
            return actions;
        }

        private void compactReleasedHeadLocked() {
            while (!slots.isEmpty() && slots.firstEntry().getValue().state == SlotState.RELEASED) {
                slots.pollFirstEntry();
                count--;
            }
        }

        int fifoSlotCount() {
            synchronized (lock) {
                return slots.size();
            }
        }

        int releasedPayloadFreeSlotCount() {
            synchronized (lock) {
                return (int) slots.values().stream().filter(slot -> slot.state == SlotState.RELEASED
                        && slot.input == null && slot.commandId == null && slot.value == null).count();
            }
        }

        int reservedCount() {
            synchronized (lock) {
                return count;
            }
        }

        int queuedInputCount() {
            synchronized (lock) {
                return (int) slots.values().stream().filter(slot -> slot.state == SlotState.COMMITTED).count();
            }
        }

        private static final class ReadClaim {
            private final CompletableFuture<Optional<LiveInput>> completion = new CompletableFuture<>();
            private boolean assigned;

            private CompletionStage<Optional<LiveInput>> observer() {
                return completion.copy();
            }
        }

        private static final class Slot {
            private final long sequence;
            private final boolean opening;
            private SlotState state = SlotState.RESERVED;
            private @Nullable PendingTaskInput input;
            private @Nullable String commandId;
            private @Nullable LiveInput value;
            private long byteCharge;

            private Slot(long sequence, PendingTaskInput input, String commandId, long byteCharge, boolean opening) {
                this.sequence = sequence;
                this.input = input;
                this.commandId = commandId;
                this.byteCharge = byteCharge;
                this.opening = opening;
            }

            private void clearPayload() {
                input = null;
                commandId = null;
                value = null;
            }
        }

        private enum SlotState {
            RESERVED,
            COMMITTED,
            RELEASED
        }

        private record ChargeEnvelope(PendingTaskInput input, String commandId, long firstGeneration,
                long lastGeneration) {
        }
    }

}
