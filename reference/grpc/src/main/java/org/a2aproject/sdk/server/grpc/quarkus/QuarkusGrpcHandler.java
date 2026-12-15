package org.a2aproject.sdk.server.grpc.quarkus;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.security.PermitAll;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import io.quarkus.grpc.GrpcService;
import io.quarkus.grpc.RegisterInterceptor;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.security.Authenticated;
import io.smallrye.common.annotation.Blocking;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import org.a2aproject.sdk.server.AgentCardResolver;
import org.a2aproject.sdk.server.ExtendedAgentCard;
import org.a2aproject.sdk.server.PublicAgentCard;
import org.a2aproject.sdk.server.common.quarkus.ReferenceLongPollAdmission;
import org.a2aproject.sdk.server.common.quarkus.VersionRouter;
import org.a2aproject.sdk.server.multitenancy.AgentCardRouter;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.ExecutionClaimAuthority;
import org.a2aproject.sdk.server.tasks.TaskAuthorityConfiguration;
import org.a2aproject.sdk.server.util.CdiUtils;
import org.a2aproject.sdk.server.util.async.Internal;
import org.a2aproject.sdk.server.version.InterfaceExposurePolicy;
import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.server.version.InterfaceRegistrationResolver;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.spec.VersionNotSupportedError;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.a2aproject.sdk.transport.grpc.context.GrpcContextKeys;
import org.a2aproject.sdk.transport.grpc.handler.CallContextFactory;
import org.a2aproject.sdk.transport.grpc.handler.GrpcHandler;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.context.ThreadContext;
import org.jspecify.annotations.Nullable;

/**
 * Quarkus gRPC service implementation for the A2A protocol.
 *
 * <p>This class provides a production-ready gRPC service built on Quarkus gRPC,
 * implementing the A2A protocol with CDI integration, authentication, and
 * interceptor support for metadata extraction.
 *
 * <h2>CDI Integration</h2>
 * <p>This class is a Quarkus gRPC service ({@code @GrpcService}) that automatically:
 * <ul>
 *   <li>Injects the public {@link AgentCard} (required)</li>
 *   <li>Injects the extended {@link AgentCard} (optional)</li>
 *   <li>Injects the {@link RequestHandler} for protocol operations</li>
 *   <li>Injects the {@link CallContextFactory} for custom context creation (optional)</li>
 *   <li>Injects the {@link Executor} for async operations</li>
 * </ul>
 *
 * <h2>Security</h2>
 * <p>The service is protected with {@code @Authenticated} annotation, requiring
 * authentication for all gRPC method calls. Configure authentication in
 * {@code application.properties}:
 * <pre>
 * quarkus.security.users.embedded.enabled=true
 * quarkus.security.users.embedded.plain-text=true
 * quarkus.security.users.embedded.users.alice=password
 * </pre>
 *
 * <h2>Interceptor Registration</h2>
 * <p>The {@code @RegisterInterceptor} annotation automatically registers
 * {@link A2AExtensionsInterceptor} to capture A2A protocol headers and
 * metadata before service methods are invoked.
 *
 * <h2>Extension Points</h2>
 * <p>To customize context creation, provide a CDI bean implementing
 * {@link CallContextFactory}:
 * <pre>{@code
 * @ApplicationScoped
 * public class CustomCallContextFactory implements CallContextFactory {
 *     @Override
 *     public <V> ServerCallContext create(StreamObserver<V> responseObserver) {
 *         // Custom context creation logic
 *     }
 * }
 * }</pre>
 *
 * @see org.a2aproject.sdk.transport.grpc.handler.GrpcHandler
 * @see A2AExtensionsInterceptor
 * @see CallContextFactory
 */
@GrpcService
@RegisterInterceptor(A2AExtensionsInterceptor.class)
@RegisterInterceptor(BlockingOffloadInterceptor.class)
@RegisterInterceptor(GrpcRequestContextLeaseInterceptor.class)
@RegisterInterceptor(GrpcTerminalDeliveryInterceptor.class)
@RegisterInterceptor(GrpcTerminalCallbackInterceptor.class)
@RegisterInterceptor(GrpcLiveEarlyHeadersInterceptor.class)
@Authenticated
@Blocking
public class QuarkusGrpcHandler extends GrpcHandler {

