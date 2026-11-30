package org.a2aproject.sdk.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransportConfigBuilder;
import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.ClientTransport;
import org.a2aproject.sdk.client.transport.spi.ClientTransportConfig;
import org.a2aproject.sdk.client.transport.spi.ClientTransportWrapper;
import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.client.transport.spi.TaskDecodeEvidence;
import org.a2aproject.sdk.client.transport.spi.TransportCall;
import org.a2aproject.sdk.client.transport.spi.TransportObservation;
import org.a2aproject.sdk.client.transport.spi.TransportResult;
import org.a2aproject.sdk.client.transport.spi.VersionedClientTransport;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.Test;

/**
 * The migration path for custom providers and wrappers: the new companions are additive default methods, so an
 * unmigrated provider keeps compiling and every new operation fails clearly instead of silently dropping the cursor
 * or the {@code currentGeneration} parameter. A migrated provider overrides only what it supports, and a wrapper
 * that forgets to forward the new methods is surfaced rather than bypassed (trace C6, client side).
 */
class CustomProviderMigrationTest {

    private static final String TASK = "task";

    /** A pre-Phase-4 provider: overrides nothing that is new. */
    private static final class UnmigratedProvider extends StubVersionedTransport {
        UnmigratedProvider() {
            super("1.1");
        }
    }

    /** The migrated provider: additive overrides only, delegating to its own implementation. */
    private static class MigratedProvider extends StubVersionedTransport {
        final List<ObserveTaskParams> observed = new CopyOnWriteArrayList<>();
        final List<TaskQueryParams> polled = new CopyOnWriteArrayList<>();

        MigratedProvider() {
            super("1.1");
        }

        @Override
        public TransportObservation observe(ObserveTaskParams params, SpiCallOptions options,
                ClientCallContext context) {
            observed.add(params);
            return TransportObservation.create(options, () -> { });
        }

        @Override
        public TransportCall<TransportResult<Task>> getTaskAsync(TaskQueryParams params, SpiCallOptions options,
                ClientCallContext context) {
            polled.add(params);
            return TransportCall.create(() -> { });
        }

