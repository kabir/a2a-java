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
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.google.gson.Gson;

import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveInputSession;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.server.tasks.PendingTaskInput;
import org.jspecify.annotations.Nullable;

/** Process-local, task-bound executor leases and bounded committed-input mailboxes. */
final class LiveExecutorRegistry implements AutoCloseable {
    private static final Gson GSON = new Gson();
    private final Object lifecycleLock = new Object();
    private final Map<String, Entry> entries = new java.util.HashMap<>();
    private final Authority authority;
    private final Limits limits;
    private final Consumer<Runnable> completionDispatcher;
    private boolean closed;

    LiveExecutorRegistry() {
        this(new LocalAuthority());
    }

    LiveExecutorRegistry(Authority authority) {
        this(authority, new Limits(64, 1_048_576));
    }

    LiveExecutorRegistry(Authority authority, Limits limits) {
        this(authority, limits, Runnable::run);
    }

    LiveExecutorRegistry(Authority authority, Limits limits, Consumer<Runnable> completionDispatcher) {
        this.authority = Objects.requireNonNull(authority);
        this.limits = Objects.requireNonNull(limits);
        this.completionDispatcher = Objects.requireNonNull(completionDispatcher);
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
            reserved = authority.reserve(taskId, entry.lease);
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
        if (!usable) {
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

    @Nullable InputReservation tryReserveInput(Lease lease, PendingTaskInput input, String commandId) {
        return reserveInput(lease, input, commandId, false);
    }

    @Nullable InputReservation tryReserveOpeningInput(Lease lease, PendingTaskInput input, String commandId) {
        return reserveInput(lease, input, commandId, true);
    }

    private @Nullable InputReservation reserveInput(Lease lease, PendingTaskInput input, String commandId,
            boolean opening) {
        Objects.requireNonNull(input);
        Objects.requireNonNull(commandId);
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
    }

    private boolean admissionMatches(Lease lease, PendingTaskInput input) {
        PendingTaskInput.Admission admission = input.admission();
        return admission.authorized() && lease.taskId.equals(admission.taskId())
                && lease.baseContext.getContextId().equals(admission.contextId())
                && Objects.equals(lease.baseContext.getTenant(), admission.tenant());
    }

    private boolean commit(InputReservation reservation, LiveInput.BatchRange range) {
        List<Runnable> completions = List.of();
        boolean committed;
        synchronized (lifecycleLock) {
            Entry entry = reservation.entry;
            committed = entries.get(entry.lease.taskId) == entry && entry.state == State.ACTIVE
                    && reservation.slot.state == Mailbox.SlotState.RESERVED;
            if (committed) {
                LiveInput input = new LiveInput(Objects.requireNonNull(reservation.slot.input),
                        Objects.requireNonNull(reservation.slot.commandId), range);
                completions = entry.mailbox.commit(reservation.slot, input);
                if (reservation.slot.opening) {
                    entry.lease.openingInput = input;
                    entry.lease.executionContext = entry.lease.baseContext.withOpeningLiveInput(input);
                    entry.lease.openingSlot = reservation.slot;
                    reservation.slot.clearPayload();
                }
            }
        }
        dispatch(completions);
        return committed;
    }

    private void release(InputReservation reservation) {
        List<Runnable> completions = List.of();
        synchronized (lifecycleLock) {
            if (reservation.slot.state == Mailbox.SlotState.RESERVED) {
                completions = reservation.entry.mailbox.release(reservation.slot);
            }
            if (reservation.slot.opening) {
                Lease lease = reservation.entry.lease;
                lease.openingReservationUsed = true;
            }
        }
        dispatch(completions);
    }

    Submission claimSubmission(Lease lease) {
        List<Runnable> completions = List.of();
        Submission submission;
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
                completions = entry.mailbox.releaseOpeningCharge(openingSlot);
                lease.openingSlot = null;
            }
            submission = new Submission(lease, lease.executor, lease.executionContext, lease.session);
        }
        dispatch(completions);
        return submission;
    }

    boolean startExecution(Lease lease) {
        synchronized (lifecycleLock) {
            Entry entry = findActive(lease);
            if (entry == null || !entry.submitted || entry.started) {
                return false;
            }
            entry.started = true;
            return true;
        }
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
        synchronized (lifecycleLock) {
            Entry entry = findActive(lease);
            if (entry == null || !entry.submitted) {
                return false;
            }
            tracking.put(lease.taskId, trackingFuture);
            return true;
        }
    }

    private void closeLease(Lease lease, boolean workerExited) {
        Entry entry;
        boolean releaseAuthority;
        boolean removeEntry;
        List<Runnable> completions;
        synchronized (lifecycleLock) {
            entry = entries.get(lease.taskId);
            if (entry == null || entry.lease != lease || (entry.state == State.CLOSING && !workerExited)) {
                return;
            }
            entry.state = State.CLOSING;
            completions = entry.mailbox.forceClose();
            removeEntry = workerExited || !entry.started;
            releaseAuthority = removeEntry && entry.authorityOwned;
            if (removeEntry) {
                entry.authorityOwned = false;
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
        List<Runnable> actions;
        boolean active;
        synchronized (lifecycleLock) {
            active = findActive(lease) != null;
            actions = active ? lease.mailbox.markReady() : lease.mailbox.forceClose();
        }
        if (!active) {
            actions.forEach(Runnable::run);
            throw new IllegalStateException("executor lease ended before readiness");
        }
        return actions;
    }

    private List<Runnable> stopAccepting(Lease lease) {
        List<Runnable> actions;
        synchronized (lifecycleLock) {
            actions = lease.mailbox.stopAccepting();
        }
        return actions;
    }

    interface Authority {
        boolean reserve(String taskId, Object leaseIdentity);

        void release(String taskId, Object leaseIdentity);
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

        void release() {
            registry.release(this);
        }
    }

    private enum State {
        RESERVING,
        ACTIVE,
        DRAINING,
        CLOSING
    }

    private static final class Entry {
        private final Lease lease;
        private final Mailbox mailbox;
        private State state = State.RESERVING;
        private boolean authorityOwned;
        private boolean submitted;
        private boolean started;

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
            return mailbox.read();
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

        private CompletionStage<Optional<LiveInput>> read() {
            ReadClaim claim;
            List<Runnable> actions;
            synchronized (lock) {
                if (readClaim != null && !readClaim.completion.isDone()) {
                    return CompletableFuture.failedFuture(new IllegalStateException("only one mailbox read may be outstanding"));
                }
                claim = new ReadClaim();
                readClaim = claim;
                actions = drainLocked();
            }
            actions.forEach(completionDispatcher);
            return claim.observer();
        }

        private List<Runnable> drainLocked() {
            List<Runnable> actions = new ArrayList<>();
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

    private static final class LocalAuthority implements Authority {
        private final Map<String, Object> owners = new HashMap<>();

        @Override
        public synchronized boolean reserve(String taskId, Object leaseIdentity) {
            if (owners.containsKey(taskId)) {
                return false;
            }
            owners.put(taskId, leaseIdentity);
            return true;
        }

        @Override
        public synchronized void release(String taskId, Object leaseIdentity) {
            owners.remove(taskId, leaseIdentity);
        }
    }
}