    private final Instance<AgentCard> agentCard;
    private final @Nullable Instance<AgentCard> extendedAgentCard;
    private final RequestHandler requestHandler;
    private final Instance<CallContextFactory> callContextFactoryInstance;
    private final Executor executor;

    private @Nullable AgentCardRouter agentCardRouter;

    @Inject
    @Nullable Instance<InterfaceRegistrationResolver> interfaceRegistrationResolvers;

    @Inject
    @Nullable Instance<TaskAuthorityConfiguration> taskAuthority;

    @Inject
    @Nullable Instance<ExecutionClaimAuthority> executionClaimAuthority;

    @Inject
    ThreadContext threadContext;

    @Inject
    GrpcWorkerHandoffObserver handoffObserver = new GrpcWorkerHandoffObserver();

    @Inject
    @Nullable ReferenceLongPollAdmission referenceLongPollAdmission;

    @Inject
    ReferenceLiveControlAdmission referenceLiveControlAdmission;

    @ConfigProperty(name = "a2a.grpc.live.fixture.enabled", defaultValue = "false")
    boolean liveFixtureEnabled;

    @ConfigProperty(name = "a2a.grpc.live.fixture.endpoint", defaultValue = "disabled")
    String liveFixtureEndpoint;

    /**
     * Constructs a new QuarkusGrpcHandler with CDI-injected dependencies.
     *
     * <p>This constructor is invoked by CDI to create the gRPC service bean,
     * injecting all required and optional dependencies.
     *
     * <p><b>Required Dependencies:</b>
     * <ul>
     *   <li>{@code agentCard} - Public agent card defining capabilities</li>
     *   <li>{@code requestHandler} - Request handler for protocol operations</li>
     *   <li>{@code executor} - Executor for async operations</li>
     * </ul>
     *
     * <p><b>Optional Dependencies:</b>
     * <ul>
     *   <li>{@code extendedAgentCard} - Extended agent card (can be unresolvable)</li>
     *   <li>{@code callContextFactoryInstance} - Custom context factory (can be unsatisfied)</li>
     *   <li>{@code agentCardRouterInstance} - Agent card router for multitenancy (can be unsatisfied)</li>
     * </ul>
     *
     * @param agentCard the public agent card (qualified with {@code @PublicAgentCard})
     * @param extendedAgentCard the extended agent card instance (qualified with {@code @ExtendedAgentCard})
     * @param requestHandler the request handler for protocol operations
     * @param callContextFactoryInstance the call context factory instance (optional)
     * @param executor the executor for async operations (qualified with {@code @Internal})
     * @param agentCardRouterInstance optional agent card router instance for multitenancy
     */
    @Inject
    public QuarkusGrpcHandler(@PublicAgentCard Instance<AgentCard> agentCard,
                              @ExtendedAgentCard Instance<AgentCard> extendedAgentCard,
                              RequestHandler requestHandler,
                              Instance<CallContextFactory> callContextFactoryInstance,
                              @Internal Executor executor,
                              @Any @Nullable Instance<AgentCardRouter> agentCardRouterInstance) {
        this.agentCard = agentCard;
        this.extendedAgentCard = extendedAgentCard;
        this.requestHandler = requestHandler;
        this.callContextFactoryInstance = callContextFactoryInstance;
        this.executor = executor;
        this.agentCardRouter = CdiUtils.getIfResolvable(agentCardRouterInstance);
    }

    @PermitAll
    void validateRegistrationAtStartup(@Observes StartupEvent event) {
        VersionRouter.validateDefaultRegistration(interfaceRegistrationResolvers, taskAuthority, TransportProtocol.GRPC);
        Instance<InterfaceRegistrationResolver> resolvers = interfaceRegistrationResolvers;
        if (resolvers != null && !resolvers.isUnsatisfied()) {
            InterfaceRegistration registration = resolvers.get().resolve(TransportProtocol.GRPC, null);
            if (registration != null && registration.versions().contains(ProtocolVersions.V1_1)) {
                // Startup has no caller identity. Read the configured cards without invoking secured RPC hooks.
                AgentCardResolver resolver = AgentCardResolver.of(() -> CdiUtils.resolveDefault(agentCard),
                        () -> CdiUtils.resolveDefault(extendedAgentCard), agentCardRouter);
                AgentCard card = registeredCardView(resolver.resolveEffectiveCard(null), null, resolvers, true);
                VersionRouter.validateStreamingCard(card, registration, registration.endpoint(), null);
            }
        }
        if (liveFixtureEnabled) {
            validateLiveFixtureAtStartup();
        }
    }

