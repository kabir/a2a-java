---
title: A2A Client Guide
description: Communicate with A2A-compliant agents using the A2A Java SDK client.
layout: page
---

# A2A Client

The A2A Java SDK provides a Java client for communicating with any A2A-compliant agent. Supports JSON-RPC 2.0, gRPC, and HTTP+JSON/REST transports.

## 1. Add the Client Dependency

```xml
<dependency>
    <groupId>org.a2aproject.sdk</groupId>
    <artifactId>a2a-java-sdk-client</artifactId>
    <!-- Use a released version from https://github.com/a2aproject/a2a-java/releases -->
    <version>$\{org.a2aproject.sdk.version}</version>
</dependency>
```

The client artifact includes the JSON-RPC transport by default. For gRPC or REST, add the corresponding transport:

```xml
<!-- gRPC transport -->
<dependency>
    <groupId>org.a2aproject.sdk</groupId>
    <artifactId>a2a-java-sdk-client-transport-grpc</artifactId>
    <version>$\{org.a2aproject.sdk.version}</version>
</dependency>

<!-- HTTP+JSON/REST transport -->
<dependency>
    <groupId>org.a2aproject.sdk</groupId>
    <artifactId>a2a-java-sdk-client-transport-rest</artifactId>
    <version>$\{org.a2aproject.sdk.version}</version>
</dependency>
```

## 2. Create a Client

```java
// Resolve the agent card from the server
AgentCard agentCard = A2ACardResolver.builder()
        .baseUrl("http://localhost:1234")
        .build()
        .getAgentCard();

// Configure accepted output modes
ClientConfig clientConfig = new ClientConfig.Builder()
        .setAcceptedOutputModes(List.of("text"))
        .build();

// Define event consumers
List<BiConsumer<ClientEvent, AgentCard>> consumers = List.of(
    (event, card) -> {
        if (event instanceof MessageEvent messageEvent) {
            // handle message
        } else if (event instanceof TaskEvent taskEvent) {
            // handle task
        } else if (event instanceof TaskUpdateEvent updateEvent) {
            // handle task update
        }
    }
);

// Build the client
Client client = Client
        .builder(agentCard)
        .clientConfig(clientConfig)
        .withTransport(JSONRPCTransport.class, new JSONRPCTransportConfig())
        .addConsumers(consumers)
        .streamingErrorHandler(error -> { /* handle errors */ })
        .build();
```

## 3. Send Messages

```java
// Send a text message (streaming used automatically if supported)
Message message = A2A.toUserMessage("tell me a joke");
client.sendMessage(message);

// Send with per-call custom consumers
client.sendMessage(message, customConsumers, customErrorHandler);

// Send with a call context
client.sendMessage(message, clientCallContext);
```

## Task Management

```java
// Get task state
Task task = client.getTask(new TaskQueryParams("task-1234"));
Task task = client.getTask(new TaskQueryParams("task-1234", 10)); // with history limit

// Cancel a task
Task cancelled = client.cancelTask(new CancelTaskParams("task-1234"));

// Subscribe to an ongoing task
client.subscribeToTask(new TaskIdParams("task-1234"));
client.subscribeToTask(taskIdParams, customConsumers, customErrorHandler);

// Retrieve the server agent card
AgentCard serverCard = client.getExtendedAgentCard();
```

## A2A 1.1 Input and Observation (Optional)

With a selected 1.1 transport that supports the decoded input companions, a client can send input and observe its result. The observation is a local, single-subscriber view. It is not a task subscription and never cancels the remote task:

```java
TaskObservation observation = client.sendInputObserved(
        new SendInputParams(message, List.of(), null, null, null), null);
observation.completion().thenAccept(end -> System.out.println("ended: " + end));
TaskView view = observation.currentView();
```

Cancelling or closing the observation only detaches the local read. The client never resends or rebases a request after a mismatch, timeout or uncertain outcome. A typed mismatch is returned to the caller.

### Input outcomes and their evidence

An input submitted to a live session is reported as an `InputOutcome`: a `Kind`
of `NOT_SENT`, `REJECTED`, `COMMITTED` or `INDETERMINATE`, paired with an
`Evidence` level of `NONE`, `PRE_DISPATCH`, `EXACT_MESSAGE_UPDATE`,
`EXACT_REQUEST_ACKNOWLEDGEMENT` or `EXACT_REQUEST_REJECTION`, plus the task ID,
protocol reference and cause where they are known:

- `NOT_SENT` — the input never left the client (for example it expired while
  queued, with a `TimeoutException` cause; evidence `PRE_DISPATCH` when the
  deadline was observed before dispatch).
- `REJECTED` — the server rejected the input; `EXACT_REQUEST_REJECTION` is
  exact evidence naming this input.
