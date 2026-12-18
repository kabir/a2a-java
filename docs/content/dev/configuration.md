---
title: Configuration
description: Configure the A2A Java SDK — properties, MicroProfile Config integration, custom providers.
layout: page
---

# Configuration

The A2A Java SDK uses a flexible configuration system that works across different frameworks.

**Default behavior:** Configuration values come from `META-INF/a2a-defaults.properties` files on the classpath (provided by core modules and extras). These defaults work out of the box without any additional setup.

**Customizing configuration:**
- **Quarkus/MicroProfile Config users**: Add the `microprofile-config` integration to override defaults via `application.properties`, environment variables, or system properties
- **Spring/other frameworks**: Implement a custom `A2AConfigProvider` (see [Custom Config Providers](#custom-config-providers) below)
- **Reference implementations**: Already include the MicroProfile Config integration

## Configuration Properties

### Executor Settings

The SDK uses a dedicated executor for async operations like streaming. Default: 5 core threads, 50 max threads.

```properties
# Core thread pool size for the @Internal executor (default: 5)
a2a.executor.core-pool-size=5

# Maximum thread pool size (default: 50)
a2a.executor.max-pool-size=50

# Thread keep-alive time in seconds (default: 60)
a2a.executor.keep-alive-seconds=60

# Queue capacity for pending tasks (default: 100)
# Saturation is growth-then-reject: a full queue first grows the pool with new
# threads up to max-pool-size; only once the maximum pool is reached is an
# ordinary call rejected. This is not a plain admission bound.
a2a.executor.queue-capacity=100
```

The executor grows before it rejects: a full queue first causes new threads to
be created up to `a2a.executor.max-pool-size`, and only once the maximum pool
size is reached is an ordinary call rejected. Sizing `queue-capacity` lower
makes the pool grow to `max-pool-size` sooner; it does not cap concurrent
calls at `queue-capacity`.

### Blocking Call Timeouts

```properties
# Timeout for agent execution in blocking calls (default: 30 seconds)
a2a.blocking.agent.timeout.seconds=30

# Timeout for event consumption in blocking calls (default: 5 seconds)
a2a.blocking.consumption.timeout.seconds=5

# Timeout for TaskStore reconciliation polling in blocking calls (default: 1 second)
a2a.blocking.reconciliation.timeout.seconds=1
```

### Agent Card Caching

```properties
# HTTP Cache-Control max-age for Agent Card responses in seconds (default: 3600)
a2a.agent-card.cache.max-age=3600
```

### Request Context

```properties
# Load referenced tasks from the TaskStore and enforce authorization checks (default: true)
a2a.request-context.populate-referred-tasks=true
```

When enabled, task IDs referenced in incoming messages are looked up in the `TaskStore` and made available to the `AgentExecutor` via `RequestContext.getRelatedTasks()`. This is useful for multi-task conversations where the agent needs access to state from related tasks. Enabled by default; set to `false` to avoid extra `TaskStore` lookups when not needed.

### Authorization

```properties
# Require a TaskAuthorizationProvider to be configured (default: true)
# When true, all task operations are denied if no provider is present (fail-closed).
# Set to false for single-user deployments or testing where authorization is not needed.
a2a.authorization.required=true
```

A configured provider remains authoritative even when `a2a.authorization.required=false`; that flag only permits providerless access.

See [Task Authorization](authorization.md) for details on implementing a `TaskAuthorizationProvider`.

### JPA Task Store Authorized Listings

These settings apply when using the JPA Task Store together with a `TaskAuthorizationProvider`:

```properties
# Fallback only: maximum candidates inspected for an exact authorized count (default: 10000)
a2a.max-scanned-tasks=10000

# Fallback only: candidates fetched per query (default: 100)
a2a.authorization-scan-batch-size=100
```

`a2a.max-scanned-tasks` bounds the work performed while counting authorized tasks. The count must be exact, so a listing fails if the scan limit is reached before all matching candidates have been inspected. `a2a.authorization-scan-batch-size` controls the database fetch size within that budget. Both values must be greater than zero; invalid values cause the JPA task store to fail during initialization. These settings bound scans only for providers without `JpaTaskAuthorizationCapability`; the explicitly selected `JpaTaskAuthorizationProvider` enables database-side count/page filtering without Java candidate-scan ceilings. Increase the batch size to reduce round trips when many candidates are denied; lower it to reduce memory used per query.

### Push Notification Config Store

```properties
# Maximum push notification configs per task (default: 100)
a2a.push-notification-config.max-per-task=100
```

Limits the number of distinct push notification configurations a single task may register. Each config consumes memory and can trigger an outbound HTTP request on every task event. Re-registering an existing config ID (updating it) does not count against the limit. Both `InMemoryPushNotificationConfigStore` and `JpaDatabasePushNotificationConfigStore` enforce this limit, throwing `InvalidParamsError` when exceeded.

### Push Notifications

```properties
# Enable or disable push notification support (default: true)
a2a.push-notification.enabled=true

# Allowed URL schemes for push notification targets, comma-separated (default: https)
a2a.push-notification.url.allowed-schemes=https

# Allow push notification URLs targeting private/internal network addresses (default: false)
a2a.push-notification.url.allow-private-network-targets=false

# TTL in seconds for DNS resolution caching during URL validation (default: 30, 0 to disable)
a2a.push-notification.url.dns-cache-ttl-seconds=30

# Additional network-specific NAT64 prefixes, comma-separated (default: none)
a2a.push-notification.url.nat64-prefixes=2001:db8:1234::/48
```

**`a2a.push-notification.enabled`** controls whether the server accepts push notification configurations. When `false`, push notification configs embedded in `sendMessage` requests are silently ignored, and explicit `CreateTaskPushNotificationConfig` calls return `UnsupportedOperationError`.

**`a2a.push-notification.url.allowed-schemes`** restricts which URL schemes are accepted for push notification targets. Defaults to `https` only. To also allow plain HTTP (e.g. in development), set to `http,https`.

**`a2a.push-notification.url.allow-private-network-targets`** controls whether push notifications can target private/internal network addresses. The default (`false`) blocks 0.0.0.0/8, loopback addresses, link-local (169.254.x.x), site-local (10.x, 172.16.x, 192.168.x), RFC 6598 shared space (100.64.0.0/10), IPv6 unique-local (fc00::/7), IPv4-mapped IPv6 variants, and multicast addresses. This prevents Server-Side Request Forgery (SSRF) attacks where a client registers a push notification URL pointing to internal infrastructure. Set to `true` **only** in trusted development environments.

**`a2a.push-notification.url.dns-cache-ttl-seconds`** controls how long (in seconds) resolved DNS results are cached during URL validation. Defaults to `30`. Caching avoids a blocking DNS lookup on every push notification delivery. Set to `0` to disable caching entirely (every validation triggers a fresh DNS resolution).

**`a2a.push-notification.url.nat64-prefixes`** lists additional network-specific NAT64 IPv6 prefixes used by the deployment, separated by commas. The validator extracts and checks embedded IPv4 addresses for matching prefixes. Prefixes must be IPv6 network addresses with an RFC 6052 prefix length of `/32`, `/40`, `/48`, `/56`, `/64`, or `/96`; invalid configuration causes validation to fail. The well-known `64:ff9b::/96` prefix is always checked. Configure every translation prefix in use and enforce outbound restrictions at the network boundary, including after translation.

The `DefaultPushNotificationUrlValidator` enforces these policies. Custom implementations can be provided via CDI by implementing `PushNotificationUrlValidator`.

> **Known limitation — DNS rebinding:** hostname resolution happens at validation time, not at connection time. An attacker controlling a domain could register a URL that initially resolves to a public IP, then change the DNS record to an internal address before the next push event fires. The DNS cache reduces this window but does not eliminate it. Deployments with strict SSRF requirements should use network-level firewall rules to block outbound traffic to internal ranges.

### Publication Recovery (opt-in)

```properties
# Detect committed task results that never reached a live stream (default: false)
a2a.publication-recovery.enabled=false

# Optional bounds in milliseconds, positive, read only when enabled
a2a.publication-recovery.interval.millis=5000
a2a.publication-recovery.read-deadline.millis=5000
a2a.publication-recovery.gap-deadline.millis=10000
```

A task result is committed to the task store before it is published to the streams that watch the task. If that
publication is lost (for example a process fault between the commit and the hand-off), a stream waits for an event that
will never arrive. With `a2a.publication-recovery.enabled=true`, the server watches each task subscription
(`SubscribeToTask`) and each ordinary streaming send (`SendStreamingMessage`, and `SendInput` with a message on a streaming
binding) and closes an affected stream with an `InternalError` that asks the client to call `GetTask`. `GetTask` then returns the
committed state. Recovery never changes the task and never invents a final event. At the reorder-gap or stranded
deadline (about 10 s) the retained range is replayed when the committed event log holds the whole range; otherwise the
existing bounded close at about 30 s applies, and the client resynchronizes with an explicit `GetTask` and resubscribes if
the task is not finished. Replayed events are delivered as canonical events, so a 0.3/1.0 observer receives them without
the legacy Task-summary shaping; this is a documented limitation.

**The property is off by default. With the default, a lost publication is not detected: a stream affected by it may stay
open with no further events until the client or the agent ends it, and no recovery is guaranteed.** Deployments that want the bounded recovery
must set the property to `true`.

- **Bound.** A stream is closed within about 30 seconds of the loss with the default bounds (a reconciliation pass every
  5 s, then the 5 s authority-read and 10 s reorder-gap deadlines). The three `*.millis` keys change those bounds; they are
  read only when recovery is enabled and each must be a positive integer.
- **Invalid values.** `a2a.publication-recovery.enabled` accepts only `true` or `false` (case-insensitive); any other value, a
  non-numeric bound or a non-positive bound fails the request handler's initialization, so a misconfiguration is not
  silently ignored.
- **Task store.** Recovery needs a task store with an authoritative generation (`AtomicTaskStore`). With any other task
  store the property has no effect: the server logs a warning at startup and no stream is covered. A decorated or custom
  task store that does not implement `AtomicTaskStore` is therefore not covered either.
- **Not covered.** An artifact-only `SendInput` is a single committed write with no stream to watch. A handler
  built with `DefaultRequestHandler.builder().publicationReconciler(...)` keeps the reconciler it was given, whatever the
  property says.
- **Streaming sends.** A sender's stream carries no snapshot. If a different writer's event is committed at or before
  the sender's first generation read but reaches the stream after its attach began, whether before or after that read,
  the stream cannot show it and cannot replace it with a snapshot, so the stream is closed with the same `InternalError`
  that asks the client to call `GetTask` (the send itself is not undone). An event committed after that read is
  delivered once, as usual. A covered event that was committed before the stream's attach and is distributed only
  afterwards looks the same and is handled the same way. Nothing is added to a stream that already ended with its
  final event.

### Committed Event Log

```properties
# Keep a bounded, node-local log of committed task events for replay (default: true)
a2a.committed-event-log.enabled=true
```

The committed event log retains recently committed task events so that a gap in a live stream (see above) can be repaired
by replaying them, and so that an observation that supplies a cursor can resume after it instead of starting from a
snapshot. It is **on by default**; `a2a.committed-event-log.enabled=false` turns it off, and any value other than `true` or
`false` fails the request handler's initialization. With the log off, a gap is closed at the existing bounded deadline and a cursor
observation starts from the current snapshot.

For the JSON-RPC transport binding, the `SubscribeToTask` request (the Java client's `Client.observeTask`) accepts an optional `lastSeenGeneration` cursor for protocol version 1.1 callers. The cursor rules for JSON-RPC are:
- A negative cursor is rejected as `InvalidParamsError`.
- A caller that selected protocol version 1.0 must not pass a cursor, whatever its value: the request is rejected with `UnsupportedOperationError`. The 0.3 contract has no cursor field.
- When the cursor is retained in the node's local committed event log, observation resumes replay strictly after the cursor without an initial opening `Task` snapshot, followed by live events.
- When the cursor is expired, unknown, above the current generation, or on a node without that retained batch, observation falls back to an initial full `Task` snapshot at the current stored generation.
- Subscribing to an already-terminal task is rejected with `UnsupportedOperationError`.

The REST and gRPC transport bindings apply the same rules. On REST the cursor is the `lastSeenGeneration` query parameter of the
`:subscribe` request (a `GET` for a selected 1.1 caller, a `POST` for a selected 1.0 caller); a non-numeric value is
`InvalidParamsError` (HTTP 422, `INVALID_PARAMS`) for every caller, a negative value is `InvalidParamsError` for a selected 1.1
caller, and a selected 1.0 caller that sends a numeric cursor, negative included, gets `UnsupportedOperationError`. On gRPC the cursor is `SubscribeToTaskRequest.last_seen_generation`; a negative value is
`InvalidParamsError` (status `INVALID_ARGUMENT`, reason `INVALID_PARAMS`) and a cursor from a selected 1.0 caller is
`UnsupportedOperationError`. Over either binding a cursor on an unknown task is `TaskNotFoundError` and a cursor on an
already-terminal task is `UnsupportedOperationError`. The Java client sends the cursor, a cursor of 0 included, for a
selected 1.1 transport. A negative REST cursor from a selected 1.0 caller used to be `InvalidParamsError`; it is now
`UnsupportedOperationError`, because a selected 1.0 caller must not pass a cursor at all.

The log is node-local, in memory and bounded: it is not shared with other nodes and is empty after a restart. It keeps at
most 128 events and 2 MiB per task, 64 MiB in total and 1024 tasks, drops events after 10 minutes, and forgets a task when
its terminal batch commits. Whatever the log cannot prove it holds is not replayed. Replayed events are delivered as
canonical events, so a 0.3/1.0 observer receives them without the legacy Task-summary shaping; this is a documented limitation.

### GetTask Long-Poll

```properties
# GetTask long-poll (all optional, positive; shown with their defaults)
a2a.long-poll.max-wait.millis=30000
a2a.long-poll.recheck-interval.millis=5000
a2a.long-poll.read-deadline.millis=5000
a2a.long-poll.max-waiters=1024
```

A `GetTask` request that carries `currentGeneration` waits until the task's generation is newer than the one given, the
task is in a final state, or the maximum wait has passed, and then returns the task. A task that is already newer or final is
returned at once, and so is a request without `currentGeneration`. The wait emits no events, webhooks or replication,
and sends no push notification (a read of a legacy generation-0 row can baseline it to generation 1, which is existing
behavior shared with subscribe).

- **Task store.** Long-poll needs a task store with an authoritative generation (`AtomicTaskStore`). With any other task
  store `currentGeneration` is ignored and the call returns the current task at once.
- **Wake-up.** A commit on the same node wakes a waiter immediately. A commit made by another node, or a generation change
  that produces no event, is found by a periodic authority read, so with the defaults a waiter learns about it within about
  10 seconds (`recheck-interval` plus `read-deadline` plus a 250 ms tick).
- **Bounds.** `max-wait.millis` is the longest a call waits. `recheck-interval.millis` is the period of the authority read
  and `read-deadline.millis` is how long one read may take. `max-waiters` caps the concurrent waiters on a node. A request
  over the cap fails with an `InternalError` instead of waiting. Capacity has no error code of its own: it uses the
  transport's `InternalError` code, the same as a closed registry or an interrupted wait, and a client must not treat it as a
  task failure. That is `-32603` on JSON-RPC, HTTP 500 with status `INTERNAL` on REST and gRPC status `INTERNAL` on gRPC.
- **Threads.** A waiting call blocks its calling thread, so a transport must run it on a worker thread. The number of
  blocked threads is bounded by `max-waiters`. The gRPC reference server runs a `GetTask` that carries `currentGeneration` on
  the Quarkus worker pool, not on the bounded executor that also runs agent executions; the read keeps the CDI request
  context of the call, so identity and `@RequestScoped` beans are available as on any other call. Those worker threads are
  shared with the REST and JSON-RPC blocking routes, so size `max-waiters` with the other blocking work in mind. A waiting
  call holds one worker thread for up to `max-wait.millis`, and only registered waiters count against `max-waiters`;
  reads that are queued for a worker and have not registered yet are not counted. If the worker pool is smaller than
  `max-waiters` (the default is 1024), long polls can occupy every worker and starve the other blocking routes, so keep
  `max-waiters` well below the size of the worker pool (the Quarkus `quarkus.thread-pool.*` properties).
- **Programmatic setup.** The `a2a.committed-event-log.enabled` and `a2a.long-poll.*` properties are read when the handler
  is created by CDI. A `DefaultRequestHandler` built directly with its builder uses the defaults (log on, default
  limits) unless the builder's `committedEventLog(...)` and `longPoll(...)` are called.
- **Authorization.** The caller is authorized before the wait, again after the waiter is registered, and again on every
  wake. A caller whose access is revoked during the wait gets the authorization error, not the task.
- **Invalid values.** A non-numeric, non-positive or overflowing bound fails the request handler's initialization.
- **Disconnect.** On JSON-RPC, REST and gRPC the reference server ends the wait when the client closes the connection or
  cancels the call, so a cancelled or abandoned poll releases its waiter at once instead of holding it until
  `max-wait.millis`. A disconnect that arrives before the wait has registered is not seen, and that wait ends at its own
  maximum.
- **Bindings.** For a selected 1.1 caller the binding passes `currentGeneration` to the request handler (JSON-RPC
  `params.currentGeneration`, REST query parameter `currentGeneration`, gRPC `GetTaskRequest.current_generation`), and a
  negative value is `InvalidParamsError`. For a selected 1.0 caller `currentGeneration` and `timelineLength` stay
  `UnsupportedOperationError`. The Java client's `pollTask` sets a 90 second local limit (the server default maximum wait is
  30 seconds), so a server whose `max-wait.millis` is above about 85 seconds ends the client's poll with a deadline failure.
  The JSON-RPC, REST and gRPC client transports all enforce that limit on a poll and cancel the call when it expires.
  `Client.getTask` with `currentGeneration` uses the blocking read, which has no local deadline on REST and gRPC.
- **Delivery version.** An explicit webhook delivery version in a send, streaming send or create-configuration request
  (JSON-RPC and REST `protocolVersion`, gRPC `protocol_version`) is accepted for a selected 1.1 caller and rejected with
  `UnsupportedOperationError` for a selected 1.0 caller on every binding. The version is stored once per configuration
  (an existing configuration keeps it and rejects a conflicting explicit one with `InvalidParamsError`; a configuration
  without version metadata is `1.0`). Without an explicit version, a configuration takes the version of the request that
  creates it, and **a request without an `A2A-Version` header counts as 0.3**, so a client that sends no header (a gRPC
  client without that metadata, or a REST or JSON-RPC client that omits the header) is delivered 0.3 webhooks, which need
  the compat-0.3 module on the server's classpath. Send `A2A-Version` or set `protocolVersion` to keep 1.0 or choose 1.1.
  A custom `PushNotificationConfigStore` must implement the two-argument
  `setInfo(config, protocolVersion)` to persist a version other than 1.0; a store that implements only the one-argument
  method keeps working but never persists, and so never delivers in, a non-1.0 version.

### Cluster live-command clocks (fixture-only cohort)

```properties
# Guarded JPA execution-owner cohort (default: false)
# All handlers sharing the store must use the same setting before serving traffic.
a2a.execution.live-cohort.enabled=false
```

The guarded cohort is the JPA execution-owner cohort described in
[Storage](extra/storage.md#upgrading-shared-task-storage-to-a2a-11-drain-fence-migrate)
and the [Server Guide](server#custom-task-stores-and-emitter-patterns-optional).
It exists to support the SDK's **test fixtures**; production applications boot
with the property absent and keep the disabled live cohort and the unmodified
JPA defaults. When the cohort is active, the request handler boots the
expired-owner scanner and rechecks expiry against **PostgreSQL time** under
the owner anchor; recovery reconciles the recorded owner through exact
fencing with no second executor invocation; and **new durable LIVE admission
remains disabled** in production.

Cluster live-command expiry uses a `LiveCommandClock` (programmatic — there is
no configuration property). The clock reports the node's synchronized UTC
estimate, a monotonic sample for local bounds, its synchronization health and
a per-node uncertainty bound. The **default JVM UTC clock never reports
synchronization health**: it keeps reading UTC and the monotonic clock for
local time and bounded local timeouts, but it **fails closed** for new
remote-command admission that requires attestation and **suspends clock-based
eviction** while health is unavailable. A deployment that needs live-command
admission must inject a clock backed by an authoritative
time-synchronization provider; the SDK provides **no production time
attestation**.

CDI-installed handlers may use **one explicitly supplied deployment clock**:
an unambiguously selected `LiveCommandClock` bean is used as-is; an absent bean
keeps the fail-closed unattested default; an **ambiguous injection fails
startup** instead of guessing which clock attests the node. The programmatic
builder path (`DefaultRequestHandler.builder().liveCommandClock(...)`) is
unaffected by CDI.

> **Limitation — live input at the RC pin.** Live duplex input is exercised
> only through the SDK's opt-in test fixtures; there is no supported production
> HTTP live binding. The RC pin (`78e1d6a1…`) provides no rule for
> distinguishing an opening live exchange from a short uplink call on the same
> task, no cross-exchange association for request-local rejections (upstream
> issue #2415 open), and no mandatory per-update or whole-batch receipt: a
> mixed message+artifact or artifact-only/chunk input stays `INDETERMINATE` on
> the public handle even when it commits server-side, and exact positive
> outcomes for those shapes are unavailable. The silent retained-cursor attach
> is ready without a baseline and cannot send; the cursorless reattach
> workaround is documented in the
> [Client Guide](client#silent-retained-cursor-attach-and-the-cursorless-reattach-workaround).
> Later upstream development is not part of this behavior.

### Live fixture options (test-only)

These properties exist **only** for the SDK's opt-in test fixtures. They are
**not a production capability**: every knob is inert unless the test run sets
`a2a.test.phase5-live-fixture=true`, production applications boot with all of
them absent, and none of them exposes live input over HTTP. Operators
searching for them should treat their presence in a production configuration
as a misconfiguration.

```properties
# Master opt-in for the Phase 5 live fixture profile (default: false)
a2a.test.phase5-live-fixture=false

# Private mutual-TLS command lane; effective only under the opt-in above
a2a.test.live-command.enabled=false
a2a.test.live-command.node-id=            # falls back to a2a.test.node-id, then "node"
a2a.test.live-command.port=
a2a.test.live-command.keystore=
a2a.test.live-command.keystore-password=
a2a.test.live-command.truststore=
a2a.test.live-command.truststore-password=
a2a.test.live-command.peers=              # nodeId=https://host:port entries
a2a.test.live-command.fingerprints=       # fingerprint=nodeId allowlist entries
a2a.test.live-command.inbound-lane=8
a2a.test.live-command.cache-capacity=64
a2a.test.live-command.reply-wait-seconds=60

# Fixture administration
a2a.test.node-id=                          # node identity for fixture admin routes
a2a.test.bootstrap-epoch=false             # epoch activate+migrateAll test route;
                                           # requires a2a.task-store.writer-epoch
```

`a2a.test.live-command.enabled` is the family's enable toggle: the private
command lane exists only when it is `true` **and**
`a2a.test.phase5-live-fixture=true`. See the fixture-only live note in the
[Client Guide](client#live-input-is-fixture-only).

### Tuning Guidelines

- **Streaming Performance**: The executor handles streaming subscriptions. Too few threads can cause timeouts under concurrent load.
- **Resource Management**: The dedicated executor prevents streaming operations from competing with the ForkJoinPool.
- **Concurrency**: In production with high concurrent streaming, increase pool sizes accordingly.
- **Agent Timeouts**: LLM-based agents may need longer timeouts (60-120s) compared to simple agents.
- **Reconciliation Timeout**: Increase if blocking calls fail with "Could not find a Task/Message" under heavy load or with slow TaskStore implementations.

## MicroProfile Config Integration

Add the integration dependency to override configuration via standard MicroProfile Config sources:

```xml
<dependency>
    <groupId>org.a2aproject.sdk</groupId>
    <artifactId>a2a-java-sdk-microprofile-config</artifactId>
    <version>$\{org.a2aproject.sdk.version}</version>
</dependency>
```

Once added, you can set any A2A property through:

**application.properties:**
```properties
a2a.executor.core-pool-size=10
a2a.executor.max-pool-size=100
a2a.blocking.agent.timeout.seconds=60
```

**Environment variables:**
```bash
export A2A_EXECUTOR_CORE_POOL_SIZE=10
export A2A_BLOCKING_AGENT_TIMEOUT_SECONDS=60
```

**System properties:**
```bash
java -Da2a.executor.core-pool-size=10 -jar your-app.jar
```

### Configuration Fallback Chain

```
MicroProfile Config Sources (application.properties, env vars, -D flags)
  | (not found?)
DefaultValuesConfigProvider
  -> Scans classpath for ALL META-INF/a2a-defaults.properties files
  -> Merges all discovered properties together
  -> Throws exception if duplicate keys found
  | (property exists?)
Return merged default value
  | (not found?)
IllegalArgumentException
```

All `META-INF/a2a-defaults.properties` files (from server-common, extras modules, etc.) are loaded and merged together by `DefaultValuesConfigProvider` at startup. This is not a sequential fallback chain, but a single merged set of defaults.

### Framework Compatibility

The MicroProfile Config integration works with any MicroProfile Config implementation:

- **Quarkus** -- Built-in MicroProfile Config support
- **Helidon** -- Built-in MicroProfile Config support
- **Open Liberty** -- Built-in MicroProfile Config support
- **WildFly/JBoss EAP** -- Add `smallrye-config` dependency
- **Other Jakarta EE servers** -- Add MicroProfile Config implementation

## Custom Config Providers

If you're using a different framework (Spring, Micronaut, etc.), implement your own `A2AConfigProvider`:

```java
@ApplicationScoped
@Alternative
@Priority(100)  // Higher than MicroProfileConfigProvider's priority of 50
public class MyConfigProvider implements A2AConfigProvider {

    private final Properties customConfig;

    @Inject
    DefaultValuesConfigProvider defaultValues;

    MyConfigProvider() {
        customConfig = loadFromYourFramework();
    }

    @Override
    public String getValue(String name) {
        String value = customConfig.getProperty(name);
        if (value != null) {
            return value;
        }
        return defaultValues.getValue(name);
    }

    @Override
    public Optional<String> getOptionalValue(String name) {
        String value = customConfig.getProperty(name);
        if (value != null) {
            return Optional.of(value);
        }
        return defaultValues.getOptionalValue(name);
    }
}
```

**Note:** The reference server implementations (Quarkus-based) automatically include the MicroProfile Config integration, so properties work out of the box in `application.properties`.
