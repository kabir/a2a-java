package org.a2aproject.sdk.grpc.utils;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSyntaxException;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.util.JsonFormat;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.a2aproject.sdk.grpc.StreamRequest;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.jsonrpc.common.json.IdJsonMappingException;
import org.a2aproject.sdk.jsonrpc.common.json.InvalidParamsJsonMappingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonMappingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.json.MethodNotFoundJsonMappingException;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2AMessage;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2ARequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2AResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.CancelTaskRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.CancelTaskResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.CreateTaskPushNotificationConfigRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.CreateTaskPushNotificationConfigResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.DeleteTaskPushNotificationConfigRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.DeleteTaskPushNotificationConfigResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetExtendedAgentCardRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetExtendedAgentCardResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskPushNotificationConfigRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskPushNotificationConfigResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTaskPushNotificationConfigsRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTaskPushNotificationConfigsResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ObserveTaskRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendInputRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendInputStreamingRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendLiveMessageRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SubscribeToTaskRequest;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.ContentTypeNotSupportedError;
import org.a2aproject.sdk.spec.ExtendedAgentCardNotConfiguredError;
import org.a2aproject.sdk.spec.ExtensionSupportRequiredError;
import org.a2aproject.sdk.spec.GetExtendedAgentCardParams;
import org.a2aproject.sdk.spec.InvalidAgentResponseError;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.InvalidRequestError;
import org.a2aproject.sdk.spec.JSONParseError;
import org.a2aproject.sdk.spec.MethodNotFoundError;
import org.a2aproject.sdk.spec.PushNotificationNotSupportedError;
import org.a2aproject.sdk.spec.TaskNotCancelableError;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.a2aproject.sdk.spec.VersionNotSupportedError;
import org.a2aproject.sdk.spec.util.ErrorDetail;
import org.a2aproject.sdk.spec.util.ProtocolVersions;
import org.a2aproject.sdk.spec.util.Utils;
import org.jspecify.annotations.Nullable;

import static org.a2aproject.sdk.spec.A2AMethods.CANCEL_TASK_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.DELETE_TASK_PUSH_NOTIFICATION_CONFIG_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.GET_EXTENDED_AGENT_CARD_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.GET_TASK_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.GET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.LIST_TASK_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.LIST_TASK_PUSH_NOTIFICATION_CONFIG_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SEND_LIVE_MESSAGE_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SEND_MESSAGE_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SEND_STREAMING_MESSAGE_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SUBSCRIBE_TO_TASK_METHOD;

/**
 * Utilities for converting between JSON-RPC 2.0 messages and Protocol Buffer objects.
 * <p>
 * This class provides a unified strategy for handling JSON-RPC requests and responses in the A2A SDK
 * by bridging the JSON-RPC transport layer with Protocol Buffer-based internal representations.
 *
 * <h2>Conversion Strategy</h2>
 * The conversion process follows a two-step approach:
 * <ol>
 * <li><b>JSON → Proto:</b> JSON-RPC messages are parsed using Gson, then converted to Protocol Buffer
 * objects using Google's {@link JsonFormat} parser. This ensures consistent handling of field names,
 * types, and nested structures according to the proto3 specification.</li>
 * <li><b>Proto → Spec:</b> Protocol Buffer objects are converted to A2A spec objects using
 * {@link ProtoUtils.FromProto} converters, which handle type mappings and create immutable
 * spec-compliant Java objects.</li>
 * </ol>
 *
 * <h2>Request Processing Flow</h2>
 * <pre>
 * Incoming JSON-RPC Request
 *   ↓ parseRequestBody(String)
 * Validate version, id, method
 *   ↓ parseMethodRequest()
 * Parse params → Proto Builder
 *   ↓ ProtoUtils.FromProto.*
 * Create JSONRPCRequest&lt;?&gt; with spec objects
 * </pre>
 *
 * <h2>Response Processing Flow</h2>
 * <pre>
 * Incoming JSON-RPC Response
 *   ↓ parseResponseBody(String, String)
 * Validate version, id, check for errors
 *   ↓ Parse result/error
 * Proto Builder → spec objects
 *   ↓ ProtoUtils.FromProto.*
 * Create JSONRPCResponse&lt;?&gt; with result or error
 * </pre>
 *
 * <h2>Serialization Flow</h2>
 * <pre>
 * Proto MessageOrBuilder
 *   ↓ JsonFormat.printer()
 * Proto JSON string
 *   ↓ Gson JsonWriter
 * Complete JSON-RPC envelope
 * </pre>
 *
 * <h2>Error Handling</h2>
 * The class provides detailed error messages for common failure scenarios:
 * <ul>
 * <li><b>Missing/invalid method:</b> Returns {@link MethodNotFoundError} with the invalid method name</li>
 * <li><b>Invalid parameters:</b> Returns {@link InvalidParamsError} with proto parsing details</li>
 * <li><b>Protocol version mismatch:</b> Returns {@link InvalidRequestError} with version info</li>
 * <li><b>Missing/invalid id:</b> Returns {@link InvalidRequestError} with id validation details</li>
 * </ul>
 *
 * <h2>Thread Safety</h2>
 * This class is thread-safe. All methods are stateless and use immutable shared resources
 * ({@link Gson} instance is thread-safe, proto builders are created per-invocation).
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * // Parse incoming JSON-RPC request
 * String jsonRequest = """
 *     {"jsonrpc":"2.0","id":1,"method":"tasks.get","params":{"name":"tasks/task-123"}}
 *     """;
 * JSONRPCRequest<?> request = JSONRPCUtils.parseRequestBody(jsonRequest);
 *
 * // Create JSON-RPC request from proto
 * org.a2aproject.sdk.grpc.GetTaskRequest protoRequest = ...;
 * String json = JSONRPCUtils.toJsonRPCRequest("req-1", "tasks.get", protoRequest);
 *
 * // Create JSON-RPC response from proto
 * org.a2aproject.sdk.grpc.Task protoTask = ...;
 * String response = JSONRPCUtils.toJsonRPCResultResponse("req-1", protoTask, "1.1");
 * }</pre>
 *
 * @see ProtoUtils
 * @see A2ARequest
 * @see A2AResponse
 * @see <a href="https://www.jsonrpc.org/specification">JSON-RPC 2.0 Specification</a>
 */
public class JSONRPCUtils {

    private static final Logger LOGGER = Logger.getLogger(JSONRPCUtils.class.getName());
    private static final Gson GSON = new GsonBuilder()
            .setStrictness(Strictness.STRICT)
            .create();
    private static final Pattern EXTRACT_WRONG_VALUE = Pattern.compile("Expect (.*) but got: \".*\"");
    private static final Pattern EXTRACT_WRONG_TYPE = Pattern.compile("Expected (.*) but found \".*\"");
    static final String ERROR_MESSAGE = "Invalid request content: %s. Please verify the request matches the expected schema for this method.";

