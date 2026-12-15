---
title: A2A Server Guide
description: Run your agentic Java application as an A2A server following the Agent2Agent Protocol.
layout: page
---

# A2A Server

The A2A Java SDK provides a Java server implementation of the [Agent2Agent (A2A) Protocol](https://a2a-protocol.org/). To run your agentic Java application as an A2A server, follow the steps below.

## Supported Transports

- JSON-RPC 2.0
- gRPC
- HTTP+JSON/REST

## 1. Add a Server Dependency

### JSON-RPC

```xml
<dependency>
    <groupId>org.a2aproject.sdk</groupId>
    <artifactId>a2a-java-sdk-reference-jsonrpc</artifactId>
    <!-- Use a released version from https://github.com/a2aproject/a2a-java/releases -->
    <version>$\{org.a2aproject.sdk.version}</version>
</dependency>
```

### gRPC

```xml
<dependency>
    <groupId>org.a2aproject.sdk</groupId>
    <artifactId>a2a-java-sdk-reference-grpc</artifactId>
    <version>$\{org.a2aproject.sdk.version}</version>
</dependency>
```

### HTTP+JSON/REST

```xml
<dependency>
    <groupId>org.a2aproject.sdk</groupId>
    <artifactId>a2a-java-sdk-reference-rest</artifactId>
    <version>$\{org.a2aproject.sdk.version}</version>
</dependency>
```

You can add more than one transport dependency to support multiple protocols simultaneously.

## 2. Define an Agent Card

The agent card tells clients what the agent can do. Two qualifiers control how the card is exposed:

- **`@PublicAgentCard`** — served at `/.well-known/agent-card.json` for public discovery. Use this when external clients need to find your agent.
- **`@ExtendedAgentCard`** — used for internal capability checks (transport validation, feature gates) and served via the `GetExtendedAgentCard` JSON-RPC method. Use this when you need to advertise additional capabilities that are not publicly visible.

`@PublicAgentCard` is optional — if omitted, the public endpoint returns HTTP 404 and the server falls back to `@ExtendedAgentCard` for internal capability checks. At least one of the two must be provided, or the server will fail to start with an error.

```java
@ApplicationScoped
public class WeatherAgentCardProducer {

    private static final String AGENT_URL = "http://localhost:10001";

    @Produces
    @PublicAgentCard
    public AgentCard agentCard() {
        return AgentCard.builder()
                .name("Weather Agent")
                .description("Helps with weather")
                .supportedInterfaces(List.of(
                        new AgentInterface(TransportProtocol.JSONRPC.asString(), AGENT_URL)))
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder()
                        .streaming(true)
                        .pushNotifications(false)
                        .build())
                .defaultInputModes(Collections.singletonList("text"))
                .defaultOutputModes(Collections.singletonList("text"))
                .skills(Collections.singletonList(AgentSkill.builder()
                        .id("weather_search")
                        .name("Search weather")
                        .description("Helps with weather in cities or states")
                        .tags(Collections.singletonList("weather"))
                        .examples(List.of("weather in LA, CA"))
                        .build()))
                .build();
    }
}
```

## 3. Implement an Agent Executor

```java
@ApplicationScoped
public class WeatherAgentExecutorProducer {

    @Inject
    WeatherAgent weatherAgent;

    @Produces
    public AgentExecutor agentExecutor() {
        return new WeatherAgentExecutor(weatherAgent);
    }

    private static class WeatherAgentExecutor implements AgentExecutor {

        private final WeatherAgent weatherAgent;

        public WeatherAgentExecutor(WeatherAgent weatherAgent) {
            this.weatherAgent = weatherAgent;
        }

        @Override
        public void execute(RequestContext context, AgentEmitter agentEmitter) throws A2AError {
            if (context.getTask() == null) {
                agentEmitter.submit();
            }
            agentEmitter.startWork();

            String userMessage = extractTextFromMessage(context.getMessage());
            String response = weatherAgent.chat(userMessage);

            agentEmitter.addArtifact(List.of(new TextPart(response)));
            agentEmitter.complete();
        }

        @Override
        public void cancel(RequestContext context, AgentEmitter agentEmitter) throws A2AError {
            Task task = context.getTask();
            if (task == null) {
                agentEmitter.cancel();
                return;
            }
            if (task.status().state() == TaskState.TASK_STATE_CANCELED ||
                task.status().state() == TaskState.TASK_STATE_COMPLETED) {
                throw new TaskNotCancelableError();
            }
            agentEmitter.cancel();
        }

        private String extractTextFromMessage(Message message) {
            if (message == null) {
                return "";
            }
            StringBuilder textBuilder = new StringBuilder();
            for (Part<?> part : message.parts()) {
                if (part instanceof TextPart textPart) {
                    textBuilder.append(textPart.text());
                }
            }
            return textBuilder.toString();
        }
    }
}
```

## 4. Configuration

See [Configuration](configuration) for all config properties and tuning.

## 5. Task Authorization (Optional)

See [Task Authorization](authorization) for per-user access control.

## 6. Stream Lifecycle Hook (Optional)

The `TaskStreamLifecycleHook` lets you observe and control streaming connections for a task. You are notified when clients subscribe, unsubscribe, or when events are distributed, and you can close all active streams on demand via the `StreamCloseHandle`.

### Implementing a Hook

Create a CDI bean that implements `TaskStreamLifecycleHook` and overrides the default no-op:

```java
@ApplicationScoped
@Alternative
@Priority(1)
public class MyStreamHook implements TaskStreamLifecycleHook {

    @Override
    public void onSubscribe(String taskId, StreamCloseHandle handle) {
        // Called when a client subscribes to a task's event stream
    }

    @Override
    public void onUnsubscribe(String taskId, StreamCloseHandle handle) {
        // Called when a client disconnects
    }

    @Override
    public void onEvent(String taskId, Event event, StreamCloseHandle handle) {
        // Called after an event is persisted and distributed to all subscribers
    }
}
```

### StreamCloseHandle

Each callback receives a `StreamCloseHandle` with two methods:

- **`closeStreams()`** — Gracefully closes all active subscriber streams for the task. The agent executor continues running and the MainQueue stays alive (for non-finalized tasks), so new clients can resubscribe.
- **`getActiveSubscriberCount()`** — Returns the number of currently connected subscribers.

### Example: Close Streams at a Subscriber Threshold

```java
@ApplicationScoped
@Alternative
@Priority(1)
public class CloseStreamsHook implements TaskStreamLifecycleHook {

    private static final int MAX_SUBSCRIBERS = 3;

    @Override
    public void onSubscribe(String taskId, StreamCloseHandle handle) {
        if (handle.getActiveSubscriberCount() >= MAX_SUBSCRIBERS) {
            handle.closeStreams();
        }
    }

    @Override
    public void onUnsubscribe(String taskId, StreamCloseHandle handle) { }

    @Override
    public void onEvent(String taskId, Event event, StreamCloseHandle handle) { }
}
```

See the [`examples/stream-lifecycle`](https://github.com/a2aproject/a2a-java/tree/main/examples/stream-lifecycle) directory for a complete working example with server, client, and integration tests for all three transports.

## Multi-Tenancy (Optional)

Serve multiple tenants from a single server with per-tenant `AgentExecutor` and `AgentCard` beans. See [Multi-Tenancy](multi-tenancy) for setup and configuration.

## Observability (Optional)

Add distributed tracing to your server with the [OpenTelemetry extras module](extra/opentelemetry). It decorates the request handler to create spans for every A2A protocol method, with automatic error tracking and optional request/response extraction.

## A2A 1.1 Long-Poll and Cursor Replay

For selected 1.1 callers `GetTask` accepts `currentGeneration` (it waits for a newer generation, then returns the task) and `SubscribeToTask` accepts a `lastSeenGeneration` cursor (it resumes after that generation when the node still holds it). Both work on JSON-RPC, REST and gRPC, on the `AtomicTaskStore`-based default wiring, with the bounds and the node-local, in-memory event log described in [Configuration](configuration#committed-event-log). Selected 1.0 callers get `UnsupportedOperationError` for both parameters. The 0.3 contract has neither field. On JSON-RPC, REST and gRPC the shared handlers reject `currentGeneration` and the delivery version of a create-configuration request for every policy other than 1.1. The cursor is rejected for every policy other than 1.1 on JSON-RPC and REST, and for 1.0 on gRPC (the shared gRPC service refuses a 0.3 call earlier when interface registrations exist). The delivery version inside a send request is rejected for a selected 1.0 caller only.

A configuration created by a request without an `A2A-Version` header is delivered as 0.3 (see [Configuration](configuration#gettask-long-poll), "Delivery version"). A gRPC client that sends no version metadata is affected as well.

The gRPC long-poll runs on the Quarkus worker pool shared with the REST and JSON-RPC blocking routes. Keep `a2a.long-poll.max-waiters` well below that pool's size, because a waiting call holds a worker thread for up to `a2a.long-poll.max-wait.millis`. A poll that arrives when the waiter capacity is full fails with the transport's `InternalError`: it is not a task failure — retry later or read without `currentGeneration` (see [Configuration — GetTask Long-Poll](configuration#gettask-long-poll)).

For ordinary-call admission the executor grows before it rejects. A full queue
(`a2a.executor.queue-capacity`) first causes new threads to be created, up to
`a2a.executor.max-pool-size`; only once the maximum pool size is reached is an
ordinary call rejected. `queue-capacity` is therefore **not** a plain admission
bound — saturation is growth-then-reject, not reject-at-capacity (see
[Configuration — Executor Settings](configuration#executor-settings)).

A custom `RequestHandler` gets the safe behavior without work: the default `onObserveTask` rejects a cursor and otherwise forwards to `onSubscribeToTask`. A custom `PushNotificationConfigStore` must implement the two-argument `setInfo(config, protocolVersion)` to keep a non-1.0 webhook delivery version. See [Configuration](configuration#gettask-long-poll).

## A2A 1.1 Topology Validation

A2A 1.1 is served and advertised only when the task store, queue manager and webhook wiring form a consistent task
authority; otherwise startup (default registration) or the first request (dynamic tenant) fails with a message listing
every violation. Legacy-only 0.3/1.0 registrations and custom legacy `TaskStore` implementations are unaffected. This is
configuration validation, not proof that a cluster profile was verified. See
[Authority topology gate](extra/storage.md#authority-topology-gate-before-a2a-11-is-served). Without CDI, call
`DefaultRequestHandler.taskAuthorityConfiguration()` once, keep that object, and call `requireVersion11()` on it (a new
object re-reads the store each time) or wrap your registration resolver with `validating(...)`.

Guarded recovery requires an **authority time source**: the expired-owner
scanner and any live-command admission need a clock whose synchronization
health is attested, and the SDK's default clock fails closed (see
[Configuration — Cluster live-command clocks](configuration#cluster-live-command-clocks-fixture-only-cohort)
and the fixture-only live note in the
[Client Guide](client#live-input-is-fixture-only)). Topology validation remains
configuration validation, not cluster verification.

## Custom Task Stores and Emitter Patterns (Optional)

An existing legacy `TaskStore` keeps serving 0.3 and 1.0 without changes. To serve A2A 1.1, a store must also implement `AtomicTaskStore` and declare its authority with `authorityCapabilities()`. A store without that companion is rejected for 1.1 only. The shipped `InMemoryTaskStore` implements `AtomicTaskStore` with process-local authority, so it suits a single process. For multiple server instances, use a shared store as described in [Storage](extra/storage.md).

**Migrating a custom executor/store into the guarded JPA cohort.** Migrating a
*custom* executor or store to the guarded JPA execution-owner cohort is gated
by `a2a.execution.live-cohort.enabled` (default `false`; all handlers sharing
the store must use the same setting before serving traffic). When the guarded
cohort is active, the request handler boots the **expired-owner scanner**, and
expiry is rechecked against **PostgreSQL time** under the owner anchor, so a
node with a skewed JVM clock cannot extend or shorten an expiry. Recovery
reconciles the recorded owner through **exact fencing** with **no second
executor invocation** — an expired owner is fenced exactly once and the
task is never re-executed by the recovery path. **New durable LIVE admission
remains disabled** in production: enabling the cohort guards writes and
recovery; it does not expose live input (see [Storage](extra/storage.md)).

> **Limitation — live input at the RC pin.** Live duplex input is exercised
> only through the SDK's opt-in test fixtures; there is no supported production
> HTTP live binding. The RC pin (`78e1d6a1…`) provides no rule for
> distinguishing an opening live exchange from a short uplink call on the same
> task, no cross-exchange association for request-local rejections (upstream
> issue #2415 open), and no mandatory per-update or whole-batch receipt: a
> mixed message+artifact or artifact-only/chunk input stays `INDETERMINATE` on
> the public handle even when it commits server-side. The silent
> retained-cursor attach is ready without a baseline and cannot send; the
> cursorless reattach workaround is documented in the
> [Client Guide](client#silent-retained-cursor-attach-and-the-cursorless-reattach-workaround).
> Later upstream development is not part of this behavior.

The examples below use only public classes. They are checked by the Phase 3 API probes.

**Status and artifact streaming.** The emitter writes each update to the queue, and the store persists it:

```java
public void execute(RequestContext context, AgentEmitter emitter) {
    emitter.submit();
    emitter.updateStatus(TaskState.TASK_STATE_WORKING, null);
    emitter.addArtifact(List.of(new TextPart("partial result")));
    emitter.complete();
}
```

**Raw queue.** Code that already holds an `EventQueue` can build an emitter over it. Use the same `MainEventBus`, `TaskStore` and `MainEventBusProcessor` as the request handler:

```java
InMemoryQueueManager queues = new InMemoryQueueManager(taskStore, mainEventBus);
EventQueue queue = queues.createOrTap(context.getTaskId());
AgentEmitter emitter = new AgentEmitter(context, queue);
emitter.updateStatus(TaskState.TASK_STATE_WORKING, null);
```

A raw-queue emitter has no proposal provenance. `addTask`, `submitTask` and `refreshTask` throw `IllegalStateException` on it. Full-Task changes must run on the executor path, where the handler supplies that provenance.

**Refresh and propose a full Task.** Create the Task with a proposal that has no base. Then read the authoritative base and propose a change against it:

```java
Task created = emitter.taskBuilder().status(new TaskStatus(TaskState.TASK_STATE_SUBMITTED)).build();
emitter.submitTask(new TaskProposal("create", null, created)).toCompletableFuture().join();

TaskSnapshot base = emitter.refreshTask();
Task working = Task.builder(base.task()).status(new TaskStatus(TaskState.TASK_STATE_WORKING)).build();
ProposalResult result = emitter.submitTask(new TaskProposal("working", base, working))
        .toCompletableFuture().join();
```

If another writer committed first, the base is stale. The proposal then returns a `Rejected` result as a local conflict, and the task does not fail. Call `refreshTask()` again and propose on the new base.

The default `authorizationRequired(true)` refuses task creation when no `TaskAuthorizationProvider` is configured. The probes set `authorizationRequired(false)` so that they test only the store and emitter.


## Backward Compatibility with v0.3

See [Backward Compatibility](compatibility) for multi-version modules, version routing, and v0.3 client support.

## Server Integrations

- **Quarkus** — Reference implementations are Quarkus-based (JSON-RPC, gRPC, REST)
- **Jakarta EE** — [a2a-jakarta](https://github.com/wildfly-extras/a2a-jakarta) works with any Jakarta EE Web Profile runtime
- **Spring Boot** — [a2a-spring](https://github.com/soheilqalamkari/a2a-spring) provides Spring MVC JSON-RPC hosting for the official A2A Java SDK.

### Manual Wiring

For example, when wiring the server components as Spring beans, expose the event processor as a bean and pass it to the request handler. The handler starts the processor when it is constructed, including when the processor was created manually:

```java
@Configuration
class A2AServerConfiguration {

    @Bean
    MainEventBus mainEventBus() {
        return new MainEventBus();
    }

    @Bean
    MainEventBusProcessor mainEventBusProcessor(MainEventBus mainEventBus, TaskStore taskStore,
                                                PushNotificationSender pushSender, QueueManager queueManager) {
        return new MainEventBusProcessor(mainEventBus, taskStore, pushSender, queueManager);
    }

    @Bean(destroyMethod = "shutdown")
    ExecutorService a2aEventConsumerExecutor() {
        return Executors.newCachedThreadPool();
    }

    @Bean
    RequestHandler requestHandler(AgentExecutor agentExecutor, TaskStore taskStore,
                                  QueueManager queueManager, PushNotificationConfigStore pushConfigStore,
                                  MainEventBusProcessor mainEventBusProcessor,
                                  TaskAuthorizationProvider authorizationProvider,
                                  @Qualifier("a2aInternalExecutor") Executor executor,
                                  @Qualifier("a2aEventConsumerExecutor") Executor eventConsumerExecutor) {
        return DefaultRequestHandler.builder()
                .agentExecutor(agentExecutor)
                .taskStore(taskStore)
                .queueManager(queueManager)
                .pushConfigStore(pushConfigStore)
                .mainEventBusProcessor(mainEventBusProcessor)
                .authorizationProvider(authorizationProvider)
                .executor(executor)
                .eventConsumerExecutor(eventConsumerExecutor)
                .build();
    }
}
```

Register the remaining dependencies, including an `a2aInternalExecutor` bean and a `TaskAuthorizationProvider`, as Spring beans. Keep the cached event consumer executor separate from the agent executor: blocking event polling can exhaust a bounded pool under load.

Manually built handlers use blocking timeouts of 30 seconds for agent execution, 5 seconds for event consumption, and 1 second for TaskStore reconciliation. Override these with `agentCompletionTimeoutSeconds(int)`, `consumptionCompletionTimeoutSeconds(int)`, and `reconciliationTimeoutSeconds(int)` on the builder. The `a2a.blocking.*` configuration properties apply to CDI-managed handlers; manual wiring uses the builder methods.

See [CONTRIBUTING_INTEGRATIONS.md](https://github.com/a2aproject/a2a-java/blob/main/CONTRIBUTING_INTEGRATIONS.md) to submit your own integration.
