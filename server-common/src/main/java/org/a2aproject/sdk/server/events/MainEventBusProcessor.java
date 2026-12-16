package org.a2aproject.sdk.server.events;

import java.lang.ref.WeakReference;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import jakarta.annotation.Nullable;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import org.a2aproject.sdk.server.tasks.AtomicTaskStore;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.ExecutorSubmissionService;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.ExecutionClaimAuthority;
import org.a2aproject.sdk.server.tasks.ProcessLocalExecutionRecovery;
import org.a2aproject.sdk.server.tasks.OrderedWebhookDispatcher;
import org.a2aproject.sdk.server.tasks.OpeningTaskInput;
import org.a2aproject.sdk.server.tasks.TaskEnrollmentCoordinator;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskAuthorityCapabilities;
import org.a2aproject.sdk.server.tasks.TaskCommitSlot;
import org.a2aproject.sdk.server.tasks.TaskCommitSlotCallback;
import org.a2aproject.sdk.server.tasks.TaskManager;
import org.a2aproject.sdk.server.tasks.TaskMutation;
import org.a2aproject.sdk.server.tasks.TaskMutationAuthority;
import org.a2aproject.sdk.server.tasks.TaskMutationNotCommittedException;
import org.a2aproject.sdk.server.tasks.TaskMutationOutcomeUnknownException;
import org.a2aproject.sdk.server.tasks.TaskPersistenceException;
import org.a2aproject.sdk.server.tasks.TaskSerializationException;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.util.Assert;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Background processor for the MainEventBus.
 * <p>
 * This processor runs in a dedicated background thread, consuming events from the MainEventBus
 * and performing two critical operations in order:
 * </p>
 * <ol>
 *   <li>Update TaskStore with event data (persistence FIRST)</li>
 *   <li>Distribute event to ChildQueues (clients see it AFTER persistence)</li>
 * </ol>
 * <p>
 * This architecture ensures clients never receive events before they're persisted,
 * eliminating race conditions and enabling reliable event replay.
 * </p>
 * <p>
 * <b>Note:</b> This bean is eagerly initialized by {@link MainEventBusProcessorInitializer}
 * to ensure the background thread starts automatically when the application starts.
 * </p>
 *
 * <h2>Exception Handling</h2>
 * TaskStore persistence failures are caught and handled gracefully:
 * <ul>
 *   <li>{@link TaskSerializationException} - Data corruption or schema mismatch.
 *       Logged at ERROR level, distributed as {@link InternalError} to clients.</li>
 *   <li>{@link TaskPersistenceException} - Database/storage system failure.
 *       Logged at ERROR level, distributed as {@link InternalError} to clients.</li>
 * </ul>
 *
 * <p>Processing continues after errors - the failed event is distributed as InternalError
 * to all ChildQueues, and the MainEventBusProcessor continues consuming subsequent events.</p>
 */
@ApplicationScoped
public class MainEventBusProcessor implements Runnable {

    /** Claim-scoped callbacks for request data that must settle with the corresponding fenced write. */
    public interface ClaimedWriteLifecycle {
        void beforeMutation();

        void committed();

        void notCommitted(Throwable failure);

        void outcomeUnknown(TaskMutationOutcomeUnknownException failure);
    }