    /**
     * Printer for client requests. Proto3 scalar fields without presence ({@code task_id},
     * {@code context_id}, {@code tenant}, ...) are omitted when they are unset, which is what the
     * REST client already does. Printing them as {@code ""} would tell the server the field is
     * present and empty, and the two readings cannot be told apart again once the request is
     * parsed.
     */
    private static final JsonFormat.Printer REQUEST_PRINTER = JsonFormat.printer()
            .omittingInsignificantWhitespace();

    /**
     * Printer for server responses. Responses keep printing fields without presence so that a
     * client sees the full shape of the payload it is about to parse instead of having to infer
     * defaults from missing keys.
     */
    private static final JsonFormat.Printer RESPONSE_PRINTER = JsonFormat.printer()
            .alwaysPrintFieldsWithNoPresence()
            .omittingInsignificantWhitespace();

    public static A2ARequest<?> parseRequestBody(String body, @Nullable String tenant) throws JsonMappingException, JsonProcessingException {
        JsonElement jelement = JsonParser.parseString(body);
        if (!jelement.isJsonObject()) {
            throw new JsonMappingException(null, "Invalid JSON-RPC request: the request must be a JSON object.");
        }
        JsonObject jsonRpc = jelement.getAsJsonObject();
        if (!jsonRpc.has("method")) {
            throw new IdJsonMappingException(
                    "JSON-RPC request missing required 'method' field. Request must include: jsonrpc, id, method, and params.",
                    getIdIfPossible(jsonRpc));
        }
        String version = getAndValidateJsonrpc(jsonRpc);
        Object id = getAndValidateId(jsonRpc);
        String method = getAndValidateMethod(jsonRpc);
        JsonElement paramsNode = jsonRpc.get("params");
        try {
            return parseMethodRequest(version, id, method, paramsNode, tenant);
        } catch (InvalidParamsError e) {
            throw new InvalidParamsJsonMappingException(Utils.defaultIfNull(e.getMessage(), "Invalid parameters"), id);
        }
    }

    private static String getAndValidateMethod(JsonObject jsonRpc) throws IdJsonMappingException {
        JsonElement methodElement = jsonRpc.get("method");
        if (!methodElement.isJsonPrimitive() || !methodElement.getAsJsonPrimitive().isString()) {
            throw new IdJsonMappingException("Invalid JSON-RPC request: missing or invalid 'method' field",
                    getIdIfPossible(jsonRpc));
        }
        return methodElement.getAsString();
    }

    /** Parses 1.1 companion request wrappers while retaining the legacy parser for older versions. */
    public static A2ARequest<?> parseRequestBody(String body, @Nullable String tenant, String protocolVersion)
            throws A2AError, JsonMappingException, JsonProcessingException {
        if (!ProtocolVersions.V1_1.equals(protocolVersion)) {
            if (ProtocolVersions.V1_0.equals(protocolVersion)) {
                validateVersion10Input(body, tenant);
            }
            return parseRequestBody(body, tenant);
        }
        JsonElement element;
        try {
            element = parseStrictJson(body);
        } catch (JsonMappingException strictFailure) {
            if (hasLiveMethodLeniently(body)) {
                throw strictFailure;
            }
            try {
                element = JsonParser.parseString(body);
            } catch (RuntimeException ignored) {
                throw strictFailure;
            }
        }
        if (!element.isJsonObject()) {
            throw new JsonMappingException(null, "Invalid JSON-RPC request: the request must be a JSON object.");
        }
        JsonObject request = element.getAsJsonObject();
        JsonElement methodElement = request.get("method");
        boolean liveMethod = methodElement != null
                && methodElement.isJsonPrimitive()
                && methodElement.getAsJsonPrimitive().isString()
                && SEND_LIVE_MESSAGE_METHOD.equals(methodElement.getAsString());
        if (!liveMethod) {
            if (!request.has("method")) {
                throw new IdJsonMappingException(
                        "JSON-RPC request missing required 'method' field.", getIdIfPossible(request));
            }
            String version = getAndValidateJsonrpc(request);
            Object id = getAndValidateId(request);
            String method = getAndValidateMethod(request);
            return parseSelected11Request(version, id, method, request.get("params"), tenant);
        }

        Object id = getAndValidateId11(request);
        if (!request.has("method")) {
            throw new IdJsonMappingException("JSON-RPC request missing required 'method' field.", id);
        }
        String version = getAndValidateJsonrpc11(request, id);
        String method = getAndValidateMethod11(request, id);
        JsonElement params = request.get("params");
        if (params == null || params.isJsonNull()) {
            params = new JsonObject();
        }
        return parseSelected11Request(version, id, method, params, tenant);
    }

    private static A2ARequest<?> parseSelected11Request(
            String version, Object id, String method, @Nullable JsonElement params,
            @Nullable String tenant)
            throws A2AError, JsonMappingException, JsonProcessingException {
        if (params == null || params.isJsonNull()) {
            params = new JsonObject();
        }
        try {
            return parseSelected11Method(version, id, method, params, tenant);
        } catch (InvalidParamsError e) {
            // The request id is already known, so a parameter rejection of any method must carry it (JSON-RPC 2.0).
            throw new InvalidParamsJsonMappingException(Utils.defaultIfNull(e.getMessage(), "Invalid parameters"), id);
        }
    }

