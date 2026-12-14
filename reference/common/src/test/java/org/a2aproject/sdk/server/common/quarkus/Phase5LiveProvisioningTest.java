package org.a2aproject.sdk.server.common.quarkus;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.a2aproject.sdk.server.FixedInstance;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.LiveAgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.requesthandlers.LiveOpenParams;
import org.a2aproject.sdk.server.requesthandlers.LiveRequestExchange;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.ExecutionClaim;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskAuthorityConfiguration;
import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.server.version.InterfaceRegistrationResolver;
import org.a2aproject.sdk.server.version.ServerVersionPolicy;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.a2aproject.sdk.spec.VersionNotSupportedError;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * T10 provisioning and exposure evidence for the RC candidate wiring this module owns.
 *
 * <p>Ordinary A2A 1.1 exposure is provisioned through the exact registration tuple and the task authority
 * configuration, while the experimental live cohort stays disabled unless the explicit runtime opt-in is
 * present: provisioning 1.1 never activates live processing. A mixed legacy-streaming card keeps exactly its
 * registered legacy tuples, a separately configured non-streaming 1.1 tuple is exposed, and direct dispatch
 * without card discovery fails closed outside the exact registered tuple. Binding-specific HTTP/gRPC/JSON-RPC
 * exposure traces remain in their own modules' evidence.</p>
 */
class Phase5LiveProvisioningTest {

    private final ExecutorService executorService = Executors.newCachedThreadPool();

    @AfterEach
    void stopExecutorService() {
        executorService.shutdownNow();
    }