        @Override
        public TransportResult<Task> getTaskDecoded(TaskQueryParams params, ClientCallContext context) {
            polled.add(params);
            Task task = Task.builder().id(params.id()).contextId("ctx")
                    .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).generation(9).build();
            return new TransportResult<>(task, List.of(new TaskDecodeEvidence(params.id(), List.of(), false)));
        }
    }

    /** A wrapper that has not been migrated: it forwards the established methods only. */
    private static final class ForgetfulWrapper extends StubVersionedTransport {
        private final VersionedClientTransport delegate;

        ForgetfulWrapper(VersionedClientTransport delegate) {
            super(delegate.protocolVersion());
            this.delegate = delegate;
        }

        @Override
        public Set<ClientFeature> capabilities() {
            return delegate.capabilities();
        }
    }

    /** The migrated wrapper: forwards the new methods unchanged to the delegate it decorates. */
    private static final class MigratedWrapper extends StubVersionedTransport {
        private final VersionedClientTransport delegate;
        int observeCalls;

        MigratedWrapper(VersionedClientTransport delegate) {
            super(delegate.protocolVersion());
            this.delegate = delegate;
        }

        @Override
        public Set<ClientFeature> capabilities() {
            return delegate.capabilities();
        }

        @Override
        public TransportObservation observe(ObserveTaskParams params, SpiCallOptions options,
                ClientCallContext context) {
            observeCalls++;
            return delegate.observe(params, options, context);
        }

        @Override
        public TransportCall<TransportResult<Task>> getTaskAsync(TaskQueryParams params, SpiCallOptions options,
                ClientCallContext context) {
            return delegate.getTaskAsync(params, options, context);
        }

        @Override
        public TransportResult<Task> getTaskDecoded(TaskQueryParams params, ClientCallContext context) {
            return delegate.getTaskDecoded(params, context);
        }
    }

    @Test
    void unmigratedProviderCompilesAndTheDefaultsFailClearly() {
        UnmigratedProvider provider = new UnmigratedProvider();

        UnsupportedOperationException observe = assertThrows(UnsupportedOperationException.class,
                () -> provider.observe(new ObserveTaskParams(TASK, 1L, null), SpiCallOptions.defaults(), null));
        UnsupportedOperationException poll = assertThrows(UnsupportedOperationException.class,
                () -> provider.getTaskAsync(new TaskQueryParams(TASK), SpiCallOptions.defaults(), null));

        assertTrue(observe.getMessage().contains("observe"));
        assertTrue(poll.getMessage().contains("getTaskAsync"));
    }

    @Test
    void clientRejectsCursorAndLongPollOnAnUnmigratedProviderWithoutDroppingTheParameters() throws Exception {
        UnmigratedProvider provider = new UnmigratedProvider();
        Client client = client(provider);

        A2AClientException cursor = assertThrows(A2AClientException.class,
                () -> client.observeTask(new ObserveTaskParams(TASK, 4L, null), null));
        A2AClientException poll = assertThrows(A2AClientException.class, () -> client.pollTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(4L).build(), null));
        A2AClientException blocking = assertThrows(A2AClientException.class, () -> client.getTask(
                TaskQueryParams.builder().id(TASK).currentGeneration(4L).build()));

        assertInstanceOf(UnsupportedOperationException.class, cursor.getCause());
        assertInstanceOf(UnsupportedOperationException.class, poll.getCause());
        assertInstanceOf(UnsupportedOperationException.class, blocking.getCause());
        // the established getTask was never used as a silent fallback that would ignore currentGeneration
        assertEquals(0, provider.count("getTask"));
        assertEquals(0, provider.count("subscribeToTask"));
    }

    @Test
    void migratedProviderReceivesTheNewParametersUnchanged() throws Exception {
        MigratedProvider provider = new MigratedProvider();
        Client client = client(provider);
        ObserveTaskParams cursor = new ObserveTaskParams(TASK, 4L, null);
        TaskQueryParams poll = TaskQueryParams.builder().id(TASK).currentGeneration(4L).build();

        client.observeTask(cursor, null).cancel();
        client.pollTask(poll, null).cancel();
        Task blocking = client.getTask(poll);

        assertSame(cursor, provider.observed.get(0));
        assertSame(poll, provider.polled.get(0));
        assertEquals(9L, blocking.generation());
    }

    @Test
    void forgetfulWrapperIsNeverBypassedAndTheMigratedWrapperIsInTheCallPath() throws Exception {
        MigratedProvider provider = new MigratedProvider();
        Client forgetful = client(new ForgetfulWrapper(provider));

        assertThrows(A2AClientException.class,
                () -> forgetful.observeTask(new ObserveTaskParams(TASK, 4L, null), null));
        assertTrue(provider.observed.isEmpty(), "the provider is not reached around a wrapper that lacks the method");

        MigratedWrapper migrated = new MigratedWrapper(provider);
        Client client = client(migrated);
        client.observeTask(new ObserveTaskParams(TASK, 4L, null), null).cancel();

        assertEquals(1, migrated.observeCalls, "the request goes through the wrapper chain");
        assertEquals(1, provider.observed.size());
    }

    @Test
    void wrapperChainBuiltByThePolicyKeepsTheNewCompanionsReachable() throws Exception {
        MigratedProvider provider = new MigratedProvider();
        MigratedWrapper[] wrapped = new MigratedWrapper[1];
        ClientTransportWrapper wrapper = new ClientTransportWrapper() {
            @Override
            public ClientTransport wrap(ClientTransport transport, ClientTransportConfig<?> config) {
                wrapped[0] = new MigratedWrapper((VersionedClientTransport) transport);
                return wrapped[0];
            }
        };
        VersionedClientTransport chain = ClientTransportPolicy.wrap(provider,
                new JSONRPCTransportConfigBuilder().build(), "1.1",
                provider.capabilities(), List.of(wrapper));
        Client client = client(chain);

        TaskObservation observation = client.observeTask(new ObserveTaskParams(TASK, 4L, "tenant"), null);
        observation.cancel();

        assertEquals(1, wrapped[0].observeCalls);
        assertEquals("tenant", provider.observed.get(0).tenant());
        assertEquals(ObservationEnd.Kind.CANCELLED,
                observation.completion().toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
    }

    private static Client client(VersionedClientTransport transport) {
        SelectedClientTransport selected = transport instanceof SelectedClientTransport existing ? existing
                : new SelectedClientTransport(transport, transport.protocolVersion(), transport.capabilities());
        AgentCard card = AgentCard.builder().name("test").description("test").version("test")
                .capabilities(AgentCapabilities.builder().streaming(true).build())
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://localhost", null, "1.1")))
                .build();
        return new Client(card, new ClientConfig.Builder().setProtocolVersion("1.1").setStreaming(true).build(),
                selected, List.of(), null);
    }
}