    @Override
    @PermitAll
    protected @Nullable InterfaceRegistration getInterfaceRegistration(@Nullable String tenant) {
        Instance<InterfaceRegistrationResolver> resolvers = interfaceRegistrationResolvers;
        if (resolvers == null || resolvers.isUnsatisfied()) {
            // No registration: a request that selects 1.1 must still not bypass the topology gate.
            VersionRouter.requireTaskAuthorityForVersion(requestedVersion(), taskAuthority);
            return null;
        }
        InterfaceRegistration registration = resolvers.get().resolve(TransportProtocol.GRPC, tenant);
        if (registration == null) {
            throw new VersionNotSupportedError(null, "No provisioned gRPC interface for this tenant", null);
        }
        VersionRouter.requireAvailableAdapters(registration);
        VersionRouter.requireTaskAuthority(registration, taskAuthority);
        return registration;
    }

    @Override
    protected boolean isLiveFixtureEnabled() {
        return liveFixtureEnabled && LaunchMode.current() != LaunchMode.NORMAL;
    }

    @Override
    protected String getLiveFixtureEndpoint() {
        return liveFixtureEndpoint;
    }

    @Override
    @PermitAll
    protected @Nullable InterfaceRegistration getLiveFixtureRegistration(@Nullable String tenant) {
        if (!isLiveFixtureEnabled()) {
            return null;
        }
        InterfaceRegistration tenantRegistration = getInterfaceRegistration(tenant);
        if (tenantRegistration == null) {
            throw new IllegalStateException("Live gRPC fixture requires an explicitly registered tenant");
        }
        InterfaceRegistration fixtureRegistration = new InterfaceRegistration(TransportProtocol.GRPC,
                liveFixtureEndpoint, AgentCardResolver.normalizeTenantForResolution(tenant),
                Set.of(ProtocolVersions.V1_1), true, true);
        VersionRouter.requireTaskAuthority(fixtureRegistration, taskAuthority);
        return fixtureRegistration;
    }

    @Override
    @PermitAll
    protected @Nullable AgentCard getLiveFixtureAgentCard(@Nullable String tenant,
            InterfaceRegistration registration) {
        AgentCard card = createAgentCardResolver().resolveEffectiveCard(tenant);
        if (!card.capabilities().streaming()) {
            throw new IllegalStateException("Live gRPC fixture requires streaming capability for tuple (GRPC, "
                    + registration.endpoint() + ", " + registration.tenant() + ", 1.1)");
        }
        boolean liveCohortEnabled = executionClaimAuthority != null && executionClaimAuthority.isResolvable()
                && executionClaimAuthority.get().liveCohortEnabled();
        return effectiveLiveFixtureAgentCard(card, registration, liveCohortEnabled);
    }

    static AgentCard effectiveLiveFixtureAgentCard(AgentCard card, InterfaceRegistration registration,
            boolean liveCohortEnabled) {
        AgentCapabilities capabilities = card.capabilities();
        AgentCapabilities fixtureCapabilities = new AgentCapabilities(capabilities.streaming(),
                capabilities.pushNotifications(), capabilities.extendedAgentCard(), capabilities.extensions(),
                liveCohortEnabled);
        return AgentCard.builder(card).capabilities(fixtureCapabilities)
                .supportedInterfaces(registration.supportedInterfaces()).build();
    }

    @Override
    protected @Nullable AutoCloseable admitLiveFixtureCall() {
        ReferenceLiveControlAdmission.CallPermit callPermit = referenceLiveControlAdmission.admitCall();
        GrpcRequestContextLeaseInterceptor.WorkerReference requestReference = null;
        try {
            requestReference = GrpcRequestContextLeaseInterceptor.retainForLiveControl();
            Executor contextualExecutor = threadContext.currentContextExecutor();
            return new LiveControlPermit(callPermit, requestReference, io.grpc.Context.current(), contextualExecutor);
        } catch (RuntimeException | Error failure) {
            if (requestReference != null) {
                requestReference.run();
            }
            callPermit.close();
            throw failure;
        }
    }

