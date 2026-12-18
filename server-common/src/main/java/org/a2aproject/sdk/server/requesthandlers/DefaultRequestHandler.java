package org.a2aproject.sdk.server.requesthandlers;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.a2aproject.sdk.server.util.async.AsyncUtils.convertingProcessor;
import static org.a2aproject.sdk.server.util.async.AsyncUtils.createTubeConfig;
import static org.a2aproject.sdk.server.util.async.AsyncUtils.insertingProcessor;
import static org.a2aproject.sdk.server.util.async.AsyncUtils.processor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import mutiny.zero.ZeroPublisher;

import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.EffectiveAgentCard;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveInputSession;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.agentexecution.SimpleRequestContextBuilder;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.command.LiveCommand;
import org.a2aproject.sdk.server.command.LiveCommandAdapter;
import org.a2aproject.sdk.server.command.LiveCommandClock;
import org.a2aproject.sdk.server.command.LiveCommandLimits;
import org.a2aproject.sdk.server.command.LiveCommandReply;
import org.a2aproject.sdk.server.command.TransferableSubject;
import org.a2aproject.sdk.server.config.A2AConfigProvider;
import org.a2aproject.sdk.server.events.CommittedEventLog;
import org.a2aproject.sdk.server.events.CommittedTaskBatch;
import org.a2aproject.sdk.server.events.EnhancedRunnable;
import org.a2aproject.sdk.server.events.EventConsumer;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.EventQueueItem;
import org.a2aproject.sdk.server.events.LongPollWaiters;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.events.PublicationReconciler;
import org.a2aproject.sdk.server.events.QueueManager;
import org.a2aproject.sdk.server.multitenancy.AgentExecutorRouter;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.AtomicTaskStore;
import org.a2aproject.sdk.server.tasks.CommittedMutation;
import org.a2aproject.sdk.server.tasks.CombinedInputEnrollment;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.ExecutionClaimAuthority;
import org.a2aproject.sdk.server.tasks.ExecutionClaimConflictException;
import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.server.tasks.ProcessLocalExecutionRecovery;
import org.a2aproject.sdk.server.tasks.ExecutionProposalContext;
import org.a2aproject.sdk.server.tasks.ExecutorSubmissionService;
import org.a2aproject.sdk.server.tasks.MutationOrigin;
import org.a2aproject.sdk.server.tasks.OpeningTaskInput;
import org.a2aproject.sdk.server.tasks.PendingTaskInput;
import org.a2aproject.sdk.server.tasks.PushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskAuthorityConfiguration;
import org.a2aproject.sdk.server.tasks.ResultAggregator;
import org.a2aproject.sdk.server.tasks.TaskReadProjection;
import org.a2aproject.sdk.server.tasks.TaskEnrollmentCoordinator;
import org.a2aproject.sdk.server.tasks.TaskManager;
import org.a2aproject.sdk.server.tasks.TaskMutationAuthority;
import org.a2aproject.sdk.server.tasks.TaskMutationNotCommittedException;
import org.a2aproject.sdk.server.tasks.TaskMutationOutcomeUnknownException;
import org.a2aproject.sdk.server.tasks.TaskMutationPlanner;
import org.a2aproject.sdk.server.tasks.TaskSnapshot;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.server.tasks.TaskStoreException;
import org.a2aproject.sdk.server.tasks.WebhookDeliveryVersion;
import org.a2aproject.sdk.server.util.CdiUtils;
import org.a2aproject.sdk.spec.util.Utils;
import org.a2aproject.sdk.server.util.async.EventConsumerExecutorProducer.EventConsumerExecutor;
import org.a2aproject.sdk.server.util.async.Internal;
import org.a2aproject.sdk.server.version.ServerVersionPolicy;
import org.a2aproject.sdk.server.version.VersionedOutputProjector;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.DeleteTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsResult;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.PushNotificationNotSupportedError;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskMessageUpdateEvent;
import org.a2aproject.sdk.spec.TaskNotCancelableError;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.a2aproject.sdk.util.Assert;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Central request orchestrator that coordinates transport requests with agent execution,
 * task persistence, event routing, and push notifications.
 * <p>
 * This class is the core of the A2A server runtime. It receives requests from transport
 * layers (JSON-RPC, gRPC, REST), executes user-provided {@link AgentExecutor} logic
 * asynchronously, manages event queues for response streaming, and ensures task state
 * is persisted through {@link TaskStore}.
 * </p>
 *
 * <h2>Architecture Overview</h2>
 * <pre>
 * Transport Layer (JSON-RPC/gRPC/REST)
 *     ↓ calls DefaultRequestHandler methods
 * DefaultRequestHandler (orchestrates)
 *     ↓
 * ┌─────────────┬──────────────┬─────────────────┬──────────────────┐
 * │ AgentExecutor│  TaskStore   │  QueueManager   │ PushNotification │
 * │ (user logic) │ (persistence)│ (event routing) │ (notifications)  │
 * └─────────────┴──────────────┴─────────────────┴──────────────────┘
 * </pre>
 *
 * <h2>Request Flow - Blocking Mode (onMessageSend)</h2>
 * <ol>
 *   <li>Transport calls {@link #onMessageSend(MessageSendParams, ServerCallContext)}</li>
 *   <li>Initialize {@link TaskManager} and {@link RequestContext}</li>
 *   <li>Create or tap {@link EventQueue} via {@link QueueManager}</li>
 *   <li>Execute {@link AgentExecutor#execute(RequestContext, AgentEmitter)} asynchronously in background thread pool</li>
 *   <li>Consume events from queue on Vert.x worker thread via {@link EventConsumer}</li>
 *   <li>For blocking=true: wait for agent completion and full event consumption</li>
 *   <li>Return {@link Task} or {@link Message} to transport</li>
 *   <li>Cleanup queue and agent future in background</li>
 * </ol>
 *
 * <h2>Request Flow - Streaming Mode (onMessageSendStream)</h2>
 * <ol>
 *   <li>Transport calls {@link #onMessageSendStream(MessageSendParams, ServerCallContext)}</li>
 *   <li>Initialize components (same as blocking)</li>
 *   <li>Execute {@link AgentExecutor#execute(RequestContext, AgentEmitter)} asynchronously</li>
 *   <li>Return {@link java.util.concurrent.Flow.Publisher Flow.Publisher}&lt;StreamingEventKind&gt; immediately</li>
 *   <li>Events stream to client as they arrive in the queue</li>
 *   <li>On client disconnect: continue consumption in background (fire-and-forget)</li>
 *   <li>Cleanup after streaming completes</li>
 * </ol>
 *
 * <h2>Queue Lifecycle Management</h2>
 * <ul>
 *   <li>{@link QueueManager#createOrTap(String)} creates a MainQueue (new task) or ChildQueue (resubscription)</li>
 *   <li>Agent enqueues events on background thread via {@link EventQueue#enqueueEvent(Event)}</li>
 *   <li>{@link EventConsumer} polls and processes events on Vert.x worker thread</li>
 *   <li>Queue closes automatically on final event (COMPLETED/FAILED/CANCELED)</li>
 *   <li>Cleanup waits for both agent execution AND event consumption to complete</li>
 * </ul>
 *
 * <h2>Threading Model</h2>
 * <ul>
 *   <li><b>Vert.x worker threads:</b> Execute request handler methods (onMessageSend, etc.)</li>
 *   <li><b>Agent-executor pool (@Internal):</b> Execute {@link AgentExecutor#execute(RequestContext, AgentEmitter)}</li>
 *   <li><b>Background cleanup:</b> {@link java.util.concurrent.CompletableFuture CompletableFuture} async tasks</li>
 * </ul>
 * <p>
 * <b>Important:</b> Avoid blocking operations on Vert.x worker threads - they are limited
 * and shared across all requests.
 * </p>
 *
 * <h2>Blocking vs Streaming</h2>
 * <ul>
 *   <li><b>Blocking (configuration.blocking=true):</b> Client waits for first event or final task state</li>
 *   <li><b>Streaming:</b> Client receives events as they arrive via reactive streams</li>
 *   <li>Both modes support fire-and-forget (agent continues after client disconnect)</li>
 *   <li>For CDI-managed handlers, configurable timeouts via {@code a2a.blocking.agent.timeout.seconds},
 *       {@code a2a.blocking.consumption.timeout.seconds}, and
 *       {@code a2a.blocking.reconciliation.timeout.seconds}</li>
 *   <li>For manually built handlers, configure timeouts with
 *       {@link Builder#agentCompletionTimeoutSeconds(int)},
 *       {@link Builder#consumptionCompletionTimeoutSeconds(int)}, and
 *       {@link Builder#reconciliationTimeoutSeconds(int)}.
 *       Both paths default to 30, 5, and 1 seconds, respectively.</li>
 * </ul>
 *
 * <h2>CDI Dependencies</h2>
 * This class is {@code @ApplicationScoped} and automatically injects:
 * <ul>
 *   <li>{@link AgentExecutor} - User-provided agent business logic (required)</li>
 *   <li>{@link TaskStore} - Task persistence (default: {@link org.a2aproject.sdk.server.tasks.InMemoryTaskStore})</li>
 *   <li>{@link QueueManager} - Event queue management (default: {@link org.a2aproject.sdk.server.events.InMemoryQueueManager})</li>
 *   <li>{@link PushNotificationConfigStore} - Push config storage (default: {@link org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore})</li>
 *   <li>{@link PushNotificationSender} - Push notification delivery (default: {@link org.a2aproject.sdk.server.tasks.BasePushNotificationSender})</li>
 *   <li>{@link org.a2aproject.sdk.server.config.A2AConfigProvider} - Configuration values</li>
 *   <li>{@link java.util.concurrent.Executor} (@Internal) - Background thread pool</li>
 * </ul>
 *
 * <h2>Extension Strategy</h2>
 * Users typically don't replace DefaultRequestHandler. Instead, provide custom implementations
 * of its dependencies via CDI:
 * <ul>
 *   <li>{@link AgentExecutor} (required) - Your agent business logic</li>
 *   <li>{@link TaskStore} (@Alternative @Priority) - Database persistence (see extras/task-store-database-jpa)</li>
 *   <li>{@link QueueManager} (@Alternative @Priority) - Replication support (see extras/queue-manager-replicated)</li>
 *   <li>{@link PushNotificationSender} (@Alternative @Priority) - Custom notification delivery</li>
 * </ul>
 *
 * @see RequestHandler
 * @see AgentExecutor
 * @see TaskStore
 * @see QueueManager
 * @see EventQueue
 * @see TaskManager
 */
@ApplicationScoped
public class DefaultRequestHandler implements RequestHandler {
    private static final int MAX_INTERRUPTED_ERROR_ENQUEUE_RETRIES = 1;
    private static final long ERROR_ENQUEUE_TIMEOUT_SECONDS = 5;


    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultRequestHandler.class);

    /**
     * Separate logger for thread statistics diagnostic logging.
     * This allows independent control of verbose thread pool monitoring without affecting
     * general request handler logging. Enable with: logging.level.org.a2aproject.sdk.server.diagnostics.ThreadStats=DEBUG
     */
    private static final Logger THREAD_STATS_LOGGER = LoggerFactory.getLogger("org.a2aproject.sdk.server.diagnostics.ThreadStats");

    private static final String A2A_BLOCKING_AGENT_TIMEOUT_SECONDS = "a2a.blocking.agent.timeout.seconds";
    private static final String A2A_BLOCKING_CONSUMPTION_TIMEOUT_SECONDS = "a2a.blocking.consumption.timeout.seconds";
    private static final String A2A_BLOCKING_RECONCILIATION_TIMEOUT_SECONDS = "a2a.blocking.reconciliation.timeout.seconds";
    private static final String A2A_TASK_PROPOSAL_ADMISSION_TIMEOUT_MILLIS =
            "a2a.task-proposal.admission-timeout.millis";
    private static final String A2A_TASK_PROPOSAL_RESULT_TIMEOUT_MILLIS =
            "a2a.task-proposal.result-observation-timeout.millis";
    private static final String A2A_REQUEST_CONTEXT_POPULATE_REFERRED_TASKS = "a2a.request-context.populate-referred-tasks";
    private static final String A2A_AUTHORIZATION_REQUIRED = "a2a.authorization.required";
    private static final String A2A_PUSH_NOTIFICATIONS_ENABLED = "a2a.push-notification.enabled";
    private static final String A2A_COMMITTED_EVENT_LOG_ENABLED = "a2a.committed-event-log.enabled";
    private static final String A2A_PUBLICATION_RECOVERY_ENABLED = "a2a.publication-recovery.enabled";
    private static final String A2A_PUBLICATION_RECOVERY_INTERVAL_MILLIS = "a2a.publication-recovery.interval.millis";
    private static final String A2A_PUBLICATION_RECOVERY_READ_DEADLINE_MILLIS =
            "a2a.publication-recovery.read-deadline.millis";
    private static final String A2A_PUBLICATION_RECOVERY_GAP_DEADLINE_MILLIS =
            "a2a.publication-recovery.gap-deadline.millis";
    private static final String A2A_LONG_POLL_MAX_WAIT_MILLIS = "a2a.long-poll.max-wait.millis";
    private static final String A2A_LONG_POLL_RECHECK_INTERVAL_MILLIS = "a2a.long-poll.recheck-interval.millis";
    private static final String A2A_LONG_POLL_READ_DEADLINE_MILLIS = "a2a.long-poll.read-deadline.millis";
    private static final String A2A_LONG_POLL_MAX_WAITERS = "a2a.long-poll.max-waiters";

    @Inject
    A2AConfigProvider configProvider;

    // Only used inside initConfig() (CDI lifecycle). In static create() paths this field
    // remains null and is never accessed, hence the NullAway suppression.
    @Inject
    @Any
    @SuppressWarnings("NullAway")
    @Nullable Instance<TaskAuthorizationProvider> authorizationProviderInstance;

    @Inject
    @Any
    @SuppressWarnings("NullAway")
    @Nullable Instance<AgentExecutorRouter> agentExecutorRouterInstance;

    // Only used inside initConfig() (CDI lifecycle). In static create() paths this field
    // remains null and is never accessed, hence the NullAway suppression.
    @Inject
    @Any
    @SuppressWarnings("NullAway")
    @Nullable Instance<LiveCommandAdapter> liveCommandAdapterInstance;

    // Only used inside initConfig() (CDI lifecycle). In static create() paths this field
    // remains null and is never accessed, hence the NullAway suppression.
    @Inject
    @Any
    @SuppressWarnings("NullAway")
    @Nullable Instance<LiveCommandClock> liveCommandClockInstance;

    private @Nullable TaskAuthorizationProvider authorizationProvider;

    private @Nullable AgentExecutorRouter agentExecutorRouter;

    private boolean authorizationRequired = true;

    private boolean pushNotificationsEnabled;

    /**
     * Optional publication-loss detection for task subscriptions and ordinary streaming sends; absent keeps the
     * original attach order. It is installed only by the builder or by {@code a2a.publication-recovery.enabled=true}.
     */
    private @Nullable PublicationReconciler publicationReconciler;

    /**
     * Bounded node-local replay of committed events, fed by the processor's committed-batch tap. {@code null} disables
     * replay, so a cursor observation starts from the current snapshot.
     */
    private volatile @Nullable CommittedEventLog replayLog;

    /** Gap detection for cursor observations when no {@link #publicationReconciler} was configured; created on first use. */
    private volatile @Nullable PublicationReconciler cursorReconciler;

    /**
     * Waiters of Get Task long-polls with {@code currentGeneration}, woken by the committed-batch tap and by a
     * periodic authority recheck. {@code null}, or a store without an authoritative generation, answers at once.
     */
    private volatile @Nullable LongPollWaiters longPoll;

    /**
     * Timeout in seconds to wait for agent execution to complete in blocking calls.
     * This allows slow agents (LLM-based, data processing, external APIs) sufficient time.
     * <p>
     * Property: {@code a2a.blocking.agent.timeout.seconds}<br>
     * Default: 30 seconds<br>
     * Note: Property override requires a configurable {@link A2AConfigProvider} on the classpath
     * (e.g., MicroProfileConfigProvider in reference implementations).
     */
    int agentCompletionTimeoutSeconds;

    /**
     * Timeout in seconds to wait for event consumption to complete in blocking calls.
     * This ensures all events are processed and persisted before returning to client.
     * <p>
     * Property: {@code a2a.blocking.consumption.timeout.seconds}<br>
     * Default: 5 seconds<br>
     * Note: Property override requires a configurable {@link A2AConfigProvider} on the classpath
     * (e.g., MicroProfileConfigProvider in reference implementations).
     */
    int consumptionCompletionTimeoutSeconds;

    /**
     * Timeout in seconds for TaskStore reconciliation polling in blocking calls.
     * When the in-memory event capture is empty, the aggregator polls TaskStore
     * with a bounded timeout to handle the race where MainEventBusProcessor
     * has not yet persisted the task.
     * <p>
     * Property: {@code a2a.blocking.reconciliation.timeout.seconds}<br>
     * Default: 1 second<br>
     * Note: Property override requires a configurable {@link A2AConfigProvider} on the classpath
     * (e.g., MicroProfileConfigProvider in reference implementations).
     */
    int reconciliationTimeoutSeconds;

    int proposalAdmissionTimeoutMillis = (int) ExecutorSubmissionService.DEFAULT_ADMISSION_TIMEOUT.toMillis();

    int proposalResultObservationTimeoutMillis =
            (int) ExecutorSubmissionService.DEFAULT_RESULT_OBSERVATION_TIMEOUT.toMillis();

    // Only used inside initConfig() (CDI lifecycle). In static create() paths this field
    // remains null and is never accessed, hence the NullAway suppression.
    @SuppressWarnings("NullAway")
    private @Nullable Instance<AgentExecutor> agentExecutorInstance;

    // Fields set by constructor injection cannot be final. We need a noargs constructor for
    // Jakarta compatibility, and it seems that making fields set by constructor injection
    // final, is not proxyable in all runtimes
    private @Nullable AgentExecutor agentExecutor;
    private TaskStore taskStore;
    private QueueManager queueManager;
    private PushNotificationConfigStore pushConfigStore;
    /** Verified same-transaction enrollment for combined live input; absent stores are refused. */
    private @Nullable CombinedInputEnrollment combinedInputEnrollment;
    private MainEventBusProcessor mainEventBusProcessor;
    private Supplier<RequestContext.Builder> requestContextBuilder;
    private volatile @Nullable TaskEnrollmentCoordinator enrollmentCoordinator;
    private @Nullable ProcessLocalExecutionRecovery executionRecovery;

    /**
     * Optional cluster live-command seam. Absent adapter keeps every live input request-local and preserves the
     * existing behavior unchanged; an adapter enables existing-task remote forwarding and owner-side receipt.
     */
    private volatile @Nullable LiveCommandAdapter liveCommandAdapter;
    private volatile @Nullable LiveCommandClock liveCommandClock;
    private volatile @Nullable LiveCommandLimits liveCommandLimits;
    private final Object liveCommandLock = new Object();
    private volatile @Nullable LiveCommandEndpoint liveCommandEndpoint;

    private static LiveExecutorRegistry newLiveExecutorRegistry(@Nullable ExecutionClaimAuthority authority,
            MainEventBusProcessor processor) {
        return newLiveExecutorRegistry(authority, processor, null);
    }

    private static LiveExecutorRegistry newLiveExecutorRegistry(@Nullable ExecutionClaimAuthority authority,
            MainEventBusProcessor processor, @Nullable LiveCommandAdapter commandAdapter) {
        return authority == null || !authority.liveCohortEnabled()
                ? new LiveExecutorRegistry()
                : new LiveExecutorRegistry(LiveExecutorRegistry.authorityFor(authority, processor,
                        LiveExecutorRegistry.MANAGED_LEASE_DURATION,
                        commandAdapter == null ? null : commandAdapter::mintClaimOwner),
                        new LiveExecutorRegistry.Limits(64, 1_048_576),
                        Runnable::run, LiveExecutorRegistry.RenewalScheduler.MANAGED);
    }

    private static @Nullable ProcessLocalExecutionRecovery createExecutionRecovery(TaskStore taskStore,
            @Nullable ExecutionClaimAuthority authority, MainEventBusProcessor processor) {
        // Expired-owner recovery is independent of live admission: a store can manage already-recorded
        // eligible expired owners while durable LIVE admission stays disabled.
        if (authority == null || !authority.expiredOwnerRecoveryEnabled()
                || !(taskStore instanceof AtomicTaskStore)) {
            return null;
        }
        return new ProcessLocalExecutionRecovery(authority, processor);
    }

    private @Nullable ExecutionClaimAuthority enabledExecutionClaimAuthority() {
        ExecutionClaimAuthority authority = executionClaimAuthority;
        if (authority == null || !authority.liveCohortEnabled()) {
            return null;
        }
        enableExecutionRecovery();
        return authority;
    }

    private synchronized @Nullable ProcessLocalExecutionRecovery enableExecutionRecovery() {
        if (executionRecovery == null) {
            executionRecovery = createExecutionRecovery(taskStore, executionClaimAuthority, mainEventBusProcessor);
        }
        return executionRecovery;
    }

    /** Test-visible scanner lifecycle state: the expired-owner scanner boots with the handler and stops on close. */
    public boolean isExecutionRecoveryActive() {
        ProcessLocalExecutionRecovery recovery = executionRecovery;
        return recovery != null && !recovery.isStopped();
    }

    private @Nullable ExecutionClaim acquireOrdinaryClaim(@Nullable ExecutionClaimAuthority authority, String taskId) {
        if (authority == null) {
            return null;
        }
        return authority.acquireExecutionClaim(taskId, "ordinary-" + java.util.UUID.randomUUID(),
                ExecutionClaim.Mode.ORDINARY, java.time.Duration.ofMinutes(10), mainEventBusProcessor, null, null)
                .orElseThrow(UnsupportedOperationError::new);
    }

    private void releaseClaimAfterDrain(EventQueue queue, ExecutionClaim claim) {
        try {
            if (queue.awaitDrained(30, SECONDS) && executionClaimAuthority != null) {
                executionClaimAuthority.compareAndReleaseExecutionClaim(claim);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeSetupFailureChild(@Nullable EventQueue child, Throwable failure) {
        if (child != null) {
            runCleanupPreservingFailure(failure, () -> child.close(true));
        }
    }

    private static void runCleanupPreservingFailure(Throwable failure, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException | Error cleanupFailure) {
            if (cleanupFailure != failure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
    }

    private boolean awaitQueueDrain(EventQueue queue) {
        try {
            return queue.awaitDrained(30, SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private final ConcurrentMap<String, CompletableFuture<Void>> runningAgents = new ConcurrentHashMap<>();
    private volatile java.util.function.Consumer<String> requestFinalizerBarrier = ignored -> { };
    private LiveExecutorRegistry liveExecutorRegistry;
    private @Nullable ExecutionClaimAuthority executionClaimAuthority;

    /**
     * Per-task lock registry serializing {@link #onCancelTask} check-then-act sequences.
     * <p>
     * The cancel path reads the task, checks it is not already in a terminal state, and
     * then invokes the agent executor to enqueue the CANCELED event. Without a lock, two
     * concurrent cancels (or a cancel racing a concurrent completion) could both observe
     * the pre-transition state and both act on it. Entries are retained for the
     * lifetime of the JVM; the registry is bounded by the number of distinct tasks that
     * have ever been canceled, in the same way the in-memory task store is unbounded.
     */
    private final ConcurrentMap<String, Object> cancelLocks = new ConcurrentHashMap<>();


    private Executor executor;
    private Executor eventConsumerExecutor;

    /**
     * No-args constructor for CDI proxy creation.
     * CDI requires a non-private constructor to create proxies for @ApplicationScoped beans.
     * All fields are initialized by the @Inject constructor during actual bean creation.
     */
    @SuppressWarnings("NullAway")
    protected DefaultRequestHandler() {
        // For CDI proxy creation
        this.agentExecutorInstance = null;
        this.agentExecutor = null;
        this.taskStore = null;
        this.queueManager = null;
        this.pushConfigStore = null;
        this.mainEventBusProcessor = null;
        this.requestContextBuilder = null;
        this.executor = null;
        this.eventConsumerExecutor = null;
        this.executionClaimAuthority = null;
        this.liveExecutorRegistry = new LiveExecutorRegistry();
        this.executionRecovery = null;
    }

    /**
     * Constructor used by CDI to create the request handler. Its signature may change between
     * releases; application code should use {@link #builder()} to configure and create a handler.
     */
    @Inject
    public DefaultRequestHandler(@Any Instance<AgentExecutor> agentExecutorInstance, TaskStore taskStore,
                                 QueueManager queueManager, PushNotificationConfigStore pushConfigStore,
                                 MainEventBusProcessor mainEventBusProcessor,
                                 @Internal Executor executor,
                                 @EventConsumerExecutor Executor eventConsumerExecutor,
                                 @Any Instance<CombinedInputEnrollment> combinedEnrollmentInstance) {
        this.agentExecutorInstance = agentExecutorInstance;
        this.agentExecutor = null;
        this.taskStore = taskStore;
        this.executionClaimAuthority = taskStore instanceof ExecutionClaimAuthority authority ? authority : null;
        this.liveExecutorRegistry = newLiveExecutorRegistry(this.executionClaimAuthority, mainEventBusProcessor);
        this.queueManager = queueManager;
        this.pushConfigStore = pushConfigStore;
        this.combinedInputEnrollment = CdiUtils.getIfResolvable(combinedEnrollmentInstance);
        this.mainEventBusProcessor = mainEventBusProcessor;
        this.executionRecovery = createExecutionRecovery(taskStore, this.executionClaimAuthority,
                mainEventBusProcessor);
        this.executor = executor;
        this.eventConsumerExecutor = eventConsumerExecutor;
        this.requestContextBuilder = () -> new SimpleRequestContextBuilder(taskStore, false, null);
        this.mainEventBusProcessor.start();
    }

    /**
     * Observes the task authority topology of this handler (store, queue manager and webhook wiring) for plain
     * Java wiring without CDI. Call {@link TaskAuthorityConfiguration#requireVersion11()} or wrap the registration
     * resolver with {@link TaskAuthorityConfiguration#validating} before serving or advertising 1.1. A passing check is
     * configuration validation only, not evidence that a cluster profile was verified.
     */
    public TaskAuthorityConfiguration taskAuthorityConfiguration() {
        return TaskAuthorityConfiguration.of(taskStore, queueManager, mainEventBusProcessor::webhookDispatchTopology);
    }

    /**
     * Constructor used by the {@link Builder} and tests.
     * The builder always supplies a concrete executor, so no CDI resolution is needed.
     */
    DefaultRequestHandler(AgentExecutor agentExecutor, TaskStore taskStore,
                           QueueManager queueManager, PushNotificationConfigStore pushConfigStore,
                           MainEventBusProcessor mainEventBusProcessor,
                           Executor executor,
                           Executor eventConsumerExecutor) {
        this.agentExecutorInstance = null;
        this.agentExecutor = agentExecutor;
        this.taskStore = taskStore;
        this.executionClaimAuthority = taskStore instanceof ExecutionClaimAuthority authority ? authority : null;
        this.liveExecutorRegistry = newLiveExecutorRegistry(this.executionClaimAuthority, mainEventBusProcessor);
        this.queueManager = queueManager;
        this.pushConfigStore = pushConfigStore;
        this.mainEventBusProcessor = mainEventBusProcessor;
        this.executionRecovery = createExecutionRecovery(taskStore, this.executionClaimAuthority,
                mainEventBusProcessor);
        this.executor = executor;
        this.eventConsumerExecutor = eventConsumerExecutor;
        this.requestContextBuilder = () -> new SimpleRequestContextBuilder(taskStore, false, null);
        this.mainEventBusProcessor.start();
    }

    @SuppressWarnings("NullAway.Init")
    @PostConstruct
    void initConfig() {
        agentCompletionTimeoutSeconds = Integer.parseInt(
                configProvider.getValue(A2A_BLOCKING_AGENT_TIMEOUT_SECONDS));
        consumptionCompletionTimeoutSeconds = Integer.parseInt(
                configProvider.getValue(A2A_BLOCKING_CONSUMPTION_TIMEOUT_SECONDS));
        reconciliationTimeoutSeconds = Integer.parseInt(
                configProvider.getValue(A2A_BLOCKING_RECONCILIATION_TIMEOUT_SECONDS));
        proposalAdmissionTimeoutMillis = Integer.parseInt(
                configProvider.getValue(A2A_TASK_PROPOSAL_ADMISSION_TIMEOUT_MILLIS));
        proposalResultObservationTimeoutMillis = Integer.parseInt(
                configProvider.getValue(A2A_TASK_PROPOSAL_RESULT_TIMEOUT_MILLIS));
        requirePositiveProposalTimeout(proposalAdmissionTimeoutMillis, A2A_TASK_PROPOSAL_ADMISSION_TIMEOUT_MILLIS);
        requirePositiveProposalTimeout(proposalResultObservationTimeoutMillis, A2A_TASK_PROPOSAL_RESULT_TIMEOUT_MILLIS);
        authorizationProvider = CdiUtils.getIfResolvable(authorizationProviderInstance);
        agentExecutorRouter = CdiUtils.getIfResolvable(agentExecutorRouterInstance);
        installLiveCommandSupport(CdiUtils.getIfResolvable(liveCommandAdapterInstance),
                resolveLiveCommandClock(), null);
        if (agentExecutor == null && agentExecutorInstance != null) {
            agentExecutor = CdiUtils.resolveDefault(agentExecutorInstance);
        }
        pushNotificationsEnabled = Boolean.parseBoolean(
                configProvider.getValue(A2A_PUSH_NOTIFICATIONS_ENABLED));

        boolean populateReferredTasks = Boolean.parseBoolean(
                configProvider.getValue(A2A_REQUEST_CONTEXT_POPULATE_REFERRED_TASKS));
        this.authorizationRequired = Boolean.parseBoolean(
                configProvider.getValue(A2A_AUTHORIZATION_REQUIRED));
        this.requestContextBuilder = () -> new SimpleRequestContextBuilder(taskStore, populateReferredTasks, authorizationProvider);
        installReplayLog(committedEventLogEnabled() ? new CommittedEventLog() : null);
        installLongPoll(taskStore instanceof AtomicTaskStore
                ? LongPollWaiters.forTaskStore(taskStore, longPollLimits()) : null);
        if (publicationReconciler == null && publicationRecoveryEnabled()) {
            if (taskStore instanceof AtomicTaskStore) {
                publicationReconciler = PublicationReconciler.forTaskStore(taskStore, publicationRecoveryLimits(),
                        replayLog);
            } else {
                LOGGER.warn("{}=true has no effect: the task store {} is not an AtomicTaskStore, so it has no "
                        + "authoritative generation to compare. Lost publications are NOT detected on this handler.",
                        A2A_PUBLICATION_RECOVERY_ENABLED, taskStore.getClass().getName());
            }
        }
    }

    /**
     * Publication recovery is opt-in: an absent key is disabled, and only {@code true} or {@code false} are accepted
     * so that a misspelled value cannot silently leave a safety feature off.
     */
    private boolean publicationRecoveryEnabled() {
        Optional<String> value = configProvider.getOptionalValue(A2A_PUBLICATION_RECOVERY_ENABLED);
        if (value == null || value.isEmpty()) {
            return false;
        }
        String text = value.get().trim();
        if (text.equalsIgnoreCase("true")) {
            return true;
        }
        if (text.equalsIgnoreCase("false")) {
            return false;
        }
        throw new IllegalArgumentException(A2A_PUBLICATION_RECOVERY_ENABLED + " must be true or false, not '"
                + value.get() + "'");
    }

    /** Replay is on unless {@code a2a.committed-event-log.enabled} is {@code false}; any other value is rejected. */
    private boolean committedEventLogEnabled() {
        Optional<String> value = configProvider.getOptionalValue(A2A_COMMITTED_EVENT_LOG_ENABLED);
        if (value == null || value.isEmpty()) {
            return true;
        }
        String text = value.get().trim();
        if (text.equalsIgnoreCase("true")) {
            return true;
        }
        if (text.equalsIgnoreCase("false")) {
            return false;
        }
        throw new IllegalArgumentException(A2A_COMMITTED_EVENT_LOG_ENABLED + " must be true or false, not '"
                + value.get() + "'");
    }

    @Nullable PublicationReconciler publicationReconciler() {
        return publicationReconciler;
    }

    /** Defaults are {@link LongPollWaiters.Limits#DEFAULTS}; the optional properties only change the SDK-policy bounds. */
    private LongPollWaiters.Limits longPollLimits() {
        LongPollWaiters.Limits defaults = LongPollWaiters.Limits.DEFAULTS;
        Optional<String> maxWaiters = configProvider.getOptionalValue(A2A_LONG_POLL_MAX_WAITERS);
        return new LongPollWaiters.Limits(
                optionalMillis(A2A_LONG_POLL_MAX_WAIT_MILLIS, defaults.maxWait()),
                optionalMillis(A2A_LONG_POLL_RECHECK_INTERVAL_MILLIS, defaults.recheckInterval()),
                optionalMillis(A2A_LONG_POLL_READ_DEADLINE_MILLIS, defaults.authorityReadDeadline()),
                maxWaiters != null && maxWaiters.isPresent() ? Integer.parseInt(maxWaiters.get()) : defaults.maxWaiters());
    }

    /** Defaults are the reconciler's own; the optional properties only shorten or lengthen the SDK-policy bounds. */
    PublicationReconciler.Limits publicationRecoveryLimits() {
        PublicationReconciler.Limits defaults = PublicationReconciler.Limits.DEFAULTS;
        return new PublicationReconciler.Limits(
                optionalMillis(A2A_PUBLICATION_RECOVERY_INTERVAL_MILLIS, defaults.reconciliationInterval()),
                optionalMillis(A2A_PUBLICATION_RECOVERY_READ_DEADLINE_MILLIS, defaults.authorityReadDeadline()),
                optionalMillis(A2A_PUBLICATION_RECOVERY_GAP_DEADLINE_MILLIS, defaults.reorderGapDeadline()),
                defaults.maxBufferedEvents(), defaults.maxBufferedBytes());
    }

    private java.time.Duration optionalMillis(String name, java.time.Duration fallback) {
        Optional<String> value = configProvider.getOptionalValue(name);
        return value != null && value.isPresent() ? java.time.Duration.ofMillis(Long.parseLong(value.get())) : fallback;
    }

    /**
     * Shuts down this handler's process-local lifecycle (managed renewal, expired-owner scanner, publication
     * reconcilers and replay log). Also the CDI {@code @PreDestroy} hook; plain-Java wiring must call it.
     */
    @PreDestroy
    public void closePublicationReconciler() {
        liveExecutorRegistry.close();
        if (executionRecovery != null) {
            executionRecovery.close();
        }
        PublicationReconciler reconciler = publicationReconciler;
        if (reconciler != null) {
            reconciler.close();
        }
        // Replay goes off first, under the lock that creates the private reconciler, so a cursor subscription racing
        // this shutdown cannot create a reconciler that nothing would close.
        CommittedEventLog log;
        synchronized (this) {
            log = replayLog;
            replayLog = null;
            PublicationReconciler own = cursorReconciler;
            cursorReconciler = null;
            if (own != null) {
                own.close();
            }
        }
        if (log != null) {
            mainEventBusProcessor.removeCommittedBatchListener(log);
            log.clear();
        }
        installLongPoll(null);
    }

    /**
     * Feeds {@code waiters} from the committed-batch tap of this handler's event bus and takes ownership of it:
     * a registry installed earlier is detached and closed, and this one is closed by {@link #closePublicationReconciler}.
     * {@code null}, or a handler without an event bus processor, leaves long-poll off.
     */
    private synchronized void installLongPoll(@Nullable LongPollWaiters waiters) {
        LongPollWaiters previous = longPoll;
        if (previous != null) {
            if (mainEventBusProcessor != null) {
                mainEventBusProcessor.removeCommittedBatchListener(previous);
            }
            previous.close();
        }
        if (waiters == null || mainEventBusProcessor == null) {
            longPoll = null;
            if (waiters != null) {
                waiters.close();
            }
            return;
        }
        longPoll = waiters;
        mainEventBusProcessor.addCommittedBatchListener(waiters);
    }

    /**
     * Feeds {@code log} from the committed-batch tap of this handler's event bus; {@code null}, or a handler
     * without an event bus processor, leaves replay off. A log installed earlier is detached first.
     */
    private synchronized void installReplayLog(@Nullable CommittedEventLog log) {
        CommittedEventLog previous = replayLog;
        if (previous != null && mainEventBusProcessor != null) {
            mainEventBusProcessor.removeCommittedBatchListener(previous);
        }
        if (log == null || mainEventBusProcessor == null) {
            replayLog = null;
            bindReplayLog(publicationReconciler, previous, null);
            bindReplayLog(cursorReconciler, previous, null);
            return;
        }
        replayLog = log;
        mainEventBusProcessor.addCommittedBatchListener(log);
        bindReplayLog(publicationReconciler, previous, log);
        bindReplayLog(cursorReconciler, previous, log);
    }

    /** Sets the reconciler's log unless the caller gave it one of its own, which this handler never overwrites. */
    private static void bindReplayLog(@Nullable PublicationReconciler reconciler, @Nullable CommittedEventLog previous,
            @Nullable CommittedEventLog log) {
        if (reconciler == null) {
            return;
        }
        CommittedEventLog current = reconciler.committedEventLog();
        if (current == null || current == previous) {
            reconciler.committedEventLog(log);
        }
    }

    /**
     * The reconciler whose gate a cursor observation attaches through: the configured one, else a private one created
     * on first use with the {@code a2a.publication-recovery.*} bounds when this handler is CDI-configured, and the
     * reconciler defaults otherwise. It is idle, holding no thread, until an observation attaches. Note that it applies
     * gap and stranded-watermark detection to cursor observations only, even where recovery is not enabled for plain
     * subscriptions. A store without an authoritative generation has none, so its cursors start from the current
     * snapshot.
     */
    private @Nullable PublicationReconciler observationReconciler() {
        PublicationReconciler configured = publicationReconciler;
        if (configured != null) {
            return configured;
        }
        if (replayLog == null || !(taskStore instanceof AtomicTaskStore)) {
            return null;
        }
        PublicationReconciler own = cursorReconciler;
        if (own == null) {
            synchronized (this) {
                own = cursorReconciler;
                if (own == null) {
                    if (replayLog == null) {
                        return null;
                    }
                    own = PublicationReconciler.forTaskStore(taskStore,
                            configProvider != null ? publicationRecoveryLimits() : PublicationReconciler.Limits.DEFAULTS,
                            replayLog);
                    cursorReconciler = own;
                }
            }
        }
        return own;
    }


    public static Builder builder() {
        return new Builder();
    }

    @SuppressWarnings("NullAway.Init")
    public static class Builder {
        private AgentExecutor agentExecutor;
        private TaskStore taskStore;
        private QueueManager queueManager;
        private @Nullable PushNotificationConfigStore pushConfigStore;
        private @Nullable CombinedInputEnrollment combinedInputEnrollment;
        private MainEventBusProcessor mainEventBusProcessor;
        private Executor executor;
        private Executor eventConsumerExecutor;
        private @Nullable TaskAuthorizationProvider authorizationProvider;
        private @Nullable AgentExecutorRouter agentExecutorRouter;
        private boolean authorizationRequired = true;
        private boolean populateReferredTasks;
        private boolean pushNotificationsEnabled = true;
        private @Nullable PublicationReconciler publicationReconciler;
        private @Nullable LiveCommandAdapter liveCommandAdapter;
        private @Nullable LiveCommandClock liveCommandClock;
        private @Nullable LiveCommandLimits liveCommandLimits;
        private @Nullable CommittedEventLog committedEventLog = new CommittedEventLog();
        private boolean longPollConfigured;
        private @Nullable LongPollWaiters longPoll;
        private int agentCompletionTimeoutSeconds = 30;
        private int consumptionCompletionTimeoutSeconds = 5;
        private int reconciliationTimeoutSeconds = 1;
        private int proposalAdmissionTimeoutMillis =
                (int) ExecutorSubmissionService.DEFAULT_ADMISSION_TIMEOUT.toMillis();
        private int proposalResultObservationTimeoutMillis =
                (int) ExecutorSubmissionService.DEFAULT_RESULT_OBSERVATION_TIMEOUT.toMillis();

        public Builder agentExecutor(AgentExecutor agentExecutor) {
            this.agentExecutor = agentExecutor;
            return this;
        }

        public Builder taskStore(TaskStore taskStore) {
            this.taskStore = taskStore;
            return this;
        }

        public Builder queueManager(QueueManager queueManager) {
            this.queueManager = queueManager;
            return this;
        }

        public Builder pushConfigStore(@Nullable PushNotificationConfigStore pushConfigStore) {
            this.pushConfigStore = pushConfigStore;
            return this;
        }

        /** Supplies the verified shared-transaction enrollment for combined live input, if any. */
        public Builder combinedInputEnrollment(@Nullable CombinedInputEnrollment combinedInputEnrollment) {
            this.combinedInputEnrollment = combinedInputEnrollment;
            return this;
        }

        public Builder mainEventBusProcessor(MainEventBusProcessor mainEventBusProcessor) {
            this.mainEventBusProcessor = mainEventBusProcessor;
            return this;
        }

        public Builder executor(Executor executor) {
            this.executor = executor;
            return this;
        }

        public Builder eventConsumerExecutor(Executor eventConsumerExecutor) {
            this.eventConsumerExecutor = eventConsumerExecutor;
            return this;
        }

        /**
         * Sets how long a blocking call waits for agent execution. Defaults to 30 seconds.
         *
         * @param seconds timeout in seconds; zero skips waiting
         * @return this builder for chaining
         * @throws IllegalArgumentException if the timeout is negative
         */
        public Builder agentCompletionTimeoutSeconds(int seconds) {
            if (seconds < 0) {
                throw new IllegalArgumentException("Agent completion timeout must not be negative");
            }
            this.agentCompletionTimeoutSeconds = seconds;
            return this;
        }

        /**
         * Sets how long a blocking call waits for event consumption. Defaults to 5 seconds.
         *
         * @param seconds timeout in seconds; zero skips waiting
         * @return this builder for chaining
         * @throws IllegalArgumentException if the timeout is negative
         */
        public Builder consumptionCompletionTimeoutSeconds(int seconds) {
            if (seconds < 0) {
                throw new IllegalArgumentException("Consumption completion timeout must not be negative");
            }
            this.consumptionCompletionTimeoutSeconds = seconds;
            return this;
        }

        /**
         * Sets how long TaskStore reconciliation polls in blocking calls. Defaults to 1 second.
         *
         * @param seconds timeout in seconds; zero disables reconciliation polling
         * @return this builder for chaining
         * @throws IllegalArgumentException if the timeout is negative
         */
        public Builder reconciliationTimeoutSeconds(int seconds) {
            if (seconds < 0) {
                throw new IllegalArgumentException("Reconciliation timeout must not be negative");
            }
            this.reconciliationTimeoutSeconds = seconds;
            return this;
        }

        /** Sets how long proposal submission waits for local queue admission. */
        public Builder proposalAdmissionTimeoutMillis(int millis) {
            if (millis <= 0) {
                throw new IllegalArgumentException("Proposal admission timeout must be positive");
            }
            proposalAdmissionTimeoutMillis = millis;
            return this;
        }

        /** Sets how long the returned stage waits for the correlated proposal result. */
        public Builder proposalResultObservationTimeoutMillis(int millis) {
            if (millis <= 0) {
                throw new IllegalArgumentException("Proposal result observation timeout must be positive");
            }
            proposalResultObservationTimeoutMillis = millis;
            return this;
        }

        public Builder authorizationProvider(@Nullable TaskAuthorizationProvider authorizationProvider) {
            this.authorizationProvider = authorizationProvider;
            return this;
        }

        /**
         * Sets the optional {@link AgentExecutorRouter} for tenant-based executor resolution.
         *
         * @param agentExecutorRouter the router, may be {@code null}
         * @return this builder for method chaining
         */
        public Builder agentExecutorRouter(@Nullable AgentExecutorRouter agentExecutorRouter) {
            this.agentExecutorRouter = agentExecutorRouter;
            return this;
        }

        public Builder authorizationRequired(boolean authorizationRequired) {
            this.authorizationRequired = authorizationRequired;
            return this;
        }

        public Builder populateReferredTasks(boolean populateReferredTasks) {
            this.populateReferredTasks = populateReferredTasks;
            return this;
        }

        /**
         * Sets whether push notifications are enabled via the agent card capabilities.
         * When false, push notification configs embedded in sendMessage requests are ignored.
         *
         * @param pushNotificationsEnabled true if the agent supports push notifications
         * @return this builder for chaining
         */
        public Builder pushNotificationsEnabled(boolean pushNotificationsEnabled) {
            this.pushNotificationsEnabled = pushNotificationsEnabled;
            return this;
        }

        /**
         * Enables bounded detection of lost publications for task subscriptions and ordinary streaming sends
         * ({@code onMessageSendStream} and message-bearing {@code onSendInputStream}). A subscription or streaming send
         * then registers its delivery sink before reading the authoritative generation, and a stranded or gapped
         * observation is closed through its existing stream failure path. A streaming send is given no snapshot, so a
         * concurrent commit that its starting generation covers closes that stream the same way (call GetTask), also
         * when that commit is distributed only after the stream started. The
         * caller owns and closes the reconciler. Disabled by default.
         *
         * @param publicationReconciler the reconciler, may be {@code null}
         * @return this builder for chaining
         */
        public Builder publicationReconciler(@Nullable PublicationReconciler publicationReconciler) {
            this.publicationReconciler = publicationReconciler;
            return this;
        }

        /**
         * Sets the optional cluster live-command adapter for existing-task remote forwarding and owner-side
         * receipt. Absent (the default) keeps every live input request-local and preserves the existing
         * behavior unchanged.
         *
         * @param liveCommandAdapter the adapter, may be {@code null}
         */
        public Builder liveCommandAdapter(@Nullable LiveCommandAdapter liveCommandAdapter) {
            this.liveCommandAdapter = liveCommandAdapter;
            return this;
        }

        /**
         * Sets the clock used for live-command expiry and synchronization health; the default is the
         * system UTC clock with the proposed initial uncertainty bound of 1 s.
         *
         * @param liveCommandClock the clock, may be {@code null} for the default
         */
        public Builder liveCommandClock(@Nullable LiveCommandClock liveCommandClock) {
            this.liveCommandClock = liveCommandClock;
            return this;
        }

        /**
         * Sets the finite, validated limits of the live-command lane; the default is
         * {@link LiveCommandLimits#DEFAULTS}.
         *
         * @param liveCommandLimits the limits, may be {@code null} for the default
         */
        public Builder liveCommandLimits(@Nullable LiveCommandLimits liveCommandLimits) {
            this.liveCommandLimits = liveCommandLimits;
            return this;
        }

        /**
         * Sets the node-local log that lets a cursor observation replay the events after its cursor. The handler
         * registers it with the processor's committed-batch tap and removes it when it is destroyed. The default log
         * has the {@linkplain CommittedEventLog.Limits#DEFAULTS default bounds}; {@code null} disables replay, so a
         * cursor observation starts from the current snapshot.
         *
         * @param committedEventLog the log, may be {@code null}
         * @return this builder for chaining
         */
        public Builder committedEventLog(@Nullable CommittedEventLog committedEventLog) {
            this.committedEventLog = committedEventLog;
            return this;
        }

        /**
         * Sets the registry that lets Get Task with {@code currentGeneration} wait for a newer generation. The handler
         * registers it with the processor's committed-batch tap and closes it when it is destroyed. The default, used
         * for a store with an authoritative generation, has the {@linkplain LongPollWaiters.Limits#DEFAULTS default
         * bounds}; {@code null} disables long-poll, so the current state is returned at once.
         *
         * @param longPoll the registry, may be {@code null}
         * @return this builder for chaining
         */
        public Builder longPoll(@Nullable LongPollWaiters longPoll) {
            this.longPoll = longPoll;
            this.longPollConfigured = true;
            return this;
        }

        @SuppressWarnings("NullAway") // pushConfigStore is intentionally @Nullable
        public DefaultRequestHandler build() {
            Assert.checkNotNullParam("agentExecutor", agentExecutor);
            Assert.checkNotNullParam("taskStore", taskStore);
            Assert.checkNotNullParam("queueManager", queueManager);
            Assert.checkNotNullParam("mainEventBusProcessor", mainEventBusProcessor);
            Assert.checkNotNullParam("executor", executor);
            Assert.checkNotNullParam("eventConsumerExecutor", eventConsumerExecutor);
            DefaultRequestHandler handler =
                    new DefaultRequestHandler(agentExecutor, taskStore, queueManager, pushConfigStore,
                            mainEventBusProcessor, executor, eventConsumerExecutor);
            handler.agentCompletionTimeoutSeconds = agentCompletionTimeoutSeconds;
            handler.consumptionCompletionTimeoutSeconds = consumptionCompletionTimeoutSeconds;
            handler.reconciliationTimeoutSeconds = reconciliationTimeoutSeconds;
            handler.proposalAdmissionTimeoutMillis = proposalAdmissionTimeoutMillis;
            handler.proposalResultObservationTimeoutMillis = proposalResultObservationTimeoutMillis;
            handler.authorizationProvider = authorizationProvider;
            handler.agentExecutorRouter = agentExecutorRouter;
            handler.authorizationRequired = authorizationRequired;
            handler.pushNotificationsEnabled = pushNotificationsEnabled;
            handler.combinedInputEnrollment = combinedInputEnrollment;
            handler.publicationReconciler = publicationReconciler;
            handler.installLiveCommandSupport(liveCommandAdapter, liveCommandClock, liveCommandLimits);
            handler.installReplayLog(committedEventLog);
            handler.installLongPoll(longPollConfigured ? longPoll : taskStore instanceof AtomicTaskStore
                    ? LongPollWaiters.forTaskStore(taskStore, LongPollWaiters.Limits.DEFAULTS) : null);
            handler.requestContextBuilder =
                    () -> new SimpleRequestContextBuilder(taskStore, populateReferredTasks, authorizationProvider);
            return handler;
        }
    }

    @Override
    public Task onGetTask(TaskQueryParams params, ServerCallContext context) throws A2AError {
        validateRequiredId(context, "id", params.id());
        LOGGER.debug("onGetTask {}", params.id());
        Long currentGeneration = params.currentGeneration();
        LongPollWaiters waiters = longPoll;
        Task task;
        if (currentGeneration == null || waiters == null || !(taskStore instanceof AtomicTaskStore)) {
            // Unset, disabled, or a store with no authoritative generation to wait on: answer with the current state.
            task = readTaskForGet(params.id(), context, false);
        } else {
            // Every leg of the long poll (check, recheck after registration, each wake) re-reads and re-authorizes.
            task = waiters.poll(params.id(), currentGeneration, () -> readTaskForGet(params.id(), context, true),
                    context);
        }
        task = TaskReadProjection.project(task, params.historyLength(), params.timelineLength());
        LOGGER.debug("Task found {}", task);
        return task;
    }

    @Override
    public LiveRequestExchange onOpenLiveExchange(ServerCallContext context) {
        if (!context.getVersionPolicy().supportsPhase2Output()) {
            throw new UnsupportedOperationError();
        }
        return new DefaultLiveExchange(context);
    }

    /**
     * Authorizes and reads one task for Get Task; the long-poll legs read the authoritative snapshot so that the
     * generation they compare is the one the periodic recheck sees.
     */
    private Task readTaskForGet(String taskId, ServerCallContext context, boolean authoritative) throws A2AError {
        enforceRead(context, taskId, TaskOperation.GET_TASK);
        Task task = authoritative ? TaskManager.readAuthoritativeTask(taskStore, taskId) : taskStore.get(taskId);
        if (task == null) {
            LOGGER.debug("No task found for {}. Throwing TaskNotFoundError", taskId);
            throw new TaskNotFoundError();
        }
        return task;
    }

    private static final String LIST_TASKS_SCOPE_ID = "";

    private void enforceRead(ServerCallContext context, String taskId, TaskOperation operation) throws A2AError {
        if (authorizationProvider == null) {
            if (authorizationRequired) {
                throw new TaskNotFoundError();
            }
            return;
        }
        if (!authorizationProvider.checkRead(context, taskId, operation)) {
            throw new TaskNotFoundError();
        }
    }

    private void enforceWrite(ServerCallContext context, String taskId, TaskOperation operation) throws A2AError {
        if (authorizationProvider == null) {
            if (authorizationRequired) {
                throw new TaskNotFoundError();
            }
            return;
        }
        if (!authorizationProvider.checkWrite(context, taskId, operation)) {
            throw new TaskNotFoundError();
        }
    }

    private void enforceCreate(ServerCallContext context, TaskOperation operation) throws A2AError {
        if (authorizationProvider == null) {
            if (authorizationRequired) {
                throw new TaskNotFoundError();
            }
            return;
        }
        if (!authorizationProvider.checkCreate(context, operation)) {
            throw new TaskNotFoundError();
        }
    }

    /**
     * The version of the request that creates a webhook: a missing or blank {@code A2A-Version} defaults to 0.3 like
     * everywhere else; a call without any {@link ServerCallContext} has no request metadata and stays absent.
     */
    private static @Nullable String deliveryRequestVersion(@Nullable ServerCallContext context) {
        return context == null ? null : ServerVersionPolicy.resolveVersion(context.getRequestedProtocolVersion());
    }

    private void recordOwnershipIfNeeded(ServerCallContext context, @Nullable String taskId,
            TaskOperation operation) throws A2AError {
        if (authorizationProvider != null && taskId != null && !authorizationProvider.isTaskRecorded(taskId)) {
            authorizationProvider.recordOwnership(context, taskId, operation);
        }
    }

    private @Nullable String extractTaskId(Object event) {
        if (event instanceof Task task) {
            return task.id();
        } else if (event instanceof TaskStatusUpdateEvent e) {
            return e.taskId();
        } else if (event instanceof TaskArtifactUpdateEvent e) {
            return e.taskId();
        } else if (event instanceof Message m) {
            return m.taskId();
        }
        return null;
    }

    @Override
    public ListTasksResult onListTasks(ListTasksParams params, ServerCallContext context) throws A2AError {
        enforceRead(context, LIST_TASKS_SCOPE_ID, TaskOperation.LIST_TASKS);
        LOGGER.debug("onListTasks with contextId={}, status={}, pageSize={}, pageToken={}, statusTimestampAfter={}",
                params.contextId(), params.status(), params.pageSize(), params.pageToken(), params.statusTimestampAfter());

        // Validate statusTimestampAfter timestamp if provided
        if (params.statusTimestampAfter() != null) {
            // Check if timestamp is in the future (optional validation per spec)
            Instant now = Instant.now();
            if (params.statusTimestampAfter().isAfter(now)) {
                Map<String, Object> errorData = new HashMap<>();
                errorData.put("parameter", "statusTimestampAfter");
                errorData.put("reason", "Timestamp cannot be in the future");
                throw new InvalidParamsError(null, "Invalid params", errorData);
            }
            // Check that timestamp is not negative
            long millis = params.statusTimestampAfter().toEpochMilli();
            if (millis < 0L) {
                Map<String, Object> errorData = new HashMap<>();
                errorData.put("parameter", "statusTimestampAfter");
                errorData.put("reason", "Must be a non-negative timestamp value, got: " + millis);
                throw new InvalidParamsError(null, "Invalid params", errorData);
            }
        }

        TaskAuthorizationProvider configuredAuthorizationProvider = authorizationProvider;
        ListTasksResult result = configuredAuthorizationProvider == null
                ? taskStore.list(params, context)
                : taskStore.listAuthorized(params, context, configuredAuthorizationProvider);
        if (configuredAuthorizationProvider != null) {
            List<Task> authorizedTasks = result.tasks().stream()
                    .filter(task -> configuredAuthorizationProvider.checkRead(
                            context, task.id(), TaskOperation.LIST_TASKS))
                    .toList();
            if (authorizedTasks.size() != result.tasks().size()) {
                LOGGER.error("TaskStore.listAuthorized returned tasks denied by the authorization provider");
                // The handler cannot reconstruct an exact authorized total or a correct continuation
                // token after an override has violated the pre-pagination authorization contract.
                throw new TaskStoreException("TaskStore.listAuthorized returned unauthorized tasks");
            }
        }
        LOGGER.debug("Found {} tasks (total: {})", result.pageSize(), result.totalSize());
        return result;
    }

    @Override
    public Task onCancelTask(CancelTaskParams params, ServerCallContext context) throws A2AError {
        validateRequiredId(context, "id", params.id());
        enforceWrite(context, params.id(), TaskOperation.CANCEL_TASK);
        // Serialize check-then-act per task so two concurrent cancels (or a cancel racing
        // a concurrent completion) cannot both act on the pre-transition state.
        Object cancelLock = cancelLocks.computeIfAbsent(params.id(), k -> new Object());
        synchronized (cancelLock) {
            try {
                return doCancelTask(params, context);
            } finally {
                // After doCancelTask returns (successfully or via TaskNotCancelableError),
                // the task is in a terminal state, so no future cancel can succeed — the
                // state-machine guard rejects it even without the lock. Drop the entry to
                // avoid unbounded growth of the map. The 2-arg remove keeps a concurrently
                // created newer lock entry (for a future, already-terminal task) intact.
                cancelLocks.remove(params.id(), cancelLock);
            }
        }
    }

    private Task doCancelTask(CancelTaskParams params, ServerCallContext context) throws A2AError {
        TaskSnapshot invocationSnapshot = taskStore instanceof AtomicTaskStore atomicStore
                ? atomicStore.readSnapshot(params.id()) : null;
        if (taskStore instanceof AtomicTaskStore && invocationSnapshot == null) {
            throw new TaskNotFoundError();
        }
        Task task = invocationSnapshot == null ? taskStore.get(params.id()) : invocationSnapshot.task();
        if (task == null) {
            throw new TaskNotFoundError();
        }

        // Atomic canonical state follows T02's UNSPECIFIED terminal assessment. Legacy stores
        // retain the protocol enum's prior behavior for this state.
        boolean unspecifiedIsTerminal = taskStore instanceof AtomicTaskStore
                && task.status().state() == TaskState.TASK_STATE_UNSPECIFIED;
        if (task.status().state().isFinal() || unspecifiedIsTerminal) {
            throw new TaskNotCancelableError(
                    "Task cannot be canceled - current state: " + task.status().state());
        }

        TaskManager taskManager = new TaskManager(
                task.id(),
                task.contextId(),
                taskStore,
                null);

        ResultAggregator resultAggregator = new ResultAggregator(taskManager, null, executor, eventConsumerExecutor,
                        SECONDS.toNanos(reconciliationTimeoutSeconds));

        // Call agentExecutor.cancel() to enqueue the CANCELED event
        RequestContext cancelRequestContext = requestContextBuilder.get()
                .setTaskId(task.id())
                .setContextId(task.contextId())
                .setTenant(params.tenant())
                .setTask(invocationSnapshot == null ? task : invocationSnapshot.task())
                .setTaskSnapshot(invocationSnapshot)
                .setServerCallContext(context)
                .build();
        AgentExecutor resolvedExecutor = resolveAgentExecutor(cancelRequestContext.getTenant());
        ExecutionProposalContext proposalContext = createExecutionProposalContext(cancelRequestContext, null);
        EventQueue queue = queueManager.createOrTap(task.id());
        @Nullable EventConsumer consumer = null;

        try {
            EventConsumer activeConsumer = new EventConsumer(queue, eventConsumerExecutor);
            consumer = activeConsumer;
            AgentEmitter emitter = new AgentEmitter(cancelRequestContext, queue, proposalContext);
            // Call agentExecutor.cancel() with error handling. AgentExecutor is user-provided.
            try {
                resolvedExecutor.cancel(cancelRequestContext, emitter);
            } catch (TaskNotCancelableError e) {
                LOGGER.info("Task {} is not cancelable, agent threw: {}", task.id(), e.getMessage());
                emitter.fail(e);
            } catch (A2AError e) {
                LOGGER.warn("Agent cancellation threw A2AError for task {}: {} - {}",
                        task.id(), e.getClass().getSimpleName(), e.getMessage(), e);
                emitter.fail(e);
            } catch (Exception e) {
                LOGGER.error("Agent cancellation threw unexpected exception for task {}", task.id(), e);
                emitter.fail(new InternalError("Agent cancellation failed: " + e.getMessage()));
            }

            cancelRunningAgent(task.id());

            // Cancellation ignores progress and returns from the matching terminal or
            // AUTH_REQUIRED committed event. It does not wait for the task's longer-lived stream.
            ResultAggregator.EventTypeAndInterrupt etai =
                    resultAggregator.consumeUntilFinalOrAuthRequired(
                            activeConsumer, consumptionCompletionTimeoutSeconds, SECONDS);
            Task responseTask;
            if (etai.committedSnapshot() != null) {
                responseTask = etai.committedSnapshot().task();
            } else if (etai.eventType() instanceof Task taskResult) {
                responseTask = taskResult;
            } else {
                throw new InternalError("Agent did not return valid response for cancel");
            }

            if (responseTask.status().state() != TaskState.TASK_STATE_CANCELED) {
                throw new TaskNotCancelableError(
                        "Task cannot be canceled - current state: " + responseTask.status().state());
            }
            return responseTask;
        } finally {
            // This is the cancellation request's child only; unrelated task subscribers stay open.
            if (consumer != null) {
                consumer.close();
            } else {
                queue.close();
            }
        }
    }

    @Override
    @SuppressWarnings("NullAway")
    public EventKind onMessageSend(MessageSendParams rawParams, ServerCallContext context) throws A2AError {
        return sendOrdinary(rawParams, List.of(), context);
    }

    @Override
    public EventKind onSendInput(SendInputParams params, ServerCallContext context) throws A2AError {
        if (params.message() == null) {
            return commitArtifactOnlyInput(params, context);
        }
        return sendOrdinary(MessageSendParams.builder().message(params.message())
                .configuration(params.configuration()).metadata(params.metadata()).tenant(params.tenant()).build(),
                params.artifactUpdates(), context);
    }

    @Override
    public Flow.Publisher<StreamingEventKind> onSendInputStream(SendInputParams params, ServerCallContext context)
            throws A2AError {
        if (params.message() == null) {
            EventKind committed = commitArtifactOnlyInput(params, context);
            return subscriber -> {
                subscriber.onSubscribe(new Flow.Subscription() {
                    private boolean done;

                    @Override
                    public void request(long n) {
                        if (!done && n > 0) {
                            done = true;
                            subscriber.onNext((StreamingEventKind) committed);
                            subscriber.onComplete();
                        }
                    }

                    @Override
                    public void cancel() {
                        done = true;
                    }
                });
            };
        }
        return sendOrdinaryStream(MessageSendParams.builder().message(params.message())
                .configuration(params.configuration()).metadata(params.metadata()).tenant(params.tenant()).build(),
                params.artifactUpdates(), context);
    }

    @SuppressWarnings("NullAway")
    private EventKind sendOrdinary(MessageSendParams rawParams, List<TaskArtifactUpdateEvent> artifactUpdates,
            ServerCallContext context) throws A2AError {
        MessageSendParams params = normalizeBlankIds(rawParams);
        validateEmbeddedPushConfig(params, context);
        LOGGER.debug("onMessageSend - task: {}; context {}", params.message().taskId(), params.message().contextId());
        String msgTaskId = params.message().taskId();
        if (msgTaskId != null) {
            enforceWrite(context, msgTaskId, TaskOperation.MESSAGE_SEND);
        } else {
            enforceCreate(context, TaskOperation.MESSAGE_SEND);
        }

        ExecutionClaimAuthority claimAuthority = enabledExecutionClaimAuthority();
        ExecutionClaim executionClaim = null;
        if (msgTaskId != null && claimAuthority != null) {
            // Authorization and existing task/context validation complete before arbitration.
            authorizeTaskAccess(params, context);
            executionClaim = acquireOrdinaryClaim(claimAuthority, msgTaskId);
        }

        // Build MessageSendSetup which creates RequestContext with real taskId (auto-generated if needed).
        // For a new task, setup allocates the ID and retains input locally without mutating storage.
        MessageSendSetup mss;
        try {
            mss = initMessageSend(params, artifactUpdates, context, executionClaim);
        } catch (RuntimeException | Error failure) {
            if (executionClaim != null && claimAuthority != null) {
                claimAuthority.compareAndReleaseExecutionClaim(executionClaim);
            }
            throw failure;
        }

        // Use the taskId from RequestContext for queue management (no temp ID needed!)
        // RequestContext.build() guarantees taskId is non-null via checkOrGenerateTaskId()
        String queueTaskId = java.util.Objects.requireNonNull(
                mss.requestContext.getTaskId(), "TaskId must be non-null after RequestContext.build()");
        if (executionClaim == null) {
            executionClaim = acquireOrdinaryClaim(claimAuthority, queueTaskId);
        }
        LOGGER.debug("Queue taskId: {}", queueTaskId);

        boolean agentStarted = false;
        EventQueue queue;
        ResultAggregator resultAggregator;
        EventConsumer consumer;
        boolean blocking;
        AtomicReference<CompletableFuture<Void>> requestTracking = new AtomicReference<>();
        AtomicReference<@Nullable EventQueue> createdQueue = new AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<@NonNull String> taskId = new java.util.concurrent.atomic.AtomicReference<>(queueTaskId);
        try {
            if (mss.task() == null && mss.opening() == null) {
                mainEventBusProcessor.registerInitialMessage(queueTaskId, params.message());
            }
            // Create queue with real taskId (no tempId parameter needed)
            queue = queueManager.createOrTap(queueTaskId);
            createdQueue.set(queue);
            retainOpening(queue, mss);

            // Store push notification config SYNCHRONOUSLY for new tasks before agent starts (mirrors streaming logic)
            // This ensures config is available when MainEventBusProcessor sends push notifications,
            // including for an agent that finishes before its first event is consumed here
            // For existing tasks, config is stored in initMessageSend()
            if (mss.task() == null && shouldAddPushInfo(params)) {
                LOGGER.debug("Storing push notification config for new task {} EARLY (original taskId from params: {})",
                        queueTaskId, params.message().taskId());
                String version = context != null ? context.getRequestedProtocolVersion() : null;
                pushConfigStore.setInfo(TaskPushNotificationConfig.builder(params.configuration().taskPushNotificationConfig())
                        .taskId(queueTaskId).build(), version);
            }

            resultAggregator = new ResultAggregator(mss.taskManager, null, executor, eventConsumerExecutor,
                            SECONDS.toNanos(reconciliationTimeoutSeconds));

            // Default to blocking per A2A spec (returnImmediately defaults to false, meaning wait for completion)
            boolean returnImmediately = params.configuration() != null && Boolean.TRUE.equals(params.configuration().returnImmediately());
            blocking = !returnImmediately;

            // Log return behavior from client request
            if (params.configuration() != null && params.configuration().returnImmediately() != null) {
                LOGGER.debug("DefaultRequestHandler: Client requested returnImmediately={}, using blocking={} for task {}",
                    params.configuration().returnImmediately(), blocking, taskId.get());
            } else if (params.configuration() != null) {
                LOGGER.debug("DefaultRequestHandler: Client sent configuration but returnImmediately=null, using default blocking={} for task {}", blocking, taskId.get());
            } else {
                LOGGER.debug("DefaultRequestHandler: Client sent no configuration, using default blocking={} for task {}", blocking, taskId.get());
            }
            LOGGER.debug("DefaultRequestHandler: Final blocking decision: {} for task {}", blocking, taskId.get());

            // Create consumer BEFORE starting agent - callback is registered inside registerAndExecuteAgentAsync
            consumer = new EventConsumer(queue, eventConsumerExecutor);

            registerAndExecuteAgentAsync(queueTaskId, mss.requestContext, queue,
                    consumer.createAgentRunnableDoneCallback(), executionClaim, requestTracking);
            agentStarted = true;
        } catch (RuntimeException | Error failure) {
            if (!agentStarted) {
                if (executionClaim == null) {
                    runCleanupPreservingFailure(failure,
                            () -> mainEventBusProcessor.clearInitialMessageAfterEvents(queueTaskId));
                } else {
                    closeSetupFailureChild(createdQueue.get(), failure);
                    if (claimAuthority != null) {
                        ExecutionClaim failedClaim = executionClaim;
                        runCleanupPreservingFailure(failure,
                                () -> claimAuthority.compareAndReleaseExecutionClaim(failedClaim));
                    }
                }
            }
            throw failure;
        }

        boolean interruptedOrNonBlocking = false;

        ResultAggregator.EventTypeAndInterrupt etai = null;
        EventKind kind = null;  // Declare outside try block so it's in scope for return
        try {

            // Get agent future before consuming (for blocking calls to wait for agent completion)
            CompletableFuture<Void> agentFuture = executionClaim == null
                    ? runningAgents.get(queueTaskId) : requestTracking.get();
            etai = resultAggregator.consumeAndBreakOnInterrupt(consumer, blocking);

            if (etai == null) {
                LOGGER.debug("No result, throwing InternalError");
                throw new InternalError("No result");
            }
            interruptedOrNonBlocking = etai.interrupted();
            LOGGER.debug("DefaultRequestHandler: interruptedOrNonBlocking={} (blocking={}, eventType={})",
                interruptedOrNonBlocking, blocking, kind != null ? kind.getClass().getSimpleName() : null);

            // For blocking calls that were interrupted (returned on first event),
            // wait for agent execution and event processing BEFORE returning to client.
            // This ensures the returned Task has all artifacts and current state.
            // We do this HERE (not in ResultAggregator) to avoid blocking Vert.x worker threads
            // during the consumption loop itself.
            kind = etai.eventType();

            // No ID switching needed - agent uses context.getTaskId() which is the same as queue key

            // Atomic stores enroll new-task webhooks at materialization (before the task mutation);
            // legacy stores have no opening input, so enrollment keeps its original post-creation timing.
            if (mss.task() == null && mss.opening() == null && kind instanceof Task createdTask
                    && shouldAddPushInfo(params)) {
                String version = deliveryRequestVersion(context);
                pushConfigStore.setInfo(TaskPushNotificationConfig.builder(params.configuration().taskPushNotificationConfig())
                        .taskId(createdTask.id()).build(), version);
            }

            // Check if task requires immediate return (AUTH_REQUIRED)
            // AUTH_REQUIRED expects the client to receive it immediately and handle it out-of-band,
            // while the agent continues executing in the background
            boolean requiresImmediateReturn = kind instanceof Task task &&
                    task.status().state() == org.a2aproject.sdk.spec.TaskState.TASK_STATE_AUTH_REQUIRED;
            if (requiresImmediateReturn) {
                LOGGER.debug("DefaultRequestHandler: Task {} in AUTH_REQUIRED state, skipping fire-and-forget handling",
                        taskId.get());
            }

            if (blocking && interruptedOrNonBlocking && !requiresImmediateReturn) {
                // For blocking calls: ensure all consumed events are persisted to TaskStore before returning
                // Order of operations is critical to avoid circular dependency and race conditions:
                // 1. Wait for agent to finish enqueueing events (or timeout)
                // 2. Close the queue to signal consumption can complete
                // 3. Wait for consumption to finish processing events
                // 4. Wait for MainEventBusProcessor to finish the events the agent enqueued (skipped if the agent timed out)
                // 5. Fetch current task state from TaskStore (includes all consumed & persisted events)
                LOGGER.debug("DefaultRequestHandler: Entering blocking fire-and-forget handling for task {}", taskId.get());

                try {
                    // Step 1: Wait for agent to finish (with configurable timeout)
                    boolean agentCompleted = true;
                    if (agentFuture != null) {
                        try {
                            agentFuture.get(agentCompletionTimeoutSeconds, SECONDS);
                            LOGGER.debug("DefaultRequestHandler: Step 1 - Agent completed for task {}", taskId.get());
                        } catch (java.util.concurrent.TimeoutException e) {
                            // Agent still running after timeout - that's fine, events already being processed
                            agentCompleted = false;
                            LOGGER.debug("DefaultRequestHandler: Step 1 - Agent still running for task {} after {}s timeout",
                                taskId.get(), agentCompletionTimeoutSeconds);
                        }
                    }

                    // Step 2: Close the queue to signal consumption can complete
                    // For fire-and-forget tasks, there's no final event, so we need to close the queue
                    // This allows EventConsumer.consumeAll() to exit
                    queue.close(false, false);  // graceful close, don't notify parent yet
                    LOGGER.debug("DefaultRequestHandler: Step 2 - Closed queue for task {} to allow consumption completion", taskId.get());

                    // Step 3: Wait for consumption to complete (now that queue is closed)
                    if (etai.consumptionFuture() != null) {
                        etai.consumptionFuture().get(consumptionCompletionTimeoutSeconds, SECONDS);
                        LOGGER.debug("DefaultRequestHandler: Step 3 - Consumption completed for task {}", taskId.get());
                        Throwable lateError = etai.error().get();
                        if (lateError != null) {
                            Utils.rethrow(lateError);
                        }
                    }

                    // Step 4: Wait until the queue has nothing left in flight
                    // Completing the consumption (Step 3) only proves the consumer saw the events
                    // that had already been distributed to it. The last event the agent enqueued -
                    // for example the INPUT_REQUIRED status that ended the turn - may still be
                    // sitting in MainEventBusProcessor, which persists it *after* the consumer is
                    // done. Reading the TaskStore at that point returns the state from before that
                    // event (SUBMITTED or WORKING instead of INPUT_REQUIRED) with no error raised.
                    // Terminal states are not affected because the awaitingFinalEvent machinery
                    // keeps the consumer waiting for the final event; interrupted states
                    // (INPUT_REQUIRED, AUTH_REQUIRED) and artifact-only tails are.
                    //
                    // If the agent is still running after the Step 1 timeout, it can keep enqueueing
                    // events, so the queue may never drain while we wait. Those events are persisted
                    // asynchronously and are not part of the task returned here, so skip the wait
                    // instead of adding up to consumptionCompletionTimeoutSeconds to the response.
                    if (!agentCompleted) {
                        LOGGER.debug("DefaultRequestHandler: Step 4 - Skipped for task {}; agent is still running",
                            taskId.get());
                    } else if (!queue.awaitDrained(consumptionCompletionTimeoutSeconds, SECONDS)) {
                        LOGGER.warn("DefaultRequestHandler: Step 4 - Queue for task {} still has events in flight "
                            + "after {}s; the returned task may not include the latest event",
                            taskId.get(), consumptionCompletionTimeoutSeconds);
                    } else {
                        LOGGER.debug("DefaultRequestHandler: Step 4 - Queue drained for task {}", taskId.get());
                    }

                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    String msg = String.format("Error waiting for task %s completion", taskId.get());
                    LOGGER.warn(msg, e);
                    throw new InternalError(msg);
                } catch (java.util.concurrent.ExecutionException e) {
                    String msg = String.format("Error during task %s execution", taskId.get());
                    LOGGER.warn(msg, e.getCause());
                    throw new InternalError(msg);
                } catch (TimeoutException e) {
                    // Timeout from consumption future.get() - different from finalization timeout
                    String msg = String.format("Timeout waiting for task %s consumption", taskId.get());
                    LOGGER.warn(msg, e);
                    throw new InternalError(msg);
                }

                // Step 5: Fetch the current task state from TaskStore
                // All events consumed in Step 3 are guaranteed persisted (MainEventBusProcessor
                // ordering: persist → distribute → consume). This returns the persisted state
                // including all consumed events and artifacts.
                String nonNullTaskId = Objects.requireNonNull(taskId.get(), "taskId cannot be null");
                Task updatedTask = taskStore.get(nonNullTaskId);
                if (updatedTask != null) {
                    kind = updatedTask;
                    LOGGER.debug("DefaultRequestHandler: Step 5 - Fetched current task for {} with state {} and {} artifacts",
                        taskId.get(), updatedTask.status().state(),
                        updatedTask.artifacts().size());
                } else {
                    LOGGER.warn("DefaultRequestHandler: Step 5 - Task {} not found in TaskStore!", taskId.get());
                }
            }
            String finalTaskId = Objects.requireNonNull(taskId.get(), "taskId cannot be null");
            if (kind instanceof Task taskResult && !finalTaskId.equals(taskResult.id())) {
                throw new InternalError("Task ID mismatch in agent response");
            }
        } finally {
            requestFinalizerBarrier.accept(queueTaskId);
            // For non-blocking calls: close ChildQueue IMMEDIATELY to free EventConsumer thread
            // CRITICAL: Must use immediate=true to clear the local queue, otherwise EventConsumer
            // continues polling until queue drains naturally, holding executor thread.
            // Immediate close clears pending events and triggers EventQueueClosedException on next poll.
            // Events continue flowing through MainQueue → MainEventBus → TaskStore.
            if (!blocking && etai != null && etai.interrupted()) {
                LOGGER.debug("DefaultRequestHandler: Non-blocking call in finally - closing ChildQueue IMMEDIATELY for task {} to free EventConsumer", taskId.get());
                queue.close(true);  // immediate=true: clear queue and free EventConsumer
            }

            // Remove agent from map immediately to prevent accumulation
            CompletableFuture<Void> agentFuture = requestTracking.get();
            if (executionClaim == null) {
                agentFuture = runningAgents.remove(queueTaskId);
            } else if (agentFuture != null) {
                runningAgents.remove(queueTaskId, agentFuture);
            }
            String cleanupTaskId = Objects.requireNonNull(taskId.get(), "taskId cannot be null");
            LOGGER.debug("Removed agent for task {} from runningAgents in finally block, size after: {}", cleanupTaskId, runningAgents.size());

            // Cleanup as background task to avoid blocking Vert.x threads
            // Pass the consumption future to ensure cleanup waits for background consumption to complete
            cleanupProducer(agentFuture, etai != null ? etai.consumptionFuture() : null, cleanupTaskId, queue, false)
                    .whenComplete((res, err) -> {
                        if (err != null) {
                            LOGGER.error("Error during async cleanup for task {}", taskId.get(), err);
                        }
                    });
        }

        if (kind instanceof Task task) {
            Integer historyLength = params.configuration() != null ? params.configuration().historyLength() : null;
            Integer timelineLength = params.configuration() != null ? params.configuration().timelineLength() : null;
            kind = TaskReadProjection.project(task, historyLength, timelineLength);
        }

        recordOwnershipIfNeeded(context, extractTaskId(kind), TaskOperation.MESSAGE_SEND);

        LOGGER.debug("Returning: {}", kind);
        return kind;
    }

    @Override
    @SuppressWarnings("NullAway")
    public Flow.Publisher<StreamingEventKind> onMessageSendStream(
            MessageSendParams rawParams, ServerCallContext context) throws A2AError {
        return sendOrdinaryStream(rawParams, List.of(), context);
    }

    @SuppressWarnings("NullAway")
    private Flow.Publisher<StreamingEventKind> sendOrdinaryStream(MessageSendParams rawParams,
            List<TaskArtifactUpdateEvent> artifactUpdates, ServerCallContext context) throws A2AError {
        MessageSendParams params = normalizeBlankIds(rawParams);
        validateEmbeddedPushConfig(params, context);
        LOGGER.debug("onMessageSendStream START - task: {}; context: {}; runningAgents: {}",
                params.message().taskId(), params.message().contextId(), runningAgents.size());
        String msgTaskId = params.message().taskId();
        if (msgTaskId != null) {
            enforceWrite(context, msgTaskId, TaskOperation.MESSAGE_SEND_STREAM);
        } else {
            enforceCreate(context, TaskOperation.MESSAGE_SEND_STREAM);
        }

        ExecutionClaimAuthority claimAuthority = enabledExecutionClaimAuthority();
        ExecutionClaim executionClaim = null;
        if (msgTaskId != null && claimAuthority != null) {
            authorizeTaskAccess(params, context);
            executionClaim = acquireOrdinaryClaim(claimAuthority, msgTaskId);
        }

        MessageSendSetup mss;
        try {
            mss = initMessageSend(params, artifactUpdates, context, executionClaim);
        } catch (RuntimeException | Error failure) {
            if (executionClaim != null && claimAuthority != null) {
                claimAuthority.compareAndReleaseExecutionClaim(executionClaim);
            }
            throw failure;
        }

        // Use the taskId from RequestContext for queue management (no temp ID needed!)
        // RequestContext.build() guarantees taskId is non-null via checkOrGenerateTaskId()
        String queueTaskId = java.util.Objects.requireNonNull(
                mss.requestContext.getTaskId(), "TaskId must be non-null after RequestContext.build()");
        if (executionClaim == null) {
            executionClaim = acquireOrdinaryClaim(claimAuthority, queueTaskId);
        }
        final AtomicReference<@NonNull String> taskId = new AtomicReference<>(queueTaskId);

        // Capture the opening view before the executor can advance the task. Legacy stores create
        // this Task through the registration below. Atomic stores commit the opening input and
        // first output together, so the opening view is used only for older-version streams.
        OpeningTaskInput opening = mss.opening();
        Task initialTask = mss.task() != null ? mss.task() : Task.builder()
                .id(queueTaskId)
                .contextId(mss.requestContext.getContextId())
                .status(opening == null ? new TaskStatus(TaskState.TASK_STATE_SUBMITTED)
                        : new TaskStatus(TaskState.TASK_STATE_SUBMITTED, null, opening.input().receivedAt()))
                .history(List.of(opening == null ? params.message()
                        : Message.builder(params.message()).taskId(queueTaskId).contextId(mss.requestContext.getContextId()).build()))
                .build();

        boolean agentStarted = false;
        EventQueue queue;
        ResultAggregator resultAggregator;
        EventConsumer consumer;
        AtomicReference<CompletableFuture<Void>> requestTracking = new AtomicReference<>();
        AtomicReference<@Nullable EventQueue> createdQueue = new AtomicReference<>();
        PublicationReconciler.@Nullable Attachment recovery = null;
        try {
            if (mss.task() == null && mss.opening() == null) {
                mainEventBusProcessor.registerInitialMessage(queueTaskId, params.message());
                mainEventBusProcessor.registerInitialTask(queueTaskId, initialTask);
            }
            // Create queue with real taskId (no tempId parameter needed)
            queue = queueManager.createOrTap(queueTaskId);
            createdQueue.set(queue);
            retainOpening(queue, mss);
            recovery = observeSendStream(queue, mss, queueTaskId);
            LOGGER.debug("Created/tapped queue for task {}: {}", taskId.get(), queue);

            // Record ownership synchronously for new tasks before agent starts
            if (mss.task() == null) {
                recordOwnershipIfNeeded(context, queueTaskId, TaskOperation.MESSAGE_SEND_STREAM);
            }

            // Store push notification config SYNCHRONOUSLY for new tasks before agent starts
            // This ensures config is available when MainEventBusProcessor sends push notifications
            // For existing tasks, config is stored in initMessageSend()
            if (mss.task() == null && opening == null && shouldAddPushInfo(params)) {
                // Satisfy Nullaway
                Objects.requireNonNull(taskId.get(), "taskId was null");
                LOGGER.debug("Storing push notification config for new streaming task {} EARLY (original taskId from params: {})",
                        taskId.get(), params.message().taskId());
                String version = deliveryRequestVersion(context);
                pushConfigStore.setInfo(TaskPushNotificationConfig.builder(params.configuration().taskPushNotificationConfig())
                        .taskId(taskId.get()).build(), version);
            }

            resultAggregator = new ResultAggregator(mss.taskManager, null, executor, eventConsumerExecutor,
                            SECONDS.toNanos(reconciliationTimeoutSeconds));

            // Create consumer BEFORE starting agent - callback is registered inside registerAndExecuteAgentAsync
            consumer = new EventConsumer(queue, eventConsumerExecutor);

            registerAndExecuteAgentAsync(queueTaskId, mss.requestContext, queue,
                    consumer.createAgentRunnableDoneCallback(), executionClaim, requestTracking);
            agentStarted = true;
        } catch (RuntimeException | Error failure) {
            if (!agentStarted) {
                if (executionClaim == null) {
                    runCleanupPreservingFailure(failure,
                            () -> mainEventBusProcessor.clearInitialMessageAfterEvents(queueTaskId));
                    if (recovery != null) {
                        closeSetupFailureChild(createdQueue.get(), failure);
                        runCleanupPreservingFailure(failure, recovery::detach);
                    }
                } else {
                    closeSetupFailureChild(createdQueue.get(), failure);
                    if (recovery != null) {
                        runCleanupPreservingFailure(failure, recovery::detach);
                    }
                    if (claimAuthority != null) {
                        ExecutionClaim failedClaim = executionClaim;
                        runCleanupPreservingFailure(failure,
                                () -> claimAuthority.compareAndReleaseExecutionClaim(failedClaim));
                    }
                }
            }
            throw failure;
        }

        final PublicationReconciler.@Nullable Attachment streamRecovery = recovery;

        // Store cancel callback in context for closeHandler to access
        // When client disconnects, closeHandler can call this to stop EventConsumer polling loop
        context.setEventConsumerCancelCallback(consumer::cancel);

        try {
            Flow.Publisher<EventQueueItem> results = resultAggregator.consumeAndEmit(consumer);

            // First process the items then convert to Event
            Flow.Publisher<EventQueueItem> processed =
                    processor(createTubeConfig(), results, ((errorConsumer, item) -> {
                Event event = item.getEvent();
                if (event instanceof Task createdTask) {
                    // Verify task ID matches (should always match now - agent uses context.getTaskId())
                    String currentId = Objects.requireNonNull(taskId.get(), "taskId cannot be null");
                    if (!currentId.equals(createdTask.id())) {
                        errorConsumer.accept(new InternalError("Task ID mismatch: expected " + currentId +
                                " but got " + createdTask.id()));
                    }
                }
                return true;
            }));

            // Then convert EventQueueItem -> Event
            Flow.Publisher<EventQueueItem> selected = suppressCoveredProposalEvents(processed, context);
            Flow.Publisher<Event> eventPublisher = convertingProcessor(selected,
                    item -> proposalSummaryOrEvent(item, context));

            if (!context.getVersionPolicy().supportsPhase2Output()) {
                eventPublisher = prependTaskBeforeFirstUpdate(eventPublisher, initialTask, context.getVersionPolicy());
            }

            Flow.Publisher<StreamingEventKind> finalPublisher = convertingProcessor(eventPublisher, event -> (StreamingEventKind) event);

            // Wrap publisher to detect client disconnect and immediately close ChildQueue
            // This prevents ChildQueue backpressure from blocking MainEventBusProcessor
            return subscriber -> {
                String currentTaskId = taskId.get();
                LOGGER.debug("Creating subscription wrapper for task {}", currentTaskId);
                finalPublisher.subscribe(new Flow.Subscriber<StreamingEventKind>() {
                    private Flow.@Nullable Subscription subscription;

                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        LOGGER.debug("onSubscribe called for task {}", taskId.get());
                        this.subscription = subscription;
                        // Wrap subscription to detect cancellation
                        subscriber.onSubscribe(new Flow.Subscription() {
                            @Override
                            public void request(long n) {
                                LOGGER.debug("Subscription.request({}) for task {}", n, taskId.get());
                                subscription.request(n);
                            }

                            @Override
                            public void cancel() {
                                LOGGER.debug("Client cancelled subscription for task {}, closing ChildQueue immediately", taskId.get());
                                // Close ChildQueue immediately to prevent backpressure
                                // (clears queue and releases semaphore permits)
                                queue.close(true);  // immediate=true
                                subscription.cancel();
                            }
                        });
                    }

                    @Override
                    public void onNext(StreamingEventKind item) {
                        LOGGER.debug("onNext: {} for task {}", item.getClass().getSimpleName(), taskId.get());
                        if (item instanceof Task task) {
                            Integer historyLength = params.configuration() != null ? params.configuration().historyLength() : null;
                            Integer timelineLength = params.configuration() != null ? params.configuration().timelineLength() : null;
                            item = TaskReadProjection.project(task, historyLength, timelineLength);
                        }
                        subscriber.onNext(item);
                    }

                    @Override
                    public void onError(Throwable throwable) {
                        LOGGER.error("onError for task {}", taskId.get(), throwable);
                        if (streamRecovery != null) {
                            // A failed consumer does not close its child queue; release the observation with it so
                            // a stream that has ended is not reconciled.
                            streamRecovery.detach();
                        }
                        subscriber.onError(throwable);
                    }

                    @Override
                    public void onComplete() {
                        LOGGER.debug("onComplete for task {}", taskId.get());
                        try {
                            subscriber.onComplete();
                        } catch (IllegalStateException e) {
                            // Client already disconnected and response closed - this is expected
                            // for streaming responses where client disconnect closes ChildQueue.
                            // Log and ignore.
                            if (e.getMessage() != null && e.getMessage().contains("Response has already been written")) {
                                LOGGER.debug("Client disconnected before onComplete, response already closed for task {}", taskId.get());
                            } else {
                                throw e;
                            }
                        }
                    }
                });
            };
        } catch (RuntimeException | Error failure) {
            if (recovery != null) {
                recovery.detach();
            }
            throw failure;
        } finally {
            String finalizerTaskId = taskId.get();
            if (finalizerTaskId != null) {
                requestFinalizerBarrier.accept(finalizerTaskId);
            }
            // Needed to satisfy Nullaway
            String idOfTask = taskId.get();
            if (idOfTask != null) {
                LOGGER.debug("onMessageSendStream FINALLY - task: {}; runningAgents: {}",
                        idOfTask, runningAgents.size());

                // Remove agent from map immediately to prevent accumulation
                CompletableFuture<Void> agentFuture = requestTracking.get();
                if (executionClaim == null) {
                    agentFuture = runningAgents.remove(idOfTask);
                } else if (agentFuture != null) {
                    runningAgents.remove(idOfTask, agentFuture);
                }
                LOGGER.debug("Removed agent for task {} from runningAgents in finally block, size after: {}", taskId.get(), runningAgents.size());

                cleanupProducer(agentFuture, null, idOfTask, queue, true)
                        .whenComplete((res, err) -> {
                            if (err != null) {
                                LOGGER.error("Error during async cleanup for streaming task {}", taskId.get(), err);
                            }
                        });
            }
        }
    }

    /**
     * Per A2A Protocol Spec 3.1.2 (Send Streaming Message):
     * "If the agent returns a Task, the stream MUST begin with the Task object."
     * <p>
     * An agent may begin with a status or artifact update (e.g. {@link AgentEmitter#startWork()}); the
     * client would then receive an update of a Task it was never sent. This emits {@code initialTask}
     * before such a first event. A first Task or Message passes unchanged.
     * </p>
     * <p>
     * <p>{@code initialTask} is fixed before the agent runs. At relay time the store may already
     * hold later updates, whose status and artifacts would appear in both the Task and the deltas.
     * </p>
     *
     * @param source the stream's events
     * @param initialTask the Task to emit before a first status or artifact update
     * @param policy the legacy view that determines which updates can appear on the stream
     * @return the events, with {@code initialTask} before a first status or artifact update
     */
    private static Flow.Publisher<Event> prependTaskBeforeFirstUpdate(Flow.Publisher<Event> source,
            Task initialTask, ServerVersionPolicy policy) {
        return ZeroPublisher.create(createTubeConfig(), tube -> {
            source.subscribe(new Flow.Subscriber<Event>() {
                private boolean firstEventSeen = false;

                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(Event event) {
                    if (event instanceof StreamingEventKind streamingEvent
                            && VersionedOutputProjector.projectEvent(streamingEvent, policy) == null) {
                        return;
                    }
                    if (!firstEventSeen) {
                        firstEventSeen = true;
                        if (event instanceof TaskStatusUpdateEvent || event instanceof TaskArtifactUpdateEvent) {
                            tube.send(initialTask);
                        }
                    }
                    tube.send(event);
                }

                @Override
                public void onError(Throwable throwable) {
                    tube.fail(throwable);
                }

                @Override
                public void onComplete() {
                    tube.complete();
                }
            });
        });
    }

    @Override
    public TaskPushNotificationConfig onCreateTaskPushNotificationConfig(
            TaskPushNotificationConfig params, ServerCallContext context) throws A2AError {
        validateRequiredId(context, "taskId", params.taskId());
        if (pushConfigStore == null || !pushNotificationsEnabled) {
            throw new UnsupportedOperationError();
        }
        if (params.taskId() == null) {
            throw new InvalidParamsError("taskId is required");
        }
        enforceWrite(context, params.taskId(), TaskOperation.CREATE_TASK_PUSH_NOTIFICATION_CONFIG);
        Task task = taskStore.get(params.taskId());
        if (task == null) {
            throw new TaskNotFoundError();
        }

        WebhookDeliveryVersion.validateExplicit(params.protocolVersion());
        String version = deliveryRequestVersion(context);
        TaskPushNotificationConfig result = pushConfigStore.setInfo(params, version);
        return result;
    }

    @Override
    public TaskPushNotificationConfig onGetTaskPushNotificationConfig(
            GetTaskPushNotificationConfigParams params, ServerCallContext context) throws A2AError {
        validateRequiredId(context, "taskId", params.taskId());
        if (pushConfigStore == null) {
            throw new UnsupportedOperationError();
        }
        enforceRead(context, params.taskId(), TaskOperation.GET_TASK_PUSH_NOTIFICATION_CONFIG);
        Task task = taskStore.get(params.taskId());
        if (task == null) {
            throw new TaskNotFoundError();
        }

        ListTaskPushNotificationConfigsResult listTaskPushNotificationConfigsResult = pushConfigStore.getInfo(new ListTaskPushNotificationConfigsParams(params.taskId()));
        if (listTaskPushNotificationConfigsResult == null || listTaskPushNotificationConfigsResult.isEmpty()) {
            throw new TaskNotFoundError("No push notification config found", null);
        }

        String requestedConfigId = params.id();
        String configId = requestedConfigId == null || requestedConfigId.isEmpty()
            ? params.taskId()
            : requestedConfigId;
        return getTaskPushNotificationConfig(listTaskPushNotificationConfigsResult, configId);
    }

    private TaskPushNotificationConfig getTaskPushNotificationConfig(ListTaskPushNotificationConfigsResult notificationConfigList,
            String configId) {
        for (TaskPushNotificationConfig notificationConfig : notificationConfigList.configs()) {
            if (configId.equals(notificationConfig.id())) {
                return notificationConfig;
            }
        }
        throw new TaskNotFoundError("Push notification config with id '" + configId + "' not found.", null);
    }

    @Override
    public Flow.Publisher<StreamingEventKind> onSubscribeToTask(TaskIdParams params, ServerCallContext context) throws A2AError {
        return subscribe(params.id(), null, context);
    }

    /**
     * Without a cursor this is {@link #onSubscribeToTask}. With one, the observation resumes strictly after the
     * cursor, without an opening Task, when this node retains every event after it: they are replayed from the
     * node-local {@link CommittedEventLog}, then the live events follow with no gap or duplicate. Otherwise (the cursor
     * is above the head, evicted, unknown to this node or the node restarted, or no replay log or authoritative
     * generation is available) the observation starts from the current snapshot at its stored generation, exactly as an
     * uncursored subscription. A terminal task is rejected either way. Replay is a read: it creates no mutation,
     * webhook, replication or generation.
     *
     * <p>A cursor observation always has gap and stranded-watermark detection (see {@code observationReconciler}),
     * also where publication recovery is not enabled for plain subscriptions. The replayed and live events are
     * canonical: the transport projects them for the requested protocol version, and a transport that serves 0.3 or
     * 1.0 must not offer a cursor, since those contracts open with a Task.</p>
     */
    @Override
    public Flow.Publisher<StreamingEventKind> onObserveTask(ObserveTaskParams params, ServerCallContext context)
            throws A2AError {
        return subscribe(params.id(), params.lastSeenGeneration(), context);
    }

    private Flow.Publisher<StreamingEventKind> subscribe(String taskId, @Nullable Long cursor,
            ServerCallContext context) throws A2AError {
        return prepareSubscription(taskId, cursor, context, false).publisher();
    }

    private PreparedObservation prepareSubscription(String taskId, @Nullable Long cursor,
            ServerCallContext context, boolean projectBaseline) throws A2AError {
        validateRequiredId(context, "id", taskId);
        LOGGER.debug("subscribe - taskId: {}, cursor: {}", taskId, cursor);
        enforceRead(context, taskId, TaskOperation.SUBSCRIBE_TO_TASK);
        Task task = taskStore.get(taskId);
        if (task == null) {
            throw new TaskNotFoundError();
        }

        // Per A2A spec: subscription to tasks in terminal state (completed, failed, canceled,
        // rejected) MUST return UnsupportedOperationError.
        // Check BEFORE any queue operations to ensure immediate error response.
        rejectTerminalSubscription(task);

        EventQueue queue = queueManager.tap(task.id());
        LOGGER.debug("onSubscribeToTask - tapped queue: {}", queue != null ? System.identityHashCode(queue) : "null");

        if (queue == null) {
            // For non-final tasks, recreate the queue so client can receive future events
            // (Note: historical events from before queue closed are not available)
            LOGGER.debug("Queue not found for active task {}, creating new queue for future events", task.id());
            queue = queueManager.createOrTap(task.id());
        }

        PublicationReconciler reconciler = projectBaseline ? liveObservationReconciler()
                : cursor == null ? publicationReconciler : observationReconciler();
        CommittedEventLog log = replayLog;
        boolean resumedAfterCursor = false;
        PublicationReconciler.@Nullable Attachment attachment = null;
        if (reconciler != null) {
            // The sink is registered above; only now is the authoritative snapshot read at its generation G.
            // Events at or below G are discarded and later ones delivered, so a commit racing this attach is
            // not lost and a covered one is not repeated. A rejection detaches the sink instead of leaving it
            // observing.
            PublicationReconciler.Attachment attached;
            try {
                attached = reconciler.attach(queue);
            } catch (RuntimeException | Error failure) {
                queue.close(true);
                throw failure;
            }
            try {
                Task snapshot = TaskManager.readAuthoritativeTask(taskStore, task.id());
                if (snapshot == null) {
                    throw new TaskNotFoundError();
                }
                rejectTerminalSubscription(snapshot);
                if (cursor != null && log != null) {
                    resumedAfterCursor = log.completeAttach(attached, cursor, snapshot.generation());
                } else {
                    attached.complete(snapshot.generation());
                }
                task = snapshot;
            } catch (RuntimeException | Error failure) {
                attached.detach();
                throw failure;
            }
            attachment = attached;
        }
        return prepareObservationPublisher(task.id(), task.contextId(), context, queue, attachment,
                resumedAfterCursor ? null : task, task.generation(), resumedAfterCursor, null, projectBaseline);
    }

    private PreparedObservation prepareInputObservation(String taskId, String contextId,
            ServerCallContext context, @Nullable MessageSendConfiguration configuration) {
        EventQueue queue = queueManager.createOrTap(taskId);
        PublicationReconciler reconciler = liveObservationReconciler();
        PublicationReconciler.Attachment attachment;
        try {
            attachment = reconciler.attach(queue);
        } catch (RuntimeException | Error failure) {
            queue.close(true);
            throw failure;
        }
        return prepareObservationPublisher(taskId, contextId, context, queue, attachment, null, -1, false,
                configuration, true);
    }

    private PreparedObservation prepareObservationPublisher(String taskId, String contextId,
            ServerCallContext context, EventQueue queue, PublicationReconciler.@Nullable Attachment attachment,
            @Nullable Task baseline, long generation, boolean resumedAfterCursor,
            @Nullable MessageSendConfiguration configuration, boolean projectBaseline) {
        TaskManager taskManager = new TaskManager(taskId, contextId, taskStore, null);
        ResultAggregator resultAggregator = new ResultAggregator(taskManager, null, executor, eventConsumerExecutor,
                SECONDS.toNanos(reconciliationTimeoutSeconds));
        EventConsumer consumer = new EventConsumer(queue, eventConsumerExecutor);
        context.setEventConsumerCancelCallback(consumer::cancel);
        Flow.Publisher<EventQueueItem> results = resultAggregator.consumeAndEmit(consumer);
        Flow.Publisher<StreamingEventKind> events = convertingProcessor(
                suppressCoveredProposalEvents(results, context), item -> proposalSummaryOrEvent(item, context));
        return new PreparedObservation(taskId, queue, attachment, events, baseline, generation,
                resumedAfterCursor, configuration, projectBaseline, context);
    }

    private PublicationReconciler liveObservationReconciler() {
        PublicationReconciler configured = publicationReconciler;
        if (configured != null) {
            return configured;
        }
        PublicationReconciler own = cursorReconciler;
        if (own == null) {
            synchronized (this) {
                own = cursorReconciler;
                if (own == null) {
                    CommittedEventLog log = replayLog;
                    own = PublicationReconciler.forTaskStore(taskStore,
                            configProvider != null ? publicationRecoveryLimits() : PublicationReconciler.Limits.DEFAULTS,
                            log);
                    cursorReconciler = own;
                }
            }
        }
        return own;
    }

    private final class PreparedObservation implements AutoCloseable {
        private final String taskId;
        private final EventQueue queue;
        private final PublicationReconciler.@Nullable Attachment attachment;
        private final Flow.Publisher<StreamingEventKind> events;
        private final @Nullable Task baseline;
        private final long generation;
        private final boolean resumedAfterCursor;
        private final boolean projectBaseline;
        private final @Nullable MessageSendConfiguration configuration;
        private final ServerCallContext preparedContext;
        private final java.util.concurrent.atomic.AtomicBoolean subscribed = new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        private Flow.@Nullable Publisher<StreamingEventKind> publisher;

        private PreparedObservation(String taskId, EventQueue queue,
                PublicationReconciler.@Nullable Attachment attachment, Flow.Publisher<StreamingEventKind> events,
                @Nullable Task baseline, long generation, boolean resumedAfterCursor,
                @Nullable MessageSendConfiguration configuration, boolean projectBaseline,
                ServerCallContext preparedContext) {
            this.taskId = taskId;
            this.queue = queue;
            this.attachment = attachment;
            this.events = events;
            this.baseline = baseline;
            this.generation = generation;
            this.resumedAfterCursor = resumedAfterCursor;
            this.configuration = configuration;
            this.projectBaseline = projectBaseline;
            this.preparedContext = preparedContext;
            if (baseline != null || resumedAfterCursor) {
                publisher = makePublisher(baseline);
            }
        }

        Flow.Publisher<StreamingEventKind> publisher() {
            return Objects.requireNonNull(publisher, "the observation baseline is not established");
        }

        Flow.Publisher<StreamingEventKind> publisherWithBaseline(Task snapshot) {
            if (resumedAfterCursor) {
                throw new IllegalStateException("a retained cursor observation cannot be replaced by a snapshot");
            }
            publisher = makePublisher(snapshot);
            return publisher;
        }

        private Flow.Publisher<StreamingEventKind> makePublisher(@Nullable Task snapshot) {
            Flow.Publisher<StreamingEventKind> source;
            if (resumedAfterCursor) {
                source = events;
            } else {
                Task openingSnapshot = Objects.requireNonNull(snapshot);
                Task emittedSnapshot = openingSnapshot;
                if (projectBaseline) {
                    emittedSnapshot = projectLiveBaseline(openingSnapshot, configuration, preparedContext);
                }
                source = insertingProcessor(events, emittedSnapshot);
            }
            return downstream -> {
                if (!subscribed.compareAndSet(false, true)) {
                    downstream.onSubscribe(new Flow.Subscription() {
                        @Override
                        public void request(long count) {
                        }

                        @Override
                        public void cancel() {
                        }
                    });
                    downstream.onError(new IllegalStateException("A live exchange observation has one subscriber"));
                    return;
                }
                source.subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription upstream) {
                        downstream.onSubscribe(new Flow.Subscription() {
                            @Override
                            public void request(long count) {
                                upstream.request(count);
                            }

                            @Override
                            public void cancel() {
                                close();
                                upstream.cancel();
                            }
                        });
                    }

                    @Override
                    public void onNext(StreamingEventKind item) {
                        downstream.onNext(item);
                    }

                    @Override
                    public void onError(Throwable throwable) {
                        close();
                        downstream.onError(throwable);
                    }

                    @Override
                    public void onComplete() {
                        close();
                        downstream.onComplete();
                    }
                });
            };
        }

        void complete(long generation) {
            if (attachment != null) {
                attachment.complete(generation);
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            if (attachment != null) {
                attachment.detach();
            } else {
                queue.close(true);
            }
        }
    }

    private record LiveInputPlan(String taskId, String contextId, PendingTaskInput pending,
            LiveExecutorRegistry.@Nullable Lease lease, boolean newTask, @Nullable RemoteLiveInputPlan remote) {
        LiveInputPlan(String taskId, String contextId, PendingTaskInput pending,
                LiveExecutorRegistry.Lease lease, boolean newTask) {
            this(taskId, contextId, pending, lease, newTask, null);
        }

        LiveExecutorRegistry.Lease requireLease() {
            return Objects.requireNonNull(lease);
        }
    }

    /** An existing-task live input whose current execution owner is another node of the cluster. */
    private record RemoteLiveInputPlan(String taskId, String contextId, TransferableSubject subject,
            String ownerNode, String claimOwner, long claimEpoch, long forwardStartNanos) {
    }

    private final class DefaultLiveExchange implements LiveRequestExchange {
        private final ServerCallContext context;
        private boolean opening;
        private boolean bound;
        private boolean closed;
        private @Nullable String taskId;
        private @Nullable PreparedObservation observation;

        private DefaultLiveExchange(ServerCallContext context) {
            this.context = Objects.requireNonNull(context);
        }

        @Override
        public synchronized LiveOpenResult open(LiveOpenParams opener) throws A2AError {
            Objects.requireNonNull(opener);
            if (closed || bound || opening) {
                throw new UnsupportedOperationError();
            }
            opening = true;
            try {
                if (opener.subscription() != null) {
                    return openSubscription(opener.subscription());
                }
                return openInput(Objects.requireNonNull(opener.input()));
            } finally {
                opening = false;
            }
        }

        private LiveOpenResult openSubscription(ObserveTaskParams params) throws A2AError {
            PreparedObservation prepared = prepareSubscription(params.id(), params.lastSeenGeneration(), context,
                    true);
            LiveOpenResult result = new LiveOpenResult(prepared.taskId,
                    prepared.baseline == null ? null : projectLiveBaseline(prepared.baseline, null, context),
                    prepared.generation, 0, 0);
            synchronized (this) {
                if (closed) {
                    prepared.close();
                    throw new UnsupportedOperationError();
                }
                observation = prepared;
                taskId = result.taskId();
                bound = true;
            }
            return result;
        }

        private LiveOpenResult openInput(SendInputParams rawInput) throws A2AError {
            LiveInputPlan plan = planLiveInput(rawInput, context, null);
            if (plan.remote() != null) {
                return openRemoteInput(plan, rawInput);
            }
            PreparedObservation prepared;
            try {
                prepared = prepareInputObservation(plan.taskId(), plan.contextId(), context,
                        rawInput.configuration());
            } catch (RuntimeException | Error failure) {
                releaseUnstartedLease(plan, failure);
                throw failure;
            }

            CommittedMutation committed;
            try {
                committed = acceptLiveInput(plan.requireLease(), plan.pending(),
                        java.util.UUID.randomUUID().toString(), plan.newTask());
            } catch (TaskMutationOutcomeUnknownException unknown) {
                prepared.close();
                synchronized (this) {
                    closed = true;
                }
                throw unknown;
            } catch (RuntimeException | Error failure) {
                prepared.close();
                releaseUnstartedLease(plan, failure);
                throw failure;
            }

            LiveInput.BatchRange range = liveBatchRange(committed);
            Task confirmedTask = committed.snapshot().task();
            Task baseline = projectLiveBaseline(confirmedTask, rawInput.configuration(), context);
            prepared.publisherWithBaseline(confirmedTask);
            LiveOpenResult result = new LiveOpenResult(plan.taskId(), baseline, confirmedTask.generation(),
                    range.firstGeneration(), range.lastGeneration());
            synchronized (this) {
                observation = prepared;
                taskId = plan.taskId();
                bound = true;
            }
            prepared.complete(confirmedTask.generation());
            RuntimeException ownershipFailure = null;
            if (plan.newTask()) {
                try {
                    recordOwnershipIfNeeded(context, plan.taskId(), TaskOperation.MESSAGE_SEND);
                } catch (RuntimeException failure) {
                    // The input is already confirmed and bound. Keep that result, but do not execute an unowned task.
                    ownershipFailure = failure;
                }
                if (ownershipFailure == null) {
                    try {
                        startLiveExecutor(plan.requireLease());
                    } catch (RuntimeException | Error failure) {
                        LOGGER.error("Live executor could not start after its opening input committed for task {}",
                                plan.taskId(), failure);
                    }
                } else {
                    LOGGER.error("Ownership could not be recorded for confirmed live opening task {}; recovering it "
                            + "fail-closed", plan.taskId(), ownershipFailure);
                    ExecutionClaimAuthority claimAuthority = executionClaimAuthority;
                    ExecutionClaim claim = liveExecutorRegistry.executionClaim(plan.requireLease());
                    if (claimAuthority != null && claim != null) {
                        ProcessLocalExecutionRecovery.recover(claimAuthority, claim);
                    } else {
                        LOGGER.error("Confirmed live opening task {} has no execution claim for fail-closed recovery; "
                                + "its executor remains unstarted", plan.taskId());
                    }
                }
            }
            return result;
        }

        /** Opens an existing-task input by forwarding it to its remote live owner through the command seam. */
        private LiveOpenResult openRemoteInput(LiveInputPlan plan, SendInputParams rawInput) throws A2AError {
            RemoteLiveInputPlan remote = Objects.requireNonNull(plan.remote());
            LiveCommand command = mintLiveCommand(remote, rawInput, context);
            if (command == null) {
                // Fail closed at ingress: no clock health or an exhausted budget means no dispatch.
                throw new UnsupportedOperationError();
            }
            // The ingress observation barrier attaches before forwarding.
            PreparedObservation prepared = prepareInputObservation(plan.taskId(), plan.contextId(), context,
                    rawInput.configuration());
            LiveAcceptanceResult acceptance;
            try {
                acceptance = forwardLiveInput(command, remote.ownerNode());
            } catch (TaskMutationOutcomeUnknownException unknown) {
                prepared.close();
                synchronized (this) {
                    closed = true;
                }
                throw unknown;
            } catch (RuntimeException | Error failure) {
                prepared.close();
                throw failure;
            }
            LiveInput.BatchRange range = acceptance.batchRange();
            Task confirmedTask = acceptance.snapshot();
            Task baseline = projectLiveBaseline(confirmedTask, rawInput.configuration(), context);
            prepared.publisherWithBaseline(confirmedTask);
            LiveOpenResult result = new LiveOpenResult(plan.taskId(), baseline, confirmedTask.generation(),
                    range.firstGeneration(), range.lastGeneration());
            synchronized (this) {
                observation = prepared;
                taskId = plan.taskId();
                bound = true;
            }
            prepared.complete(confirmedTask.generation());
            return result;
        }

        @Override
        public synchronized LiveAcceptanceResult submitInput(SendInputParams input) throws A2AError {
            return submitInput(input, context);
        }

        @Override
        public synchronized LiveAcceptanceResult submitInput(
                SendInputParams input, ServerCallContext shortCallContext) throws A2AError {
            if (!bound || closed || taskId == null) {
                throw new UnsupportedOperationError();
            }
            LiveInputPlan plan = planLiveInput(input, Objects.requireNonNull(shortCallContext), taskId);
            if (plan.newTask()) {
                releaseUnstartedLease(plan, null);
                throw new UnsupportedOperationError();
            }
            if (plan.remote() != null) {
                LiveCommand command = mintLiveCommand(Objects.requireNonNull(plan.remote()), input,
                        shortCallContext);
                if (command == null) {
                    throw new UnsupportedOperationError();
                }
                return forwardLiveInput(command, plan.remote().ownerNode());
            }
            CommittedMutation committed = acceptLiveInput(plan.requireLease(), plan.pending(),
                    java.util.UUID.randomUUID().toString(), false);
            LiveInput.BatchRange range = liveBatchRange(committed);
            return new LiveAcceptanceResult(committed.snapshot().task(), range);
        }

        @Override
        public synchronized Flow.Publisher<StreamingEventKind> observation() {
            if (!bound || closed || observation == null) {
                throw new IllegalStateException("The live exchange has no active observation");
            }
            return observation.publisher();
        }

        @Override
        public synchronized boolean isBound() {
            return bound && !closed;
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            PreparedObservation attached = observation;
            observation = null;
            if (attached != null) {
                attached.close();
            }
        }
    }

    private LiveInputPlan planLiveInput(SendInputParams rawInput, ServerCallContext context,
            @Nullable String expectedTaskId) throws A2AError {
        Objects.requireNonNull(rawInput);
        Message message = normalizeLiveInputMessage(rawInput.message());
        if (message != null && message.role() != Message.Role.ROLE_USER) {
            throw new InvalidParamsError("Client message role must be ROLE_USER");
        }
        // The existing embedded push-config contract (disabled runtime flag, missing configuration store or
        // missing card capability) is enforced before any live side effect: lease reservation, task or
        // configuration write, mailbox reservation, executor start or publication. This covers the opening
        // input and every subsequent combined input on a bound exchange, with the same typed rejection and
        // the same ordering (before authorization) as the ordinary send paths.
        validateEmbeddedPushConfig(rawInput.configuration(), context);

        String requestedTaskId = firstNonBlank(message == null ? null : message.taskId(),
                rawInput.artifactUpdates().isEmpty() ? null : rawInput.artifactUpdates().get(0).taskId());
        if (expectedTaskId != null) {
            if (requestedTaskId != null && !expectedTaskId.equals(requestedTaskId)) {
                throw new InvalidParamsError("Live input task ID does not match the bound exchange");
            }
            requestedTaskId = expectedTaskId;
        }
        boolean newTask = requestedTaskId == null;
        String existingTaskId = newTask ? "" : Objects.requireNonNull(requestedTaskId);
        if (newTask && message == null) {
            throw new InvalidParamsError("A new live task requires an opening message");
        }
        if (newTask) {
            enforceCreate(context, TaskOperation.MESSAGE_SEND);
        } else {
            validateRequiredId(context, "taskId", existingTaskId);
            enforceWrite(context, existingTaskId, TaskOperation.MESSAGE_SEND);
            enforceRead(context, existingTaskId, TaskOperation.SUBSCRIBE_TO_TASK);
        }

        if (!(taskStore instanceof AtomicTaskStore atomicStore)) {
            throw new UnsupportedOperationError();
        }
        TaskSnapshot snapshot = newTask ? null : atomicStore.readSnapshot(existingTaskId);
        if (!newTask && snapshot == null) {
            throw new TaskNotFoundError();
        }
        Task existingTask = snapshot == null ? null : snapshot.task();
        if (existingTask != null) {
            rejectTerminalSubscription(existingTask);
            validateLiveInputIdentity(rawInput, message, existingTaskId, existingTask.contextId());
        }

        MessageSendParams messageParams = message == null ? null : MessageSendParams.builder().message(message)
                .configuration(rawInput.configuration()).metadata(rawInput.metadata()).tenant(rawInput.tenant()).build();
        RequestContext.Builder contextBuilder = requestContextBuilder.get().setParams(messageParams)
                .setTaskId(existingTask == null ? null : existingTask.id())
                .setContextId(existingTask == null ? null : existingTask.contextId())
                .setTenant(rawInput.tenant()).setTaskSnapshot(snapshot).setServerCallContext(context);
        RequestContext requestContext = contextBuilder.build();
        String resolvedTaskId = requestContext.getTaskId();
        String resolvedContextId = requestContext.getContextId();
        Message admittedMessage = requestContext.getMessage();
        PendingTaskInput pending = new PendingTaskInput(admittedMessage, rawInput.artifactUpdates(),
                rawInput.configuration(), rawInput.metadata(),
                new PendingTaskInput.Admission(resolvedTaskId, resolvedContextId, rawInput.tenant(), true,
                        userArtifactsEnabled(context)));

        LiveExecutorRegistry.Lease lease;
        if (newTask) {
            AgentExecutor resolved = resolveAgentExecutor(rawInput.tenant());
            if (!(resolved instanceof LiveAgentExecutor liveExecutor)) {
                throw new UnsupportedOperationError();
            }
            try {
                lease = reserveLiveExecutor(resolvedTaskId, liveExecutor, requestContext);
            } catch (IllegalStateException unavailable) {
                throw new UnsupportedOperationError();
            }
        } else {
            lease = liveExecutorRegistry.readyOwner(resolvedTaskId);
            if (lease == null) {
                // No local live owner: the input may belong to the task's current owner on another node.
                RemoteLiveInputPlan remote = planRemoteLiveInput(rawInput, context, resolvedTaskId,
                        resolvedContextId);
                if (remote != null) {
                    return new LiveInputPlan(resolvedTaskId, resolvedContextId, pending, lease, false, remote);
                }
            }
            if (lease == null || !resolvedContextId.equals(lease.openingContext().getContextId())
                    || !Objects.equals(rawInput.tenant(), lease.openingContext().getTenant())) {
                throw new UnsupportedOperationError();
            }
        }
        return new LiveInputPlan(resolvedTaskId, resolvedContextId, pending, lease, newTask);
    }

    /**
     * Resolves the remote live owner for an existing-task input, or {@code null} to keep the existing
     * request-local behavior. Requires a configured command adapter, a live cohort authority, a
     * faithfully transferable authorized subject (profiles without one fail closed), and a current
     * LIVE claim resolvable to another node. Local or unknown owners never forward.
     */
    private @Nullable RemoteLiveInputPlan planRemoteLiveInput(SendInputParams rawInput, ServerCallContext context,
            String resolvedTaskId, String resolvedContextId) {
        LiveCommandAdapter adapter = liveCommandAdapter;
        LiveCommandEndpoint endpoint = liveCommandEndpoint();
        ExecutionClaimAuthority claimAuthority = enabledExecutionClaimAuthority();
        if (adapter == null || endpoint == null || claimAuthority == null) {
            return null;
        }
        TransferableSubject subject = TransferableSubject.fromUser(context.getUser());
        if (subject == null) {
            // Profiles without a faithfully transferable subject fail closed (no forwarding).
            return null;
        }
        ExecutionClaim claim = claimAuthority.currentExecutionClaim(resolvedTaskId);
        if (claim == null || claim.mode() != ExecutionClaim.Mode.LIVE) {
            return null;
        }
        String ownerNode = adapter.ownerNode(claim.owner());
        if (ownerNode == null || ownerNode.equals(adapter.localNodeIdentity())) {
            return null;
        }
        return new RemoteLiveInputPlan(resolvedTaskId, resolvedContextId, subject, ownerNode, claim.owner(),
                claim.epoch(), endpoint.monotonicNanos());
    }

    /**
     * Mints the immutable command expiry once at dispatch: {@code ingressUtcNow + remainingBudget - S},
     * measured on the monotonic clock. Returns {@code null} (fail closed, no dispatch) when clock
     * synchronization health is unavailable or the budget is exhausted after the adjustment.
     */
    private @Nullable LiveCommand mintLiveCommand(RemoteLiveInputPlan remote, SendInputParams input,
            ServerCallContext context) {
        LiveCommandEndpoint endpoint = liveCommandEndpoint();
        if (endpoint == null) {
            return null;
        }
        LiveCommandClock clock = endpoint.clock();
        if (!clock.isSynchronized()) {
            return null;
        }
        long elapsedNanos = Math.max(0L, endpoint.monotonicNanos() - remote.forwardStartNanos());
        java.time.Duration remaining = endpoint.commandBudget().minusNanos(elapsedNanos);
        java.time.Duration skewBound = clock.uncertaintyBound();
        if (remaining.isNegative() || remaining.compareTo(skewBound) <= 0) {
            return null;
        }
        java.time.Instant expiresAt = clock.utcNow().plus(remaining.minus(skewBound));
        return new LiveCommand(java.util.UUID.randomUUID().toString(), remote.claimOwner(), remote.claimEpoch(),
                remote.taskId(), remote.contextId(), input.tenant(), context.getRequestedProtocolVersion(),
                remote.subject(), input, expiresAt);
    }

    /**
     * Forwards one command to the remote owner under the bounded outbound lane and maps the reply.
     * The owner's committed reply is tied to the exact command and epoch; a reply that does not
     * match proves nothing and preserves uncertainty. Definitive rejections map to their existing
     * typed errors; anything unresolved is an unknown outcome, never a rollback.
     */
    private LiveAcceptanceResult forwardLiveInput(LiveCommand command, String ownerNode) throws A2AError {
        LiveCommandEndpoint endpoint = liveCommandEndpoint();
        LiveCommandAdapter adapter = liveCommandAdapter;
        if (endpoint == null || adapter == null) {
            throw new UnsupportedOperationError();
        }
        if (!endpoint.tryAcquireOutbound()) {
            throw new UnsupportedOperationError();
        }
        LiveCommandReply reply;
        try {
            reply = adapter.send(ownerNode, command);
        } finally {
            endpoint.releaseOutbound();
        }
        if (reply == null || !reply.matchesCommand(command)) {
            throw new TaskMutationOutcomeUnknownException(command.taskId(),
                    "the live owner reply did not match the dispatched command");
        }
        switch (reply.status()) {
            case COMMITTED:
                return new LiveAcceptanceResult(Objects.requireNonNull(reply.committedTask()),
                        Objects.requireNonNull(reply.batchRange()));
            case REJECTED:
                switch (reply.rejection()) {
                    case TASK_NOT_FOUND:
                        throw new TaskNotFoundError();
                    case INVALID_PARAMS:
                        throw new InvalidParamsError(reply.message());
                    default:
                        throw new UnsupportedOperationError();
                }
            default:
                throw new TaskMutationOutcomeUnknownException(command.taskId(),
                        "the live owner could not confirm the command outcome"
                                + (reply.message() == null ? "" : ": " + reply.message()));
        }
    }

    /**
     * Resolves the deployment's live-command clock from CDI, reusing the local selection idiom of the
     * other optional beans. An unambiguously selected {@link LiveCommandClock} keeps its existing
     * verified attestation in the handler; an absent bean keeps the fail-closed unattested default
     * ({@link LiveCommandClock#systemUtc()}), and an ambiguous selection fails startup instead of
     * guessing which clock attests this node. The programmatic builder path is unaffected: without
     * CDI this instance field is null and the builder-supplied clock (if any) stays in place.
     */
    private @Nullable LiveCommandClock resolveLiveCommandClock() {
        Instance<LiveCommandClock> instance = liveCommandClockInstance;
        if (instance == null) {
            return null;
        }
        if (instance.isResolvable()) {
            return instance.get();
        }
        if (instance.isAmbiguous()) {
            throw new IllegalStateException(
                    "Multiple LiveCommandClock beans detected — ensure exactly one unambiguous "
                            + "LiveCommandClock bean exists");
        }
        return null;
    }

    /** Installs the optional cluster live-command seam; {@code null} keeps the existing behavior. */
    private void installLiveCommandSupport(@Nullable LiveCommandAdapter adapter,
            @Nullable LiveCommandClock clock, @Nullable LiveCommandLimits limits) {
        this.liveCommandAdapter = adapter;
        this.liveCommandClock = clock;
        this.liveCommandLimits = limits;
        this.liveCommandEndpoint = null;
        if (adapter != null && executionClaimAuthority != null && executionClaimAuthority.liveCohortEnabled()) {
            // Claims minted from here on are resolvable to this node so other nodes can route to it.
            liveExecutorRegistry = newLiveExecutorRegistry(executionClaimAuthority, mainEventBusProcessor, adapter);
        }
    }

    private @Nullable LiveCommandEndpoint liveCommandEndpoint() {
        LiveCommandAdapter adapter = liveCommandAdapter;
        if (adapter == null) {
            return null;
        }
        synchronized (liveCommandLock) {
            LiveCommandEndpoint endpoint = liveCommandEndpoint;
            if (endpoint == null) {
                endpoint = new LiveCommandEndpoint(
                        liveCommandClock != null ? liveCommandClock : LiveCommandClock.systemUtc(),
                        liveCommandLimits != null ? liveCommandLimits : LiveCommandLimits.DEFAULTS);
                liveCommandEndpoint = endpoint;
            }
            return endpoint;
        }
    }

    /** Test-only probe of the bounded live-command duplicate cache; not part of the public API. */
    int liveCommandCacheSizeForTest() {
        LiveCommandEndpoint endpoint = liveCommandEndpoint();
        return endpoint == null ? 0 : endpoint.cacheSize();
    }

    /**
     * Owner-side entry for one internal cluster live command from an authenticated sender node. The transport
     * adapter authenticates the actual caller out of band; this seam reauthorizes the forwarded subject with
     * the same deployment policy, checks the exact owner/epoch, enforces the immutable expiry before cache
     * admission, mailbox reservation and mutation (rechecked immediately before fenced acceptance), and
     * returns the committed result tied to the exact command and epoch. Failures that cannot prove noncommit
     * return an unknown reply.
     */
    public LiveCommandReply receiveLiveCommand(String authenticatedSenderNode, LiveCommand command) {
        Objects.requireNonNull(authenticatedSenderNode);
        Objects.requireNonNull(command);
        LiveCommandEndpoint endpoint = liveCommandEndpoint();
        if (endpoint == null) {
            return LiveCommandReply.rejected(command, LiveCommandReply.RejectionReason.UNSUPPORTED,
                    "no live-command adapter is configured on this handler");
        }
        return endpoint.receive(authenticatedSenderNode, command, this::acceptForwardedLiveCommand);
    }

    /** Owner-side acceptance: reauthorize with the same policy, check the exact owner/epoch, then fenced acceptance. */
    private LiveCommandReply acceptForwardedLiveCommand(LiveCommand command) throws A2AError {
        LiveCommandEndpoint endpoint = liveCommandEndpoint();
        if (endpoint == null) {
            throw new UnsupportedOperationError();
        }
        // Reauthorization and task/tenant/version normalization run through the same live planning path as a
        // local input, using the reconstructed subject; a denial or mismatch fails closed.
        ServerCallContext ownerContext = new ServerCallContext(command.subject().toUser(), Map.of(),
                java.util.Set.of(), command.requestedProtocolVersion());
        LiveInputPlan plan = planLiveInput(command.input(), ownerContext, command.taskId());
        if (plan.newTask() || plan.remote() != null || plan.lease() == null) {
            // A forwarded command only lands on this node's ready live owner; it never starts a task or re-forwards.
            throw new UnsupportedOperationError();
        }
        ExecutionClaim localClaim = liveExecutorRegistry.executionClaim(plan.lease());
        if (localClaim == null || localClaim.mode() != ExecutionClaim.Mode.LIVE
                || !command.claimOwner().equals(localClaim.owner())
                || command.claimEpoch() != localClaim.epoch()) {
            throw new StaleLiveOwnerRejectedException("the intended live owner or epoch is stale for task "
                    + command.taskId());
        }
        // Immutable expiry recheck immediately before fenced acceptance (the request may have waited).
        if (!endpoint.admits(command)) {
            return LiveCommandReply.rejected(command, LiveCommandReply.RejectionReason.EXPIRED,
                    "the command expired before its fenced acceptance");
        }
        try {
            CommittedMutation committed = acceptLiveInput(plan.lease(), plan.pending(), command.commandId(), false);
            return LiveCommandReply.committed(command, committed.snapshot().task(), liveBatchRange(committed));
        } catch (TaskMutationOutcomeUnknownException unknown) {
            throw unknown;
        }
    }

    private static @Nullable Message normalizeLiveInputMessage(@Nullable Message message) {
        if (message == null) {
            return null;
        }
        String taskId = message.taskId();
        String contextId = message.contextId();
        boolean blankTaskId = taskId != null && taskId.isBlank();
        boolean blankContextId = contextId != null && contextId.isBlank();
        if (!blankTaskId && !blankContextId) {
            return message;
        }
        return Message.builder(message).taskId(blankTaskId ? null : taskId)
                .contextId(blankContextId ? null : contextId).build();
    }

    private static @Nullable String firstNonBlank(@Nullable String first, @Nullable String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        if (second != null && !second.isBlank()) {
            return second;
        }
        return null;
    }

    private static void validateLiveInputIdentity(SendInputParams input, @Nullable Message message,
            String taskId, String contextId) throws InvalidParamsError {
        if (message != null && (message.taskId() != null && !taskId.equals(message.taskId())
                || message.contextId() != null && !contextId.equals(message.contextId()))) {
            throw new InvalidParamsError("Live input identity does not match the task");
        }
        for (TaskArtifactUpdateEvent update : input.artifactUpdates()) {
            if (!taskId.equals(update.taskId()) || !contextId.equals(update.contextId())) {
                throw new InvalidParamsError("Live artifact input identity does not match the task");
            }
        }
    }

    private static Task projectLiveBaseline(Task task, @Nullable MessageSendConfiguration configuration,
            ServerCallContext context) {
        Task projected = TaskReadProjection.project(task,
                configuration == null ? null : configuration.historyLength(),
                configuration == null ? null : configuration.timelineLength());
        return VersionedOutputProjector.projectTask(projected, context.getVersionPolicy());
    }

    private static LiveInput.BatchRange liveBatchRange(CommittedMutation committed) {
        List<Long> positions = new CommittedTaskBatch(committed.snapshot(), committed.events()).generationPositions();
        if (positions.isEmpty()) {
            throw new IllegalStateException("A confirmed live input has no committed event generation");
        }
        return new LiveInput.BatchRange(positions.get(0), positions.get(positions.size() - 1));
    }

    private void releaseUnstartedLease(LiveInputPlan plan, @Nullable Throwable failure) {
        if (!plan.newTask()) {
            return;
        }
        try {
            liveExecutorRegistry.release(plan.requireLease());
        } catch (RuntimeException | Error cleanupFailure) {
            if (failure != null && cleanupFailure != failure) {
                failure.addSuppressed(cleanupFailure);
            } else {
                throw cleanupFailure;
            }
        }
    }

    private void startLiveExecutor(LiveExecutorRegistry.Lease lease) {
        EventQueue queue = queueManager.createOrTap(lease.taskId());
        EventConsumer consumer = new EventConsumer(queue, eventConsumerExecutor);
        TaskManager taskManager = new TaskManager(lease.taskId(), lease.openingContext().getContextId(), taskStore, null);
        ResultAggregator aggregator = new ResultAggregator(taskManager, null, executor, eventConsumerExecutor,
                SECONDS.toNanos(reconciliationTimeoutSeconds));
        aggregator.consumeAndEmit(consumer).subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(EventQueueItem item) {
            }

            @Override
            public void onError(Throwable failure) {
                LOGGER.warn("Live executor output consumer failed for task {}", lease.taskId(), failure);
            }

            @Override
            public void onComplete() {
            }
        });
        try {
            registerAndExecuteLeasedAgentAsync(lease, queue, consumer.createAgentRunnableDoneCallback());
        } catch (RuntimeException | Error failure) {
            queue.close(true);
            throw failure;
        }
    }

    private static void rejectTerminalSubscription(Task task) {
        if (task.status().state().isFinal()) {
            throw new UnsupportedOperationError(
                    null,
                    String.format("Cannot subscribe to task %s - task is in terminal state: %s",
                            task.id(), task.status().state()),
                    null);
        }
    }

    private static Flow.Publisher<EventQueueItem> suppressCoveredProposalEvents(
            Flow.Publisher<EventQueueItem> source, ServerCallContext context) {
        if (context.getVersionPolicy().supportsPhase2Output()) {
            return source;
        }
        return subscriber -> source.subscribe(new Flow.Subscriber<>() {
            private Flow.@Nullable Subscription sourceSubscription;
            private boolean drainingTerminalProposalBatch;

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                sourceSubscription = subscription;
                subscriber.onSubscribe(new Flow.Subscription() {
                    @Override
                    public void request(long count) {
                        subscription.request(count);
                    }

                    @Override
                    public void cancel() {
                        subscription.cancel();
                    }
                });
            }

            @Override
            public void onNext(EventQueueItem item) {
                if (item.legacyTaskSummary() && item.proposalBatchEventIndex() > 0) {
                    if (drainingTerminalProposalBatch) {
                        if (item.isFinalForLocalConsumption()) {
                            drainingTerminalProposalBatch = false;
                        } else {
                            requestOneFromSource();
                        }
                    } else {
                        requestOneFromSource();
                    }
                } else {
                    if (isTerminalProposalSummary(item)) {
                        // The summary used the subscriber's last demand. Drain only this terminal
                        // proposal's suppressed tail so the source can complete without asking for
                        // an item that the legacy subscriber will never receive.
                        drainingTerminalProposalBatch = !item.isFinalForLocalConsumption();
                    }
                    subscriber.onNext(item);
                    if (drainingTerminalProposalBatch) {
                        requestOneFromSource();
                    }
                }
            }

            private void requestOneFromSource() {
                Flow.Subscription upstream = sourceSubscription;
                if (upstream != null) {
                    upstream.request(1);
                }
            }

            @Override
            public void onError(Throwable throwable) {
                subscriber.onError(throwable);
            }

            @Override
            public void onComplete() {
                subscriber.onComplete();
            }
        });
    }

    private static boolean isTerminalProposalSummary(EventQueueItem item) {
        if (!item.legacyTaskSummary() || item.proposalBatchEventIndex() != 0) {
            return false;
        }
        @Nullable TaskSnapshot snapshot = item.committedSnapshot();
        Task task = snapshot == null ? item.resultTaskSnapshot() : snapshot.task();
        return task != null && task.status().state().isFinal();
    }

    private static StreamingEventKind proposalSummaryOrEvent(EventQueueItem item, ServerCallContext context) {
        if (item.legacyTaskSummary()) {
            ServerVersionPolicy policy = context.getVersionPolicy();
            if (!policy.supportsPhase2Output()) {
                @Nullable TaskSnapshot snapshot = item.committedSnapshot();
                Task task = snapshot == null ? item.resultTaskSnapshot() : snapshot.task();
                if (task != null) {
                    return VersionedOutputProjector.projectTask(task, policy);
                }
            }
        }
        return (StreamingEventKind) item.getEvent();
    }

    @Override
    public ListTaskPushNotificationConfigsResult onListTaskPushNotificationConfigs(
            ListTaskPushNotificationConfigsParams params, ServerCallContext context) throws A2AError {
        validateRequiredId(context, "id", params.id());
        if (pushConfigStore == null) {
            throw new UnsupportedOperationError();
        }
        enforceRead(context, params.id(), TaskOperation.LIST_TASK_PUSH_NOTIFICATION_CONFIGS);
        Task task = taskStore.get(params.id());
        if (task == null) {
            throw new TaskNotFoundError();
        }
        return pushConfigStore.getInfo(params);
    }

    @Override
    public void onDeleteTaskPushNotificationConfig(
            DeleteTaskPushNotificationConfigParams params, ServerCallContext context) throws A2AError {
        validateRequiredId(context, "taskId", params.taskId());
        validateRequiredId(context, "id", params.id());
        if (pushConfigStore == null) {
            throw new UnsupportedOperationError();
        }
        enforceWrite(context, params.taskId(), TaskOperation.DELETE_TASK_PUSH_NOTIFICATION_CONFIG);

        Task task = taskStore.get(params.taskId());
        if (task == null) {
            throw new TaskNotFoundError();
        }

        pushConfigStore.deleteInfo(params.taskId(), params.id());
    }

    private static void validateRequiredId(@Nullable ServerCallContext context, String parameter, @Nullable String id) {
        if (context != null && context.getEffectiveAgentCard() != null && (id == null || id.isBlank())) {
            throw new InvalidParamsError(parameter + " is required");
        }
    }

    private void validateEmbeddedPushConfig(MessageSendParams params, @Nullable ServerCallContext context) {
        validateEmbeddedPushConfig(params.configuration(), context);
    }

    /**
     * The embedded push-config contract shared by the ordinary and live input paths: inline push
     * notification configuration is rejected with {@link PushNotificationNotSupportedError} when the
     * runtime flag is disabled, no configuration store is wired, or the effective agent card does not
     * advertise the push-notifications capability. Absent request policy (no effective card) leaves the
     * values to the store-level refusal rules, exactly like the ordinary send paths.
     */
    private void validateEmbeddedPushConfig(@Nullable MessageSendConfiguration configuration,
            @Nullable ServerCallContext context) {
        EffectiveAgentCard effectiveCard = context != null ? context.getEffectiveAgentCard() : null;
        if (effectiveCard != null && configuration != null
                && configuration.taskPushNotificationConfig() != null
                && (!pushNotificationsEnabled || pushConfigStore == null
                        || !effectiveCard.card().capabilities().pushNotifications())) {
            throw new PushNotificationNotSupportedError();
        }
    }

    private boolean shouldAddPushInfo(MessageSendParams params) {
        return pushNotificationsEnabled
                && pushConfigStore != null
                && params.configuration() != null
                && params.configuration().taskPushNotificationConfig() != null;
    }

    /**
     * Register and execute the agent asynchronously in the agent-executor thread pool.
     *
     * Queue Lifecycle Architecture:
     * - Agent-executor thread: Executes agent and enqueues events, returns immediately
     * - Vert.x worker thread (consumer): Polls queue, processes events, closes queue on final event
     * - Background cleanup: Manages ChildQueue/MainQueue lifecycle after agent completes
     *
     * This design avoids blocking agent-executor threads waiting for consumer polling to start,
     * eliminating cascading delays when Vert.x worker threads are busy.
     *
     * @param doneCallback Callback to invoke when agent completes - MUST be added before starting CompletableFuture
     */
    private EnhancedRunnable registerAndExecuteAgentAsync(String taskId, RequestContext requestContext, EventQueue queue, EnhancedRunnable.DoneCallback doneCallback) {
        return registerAndExecuteAgentAsync(taskId, requestContext, queue, doneCallback, (LiveInputSession) null);
    }

    private EnhancedRunnable registerAndExecuteAgentAsync(String taskId, RequestContext requestContext,
            EventQueue queue, EnhancedRunnable.DoneCallback doneCallback, @Nullable ExecutionClaim executionClaim) {
        return registerAndExecuteAgentAsync(taskId, requestContext, queue, doneCallback, executionClaim, null);
    }

    private EnhancedRunnable registerAndExecuteAgentAsync(String taskId, RequestContext requestContext,
            EventQueue queue, EnhancedRunnable.DoneCallback doneCallback, @Nullable ExecutionClaim executionClaim,
            @Nullable AtomicReference<CompletableFuture<Void>> requestTracking) {
        if (executionClaim == null) {
            return registerAndExecuteAgentAsync(taskId, requestContext, queue, doneCallback, (LiveInputSession) null);
        }
        return registerAndExecuteAgentAsync(taskId, requestContext, queue, doneCallback, null, null, null,
                () -> releaseClaimAfterDrain(queue, executionClaim), null, executionClaim, requestTracking);
    }

    private EnhancedRunnable registerAndExecuteAgentAsync(String taskId, RequestContext requestContext, EventQueue queue,
            EnhancedRunnable.DoneCallback doneCallback, @Nullable LiveInputSession liveInputSession) {
        return registerAndExecuteAgentAsync(taskId, requestContext, queue, doneCallback, liveInputSession,
                null, null, null, null);
    }

    LiveExecutorRegistry.Lease reserveLiveExecutor(String taskId, LiveAgentExecutor liveExecutor,
            RequestContext context) {
        enableExecutionRecovery();
        return liveExecutorRegistry.reserve(taskId, liveExecutor, context);
    }

    LiveExecutorRegistry.@Nullable InputReservation tryReserveOpeningLiveInput(LiveExecutorRegistry.Lease lease,
            PendingTaskInput input, String commandId) {
        return liveExecutorRegistry.tryReserveOpeningInput(lease, input, commandId);
    }

    /**
     * Internal acceptance seam for an already authorized live input. The caller reserves any observation barrier
     * before entering here; this method owns mailbox reservation, guarded commit and exact batch handoff.
     */
    CommittedMutation acceptLiveInput(LiveExecutorRegistry.Lease lease, PendingTaskInput input, String commandId,
            boolean openingTask) throws A2AError {
        Objects.requireNonNull(lease);
        Objects.requireNonNull(input);
        Objects.requireNonNull(commandId);
        if (!input.admission().authorized() || !lease.taskId().equals(input.admission().taskId())) {
            throw new UnsupportedOperationError();
        }
        boolean combinedEnrollment = input.configuration() != null
                && input.configuration().taskPushNotificationConfig() != null;
        if (combinedEnrollment && !combinedInputSupported()) {
            // The task and push-config stores have independent commit boundaries. Live input cannot
            // expose either write as a partial effect; only the verified shared-transaction profile
            // (JpaDatabaseTaskStore + JpaDatabasePushNotificationConfigStore in one persistence unit)
            // may combine them, and separate stores are rejected here before any write or reservation.
            throw new UnsupportedOperationError();
        }
        if (!(taskStore instanceof AtomicTaskStore)) {
            throw new UnsupportedOperationError();
        }
        ExecutionClaimAuthority claimAuthority = enabledExecutionClaimAuthority();
        ExecutionClaim liveClaim = claimAuthority == null ? null : liveExecutorRegistry.executionClaim(lease);
        if (claimAuthority == null || liveClaim == null || liveClaim.mode() != ExecutionClaim.Mode.LIVE) {
            throw new UnsupportedOperationError();
        }

        java.util.concurrent.locks.ReentrantLock acceptanceLock = lease.acceptanceLock();
        acceptanceLock.lock();
        LiveExecutorRegistry.InputReservation reservation = null;
        TaskMutationOutcomeUnknownException unknownOutcome = null;
        CommittedMutation committed = null;
        try {
            reservation = openingTask
                    ? liveExecutorRegistry.tryReserveOpeningInput(lease, input, commandId)
                    : liveExecutorRegistry.tryReserveInput(lease, input, commandId);
            if (reservation == null) {
                throw new UnsupportedOperationError();
            }
            LiveExecutorRegistry.InputReservation reserved = reservation;
            java.util.concurrent.atomic.AtomicReference<@Nullable ExecutionClaim> recoveryClaim =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.function.Function<CommittedMutation, Runnable> handoff = mutation -> {
                if (!mutation.changed() || mutation.events().isEmpty()) {
                    recoveryClaim.set(claimAuthority.fenceExecutionClaim(liveClaim,
                            "recovery-live-handoff-" + java.util.UUID.randomUUID(),
                            java.time.Duration.ofSeconds(30)).orElse(null));
                    acceptanceLock.unlock();
                    return () -> scheduleLiveHandoffRecovery(claimAuthority, recoveryClaim.get());
                }
                CommittedTaskBatch batch = new CommittedTaskBatch(mutation.snapshot(), mutation.events());
                List<Long> positions = batch.generationPositions();
                LiveExecutorRegistry.InputHandoff inputHandoff = reserved.commitDeferred(
                        committedLiveInput(input, batch),
                        new LiveInput.BatchRange(positions.get(0), positions.get(positions.size() - 1)));
                if (!inputHandoff.committed()) {
                    recoveryClaim.set(claimAuthority.fenceExecutionClaim(liveClaim,
                            "recovery-live-handoff-" + java.util.UUID.randomUUID(),
                            java.time.Duration.ofSeconds(30)).orElse(null));
                }
                acceptanceLock.unlock();
                return () -> {
                    inputHandoff.dispatch().run();
                    if (!inputHandoff.committed()) {
                        reserved.release();
                        scheduleLiveHandoffRecovery(claimAuthority, recoveryClaim.get());
                    }
                };
            };
            TaskPushNotificationConfig inlineConfig = combinedEnrollment
                    ? Objects.requireNonNull(Objects.requireNonNull(input.configuration())
                            .taskPushNotificationConfig())
                    : null;
            committed = combinedEnrollment
                    ? mainEventBusProcessor.commitJoinedAndPublishForLive(lease.taskId(),
                            Objects.requireNonNull(combinedInputEnrollment), pushConfigStore,
                            Objects.requireNonNull(inlineConfig),
                            deliveryRequestVersion(lease.openingContext().getCallContext()), liveClaim,
                            current -> TaskMutationPlanner.planInput(current, input, MutationOrigin.USER), handoff)
                    : mainEventBusProcessor.commitAndPublishForLive(lease.taskId(),
                            current -> TaskMutationPlanner.planInput(current, input, MutationOrigin.USER), liveClaim,
                            handoff);
        } catch (TaskMutationOutcomeUnknownException unknown) {
            if (reservation != null) {
                reservation.release();
            }
            unknownOutcome = unknown;
        } catch (A2AError | TaskMutationNotCommittedException rejection) {
            if (reservation != null) {
                reservation.release();
            }
            if (rejection instanceof TaskMutationNotCommittedException) {
                throw new UnsupportedOperationError();
            }
            throw (A2AError) rejection;
        } catch (RuntimeException | Error failure) {
            if (reservation != null) {
                reservation.release();
            }
            throw failure;
        } finally {
            if (acceptanceLock.isHeldByCurrentThread()) {
                acceptanceLock.unlock();
            }
        }
        if (unknownOutcome != null) {
            ProcessLocalExecutionRecovery.recoverAfterUnknownOutcome(claimAuthority, liveClaim);
            throw unknownOutcome;
        }
        return Objects.requireNonNull(committed);
    }

    private static PendingTaskInput committedLiveInput(PendingTaskInput pending, CommittedTaskBatch batch) {
        Message message = null;
        List<TaskArtifactUpdateEvent> artifacts = new ArrayList<>();
        for (StreamingEventKind event : batch.events()) {
            if (event instanceof TaskMessageUpdateEvent update) {
                message = update.message();
            } else if (event instanceof TaskArtifactUpdateEvent update) {
                artifacts.add(update);
            }
        }
        return new PendingTaskInput(message, artifacts, pending.configuration(), pending.metadata(),
                pending.admission(), pending.receivedAt());
    }

    private static void scheduleLiveHandoffRecovery(ExecutionClaimAuthority authority,
            @Nullable ExecutionClaim recoveryClaim) {
        if (recoveryClaim != null) {
            java.util.concurrent.CompletableFuture.runAsync(
                    () -> ProcessLocalExecutionRecovery.recover(authority, recoveryClaim));
        }
    }

    boolean isReadyLiveExecutorOwner(String taskId) {
        return liveExecutorRegistry.isReadyOwner(taskId);
    }

    void removeTerminalLiveExecutor(LiveExecutorRegistry.Lease lease) {
        liveExecutorRegistry.removeTerminal(lease);
    }

    boolean isAgentExecutionTracked(String taskId) {
        return runningAgents.containsKey(taskId);
    }

    void setRequestFinalizerBarrier(java.util.function.Consumer<String> barrier) {
        requestFinalizerBarrier = Objects.requireNonNull(barrier);
    }

    EnhancedRunnable registerAndExecuteLeasedAgentAsync(LiveExecutorRegistry.Lease lease, EventQueue queue,
            EnhancedRunnable.DoneCallback doneCallback) {
        LiveExecutorRegistry.Submission submission = liveExecutorRegistry.claimSubmission(lease);
        ExecutionClaim executionClaim = liveExecutorRegistry.executionClaim(lease);
        ProcessLocalExecutionRecovery recovery = enableExecutionRecovery();
        try {
            return registerAndExecuteAgentAsync(lease.taskId(), submission.context(), queue, doneCallback,
                    submission.session(), submission.executor(), () -> liveExecutorRegistry.startExecution(lease),
                    () -> {
                        boolean drained = awaitQueueDrain(queue);
                        if (executionClaim != null && (!drained || lease.queuedInputCount() > 0)
                                && recovery != null) {
                            recovery.recover(executionClaim);
                        }
                        liveExecutorRegistry.executorExited(lease);
                    }, lease, executionClaim);
        } catch (RuntimeException | Error failure) {
            liveExecutorRegistry.executorExited(lease);
            throw failure;
        }
    }

    private EnhancedRunnable registerAndExecuteAgentAsync(String taskId, RequestContext requestContext, EventQueue queue,
            EnhancedRunnable.DoneCallback doneCallback, @Nullable LiveInputSession liveInputSession,
            @Nullable AgentExecutor fixedExecutor, @Nullable BooleanSupplier beforeExecution,
            @Nullable Runnable afterExecution, LiveExecutorRegistry.@Nullable Lease liveLease) {
        return registerAndExecuteAgentAsync(taskId, requestContext, queue, doneCallback, liveInputSession,
                fixedExecutor, beforeExecution, afterExecution, liveLease, null);
    }

    private EnhancedRunnable registerAndExecuteAgentAsync(String taskId, RequestContext requestContext, EventQueue queue,
            EnhancedRunnable.DoneCallback doneCallback, @Nullable LiveInputSession liveInputSession,
            @Nullable AgentExecutor fixedExecutor, @Nullable BooleanSupplier beforeExecution,
            @Nullable Runnable afterExecution, LiveExecutorRegistry.@Nullable Lease liveLease,
            @Nullable ExecutionClaim executionClaim) {
        return registerAndExecuteAgentAsync(taskId, requestContext, queue, doneCallback, liveInputSession,
                fixedExecutor, beforeExecution, afterExecution, liveLease, executionClaim, null);
    }

    private EnhancedRunnable registerAndExecuteAgentAsync(String taskId, RequestContext requestContext, EventQueue queue,
            EnhancedRunnable.DoneCallback doneCallback, @Nullable LiveInputSession liveInputSession,
            @Nullable AgentExecutor fixedExecutor, @Nullable BooleanSupplier beforeExecution,
            @Nullable Runnable afterExecution, LiveExecutorRegistry.@Nullable Lease liveLease,
            @Nullable ExecutionClaim executionClaim,
            @Nullable AtomicReference<CompletableFuture<Void>> requestTracking) {
        LOGGER.debug("Registering agent execution for task {}, runningAgents.size() before: {}", taskId, runningAgents.size());
        logThreadStats("AGENT START");
        AgentExecutor resolvedExecutor = fixedExecutor != null
                ? fixedExecutor : resolveAgentExecutor(requestContext.getTenant());
        EnhancedRunnable runnable = new EnhancedRunnable() {
            @Override
            public void run() {
                AgentEmitter emitter = new AgentEmitter(requestContext, queue,
                        createExecutionProposalContext(requestContext, executionClaim), executionClaim,
                        executionClaimAuthority);
                try {
                    boolean startPermitted = beforeExecution != null
                            ? beforeExecution.getAsBoolean()
                            : executionClaim == null || executionClaimAuthority != null
                                    && executionClaimAuthority.startExecutionClaim(executionClaim);
                    if (!startPermitted) {
                        LOGGER.debug("Skipping executor entry for task {} because its exact claim was fenced", taskId);
                        if (liveInputSession != null) {
                            liveInputSession.stopAccepting();
                        }
                        return;
                    }
                    LOGGER.debug("Agent execution starting for task {}", taskId);
                    try {
                        invokeExecutor(resolvedExecutor, requestContext, emitter, liveInputSession);
                    } catch (A2AError e) {
                        // Log A2A errors at WARN level with full stack trace
                        // These are expected business errors but should be tracked
                        LOGGER.warn("Agent execution threw A2AError for task {}: {} - {}",
                            taskId, e.getClass().getSimpleName(), e.getMessage(), e);
                        enqueueErrorPreservingInterrupt(emitter, e);
                    } catch (RuntimeException e) {
                        // Log unexpected runtime exceptions at ERROR level
                        // These indicate bugs in agent implementation
                        LOGGER.error("Agent execution threw unexpected RuntimeException for task {}", taskId, e);
                        enqueueErrorPreservingInterrupt(emitter,
                                new InternalError("Agent execution failed: " + e.getMessage()));
                    } catch (Exception e) {
                        // Log other exceptions at ERROR level
                        LOGGER.error("Agent execution threw unexpected Exception for task {}", taskId, e);
                        enqueueErrorPreservingInterrupt(emitter,
                                new InternalError("Agent execution failed: " + e.getMessage()));
                    }
                } finally {
                    if (liveInputSession != null) {
                        // Execution lifetime ends independently of any observation attached to the task.
                        liveInputSession.stopAccepting();
                    }
                    // Executor threads are reused. Do not return an agent's interrupt to the pool.
                    Thread.interrupted();
                }
                LOGGER.debug("Agent execution completed for task {}", taskId);
                // The consumer (running on the Vert.x worker thread) handles queue lifecycle.
                // This avoids blocking agent-executor threads waiting for worker threads.
            }
        };

        // CRITICAL: Add callback BEFORE starting CompletableFuture to avoid race condition
        // If agent completes very fast, whenComplete can fire before caller adds callbacks
        runnable.addDoneCallback(doneCallback);

        // Mark as started to prevent further callback additions (enforced by runtime check)
        runnable.markStarted();

        // Install a live tracking future before a fast worker can finish and remove it.
        LiveExecutionControl liveControl = liveLease == null && executionClaim == null
                ? null : new LiveExecutionControl();
        CompletableFuture<Void> liveTrackingFuture = afterExecution == null ? null
                : liveControl == null ? new CompletableFuture<>() : new LiveWorkerCompletion(liveControl);

        CompletableFuture<Void> cf;
        try {
            // Apply transport-provided execution wrapper (e.g. gRPC context fork for cancellation isolation).
            @SuppressWarnings("unchecked")
            java.util.function.UnaryOperator<Runnable> wrapper = requestContext.getCallContext() != null
                    ? (java.util.function.UnaryOperator<Runnable>) requestContext.getCallContext().getState()
                            .get(ServerCallContext.EXECUTION_WRAPPER_KEY)
                    : null;
            Runnable wrappedRunnable = wrapper != null ? wrapper.apply(runnable) : runnable;

            if (liveTrackingFuture != null) {
                CompletableFuture<Void> exactTrackingFuture = liveTrackingFuture;
                if (requestTracking != null) {
                    requestTracking.set(exactTrackingFuture);
                }
                exactTrackingFuture.whenComplete((v, err) -> finishAgentExecution(taskId, runnable, err,
                        exactTrackingFuture, afterExecution, executionClaim));
                boolean installed;
                if (liveLease == null) {
                    runningAgents.put(taskId, exactTrackingFuture);
                    installed = true;
                } else {
                    installed = liveExecutorRegistry.installTracking(liveLease, runningAgents, exactTrackingFuture);
                }
                if (!installed) {
                    if (liveInputSession != null) {
                        liveInputSession.stopAccepting();
                    }
                    if (afterExecution != null) {
                        afterExecution.run();
                    }
                    runnable.invokeDoneCallbacks();
                    return runnable;
                }
                executor.execute(() -> {
                    try {
                        wrappedRunnable.run();
                        exactTrackingFuture.complete(null);
                    } catch (Throwable failure) {
                        exactTrackingFuture.completeExceptionally(failure);
                    }
                });
                cf = exactTrackingFuture;
            } else {
                cf = CompletableFuture.runAsync(wrappedRunnable, executor)
                        .whenComplete((v, err) -> finishAgentExecution(taskId, runnable, err, null, null, null));
                runningAgents.put(taskId, cf);
            }
        } catch (RuntimeException | Error failure) {
            if (liveTrackingFuture != null) {
                runningAgents.remove(taskId, liveTrackingFuture);
                if (afterExecution != null) {
                    if (executionClaim != null && liveLease == null) {
                        // Submission failed after this request installed its exact child. Detach
                        // it before the failure finalizer releases the ordinary claim.
                        closeSetupFailureChild(queue, failure);
                        runCleanupPreservingFailure(failure, afterExecution);
                    } else {
                        afterExecution.run();
                    }
                }
            }
            throw failure;
        }
        LOGGER.debug("Registered agent for task {}, runningAgents.size() after: {}", taskId, runningAgents.size());
        return runnable;
    }

    void cancelRunningAgent(String taskId) {
        Optional.ofNullable(runningAgents.get(taskId)).ifPresent(cf -> cf.cancel(true));
    }

    private void finishAgentExecution(String taskId, EnhancedRunnable runnable, @Nullable Throwable failure,
            @Nullable CompletableFuture<Void> exactTrackingFuture, @Nullable Runnable afterExecution,
            @Nullable ExecutionClaim executionClaim) {
        if (failure != null) {
            LOGGER.error("Agent execution failed for task {}", taskId, failure);
            runnable.setError(failure);
        }
        try {
            // Queue lifecycle is managed by EventConsumer.consumeAll(), which closes on final events.
            if (executionClaim == null) {
                mainEventBusProcessor.clearInitialMessageAfterEvents(taskId);
            }
            logThreadStats("AGENT COMPLETE END");
        } finally {
            if (exactTrackingFuture != null) {
                runningAgents.remove(taskId, exactTrackingFuture);
            }
            try {
                if (afterExecution != null) {
                    afterExecution.run();
                }
            } catch (RuntimeException | Error cleanupFailure) {
                LOGGER.error("Live executor cleanup failed for task {}", taskId, cleanupFailure);
            } finally {
                runnable.invokeDoneCallbacks();
            }
        }
    }

    /** The existing submission seam keeps ordinary dispatch legacy-shaped and enables explicit live opt-in. */
    static void invokeExecutor(AgentExecutor resolvedExecutor, RequestContext requestContext, AgentEmitter emitter,
            @Nullable LiveInputSession liveInputSession) throws A2AError {
        if (liveInputSession == null) {
            resolvedExecutor.execute(requestContext, emitter);
        } else if (resolvedExecutor instanceof LiveAgentExecutor liveExecutor) {
            liveExecutor.executeLive(requestContext, emitter, liveInputSession);
        } else {
            throw new IllegalStateException("live input requires a LiveAgentExecutor");
        }
    }

    /** Cancellation notification is independent from completion of the actual worker. */
    private static final class LiveExecutionControl {
        private final CompletableFuture<Void> cancellationSignal = new CompletableFuture<>();

        boolean signalCancellation() {
            return cancellationSignal.complete(null);
        }
    }

    /** A cancel request signals the live execution but cannot complete its worker-tracking future. */
    private static final class LiveWorkerCompletion extends CompletableFuture<Void> {
        private final LiveExecutionControl control;

        LiveWorkerCompletion(LiveExecutionControl control) {
            this.control = control;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return control.signalCancellation();
        }
    }

    private void enqueueErrorPreservingInterrupt(AgentEmitter emitter, A2AError error) {
        boolean wasInterrupted = Thread.interrupted();
        int retries = 0;
        try {
            while (true) {
                try {
                    emitter.tryFailWithTimeout(error, ERROR_ENQUEUE_TIMEOUT_SECONDS, SECONDS);
                    return;
                } catch (EventQueue.EnqueueTimeoutException e) {
                    // Queue stayed full for the entire timeout window — the infrastructure is
                    // under severe backpressure and we cannot deliver the terminal error event.
                    // Log and return so the agent thread exits cleanly; the EventConsumer will
                    // eventually close the stream via its normal timeout path.
                    LOGGER.warn("Timed out after {} s enqueueing error event for task after {} attempt(s) — task may not receive terminal status",
                            ERROR_ENQUEUE_TIMEOUT_SECONDS, retries + 1);
                    return;
                } catch (EventQueue.EnqueueInterruptedException e) {
                    wasInterrupted = true;
                    if (retries >= MAX_INTERRUPTED_ERROR_ENQUEUE_RETRIES) {
                        LOGGER.warn("Interrupted {} time(s) enqueueing error event for task — task may not receive terminal status",
                                retries + 1);
                        return;
                    }
                    retries++;
                    wasInterrupted |= Thread.interrupted();
                }
            }
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private CompletableFuture<Void> cleanupProducer(@Nullable CompletableFuture<Void> agentFuture, @Nullable CompletableFuture<Void> consumptionFuture, String taskId, EventQueue queue, boolean isStreaming) {
        LOGGER.debug("Starting cleanup for task {} (streaming={})", taskId, isStreaming);
        logThreadStats("CLEANUP START");

        if (agentFuture == null) {
            LOGGER.debug("No running agent found for task {}, cleanup complete", taskId);
            return CompletableFuture.completedFuture(null);
        }

        // Wait for BOTH agent AND consumption to complete before cleanup
        // This ensures TaskStore is fully updated before we check task finalization
        CompletableFuture<Void> bothComplete = agentFuture;
        if (consumptionFuture != null) {
            bothComplete = CompletableFuture.allOf(agentFuture, consumptionFuture);
            LOGGER.debug("Cleanup will wait for both agent and consumption to complete for task {}", taskId);
        }

        return bothComplete.whenComplete((v, t) -> {
            if (t != null) {
                LOGGER.debug("Agent/consumption completed with error for task {}", taskId, t);
            } else {
                LOGGER.debug("Agent and consumption both completed successfully for task {}", taskId);
            }

            if (isStreaming) {
                // For streaming: EventConsumer handles queue closure via agentCompleted flag
                // When agent completes, EventConsumer.agentCompleted is set to true via agent done callback
                // EventConsumer drains remaining events from ChildQueue (waiting for MainEventBusProcessor)
                // After poll timeout with agentCompleted=true, EventConsumer closes queue and completes stream
                // This avoids race condition where cleanup closes queue before MainEventBusProcessor distributes events
                LOGGER.debug("Streaming call for task {}: queue lifecycle managed by EventConsumer (agentCompleted flag)", taskId);
            } else {
                // For non-streaming: close the ChildQueue directly
                // No EventConsumer polling, so we must close explicitly
                // This triggers MainQueue.childClosing() which handles cleanup and poison pill generation
                LOGGER.debug("Non-streaming call, closing ChildQueue for task {} (immediate=false, notifyParent=true)", taskId);
                queue.close(false, true);
            }

            // For replicated environments, the poison pill is now sent via CDI events
            // When JpaDatabaseTaskStore.save() persists a final task, it fires TaskFinalizedEvent
            // ReplicatedQueueManager.onTaskFinalized() observes AFTER_SUCCESS and sends poison pill
            // This guarantees the transaction is committed before the poison pill is sent
            LOGGER.debug("Queue cleanup completed for task {}", taskId);

            logThreadStats("CLEANUP END");
        });
    }

    /**
     * Treats a blank {@code taskId}/{@code contextId} on the message the same as absent.
     * <p>
     * Proto3 scalar fields have no wire-level presence, so a client that never set these
     * fields and a client that explicitly set them to {@code ""} are indistinguishable once
     * the message crosses a transport that always serializes them (see {@code emptyToNull} in
     * {@code A2ACommonFieldMapper} for the equivalent normalization on the gRPC mapping path).
     * Without this, a blank {@code taskId} is mistaken for a reference to an existing task
     * with id {@code ""} instead of a request to start a new task.
     */
    private static MessageSendParams normalizeBlankIds(MessageSendParams params) {
        Message message = params.message();
        String taskId = message.taskId();
        String contextId = message.contextId();
        boolean blankTaskId = taskId != null && taskId.isEmpty();
        boolean blankContextId = contextId != null && contextId.isEmpty();
        if (!blankTaskId && !blankContextId) {
            return params;
        }

        Message normalizedMessage = Message.builder(message)
                .taskId(blankTaskId ? null : taskId)
                .contextId(blankContextId ? null : contextId)
                .build();
        return MessageSendParams.builder()
                .message(normalizedMessage)
                .configuration(params.configuration())
                .metadata(params.metadata())
                .tenant(params.tenant())
                .build();
    }

    @SuppressWarnings("NullAway") // shouldAddPushInfo guarantees pushConfigStore != null
    private MessageSendSetup initMessageSend(MessageSendParams params, List<TaskArtifactUpdateEvent> artifactUpdates,
            ServerCallContext context, @Nullable ExecutionClaim executionClaim) throws A2AError {
        if (params.message().role() != Message.Role.ROLE_USER) {
            throw new InvalidParamsError("Client message role must be ROLE_USER");
        }
        Task task = authorizeTaskAccess(params, context);
        TaskSnapshot taskSnapshot = task != null && taskStore instanceof AtomicTaskStore atomicStore
                ? atomicStore.readSnapshot(task.id()) : null;
        if (task != null && taskStore instanceof AtomicTaskStore && taskSnapshot == null) {
            throw new TaskNotFoundError();
        }
        if (taskSnapshot != null) {
            task = taskSnapshot.task();
        }
        if (shouldAddPushInfo(params)) {
            // Reject an invalid delivery version (explicit, else the request's) before any task, input or agent work.
            String version = params.configuration().taskPushNotificationConfig().protocolVersion();
            WebhookDeliveryVersion.validateExplicit(version != null ? version : deliveryRequestVersion(context));
        }
        MessageSendParams requestParams = task == null ? params : normalizeRequestParamsForTask(params, task);

        RequestContext requestContext = requestContextBuilder.get()
                .setParams(requestParams)
                .setTaskId(requestParams.message().taskId())
                .setContextId(task != null ? task.contextId() : requestParams.message().contextId())
                .setTenant(requestParams.tenant())
                .setTask(task)
                .setTaskSnapshot(taskSnapshot)
                .setServerCallContext(context)
                .build();

        String taskId = Objects.requireNonNull(requestContext.getTaskId());
        boolean atomic = taskStore instanceof AtomicTaskStore;

        TaskManager taskManager = new TaskManager(
                taskId,
                requestContext.getContextId(),
                taskStore,
                requestParams.message());

        if (task != null && atomic) {
            task = commitExistingTaskInput(params, requestParams, artifactUpdates, task, context, executionClaim);
            taskSnapshot = ((AtomicTaskStore) taskStore).readSnapshot(task.id());
            if (taskSnapshot == null) {
                throw new TaskNotFoundError();
            }
            task = taskSnapshot.task();
            requestContext = requestContextBuilder.get()
                    .setParams(requestParams)
                    .setTask(task)
                    .setTaskSnapshot(taskSnapshot)
                    .setContextId(task.contextId())
                    .setTenant(requestParams.tenant())
                    .setServerCallContext(context)
                    .build();
        } else if (task != null) {
            LOGGER.debug("Found task updating with message {}", params.message());
            if (shouldAddPushInfo(params)) {
                // Enroll first so a rejected delivery version (e.g. conflicting with the stored one) leaves the task untouched.
                LOGGER.debug("Adding push info");
                String version = deliveryRequestVersion(context);
                pushConfigStore.setInfo(TaskPushNotificationConfig.builder(params.configuration().taskPushNotificationConfig())
                        .taskId(task.id()).build(), version);
            }
            task = taskManager.updateWithMessage(params.message(), task);
            requestContext = requestContextBuilder.get()
                    .setParams(requestParams)
                    .setTask(task)
                    .setContextId(task.contextId())
                    .setTenant(requestParams.tenant())
                    .setServerCallContext(context)
                    .build();
        }

        OpeningTaskInput opening = null;
        if (task == null && atomic) {
            Message openingMessage = Objects.requireNonNull(requestContext.getMessage());
            PendingTaskInput pending = new PendingTaskInput(openingMessage, artifactUpdates,
                    requestParams.configuration(), requestParams.metadata(),
                    new PendingTaskInput.Admission(taskId, requestContext.getContextId(), requestParams.tenant(),
                            true, userArtifactsEnabled(context)));
            String version = deliveryRequestVersion(context);
            opening = new OpeningTaskInput(pending, shouldAddPushInfo(requestParams)
                    ? () -> taskEnrollment().enrollNewTask(
                            requestParams.configuration().taskPushNotificationConfig(), taskId, version)
                    : null);
            requestContext = requestContext.withOpeningTaskInput(opening);
        }

        return new MessageSendSetup(taskManager, task, requestContext, opening);
    }

    /** Hands the request-local opening input to this request's own queue view, if it can retain it. */
    private static void retainOpening(EventQueue queue, MessageSendSetup mss) {
        OpeningTaskInput opening = mss.opening();
        if (opening != null) {
            queue.retainOpeningInput(opening);
        }
    }

    /**
     * Registers publication recovery for a streaming send's own child queue, before the agent starts. As for a
     * subscription, the delivery gate is installed first and the authoritative generation {@code G} is read only
     * afterwards, so a commit racing the attach and later than {@code G} is delivered once. No snapshot is added to
     * the stream: {@code G} only sets the watermark, so a concurrent commit at or below {@code G} that reached the
     * queue after the tap would be lost; the stream is then closed with the resynchronization failure (call
     * GetTask) instead. A new task has no committed generation yet, so its watermark is zero and its opening batch is
     * delivered from generation one.
     *
     * @return the completed attachment, or {@code null} when publication recovery is not installed
     */
    private PublicationReconciler.@Nullable Attachment observeSendStream(EventQueue queue, MessageSendSetup mss,
            String queueTaskId) {
        PublicationReconciler reconciler = publicationReconciler;
        if (reconciler == null) {
            return null;
        }
        PublicationReconciler.Attachment attachment;
        try {
            attachment = reconciler.attach(queue);
        } catch (RuntimeException | Error failure) {
            queue.close(true);
            throw failure;
        }
        try {
            long covered = 0;
            if (mss.task() != null) {
                Task snapshot = TaskManager.readAuthoritativeTask(taskStore, queueTaskId);
                if (snapshot == null) {
                    throw new TaskNotFoundError();
                }
                covered = snapshot.generation();
            }
            attachment.completeWithoutSnapshot(covered);
            return attachment;
        } catch (RuntimeException | Error failure) {
            attachment.detach();
            throw failure;
        }
    }

    /** Artifact-only input to an existing task: one guarded atomic commit, no executor invocation. */
    @SuppressWarnings("NullAway")
    private EventKind commitArtifactOnlyInput(SendInputParams params, ServerCallContext context) throws A2AError {
        TaskArtifactUpdateEvent first = params.artifactUpdates().get(0);
        String requestedTaskId = first.taskId();
        validateRequiredId(context, "taskId", requestedTaskId);
        enforceWrite(context, requestedTaskId, TaskOperation.MESSAGE_SEND);
        if (!(taskStore instanceof AtomicTaskStore atomicStore)) {
            throw new UnsupportedOperationError();
        }
        TaskSnapshot snapshot = atomicStore.readSnapshot(requestedTaskId);
        if (snapshot == null) {
            throw new TaskNotFoundError();
        }
        Task task = snapshot.task();
        PendingTaskInput pending = new PendingTaskInput(null, params.artifactUpdates(), params.configuration(),
                params.metadata(), new PendingTaskInput.Admission(task.id(), task.contextId(), params.tenant(), true,
                        userArtifactsEnabled(context)));
        ExecutionClaimAuthority authority = executionClaimAuthority;
        boolean excludeLiveClaim = authority != null && authority.artifactOnlyClaimArbitrationEnabled();
        try {
            Task committed = mainEventBusProcessor.commitAndPublish(task.id(),
                    current -> TaskMutationPlanner.planInput(current, pending, MutationOrigin.USER), null,
                    excludeLiveClaim)
                    .snapshot().task();
            recordOwnershipIfNeeded(context, task.id(), TaskOperation.MESSAGE_SEND);
            MessageSendConfiguration config = params.configuration();
            return TaskReadProjection.project(committed, config == null ? null : config.historyLength(),
                    config == null ? null : config.timelineLength());
        } catch (ExecutionClaimConflictException conflict) {
            throw new UnsupportedOperationError();
        } catch (TaskMutationNotCommittedException | TaskMutationOutcomeUnknownException failure) {
            throw toInternalError(failure);
        }
    }

    /** Whether the configured stores share one verified transaction for combined live input enrollment. */
    private boolean combinedInputSupported() {
        CombinedInputEnrollment enrollment = combinedInputEnrollment;
        return enrollment != null && enrollment.supportsCombinedInput(pushConfigStore);
    }

    private static boolean userArtifactsEnabled(@Nullable ServerCallContext context) {
        EffectiveAgentCard card = context != null ? context.getEffectiveAgentCard() : null;
        return card != null && card.card().capabilities().userArtifacts();
    }

    private TaskEnrollmentCoordinator taskEnrollment() {
        TaskEnrollmentCoordinator coordinator = enrollmentCoordinator;
        if (coordinator == null) {
            synchronized (this) {
                coordinator = enrollmentCoordinator;
                if (coordinator == null) {
                    coordinator = new TaskEnrollmentCoordinator(pushConfigStore, java.time.Clock.systemUTC(),
                            java.time.Duration.ofMinutes(5));
                    enrollmentCoordinator = coordinator;
                }
            }
        }
        return coordinator;
    }

    /**
     * Commits guarded input for an existing task. Webhook enrollment precedes the input commit; if the
     * input then fails, the visible enrollment is reported rather than deleted or restored, since a
     * concurrent configuration update may have changed it.
     */
    @SuppressWarnings("NullAway")
    private Task commitExistingTaskInput(MessageSendParams params, MessageSendParams requestParams,
            List<TaskArtifactUpdateEvent> artifactUpdates, Task task, ServerCallContext context,
            @Nullable ExecutionClaim executionClaim) throws A2AError {
        PendingTaskInput pending = new PendingTaskInput(requestParams.message(), artifactUpdates,
                requestParams.configuration(), requestParams.metadata(),
                new PendingTaskInput.Admission(task.id(), task.contextId(), requestParams.tenant(), true,
                        userArtifactsEnabled(context)));
        if (executionClaim != null) {
            java.util.concurrent.atomic.AtomicReference<TaskEnrollmentCoordinator.Enrollment> enrollment =
                    new java.util.concurrent.atomic.AtomicReference<>();
            MainEventBusProcessor.ClaimedWriteLifecycle lifecycle = new MainEventBusProcessor.ClaimedWriteLifecycle() {
                @Override
                public void beforeMutation() {
                    if (shouldAddPushInfo(params)) {
                        String version = deliveryRequestVersion(context);
                        enrollment.set(taskEnrollment().enrollExistingTask(
                                params.configuration().taskPushNotificationConfig(), task.id(), version));
                    }
                }

                @Override
                public void committed() {
                    TaskEnrollmentCoordinator.Enrollment current = enrollment.get();
                    if (current != null) {
                        current.taskCommitted();
                    }
                }

                @Override
                public void notCommitted(Throwable failure) {
                    TaskEnrollmentCoordinator.Enrollment current = enrollment.get();
                    if (current != null) {
                        current.taskNotCommitted();
                    }
                }

                @Override
                public void outcomeUnknown(TaskMutationOutcomeUnknownException failure) {
                    TaskEnrollmentCoordinator.Enrollment current = enrollment.get();
                    if (current != null) {
                        current.outcomeUnknown();
                    }
                }
            };
            try {
                return mainEventBusProcessor.commitAndPublish(task.id(),
                        current -> TaskMutationPlanner.planInput(current, pending, MutationOrigin.USER),
                        executionClaim, lifecycle).snapshot().task();
            } catch (A2AError | TaskMutationNotCommittedException failure) {
                TaskEnrollmentCoordinator.Enrollment current = enrollment.get();
                if (current == null) {
                    throw failure instanceof A2AError error ? error : toInternalError(failure);
                }
                throw current.partialEffectError(failure, false);
            } catch (TaskMutationOutcomeUnknownException failure) {
                TaskEnrollmentCoordinator.Enrollment current = enrollment.get();
                A2AError response = current == null ? toInternalError(failure)
                        : current.partialEffectError(failure, true);
                ExecutionClaimAuthority claimAuthority = executionClaimAuthority;
                if (claimAuthority != null) {
                    ProcessLocalExecutionRecovery.recoverAfterUnknownOutcome(claimAuthority, executionClaim);
                }
                throw response;
            } catch (java.util.concurrent.CompletionException publicationFailure) {
                Throwable cause = publicationFailure.getCause() != null
                        ? publicationFailure.getCause() : publicationFailure;
                TaskEnrollmentCoordinator.Enrollment current = enrollment.get();
                if (current == null) {
                    throw toInternalError(cause);
                }
                throw current.partialEffectError(cause, true);
            }
        }

        TaskEnrollmentCoordinator.Enrollment enrollment = null;
        if (shouldAddPushInfo(params)) {
            String version = deliveryRequestVersion(context);
            enrollment = taskEnrollment().enrollExistingTask(
                    params.configuration().taskPushNotificationConfig(), task.id(), version);
        }
        try {
            return mainEventBusProcessor.commitAndPublish(task.id(),
                    current -> TaskMutationPlanner.planInput(current, pending, MutationOrigin.USER), executionClaim)
                    .snapshot().task();
        } catch (A2AError | TaskMutationNotCommittedException | TaskMutationOutcomeUnknownException failure) {
            if (enrollment == null) {
                throw failure instanceof A2AError error ? error : toInternalError(failure);
            }
            throw enrollment.partialEffectError(failure, failure instanceof TaskMutationOutcomeUnknownException);
        } catch (java.util.concurrent.CompletionException publicationFailure) {
            // The input committed but ordered publication failed: the commit cannot be claimed as not-committed.
            Throwable cause = publicationFailure.getCause() != null ? publicationFailure.getCause() : publicationFailure;
            if (enrollment == null) {
                throw toInternalError(cause);
            }
            throw enrollment.partialEffectError(cause, true);
        }
    }

    private static InternalError toInternalError(Throwable failure) {
        return new InternalError(failure.getMessage() == null ? "Task input did not commit" : failure.getMessage());
    }

    private ExecutionProposalContext createExecutionProposalContext(RequestContext requestContext,
            @Nullable ExecutionClaim executionClaim) {
        ExecutorSubmissionService service = new ExecutorSubmissionService(
                ExecutorSubmissionService.forTaskStore(taskStore, executionClaim), requestContext,
                java.time.Duration.ofMillis(proposalAdmissionTimeoutMillis),
                java.time.Duration.ofMillis(proposalResultObservationTimeoutMillis));
        return new ExecutionProposalContext(requestContext, service);
    }

    private static void requirePositiveProposalTimeout(int value, String setting) {
        if (value <= 0) {
            throw new IllegalArgumentException(setting + " must be positive");
        }
    }

    AgentExecutor resolveAgentExecutor(@Nullable String tenant) {
        if (agentExecutorRouter != null) {
            return agentExecutorRouter.resolve(tenant);
        }
        if (agentExecutor == null) {
            throw new IllegalStateException(
                    "No AgentExecutor available. Either provide an unqualified AgentExecutor "
                    + "CDI bean, or add the multitenancy extension (a2a-java-sdk-extras-multitenancy) "
                    + "which provides an AgentExecutorRouter for @Tenant-qualified beans.");
        }
        return agentExecutor;
    }

    @Override
    public void authorizeTaskAccess(@Nullable String requestedTaskId, ServerCallContext context, TaskOperation operation) throws A2AError {
        if (requestedTaskId == null || requestedTaskId.isEmpty()) {
            return;
        }
        String taskId = Assert.checkNotNullParam("requestedTaskId", requestedTaskId);
        if (taskId.isBlank()) {
            throw new InvalidParamsError("taskId is required");
        }
        enforceRead(context, taskId, operation);
        Task task = taskStore.get(taskId);
        if (task == null) {
            throw new TaskNotFoundError();
        }

        if (task.status().state().isFinal()) {
            throw new UnsupportedOperationError(null, String.format(
                    "Cannot send message to task %s: task is in terminal state %s and cannot accept further messages",
                    task.id(), task.status().state()), null);
        }
    }

    private @Nullable Task authorizeTaskAccess(MessageSendParams params, ServerCallContext context) throws A2AError {
        String requestedTaskId = params.message().taskId();
        if (requestedTaskId == null) {
            return null;
        }

        Task task = taskStore.get(requestedTaskId);
        if (task == null) {
            throw new TaskNotFoundError();
        }

        // Check if strict context validation is enabled (default true for v1.0 behavior)
        // Context might be null in unit tests
        boolean strictValidation = true;
        if (context != null) {
            Object strictValidationObj = context.getState().get(ServerCallContext.STRICT_CONTEXT_VALIDATION_KEY);
            if (strictValidationObj instanceof Boolean) {
                strictValidation = (Boolean) strictValidationObj;
            }
        }

        String messageContextId = params.message().contextId();
        if (strictValidation && messageContextId != null && !messageContextId.equals(task.contextId())) {
            throw new InvalidParamsError(String.format(
                    "Message has a mismatched context ID (Task %s has contextId %s but message has contextId %s)",
                    task.id(), task.contextId(), messageContextId));
        }

        if (task.status().state().isFinal()) {
            throw new UnsupportedOperationError(null, String.format(
                    "Cannot send message to task %s: task is in terminal state %s and cannot accept further messages",
                    task.id(), task.status().state()), null);
        }

        return task;
    }

    private MessageSendParams normalizeRequestParamsForTask(MessageSendParams params, Task task) {
        if (Objects.equals(params.message().taskId(), task.id())
                && Objects.equals(params.message().contextId(), task.contextId())) {
            return params;
        }

        Message updatedMessage = Message.builder(params.message())
                .taskId(task.id())
                .contextId(task.contextId())
                .build();
        return MessageSendParams.builder()
                .message(updatedMessage)
                .configuration(params.configuration())
                .metadata(params.metadata())
                .tenant(params.tenant())
                .build();
    }

    /**
     * Log current thread and resource statistics for debugging.
     * Uses dedicated {@link #THREAD_STATS_LOGGER} for independent logging control.
     * Only logs when DEBUG level is enabled. Call this from debugger or add strategic
     * calls during investigation. In production with INFO logging, this is a no-op.
     * <p>
     * Enable independently with: {@code logging.level.org.a2aproject.sdk.server.diagnostics.ThreadStats=DEBUG}
     * </p>
     */
    @SuppressWarnings("unused")  // Used for debugging
    private void logThreadStats(String label) {
        // Early return if debug logging is not enabled to avoid overhead
        if (!THREAD_STATS_LOGGER.isDebugEnabled()) {
            return;
        }

        ThreadGroup rootGroup = Thread.currentThread().getThreadGroup();
        while (rootGroup.getParent() != null) {
            rootGroup = rootGroup.getParent();
        }
        int activeThreads = rootGroup.activeCount();

        // Count specific thread types
        Thread[] threads = new Thread[activeThreads * 2];
        int count = rootGroup.enumerate(threads);
        int eventConsumerThreads = 0;
        int agentExecutorThreads = 0;
        for (int i = 0; i < count; i++) {
            if (threads[i] != null) {
                String name = threads[i].getName();
                if (name.startsWith("a2a-event-consumer-")) {
                    eventConsumerThreads++;
                } else if (name.startsWith("a2a-agent-executor-")) {
                    agentExecutorThreads++;
                }
            }
        }

        THREAD_STATS_LOGGER.debug("=== THREAD STATS: {} ===", label);
        THREAD_STATS_LOGGER.debug("Total active threads: {}", activeThreads);
        THREAD_STATS_LOGGER.debug("EventConsumer threads: {}", eventConsumerThreads);
        THREAD_STATS_LOGGER.debug("AgentExecutor threads: {}", agentExecutorThreads);
        THREAD_STATS_LOGGER.debug("Running agents: {}", runningAgents.size());
        THREAD_STATS_LOGGER.debug("Queue manager active queues: {}", queueManager.getClass().getSimpleName());

        // List running agents
        if (!runningAgents.isEmpty()) {
            THREAD_STATS_LOGGER.debug("Running agent tasks:");
            runningAgents.forEach((taskId, future) ->
                THREAD_STATS_LOGGER.debug("  - Task {}: {}", taskId, future.isDone() ? "DONE" : "RUNNING")
            );
        }

        THREAD_STATS_LOGGER.debug("=== END THREAD STATS ===");
    }

    private record MessageSendSetup(TaskManager taskManager, @Nullable Task task, RequestContext requestContext,
            @Nullable OpeningTaskInput opening) {}
}