    private static final long ORDERED_WEBHOOK_REPORT_INTERVAL_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
    private static final Logger LOGGER = LoggerFactory.getLogger(MainEventBusProcessor.class);
    private static final Executor SHUTDOWN_FINALIZER_EXECUTOR = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "MainEventBusProposalFinalizer");
        thread.setDaemon(true);
        return thread;
    });
    private static final Executor SHUTDOWN_FINALIZER_RESERVE = startShutdownFinalizerReserve();
    private static final Executor SHUTDOWN_RECOVERY_WORKER = startShutdownRecoveryWorker();

    private static Executor startShutdownFinalizerReserve() {
        ThreadPoolExecutor reserve = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), task -> {
                    Thread thread = new Thread(task, "MainEventBusProposalFinalizerReserve");
                    thread.setDaemon(true);
                    return thread;
                });
        // Reserve a worker before the bus admits any work. Its queue remains available even when
        // the normal shutdown executor cannot create a thread, and survives processor stop/start.
        reserve.prestartCoreThread();
        return reserve;
    }

    private static Executor startShutdownRecoveryWorker() {
        ThreadPoolExecutor recovery = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), task -> {
                    Thread thread = new Thread(task, "MainEventBusShutdownRecovery");
                    thread.setDaemon(true);
                    return thread;
                });
        recovery.prestartCoreThread();
        return recovery;
    }

    private record UpdateResult(boolean isFinal, @Nullable Task taskSnapshot,
            @Nullable TaskSnapshot committedSnapshot,
            boolean compatibilityBootstrap,
            @Nullable CommittedTaskBatch committedBatch, @Nullable TaskCommitSlot slot,
            @Nullable Long writerEpoch) {}

    private record PushAdmission(Runnable invokeSender, Runnable dropSender, CompletionStage<Boolean> result) {}

    /**
     * Callback for testing synchronization with async event processing.
     * Default is NOOP to avoid null checks in production code.
     * Tests can inject their own callback via setCallback().
     */
    private volatile MainEventBusProcessorCallback callback = MainEventBusProcessorCallback.NOOP;

    /**
     * Optional executor for push notifications.
     * If null, uses default ForkJoinPool (async).
     * Tests can inject a synchronous executor to ensure deterministic ordering.
     */
    private volatile @Nullable java.util.concurrent.Executor pushNotificationExecutor = null;

    /**
     * Per-task tail of the push-notification chain. {@link #sendPushNotification} is only ever
     * called from this class's own single-threaded processing loop, so pushes for a given task
     * are chained onto this exact sequence rather than submitted independently -- each one only
     * starts once the previous one for the same task has finished, which is what guarantees they
     * reach the client in the order they were produced even though delivery itself happens off
     * this thread. A completed chain removes its own entry (compare-and-remove against the future
     * it added) so the map does not grow forever.
     */
    private final ConcurrentHashMap<String, CompletableFuture<Void>> pushNotificationChains = new ConcurrentHashMap<>();
    private static final int MAX_ACTIVE_PUSH_ADMISSIONS = 2048;
    private static final int MAX_COMPLETED_PUSH_ADMISSIONS = 2048;
    private final Object pushAdmissionLock = new Object();
    private final LinkedHashMap<CommittedTaskBatch.Identity, CompletableFuture<Boolean>> activePushAdmissions =
            new LinkedHashMap<>();
    private final LinkedHashMap<CommittedTaskBatch.Identity, Boolean> completedPushAdmissions =
            new LinkedHashMap<>(256, 0.75f, true);
    private final CopyOnWriteArrayList<CommittedBatchListener> committedBatchListeners =
            new CopyOnWriteArrayList<>();
    private final AtomicLong lastOrderedWebhookReportNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicBoolean orderedWebhookReportInFlight = new AtomicBoolean();
    private final Object lifecycleLock = new Object();
    // Protected by lifecycleLock. A pending finalizer may already have been taken from the bus.
    private final Set<ProposalSettlementContinuation> pendingProposalSettlements = new LinkedHashSet<>();
    private boolean finalizingProposal;
    private boolean restartRequested;

    private final OrderedTaskPublisher orderedTaskPublisher;
    private final Executor shutdownFinalizerExecutor;
    /**
     * Initial client messages for tasks that have not emitted their first event yet. Event
     * persistence creates its own TaskManager, so this preserves the message that opened a task
     * when that first event creates the task in the TaskStore.
     */
    private final ConcurrentHashMap<String, Message> initialMessages = new ConcurrentHashMap<>();

    /**
     * Initial Tasks for new streaming tasks that have not emitted their first event yet. When that
     * first event is a status or artifact update, this Task is what the TaskStore creates for the
     * task, so the streaming response can begin with the same Task object.
     */
    private final ConcurrentHashMap<String, Task> initialTasks = new ConcurrentHashMap<>();

    private MainEventBus eventBus;

    private TaskStore taskStore;

    private PushNotificationSender pushSender;

    private @Nullable OrderedWebhookDispatcher orderedWebhookDispatcher;

    private QueueManager queueManager;

    private volatile boolean running = true;
    private @Nullable Thread processorThread;
    /**
     * No-arg constructor for CDI proxying.
     * CDI requires this for @ApplicationScoped beans.
     * Fields are initialized via the @Inject constructor.
     */
    @SuppressWarnings("NullAway")
    protected MainEventBusProcessor() {
        this.orderedTaskPublisher = new OrderedTaskPublisher();
        this.shutdownFinalizerExecutor = SHUTDOWN_FINALIZER_EXECUTOR;
    }

    public MainEventBusProcessor(MainEventBus eventBus, TaskStore taskStore, PushNotificationSender pushSender, QueueManager queueManager) {
        this(eventBus, taskStore, pushSender, queueManager, new OrderedTaskPublisher());
    }

    MainEventBusProcessor(MainEventBus eventBus, TaskStore taskStore, PushNotificationSender pushSender,
            QueueManager queueManager, OrderedTaskPublisher orderedTaskPublisher) {
        this(eventBus, taskStore, pushSender, queueManager, orderedTaskPublisher, SHUTDOWN_FINALIZER_EXECUTOR);
    }

    MainEventBusProcessor(MainEventBus eventBus, TaskStore taskStore, PushNotificationSender pushSender,
            QueueManager queueManager, OrderedTaskPublisher orderedTaskPublisher, Executor shutdownFinalizerExecutor) {
        this.eventBus = eventBus;
        this.taskStore = taskStore;
        this.pushSender = pushSender;
        this.queueManager = queueManager;
        this.orderedWebhookDispatcher = null;
        this.orderedTaskPublisher = orderedTaskPublisher;
        this.shutdownFinalizerExecutor = shutdownFinalizerExecutor;
    }

    @Inject
    public MainEventBusProcessor(MainEventBus eventBus, TaskStore taskStore, PushNotificationSender pushSender,
            QueueManager queueManager, OrderedWebhookDispatcher orderedWebhookDispatcher) {
        this(eventBus, taskStore, pushSender, queueManager, new OrderedTaskPublisher());
        this.orderedWebhookDispatcher = orderedWebhookDispatcher;
    }

    /**
     * Set a callback for testing synchronization with async event processing.
     * <p>
     * This is primarily intended for tests that need to wait for event processing to complete.
     * Pass null to reset to the default NOOP callback.
     * </p>
     *
     * @param callback the callback to invoke during event processing, or null for NOOP
     */
    public void setCallback(MainEventBusProcessorCallback callback) {
        this.callback = callback != null ? callback : MainEventBusProcessorCallback.NOOP;
    }

    /**
     * Registers the message that opens a new task until its first event is persisted.
     *
     * @param taskId the new task identifier
     * @param message the opening client message
     */
    public void registerInitialMessage(String taskId, Message message) {
        initialMessages.put(taskId, message);
    }

    /**
     * Registers the Task that a new task's first event creates in the TaskStore when that event is a
     * status or artifact update, until its first event is persisted. Without a registration, the
     * TaskManager creates it.
     *
     * @param taskId the new task identifier
     * @param initialTask the Task to create: SUBMITTED, with the opening message as its history
     */
    public void registerInitialTask(String taskId, Task initialTask) {
        initialTasks.put(taskId, initialTask);
    }

    /**
     * Registers a read-only tap on every task batch this node sees committed, local or replicated. See
     * {@link CommittedBatchListener} for its contract. Registering the same listener twice reports each batch twice.
     */
    public void addCommittedBatchListener(CommittedBatchListener listener) {
        committedBatchListeners.add(Assert.checkNotNullParam("listener", listener));
    }

    /** Removes a listener registered with {@link #addCommittedBatchListener}; unknown listeners are ignored. */
    public void removeCommittedBatchListener(CommittedBatchListener listener) {
        committedBatchListeners.remove(listener);
    }

    /** Reports a committed batch to every listener; a failing listener never affects delivery or the others. */
    private void tapCommittedBatch(CommittedTaskBatch batch) {
        for (CommittedBatchListener listener : committedBatchListeners) {
            try {
                listener.onCommittedBatch(batch);
            } catch (RuntimeException | Error failure) {
                LOGGER.warn("Committed batch listener failed for task {} generations {}",
                        batch.taskId(), batch.generationPositions(), failure);
            }
        }
    }

    /** Remove a registration after all events already submitted by the agent are processed. */
    public void clearInitialMessageAfterEvents(String taskId) {
        eventBus.submit(() -> {
            initialMessages.remove(taskId);
            initialTasks.remove(taskId);
        });
    }

    /**
     * Set a custom executor for push notifications (primarily for testing).
     * <p>
     * By default, push notifications are sent asynchronously using CompletableFuture.runAsync()
     * with the default ForkJoinPool. For tests that need deterministic ordering of push
     * notifications, inject a synchronous executor that runs tasks immediately on the calling thread.
     * </p>
     * Example synchronous executor for tests:
     * <pre>{@code
     * Executor syncExecutor = Runnable::run;
     * mainEventBusProcessor.setPushNotificationExecutor(syncExecutor);
     * }</pre>
     *
     * @param executor the executor to use for push notifications, or null to use default ForkJoinPool
     */
    public void setPushNotificationExecutor(java.util.concurrent.Executor executor) {
        this.pushNotificationExecutor = executor;
    }

    /**
     * Test-only visibility into the per-task chain map, to assert entries don't leak.
     */
    int pushNotificationChainCount() {
        return pushNotificationChains.size();
    }

    /**
     * Starts the background processor thread if it is not already running.
     */
    @PostConstruct
    @SuppressWarnings("NullAway")
    public void start() {
        synchronized (lifecycleLock) {
            if (processorThread == null) {
                startConsumer();
            } else if (!running) {
                restartRequested = true;
            }
        }
    }

    // Requires lifecycleLock. The outgoing consumer has finished its loop before it can start a successor.
    private void startConsumer() {
        Thread thread = new Thread(this, "MainEventBusProcessor");
        thread.setDaemon(true);
        processorThread = thread;
        running = true;
        try {
            thread.start();
        } catch (RuntimeException | Error failure) {
            processorThread = null;
            running = false;
            throw failure;
        }
        LOGGER.info("MainEventBusProcessor started");
    }

    @PreDestroy
    void stop() {
        LOGGER.info("MainEventBusProcessor stopping...");
        @Nullable Thread thread;
        List<ProposalSettlementContinuation> shutdownSettlements;
        synchronized (lifecycleLock) {
            running = false;
            restartRequested = false;
            thread = processorThread;
            shutdownSettlements = List.copyOf(pendingProposalSettlements);
            pendingProposalSettlements.clear();
            if (thread != null && !finalizingProposal) {
                thread.interrupt();
            }
        }
        for (ProposalSettlementContinuation continuation : shutdownSettlements) {
            eventBus.remove(continuation);
            handOffShutdownSettlement(continuation);
        }
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(5000); // Wait up to 5 seconds
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOGGER.warn("Interrupted while waiting for MainEventBusProcessor thread to stop");
            }
        }
        LOGGER.info("MainEventBusProcessor stopped");
    }

    private void handOffShutdownSettlement(ProposalSettlementContinuation continuation) {
        Runnable finalization = () -> {
            try {
                continuation.finish();
            } catch (RuntimeException | Error failure) {
                LOGGER.error("Could not finalize a settled proposal during event-bus shutdown", failure);
            }
        };
        try {
            shutdownFinalizerExecutor.execute(finalization);
        } catch (RuntimeException | Error submissionFailure) {
            SHUTDOWN_FINALIZER_RESERVE.execute(() -> {
                try {
                    continuation.finish(true);
                } catch (RuntimeException | Error failure) {
                    LOGGER.error("Could not finalize a settled proposal during event-bus shutdown", failure);
                }
            });
            LOGGER.warn("Transferred a rejected shutdown finalizer to the reserve worker", submissionFailure);
        }
    }

    @Override
    public void run() {
        Thread current = Thread.currentThread();
        synchronized (lifecycleLock) {
            if (processorThread != current) {
                if (processorThread != null || !running) {
                    return;
                }
                processorThread = current;
            }
        }
        try {
            LOGGER.info("MainEventBusProcessor processing loop started");
            while (running) {
                try {
                    LOGGER.debug("MainEventBusProcessor: Waiting for event from MainEventBus...");
                    Object item = eventBus.take();
                    if (item instanceof MainEventBusContext context) {
                        processEvent(context);
                    } else if (item instanceof Runnable action) {
                        action.run();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    LOGGER.info("MainEventBusProcessor interrupted, shutting down");
                    break;
                } catch (Exception e) {
                    LOGGER.error("Error processing event from MainEventBus", e);
                }
            }
        } finally {
            LOGGER.info("MainEventBusProcessor processing loop ended");
            synchronized (lifecycleLock) {
                running = false;
                processorThread = null;
                if (restartRequested) {
                    restartRequested = false;
                    startConsumer();
                }
            }
        }
    }

    private void finishProposalProcessing(EventQueue.MainQueue mainQueue,
            ExecutorSubmissionService.ProposalAdmission proposalItem, @Nullable EventQueue.ChildQueue origin,
            @Nullable ExecutionClaim recoveryClaim, boolean dispatchRecoveryToWorker) {
        try {
            mainQueue.resolveProposalDelivery(proposalItem, origin);
        } finally {
            try {
                mainQueue.releaseSemaphore();
            } finally {
                if (recoveryClaim != null && taskStore instanceof ExecutionClaimAuthority claimAuthority) {
                    Runnable recovery = () -> ProcessLocalExecutionRecovery
                            .recoverAfterUnknownOutcome(claimAuthority, recoveryClaim);
                    if (dispatchRecoveryToWorker) {
                        SHUTDOWN_RECOVERY_WORKER.execute(recovery);
                    } else {
                        recovery.run();
                    }
                }
            }
        }
    }

    private final class ProposalSettlementContinuation implements Runnable {
        private final java.util.function.Consumer<Boolean> finalization;
        private final AtomicBoolean invoked = new AtomicBoolean();

        private ProposalSettlementContinuation(java.util.function.Consumer<Boolean> finalization) {
            this.finalization = finalization;
        }

        @Override
        public void run() {
            synchronized (lifecycleLock) {
                // Taking an item from the bus does not claim it. If stop detached it in the meantime,
                // its shutdown runner owns settlement. A claimed finalizer is allowed to finish.
                if (!pendingProposalSettlements.remove(this)) {
                    return;
                }
                finalizingProposal = true;
            }
            try {
                finish();
            } finally {
                synchronized (lifecycleLock) {
                    finalizingProposal = false;
                }
            }
        }

        private void finish() {
            finish(false);
        }

        private void finish(boolean dispatchRecoveryToWorker) {
            if (invoked.compareAndSet(false, true)) {
                finalization.accept(dispatchRecoveryToWorker);
            }
        }
    }

    private void dispatchProposalSettlement(ProposalSettlementContinuation continuation) {
        boolean enqueued = false;
        synchronized (lifecycleLock) {
            Thread thread = processorThread;
            if (running && thread != null) {
                pendingProposalSettlements.add(continuation);
                try {
                    // Admission and the running check share lifecycleLock with stop(), so shutdown either
                    // observes this registered action and drains it, or this method runs it inline.
                    eventBus.submit(continuation);
                    enqueued = true;
                } catch (RuntimeException | Error enqueueFailure) {
                    pendingProposalSettlements.remove(continuation);
                    LOGGER.error("Could not enqueue settled proposal finalization; running it inline", enqueueFailure);
                }
            }
        }
        if (!enqueued) {
            continuation.finish();
        }
    }

    private void processEvent(MainEventBusContext context) {
        String taskId = context.taskId();
        Event event = resolveMessageTaskAssociation(context);
        // MainEventBus.submit() guarantees this is always a MainQueue
        EventQueue.MainQueue mainQueue = (EventQueue.MainQueue) context.eventQueue();

        if (context.eventQueueItem() instanceof ExecutorSubmissionService.ProposalAdmission proposalItem) {
            EventQueue.ProposalProcessingCapability capability =
                    mainQueue.claimProposalProcessing(proposalItem);
            @Nullable ExecutionClaim recoverProposalAfterSettlement = null;
            try {
                if (capability == null) {
                    LOGGER.warn("Ignoring proposal without an owning MainQueue processing capability for task {}",
                            taskId);
                } else {
                    EventQueue.ChildQueue origin = context.origin();
                    boolean directResponseAlreadySelected = origin != null
                            && origin.hasSelectedDirectMessageResponse() && proposalItem.isInitialProposal();
                    recoverProposalAfterSettlement = processProposal(mainQueue, origin, proposalItem, capability,
                            directResponseAlreadySelected);
                }
            } finally {
                if (recoverProposalAfterSettlement == null) {
                    finishProposalProcessing(mainQueue, proposalItem, context.origin(), null, false);
                } else {
                    ExecutionClaim recoveryClaim = recoverProposalAfterSettlement;
                    proposalItem.completionSettlement().whenComplete((ignored, settlementFailure) -> {
                        if (settlementFailure != null) {
                            LOGGER.error("Proposal completion settlement failed for task {}", taskId,
                                    settlementFailure);
                        }
                        dispatchProposalSettlement(new ProposalSettlementContinuation(
                                dispatchRecoveryToWorker -> finishProposalProcessing(mainQueue, proposalItem,
                                        context.origin(), recoveryClaim, dispatchRecoveryToWorker)));
                    });
                }
            }
            return;
        }

        CommittedTaskBatch replicatedBatch = context.eventQueueItem().isReplicated()
                ? context.eventQueueItem().committedBatch() : null;
        if (replicatedBatch != null) {
            // A trusted committed envelope from another node: the shared store already holds this result, so
            // nothing is mutated or saved here. It is only made visible to this node's local observers.
            try {
                deliverCommittedBatch(mainQueue, replicatedBatch, true);
            } catch (RuntimeException | Error failure) {
                reportPostCommitFailure(taskId, replicatedBatch, failure);
            } finally {
                mainQueue.releaseSemaphore();
            }
            return;
        }

        LOGGER.debug("MainEventBusProcessor: Processing event for task {}: {}",
                    taskId, event.getClass().getSimpleName());

        Event eventToDistribute = null;
        boolean persisted = false;
        UpdateResult updateResult = null;
        boolean eventRoutedLocally = false;
        boolean isReplicated = context.eventQueueItem().isReplicated();
        ExecutionClaim claimedOutput = context.eventQueueItem() instanceof ClaimedEventQueueItem claimed
                ? claimed.claim() : null;
        @Nullable ExecutionClaim recoverAfterSettlement = null;
        try {
            // Step 1: Update TaskStore FIRST (persistence before clients see it)
            // If this throws, we distribute an error to ensure "persist before client visibility"

            try {
                rejectTaskOutputAfterDirectResponse(context, event, isReplicated);
                updateResult = updateTaskStore(taskId, event, isReplicated, context.origin(), claimedOutput);
                if (!isReplicated && (event instanceof Task || event instanceof TaskStatusUpdateEvent
                        || event instanceof TaskArtifactUpdateEvent || event instanceof A2AError)) {
                    initialMessages.remove(taskId);
                    initialTasks.remove(taskId);
                }
                boolean isFinal = updateResult.isFinal();

                if (updateResult.committedBatch() != null && updateResult.slot() != null) {
                    CommittedTaskBatch batch = updateResult.committedBatch();
                    @Nullable Long batchWriterEpoch = updateResult.writerEpoch();
                    orderedTaskPublisher.publish(updateResult.slot(), batch,
                            committedBatch -> deliverCommittedBatch(mainQueue, committedBatch, isReplicated,
                                    event instanceof A2AError error && !isReplicated ? error : null,
                                    !isReplicated ? context.origin() : null, false, batchWriterEpoch))
                            .toCompletableFuture().join();
                } else {
                    if (!isReplicated && taskStore instanceof AtomicTaskStore && event instanceof A2AError) {
                        // An executor error with no changed task result still belongs to the
                        // producer. Do not turn the protocol error into a shared child event.
                        mainQueue.rejectProposal(context.eventQueueItem(), context.origin(), event);
                        eventToDistribute = event;
                        eventRoutedLocally = true;
                    } else {
                        eventToDistribute = event instanceof Task && updateResult.taskSnapshot() != null
                                ? updateResult.taskSnapshot() : event;
                    }

                    // Trigger replication AFTER successful persistence. Finalization and its
                    // committed batch envelope remain the responsibility of T10.
                    if (!isFinal && !isUnassociatedMessage(eventToDistribute)) {
                        EventEnqueueHook hook = mainQueue.getEnqueueHook();
                        if (hook != null) {
                            LOGGER.debug("Triggering replication hook for task {} after successful persistence", taskId);
                            hook.onEnqueue(eventToDistribute == event ? context.eventQueueItem()
                                    : new LocalEventQueueItem(eventToDistribute));
                        }
                    }
                }
                persisted = true;
            } catch (TaskMutationOutcomeUnknownException unknown) {
                if (claimedOutput != null && taskStore instanceof ExecutionClaimAuthority) {
                    LOGGER.info("Suppressing speculative output after unknown claimed mutation on task {}", taskId);
                    recoverAfterSettlement = claimedOutput;
                    eventToDistribute = null;
                } else {
                    LOGGER.error("Failed to persist event for task {}, distributing error to clients", taskId, unknown);
                    eventToDistribute = new InternalError("Storage outcome is unknown for task " + taskId);
                }
            } catch (InternalError e) {
                // Persistence failed - create error event to distribute instead
                LOGGER.error("Failed to persist event for task {}, distributing error to clients", taskId, e);
                String errorMessage = "Failed to persist event: " + e.getMessage();
                eventToDistribute = e;
            } catch (TaskMutationNotCommittedException staleClaim) {
                if (claimedOutput != null) {
                    LOGGER.info("Discarding queued executor output for stale claim on task {}", taskId);
                    eventToDistribute = null;
                } else {
                    throw staleClaim;
                }
            } catch (A2AError e) {
                // Planner rejection is typed and non-mutating; it is not a storage failure or a
                // reason to create a fresh task-failure mutation or fail unrelated consumers.
                if (!isReplicated && taskStore instanceof AtomicTaskStore) {
                    mainQueue.rejectProposal(context.eventQueueItem(), context.origin(), e);
                } else {
                    eventToDistribute = e;
                }
            } catch (Exception e) {
                LOGGER.error("Failed to persist event for task {}, distributing error to clients", taskId, e);
                String errorMessage = "Failed to persist event: " + e.getMessage();
                eventToDistribute = new InternalError(errorMessage);
            }

            // Step 2: Send push notification AFTER successful persistence (only from active node)
            // Skip push notifications for replicated events to avoid duplicate notifications in multi-instance deployments
            // Push notifications are sent for all StreamingEventKind events (Task, Message, TaskStatusUpdateEvent, TaskArtifactUpdateEvent)
            // per A2A spec section 4.3.3
            if (!isReplicated && persisted && updateResult != null && updateResult.committedBatch() == null
                    && eventToDistribute instanceof StreamingEventKind streamingEvent
                    && !isUnassociatedMessage(streamingEvent)) {
                // Send the streaming event directly - it will be wrapped in StreamResponse format by PushNotificationSender
                sendPushNotification(taskId, streamingEvent, updateResult != null ? updateResult.taskSnapshot() : null);
            }

            // Step 3: Then distribute to ChildQueues (clients see either event or error AFTER persistence attempt)
            if (eventToDistribute != null) {
                int childCount = mainQueue.getChildCount();
                LOGGER.debug("MainEventBusProcessor: Distributing {} to {} children for task {}",
                            eventToDistribute.getClass().getSimpleName(), childCount, taskId);
                // Direct Message and control/error behavior remains on the established single-event path.
                TaskSnapshot committedSnapshot = updateResult == null || updateResult.compatibilityBootstrap()
                        ? null : updateResult.committedSnapshot();
                Task legacyTaskSnapshot = updateResult == null ? null : updateResult.taskSnapshot();
                boolean localFinal = updateResult != null && updateResult.isFinal()
                        && (updateResult.committedSnapshot() != null || updateResult.compatibilityBootstrap());
                if (eventToDistribute == event && event instanceof Message
                        && context.origin() != null && context.origin().openingInput() != null && !isReplicated) {
                    context.origin().markDirectMessageResponseSelected();
                }
                EventQueueItem itemToDistribute = new LocalEventQueueItem(
                        eventToDistribute, committedSnapshot, false, legacyTaskSnapshot, localFinal);
                if (!eventRoutedLocally) {
                    mainQueue.distributeToChildren(itemToDistribute);
                }
                LOGGER.debug("MainEventBusProcessor: Distributed {} to {} children for task {}",
                            eventToDistribute.getClass().getSimpleName(), childCount, taskId);

                TaskStreamLifecycleHook streamHook = mainQueue.getTaskStreamLifecycleHook();
                if (streamHook != null && childCount > 0) {
                    try {
                        streamHook.onEvent(taskId, eventToDistribute, mainQueue.getStreamCloseHandle());
                    } catch (Exception e) {
                        LOGGER.error("Error in TaskStreamLifecycleHook.onEvent for task {}", taskId, e);
                    }
                }
            }

            LOGGER.debug("MainEventBusProcessor: Completed processing event for task {}", taskId);

        } finally {
            try {
                // Step 4: Notify callback after all processing is complete
                // Call callback with the distributed event (original or error)
                if (eventToDistribute != null) {
                    try {
                        callback.onEventProcessed(taskId, eventToDistribute);
                    } catch (RuntimeException | Error callbackFailure) {
                        LOGGER.error("Post-processing callback failed for task {} after distribution", taskId,
                                callbackFailure);
                    }

                    // Step 5: If this is a final event, notify task finalization
                    // Only for successful persistence (not for errors)
                    if (persisted && updateResult != null
                            && (EventQueue.isFinalEvent(eventToDistribute)
                                    || (updateResult.committedSnapshot() != null
                                            || updateResult.compatibilityBootstrap()) && updateResult.isFinal())) {
                        try {
                            callback.onTaskFinalized(taskId);
                        } catch (RuntimeException | Error callbackFailure) {
                            LOGGER.error("Finalization callback failed for task {} after distribution", taskId,
                                    callbackFailure);
                        }
                    }
                }
            } finally {
                 // ALWAYS release semaphore, even if processing fails
                // Balances the acquire() in MainQueue.enqueueEvent()
                try {
                    mainQueue.releaseSemaphore();
                } finally {
                    if (recoverAfterSettlement != null
                            && taskStore instanceof ExecutionClaimAuthority claimAuthority) {
                        ProcessLocalExecutionRecovery.recoverAfterUnknownOutcome(claimAuthority,
                                recoverAfterSettlement);
                    }
                }
            }
        }
    }

    private @Nullable ExecutionClaim processProposal(EventQueue.MainQueue mainQueue,
            @Nullable EventQueue.ChildQueue origin,
            ExecutorSubmissionService.ProposalAdmission proposalItem,
            EventQueue.ProposalProcessingCapability capability, boolean directResponseAlreadySelected) {
        AtomicReference<TaskCommitSlot> reservedSlot = new AtomicReference<>();
        AtomicBoolean published = new AtomicBoolean();
        @Nullable ExecutionClaim recoverAfterSettlement = null;
        try {
            ExecutorSubmissionService.ProposalExecution execution = proposalItem.process(capability,
                    directResponseAlreadySelected,
                    (slot, mutation) -> {
                orderedTaskPublisher.reserve(slot);
                reservedSlot.set(slot);
            });
            if (execution == null) {
                return null;
            }
            if (execution.result() instanceof org.a2aproject.sdk.server.tasks.ProposalResult.Failed failed
                    && failed.cause() instanceof TaskMutationOutcomeUnknownException) {
                recoverAfterSettlement = proposalItem.executionClaim();
            }
            if (execution.mutation() == null) {
                return recoverAfterSettlement;
            }
            CommittedMutation mutation = execution.mutation();
            if (mutation.changed() && !mutation.events().isEmpty()) {
                TaskCommitSlot slot = reservedSlot.get();
                if (slot == null) {
                    throw new IllegalStateException("Committed proposal has no reserved publication slot");
                }
                CommittedTaskBatch batch = new CommittedTaskBatch(mutation.snapshot(), mutation.events());
                orderedTaskPublisher.publish(slot, batch,
                        committedBatch -> deliverCommittedBatch(mainQueue, committedBatch, false, null, null, true,
                                mutation.writerEpoch()))
                        .toCompletableFuture().join();
                published.set(true);
                return recoverAfterSettlement;
            }

            Task task = mutation.snapshot().task();
            if (task.status().state().isFinal()
                    || task.status().state() == TaskState.TASK_STATE_UNSPECIFIED) {
                return recoverAfterSettlement;
            }
            if (origin != null && proposalItem.hasLegacyTaskSummaryRequest()) {
                origin.enqueueLocalOnly(new LocalEventQueueItem(task, mutation.snapshot(), false, task, false, true));
            }
            sendLegacyTaskSnapshotInOrder(task, mutation.writerEpoch());
        } catch (RuntimeException | Error failure) {
            LOGGER.error("Executor Task proposal processing or ordered delivery failed", failure);
        } finally {
            TaskCommitSlot slot = reservedSlot.get();
            if (slot != null && !published.get()) {
                try {
                    orderedTaskPublisher.discard(slot);
                } catch (RuntimeException discardFailure) {
                    LOGGER.warn("Could not discard unpublished proposal slot for task {}", slot.taskId(),
                            discardFailure);
                }
            }
        }
        return recoverAfterSettlement;
    }

    /**
     * Updates TaskStore using TaskManager.process().
     * <p>
     * Creates a temporary TaskManager instance for this event and delegates to its process() method,
     * which handles all event types (Task, TaskStatusUpdateEvent, TaskArtifactUpdateEvent).
     * This leverages existing TaskManager logic for status updates, artifact appending, message history, etc.
     * </p>
     * <p>
     * If persistence fails, the exception is propagated to processEvent() which distributes an
     * InternalError to clients instead of the original event, ensuring "persist before visibility".
     * See Gemini's comment: https://github.com/a2aproject/a2a-java/pull/515#discussion_r2604621833
     * </p>
     *
     * @param taskId the task ID
     * @param event the event to persist
     * @return true if the task reached a final state, false otherwise
     * @throws InternalError if persistence fails
     */
    private UpdateResult updateTaskStore(String taskId, Event event, boolean isReplicated,
            @Nullable EventQueue.ChildQueue origin, @Nullable ExecutionClaim executionClaim) throws InternalError {
        try {
            // A new task opened by a status or artifact update: create it as registered (see
            // registerInitialTask); TaskManager then finds it in the TaskStore and applies the update
            Task initialTask = initialTasks.get(taskId);
            if (!isReplicated && !(taskStore instanceof AtomicTaskStore) && initialTask != null
                    && (event instanceof TaskStatusUpdateEvent || event instanceof TaskArtifactUpdateEvent)
                    && taskStore.get(taskId) == null) {
                taskStore.save(initialTask, false);
            }

            // Extract contextId from event (all relevant events have it)
            String contextId = extractContextId(event);

            // Create temporary TaskManager instance for this event
            TaskManager taskManager = new TaskManager(taskId, contextId, taskStore, isReplicated ? null : initialMessages.get(taskId));

            if (!isReplicated && taskStore instanceof AtomicTaskStore atomicStore) {
                AtomicReference<TaskCommitSlot> discardAfterClaim = new AtomicReference<>();
                java.util.function.Supplier<UpdateResult> processAtomic = () -> {
                    AtomicReference<TaskCommitSlot> reservedSlot = new AtomicReference<>();
                    OpeningTaskInput opening = pendingOpeningInput(origin, event);
                    TaskEnrollmentCoordinator.Enrollment enrollment = null;
                    boolean openingRetained = false;
                    try {
                        if (opening != null && atomicStore.readSnapshot(taskId) == null) {
                            // Enrollment, settlement and the task mutation share the exact claim exclusion.
                            enrollment = opening.enroll();
                            taskManager.retainOpeningInput(opening.input());
                            openingRetained = true;
                        }
                        TaskManager.CommittedProcessingResult result = taskManager.processCommitted(event,
                                (slot, mutation) -> {
                                    orderedTaskPublisher.reserve(slot);
                                    reservedSlot.set(slot);
                                }, executionClaim);
                        CommittedMutation mutation = result.mutation();
                        if (opening != null && openingRetained && mutation != null) {
                            opening.markMaterialized();
                            if (enrollment != null) {
                                enrollment.taskCommitted();
                            }
                        }
                        CommittedTaskBatch batch = mutation != null && mutation.changed()
                                && !mutation.events().isEmpty()
                                        ? new CommittedTaskBatch(mutation.snapshot(), mutation.events())
                                        : null;
                        TaskCommitSlot slot = reservedSlot.get();
                        if (batch == null && slot != null) {
                            discardAfterClaim.set(slot);
                            slot = null;
                        }
                        LOGGER.debug("TaskStore committed canonical result for task {}: {} (final: {})",
                                taskId, event.getClass().getSimpleName(), result.isFinal());
                        return new UpdateResult(result.isFinal(),
                                mutation == null ? null : mutation.snapshot().task(),
                                mutation == null ? null : mutation.snapshot(),
                                mutation != null && mutation.changed() && mutation.events().isEmpty(), batch, slot,
                                mutation == null ? null : mutation.writerEpoch());
                    } catch (RuntimeException | Error failure) {
                        discardAfterClaim.set(reservedSlot.get());
                        settleEnrollment(enrollment, failure);
                        throw failure;
                    } catch (Exception failure) {
                        discardAfterClaim.set(reservedSlot.get());
                        settleEnrollment(enrollment, failure);
                        throw new java.util.concurrent.CompletionException(failure);
                    }
                };
                if (executionClaim != null && taskStore instanceof ExecutionClaimAuthority claimAuthority) {
                    try {
                        java.util.Optional<UpdateResult> result = claimAuthority.underExecutionClaim(
                                executionClaim, processAtomic);
                        if (result.isEmpty()) {
                            throw new TaskMutationNotCommittedException(taskId,
                                    "execution claim is stale or expired");
                        }
                        return result.get();
                    } finally {
                        discardAfterClaim(discardAfterClaim.get());
                    }
                }
                try {
                    return processAtomic.get();
                } finally {
                    discardAfterClaim(discardAfterClaim.get());
                }
            }

            // Legacy-only stores and already committed replicated copies retain their existing
            // TaskStore contract; they are not adapted to an atomic get/save pair.
            AtomicReference<Task> taskSnapshot = new AtomicReference<>();
            boolean isFinal = taskManager.process(event, isReplicated, taskSnapshot);
            LOGGER.debug("TaskStore updated via TaskManager.process() for task {}: {} (final: {}, replicated: {})",
                        taskId, event.getClass().getSimpleName(), isFinal, isReplicated);
            return new UpdateResult(isFinal, taskSnapshot.get(), null, false, null, null, null);

        } catch (TaskSerializationException e) {
            // Data corruption or schema mismatch - ALWAYS permanent
            LOGGER.error("Task {} event serialization failed - data corruption detected: {}",
                        taskId, e.getMessage(), e);
            throw new InternalError("Failed to serialize task " + taskId + ": " + e.getMessage());

        } catch (TaskPersistenceException e) {
            // Database/storage failure
            LOGGER.error("Task {} event persistence failed: {}", taskId, e.getMessage(), e);
            throw new InternalError("Storage failure for task " + taskId + ": " + e.getMessage());

        } catch (InternalError e) {
            // Already an InternalError from TaskManager validation - pass through
            LOGGER.error("Error updating TaskStore via TaskManager for task {}", taskId, e);
            // Rethrow to prevent distributing unpersisted event to clients
            throw e;

        } catch (TaskMutationOutcomeUnknownException e) {
            LOGGER.error("Task {} mutation outcome is unknown; local publication is suppressed", taskId, e);
            if (executionClaim != null) {
                throw e;
            }
            throw new InternalError("Storage outcome is unknown for task " + taskId);

        } catch (TaskMutationNotCommittedException e) {
            LOGGER.error("Task {} mutation was not committed", taskId, e);
            if (executionClaim != null) {
                throw e;
            }
            throw new InternalError("Task mutation was not committed for task " + taskId);

        } catch (A2AError e) {
            // Typed planner errors represent a rejected proposal, not a storage failure.
            throw e;

        } catch (Exception e) {
            // Unexpected exception type - treat as permanent failure
            LOGGER.error("Unexpected error updating TaskStore for task {}", taskId, e);
            // Rethrow to prevent distributing unpersisted event to clients
            throw new InternalError("TaskStore persistence failed: " + e.getMessage());
        }
    }

    private void discardAfterClaim(@Nullable TaskCommitSlot slot) {
        if (slot == null) {
            return;
        }
        try {
            orderedTaskPublisher.discard(slot);
        } catch (RuntimeException discardFailure) {
            LOGGER.warn("Could not discard unpublished slot for task {} after claim settlement", slot.taskId(),
                    discardFailure);
        }
    }

    /**
     * Commits one request-originated mutation of an existing task through the authority and publishes
     * its committed batch in order to this task's live observers, if any. Nothing is published when the
     * store reports a non-commit. A task with no live queue has no local observers to notify.
     *
     * @throws TaskMutationNotCommittedException if the store definitively did not commit
     * @throws TaskMutationOutcomeUnknownException if the commit outcome cannot be established
     */
    public CommittedMutation commitAndPublish(String taskId, TaskMutation mutation) {
        return commitAndPublish(taskId, mutation, null, false);
    }

    public CommittedMutation commitAndPublish(String taskId, TaskMutation mutation,
            @Nullable ExecutionClaim executionClaim) {
        return commitAndPublish(taskId, mutation, executionClaim, false);
    }

    public CommittedMutation commitAndPublish(String taskId, TaskMutation mutation,
            ExecutionClaim executionClaim, ClaimedWriteLifecycle lifecycle) {
        return commitAndPublish(taskId, mutation, executionClaim, false, true, lifecycle, null);
    }

    public CommittedMutation commitAndPublish(String taskId, TaskMutation mutation,
            @Nullable ExecutionClaim executionClaim, boolean excludeLiveExecutionClaim) {
        return commitAndPublish(taskId, mutation, executionClaim, excludeLiveExecutionClaim, true, null, null);
    }

    /**
     * Commits and publishes process-local recovery while reserving only this processor's ordering slot under
     * task exclusion. The ordinary request-thread reservation hook is intentionally not part of recovery.
     */
    public CommittedMutation commitRecoveryAndPublish(String taskId, TaskMutation mutation,
            ExecutionClaim recoveryClaim) {
        if (recoveryClaim.mode() != ExecutionClaim.Mode.RECOVERY || !taskId.equals(recoveryClaim.taskId())) {
            throw new IllegalArgumentException("recovery publication requires the exact task recovery claim");
        }
        return commitAndPublish(taskId, mutation, recoveryClaim, false, false, null, null);
    }

    /**
     * Commits a live input and invokes its mailbox handoff with the exact confirmed mutation while the task
     * authority exclusion is still held. The returned action runs after that exclusion is released and before
     * publication can wait on an earlier batch. Publication failures remain post-commit observation gaps.
     */
    public CommittedMutation commitAndPublishForLive(String taskId, TaskMutation mutation,
            ExecutionClaim liveClaim, java.util.function.Function<CommittedMutation, Runnable> handoff) {
        if (liveClaim.mode() != ExecutionClaim.Mode.LIVE || !taskId.equals(liveClaim.taskId())) {
            throw new IllegalArgumentException("live input requires the exact LIVE execution claim");
        }
        return commitAndPublish(taskId, mutation, liveClaim, false, true, null,
                Assert.checkNotNullParam("handoff", handoff));
    }

    /**
     * Commits a combined live input whose push notification enrollment and task mutation share one
     * caller-owned transaction, then invokes its mailbox handoff with the exact confirmed mutation and
     * publishes the committed batch in reserved order.
     *
     * <p>The enrollment reserves publication ordering before the outer commit and returns only after
     * that commit, so the joined mutation's proposed state is never treated as confirmed acceptance and
     * neither write is visible to other transactions before the commit. The handoff runs after the
     * transaction (whose authority exclusion ended with the commit) and its returned action runs before
     * publication can wait on an earlier batch. A handoff or publication failure leaves the committed
     * input in place and is treated as a post-commit observation gap; the mailbox handoff rechecks the
     * exact owner when it transfers. An unknown storage outcome keeps the committed input and follows
     * fenced recovery.</p>
     */
    public CommittedMutation commitJoinedAndPublishForLive(String taskId,
            org.a2aproject.sdk.server.tasks.CombinedInputEnrollment enrollment,
            org.a2aproject.sdk.server.tasks.PushNotificationConfigStore configStore,
            org.a2aproject.sdk.spec.TaskPushNotificationConfig config, @Nullable String protocolVersion,
            ExecutionClaim liveClaim, TaskMutation mutation,
            java.util.function.Function<CommittedMutation, Runnable> handoff) {
        Assert.checkNotNullParam("enrollment", enrollment);
        Assert.checkNotNullParam("handoff", handoff);
        if (liveClaim.mode() != ExecutionClaim.Mode.LIVE || !taskId.equals(liveClaim.taskId())) {
            throw new IllegalArgumentException("live input requires the exact LIVE execution claim");
        }
        if (!(taskStore instanceof AtomicTaskStore)
                || !(taskStore instanceof ExecutionClaimAuthority claimAuthority)) {
            throw new TaskMutationNotCommittedException(taskId,
                    "combined live input requires a task store with fenced execution claims");
        }
        EventQueue queue = queueManager.get(taskId);
        EventQueue.MainQueue mainQueue = queue instanceof EventQueue.MainQueue main ? main : null;
        AtomicReference<TaskCommitSlot> reservedSlot = new AtomicReference<>();
        // The hook is told while the joined transaction is still open (the reservation callback runs inside
        // it), so a batch committed by another node afterwards cannot be fanned out ahead of this one.
        EventEnqueueHook queueHook = mainQueue == null ? null : mainQueue.getEnqueueHook();
        EventEnqueueHook holdingHook = queueHook != null && queueHook.handlesCommittedBatches() ? queueHook : null;
        AtomicBoolean held = new AtomicBoolean();
        AtomicBoolean settled = new AtomicBoolean();
        boolean publicationOwnsSettlement = false;
        boolean published = false;
        try {
            TaskCommitSlotCallback reserveSlot = (slot, planned) -> {
                orderedTaskPublisher.reserve(slot);
                reservedSlot.set(slot);
                if (holdingHook != null) {
                    held.set(true);
                    holdingHook.onCommittedBatchReserved(taskId);
                }
            };
            // Runs the fence, the staged configuration write and the joined mutation in one caller-owned
            // transaction, reserves the slot before the commit, and returns only after that commit.
            CommittedMutation committed = enrollment.enrollAndCommit(configStore, taskId, liveClaim, config,
                    protocolVersion, mutation, reserveSlot);
            try {
                Runnable deferredHandoff = handoff.apply(committed);
                if (deferredHandoff != null) {
                    runLiveHandoffAfterAuthority(taskId, liveClaim, committed, claimAuthority, deferredHandoff);
                }
            } catch (RuntimeException | Error handoffFailure) {
                recoverCommittedHandoff(taskId, liveClaim, committed, claimAuthority, handoffFailure);
            }
            TaskCommitSlot slot = reservedSlot.get();
            if (slot != null && committed.changed() && !committed.events().isEmpty()) {
                CommittedTaskBatch batch = new CommittedTaskBatch(committed.snapshot(), committed.events());
                if (mainQueue != null) {
                    try {
                        CompletionStage<Void> publication = orderedTaskPublisher.publish(slot, batch,
                                committedBatch -> deliverCommittedBatch(mainQueue, committedBatch, false, null, null,
                                        false, committed.writerEpoch()));
                        publicationOwnsSettlement = true;
                        publication.whenComplete((ignored, failure) -> {
                            if (failure != null) {
                                reportPostCommitFailure(taskId, batch, failure);
                            }
                            settleRequestCommit(taskId, reservedSlot.get(), holdingHook, held, settled, false);
                        });
                    } catch (RuntimeException | Error publicationFailure) {
                        reportPostCommitFailure(taskId, batch, publicationFailure);
                    }
                } else {
                    try {
                        tapCommittedBatch(batch);
                        admitCommittedPushBatch(batch, false, committed.writerEpoch());
                    } catch (RuntimeException | Error publicationFailure) {
                        reportPostCommitFailure(taskId, batch, publicationFailure);
                    }
                }
            }
            return committed;
        } finally {
            if (!publicationOwnsSettlement) {
                settleRequestCommit(taskId, reservedSlot.get(), holdingHook, held, settled, !published);
            }
        }
    }

    /** Fences a healthy owner whose committed input could not be handed off, preserving the durable batch. */
    private void recoverCommittedHandoff(String taskId, ExecutionClaim liveClaim, CommittedMutation committed,
            ExecutionClaimAuthority claimAuthority, Throwable handoffFailure) {
        if (!committed.events().isEmpty()) {
            reportPostCommitFailure(taskId, new CommittedTaskBatch(committed.snapshot(), committed.events()),
                    handoffFailure);
        } else {
            LOGGER.error("Live input committed without an observable batch for task {}", taskId, handoffFailure);
        }
        ExecutionClaim recovery = liveClaim;
        try {
            recovery = claimAuthority.fenceExecutionClaim(liveClaim,
                    "recovery-live-handoff-" + java.util.UUID.randomUUID(), java.time.Duration.ofSeconds(30))
                    .orElse(liveClaim);
        } catch (RuntimeException | Error fenceFailure) {
            handoffFailure.addSuppressed(fenceFailure);
        }
        ExecutionClaim recoveryToRun = recovery;
        CompletableFuture.runAsync(() -> ProcessLocalExecutionRecovery.recover(claimAuthority, recoveryToRun));
    }

    private CommittedMutation commitAndPublish(String taskId, TaskMutation mutation,
            @Nullable ExecutionClaim executionClaim, boolean excludeLiveExecutionClaim,
            boolean notifyReservationHook, @Nullable ClaimedWriteLifecycle lifecycle,
            @Nullable java.util.function.Function<CommittedMutation, Runnable> beforePublication) {
        if (!(taskStore instanceof AtomicTaskStore atomicStore)) {
            throw new IllegalStateException("Committed input requires an AtomicTaskStore");
        }
        EventQueue queue = queueManager.get(taskId);
        EventQueue.MainQueue mainQueue = queue instanceof EventQueue.MainQueue main ? main : null;
        AtomicReference<TaskCommitSlot> reservedSlot = new AtomicReference<>();
        // This runs on the caller's thread, concurrently with the processor thread that handles batches from other
        // nodes. The hook is told while the store's atomic boundary is still open, so a batch committed by another
        // node afterwards cannot be fanned out ahead of this one, even before the sequencer has seen this batch.
        EventEnqueueHook queueHook = mainQueue == null ? null : mainQueue.getEnqueueHook();
        EventEnqueueHook holdingHook = queueHook != null && queueHook.handlesCommittedBatches() ? queueHook : null;
        AtomicBoolean held = new AtomicBoolean();
        AtomicBoolean settled = new AtomicBoolean();
        boolean publicationOwnsSettlement = false;
        boolean published = false;
        try {
            TaskCommitSlotCallback reserveSlot = (slot, planned) -> {
                        orderedTaskPublisher.reserve(slot);
                        reservedSlot.set(slot);
                        if (notifyReservationHook && holdingHook != null) {
                            held.set(true);
                            holdingHook.onCommittedBatchReserved(taskId);
                        }
                    };
            TaskMutationAuthority authority = new TaskMutationAuthority(atomicStore);
            CommittedMutation committed = executionClaim != null
                    ? lifecycle == null
                            ? mutateWithClaimHandoff(taskId, mutation, executionClaim, reserveSlot, authority,
                                    atomicStore, beforePublication)
                            : mutateWithClaimLifecycle(taskId, mutation, executionClaim, reserveSlot, authority,
                                    atomicStore, lifecycle, beforePublication)
                    : excludeLiveExecutionClaim
                            ? authority.mutateWithoutExecutionClaim(taskId, mutation, reserveSlot)
                            : authority.mutate(taskId, mutation, reserveSlot);
            TaskCommitSlot slot = reservedSlot.get();
            if (slot != null && committed.changed() && !committed.events().isEmpty()) {
                CommittedTaskBatch batch = new CommittedTaskBatch(committed.snapshot(), committed.events());
                if (mainQueue != null) {
                    try {
                        CompletionStage<Void> publication = orderedTaskPublisher.publish(slot, batch,
                                committedBatch -> deliverCommittedBatch(mainQueue, committedBatch, false, null, null,
                                        false, committed.writerEpoch()));
                        if (beforePublication != null) {
                            publicationOwnsSettlement = true;
                            publication.whenComplete((ignored, failure) -> {
                                if (failure != null) {
                                    reportPostCommitFailure(taskId, batch, failure);
                                }
                                settleRequestCommit(taskId, reservedSlot.get(), holdingHook, held, settled, false);
                            });
                        } else {
                            publication.toCompletableFuture().join();
                            published = true;
                        }
                    } catch (RuntimeException | Error publicationFailure) {
                        if (beforePublication == null) {
                            throw publicationFailure;
                        }
                        reportPostCommitFailure(taskId, batch, publicationFailure);
                    }
                } else {
                    try {
                        tapCommittedBatch(batch);
                        admitCommittedPushBatch(batch, false, committed.writerEpoch());
                    } catch (RuntimeException | Error publicationFailure) {
                        if (beforePublication == null) {
                            throw publicationFailure;
                        }
                        reportPostCommitFailure(taskId, batch, publicationFailure);
                    }
                }
            }
            return committed;
        } finally {
            if (!publicationOwnsSettlement) {
                settleRequestCommit(taskId, reservedSlot.get(), holdingHook, held, settled, !published);
            }
        }
    }

    private CommittedMutation mutateWithClaimHandoff(String taskId, TaskMutation mutation,
            ExecutionClaim executionClaim, TaskCommitSlotCallback reserveSlot, TaskMutationAuthority authority,
            AtomicTaskStore atomicStore,
            @Nullable java.util.function.Function<CommittedMutation, Runnable> handoff) {
        if (handoff == null) {
            return authority.mutateWithExecutionClaim(taskId, executionClaim, mutation, reserveSlot);
        }
        if (!(atomicStore instanceof ExecutionClaimAuthority claimAuthority)) {
            throw new TaskMutationNotCommittedException(taskId,
                    "task store does not support fenced execution claims");
        }
        AtomicReference<Runnable> afterAuthority = new AtomicReference<>();
        java.util.Optional<CommittedMutation> result = claimAuthority.underExecutionClaim(executionClaim, () -> {
            CommittedMutation committed = authority.mutateWithExecutionClaim(taskId, executionClaim, mutation,
                    reserveSlot);
            try {
                afterAuthority.set(handoff.apply(committed));
            } catch (RuntimeException | Error handoffFailure) {
                AtomicReference<ExecutionClaim> recovery = new AtomicReference<>(executionClaim);
                afterAuthority.set(() -> {
                    try {
                        if (!committed.events().isEmpty()) {
                            reportPostCommitFailure(taskId,
                                    new CommittedTaskBatch(committed.snapshot(), committed.events()), handoffFailure);
                        } else {
                            LOGGER.error("Live input committed without an observable batch for task {}", taskId,
                                    handoffFailure);
                        }
                    } finally {
                        CompletableFuture.runAsync(() -> ProcessLocalExecutionRecovery.recover(claimAuthority,
                                java.util.Objects.requireNonNull(recovery.get())));
                    }
                });
                try {
                    ExecutionClaim fenced = claimAuthority.fenceExecutionClaim(executionClaim,
                            "recovery-live-handoff-" + java.util.UUID.randomUUID(), java.time.Duration.ofSeconds(30))
                            .orElse(null);
                    if (fenced != null) {
                        recovery.set(fenced);
                    }
                } catch (RuntimeException | Error fenceFailure) {
                    handoffFailure.addSuppressed(fenceFailure);
                }
            }
            return committed;
        });
        Runnable deferredHandoff = afterAuthority.get();
        if (deferredHandoff != null) {
            runLiveHandoffAfterAuthority(taskId, executionClaim, result.orElseThrow(), claimAuthority,
                    deferredHandoff);
        }
        return result.orElseThrow(() -> new TaskMutationNotCommittedException(taskId,
                "execution claim is stale or expired"));
    }

    private CommittedMutation mutateWithClaimLifecycle(String taskId, TaskMutation mutation,
            ExecutionClaim executionClaim, TaskCommitSlotCallback reserveSlot, TaskMutationAuthority authority,
            AtomicTaskStore atomicStore, ClaimedWriteLifecycle lifecycle,
            @Nullable java.util.function.Function<CommittedMutation, Runnable> handoff) {
        if (!(atomicStore instanceof ExecutionClaimAuthority claimAuthority)) {
            throw new TaskMutationNotCommittedException(taskId,
                    "task store does not support fenced execution claims");
        }
        AtomicReference<Runnable> afterAuthority = new AtomicReference<>();
        java.util.Optional<CommittedMutation> committed = claimAuthority.underExecutionClaim(executionClaim, () -> {
            lifecycle.beforeMutation();
            try {
                CommittedMutation mutationResult = authority.mutateWithExecutionClaim(taskId, executionClaim,
                        mutation, reserveSlot);
                lifecycle.committed();
                if (handoff != null) {
                    afterAuthority.set(handoff.apply(mutationResult));
                }
                return mutationResult;
            } catch (TaskMutationOutcomeUnknownException uncertain) {
                lifecycle.outcomeUnknown(uncertain);
                throw uncertain;
            } catch (TaskMutationNotCommittedException | A2AError notCommitted) {
                lifecycle.notCommitted(notCommitted);
                throw notCommitted;
            }
        });
        Runnable deferredHandoff = afterAuthority.get();
        if (deferredHandoff != null) {
            runLiveHandoffAfterAuthority(taskId, executionClaim, committed.orElseThrow(), claimAuthority,
                    deferredHandoff);
        }
        return committed.orElseThrow(() -> new TaskMutationNotCommittedException(taskId,
                "execution claim is stale or expired"));
    }

    private void runLiveHandoffAfterAuthority(String taskId, ExecutionClaim liveClaim, CommittedMutation committed,
            ExecutionClaimAuthority claimAuthority, Runnable handoff) {
        try {
            handoff.run();
        } catch (RuntimeException | Error handoffFailure) {
            ExecutionClaim recovery = liveClaim;
            try {
                recovery = claimAuthority.fenceExecutionClaim(liveClaim,
                        "recovery-live-handoff-" + java.util.UUID.randomUUID(), java.time.Duration.ofSeconds(30))
                        .orElse(liveClaim);
            } catch (RuntimeException | Error fenceFailure) {
                handoffFailure.addSuppressed(fenceFailure);
            }
            if (!committed.events().isEmpty()) {
                reportPostCommitFailure(taskId, new CommittedTaskBatch(committed.snapshot(), committed.events()),
                        handoffFailure);
            } else {
                LOGGER.error("Live input committed without an observable batch for task {}", taskId,
                        handoffFailure);
            }
            ExecutionClaim recoveryToRun = recovery;
            CompletableFuture.runAsync(() -> ProcessLocalExecutionRecovery.recover(claimAuthority, recoveryToRun));
        }
    }

    private void settleRequestCommit(String taskId, @Nullable TaskCommitSlot slot,
            @Nullable EventEnqueueHook holdingHook, AtomicBoolean held, AtomicBoolean settled,
            boolean discardSlot) {
        if (!settled.compareAndSet(false, true)) {
            return;
        }
        if (discardSlot && slot != null) {
            try {
                orderedTaskPublisher.discard(slot);
            } catch (RuntimeException discardFailure) {
                LOGGER.warn("Could not discard unpublished input slot for task {}", taskId, discardFailure);
            }
        }
        if (held.compareAndSet(true, false) && holdingHook != null) {
            try {
                holdingHook.onCommittedBatchReleased(taskId);
            } catch (RuntimeException | Error releaseFailure) {
                LOGGER.warn("Could not release the committed-batch hold for task {}", taskId, releaseFailure);
            }
        }
    }

    private static Event resolveMessageTaskAssociation(MainEventBusContext context) {
        Event event = context.eventQueueItem().getEvent();
        EventQueue.ChildQueue origin = context.origin();
        if (!context.eventQueueItem().isReplicated() && origin != null
                && event instanceof Message message && message.taskId() != null) {
            OpeningTaskInput opening = origin.openingInput();
            if (opening != null && !opening.isMaterialized()) {
                return Message.builder(message).taskId(null).build();
            }
        }
        return event;
    }

    private static boolean isUnassociatedMessage(Event event) {
        return event instanceof Message message && message.taskId() == null;
    }

    /** Returns the request's unmaterialized opening input if this event may materialize the task. */
    private static @Nullable OpeningTaskInput pendingOpeningInput(@Nullable EventQueue.ChildQueue origin,
            Event event) {
        if (origin == null || !(event instanceof Task || event instanceof TaskStatusUpdateEvent
                || event instanceof TaskArtifactUpdateEvent)) {
            return null;
        }
        OpeningTaskInput opening = origin.openingInput();
        return opening == null || opening.isMaterialized() ? null : opening;
    }

    private static void settleEnrollment(@Nullable TaskEnrollmentCoordinator.Enrollment enrollment,
            Throwable failure) {
        if (enrollment == null) {
            return;
        }
        if (failure instanceof TaskMutationOutcomeUnknownException) {
            enrollment.outcomeUnknown();
        } else {
            enrollment.taskNotCommitted();
        }
    }

    /** A completed direct Message response cannot be followed by task creation in the same exchange. */
    private static void rejectTaskOutputAfterDirectResponse(MainEventBusContext context, Event event,
            boolean isReplicated) {
        EventQueue.ChildQueue origin = context.origin();
        if (!isReplicated && origin != null && origin.hasSelectedDirectMessageResponse()
                && pendingOpeningInput(origin, event) != null) {
            throw new InvalidParamsError("this invocation already selected a direct Message response");
        }
    }

    void deliverCommittedBatch(EventQueue.MainQueue mainQueue, CommittedTaskBatch batch,
            boolean isReplicated) {
        deliverCommittedBatch(mainQueue, batch, isReplicated, null, null, false, null);
    }

    /** Shares terminal finalization and event-bus admission through one identity-keyed decision. */
    public CompletionStage<Boolean> admitFinalizedCommittedBatch(CommittedTaskBatch batch, boolean taskProposal,
            @Nullable Long writerEpoch) {
        return admitCommittedPushBatch(batch, taskProposal, writerEpoch);
    }

    private void deliverCommittedBatch(EventQueue.MainQueue mainQueue, CommittedTaskBatch batch,
            boolean isReplicated, @Nullable A2AError originError,
            @Nullable EventQueue.ChildQueue origin, boolean legacyTaskSummary, @Nullable Long writerEpoch) {
        String taskId = batch.taskId();
        int childCount = mainQueue.getChildCount();
        // The one tap for local and replicated commits: it precedes every distribution to this node's observers.
        tapCommittedBatch(batch);
        if (!isReplicated) {
            // This is also the finalization observer's admission seam. Remote copies never dispatch.
            admitCommittedPushBatch(batch, legacyTaskSummary, writerEpoch);
        }

        // The input error is request-scoped. Route it after the batch admission seam and before
        // publishing the canonical FAILED event to every observer.
        if (originError != null && origin != null) {
            try {
                origin.enqueueLocalOnly(new LocalEventQueueItem(originError, batch.snapshot(), batch.isFinal()));
            } catch (RuntimeException | Error failure) {
                reportPostCommitFailure(taskId, batch, failure);
            }
        }

        boolean batchLegacyFinal = batch.events().stream().anyMatch(batchEvent -> EventQueue.isFinalEvent(batchEvent));
        EventEnqueueHook batchHook = mainQueue.getEnqueueHook();
        // Same terminal test as the store's TaskFinalizedEvent trigger (TaskState.isFinal()), so a batch is replicated
        // exactly once: through the hook while the snapshot is non-terminal, through finalization once it is terminal.
        boolean snapshotTerminal = batch.snapshot().task().status().state().isFinal();
        boolean replicateWholeBatch = !isReplicated && !snapshotTerminal && batchHook != null
                && batchHook.handlesCommittedBatches();
        if (replicateWholeBatch && batchHook != null) {
            // One call per committed batch, in publication order, before local fan-out.
            try {
                batchHook.onCommittedBatch(batch);
            } catch (RuntimeException | Error failure) {
                reportPostCommitFailure(taskId, batch, failure);
            }
        }
        List<Long> generationPositions = batch.generationPositions();
        for (int index = 0; index < batch.events().size(); index++) {
            StreamingEventKind event = batch.events().get(index);
            boolean legacyFinal = batchLegacyFinal;
            if (!isReplicated && !legacyFinal && !replicateWholeBatch) {
                EventEnqueueHook hook = batchHook;
                if (hook != null) {
                    try {
                        hook.onEnqueue(new LocalEventQueueItem(event, batch.snapshot(), false));
                    } catch (RuntimeException | Error failure) {
                        reportPostCommitFailure(taskId, batch, failure);
                    }
                }
            }
            boolean lastInFinalBatch = batch.isFinal() && index == batch.events().size() - 1;
            try {
                mainQueue.distributeToChildren(new LocalEventQueueItem(event, batch.snapshot(), lastInFinalBatch,
                        batch.snapshot().task(), lastInFinalBatch, legacyTaskSummary,
                        legacyTaskSummary ? index : -1, generationPositions.get(index)));
            } catch (RuntimeException | Error failure) {
                reportPostCommitFailure(taskId, batch, failure);
                if (lastInFinalBatch) {
                    mainQueue.cancelSubmittedFinalEvents();
                }
            }
        }

        if (replicateWholeBatch && batchHook != null) {
            try {
                batchHook.onCommittedBatchPublished(batch);
            } catch (RuntimeException | Error failure) {
                reportPostCommitFailure(taskId, batch, failure);
            }
        }

        // Delay lifecycle callbacks until every event in the batch has reached child queues.
        TaskStreamLifecycleHook streamHook = mainQueue.getTaskStreamLifecycleHook();
        if (streamHook != null && childCount > 0) {
            for (StreamingEventKind event : batch.events()) {
                try {
                    streamHook.onEvent(taskId, event, mainQueue.getStreamCloseHandle());
                } catch (RuntimeException | Error e) {
                    LOGGER.error("Error in TaskStreamLifecycleHook.onEvent for task {}", taskId, e);
                    reportPostCommitFailure(taskId, batch, e);
                }
            }
        }
        for (StreamingEventKind event : batch.events()) {
            try {
                callback.onEventProcessed(taskId, event);
            } catch (RuntimeException | Error failure) {
                reportPostCommitFailure(taskId, batch, failure);
            }
        }
        if (batch.isFinal()) {
            try {
                callback.onTaskFinalized(taskId);
            } catch (RuntimeException | Error failure) {
                reportPostCommitFailure(taskId, batch, failure);
            }
        }
    }

    /** Reserves a per-task push position before external webhook admission can defer the sender. */
    private PushAdmission reserveCommittedPushBatch(CommittedTaskBatch batch, boolean legacyTaskSummary,
            @Nullable Long writerEpoch) {
        String taskId = batch.taskId();
        OrderedWebhookDispatcher dispatcher = orderedWebhookDispatcher;
        if (dispatcher != null && orderedWebhookDispatchAvailable()) {
            CompletableFuture<Boolean> admission = new CompletableFuture<>();
            CommittedTaskBatch.Identity identity = batch.identity();
            WeakReference<CommittedTaskBatch> batchForReport = new WeakReference<>(batch);
            CompletionStage<Boolean> dispatchResult;
            try {
                dispatchResult = dispatcher.dispatch(batch, legacyTaskSummary, writerEpoch, admission);
                dispatchResult.whenComplete((sent, failure) -> {
                    CommittedTaskBatch reportBatch = batchForReport.get();
                    if (failure != null) {
                        if (reportBatch != null) {
                            reportPostCommitFailure(taskId, reportBatch, failure);
                        } else {
                            LOGGER.warn("Ordered webhook gate failed for task {} at generations {}..{}", taskId,
                                    identity.firstGeneration(), identity.lastGeneration(), failure);
                        }
                    } else if (Boolean.TRUE.equals(admission.getNow(false)) && !Boolean.TRUE.equals(sent)) {
                        if (reportBatch != null) {
                            reportOrderedWebhookFailure(taskId, reportBatch,
                                    new IllegalStateException("Ordered webhook dispatch did not complete successfully"));
                        } else {
                            LOGGER.warn("Ordered webhook dispatch failed for task {} at generations {}..{}", taskId,
                                    identity.firstGeneration(), identity.lastGeneration());
                        }
                    }
                });
            } catch (RuntimeException | Error failure) {
                reportPostCommitFailure(taskId, batch, failure);
                admission.complete(false);
                CompletableFuture<Boolean> rejected = new CompletableFuture<>();
                rejected.completeExceptionally(failure);
                dispatchResult = rejected;
            }
            return new PushAdmission(() -> admission.complete(true), () -> admission.complete(false), dispatchResult);
        }
        CompletableFuture<Boolean> admission = new CompletableFuture<>();
        CompletableFuture.delayedExecutor(10, java.util.concurrent.TimeUnit.SECONDS)
                .execute(() -> admission.complete(false));
        Executor executor = pushNotificationExecutor != null ? pushNotificationExecutor : ForkJoinPool.commonPool();
        CompletableFuture<Void> tail = pushNotificationChains.compute(taskId, (id, previous) -> {
            CompletableFuture<Void> predecessor = previous == null
                    ? CompletableFuture.completedFuture(null)
                    : previous.handle((ignored, failure) -> null);
            return predecessor.thenCompose(ignored -> admission.thenAcceptAsync(admitted -> {
                if (admitted) {
                    invokeCommittedPushBatch(batch, legacyTaskSummary);
                }
            }, executor));
        });
        tail.whenComplete((ignored, failure) -> {
            pushNotificationChains.remove(taskId, tail);
            if (failure != null) {
                reportPostCommitFailure(taskId, batch, failure);
            }
        });
        AtomicBoolean settled = new AtomicBoolean();
        Runnable invoke = () -> {
            if (settled.compareAndSet(false, true)) {
                admission.complete(true);
            }
        };
        Runnable drop = () -> {
            if (settled.compareAndSet(false, true)) {
                admission.complete(false);
            }
        };
        return new PushAdmission(invoke, drop, tail.handle((ignored, failure) -> failure == null));
    }

    private CompletionStage<Boolean> admitCommittedPushBatch(CommittedTaskBatch batch, boolean taskProposal,
            @Nullable Long writerEpoch) {
        CommittedTaskBatch.Identity identity = batch.identity();
        CompletableFuture<Boolean> decision;
        boolean owner = false;
        boolean full = false;
        synchronized (pushAdmissionLock) {
            Boolean completed = completedPushAdmissions.get(identity);
            if (completed != null) {
                return CompletableFuture.completedFuture(completed);
            }
            decision = activePushAdmissions.get(identity);
            if (decision == null) {
                if (activePushAdmissions.size() >= MAX_ACTIVE_PUSH_ADMISSIONS) {
                    full = true;
                    decision = CompletableFuture.completedFuture(false);
                    completedPushAdmissions.put(identity, false);
                    while (completedPushAdmissions.size() > MAX_COMPLETED_PUSH_ADMISSIONS) {
                        Iterator<CommittedTaskBatch.Identity> iterator = completedPushAdmissions.keySet().iterator();
                        iterator.next();
                        iterator.remove();
                    }
                } else {
                    decision = new CompletableFuture<>();
                    activePushAdmissions.put(identity, decision);
                    owner = true;
                }
            }
        }
        if (full) {
            LOGGER.warn("Webhook admission capacity is full; recording dropped committed task {} generations {}..{}",
                    identity.taskId(), identity.firstGeneration(), identity.lastGeneration());
            OrderedWebhookDispatcher dispatcher = orderedWebhookDispatcher;
            if (dispatcher != null) {
                try {
                    dispatcher.recordAdmissionLoss(batch, writerEpoch, "webhook admission decision capacity exhausted");
                } catch (RuntimeException | Error failure) {
                    LOGGER.warn("Could not record webhook admission loss for task {}", batch.taskId(), failure);
                }
            }
            return decision;
        }
        if (!owner) {
            return decision;
        }

        PushAdmission admission;
        try {
            admission = reserveCommittedPushBatch(batch, taskProposal, writerEpoch);
        } catch (RuntimeException | Error failure) {
            reportPostCommitFailure(batch.taskId(), batch, failure);
            completePushAdmission(identity, decision, false, null);
            return decision;
        }

        WeakReference<CommittedTaskBatch> reportBatch = new WeakReference<>(batch);
        java.util.function.Consumer<Throwable> failedAdmission = failure -> {
            CommittedTaskBatch retained = reportBatch.get();
            if (retained == null) {
                LOGGER.warn("Webhook admission failed for task {} generations {}..{}", identity.taskId(),
                        identity.firstGeneration(), identity.lastGeneration(), failure);
            } else {
                reportPostCommitFailure(identity.taskId(), retained, failure);
            }
            admission.dropSender().run();
        };
        try {
            callback.admitPushNotifications(batch, admission.invokeSender(), failedAdmission);
        } catch (RuntimeException | Error failure) {
            failedAdmission.accept(failure);
        }
        CompletableFuture<Boolean> admissionDecision = decision;
        admission.result().whenComplete((sent, failure) ->
                completePushAdmission(identity, admissionDecision, sent, failure));
        return admissionDecision;
    }

    private void completePushAdmission(CommittedTaskBatch.Identity identity, CompletableFuture<Boolean> decision,
            @Nullable Boolean sent, @Nullable Throwable failure) {
        boolean result = failure == null && Boolean.TRUE.equals(sent);
        synchronized (pushAdmissionLock) {
            activePushAdmissions.remove(identity, decision);
            completedPushAdmissions.put(identity, result);
            while (completedPushAdmissions.size() > MAX_COMPLETED_PUSH_ADMISSIONS) {
                Iterator<CommittedTaskBatch.Identity> iterator = completedPushAdmissions.keySet().iterator();
                iterator.next();
                iterator.remove();
            }
        }
        if (failure == null) {
            decision.complete(result);
        } else {
            decision.completeExceptionally(failure);
        }
    }

    /**
     * Webhook wiring of this bus for authority-topology validation: without an ordered dispatcher, bus and
     * finalization senders use independent per-task push chains.
     */
    public TaskAuthorityCapabilities.WebhookDispatch webhookDispatchTopology() {
        OrderedWebhookDispatcher dispatcher = orderedWebhookDispatcher;
        return dispatcher == null ? TaskAuthorityCapabilities.WebhookDispatch.NONE : dispatcher.topology();
    }

    private boolean orderedWebhookDispatchAvailable() {
        OrderedWebhookDispatcher dispatcher = orderedWebhookDispatcher;
        if (dispatcher == null) {
            return false;
        }
        try {
            return dispatcher.supportsOrderedDispatch();
        } catch (RuntimeException | Error failure) {
            LOGGER.error("Could not inspect the ordered webhook sender capability", failure);
            throw new IllegalStateException("Could not inspect the ordered webhook sender capability", failure);
        }
    }

    private void invokeCommittedPushBatch(CommittedTaskBatch batch, boolean legacyTaskSummary) {
        String taskId = batch.taskId();
        if (legacyTaskSummary) {
            try {
                if (!pushSender.sendTaskProposalBatchNotification(batch)) {
                    reportPostCommitFailure(taskId, batch,
                            new IllegalStateException("Push notification delivery failed"));
                }
            } catch (RuntimeException | Error failure) {
                reportPostCommitFailure(taskId, batch, failure);
            }
            return;
        }
        for (StreamingEventKind event : batch.events()) {
            try {
                boolean sent = pushSender.sendNotification(event, batch.snapshot().task());
                if (!sent) {
                    reportPostCommitFailure(taskId, batch,
                            new IllegalStateException("Push notification delivery failed"));
                }
            } catch (RuntimeException | Error failure) {
                reportPostCommitFailure(taskId, batch, failure);
            }
        }
    }

    /** Appends a verified no-op summary after prior committed webhook admissions for this task. */
    private void sendLegacyTaskSnapshotInOrder(Task task, @Nullable Long writerEpoch) {
        String taskId = task.id();
        OrderedWebhookDispatcher dispatcher = orderedWebhookDispatcher;
        boolean orderedAvailable = false;
        if (dispatcher != null) {
            try {
                orderedAvailable = orderedWebhookDispatchAvailable();
            } catch (RuntimeException | Error failure) {
                LOGGER.error("Could not inspect ordered webhook sender capability for task {}", taskId, failure);
                return;
            }
        }
        if (dispatcher != null && orderedAvailable) {
            try {
                dispatcher.dispatchLegacySummary(task, writerEpoch).whenComplete((sent, failure) -> {
                    if (failure != null || !Boolean.TRUE.equals(sent)) {
                        LOGGER.warn("Legacy no-op snapshot webhook delivery failed for task {}", taskId, failure);
                    }
                });
            } catch (RuntimeException | Error failure) {
                LOGGER.warn("Legacy no-op snapshot webhook delivery failed for task {}", taskId, failure);
            }
            return;
        }
        Executor executor = pushNotificationExecutor != null ? pushNotificationExecutor : ForkJoinPool.commonPool();
        CompletableFuture<Void> tail = pushNotificationChains.compute(taskId, (id, previous) -> {
            CompletableFuture<Void> predecessor = previous == null
                    ? CompletableFuture.completedFuture(null)
                    : previous.handle((ignored, failure) -> null);
            return predecessor.thenRunAsync(() -> {
                if (!pushSender.sendLegacyTaskSnapshot(task)) {
                    LOGGER.warn("Legacy no-op snapshot webhook delivery failed for task {}", taskId);
                }
            }, executor);
        });
        tail.whenComplete((ignored, failure) -> {
            pushNotificationChains.remove(taskId, tail);
            if (failure != null) {
                LOGGER.warn("Legacy no-op snapshot webhook delivery failed for task {}", taskId, failure);
            }
        });
    }

    /** Rate-limits post-commit reporting for best-effort ordered losses and bounds outstanding callbacks to one. */
    private void reportOrderedWebhookFailure(String taskId, CommittedTaskBatch batch, Throwable failure) {
        long now = System.nanoTime();
        while (true) {
            long previous = lastOrderedWebhookReportNanos.get();
            if (previous != Long.MIN_VALUE && now - previous < ORDERED_WEBHOOK_REPORT_INTERVAL_NANOS) {
                return;
            }
            if (lastOrderedWebhookReportNanos.compareAndSet(previous, now)) {
                break;
            }
        }
        if (!orderedWebhookReportInFlight.compareAndSet(false, true)) {
            return;
        }
        MainEventBusProcessorCallback failureReporter = callback;
        try {
            ForkJoinPool.commonPool().execute(() -> {
                try {
                    failureReporter.onPostCommitFailure(taskId, batch, failure);
                } catch (RuntimeException | Error reportFailure) {
                    LOGGER.error("Could not report ordered webhook failure for task {}", taskId, reportFailure);
                } finally {
                    orderedWebhookReportInFlight.set(false);
                }
            });
        } catch (RuntimeException | Error reportFailure) {
            orderedWebhookReportInFlight.set(false);
            LOGGER.error("Could not schedule ordered webhook failure report for task {}", taskId, reportFailure);
        }
    }

    private void reportPostCommitFailure(String taskId, CommittedTaskBatch batch, Throwable failure) {
        LOGGER.error("Post-commit delivery failed for task {} at generations {}", taskId,
                batch.generationPositions(), failure);
        MainEventBusProcessorCallback failureReporter = callback;
        try {
            ForkJoinPool.commonPool().execute(() -> {
                try {
                    failureReporter.onPostCommitFailure(taskId, batch, failure);
                } catch (RuntimeException | Error reportFailure) {
                    LOGGER.error("Could not report post-commit failure for task {}", taskId, reportFailure);
                }
            });
        } catch (RuntimeException | Error reportFailure) {
            LOGGER.error("Could not schedule post-commit failure report for task {}", taskId, reportFailure);
        }
    }

    /**
     * Sends push notification for the streaming event AFTER persistence.
     * <p>
     * This is called after updateTaskStore() to ensure the notification contains
     * the latest persisted state, avoiding race conditions.
     * </p>
     * <p>
     * <b>CRITICAL:</b> Push notifications are sent asynchronously in the background
     * to avoid blocking event distribution to ChildQueues. The 83ms overhead from
     * PushNotificationSender.sendNotification() was causing streaming delays.
     * </p>
     * <p>
     * <b>IMPORTANT:</b> The event parameter is the actual event being processed.
     * This ensures we send the event as it was when processed, not whatever state
     * might exist in TaskStore when the async callback executes (subsequent events
     * may have already updated the store).
     * </p>
     * <p>
     * Supports all StreamingEventKind event types per A2A spec section 4.3.3:
     * Task, Message, TaskStatusUpdateEvent, TaskArtifactUpdateEvent.
     * The event will be automatically wrapped in StreamResponse format by JsonUtil.
     * </p>
     * <p>
     * <b>Ordering:</b> chained onto {@link #pushNotificationChains this task's own tail future}
     * rather than submitted independently, so pushes for the same task are always delivered in
     * the order they were produced, regardless of executor scheduling. Different tasks remain
     * fully independent -- one task's slow delivery never delays another's.
     * </p>
     * <p>
     * Tests can inject a synchronous executor via setPushNotificationExecutor() to make delivery
     * itself synchronous too, but ordering does not depend on that.
     * </p>
     *
     * @param taskId the task ID
     * @param event the streaming event to send (Task, Message, TaskStatusUpdateEvent, or TaskArtifactUpdateEvent)
     */
    private void sendPushNotification(String taskId, StreamingEventKind event, @Nullable Task taskSnapshot) {
        sendPushNotification(taskId, event, taskSnapshot, null);
    }

    private void sendPushNotification(String taskId, StreamingEventKind event, @Nullable Task taskSnapshot,
            @Nullable CommittedTaskBatch committedBatch) {
        Runnable pushTask = () -> {
            try {
                if (event != null) {
                    LOGGER.debug("Sending push notification for task {}", taskId);
                    boolean sent = pushSender.sendNotification(event, taskSnapshot);
                    if (!sent) {
                        LOGGER.warn("One or more push notification deliveries failed for task {}", taskId);
                        if (committedBatch != null) {
                            reportPostCommitFailure(taskId, committedBatch,
                                    new IllegalStateException("Push notification delivery failed"));
                        }
                    }
                } else {
                    LOGGER.debug("Skipping push notification - event is null for task {}", taskId);
                }
            } catch (Exception e) {
                LOGGER.error("Error sending push notification for task {}", taskId, e);
                // Don't rethrow - push notifications are best-effort
                if (committedBatch != null) {
                    reportPostCommitFailure(taskId, committedBatch, e);
                }
            }
        };

        Executor executor = pushNotificationExecutor != null ? pushNotificationExecutor : ForkJoinPool.commonPool();

        // Registered after compute() returns: with a synchronous executor, next
        // completes before compute()'s lambda returns, so attaching whenComplete
        // in there fires the removal before next is even stored -- a no-op that
        // leaks one entry per task.
        CompletableFuture<Void> next = pushNotificationChains.compute(taskId, (id, previous) -> {
            CompletableFuture<Void> previousOrDone = previous != null ? previous : CompletableFuture.completedFuture(null);
            return previousOrDone.thenRunAsync(pushTask, executor);
        });
        next.whenComplete((v, t) -> pushNotificationChains.remove(taskId, next));
    }

    /**
     * Extracts contextId from an event.
     * Returns null if the event type doesn't have a contextId (e.g., Message).
     */
    @Nullable
    private String extractContextId(Event event) {
        if (event instanceof Task task) {
            return task.contextId();
        } else if (event instanceof TaskStatusUpdateEvent statusUpdate) {
            return statusUpdate.contextId();
        } else if (event instanceof TaskArtifactUpdateEvent artifactUpdate) {
            return artifactUpdate.contextId();
        }
        // Message and other events don't have contextId
        return null;
    }

}