    /**
     * Runs callbacks for a call already admitted through an authenticated gRPC entry point. The worker uses the
     * request's leased context; re-running the service-level authorization interceptor on this internal callback can
     * consult a request-scoped identity after the callback has left the original gRPC dispatch thread.
     */
    @Override
    @PermitAll
    protected void executeLiveFixtureControl(AutoCloseable admission, Runnable callback, Runnable skipped) {
        LiveControlPermit permit = (LiveControlPermit) admission;
        permit.callPermit.execute(() -> {
            io.grpc.Context previous = permit.grpcContext.attach();
            try {
                permit.contextualExecutor.execute(() -> {
                handoffObserver.beforeInvocation(GrpcWorkerHandoffObserver.Handoff.LIVE_CONTROL);
                if (permit.requestReference.beginInvocation()) {
                    callback.run();
                } else {
                    handoffObserver.afterSkippedInvocation(GrpcWorkerHandoffObserver.Handoff.LIVE_CONTROL);
                    skipped.run();
                }
            });
            } finally {
                permit.grpcContext.detach(previous);
            }
        });
    }

    @Override
    @PermitAll
    protected AgentCardResolver createAgentCardResolver() {
        AgentCardResolver resolver = super.createAgentCardResolver();
        Instance<InterfaceRegistrationResolver> registrations = interfaceRegistrationResolvers;
        if (registrations == null || registrations.isUnsatisfied()) {
            return resolver;
        }
        return resolver.withExposurePolicies(
                (card, tenant) -> registeredCardView(card, tenant, registrations, true),
                (card, tenant) -> registeredCardView(card, tenant, registrations, false));
    }

    private static AgentCard registeredCardView(AgentCard card, @Nullable String tenant,
            Instance<InterfaceRegistrationResolver> registrations, boolean requestView) {
        InterfaceRegistration registration = registrations.get().resolve(TransportProtocol.GRPC, tenant);
        if (requestView && registration != null && registration.privateFixture()
                && LaunchMode.current() == LaunchMode.TEST) {
            // Validate private streams using the tuple that discovery deliberately hides.
            return InterfaceExposurePolicy.filterRequestCard(card, TransportProtocol.GRPC,
                    registration, registration.endpoint(), tenant);
        }
        String endpoint = registration == null ? "" : registration.endpoint();
        return VersionRouter.filterRegisteredCard(card, TransportProtocol.GRPC, registration, endpoint, tenant);
    }

    private void validateLiveFixtureAtStartup() {
        if (LaunchMode.current() == LaunchMode.NORMAL) {
            throw new IllegalStateException("The process-local gRPC live fixture is available only in test or dev mode");
        }
        if (liveFixtureEndpoint == null || liveFixtureEndpoint.isBlank()) {
            throw new IllegalStateException("a2a.grpc.live.fixture.endpoint is required when the live fixture is enabled");
        }
        if (interfaceRegistrationResolvers == null || interfaceRegistrationResolvers.isUnsatisfied()) {
            throw new IllegalStateException("The live gRPC fixture requires an explicit interface registration");
        }
        InterfaceRegistration registration = interfaceRegistrationResolvers.get().resolve(TransportProtocol.GRPC, null);
        if (registration == null) {
            throw new IllegalStateException("Live gRPC fixture requires a default gRPC registration");
        }
        VersionRouter.requireAvailableAdapters(registration);
        VersionRouter.requireTaskAuthority(registration, taskAuthority);
        InterfaceRegistration fixtureRegistration = new InterfaceRegistration(TransportProtocol.GRPC,
                liveFixtureEndpoint, null, Set.of(ProtocolVersions.V1_1), true, true);
        VersionRouter.requireAvailableAdapters(fixtureRegistration);
        VersionRouter.requireTaskAuthority(fixtureRegistration, taskAuthority);
        AgentCard publicCard = CdiUtils.resolveDefault(agentCard);
        AgentCard card = AgentCard.builder(publicCard)
                .supportedInterfaces(fixtureRegistration.supportedInterfaces()).build();
        if (!card.capabilities().streaming()) {
            throw new IllegalStateException("Live gRPC fixture requires streaming capability for tuple (GRPC, "
                    + liveFixtureEndpoint + ", null, 1.1)");
        }
        VersionRouter.validateStreamingCard(card, fixtureRegistration, liveFixtureEndpoint, null);
    }

