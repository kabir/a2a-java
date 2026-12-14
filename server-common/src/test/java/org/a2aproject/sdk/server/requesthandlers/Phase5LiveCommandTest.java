package org.a2aproject.sdk.server.requesthandlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.LiveInputSession;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.AuthenticatedUser;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.auth.User;
import org.a2aproject.sdk.server.command.LiveCommand;
import org.a2aproject.sdk.server.command.LiveCommandAdapter;
import org.a2aproject.sdk.server.command.LiveCommandClock;
import org.a2aproject.sdk.server.command.LiveCommandLimits;
import org.a2aproject.sdk.server.command.LiveCommandReply;
import org.a2aproject.sdk.server.command.TransferableSubject;
import org.a2aproject.sdk.server.events.EventQueueUtil;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.LiveInput;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskMutationOutcomeUnknownException;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Focused core tests for the T03a remote command ingress/owner seam in server-common. The two
 * "nodes" are two handlers over one shared live-cohort task store, bridged by an injected
 * in-process test adapter that stands in for the private TLS command transport.
 */
class Phase5LiveCommandTest {

    private static final Instant T0 = Instant.parse("2026-12-15T00:00:00Z");
    private static final Duration SKEW = Duration.ofSeconds(1);
    private static final Duration BUDGET = Duration.ofSeconds(30);