- `COMMITTED` — the input is proven committed server-side; a message-only
  input can commit with `EXACT_MESSAGE_UPDATE` (an authoritative update event
  for the exact message) or `EXACT_REQUEST_ACKNOWLEDGEMENT` (an opening
  acknowledgement).
- `INDETERMINATE` — no exact evidence is available for this input shape.

At the pinned 1.1-RC revision `78e1d6a1…` there is **no mandatory per-update or
whole-batch receipt**, and `artifactId` is not a request correlation token
(it identifies a mutable artifact, not an individual chunk or append). For a
mixed message+artifact batch or an artifact-only/chunk input, no exact
positive evidence exists at the pin: the handle stays `INDETERMINATE` **by
design**, even when the input commits server-side. This is a protocol
boundary, not an SDK limitation; do not treat a later authoritative event or a
current task snapshot as proof of a particular ambiguous input.

Selected 1.1 also accepts `timelineLength` on task queries. A selected 1.0 server rejects it:

```java
Task task = client.getTask(new TaskQueryParams("task-1234", null, null, null, 50));
```

### Long-polling a task and resuming an observation (selected 1.1)

A selected 1.1 client can wait for a newer task state with `currentGeneration`, and resume an observation after the last generation it saw with `lastSeenGeneration`:

```java
// Wait until the task's generation is above 7, the task is final, or the server's maximum wait passes.
TaskQueryParams query = TaskQueryParams.builder().id("task-1234").currentGeneration(7L).build();
TaskObservation poll = client.pollTask(query, null);       // cancellable, bounded by a 90 second local limit
Task latest = client.getTask(query);                       // blocking form, no local deadline on REST and gRPC

// Resume a stream after generation 7. The first frame may be a snapshot if the server cannot replay.
TaskObservation stream = client.observeTask(new ObserveTaskParams("task-1234", 7L, null), null);
```

