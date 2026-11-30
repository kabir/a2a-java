package org.a2aproject.sdk.client;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.a2aproject.sdk.client.transport.spi.TaskDecodeEvidence;
import org.a2aproject.sdk.client.transport.spi.TransportFrame;
import org.a2aproject.sdk.client.transport.spi.TransportResult;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.ObserveTaskParams;
import org.a2aproject.sdk.spec.SendInputParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

/** Selected 1.1 stops rejecting cursor, current generation and delivery version; selected 1.0 still does. */
class ClientInputPolicyTest {

    private static final String TASK = "task";

    @Test
    void cursorIsAcceptedForSelectedOneOneAndRejectedForOneZero() {
        GenerationReliability reliability = new GenerationReliability();
        ObserveTaskParams cursor = new ObserveTaskParams(TASK, 3L, "tenant");

        assertDoesNotThrow(() -> ClientInputPolicy.validateObserve("1.1", cursor, reliability));
        assertDoesNotThrow(() -> ClientInputPolicy.validateObserve("1.1",
                new ObserveTaskParams(TASK, null, null), reliability));
        assertThrows(A2AClientException.class, () -> ClientInputPolicy.validateObserve("1.0", cursor, reliability));
    }

    @Test
    void currentGenerationIsAcceptedForSelectedOneOneAndRejectedForOneZero() {
        GenerationReliability reliability = new GenerationReliability();
        TaskQueryParams poll = TaskQueryParams.builder().id(TASK).currentGeneration(3L).build();

        assertDoesNotThrow(() -> ClientInputPolicy.validateTaskQuery("1.1", poll, reliability));
        assertThrows(A2AClientException.class, () -> ClientInputPolicy.validateTaskQuery("1.0", poll, reliability));
        // the pre-existing 1.0 timeline rejection is unchanged
        assertThrows(A2AClientException.class, () -> ClientInputPolicy.validateTaskQuery("1.0",
                TaskQueryParams.builder().id(TASK).timelineLength(1).build(), reliability));
    }

    @Test
    void deliveryVersionIsAcceptedForSelectedOneOneAndRejectedForOneZero() {
        TaskPushNotificationConfig versioned = TaskPushNotificationConfig.builder().id("c").taskId(TASK)
                .url("https://example.test/hook").protocolVersion("1.1").build();
        TaskPushNotificationConfig plain = TaskPushNotificationConfig.builder().id("c").taskId(TASK)
                .url("https://example.test/hook").build();

        assertDoesNotThrow(() -> ClientInputPolicy.validatePushNotificationConfig("1.1", versioned));
        assertDoesNotThrow(() -> ClientInputPolicy.validatePushNotificationConfig("1.1", plain));
        assertDoesNotThrow(() -> ClientInputPolicy.validatePushNotificationConfig("1.0", plain));
        assertThrows(A2AClientException.class,
                () -> ClientInputPolicy.validatePushNotificationConfig("1.0", versioned));
    }

    @Test
    void sendConfigurationDeliveryVersionFollowsTheStandAlonePushConfigRule() {
        AgentCard card = AgentCard.builder().name("test").description("test").version("test")
                .capabilities(AgentCapabilities.builder().build()).defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text")).skills(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://localhost", null, "1.1")))
                .build();
        SendInputParams versioned = send(TaskPushNotificationConfig.builder().id("c").taskId(TASK)
                .url("https://example.test/hook").protocolVersion("1.1").build());
        SendInputParams plain = send(TaskPushNotificationConfig.builder().id("c").taskId(TASK)
                .url("https://example.test/hook").build());

        // selected 1.1 creates the config, so the explicit delivery version is accepted like a stand-alone create
        assertDoesNotThrow(() -> ClientInputPolicy.validateSend("1.1", versioned, card, new GenerationReliability()));
        assertDoesNotThrow(() -> ClientInputPolicy.validateSend("1.1", plain, card, new GenerationReliability()));
        // a 1.0 request has no delivery-version field: still rejected locally, and without a push config it is fine
        assertThrows(A2AClientException.class, () -> ClientInputPolicy.validateSend("1.0", versioned, card));
        assertDoesNotThrow(() -> ClientInputPolicy.validateSend("1.0", plain, card));
    }

    private static SendInputParams send(TaskPushNotificationConfig push) {
        return SendInputParams.builder()
                .message(Message.builder().role(Message.Role.ROLE_USER).parts(new TextPart("go")).build())
                .configuration(MessageSendConfiguration.builder().taskPushNotificationConfig(push).build())
                .build();
    }

    @Test
    void taintedTaskRejectsCursorAndCurrentGenerationButNotPlainReads() {
        GenerationReliability reliability = new GenerationReliability();
        Task zero = Task.builder().id(TASK).contextId("ctx").status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .generation(0).history(List.of()).artifacts(List.of()).timeline(List.of()).build();
        reliability.reduceFrame(new ClientTaskReducer(), new TransportFrame(zero, false, List.of(), null, 1));
        ObserveTaskParams cursor = new ObserveTaskParams(TASK, 3L, null);
        TaskQueryParams poll = TaskQueryParams.builder().id(TASK).currentGeneration(3L).build();

        assertThrows(A2AClientException.class, () -> ClientInputPolicy.validateObserve("1.1", cursor, reliability));
        assertThrows(A2AClientException.class, () -> ClientInputPolicy.validateTaskQuery("1.1", poll, reliability));
        assertDoesNotThrow(() -> ClientInputPolicy.validateObserve("1.1",
                new ObserveTaskParams(TASK, null, null), reliability));
        assertDoesNotThrow(() -> ClientInputPolicy.validateTaskQuery("1.1", new TaskQueryParams(TASK), reliability));
        assertDoesNotThrow(() -> ClientInputPolicy.validateObserve("1.1",
                new ObserveTaskParams("other", 3L, null), reliability));
    }

    @Test
    void repeatedReadGenerationsAreNotATaintButAZeroGenerationReadIs() {
        GenerationReliability reliability = new GenerationReliability();
        Task same = Task.builder().id(TASK).contextId("ctx").status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                .generation(5).history(List.of()).artifacts(List.of()).timeline(List.of()).build();
        TransportResult<Task> result = new TransportResult<>(same, List.of(new TaskDecodeEvidence(TASK, List.of(), false)));
        TaskQueryParams poll = TaskQueryParams.builder().id(TASK).currentGeneration(5L).build();

        // a long-poll timeout returns the unchanged state, so equal read generations are legitimate
        for (int i = 0; i < 3; i++) {
            reliability.reduceRead(new ClientTaskReducer(), result, null, null);
        }
        assertDoesNotThrow(() -> ClientInputPolicy.validateTaskQuery("1.1", poll, reliability));

        Task zero = Task.builder(same).generation(0).build();
        reliability.reduceRead(new ClientTaskReducer(), new TransportResult<>(zero,
                List.of(new TaskDecodeEvidence(TASK, List.of(), false))), null, null);
        assertThrows(A2AClientException.class, () -> ClientInputPolicy.validateTaskQuery("1.1", poll, reliability));
    }
}
