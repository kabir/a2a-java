package org.a2aproject.sdk.client;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.a2aproject.sdk.client.transport.spi.ClientFeature;
import org.a2aproject.sdk.client.transport.spi.VersionedClientTransport;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.DeleteTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.GetExtendedAgentCardParams;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsResult;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.jspecify.annotations.Nullable;

/**
 * A minimal provider that implements only what a pre-Phase-4 custom transport implements: every established
 * operation is recorded and then fails the test. The additive companions ({@code observe}, {@code getTaskAsync},
 * ...) are deliberately NOT overridden, so they exercise the {@link VersionedClientTransport} defaults.
 */
class StubVersionedTransport implements VersionedClientTransport {

    final List<String> calls = new CopyOnWriteArrayList<>();
    private final String version;

    StubVersionedTransport(String version) {
        this.version = version;
    }

    @Override
    public String protocolVersion() {
        return version;
    }

    @Override
    public Set<ClientFeature> capabilities() {
        return Set.of(ClientFeature.ORDINARY, ClientFeature.UNKNOWN_VARIANT_SKIP);
    }

    int count(String method) {
        return (int) calls.stream().filter(method::equals).count();
    }

    private <T> T unexpected(String method) {
        calls.add(method);
        throw new AssertionError("unexpected call to " + method);
    }

    @Override
    public EventKind sendMessage(MessageSendParams request, @Nullable ClientCallContext context) {
        return unexpected("sendMessage");
    }

    @Override
    public void sendMessageStreaming(MessageSendParams request, Consumer<StreamingEventKind> eventConsumer,
            Consumer<Throwable> errorConsumer, @Nullable ClientCallContext context) {
        unexpected("sendMessageStreaming");
    }

    @Override
    public Task getTask(TaskQueryParams request, @Nullable ClientCallContext context) {
        return unexpected("getTask");
    }

    @Override
    public Task cancelTask(CancelTaskParams request, @Nullable ClientCallContext context) {
        return unexpected("cancelTask");
    }

    @Override
    public ListTasksResult listTasks(ListTasksParams request, @Nullable ClientCallContext context) {
        return unexpected("listTasks");
    }

    @Override
    public TaskPushNotificationConfig createTaskPushNotificationConfiguration(TaskPushNotificationConfig request,
            @Nullable ClientCallContext context) {
        return unexpected("createTaskPushNotificationConfiguration");
    }

    @Override
    public TaskPushNotificationConfig getTaskPushNotificationConfiguration(
            GetTaskPushNotificationConfigParams request, @Nullable ClientCallContext context) {
        return unexpected("getTaskPushNotificationConfiguration");
    }

    @Override
    public ListTaskPushNotificationConfigsResult listTaskPushNotificationConfigurations(
            ListTaskPushNotificationConfigsParams request, @Nullable ClientCallContext context) {
        return unexpected("listTaskPushNotificationConfigurations");
    }

    @Override
    public void deleteTaskPushNotificationConfigurations(DeleteTaskPushNotificationConfigParams request,
            @Nullable ClientCallContext context) {
        unexpected("deleteTaskPushNotificationConfigurations");
    }

    @Override
    public void subscribeToTask(TaskIdParams request, Consumer<StreamingEventKind> eventConsumer,
            Consumer<Throwable> errorConsumer, @Nullable ClientCallContext context) {
        unexpected("subscribeToTask");
    }

    @Override
    public AgentCard getExtendedAgentCard(GetExtendedAgentCardParams params, @Nullable ClientCallContext context) {
        return unexpected("getExtendedAgentCard");
    }

    @Override
    public void close() {
    }
}
