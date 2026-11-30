package phase3probe;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskStateProvider;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.TextPart;

/** Shared in-process wiring for the P4-P6 probes. Mirrors the server-common test base. */
final class ProbeHarness {
    private ProbeHarness() {
    }

    static DefaultRequestHandler handler(TaskStore store, TaskStateProvider state, AgentExecutor executor) {
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(state, bus);
        MainEventBusProcessor processor = new MainEventBusProcessor(bus, store, PushNotificationSender.NOOP, queues);
        processor.start();
        ExecutorService pool = Executors.newCachedThreadPool();
        return DefaultRequestHandler.builder()
                .agentExecutor(executor)
                .authorizationRequired(false)
                .taskStore(store)
                .queueManager(queues)
                .mainEventBusProcessor(processor)
                .executor(pool)
                .eventConsumerExecutor(pool)
                .build();
    }

    static ServerCallContext context() {
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, Map.of(), Set.of());
    }

    static MessageSendParams send(String text) {
        Message message = Message.builder()
                .role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart(text)))
                .build();
        return MessageSendParams.builder().message(message).build();
    }
}
