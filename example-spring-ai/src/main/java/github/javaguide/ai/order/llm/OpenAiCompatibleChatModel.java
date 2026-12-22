package github.javaguide.ai.order.llm;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Minimal Spring AI {@link ChatModel} adapter for OpenAI-compatible Chat Completions endpoints.
 *
 * <p>Security and strictness guarantees:</p>
 * <ul>
 *   <li>Accepts the whitelisted {@link ToolDefinition} list explicitly at construction time
 *       (rejecting null/empty/duplicate/invalid schemas) and sends {@code tools} +
 *       {@code tool_choice="auto"} on every turn without ever handing executable
 *       {@code ToolCallback}s to Spring AI auto-execution layers.</li>
 *   <li>Redirects disabled ({@link HttpClient.Redirect#NEVER}), bounded connect/request timeouts,
 *       and {@link AutoCloseable} closing the underlying {@link HttpClient}.</li>
 *   <li>Fails explicitly before any RPC can be dispatched when {@code finish_reason} is
 *       {@code length}/{@code content_filter}, when {@code tool_calls} structure is invalid, when
 *       duplicate {@code tool_call} IDs appear in the same turn, or when {@code function.arguments}
 *       is not a JSON string.</li>
 *   <li>Never echoes API keys, full URLs, or raw upstream HTTP error bodies in exceptions, logs,
 *       or {@link #toString()}.</li>
 * </ul>
 */
public final class OpenAiCompatibleChatModel implements ChatModel, AutoCloseable {

    private static final Set<String> ABNORMAL_FINISH_REASONS = Set.of("length", "content_filter");

    private final RealLlmConfig config;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<Map<String, Object>> serializedTools;

    public OpenAiCompatibleChatModel(RealLlmConfig config, List<ToolDefinition> toolDefinitions) {
        this.config = Objects.requireNonNull(config, "RealLlmConfig cannot be null");
        this.serializedTools = validateAndSerializeTools(toolDefinitions);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        Objects.requireNonNull(prompt, "prompt cannot be null");
        String requestJson = buildRequestJson(prompt);
        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(config.chatCompletionsUri())
                .timeout(config.requestTimeout())
                .header("Authorization", "Bearer " + config.apiKey())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> httpResponse;
        try {
            httpResponse = httpClient.send(httpRequest,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RealLlmException("Interrupted while waiting for LLM response");
        } catch (IOException e) {
            throw new RealLlmException(
                    "Failed to call LLM endpoint (" + e.getClass().getSimpleName() + ")");
        }

        int status = httpResponse.statusCode();
        if (status >= 300 && status < 400) {
            throw new RealLlmException(
                    "LLM endpoint returned redirect HTTP " + status + "; redirects are disabled");
        }
        if (status != 200) {
            throw new RealLlmException(
                    "LLM endpoint returned non-200 HTTP status: " + status);
        }

        return parseResponse(httpResponse.body());
    }

    @Override
    public void close() {
        httpClient.close();
    }

    private String buildRequestJson(Prompt prompt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", config.model());
        body.put("messages", serializeMessages(prompt.getInstructions()));
        body.put("tools", serializedTools);
        body.put("tool_choice", "auto");
        return objectMapper.writeValueAsString(body);
    }

    private List<Map<String, Object>> validateAndSerializeTools(List<ToolDefinition> toolDefinitions) {
        if (toolDefinitions == null || toolDefinitions.isEmpty()) {
            throw new IllegalArgumentException(
                    "OpenAiCompatibleChatModel requires a non-empty list of ToolDefinitions");
        }
        Set<String> seenNames = new HashSet<>();
        List<Map<String, Object>> tools = new ArrayList<>(toolDefinitions.size());
        for (ToolDefinition def : toolDefinitions) {
            if (def == null || def.name() == null || def.name().isBlank()) {
                throw new IllegalArgumentException("ToolDefinition and its name must not be blank");
            }
            if (!seenNames.add(def.name())) {
                throw new IllegalArgumentException("Duplicate ToolDefinition name: " + def.name());
            }
            JsonNode schemaNode = parseSchema(def.inputSchema(), def.name());
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", def.name());
            function.put("description", nonNull(def.description()));
            function.put("parameters", schemaNode);

            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("type", "function");
            tool.put("function", function);
            tools.add(tool);
        }
        return List.copyOf(tools);
    }

    private JsonNode parseSchema(String inputSchema, String toolName) {
        if (inputSchema == null || inputSchema.isBlank()) {
            throw new IllegalArgumentException(
                    "ToolDefinition inputSchema must not be blank for tool: " + toolName);
        }
        try {
            JsonNode node = objectMapper.readTree(inputSchema);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException(
                        "ToolDefinition inputSchema must be a JSON object for tool: " + toolName);
            }
            return node;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "Invalid JSON inputSchema for tool: " + toolName);
        }
    }

    private List<Map<String, Object>> serializeMessages(List<Message> instructions) {
        List<Map<String, Object>> serialized = new ArrayList<>();
        for (Message message : instructions) {
            if (message instanceof SystemMessage sys) {
                serialized.add(Map.of("role", "system", "content", nonNull(sys.getText())));
            } else if (message instanceof UserMessage user) {
                serialized.add(Map.of("role", "user", "content", nonNull(user.getText())));
            } else if (message instanceof AssistantMessage assistant) {
                Map<String, Object> msg = new LinkedHashMap<>();
                msg.put("role", "assistant");
                msg.put("content", nonNull(assistant.getText()));
                if (assistant.hasToolCalls()) {
                    List<Map<String, Object>> toolCalls = new ArrayList<>();
                    for (AssistantMessage.ToolCall tc : assistant.getToolCalls()) {
                        Map<String, Object> fn = new LinkedHashMap<>();
                        fn.put("name", tc.name());
                        fn.put("arguments", tc.arguments() == null ? "{}" : tc.arguments());
                        Map<String, Object> callObj = new LinkedHashMap<>();
                        callObj.put("id", tc.id());
                        callObj.put("type", "function");
                        callObj.put("function", fn);
                        toolCalls.add(callObj);
                    }
                    msg.put("tool_calls", toolCalls);
                }
                serialized.add(msg);
            } else if (message instanceof ToolResponseMessage toolResponseMessage) {
                for (ToolResponseMessage.ToolResponse resp : toolResponseMessage.getResponses()) {
                    Map<String, Object> msg = new LinkedHashMap<>();
                    msg.put("role", "tool");
                    msg.put("tool_call_id", resp.id());
                    msg.put("name", resp.name());
                    msg.put("content", nonNull(resp.responseData()));
                    serialized.add(msg);
                }
            }
        }
        return serialized;
    }

    private ChatResponse parseResponse(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            throw new RealLlmException("LLM endpoint returned an empty response body");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(responseBody);
        } catch (RuntimeException e) {
            throw new RealLlmException("LLM endpoint returned malformed JSON");
        }

        JsonNode choices = root == null ? null : root.get("choices");
        if (choices == null || !choices.isArray() || choices.isEmpty()) {
            throw new RealLlmException("LLM response is missing non-empty choices");
        }
        JsonNode firstChoice = choices.get(0);
        if (firstChoice == null || !firstChoice.isObject()) {
            throw new RealLlmException("LLM response choice entry must be an object");
        }

        JsonNode finishReasonNode = firstChoice.get("finish_reason");
        if (finishReasonNode != null && !finishReasonNode.isNull()) {
            if (!finishReasonNode.isString()) {
                throw new RealLlmException("LLM response finish_reason must be a string");
            }
            String finishReason = finishReasonNode.asString().trim().toLowerCase();
            if (ABNORMAL_FINISH_REASONS.contains(finishReason)) {
                throw new RealLlmException(
                        "LLM response terminated abnormally with finish_reason=" + finishReason);
            }
        }

        JsonNode message = firstChoice.get("message");
        if (message == null || !message.isObject()) {
            throw new RealLlmException("LLM response choice is missing message object");
        }

        JsonNode contentNode = message.get("content");
        if (contentNode != null && !contentNode.isNull() && !contentNode.isString()) {
            throw new RealLlmException("LLM response message.content must be a string or null");
        }
        String content = (contentNode == null || contentNode.isNull()) ? "" : contentNode.asString();

        JsonNode toolCallsNode = message.get("tool_calls");
        if (toolCallsNode != null && !toolCallsNode.isNull()) {
            if (!toolCallsNode.isArray()) {
                throw new RealLlmException("LLM response tool_calls must be a JSON array");
            }
            if (!toolCallsNode.isEmpty()) {
                List<AssistantMessage.ToolCall> toolCalls = parseToolCalls(toolCallsNode);
                AssistantMessage assistant = AssistantMessage.builder()
                        .content(content)
                        .toolCalls(toolCalls)
                        .build();
                return new ChatResponse(List.of(new Generation(assistant)));
            }
        }

        if (content.isBlank()) {
            throw new RealLlmException(
                    "LLM response contained neither tool_calls nor non-blank text content");
        }
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
    }

    private List<AssistantMessage.ToolCall> parseToolCalls(JsonNode toolCallsNode) {
        List<AssistantMessage.ToolCall> toolCalls = new ArrayList<>(toolCallsNode.size());
        Set<String> seenIds = new HashSet<>();
        for (JsonNode tcNode : toolCallsNode) {
            if (tcNode == null || !tcNode.isObject()) {
                throw new RealLlmException("LLM tool_calls entry must be a JSON object");
            }
            JsonNode typeNode = tcNode.get("type");
            if (typeNode == null || !typeNode.isString() || !"function".equals(typeNode.asString())) {
                throw new RealLlmException("LLM tool_calls entry must have type=\"function\"");
            }
            JsonNode idNode = tcNode.get("id");
            if (idNode == null || !idNode.isString() || idNode.asString().isBlank()) {
                throw new RealLlmException("LLM tool_calls entry is missing non-blank string id");
            }
            String callId = idNode.asString();
            if (!seenIds.add(callId)) {
                throw new RealLlmException(
                        "LLM response contains duplicate tool_call id in the same turn");
            }
            JsonNode fnNode = tcNode.get("function");
            if (fnNode == null || !fnNode.isObject()) {
                throw new RealLlmException("LLM tool_calls entry is missing function object");
            }
            JsonNode nameNode = fnNode.get("name");
            if (nameNode == null || !nameNode.isString() || nameNode.asString().isBlank()) {
                throw new RealLlmException("LLM tool_calls entry is missing non-blank function.name");
            }
            JsonNode argsNode = fnNode.get("arguments");
            if (argsNode == null || !argsNode.isString()) {
                throw new RealLlmException(
                        "LLM tool_calls entry function.arguments must be a JSON string");
            }
            toolCalls.add(new AssistantMessage.ToolCall(
                    callId, "function", nameNode.asString(), argsNode.asString()));
        }
        return toolCalls;
    }

    @Override
    public String toString() {
        return "OpenAiCompatibleChatModel{config=" + config
                + ", toolCount=" + serializedTools.size() + '}';
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