- `pollTask` returns one `Task` and then completes. Hitting the server's maximum wait returns the unchanged task, which is not an error; call again with the generation you now hold. Cancelling the observation detaches the local call only; it never cancels the task.
- The local limit of `pollTask` is 90 seconds (`SpiCallOptions.DEFAULT_LONG_POLL_TIMEOUT`), above the default server wait of 30 seconds. A server configured with `a2a.long-poll.max-wait.millis` above about 85 seconds ends the poll with a deadline failure on the client. `Client.getTask` with `currentGeneration` uses the blocking read, which has no local deadline on the REST and gRPC transports; prefer `pollTask`.
- A server that is at its waiter capacity (`a2a.long-poll.max-waiters`) fails the poll with an `InternalError`. It is not a task failure: retry later or read without `currentGeneration`.
- `observeTask` needs streaming on both sides. The server replays strictly after the cursor only if its node-local, in-memory committed event log still holds that range; otherwise (expired, unknown, above the current generation, other node, restart) the stream starts with the current snapshot. A terminal task is rejected. A retained cursor also changes what an attach may do — see [Silent retained-cursor attach and the cursorless-reattach workaround](#silent-retained-cursor-attach-and-the-cursorless-reattach-workaround).
- `currentGeneration` and `lastSeenGeneration` are rejected locally for a selected 1.0 client (the 0.3 compatibility client has neither field), and the client never falls back to an established call that would silently drop them. A custom `VersionedClientTransport` must override `getTaskAsync`/`getTaskDecoded` and `observe` to carry them; see its Javadoc.

### Silent retained-cursor attach and the cursorless-reattach workaround

A `subscribe` attach that carries a retained `lastSeenGeneration` cursor is
**silent**: it reaches readiness with `ViewSync.NO_BASELINE` (no opening `Task`
snapshot is sent) and it **has no permission to send**. A queued input on such
an attach expires as `NOT_SENT` with `PRE_DISPATCH` evidence (a
`TimeoutException` cause) and never reaches the executor — the send gate is
closed by proven task binding, not by transport headers.

A caller who needs to send after resuming with a cursor must use the
cursorless-reattach workaround:

1. Explicitly close the retained-cursor attach.
2. Reattach **without** a cursor and await the opening `Task` (the session
   synchronizes, `ViewSync.SYNCHRONIZED`, with an authoritative baseline).
3. Submit the new input — it commits with `EXACT_MESSAGE_UPDATE` evidence and
   is delivered to the executor exactly once.

An opening `subscribe` without input creates no input handle; only a reattach
with a fresh input creates one.

There is also a **cursor/snapshot tension** at the pin: a set
`lastSeenGeneration` forbids an opening `Task` snapshot (the server replays
after the cursor instead), while an unavailable cursor requires one. The
combined edge — which rule wins when both apply — is unspecified at the pinned
RC revision `78e1d6a1…`; it is recorded here as a limitation, not resolved in
prose.

### Live input is fixture-only

Live duplex input is exercised only through the SDK's **opt-in test fixtures**:
the `a2a.test.live-command.*` family (enabled via
`a2a.test.live-command.enabled`, effective only under the
`a2a.test.phase5-live-fixture` opt-in). There is no supported production HTTP
live binding: at the RC pin there is no rule for distinguishing an opening
live exchange from a short uplink call on the same task, and no cross-exchange
association for request-local rejections (upstream issue #2415 is open). The
JPA durable LIVE admission stays disabled in production. Do not infer an
advertised `ClientFeature.LIVE` for REST or JSON-RPC — those transports do not
advertise live support.

> **Limitation — live input at the RC pin.** Live duplex input is exercised
> only through the SDK's opt-in test fixtures; there is no supported production
> HTTP live binding. The RC pin provides no rule for distinguishing an opening
> live exchange from a short uplink call on the same task, no cross-exchange
> association for request-local rejections (upstream issue #2415 open), and no
> mandatory per-update or whole-batch receipt: a mixed message+artifact or
> artifact-only/chunk input stays `INDETERMINATE` on the public handle even
> when it commits server-side, and exact positive outcomes for those shapes
> are unavailable. The silent retained-cursor attach is ready without a
> baseline and cannot send; use the cursorless reattach workaround documented
> above. These boundaries follow the pinned RC revision `78e1d6a1…`; later
> upstream development is not part of this behavior.

## Push Notifications

```java
// Set a push notification configuration
TaskPushNotificationConfig taskConfig = TaskPushNotificationConfig.builder()
        .id("config-4567")
        .taskId("task-1234")
        .url("https://example.com/callback")
        .authentication(new AuthenticationInfo("bearer", "my-token"))
        .build();

TaskPushNotificationConfig created = client.createTaskPushNotificationConfiguration(taskConfig);

// Get a specific configuration
TaskPushNotificationConfig config = client.getTaskPushNotificationConfiguration(
        new GetTaskPushNotificationConfigParams("task-1234", "config-4567"));

// List configurations
ListTaskPushNotificationConfigsResult result =
        client.listTaskPushNotificationConfigurations(
                new ListTaskPushNotificationConfigsParams("task-1234"));

// Delete a configuration
client.deleteTaskPushNotificationConfigurations(
        new DeleteTaskPushNotificationConfigParams("task-1234", "config-4567"));
```

## Transport Configuration

### Client Interceptor Payloads

Client call interceptors receive a non-null request payload and must return a
`PayloadAndHeaders` with a non-null payload. The `PayloadAndHeaders` constructor
throws `IllegalArgumentException` if the payload is null. Headers may still be
null, in which case they are treated as an empty map.

**Migration:** Existing interceptors that construct `PayloadAndHeaders` with a
null payload must pass through the received payload or provide a non-null
replacement of the appropriate request type. For an interceptor that only
changes headers, return the original payload:

```java
return new PayloadAndHeaders(payload, updatedHeaders);
```

For REST extended-agent-card calls, interceptors previously received a null
payload. They now receive a `GetExtendedAgentCardRequest.Builder` containing
the tenant, or an empty tenant string when none was supplied. The REST URL uses
the tenant from the request returned by the interceptor, including when it
returns a replacement `GetExtendedAgentCardRequest`.

### JSON-RPC with a Custom HTTP Client

```java
// Native redirects must remain disabled when using followRedirects(true), so the SDK can apply RedirectHeaderPolicy.
HttpClient jdkHttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build();

Client client = Client
        .builder(agentCard)
        .withTransport(JSONRPCTransport.class,
                new JSONRPCTransportConfig(new JdkA2AHttpClient(jdkHttpClient)))
        .build();
```

### Setting a Custom `Host` Header

The JDK-based `JdkA2AHttpClient` (the default) delegates to `java.net.http.HttpClient`,
which rejects an explicit `Host` header (`addHeader("Host", ...)`) with an
`IllegalArgumentException` unless the JVM is started with
`-Djdk.httpclient.allowRestrictedHeaders=host`. This is a JDK-wide restriction and
cannot be worked around per-client-instance.

If you need to send a custom `Host` header — for example, connecting directly to an
instance by IP while presenting the hostname a load balancer would normally supply —
either set that JVM property, or use the `VertxA2AHttpClient` from the
`a2a-java-sdk-http-client-vertx` extra, which does not build on `java.net.http.HttpClient`
and has no such restriction:

```java
// Both resources are closed separately because Client.close() does not close an injected
// A2AHttpClient. VertxA2AHttpClient's no-args constructor also owns the Vert.x instance.
try (VertxA2AHttpClient httpClient = new VertxA2AHttpClient()) {
    try (Client client = Client
            .builder(agentCard)
            .withTransport(JSONRPCTransport.class,
                    new JSONRPCTransportConfig(httpClient))
            .build()) {
        // use client...
    }
}
```

### REST with a Custom HTTP Client

```java
A2AHttpClient customHttpClient = ...

Client client = Client
        .builder(agentCard)
        .withTransport(RestTransport.class, new RestTransportConfig(customHttpClient))
        .build();
```

### Protocol version selection

New shared clients select protocol **1.1** by default. This support targets the experimental
1.1 RC; later 1.1 features are not yet complete. To keep an existing 1.0 integration on
its original contract, configure the version explicitly:

```java
ClientConfig config = ClientConfig.builder().setProtocolVersion("1.0").build();
Client client = Client.builder(agentCard).clientConfig(config)
        .withTransport(JSONRPCTransport.class, new JSONRPCTransportConfig()).build();
```

The selected version is immutable. Card selection requires that exact version before
applying transport preferences; an unavailable version fails without negotiation or
fallback. Protocol 0.3 clients remain in their separate compatibility modules.

### gRPC

```java
GrpcManagedChannelOptions channelOptions = GrpcManagedChannelOptions.builder().build();

try (Client client = Client
        .builder(agentCard)
        .withTransport(GrpcTransport.class, new GrpcTransportConfigBuilder()
                .managedChannel(channelOptions)
                .build())
        .build()) {
    // use client...
}
```

The SDK creates a dedicated Netty channel and closes it when the client closes. TLS with
system trust is enabled by default. For a local plaintext server, add `.usePlaintext()`
to the options builder. To send static authentication headers, use
`.authentication(Map.of("authorization", "Bearer " + token))`.


Existing raw `Channel` constructors and arbitrary `channelFactory` configurations retain
their Java signatures but are rejected when creating a transport for **both 1.0 and 1.1**.
Migrate to `managedChannel` options or `GrpcTransport.createManaged`; each transport owns
its dedicated channel. SDK `ClientCallInterceptor` and SDK OpenTelemetry wrappers remain
supported. Arbitrary gRPC interceptors, credentials, channel sharing and builder callbacks
are outside this supported configuration.

The owned channel uses private stock DNS resolution and an audited stock pick-first
provider. A custom global pick-first provider causes construction to fail; global resolver
replacements, proxies and DNS service-config policies are not applied. This isolation
relies on the pinned gRPC 1.81.0 implementation and requires a new audit on dependency changes.

### Multiple Transports

```java
Client client = Client
        .builder(agentCard)
        .withTransport(GrpcTransport.class, new GrpcTransportConfigBuilder()
                .managedChannel(GrpcManagedChannelOptions.builder().build())
                .build())
        .withTransport(JSONRPCTransport.class, new JSONRPCTransportConfig())
        .withTransport(RestTransport.class, new RestTransportConfig())
        .build();
```

### SSE Parser Configuration

The client uses a Server-Sent Events (SSE) parser for streaming responses. You can tune its limits via `SSEParserConfig` to handle agents that return large payloads (e.g., large artifacts or tool results):

| Parameter        | Description                                              | Default   |
|------------------|----------------------------------------------------------|-----------|
| `maxLineLength`  | Max bytes per raw SSE line (`0` = disabled)               | 1 MB      |
| `maxBufferLines` | Max `data:` lines per event block                        | 1 000     |
| `maxBufferChars` | Max total characters across all `data:` values per event | 1 MB      |

The defaults are suitable for most deployments. To override them, build a custom `SSEParserConfig` and pass it to the HTTP client.

> **Security note:** setting `maxLineLength` to `0` disables the per-line memory protection entirely. Without this limit, a malicious server sending a single unterminated line (no newline) can consume unbounded memory — `maxBufferChars` only limits accumulated `data:` field values _after_ lines have been decoded, not the raw line itself. Only disable the per-line check when you trust the remote agent or have other safeguards (e.g. a reverse proxy with its own line-length limit). Note that `maxLineLength` is enforced as a byte limit on raw UTF-8 data; for ASCII content (the common case) bytes and characters are equivalent.

```java
SSEParserConfig sseConfig = SSEParserConfig.builder()
        .maxLineLength(4 * 1024 * 1024)   // 4 MB per line
        .maxBufferChars(4 * 1024 * 1024)   // 4 MB per event
        .build();

// Pass to JdkA2AHttpClient, then to your transport config
JdkA2AHttpClient httpClient = JdkA2AHttpClient.withSseConfig(sseConfig);

Client client = Client
        .builder(agentCard)
        .withTransport(JSONRPCTransport.class, new JSONRPCTransportConfig(httpClient))
        .build();
```

## Observability (Optional)

Add distributed tracing and W3C Trace Context propagation to client calls with the [OpenTelemetry extras modules](extra/opentelemetry#client).

## Communicating with v0.3 Agents

See [Backward Compatibility](compatibility#client-communicating-with-v03-agents) for using `Client_v0_3` with older protocol agents.

## Examples

See [Examples](examples) for Hello World walkthroughs and sample applications.