    private static boolean hasLiveMethodLeniently(String body) {
        try {
            JsonElement element = JsonParser.parseString(body);
            if (!element.isJsonObject()) return false;
            JsonElement method = element.getAsJsonObject().get("method");
            return method != null
                    && method.isJsonPrimitive()
                    && method.getAsJsonPrimitive().isString()
                    && SEND_LIVE_MESSAGE_METHOD.equals(method.getAsString());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static JsonElement parseStrictJson(String body) throws JsonMappingException {
        try (JsonReader reader = new JsonReader(new StringReader(body))) {
            reader.setStrictness(Strictness.STRICT);
            JsonElement element = GSON.fromJson(reader, JsonElement.class);
            if (element == null || reader.peek() != JsonToken.END_DOCUMENT) {
                throw new JsonMappingException(null, "Invalid JSON-RPC request syntax.");
            }
            return element;
        } catch (IOException | RuntimeException failure) {
            throw new JsonMappingException(null, "Invalid JSON-RPC request syntax.", failure);
        }
    }

    private static Object getAndValidateId11(JsonObject jsonRpc) throws JsonMappingException {
        JsonElement id = jsonRpc.get("id");
        if (id != null && id.isJsonPrimitive()) {
            JsonPrimitive primitive = id.getAsJsonPrimitive();
            if (primitive.isString()) {
                return primitive.getAsString();
            }
            if (primitive.isNumber()) {
                return primitive.getAsNumber();
            }
        }
        throw new JsonMappingException(
                null, "Invalid JSON-RPC request: id must be a string or number.");
    }

    private static String getAndValidateJsonrpc11(JsonObject jsonRpc, Object id)
            throws IdJsonMappingException {
        JsonElement version = jsonRpc.get("jsonrpc");
        if (version == null || !version.isJsonPrimitive()
                || !version.getAsJsonPrimitive().isString()
                || !A2AMessage.JSONRPC_VERSION.equals(version.getAsString())) {
            throw new IdJsonMappingException(
                    "Unsupported or missing JSON-RPC version. Expected version '2.0'.", id);
        }
        return version.getAsString();
    }

    private static String getAndValidateMethod11(JsonObject jsonRpc, Object id)
            throws IdJsonMappingException {
        JsonElement method = jsonRpc.get("method");
        if (method == null || !method.isJsonPrimitive()
                || !method.getAsJsonPrimitive().isString()) {
            throw new IdJsonMappingException(
                    "Invalid JSON-RPC request: missing or invalid 'method' field", id);
        }
        return method.getAsString();
    }

    /** Returns a lossless string or numeric request ID for selected-1.1 error handling. */
    public static @Nullable Object requestIdIfValid(String body) {
        try {
            JsonElement element = parseStrictJson(body);
            if (!element.isJsonObject()) return null;
            JsonElement id = element.getAsJsonObject().get("id");
            if (id == null || !id.isJsonPrimitive()) return null;
            JsonPrimitive primitive = id.getAsJsonPrimitive();
            if (primitive.isString()) return primitive.getAsString();
            return primitive.isNumber() ? primitive.getAsNumber() : null;
        } catch (JsonMappingException ignored) {
            return null;
        }
    }

    private static A2ARequest<?> parseSelected11Method(String version, Object id, String method, JsonElement params,
            @Nullable String tenant) throws A2AError, JsonMappingException, JsonProcessingException {
        if (SEND_LIVE_MESSAGE_METHOD.equals(method)) {
            StreamRequest.Builder builder = StreamRequest.newBuilder();
            parseRequestBody(params, builder, id);
            setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
            if (builder.getPayloadCase() == StreamRequest.PayloadCase.PAYLOAD_NOT_SET) {
                throw new InvalidParamsError("StreamRequest requires sendMessage or subscribe");
            }
            return new SendLiveMessageRequest(version, id, ProtoUtils.FromProto.streamRequest(builder.build()));
        }
        if (SEND_MESSAGE_METHOD.equals(method) || SEND_STREAMING_MESSAGE_METHOD.equals(method)) {
            org.a2aproject.sdk.grpc.SendMessageRequest.Builder builder =
                    org.a2aproject.sdk.grpc.SendMessageRequest.newBuilder();
            parseRequestBody(params, builder, id);
            setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
            org.a2aproject.sdk.spec.SendInputParams input = ProtoUtils.FromProto.sendInputParams(builder);
            return SEND_MESSAGE_METHOD.equals(method)
                    ? new SendInputRequest(version, id, input)
                    : new SendInputStreamingRequest(version, id, input);
        }
        if (SUBSCRIBE_TO_TASK_METHOD.equals(method)) {
            org.a2aproject.sdk.grpc.SubscribeToTaskRequest.Builder builder =
                    org.a2aproject.sdk.grpc.SubscribeToTaskRequest.newBuilder();
            parseRequestBody(params, builder, id);
            setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
            return new ObserveTaskRequest(version, id, ProtoUtils.FromProto.observeTaskParams(builder));
        }
        return parseMethodRequest(version, id, method, params, tenant);
    }

    private static void validateVersion10Input(String body, @Nullable String tenant)
            throws A2AError, JsonMappingException, JsonProcessingException {
        JsonElement element = JsonParser.parseString(body);
        if (!element.isJsonObject()) {
            return;
        }
        JsonObject request = element.getAsJsonObject();
        JsonElement methodElement = request.get("method");
        if (methodElement == null || !methodElement.isJsonPrimitive()
                || !methodElement.getAsJsonPrimitive().isString()) {
            return;
        }
        String method = methodElement.getAsString();
        if (SUBSCRIBE_TO_TASK_METHOD.equals(method)) {
            JsonElement params = request.get("params");
            if (params != null && params.isJsonObject()
                    && params.getAsJsonObject().has("lastSeenGeneration")
                    && !params.getAsJsonObject().get("lastSeenGeneration").isJsonNull()) {
                throw new org.a2aproject.sdk.spec.UnsupportedOperationError();
            }
            return;
        }
        if (!SEND_MESSAGE_METHOD.equals(method) && !SEND_STREAMING_MESSAGE_METHOD.equals(method)) {
            return;
        }
        String version = getAndValidateJsonrpc(request);
        Object id = getAndValidateId(request);
        JsonElement params = request.get("params");
        if (params == null || params.isJsonNull()) {
            params = new JsonObject();
        }
        org.a2aproject.sdk.grpc.SendMessageRequest.Builder builder =
                org.a2aproject.sdk.grpc.SendMessageRequest.newBuilder();
        parseRequestBody(params, builder, id);
        setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
        try {
            org.a2aproject.sdk.spec.SendInputParams input = ProtoUtils.FromProto.sendInputParams(builder);
            if (hasAdvancedInput(input)) {
                throw new org.a2aproject.sdk.spec.UnsupportedOperationError();
            }
        } catch (org.a2aproject.sdk.spec.InvalidParamsError e) {
            throw new InvalidParamsJsonMappingException(
                    Utils.defaultIfNull(e.getMessage(), "Invalid parameters"), id);
        } catch (IllegalArgumentException e) {
            // Let the legacy parser retain its existing message-required validation.
            if (builder.hasMessage()) {
                throw new InvalidParamsError(e.getMessage());
            }
        }
    }

    private static boolean hasAdvancedInput(org.a2aproject.sdk.spec.SendInputParams input) {
        if (!input.artifactUpdates().isEmpty()) {
            return true;
        }
        org.a2aproject.sdk.spec.MessageSendConfiguration configuration = input.configuration();
        return configuration != null && (configuration.ifGenerationMatch() != null
                || configuration.timelineLength() != null
                || configuration.taskPushNotificationConfig() != null
                        && configuration.taskPushNotificationConfig().protocolVersion() != null);
    }

    private static void setTenantIfAbsent(Supplier<String> existingTenantGetter, Consumer<String> setter, @Nullable String tenantOverride) {
        if (tenantOverride != null && !tenantOverride.isBlank() && existingTenantGetter.get().isBlank()) {
            setter.accept(tenantOverride);
        }
    }

    private static A2ARequest<?> parseMethodRequest(String version, Object id, String method, @Nullable JsonElement paramsNode, @Nullable String tenant) throws InvalidParamsError, MethodNotFoundJsonMappingException, JsonProcessingException {
        // JSON-RPC 2.0 allows "params" to be omitted: parse it like an empty params object.
        JsonElement params = paramsNode == null ? new JsonObject() : paramsNode;
        switch (method) {
            case GET_TASK_METHOD -> {
                org.a2aproject.sdk.grpc.GetTaskRequest.Builder builder = org.a2aproject.sdk.grpc.GetTaskRequest.newBuilder();
                parseRequestBody(params, builder, id);
                setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
                return new GetTaskRequest(version, id, ProtoUtils.FromProto.taskQueryParams(builder));
            }
            case CANCEL_TASK_METHOD -> {
                org.a2aproject.sdk.grpc.CancelTaskRequest.Builder builder = org.a2aproject.sdk.grpc.CancelTaskRequest.newBuilder();
                parseRequestBody(params, builder, id);
                setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
                return new CancelTaskRequest(version, id, ProtoUtils.FromProto.cancelTaskParams(builder));
            }
            case LIST_TASK_METHOD -> {
                org.a2aproject.sdk.grpc.ListTasksRequest.Builder builder = org.a2aproject.sdk.grpc.ListTasksRequest.newBuilder();
                parseRequestBody(params, builder, id);
                setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
                return new ListTasksRequest(version, id, ProtoUtils.FromProto.listTasksParams(builder));
            }
            case SET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD -> {
                org.a2aproject.sdk.grpc.TaskPushNotificationConfig.Builder builder = org.a2aproject.sdk.grpc.TaskPushNotificationConfig.newBuilder();
                parseRequestBody(params, builder, id);
                setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
                return new CreateTaskPushNotificationConfigRequest(version, id, ProtoUtils.FromProto.createTaskPushNotificationConfig(builder));
            }
            case GET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD -> {
                org.a2aproject.sdk.grpc.GetTaskPushNotificationConfigRequest.Builder builder = org.a2aproject.sdk.grpc.GetTaskPushNotificationConfigRequest.newBuilder();
                parseRequestBody(params, builder, id);
                setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
                return new GetTaskPushNotificationConfigRequest(version, id, ProtoUtils.FromProto.getTaskPushNotificationConfigParams(builder));
            }
            case SEND_MESSAGE_METHOD -> {
                org.a2aproject.sdk.grpc.SendMessageRequest.Builder builder = org.a2aproject.sdk.grpc.SendMessageRequest.newBuilder();
                parseRequestBody(params, builder, id);
                setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
                return new SendMessageRequest(version, id, ProtoUtils.FromProto.messageSendParams(builder));
            }
            case LIST_TASK_PUSH_NOTIFICATION_CONFIG_METHOD -> {
                org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsRequest.Builder builder = org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsRequest.newBuilder();
                parseRequestBody(params, builder, id);
                setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
                return new ListTaskPushNotificationConfigsRequest(version, id, ProtoUtils.FromProto.listTaskPushNotificationConfigsParams(builder));
            }
            case DELETE_TASK_PUSH_NOTIFICATION_CONFIG_METHOD -> {
                org.a2aproject.sdk.grpc.DeleteTaskPushNotificationConfigRequest.Builder builder = org.a2aproject.sdk.grpc.DeleteTaskPushNotificationConfigRequest.newBuilder();
                parseRequestBody(params, builder, id);
                setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
                return new DeleteTaskPushNotificationConfigRequest(version, id, ProtoUtils.FromProto.deleteTaskPushNotificationConfigParams(builder));
            }
            case GET_EXTENDED_AGENT_CARD_METHOD -> {
                if (paramsNode != null && !paramsNode.isJsonNull()) {
                    org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest.Builder builder = org.a2aproject.sdk.grpc.GetExtendedAgentCardRequest.newBuilder();
                    parseRequestBody(paramsNode, builder, id);
                    setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
                    return new GetExtendedAgentCardRequest(version, id, ProtoUtils.FromProto.getExtendedAgentCardParams(builder));
                }
                if (tenant != null && !tenant.isBlank()) {
                    return new GetExtendedAgentCardRequest(version, id, new GetExtendedAgentCardParams(tenant));
                }
                return new GetExtendedAgentCardRequest(version, id, null);
            }
            case SEND_STREAMING_MESSAGE_METHOD -> {
                org.a2aproject.sdk.grpc.SendMessageRequest.Builder builder = org.a2aproject.sdk.grpc.SendMessageRequest.newBuilder();
                parseRequestBody(params, builder, id);
                setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
                return new SendStreamingMessageRequest(version, id, ProtoUtils.FromProto.messageSendParams(builder));
            }
            case SUBSCRIBE_TO_TASK_METHOD -> {
                org.a2aproject.sdk.grpc.SubscribeToTaskRequest.Builder builder = org.a2aproject.sdk.grpc.SubscribeToTaskRequest.newBuilder();
                parseRequestBody(params, builder, id);
                setTenantIfAbsent(builder::getTenant, builder::setTenant, tenant);
                return new SubscribeToTaskRequest(version, id, ProtoUtils.FromProto.taskIdParams(builder));
            }
            default ->
                throw new MethodNotFoundJsonMappingException("Unsupported JSON-RPC method: '" + method + "'", id);
        }
    }

    /** Decodes a streaming JSON-RPC envelope without collapsing skip, rejection, and malformed outcomes. */
    public static StreamDecodeResult decodeResponseEvent(String envelope, String protocolVersion)
            throws JsonMappingException, JsonProcessingException {
        JsonObject result = responseResult(envelope);
        return StreamDecoder.decodeJson(result.toString(), protocolVersion);
    }

    /** Decodes a streaming JSON-RPC envelope only when its id matches the originating request. */
    public static StreamDecodeResult decodeResponseEvent(String envelope, String protocolVersion, String requestId)
            throws JsonMappingException, JsonProcessingException {
        JsonObject result = responseResult(envelope, requestId);
        return StreamDecoder.decodeJson(result.toString(), protocolVersion);
    }

    public static DecodedTask decodeTaskResponse(String envelope, String protocolVersion)
            throws JsonMappingException, JsonProcessingException {
        return StreamDecoder.decodeTaskJson(responseResult(envelope).toString(), protocolVersion);
    }

    /** Decodes a task response only when its JSON-RPC id matches the originating request. */
    public static DecodedTask decodeTaskResponse(String envelope, String protocolVersion, String requestId)
            throws JsonMappingException, JsonProcessingException {
        return StreamDecoder.decodeTaskJson(responseResult(envelope, requestId).toString(), protocolVersion);
    }

    public static DecodedTaskList decodeListTasksResponse(String envelope, String protocolVersion)
            throws JsonMappingException, JsonProcessingException {
        return StreamDecoder.decodeTaskListJson(responseResult(envelope).toString(), protocolVersion);
    }

    /** Decodes a task-list response only when its JSON-RPC id matches the originating request. */
    public static DecodedTaskList decodeListTasksResponse(String envelope, String protocolVersion, String requestId)
            throws JsonMappingException, JsonProcessingException {
        return StreamDecoder.decodeTaskListJson(responseResult(envelope, requestId).toString(), protocolVersion);
    }

    public static DecodedEvent decodeSendResponse(String envelope, String protocolVersion)
            throws JsonMappingException, JsonProcessingException {
        return StreamDecoder.decodeSendResponseJson(responseResult(envelope).toString(), protocolVersion);
    }

    /** Decodes a send response only when its JSON-RPC id matches the originating request. */
    public static DecodedEvent decodeSendResponse(String envelope, String protocolVersion, String requestId)
            throws JsonMappingException, JsonProcessingException {
        return StreamDecoder.decodeSendResponseJson(responseResult(envelope, requestId).toString(), protocolVersion);
    }

    private static JsonObject responseResult(String body) throws JsonMappingException, JsonProcessingException {
        JsonElement element = JsonParser.parseString(body);
        if (!element.isJsonObject()) {
            throw new JsonMappingException(null, "Invalid JSON-RPC response: envelope must be an object.");
        }
        JsonObject response = element.getAsJsonObject();
        getAndValidateJsonrpc(response);
        JsonElement error = response.get("error");
        if (error != null && !error.isJsonNull()) {
            if (!error.isJsonObject()) {
                throw new JsonMappingException(null, "Invalid JSON-RPC response error object.");
            }
            throw processError(error.getAsJsonObject());
        }
        getAndValidateId(response);
        JsonElement result = response.get("result");
        if (result == null || result.isJsonNull() || !result.isJsonObject()) {
            throw new JsonMappingException(null, "Invalid JSON-RPC response: result must be an object.");
        }
        return result.getAsJsonObject();
    }

    private static JsonObject responseResult(String body, String expectedRequestId)
            throws JsonMappingException, JsonProcessingException {
        JsonElement element = JsonParser.parseString(body);
        if (!element.isJsonObject()) {
            throw new JsonMappingException(null, "Invalid JSON-RPC response: envelope must be an object.");
        }
        JsonObject response = element.getAsJsonObject();
        getAndValidateJsonrpc(response);
        JsonElement id = response.get("id");
        if (id == null || id.isJsonNull()) {
            throw new JsonMappingException(null, "Invalid JSON-RPC response: response id is missing or null.");
        }
        if (!id.isJsonPrimitive() || (!id.getAsJsonPrimitive().isString() && !id.getAsJsonPrimitive().isNumber())) {
            throw new JsonMappingException(null, "Invalid JSON-RPC response: id must be a string or number.");
        }
        if (!id.getAsJsonPrimitive().isString() || !expectedRequestId.equals(id.getAsString())) {
            throw new JsonMappingException(null, "Invalid JSON-RPC response: id does not match the request id.");
        }
        JsonElement error = response.get("error");
        if (error != null && !error.isJsonNull()) {
            if (!error.isJsonObject()) {
                throw new JsonMappingException(null, "Invalid JSON-RPC response error object.");
            }
            throw processError(error.getAsJsonObject());
        }
        JsonElement result = response.get("result");
        if (result == null || result.isJsonNull() || !result.isJsonObject()) {
            throw new JsonMappingException(null, "Invalid JSON-RPC response: result must be an object.");
        }
        return result.getAsJsonObject();
    }

    public static StreamResponse parseResponseEvent(String body) throws JsonMappingException, JsonProcessingException {
        JsonElement jelement = JsonParser.parseString(body);
        JsonObject jsonRpc = jelement.getAsJsonObject();
        String version = getAndValidateJsonrpc(jsonRpc);
        // Check for error before validating id: per JSON-RPC spec, error responses may have null id
        if (jsonRpc.has("error")) {
            throw processError(jsonRpc.getAsJsonObject("error"));
        }
        Object id = getAndValidateId(jsonRpc);
        JsonElement paramsNode = jsonRpc.get("result");
        StreamResponse.Builder builder = StreamResponse.newBuilder();
        parseRequestBody(paramsNode, builder, id);
        return builder.build();
    }

    public static A2AResponse<?> parseResponseBody(String body, String method) throws JsonMappingException, JsonProcessingException {
        JsonElement jelement = JsonParser.parseString(body);
        JsonObject jsonRpc = jelement.getAsJsonObject();
        String version = getAndValidateJsonrpc(jsonRpc);
        JsonElement errorNode = jsonRpc.get("error");
        if (errorNode != null && !errorNode.isJsonNull()) {
            if (jsonRpc.has("id") && jsonRpc.get("id").isJsonNull()) {
                return parseError(errorNode.getAsJsonObject(), null, method);
            }
            return parseError(errorNode.getAsJsonObject(), getAndValidateId(jsonRpc), method);
        }
        Object id = getAndValidateId(jsonRpc);
        JsonElement paramsNode = jsonRpc.get("result");
        switch (method) {
            case GET_TASK_METHOD -> {
                org.a2aproject.sdk.grpc.Task.Builder builder = org.a2aproject.sdk.grpc.Task.newBuilder();
                parseRequestBody(paramsNode, builder, id);
                return new GetTaskResponse(id, ProtoUtils.FromProto.task(builder));
            }
            case CANCEL_TASK_METHOD -> {
                org.a2aproject.sdk.grpc.Task.Builder builder = org.a2aproject.sdk.grpc.Task.newBuilder();
                parseRequestBody(paramsNode, builder, id);
                return new CancelTaskResponse(id, ProtoUtils.FromProto.task(builder));
            }
            case LIST_TASK_METHOD -> {
                org.a2aproject.sdk.grpc.ListTasksResponse.Builder builder = org.a2aproject.sdk.grpc.ListTasksResponse.newBuilder();
                parseRequestBody(paramsNode, builder, id);
                return new ListTasksResponse(id, ProtoUtils.FromProto.listTasksResult(builder));
            }
            case SET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD -> {
                org.a2aproject.sdk.grpc.TaskPushNotificationConfig.Builder builder = org.a2aproject.sdk.grpc.TaskPushNotificationConfig.newBuilder();
                parseRequestBody(paramsNode, builder, id);
                return new CreateTaskPushNotificationConfigResponse(id, ProtoUtils.FromProto.taskPushNotificationConfig(builder));
            }
            case GET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD -> {
                org.a2aproject.sdk.grpc.TaskPushNotificationConfig.Builder builder = org.a2aproject.sdk.grpc.TaskPushNotificationConfig.newBuilder();
                parseRequestBody(paramsNode, builder, id);
                return new GetTaskPushNotificationConfigResponse(id, ProtoUtils.FromProto.taskPushNotificationConfig(builder));
            }
            case SEND_MESSAGE_METHOD -> {
                org.a2aproject.sdk.grpc.SendMessageResponse.Builder builder = org.a2aproject.sdk.grpc.SendMessageResponse.newBuilder();
                parseRequestBody(paramsNode, builder, id);
                if (builder.hasMessage()) {
                    return new SendMessageResponse(id, ProtoUtils.FromProto.message(builder.getMessage()));
                }
                return new SendMessageResponse(id, ProtoUtils.FromProto.task(builder.getTask()));
            }
            case LIST_TASK_PUSH_NOTIFICATION_CONFIG_METHOD -> {
                org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsResponse.Builder builder = org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsResponse.newBuilder();
                parseRequestBody(paramsNode, builder, id);
                return new ListTaskPushNotificationConfigsResponse(id, ProtoUtils.FromProto.listTaskPushNotificationConfigsResult(builder));
            }
            case DELETE_TASK_PUSH_NOTIFICATION_CONFIG_METHOD -> {
                return new DeleteTaskPushNotificationConfigResponse(id);
            }
            case GET_EXTENDED_AGENT_CARD_METHOD -> {
                org.a2aproject.sdk.grpc.AgentCard.Builder builder = org.a2aproject.sdk.grpc.AgentCard.newBuilder();
                parseRequestBody(paramsNode, builder, id);
                return new GetExtendedAgentCardResponse(id, ProtoUtils.FromProto.agentCard(builder));
            }
            default ->
                throw new MethodNotFoundJsonMappingException("Unsupported JSON-RPC method: '" + method + "' in response parsing.", getIdIfPossible(jsonRpc));
        }
    }

    public static A2AResponse<?> parseError(JsonObject error, @Nullable Object id, String method) throws JsonMappingException {
        A2AError rpcError = processError(error);
        switch (method) {
            case GET_TASK_METHOD -> {
                return new GetTaskResponse(id, rpcError);
            }
            case CANCEL_TASK_METHOD -> {
                return new CancelTaskResponse(id, rpcError);
            }
            case LIST_TASK_METHOD -> {
                return new ListTasksResponse(id, rpcError);
            }
            case SET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD -> {
                return new CreateTaskPushNotificationConfigResponse(id, rpcError);
            }
            case GET_TASK_PUSH_NOTIFICATION_CONFIG_METHOD -> {
                return new GetTaskPushNotificationConfigResponse(id, rpcError);
            }
            case SEND_MESSAGE_METHOD -> {
                return new SendMessageResponse(id, rpcError);
            }
            case LIST_TASK_PUSH_NOTIFICATION_CONFIG_METHOD -> {
                return new ListTaskPushNotificationConfigsResponse(id, rpcError);
            }
            case DELETE_TASK_PUSH_NOTIFICATION_CONFIG_METHOD -> {
                return new DeleteTaskPushNotificationConfigResponse(id, rpcError);
            }
            case GET_EXTENDED_AGENT_CARD_METHOD -> {
                return new GetExtendedAgentCardResponse(id, rpcError);
            }
            default ->
                throw new MethodNotFoundJsonMappingException("Unsupported JSON-RPC method: '" + method + "'", id == null ? "UNDETERMINED ID" : id);
        }
    }

    @SuppressWarnings("unchecked")
    private static A2AError processError(JsonObject error) {
        String message = error.has("message") ? error.get("message").getAsString() : null;
        Integer code = error.has("code") ? error.get("code").getAsInt() : null;
        Map<String, Object> details = null;
        if (error.has("data")) {
            JsonElement data = error.get("data");
            if (data.isJsonObject()) {
                details = GSON.fromJson(data, Map.class);
            } else if (data.isJsonArray() && !data.getAsJsonArray().isEmpty()) {
                JsonElement first = data.getAsJsonArray().get(0);
                if (first.isJsonObject()) {
                    details = GSON.fromJson(first.getAsJsonObject(), Map.class);
                }
            }
        }
        if (code != null) {
            A2AErrorCodes errorCode = A2AErrorCodes.fromCode(code);
            if (errorCode != null) {
                return switch (errorCode) {
                    case JSON_PARSE -> new JSONParseError(code, message, details);
                    case INVALID_REQUEST -> new InvalidRequestError(code, message, details);
                    case METHOD_NOT_FOUND -> new MethodNotFoundError(code, message, details);
                    case INVALID_PARAMS -> new InvalidParamsError(code, message, details);
                    case INTERNAL -> new org.a2aproject.sdk.spec.InternalError(code, message, details);
                    case PUSH_NOTIFICATION_NOT_SUPPORTED -> new PushNotificationNotSupportedError(code, message, details);
                    case UNSUPPORTED_OPERATION -> new UnsupportedOperationError(code, message, details);
                    case CONTENT_TYPE_NOT_SUPPORTED -> new ContentTypeNotSupportedError(code, message, details);
                    case INVALID_AGENT_RESPONSE -> new InvalidAgentResponseError(code, message, details);
                    case EXTENDED_AGENT_CARD_NOT_CONFIGURED -> new ExtendedAgentCardNotConfiguredError(code, message, details);
                    case EXTENSION_SUPPORT_REQUIRED -> new ExtensionSupportRequiredError(code, message, details);
                    case VERSION_NOT_SUPPORTED -> new VersionNotSupportedError(code, message, details);
                    case TASK_GENERATION_MISMATCH -> new org.a2aproject.sdk.spec.TaskGenerationMismatchError(code, message, details);
                    case TASK_NOT_CANCELABLE -> new TaskNotCancelableError(code, message, details);
                    case TASK_NOT_FOUND -> new TaskNotFoundError(message, details);
                };
            }
            return new A2AError(code, message == null ? "" : message, details);
        }
        return new A2AError(A2AErrorCodes.INTERNAL.code(), message == null ? "" : message, details);
    }

    protected static void parseRequestBody(JsonElement jsonRpc, com.google.protobuf.Message.Builder builder, Object id) throws JsonProcessingException {
        // Spec Section 5.7: ignore unrecognized field names for forward compatibility. The values
        // of recognized fields, such as enum values, are still checked by the strict parser.
        parseJsonString(ProtoJsonUtils.removeUnknownFields(jsonRpc, builder.getDescriptorForType()).toString(), builder, id);
    }

    public static void parseJsonString(String body, com.google.protobuf.Message.Builder builder, Object id) throws JsonProcessingException {
        parseJsonString(body, builder, id, false);
    }

    public static void parseJsonString(String body, com.google.protobuf.Message.Builder builder, Object id, boolean ignoringUnknownFields) throws JsonProcessingException {
        try {
            JsonFormat.Parser parser = ignoringUnknownFields ? JsonFormat.parser().ignoringUnknownFields() : JsonFormat.parser();
            parser.merge(body, builder);
        } catch (InvalidProtocolBufferException e) {
            LOGGER.log(Level.FINE, "Protocol buffer parsing failed for JSON: {0}", body);
            LOGGER.log(Level.FINE, "Proto parsing error details", e);
            String message = e.getMessage();
            if (message != null && message.startsWith("Invalid enum value:") && message.contains(" for enum type: ")) {
                int typeIndex = message.lastIndexOf(" for enum type: ");
                String enumType = message.substring(typeIndex + " for enum type: ".length());
                String value = message.substring("Invalid enum value:".length(), typeIndex).trim();
                try {
                    String field = findEnumField(JsonParser.parseString(body), builder.getDescriptorForType(), enumType, value);
                    if (field != null) {
                        throw new InvalidParamsJsonMappingException(ERROR_MESSAGE.formatted("Invalid value for field " + field), id);
                    }
                } catch (JsonSyntaxException ignored) {
                    // Fall through to generic conversion.
                }
            }
            throw convertProtoBufExceptionToJsonProcessingException(e, id);
        }
    }

    private static @Nullable String findEnumField(JsonElement json, Descriptor descriptor, String enumType, String value) {
        if (json.isJsonArray()) {
            for (JsonElement element : json.getAsJsonArray()) {
                String field = findEnumField(element, descriptor, enumType, value);
                if (field != null) {
                    return field;
                }
            }
        } else if (json.isJsonObject()) {
            for (FieldDescriptor field : descriptor.getFields()) {
                JsonObject object = json.getAsJsonObject();
                String name = object.has(field.getJsonName()) ? field.getJsonName() : field.getName();
                JsonElement element = object.get(name);
                if (element == null || element.isJsonNull()) {
                    continue;
                }
                if (field.getJavaType() == FieldDescriptor.JavaType.ENUM
                        && field.getEnumType().getFullName().equals(enumType) && containsEnumValue(element, value)) {
                    return name;
                }
                if (field.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
                    String nested = findEnumField(element, field.getMessageType(), enumType, value);
                    if (nested != null) {
                        return nested;
                    }
                }
            }
        }
        return null;
    }

    private static boolean containsEnumValue(JsonElement element, String value) {
        if (element.isJsonArray()) {
            for (JsonElement item : element.getAsJsonArray()) {
                if (containsEnumValue(item, value)) {
                    return true;
                }
            }
            return false;
        }
        return element.isJsonPrimitive() && element.getAsString().equals(value);
    }

    /**
     * Extracts a user-friendly error message from Protocol Buffer parsing exceptions.
     * <p>
     * This method converts low-level protobuf exceptions into appropriate JsonProcessingException:
     * <ul>
     *   <li>{@link InvalidParamsJsonMappingException} - When the request ID is known and the error
     *       is related to invalid parameter structure (wrong type, missing field, invalid value).
     *       This maps to JSON-RPC error code -32602 (Invalid params).</li>
     *   <li>{@link JsonProcessingException} - When the request ID is unknown and the error is
     *       related to malformed JSON structure. This maps to JSON-RPC error code -32700 (Parse error).</li>
     *   <li>{@link JsonMappingException} - When the error doesn't fit specific patterns and we
     *       cannot determine the exact error type. This is a generic JSON-RPC error.</li>
     * </ul>
     * <p>
     * <b>ID Handling:</b> When the request ID is null, we use an empty string ("") as a sentinel value
     * for InvalidParamsJsonMappingException. This is required because the JSON-RPC spec mandates that
     * error responses must include the request ID if it could be determined. An empty string indicates
     * "we tried to get the ID but it was invalid/missing", while a null JsonMappingException indicates
     * "we couldn't even parse enough to attempt ID extraction".
     *
     * @param e the InvalidProtocolBufferException from proto parsing
     * @param id the request ID if it could be extracted, null otherwise
     * @return an appropriate JsonProcessingException subtype based on the error and ID availability
     */
    private static JsonProcessingException convertProtoBufExceptionToJsonProcessingException(InvalidProtocolBufferException e, Object id) {
        // Log the original exception for debugging purposes
        LOGGER.log(Level.FINE, "Converting protobuf parsing exception to JSON-RPC error. Request ID: {0}", id);
        LOGGER.log(Level.FINE, "Original proto exception details", e);

        String message = e.getMessage();
        if (message == null) {
            return new JsonProcessingException(ERROR_MESSAGE.formatted("unknown parsing error"));
        }

        if (message.startsWith("Invalid enum value:")) {
            String value = message.substring("Invalid enum value:".length());
            int typeIndex = value.lastIndexOf(" for enum type:");
            if (typeIndex >= 0) {
                value = value.substring(0, typeIndex);
            }
            return new InvalidParamsJsonMappingException(ERROR_MESSAGE.formatted("Invalid enum value: " + value.trim()), id);
        }

        // Extract field name if present in error message - check common prefixes
        String[] prefixes = {"Cannot find field: ", "Invalid value for", "Failed to parse"};
        for (String prefix : prefixes) {
            if (message.contains(prefix)) {
                return new InvalidParamsJsonMappingException(ERROR_MESSAGE.formatted(message.substring(message.indexOf(prefix) + prefix.length())), id);
            }
        }

        // Try to extract specific error details using regex patterns
        Matcher matcher = EXTRACT_WRONG_TYPE.matcher(message);
        if (matcher.matches() && matcher.group(1) != null) {
            // ID is null -> use empty string sentinel value (see javadoc above)
            return new InvalidParamsJsonMappingException(ERROR_MESSAGE.formatted(matcher.group(1)), Utils.defaultIfNull(id, ""));
        }
        matcher = EXTRACT_WRONG_VALUE.matcher(message);
        if (matcher.matches() && matcher.group(1) != null) {
            // ID is null -> use empty string sentinel value (see javadoc above)
            return new InvalidParamsJsonMappingException(ERROR_MESSAGE.formatted(matcher.group(1)), Utils.defaultIfNull(id, ""));
        }

        // Generic error - couldn't match specific patterns
        return new JsonMappingException(ERROR_MESSAGE.formatted(message));
    }

    protected static String getAndValidateJsonrpc(JsonObject jsonRpc) throws JsonMappingException {
        if (!jsonRpc.has("jsonrpc")) {
            throw new IdJsonMappingException(
                    "Missing required 'jsonrpc' field. All requests must include 'jsonrpc': '2.0'",
                    getIdIfPossible(jsonRpc));
        }
        String version = jsonRpc.get("jsonrpc").getAsString();
        if (!A2AMessage.JSONRPC_VERSION.equals(version)) {
            throw new IdJsonMappingException(
                    "Unsupported JSON-RPC version: '" + version + "'. Expected version '2.0'",
                    getIdIfPossible(jsonRpc));
        }
        return version;
    }

    /**
     * Try to get the request id if possible , returns "UNDETERMINED ID" otherwise.
     * This should be only used for errors.
     *
     * @param jsonRpc the json rpc JSON.
     * @return the request id if possible , "UNDETERMINED ID" otherwise.
     */
    protected static Object getIdIfPossible(JsonObject jsonRpc) {
        try {
            return getAndValidateId(jsonRpc);
        } catch (JsonMappingException e) {
            // id can't be determined
            return "UNDETERMINED ID";
        }
    }

    protected static Object getAndValidateId(JsonObject jsonRpc) throws JsonMappingException {
        Object id = null;
        if (jsonRpc.has("id")) {
            if (jsonRpc.get("id").isJsonPrimitive()) {
                JsonPrimitive primitive = jsonRpc.getAsJsonPrimitive("id");
                // JSON number literals (e.g. 123) are returned as Integer. String primitives
                // (UUIDs, numeric strings like "123") are returned as String without parsing.
                // This avoids a thrown-and-caught NumberFormatException on every SSE event
                // when the client uses a UUID as the request ID (the default).
                id = primitive.isNumber() ? primitive.getAsInt() : primitive.getAsString();
            } else {
                throw new JsonMappingException(null, "Invalid 'id' type: " + jsonRpc.get("id").getClass().getSimpleName()
                        + ". ID must be a JSON string or number, not an object or array.");
            }
        }
        if (id == null) {
            throw new JsonMappingException(null, "Request 'id' cannot be null. Use a string or number identifier.");
        }
        return id;
    }

    public static String toJsonRPCRequest(@Nullable String requestId, String method, com.google.protobuf.@Nullable MessageOrBuilder payload) {
        try (StringWriter result = new StringWriter(); JsonWriter output = GSON.newJsonWriter(result)) {
            output.beginObject();
            output.name("jsonrpc").value("2.0");
            String id = requestId;
            if (requestId == null) {
                id = UUID.randomUUID().toString();
            }
            output.name("id").value(id);
            if (method != null) {
                output.name("method").value(method);
            }
            if (payload != null) {
                String resultValue = ProtoJsonUtils.toJson(REQUEST_PRINTER, payload);
                output.name("params").jsonValue(resultValue);
            }
            output.endObject();
            return result.toString();
        } catch (IOException ex) {
            throw new RuntimeException(
                    "Failed to serialize JSON-RPC request for method '" + method + "'. "
                    + "This indicates an internal error in JSON generation. Request ID: " + requestId, ex);
        }
    }

    /**
     * Serializes a response using the historical 1.0 wire shape. Call the versioned overload
     * with {@code "1.1"} when the response is for a 1.1 peer.
     */
    public static String toJsonRPCResultResponse(@Nullable Object requestId, MessageOrBuilder builder) {
        return toJsonRPCResultResponse(requestId, builder, ProtocolVersions.V1_0);
    }

    /**
     * Serializes a response with schema-path omission for the selected protocol version.
     * A {@code null} version retains the historical 1.0 behavior. Payload variants introduced
     * after 1.0 are rejected for legacy versions rather than serialized as if they were supported.
     */
    public static String toJsonRPCResultResponse(@Nullable Object requestId,
            MessageOrBuilder builder, @Nullable String protocolVersion) {
        return toJsonRPCResultResponse(requestId, builder, protocolVersion, false);
    }

    public static String toJsonRPCListTasksResultResponse(@Nullable Object requestId, MessageOrBuilder builder) {
        return toJsonRPCListTasksResultResponse(requestId, builder, ProtocolVersions.V1_0);
    }

    public static String toJsonRPCListTasksResultResponse(@Nullable Object requestId,
            MessageOrBuilder builder, @Nullable String protocolVersion) {
        return toJsonRPCResultResponse(requestId, builder, protocolVersion, true);
    }

    private static String toJsonRPCResultResponse(@Nullable Object requestId,
            MessageOrBuilder builder, @Nullable String protocolVersion, boolean omitEmptyTaskArtifacts) {
        try (StringWriter result = new StringWriter(); JsonWriter output = GSON.newJsonWriter(result)) {
            output.beginObject();
            output.name("jsonrpc").value("2.0");
            JsonUtil.writeJsonRpcId(output, requestId);
            String selectedVersion = protocolVersion == null ? ProtocolVersions.V1_0 : protocolVersion;
            validateResponseVersion(selectedVersion);
            rejectUnsupportedLegacyPayload(builder, selectedVersion);
            String resultValue = ProtoJsonUtils.toJsonForVersion(RESPONSE_PRINTER, builder, selectedVersion);
            if (builder instanceof org.a2aproject.sdk.grpc.SendMessageResponseOrBuilder
                    || builder instanceof org.a2aproject.sdk.grpc.StreamResponseOrBuilder) {
                resultValue = ProtoJsonUtils.omitEmptyMessageTaskId(resultValue);
            }
            if (omitEmptyTaskArtifacts) {
                resultValue = ProtoJsonUtils.omitEmptyTaskArtifacts(resultValue);
            }
            output.name("result").jsonValue(resultValue);
            output.endObject();
            return result.toString();
        } catch (IOException ex) {
            throw new RuntimeException(
                    "Failed to serialize JSON-RPC success response. "
                    + "Proto type: " + builder.getClass().getSimpleName() + ", Request ID: " + requestId, ex);
        }
    }

    private static void validateResponseVersion(String protocolVersion) {
        if (!ProtocolVersions.V0_3.equals(protocolVersion) && !ProtocolVersions.V1_0.equals(protocolVersion)
                && !ProtocolVersions.V1_1.equals(protocolVersion)) {
            throw new IllegalArgumentException("Unsupported protocol version for protobuf JSON encoding: "
                    + protocolVersion);
        }
    }

    private static void rejectUnsupportedLegacyPayload(MessageOrBuilder builder, String protocolVersion) {
        if (ProtocolVersions.V1_1.equals(protocolVersion)) {
            return;
        }
        String messageType = builder.getDescriptorForType().getName();
        if (messageType.equals("TaskMessageUpdateEvent") || messageType.equals("StreamError")) {
            throw new UnsupportedOperationException(messageType + " requires protocol version 1.1");
        }
        if (!messageType.equals("StreamResponse")) {
            return;
        }
        for (FieldDescriptor field : builder.getDescriptorForType().getFields()) {
            // StreamResponse fields 5+ were added after the legacy 1.0 payload variants.
            if (field.getContainingOneof() != null && field.getNumber() > 4 && builder.hasField(field)) {
                throw new UnsupportedOperationException("StreamResponse payload '" + field.getJsonName()
                        + "' requires protocol version 1.1");
            }
        }
    }

    public static String toJsonRPCErrorResponse(@Nullable Object requestId, A2AError error) {
        try (StringWriter result = new StringWriter(); JsonWriter output = GSON.newJsonWriter(result)) {
            output.beginObject();
            output.name("jsonrpc").value("2.0");
            JsonUtil.writeJsonRpcId(output, requestId);
            output.name("error");
            output.beginObject();
            output.name("code").value(error.getCode());
            output.name("message").value(error.getMessage());
            A2AErrorCodes a2aErrorCode = A2AErrorCodes.fromCode(error.getCode());
            String reason = a2aErrorCode != null ? a2aErrorCode.name() : A2AErrorCodes.INTERNAL.name();
            output.name("data");
            GSON.toJson(List.of(ErrorDetail.of(reason, error.getDetails())), List.class, output);
            output.endObject();
            output.endObject();
            return result.toString();
        } catch (IOException ex) {
            throw new RuntimeException(
                    "Failed to serialize JSON-RPC error response. "
                    + "Error code: " + error.getCode() + ", Request ID: " + requestId, ex);
        }
    }
}
