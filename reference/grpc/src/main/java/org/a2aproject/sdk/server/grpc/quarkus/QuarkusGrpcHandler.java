package org.a2aproject.sdk.server.grpc.quarkus;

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
import io.quarkus.runtime.StartupEvent;
import io.quarkus.security.Authenticated;
import io.smallrye.common.annotation.Blocking;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import org.a2aproject.sdk.server.ExtendedAgentCard;
import org.a2aproject.sdk.server.PublicAgentCard;
import org.a2aproject.sdk.server.common.quarkus.ReferenceLongPollAdmission;
import org.a2aproject.sdk.server.common.quarkus.VersionRouter;
import org.a2aproject.sdk.server.multitenancy.AgentCardRouter;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.TaskAuthorityConfiguration;
import org.a2aproject.sdk.server.util.CdiUtils;
import org.a2aproject.sdk.server.util.async.Internal;
import org.a2aproject.sdk.server.version.InterfaceRegistration;
import org.a2aproject.sdk.server.version.InterfaceRegistrationResolver;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.spec.VersionNotSupportedError;
import org.a2aproject.sdk.transport.grpc.context.GrpcContextKeys;
import org.a2aproject.sdk.transport.grpc.handler.CallContextFactory;
import org.a2aproject.sdk.transport.grpc.handler.GrpcHandler;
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
    ThreadContext threadContext;

    @Inject
    GrpcWorkerHandoffObserver handoffObserver = new GrpcWorkerHandoffObserver();

    @Inject
    @Nullable ReferenceLongPollAdmission referenceLongPollAdmission;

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
    }

    @Override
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
}