    @Test
    void existingTaskInputOpenerForwardsToRemoteOwnerAndCommitsOnce() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("remote-opener");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner");
                NodeRig ingress = NodeRig.ingress(store, clock, "node-ingress", owner)) {
            LiveExecutorRegistry.Lease lease = owner.readyLease(task.id(), task.contextId());
            CompletableFuture<java.util.Optional<LiveInput>> read = lease.session().read().toCompletableFuture();
            assertFalse(read.isDone());

            try (LiveRequestExchange exchange = ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                LiveOpenResult open = exchange.open(LiveOpenParams.input(input(task, "remote-open-message")));

                assertEquals(1, ingress.adapter.sent.size(), "one command is dispatched");
                LiveCommand command = ingress.adapter.sent.get(0);
                assertEquals(task.id(), command.taskId());
                assertEquals("alice", command.subject().username());
                assertEquals("node-owner", ingress.adapter.lastRemoteNode);
                assertTrue(command.expiresAt().isAfter(clock.utcNow()), "expiry is minted in the future");
                assertEquals(clock.utcNow().plus(BUDGET).minus(SKEW), command.expiresAt(),
                        "expiry is minted once from the remaining budget minus the uncertainty bound");

                assertEquals(task.generation() + 1, open.generation());
                assertEquals(task.generation() + 1, open.lastGeneration());
                assertNotNull(open.baseline());
                assertEquals(store.readSnapshot(task.id()).task(), open.baseline());
            }

            Task committed = store.readSnapshot(task.id()).task();
            assertEquals(2, committed.generation());
            assertEquals(List.of("remote-open-message"), textParts(committed.history().get(0)));
            LiveInput delivered = read.get(2, TimeUnit.SECONDS).orElseThrow();
            assertEquals(ingress.adapter.sent.get(0).commandId(), delivered.commandId(),
                    "the owner's mailbox receives the exact command ID");
            assertEquals(new LiveInput.BatchRange(2, 2), delivered.batchRange());
            assertEquals(0, lease.queuedInputCount());
            assertEquals(1, owner.handler.liveCommandCacheSizeForTest(), "the committed record is retained");
        }
    }

    @Test
    void boundExchangeSubmitInputForwardsToRemoteOwner() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("remote-submit");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner");
                NodeRig ingress = NodeRig.ingress(store, clock, "node-ingress", owner)) {
            owner.readyLease(task.id(), task.contextId());

            try (LiveRequestExchange exchange = ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                exchange.open(LiveOpenParams.subscribe(new ObserveTaskParams(task.id(), null, null)));
                LiveAcceptanceResult accepted = exchange.submitInput(input(task, "remote-submit-message"));

                assertEquals(1, ingress.adapter.sent.size());
                assertEquals(task.generation() + 1, accepted.snapshot().generation());
                assertEquals(new LiveInput.BatchRange(2, 2), accepted.batchRange());
                assertEquals(List.of("remote-submit-message"),
                        textParts(store.readSnapshot(task.id()).task().history().get(0)));
            }
        }
    }

    @Test
    void localReadyOwnerShortCircuitsWithoutForwarding() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("local-short-circuit");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig node = NodeRig.owner(store, clock, "node-owner")) {
            node.readyLease(task.id(), task.contextId());
            try (LiveRequestExchange exchange = node.handler.onOpenLiveExchange(authenticated("alice"))) {
                LiveOpenResult open = exchange.open(LiveOpenParams.input(input(task, "local-message")));
                assertEquals(2, open.generation());
            }
            assertEquals(0, node.adapter.sent.size(), "a local ready owner never forwards");
            assertEquals(0, node.handler.liveCommandCacheSizeForTest());
        }
    }

    @Test
    void noAdapterPreservesTheRequestLocalUnavailableBehavior() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("no-adapter");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner");
                NodeRig ingress = NodeRig.ingressWithoutAdapter(store, clock)) {
            owner.readyLease(task.id(), task.contextId());
            try (LiveRequestExchange exchange = ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                assertThrows(UnsupportedOperationError.class,
                        () -> exchange.open(LiveOpenParams.input(input(task, "never-forwarded"))));
            }
            assertEquals(task, store.get(task.id()), "no side effect without an adapter");
        }
    }

    @Test
    void staleOwnerEpochIsRejectedWithoutAnySideEffect() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("stale-epoch");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner");
                NodeRig ingress = NodeRig.ingress(store, clock, "node-ingress", owner)) {
            owner.readyLease(task.id(), task.contextId());
            ExecutionClaim current = store.currentExecutionClaim(task.id());
            assertNotNull(current);

            // A command minted against a newer epoch than the local live owner is rejected exactly.
            LiveCommand stale = command(current.owner(), current.epoch() + 1, task, "stale-message");
            LiveCommandReply reply = owner.handler.receiveLiveCommand("node-ingress", stale);
            assertEquals(LiveCommandReply.Status.REJECTED, reply.status());
            assertEquals(LiveCommandReply.RejectionReason.STALE_OWNER, reply.rejection());
            assertEquals(task, store.get(task.id()), "a stale owner never mutates the task");

            // The same rejection reaches the ingress as the request-local unavailable outcome.
            ingress.adapter.forcedReply = command -> LiveCommandReply.rejected(command,
                    LiveCommandReply.RejectionReason.STALE_OWNER, "simulated stale owner");
            try (LiveRequestExchange exchange = ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                assertThrows(UnsupportedOperationError.class,
                        () -> exchange.open(LiveOpenParams.input(input(task, "stale-message"))));
            }
        }
    }

    @Test
    void expiredCommandIsRejectedBeforeCacheAdmissionMailboxOrMutation() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("expired-command");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner");
                NodeRig ingress = NodeRig.ingress(store, clock, "node-ingress", owner)) {
            LiveExecutorRegistry.Lease lease = owner.readyLease(task.id(), task.contextId());
            // The command is minted while healthy but reaches the owner past its admission threshold.
            ingress.adapter.beforeDeliver = command -> {
                clock.advance(BUDGET.minus(SKEW));
                return command;
            };

            try (LiveRequestExchange exchange = ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                assertThrows(UnsupportedOperationError.class,
                        () -> exchange.open(LiveOpenParams.input(input(task, "expired-message"))));
            }
            assertEquals(LiveCommandReply.RejectionReason.EXPIRED, ingress.adapter.replies.get(0).rejection());
            assertEquals(task, store.get(task.id()), "an expired command never mutates the task");
            assertEquals(0, owner.handler.liveCommandCacheSizeForTest(),
                    "expiry is enforced before cache admission");
            assertEquals(0, lease.queuedInputCount());
        }
    }

    @Test
    void duplicateObservesTheOriginalRecordAndExecutesOnlyOnce() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("duplicate-command");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner");
                NodeRig ingress = NodeRig.ingress(store, clock, "node-ingress", owner)) {
            owner.readyLease(task.id(), task.contextId());
            try (LiveRequestExchange exchange = ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                exchange.open(LiveOpenParams.subscribe(new ObserveTaskParams(task.id(), null, null)));
                exchange.submitInput(input(task, "once-message"));
            }
            LiveCommand original = ingress.adapter.sent.get(0);

            LiveCommandReply duplicate = owner.handler.receiveLiveCommand("node-ingress", original);
            assertEquals(LiveCommandReply.Status.COMMITTED, duplicate.status());
            assertEquals(2, store.readSnapshot(task.id()).task().generation(),
                    "the duplicate does not execute a second time");
            assertEquals(1, owner.handler.liveCommandCacheSizeForTest());

            LiveCommand sameIdDifferentPayload = new LiveCommand(original.commandId(), original.claimOwner(),
                    original.claimEpoch(), original.taskId(), original.contextId(), original.tenant(),
                    original.requestedProtocolVersion(), original.subject(),
                    input(task, "different-message"), original.expiresAt());
            LiveCommandReply invalid = owner.handler.receiveLiveCommand("node-ingress", sameIdDifferentPayload);
            assertEquals(LiveCommandReply.Status.REJECTED, invalid.status());
            assertEquals(LiveCommandReply.RejectionReason.DUPLICATE_COMMAND_ID, invalid.rejection());
            assertEquals(2, store.readSnapshot(task.id()).task().generation());
        }
    }

    @Test
    void completedRecordEvictsAtTheSafeHorizonAndTheDelayedCopyIsRejected() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("eviction-horizon");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner");
                NodeRig ingress = NodeRig.ingress(store, clock, "node-ingress", owner)) {
            owner.readyLease(task.id(), task.contextId());
            try (LiveRequestExchange exchange = ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                exchange.open(LiveOpenParams.subscribe(new ObserveTaskParams(task.id(), null, null)));
                exchange.submitInput(input(task, "first-message"));
            }
            LiveCommand original = ingress.adapter.sent.get(0);
            assertEquals(1, owner.handler.liveCommandCacheSizeForTest());

            // Reach the safe eviction threshold ownerUtcNow - S >= expiresAt and trigger a sweep.
            clock.advance(BUDGET.plus(SKEW));
            try (LiveRequestExchange exchange = ingress.handler.onOpenLiveExchange(authenticated("bob"))) {
                exchange.open(LiveOpenParams.subscribe(new ObserveTaskParams(task.id(), null, null)));
                exchange.submitInput(input(task, "second-message"));
            }
            assertEquals(1, owner.handler.liveCommandCacheSizeForTest(),
                    "only the new command's record remains after the original is evicted");

            // The identical delayed copy keeps the original expiry and is rejected even after eviction.
            LiveCommandReply delayed = owner.handler.receiveLiveCommand("node-ingress", original);
            assertEquals(LiveCommandReply.Status.REJECTED, delayed.status());
            assertEquals(LiveCommandReply.RejectionReason.EXPIRED, delayed.rejection());
            assertEquals(3, store.readSnapshot(task.id()).task().generation(),
                    "the delayed copy adds no execution effect");
            assertEquals(1, owner.handler.liveCommandCacheSizeForTest(), "the rejected copy leaves no record");
        }
    }

    @Test
    void ownerReauthorizationAppliesTheSamePolicyToTheForwardedSubject() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("reauthorized");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner", denyAlice());
                NodeRig ingress = NodeRig.ingress(store, clock, "node-ingress", owner)) {
            owner.readyLease(task.id(), task.contextId());
            try (LiveRequestExchange exchange = ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                assertThrows(TaskNotFoundError.class,
                        () -> exchange.open(LiveOpenParams.input(input(task, "denied-message"))));
            }
            assertEquals(task, store.get(task.id()), "an unauthorized forwarded subject never mutates the task");
        }
    }

    @Test
    void profileWithoutATransferableSubjectFailsClosedWithoutForwarding() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("non-transferable");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner");
                NodeRig ingress = NodeRig.ingress(store, clock, "node-ingress", owner)) {
            owner.readyLease(task.id(), task.contextId());
            ServerCallContext context = new ServerCallContext(new OpaqueUser("alice"), Map.of(), Set.of(), "1.1");
            try (LiveRequestExchange exchange = ingress.handler.onOpenLiveExchange(context)) {
                assertThrows(UnsupportedOperationError.class,
                        () -> exchange.open(LiveOpenParams.input(input(task, "opaque-message"))));
            }
            assertEquals(0, ingress.adapter.sent.size(), "no command is dispatched for an opaque subject");
            assertEquals(task, store.get(task.id()));
        }
    }

    @Test
    void unknownReplyPreservesUncertaintyAtTheIngress() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("unknown-outcome");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner");
                NodeRig ingress = NodeRig.ingress(store, clock, "node-ingress", owner)) {
            owner.readyLease(task.id(), task.contextId());
            ingress.adapter.forcedReply =
                    command -> LiveCommandReply.unknown(command, "simulated reply loss after dispatch");
            try (LiveRequestExchange exchange = ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                assertThrows(TaskMutationOutcomeUnknownException.class,
                        () -> exchange.open(LiveOpenParams.input(input(task, "uncertain-message"))));
            }
        }
    }

    @Test
    void unattestedDefaultClockFallbackFailsClosedForNewCommands() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("default-clock");
        store.save(task, false);
        // No clock is injected: the handler falls back to LiveCommandClock.systemUtc(), which never
        // reports synchronization health, so new remote-command admission fails closed.
        try (NodeRig owner = NodeRig.ownerWithoutInjectedClock(store, "node-owner")) {
            owner.readyLease(task.id(), task.contextId());
            ExecutionClaim current = store.currentExecutionClaim(task.id());
            assertNotNull(current);
            LiveCommandReply reply = owner.handler.receiveLiveCommand("node-ingress",
                    command(current.owner(), current.epoch(), task, "default-clock-message"));
            assertEquals(LiveCommandReply.Status.REJECTED, reply.status());
            assertEquals(LiveCommandReply.RejectionReason.CLOCK_UNSYNCHRONIZED, reply.rejection());
            assertEquals(task, store.get(task.id()));
            assertEquals(0, owner.handler.liveCommandCacheSizeForTest(),
                    "no record is admitted on the unattested default clock");
        }
    }

    @Test
    void unsynchronizedOwnerClockFailsClosedForNewCommands() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("unsynchronized");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner");
                NodeRig ingress = NodeRig.ingress(store, clock, "node-ingress", owner)) {
            owner.readyLease(task.id(), task.contextId());
            ExecutionClaim current = store.currentExecutionClaim(task.id());
            assertNotNull(current);
            clock.synchronizedClock = false;
            try {
                LiveCommandReply reply = owner.handler.receiveLiveCommand("node-ingress",
                        command(current.owner(), current.epoch(), task, "unhealthy-clock-message"));
                assertEquals(LiveCommandReply.Status.REJECTED, reply.status());
                assertEquals(LiveCommandReply.RejectionReason.CLOCK_UNSYNCHRONIZED, reply.rejection());
                assertEquals(task, store.get(task.id()));
                assertEquals(0, owner.handler.liveCommandCacheSizeForTest(),
                        "no record is admitted without clock health");
            } finally {
                clock.synchronizedClock = true;
            }
        }
    }

    @Test
    void fullCacheDeclinesNewCommandsBeforeReservation() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("cache-full");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        LiveCommandLimits small = new LiveCommandLimits(2, 2, 1, BUDGET);
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner", null, small);
                NodeRig ingress = NodeRig.ingress(store, clock, "node-ingress", owner, small)) {
            owner.readyLease(task.id(), task.contextId());
            try (LiveRequestExchange exchange = ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                exchange.open(LiveOpenParams.subscribe(new ObserveTaskParams(task.id(), null, null)));
                exchange.submitInput(input(task, "first-message"));
                // The first record is still inside its retention horizon, so a new command is declined.
                assertThrows(UnsupportedOperationError.class,
                        () -> exchange.submitInput(input(task, "second-message")));
            }
            assertEquals(2, store.readSnapshot(task.id()).task().generation(),
                    "the declined command has no side effect");
            assertEquals(1, owner.handler.liveCommandCacheSizeForTest());
        }
    }

    @Test
    void ingressWithoutClockHealthDeclinesToDispatch() {
        InMemoryTaskStore store = new InMemoryTaskStore(true);
        Task task = active("ingress-clock");
        store.save(task, false);
        MutableClock clock = new MutableClock();
        try (NodeRig owner = NodeRig.owner(store, clock, "node-owner");
                NodeRig ingress = NodeRig.ingress(store, clock, "node-ingress", owner)) {
            owner.readyLease(task.id(), task.contextId());
            clock.synchronizedClock = false;
            try {
                try (LiveRequestExchange exchange =
                        ingress.handler.onOpenLiveExchange(authenticated("alice"))) {
                    assertThrows(UnsupportedOperationError.class,
                            () -> exchange.open(LiveOpenParams.input(input(task, "no-dispatch-message"))));
                }
                assertEquals(0, ingress.adapter.sent.size(), "ingress fails closed without clock health");
            } finally {
                clock.synchronizedClock = true;
            }
        }
    }

    // ------------------------------------------------------------------ fixtures --

    private static final class MutableClock implements LiveCommandClock {
        private Instant now = T0;
        private long monotonic;
        boolean synchronizedClock = true;

        void advance(Duration by) {
            now = now.plus(by);
            monotonic += by.toNanos();
        }

        @Override
        public Instant utcNow() {
            return now;
        }

        @Override
        public long monotonicNanos() {
            return monotonic;
        }

        @Override
        public boolean isSynchronized() {
            return synchronizedClock;
        }

        @Override
        public Duration uncertaintyBound() {
            return SKEW;
        }
    }

    /** An in-process stand-in for the private TLS command transport. */
    private static final class TestAdapter implements LiveCommandAdapter {
        private final String localNode;
        private final @Nullable DefaultRequestHandler peer;
        final List<LiveCommand> sent = new ArrayList<>();
        final List<LiveCommandReply> replies = new ArrayList<>();
        @Nullable String lastRemoteNode;
        @Nullable UnaryOperator<LiveCommand> beforeDeliver;
        @Nullable Function<LiveCommand, LiveCommandReply> forcedReply;

        TestAdapter(String localNode, @Nullable DefaultRequestHandler peer) {
            this.localNode = localNode;
            this.peer = peer;
        }

        @Override
        public String localNodeIdentity() {
            return localNode;
        }

        @Override
        public LiveCommandReply send(String remoteNodeIdentity, LiveCommand command) {
            sent.add(command);
            lastRemoteNode = remoteNodeIdentity;
            Function<LiveCommand, LiveCommandReply> forced = forcedReply;
            if (forced != null) {
                return forced.apply(command);
            }
            UnaryOperator<LiveCommand> deliverHook = beforeDeliver;
            LiveCommand delivered = deliverHook == null ? command : deliverHook.apply(command);
            DefaultRequestHandler owner = peer;
            assertNotNull(owner, "this adapter does not forward");
            LiveCommandReply reply = owner.receiveLiveCommand(localNode, delivered);
            replies.add(reply);
            return reply;
        }
    }

    private static final class NodeRig implements AutoCloseable {
        final DefaultRequestHandler handler;
        final @Nullable TestAdapter adapter;
        private final MainEventBusProcessor processor;

        private NodeRig(InMemoryTaskStore store, @Nullable MutableClock clock, @Nullable TestAdapter adapter,
                @Nullable TaskAuthorizationProvider authorizationProvider,
                @Nullable LiveCommandLimits limits) {
            MainEventBus bus = new MainEventBus();
            InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
            MainEventBusProcessor processor =
                    new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
            processor.setPushNotificationExecutor(Runnable::run);
            DefaultRequestHandler.Builder builder = DefaultRequestHandler.builder()
                    .agentExecutor(liveExecutor()).taskStore(store).queueManager(queues)
                    .pushConfigStore(new InMemoryPushNotificationConfigStore()).mainEventBusProcessor(processor)
                    .executor(Runnable::run).eventConsumerExecutor(Runnable::run)
                    .authorizationRequired(false).authorizationProvider(authorizationProvider)
                    .liveCommandClock(clock).liveCommandLimits(limits);
            this.adapter = adapter;
            if (adapter != null) {
                builder.liveCommandAdapter(adapter);
            }
            this.handler = builder.build();
            this.processor = processor;
        }

        static NodeRig owner(InMemoryTaskStore store, MutableClock clock, String nodeName) {
            return owner(store, clock, nodeName, null, null);
        }

        static NodeRig owner(InMemoryTaskStore store, MutableClock clock, String nodeName,
                @Nullable TaskAuthorizationProvider authorizationProvider) {
            return owner(store, clock, nodeName, authorizationProvider, null);
        }

        static NodeRig owner(InMemoryTaskStore store, MutableClock clock, String nodeName,
                @Nullable TaskAuthorizationProvider authorizationProvider, @Nullable LiveCommandLimits limits) {
            return new NodeRig(store, clock, new TestAdapter(nodeName, null), authorizationProvider, limits);
        }

        static NodeRig ingress(InMemoryTaskStore store, MutableClock clock, String nodeName, NodeRig owner) {
            return ingress(store, clock, nodeName, owner, null);
        }

        static NodeRig ingress(InMemoryTaskStore store, MutableClock clock, String nodeName, NodeRig owner,
                @Nullable LiveCommandLimits limits) {
            return new NodeRig(store, clock, new TestAdapter(nodeName, owner.handler), null, limits);
        }

        static NodeRig ingressWithoutAdapter(InMemoryTaskStore store, MutableClock clock) {
            return new NodeRig(store, clock, null, null, null);
        }

        /** An owner rig whose handler falls back to the unattested default clock: no clock is injected. */
        static NodeRig ownerWithoutInjectedClock(InMemoryTaskStore store, String nodeName) {
            return new NodeRig(store, null, new TestAdapter(nodeName, null), null, null);
        }

        LiveExecutorRegistry.Lease readyLease(String taskId, String contextId) {
            LiveExecutorRegistry.Lease lease = handler.reserveLiveExecutor(taskId, liveExecutor(),
                    new RequestContext.Builder().setTaskId(taskId).setContextId(contextId).build());
            lease.session().markReady();
            return lease;
        }

        @Override
        public void close() {
            handler.closePublicationReconciler();
            EventQueueUtil.stop(processor);
        }
    }

    private static LiveCommand command(String claimOwner, long claimEpoch, Task task, String text) {
        return new LiveCommand("command-" + text.hashCode(), claimOwner, claimEpoch, task.id(),
                task.contextId(), null, "1.1", new TransferableSubject("alice", Map.of()), input(task, text),
                T0.plus(BUDGET).minus(SKEW));
    }

    private static TaskAuthorizationProvider denyAlice() {
        return new TaskAuthorizationProvider() {
            @Override
            public boolean checkRead(ServerCallContext context, String taskId, TaskOperation operation) {
                return !"alice".equals(context.getUser().getUsername());
            }

            @Override
            public boolean checkWrite(ServerCallContext context, String taskId, TaskOperation operation) {
                return !"alice".equals(context.getUser().getUsername());
            }

            @Override
            public boolean checkCreate(ServerCallContext context, TaskOperation operation) {
                return true;
            }

            @Override
            public boolean isTaskRecorded(String taskId) {
                return true;
            }

            @Override
            public void recordOwnership(ServerCallContext context, String taskId, TaskOperation operation) {
            }
        };
    }

    private static ServerCallContext authenticated(String username) {
        return new ServerCallContext(new AuthenticatedUser(username, Map.of()), Map.of(), Set.of(), "1.1");
    }

    private static SendInputParams input(Task task, String text) {
        return SendInputParams.builder().message(Message.builder().taskId(task.id())
                .contextId(task.contextId()).messageId("message-" + text.hashCode())
                .role(Message.Role.ROLE_USER).parts(List.of(new TextPart(text))).build()).build();
    }

    private static Task active(String taskId) {
        return Task.builder().id(taskId).contextId(taskId + "-context")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).generation(1).build();
    }

    private static List<String> textParts(Message message) {
        return message.parts().stream().filter(TextPart.class::isInstance).map(TextPart.class::cast)
                .map(TextPart::text).toList();
    }

    private static LiveAgentExecutor liveExecutor() {
        return new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext context, org.a2aproject.sdk.server.tasks.AgentEmitter emitter) {
            }

            @Override
            public void executeLive(RequestContext context,
                    org.a2aproject.sdk.server.tasks.AgentEmitter emitter, LiveInputSession session) {
                session.markReady();
            }
        };
    }

    /** A custom user that is neither authenticated-user nor transferable: forwarding must fail closed. */
    private record OpaqueUser(String username) implements User {
        @Override
        public boolean isAuthenticated() {
            return true;
        }

        @Override
        public String getUsername() {
            return username;
        }
    }
}