    private static @Nullable String requestedVersion() {
        try {
            return GrpcContextKeys.VERSION_HEADER_KEY.get();
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    protected RequestHandler getRequestHandler() {
        return requestHandler;
    }

    @Override
    protected @Nullable AgentCard getAgentCard() {
        return CdiUtils.resolveDefault(agentCard);
    }

    @Override
    protected AgentCard getExtendedAgentCard() {
        return CdiUtils.resolveDefault(extendedAgentCard);
    }

    @Override
    protected CallContextFactory getCallContextFactory() {
        return callContextFactoryInstance.isUnsatisfied() ? null : callContextFactoryInstance.get();
    }

    @Override
    protected Executor getExecutor() {
        return executor;
    }

    /**
     * A waiting {@code GetTask} blocks its thread for up to the long-poll maximum wait, and up to
     * {@code a2a.long-poll.max-waiters} of them may wait at once. The bounded {@code @Internal} executor also runs agent
     * executions and stream consumers, so the waits run on the Quarkus worker pool, as REST and JSON-RPC blocking
     * routes do. The read keeps the CDI request context of the call (identity, tracing and deployer beans): the
     * {@code @Authenticated} check on this service fails on a thread that does not carry it.
     */
    @Override
    protected Executor getLongPollExecutor() {
        Executor workers = referenceLongPollAdmission == null
                ? Infrastructure.getDefaultWorkerPool()
                : referenceLongPollAdmission::execute;
        return command -> {
            GrpcRequestContextLeaseInterceptor.WorkerReference requestContextReference =
                    GrpcRequestContextLeaseInterceptor.retainForLongPoll();
            CountDownLatch startGate = new CountDownLatch(1);
            AtomicBoolean accepted = new AtomicBoolean();
            try {
                Runnable contextual = threadContext.contextualRunnable(() -> {
                    handoffObserver.beforeInvocation(GrpcWorkerHandoffObserver.Handoff.LONG_POLL);
                    if (requestContextReference.beginInvocation()) {
                        command.run();
                    }
                });
                workers.execute(() -> {
                    try {
                        startGate.await();
                        if (accepted.get()) {
                            contextual.run();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                } catch (Throwable failure) {
                    if (command instanceof LongPollTask pollTask) {
                        pollTask.contextFailed(failure);
                    }
                    } finally {
                        requestContextReference.run();
                    }
                });
                accepted.set(true);
            } catch (RuntimeException | Error failure) {
                requestContextReference.run();
                if (failure instanceof ReferenceLongPollAdmission.CapacityExceededException) {
                    throw new InternalError(
                            "Too many concurrent long-poll requests; retry later or call GetTask without currentGeneration");
                }
                throw failure;
            } finally {
                startGate.countDown();
            }
        };
    }

    @Override
    protected @Nullable AgentCardRouter getAgentCardRouter() {
        return agentCardRouter;
    }

    private static final class LiveControlPermit implements AutoCloseable {
        private final ReferenceLiveControlAdmission.CallPermit callPermit;
        private final GrpcRequestContextLeaseInterceptor.WorkerReference requestReference;
        private final io.grpc.Context grpcContext;
        private final Executor contextualExecutor;

        private LiveControlPermit(ReferenceLiveControlAdmission.CallPermit callPermit,
                GrpcRequestContextLeaseInterceptor.WorkerReference requestReference,
                io.grpc.Context grpcContext, Executor contextualExecutor) {
            this.callPermit = callPermit;
            this.requestReference = requestReference;
            this.grpcContext = grpcContext;
            this.contextualExecutor = contextualExecutor;
        }

        @Override
        public void close() {
            requestReference.run();
            callPermit.close();
        }
    }
}
