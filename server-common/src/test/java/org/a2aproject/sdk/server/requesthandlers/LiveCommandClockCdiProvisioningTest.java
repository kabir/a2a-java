package org.a2aproject.sdk.server.requesthandlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import jakarta.enterprise.inject.Instance;

import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.command.LiveCommand;
import org.a2aproject.sdk.server.command.LiveCommandAdapter;
import org.a2aproject.sdk.server.command.LiveCommandClock;
import org.a2aproject.sdk.server.command.LiveCommandReply;
import org.a2aproject.sdk.server.command.TransferableSubject;
import org.a2aproject.sdk.server.config.A2AConfigProvider;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;

/**
 * The CDI live-command clock seam of {@link DefaultRequestHandler#initConfig()}: an unambiguously
 * selected {@link LiveCommandClock} CDI bean keeps its verified attestation in the handler, an
 * absent bean keeps the fail-closed unattested default, and an ambiguous selection fails startup.
 * The programmatic builder path is covered by {@link Phase5LiveCommandTest} and is unaffected here.
 */
class LiveCommandClockCdiProvisioningTest {

    private static final Instant T0 = Instant.parse("2026-12-15T00:00:00Z");
    private static final Duration SKEW = Duration.ofSeconds(1);
    private static final Duration BUDGET = Duration.ofSeconds(30);

    private final InMemoryTaskStore store = new InMemoryTaskStore(true);
    private final MainEventBus bus = new MainEventBus();
    private final InMemoryQueueManager queueManager = new InMemoryQueueManager(store, bus);
    private final MainEventBusProcessor processor =
            new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queueManager);
    private DefaultRequestHandler handler;

    @AfterEach
    void stop() {
        if (handler != null) {
            handler.closePublicationReconciler();
        }
    }

    @Test
    void cdiSelectedAttestedClockKeepsItsAttestationInTheHandler() {
        handler = handler();
        handler.configProvider = new MapProvider(config(Map.of()));
        handler.liveCommandAdapterInstance = resolvable(adapter());
        handler.liveCommandClockInstance = resolvable(attestedClock());
        handler.initConfig();

        // The attested clock passes the health gate, so acceptance runs and reports the real
        // outcome (an unknown task) instead of the fail-closed unsynchronized rejection.
        LiveCommandReply reply = handler.receiveLiveCommand("node-ingress", command("unknown-task"));
        assertEquals(LiveCommandReply.Status.REJECTED, reply.status());
        assertEquals(LiveCommandReply.RejectionReason.TASK_NOT_FOUND, reply.rejection(),
                "the CDI-selected attested clock must be used, not the unattested default");
    }

    @Test
    void cdiAbsentClockKeepsTheFailClosedDefault() {
        handler = handler();
        handler.configProvider = new MapProvider(config(Map.of()));
        handler.liveCommandAdapterInstance = resolvable(adapter());
        handler.liveCommandClockInstance = unsatisfied();
        handler.initConfig();

        LiveCommandReply reply = handler.receiveLiveCommand("node-ingress", command("unknown-task"));
        assertEquals(LiveCommandReply.Status.REJECTED, reply.status());
        assertEquals(LiveCommandReply.RejectionReason.CLOCK_UNSYNCHRONIZED, reply.rejection(),
                "an absent CDI clock bean must keep the fail-closed unattested default");
    }

    @Test
    void cdiAmbiguousClockFailsStartup() {
        handler = handler();
        handler.configProvider = new MapProvider(config(Map.of()));
        handler.liveCommandAdapterInstance = resolvable(adapter());
        handler.liveCommandClockInstance = ambiguous();

        assertThrows(IllegalStateException.class, handler::initConfig,
                "an ambiguous LiveCommandClock selection must fail startup instead of guessing");
    }

    private DefaultRequestHandler handler() {
        return DefaultRequestHandler.builder()
                .agentExecutor(new NoopExecutor())
                .taskStore(store)
                .queueManager(queueManager)
                .pushConfigStore(new InMemoryPushNotificationConfigStore())
                .mainEventBusProcessor(processor)
                .executor(Runnable::run)
                .eventConsumerExecutor(Runnable::run)
                .authorizationRequired(false)
                .build();
    }

    /** A stand-in for the deployment's private command transport; never invoked on the owner side. */
    private static LiveCommandAdapter adapter() {
        return new LiveCommandAdapter() {
            @Override
            public String localNodeIdentity() {
                return "node-owner";
            }

            @Override
            public LiveCommandReply send(String remoteNodeIdentity, LiveCommand command) {
                throw new AssertionError("the owner-side receive path never forwards");
            }
        };
    }

    /** A clock with verified synchronization health, as a deployment attestation provider would supply. */
    private static LiveCommandClock attestedClock() {
        return new LiveCommandClock() {
            @Override
            public Instant utcNow() {
                return T0;
            }

            @Override
            public long monotonicNanos() {
                return 0L;
            }

            @Override
            public boolean isSynchronized() {
                return true;
            }

            @Override
            public Duration uncertaintyBound() {
                return SKEW;
            }
        };
    }

    private static <T> Instance<T> resolvable(T bean) {
        return mockedInstance(true, false, bean);
    }

    private static <T> Instance<T> unsatisfied() {
        return mockedInstance(false, false, null);
    }

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> ambiguous() {
        return mockedInstance(false, true, null);
    }

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> mockedInstance(boolean resolvable, boolean ambiguous, @Nullable T bean) {
        Instance<T> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(resolvable);
        when(instance.isAmbiguous()).thenReturn(ambiguous);
        if (resolvable) {
            when(instance.get()).thenReturn(bean);
        }
        return instance;
    }

    /** A command for a task that no node holds: past the clock gate it must classify as not found. */
    private static LiveCommand command(String taskId) {
        return new LiveCommand("command-cdi-" + taskId.hashCode(), "node-owner/uuid-1", 1, taskId,
                taskId + "-context", null, "1.1", new TransferableSubject("alice", Map.of()), input(taskId),
                T0.plus(BUDGET).minus(SKEW));
    }

    private static SendInputParams input(String taskId) {
        return SendInputParams.builder().message(Message.builder().taskId(taskId)
                .contextId(taskId + "-context").messageId("message-cdi")
                .role(Message.Role.ROLE_USER).parts(List.of(new TextPart("cdi-clock-message"))).build()).build();
    }

    private static Map<String, String> config(Map<String, String> overrides) {
        Map<String, String> values = shippedDefaults();
        values.put("a2a.authorization.required", "false");
        values.putAll(overrides);
        return values;
    }

    private static Map<String, String> shippedDefaults() {
        Properties properties = new Properties();
        try (InputStream in = LiveCommandClockCdiProvisioningTest.class.getClassLoader()
                .getResourceAsStream("META-INF/a2a-defaults.properties")) {
            properties.load(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        Map<String, String> values = new HashMap<>();
        properties.stringPropertyNames().forEach(name -> values.put(name, properties.getProperty(name)));
        return values;
    }

    private static final class MapProvider implements A2AConfigProvider {

        private final Map<String, String> values;

        private MapProvider(Map<String, String> values) {
            this.values = new HashMap<>(values);
        }

        @Override
        public String getValue(String name) {
            String value = values.get(name);
            if (value == null) {
                throw new IllegalArgumentException("No configuration value for " + name);
            }
            return value;
        }

        @Override
        public Optional<String> getOptionalValue(String name) {
            return Optional.ofNullable(values.get(name));
        }
    }

    private static final class NoopExecutor implements AgentExecutor {

        @Override
        public void execute(RequestContext context, AgentEmitter emitter) throws A2AError {
        }
    }
}