    @Test
    void rcReferenceWiringProvisionsOrdinary11WhileTheExperimentalLiveCohortStaysDisabled() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);

        // The RC default producers observe the real store topology: ordinary 1.1 is provisionable ...
        TaskAuthorityConfiguration configuration =
                new DefaultProducers().createTaskAuthorityConfiguration(store, queues, processor);
        assertTrue(configuration.violations().isEmpty(), () -> String.join("; ", configuration.violations()));
        assertDoesNotThrow(configuration::requireVersion11);

        // ... and a 1.1 ordinary registration is attached for direct dispatch on the exact tuple.
        InterfaceRegistration registration = registration(TransportProtocol.HTTP_JSON, null, "1.0", "1.1");
        ServerCallContext context = context("1.1");
        assertDoesNotThrow(() -> VersionRouter.attachRegistration(context, resolver(registration),
                new FixedInstance<>(configuration), TransportProtocol.HTTP_JSON, null, "1.1"));
        assertSame(registration, context.getInterfaceRegistration());

        // ... but the experimental live cohort stays disabled: the authority seam grants no live claim.
        assertFalse(store.liveCohortEnabled());
        assertTrue(store.acquireExecutionClaim("rc-live-off", "provisioning-test", ExecutionClaim.Mode.LIVE,
                Duration.ofSeconds(30)).isEmpty(), "a disabled live cohort must refuse live claims");

        // The explicit runtime opt-in is the only switch that changes that outcome.
        InMemoryTaskStore optedIn = new InMemoryTaskStore(true);
        assertTrue(optedIn.liveCohortEnabled());
        ExecutionClaim claim = optedIn.acquireExecutionClaim("rc-live-on", "provisioning-test",
                ExecutionClaim.Mode.LIVE, Duration.ofSeconds(30)).orElseThrow();
        assertEquals(ExecutionClaim.Mode.LIVE, claim.mode());
    }

    @Test
    void liveOpeningInputIsRefusedWithoutIoWhileTheCohortIsDisabled() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore();
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        AtomicInteger executions = new AtomicInteger();
        LiveAgentExecutor executor = new LiveAgentExecutor() {
            @Override
            public void execute(RequestContext requestContext, AgentEmitter emitter) {
                executions.incrementAndGet();
                throw new AssertionError("a refused live opening must not start an executor");
            }

            @Override
            public void executeLive(RequestContext requestContext, AgentEmitter emitter,
                    org.a2aproject.sdk.server.agentexecution.LiveInputSession session) {
                executions.incrementAndGet();
                throw new AssertionError("a refused live opening must not start a live executor");
            }
        };
        DefaultRequestHandler handler = DefaultRequestHandler.builder().agentExecutor(executor).taskStore(store)
                .queueManager(queues).mainEventBusProcessor(processor).executor(executorService)
                .eventConsumerExecutor(executorService).authorizationRequired(false).build();

        // Explicit selected 1.0 and raw legacy versions reject the live seam without any I/O.
        for (String legacy : new String[] {null, "", "0.3", "1.0", "2.0"}) {
            assertThrows(UnsupportedOperationError.class, () -> handler.onOpenLiveExchange(context(legacy)), legacy);
        }

        // A 1.1 exchange opens, but its opening input is refused while the cohort is disabled.
        try (LiveRequestExchange exchange = handler.onOpenLiveExchange(context("1.1"))) {
            assertNotNull(exchange);
            assertFalse(exchange.isBound());
            SendInputParams opening = SendInputParams.builder()
                    .message(Message.builder().messageId("rc-opening").role(Message.Role.ROLE_USER)
                            .parts(List.of(new TextPart("rc live opening"))).build())
                    .build();
            assertThrows(UnsupportedOperationError.class, () -> exchange.open(LiveOpenParams.input(opening)));
            assertFalse(exchange.isBound());
        }

        // No task was written and no executor was started: the refusal happened before any side effect.
        assertEquals(0, executions.get());
        ListTasksParams all = new ListTasksParams(null, null, null, null, null, null, null, null);
        assertEquals(List.of(), store.list(all, null).tasks());
    }

    @Test
    void mixedLegacyStreamingCardKeepsExactLegacyTuplesAndSeparatesANonstreaming11Tuple() {
        // A mixed legacy-streaming card keeps exactly its registered 0.3/1.0 streaming tuples.
        AgentCard streamingCard = card(true, List.of(
                new AgentInterface("GRPC", "grpc://legacy", null, "0.3"),
                new AgentInterface("GRPC", "grpc://legacy", null, "1.0"),
                new AgentInterface("JSONRPC", "https://legacy", null, "1.0")));
        InterfaceRegistration legacyStreaming = registration(TransportProtocol.GRPC, null,
                Set.of("0.3", "1.0"), "grpc://legacy");
        AgentCard exposed = VersionRouter.filterRegisteredCard(streamingCard, TransportProtocol.GRPC,
                legacyStreaming, "grpc://legacy", null);
        assertEquals(streamingCard.supportedInterfaces(), exposed.supportedInterfaces());

        // A streaming card cannot expose an incomplete public 1.1 tuple: the registration is rejected whole.
        InterfaceRegistration publicStreaming11 = new InterfaceRegistration(TransportProtocol.GRPC,
                "grpc://legacy", null, Set.of("1.0", "1.1"), true);
        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> VersionRouter.filterRegisteredCard(streamingCard, TransportProtocol.GRPC, publicStreaming11,
                        "grpc://legacy", null));
        assertTrue(rejected.getMessage().contains(
                "Streaming 1.1 is not enabled for discoverable tuple (GRPC, grpc://legacy, null, 1.1)"),
                rejected.getMessage());

        // A separately configured non-streaming 1.1 tuple is exposed on its own registration.
        AgentCard nonStreamingCard = card(false, List.of(
                new AgentInterface("JSONRPC", "https://api", null, "1.0"),
                new AgentInterface("JSONRPC", "https://api", null, "1.1")));
        InterfaceRegistration nonStreaming11 = registration(TransportProtocol.JSONRPC, null,
                Set.of("1.0", "1.1"), "https://api");
        AgentCard nonStreamingExposed = VersionRouter.filterRegisteredCard(nonStreamingCard,
                TransportProtocol.JSONRPC, nonStreaming11, "https://api", null);
        assertEquals(nonStreamingCard.supportedInterfaces(), nonStreamingExposed.supportedInterfaces());

        // A complete private-fixture streaming 1.1 tuple validates its route but never joins a discovery card.
        AgentCard fixtureCard = card(true, List.of(
                new AgentInterface("GRPC", "grpc://fixture", null, "1.1"),
                new AgentInterface("JSONRPC", "https://legacy", null, "1.0")));
        InterfaceRegistration fixture = new InterfaceRegistration(TransportProtocol.GRPC, "grpc://fixture", null,
                Set.of("1.1"), true, true);
        assertDoesNotThrow(() -> VersionRouter.validateStreamingCard(fixtureCard, fixture, "grpc://fixture", null));
        AgentCard fixtureExposed = VersionRouter.filterRegisteredCard(fixtureCard, TransportProtocol.GRPC,
                fixture, "grpc://fixture", null);
        assertEquals(List.of(new AgentInterface("JSONRPC", "https://legacy", null, "1.0")),
                fixtureExposed.supportedInterfaces());
    }

    @Test
    void directDispatchFailsClosedOutsideTheExactRegisteredTupleAndNeverFallsBack() {
        // A direct request on an unregistered HTTP tuple cannot bypass the registration scope.
        InterfaceRegistrationResolver unregistered = (binding, tenant) -> null;
        VersionNotSupportedError noRegistration = assertThrows(VersionNotSupportedError.class,
                () -> VersionRouter.registration(new FixedInstance<>(unregistered), TransportProtocol.HTTP_JSON,
                        null));
        assertTrue(noRegistration.getMessage().contains("No provisioned interface"), noRegistration.getMessage());

        // A resolver answer for another binding or tenant is not this route's registration.
        InterfaceRegistration grpc = registration(TransportProtocol.GRPC, null, "1.0");
        VersionNotSupportedError wrongBinding = assertThrows(VersionNotSupportedError.class,
                () -> VersionRouter.registration(new FixedInstance<>((binding, tenant) -> grpc),
                        TransportProtocol.HTTP_JSON, null));
        assertTrue(wrongBinding.getMessage().contains("No provisioned interface"), wrongBinding.getMessage());

        InterfaceRegistration acme = registration(TransportProtocol.HTTP_JSON, "acme", "1.0");
        VersionNotSupportedError wrongTenant = assertThrows(VersionNotSupportedError.class,
                () -> VersionRouter.registration(new FixedInstance<>((binding, tenant) -> acme),
                        TransportProtocol.HTTP_JSON, "other"));
        assertTrue(wrongTenant.getMessage().contains("No provisioned interface"), wrongTenant.getMessage());

        // The exact tuple, including its tenant-normalized form, is attached for direct dispatch.
        ServerCallContext normalized = context("1.0");
        assertDoesNotThrow(() -> VersionRouter.attachRegistration(normalized,
                new FixedInstance<>((binding, tenant) -> acme), null, TransportProtocol.HTTP_JSON, "/acme/", "1.0"));
        assertSame(acme, normalized.getInterfaceRegistration());

        // A call context cannot override the version selected at the ingress boundary.
        InterfaceRegistration jsonRpc = registration(TransportProtocol.JSONRPC, null, "1.0", "1.1");
        assertThrows(InvalidParamsError.class, () -> VersionRouter.attachRegistration(context("1.0"),
                resolver(jsonRpc), null, TransportProtocol.JSONRPC, null, "1.1"));

        // Explicit requests for unregistered versions fail through the version gate; a selected version never
        // falls back to another registered one.
        InterfaceRegistration experimentalOnly = registration(TransportProtocol.JSONRPC, null, "1.1");
        assertEquals(ServerVersionPolicy.V1_1, experimentalOnly.select("1.1"));
        assertThrows(VersionNotSupportedError.class, () -> experimentalOnly.select("1.0"));
        assertThrows(VersionNotSupportedError.class, () -> experimentalOnly.select(null));

        assertEquals(ServerVersionPolicy.V1_0, jsonRpc.select("1.0"));
        InterfaceRegistration legacyPair = registration(TransportProtocol.JSONRPC, null, "0.3", "1.0");
        assertEquals(ServerVersionPolicy.V1_0, legacyPair.select("1.0"));
        assertThrows(VersionNotSupportedError.class, () -> legacyPair.select("1.1"));

        // An unregistered 1.1 descriptor is dropped from the exposed card, and manually dispatching to that
        // tuple fails through the same version gate instead of bypassing it.
        AgentCard cardWithUnregistered11 = card(false, List.of(
                new AgentInterface("HTTP+JSON", "https://api", null, "1.0"),
                new AgentInterface("HTTP+JSON", "https://api", null, "1.1")));
        InterfaceRegistration legacyOnly = registration(TransportProtocol.HTTP_JSON, null, Set.of("1.0"),
                "https://api");
        AgentCard filtered = VersionRouter.filterRegisteredCard(cardWithUnregistered11, TransportProtocol.HTTP_JSON,
                legacyOnly, "https://api", null);
        assertEquals(List.of(new AgentInterface("HTTP+JSON", "https://api", null, "1.0")),
                filtered.supportedInterfaces());
        assertThrows(VersionNotSupportedError.class, () -> legacyOnly.select("1.1"));
    }

    private static InterfaceRegistration registration(TransportProtocol binding, @Nullable String tenant,
            String... versions) {
        Set<String> set = Set.of(versions);
        return registration(binding, tenant, set, "https://example.test");
    }

    private static InterfaceRegistration registration(TransportProtocol binding, @Nullable String tenant,
            Set<String> versions, String endpoint) {
        return new InterfaceRegistration(binding, endpoint, tenant, versions, versions.contains("1.1"));
    }

    private static FixedInstance<InterfaceRegistrationResolver> resolver(InterfaceRegistration registration) {
        return new FixedInstance<>((InterfaceRegistrationResolver) (binding, tenant) -> registration);
    }

    private static ServerCallContext context(@Nullable String version) {
        return new ServerCallContext(null, Map.of(), Set.of(), version);
    }

    private static AgentCard card(boolean streaming, List<AgentInterface> interfaces) {
        return AgentCard.builder().name("fixture").description("fixture").version("1")
                .supportedInterfaces(interfaces).capabilities(AgentCapabilities.builder().streaming(streaming).build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of()).build();
    }
}
