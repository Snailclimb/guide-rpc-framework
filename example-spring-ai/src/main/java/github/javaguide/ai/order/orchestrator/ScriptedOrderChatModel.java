package github.javaguide.ai.order.orchestrator;

import github.javaguide.ai.order.tool.OrderQueryTools;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic local scripted Spring AI {@link ChatModel} for testing and demos without any
 * external LLM or API key.
 *
 * <p>Supports natural Chinese reader prompts such as {@code "订单 10001 发货了吗？还有库存吗？"},
 * serializes all tool arguments with Jackson (never string concatenation), and builds a Chinese
 * final summary referencing actual order, logistics, and inventory outcomes.</p>
 */
public final class ScriptedOrderChatModel implements ChatModel {

    private static final Pattern CN_ORDER_PATTERN = Pattern.compile("订单\\s*([A-Za-z0-9_-]+)");
    private static final Pattern COLON_ORDER_PATTERN = Pattern.compile(":\\s*([A-Za-z0-9_-]+)");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AssistantMessage.ToolCall customFirstToolCall;

    public ScriptedOrderChatModel() {
        this(null);
    }

    /** Creates a scripted model that emits a specific first tool call (for guardrail tests). */
    public static ScriptedOrderChatModel singleCustomToolCall(String toolName, String rawJsonArgs) {
        return new ScriptedOrderChatModel(
                new AssistantMessage.ToolCall("call-custom-1", "function", toolName, rawJsonArgs));
    }

    private ScriptedOrderChatModel(AssistantMessage.ToolCall customFirstToolCall) {
        this.customFirstToolCall = customFirstToolCall;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        List<Message> messages = prompt.getInstructions();
        List<ToolResponseMessage> toolMessages = messages.stream()
                .filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast)
                .toList();

        // Turn 1: emit initial tool call with JSON-serialized arguments
        if (toolMessages.isEmpty()) {
            AssistantMessage.ToolCall firstCall = customFirstToolCall != null
                    ? customFirstToolCall
                    : new AssistantMessage.ToolCall(
                            "call-order-1",
                            "function",
                            OrderQueryTools.TOOL_QUERY_ORDER,
                            toJson(Map.of("orderId", extractOrderId(prompt.getUserMessage().getText()))));
            return toolCallResponse(List.of(firstCall));
        }

        // Turn 2: inspect query_order result
        if (toolMessages.size() == 1) {
            ToolResponseMessage.ToolResponse firstResp = toolMessages.get(0).getResponses().get(0);
            JsonNode orderNode = parseJson(firstResp.responseData());
            if (customFirstToolCall != null) {
                return textResponse("自定义工具调用结束：" + summarizeErrorIfPresent(orderNode));
            }
            if (orderNode == null || orderNode.has("error")) {
                String errorCode = orderNode == null ? "UNKNOWN" : textOrDefault(orderNode.get("error"), "UNKNOWN");
                return textResponse("订单查询失败（" + errorCode + "），未发起物流与库存查询。");
            }

            String skuId = textOrNull(orderNode.get("skuId"));
            String trackingNo = textOrNull(orderNode.get("trackingNo"));
            List<AssistantMessage.ToolCall> nextCalls = new ArrayList<>();
            if (trackingNo != null && !trackingNo.isBlank()) {
                nextCalls.add(new AssistantMessage.ToolCall(
                        "call-logistics-2",
                        "function",
                        OrderQueryTools.TOOL_QUERY_LOGISTICS,
                        toJson(Map.of("trackingNo", trackingNo))));
            }
            if (skuId != null && !skuId.isBlank()) {
                nextCalls.add(new AssistantMessage.ToolCall(
                        "call-inventory-3",
                        "function",
                        OrderQueryTools.TOOL_QUERY_INVENTORY,
                        toJson(Map.of("skuId", skuId))));
            }
            if (nextCalls.isEmpty()) {
                return textResponse(buildChineseSummary(orderNode, null, null));
            }
            return toolCallResponse(nextCalls);
        }

        // Turn 3: synthesize Chinese summary from actual tool responses
        JsonNode orderNode = parseJson(toolMessages.get(0).getResponses().get(0).responseData());
        JsonNode logisticsNode = null;
        JsonNode inventoryNode = null;
        for (ToolResponseMessage.ToolResponse resp : toolMessages.get(1).getResponses()) {
            if (OrderQueryTools.TOOL_QUERY_LOGISTICS.equals(resp.name())) {
                logisticsNode = parseJson(resp.responseData());
            } else if (OrderQueryTools.TOOL_QUERY_INVENTORY.equals(resp.name())) {
                inventoryNode = parseJson(resp.responseData());
            }
        }
        return textResponse(buildChineseSummary(orderNode, logisticsNode, inventoryNode));
    }

    private String buildChineseSummary(JsonNode orderNode, JsonNode logisticsNode, JsonNode inventoryNode) {
        String orderId = textOrDefault(orderNode.get("orderId"), "未知");
        String skuId = textOrDefault(orderNode.get("skuId"), "未知");
        String trackingNo = textOrNull(orderNode.get("trackingNo"));

        StringBuilder sb = new StringBuilder();
        if (trackingNo == null || trackingNo.isBlank()) {
            sb.append("订单 ").append(orderId).append(" 尚未发货（未查询物流）");
        } else if (logisticsNode == null || logisticsNode.has("error")) {
            String errCode = logisticsNode == null
                    ? "UNKNOWN"
                    : textOrDefault(logisticsNode.get("error"), "UNKNOWN");
            sb.append("订单 ").append(orderId).append(" 已发货（运单 ").append(trackingNo)
                    .append("），但物流查询失败/超时（").append(errCode).append("），物流状态未知");
        } else {
            sb.append("订单 ").append(orderId).append(" 已发货，运单 ").append(trackingNo)
                    .append("（").append(textOrDefault(logisticsNode.get("carrier"), ""))
                    .append("，状态 ").append(textOrDefault(logisticsNode.get("status"), ""))
                    .append("，节点 ").append(textOrDefault(logisticsNode.get("latestCheckpoint"), ""))
                    .append("）");
        }

        if (inventoryNode != null && !inventoryNode.has("error")) {
            sb.append("；商品 ").append(skuId)
                    .append(" 当前库存 ").append(inventoryNode.get("availableStock").asInt())
                    .append(" 件（仓库 ").append(textOrDefault(inventoryNode.get("warehouse"), ""))
                    .append("）。");
        } else if (inventoryNode != null && inventoryNode.has("error")) {
            sb.append("；商品 ").append(skuId)
                    .append(" 库存查询失败（").append(textOrDefault(inventoryNode.get("error"), "UNKNOWN"))
                    .append("）。");
        } else {
            sb.append("。");
        }
        return sb.toString();
    }

    private String summarizeErrorIfPresent(JsonNode node) {
        if (node != null && node.has("error")) {
            return textOrDefault(node.get("error"), "ERROR");
        }
        return "OK";
    }

    private String toJson(Map<String, String> params) {
        return objectMapper.writeValueAsString(params);
    }

    private static ChatResponse toolCallResponse(List<AssistantMessage.ToolCall> toolCalls) {
        AssistantMessage assistant = AssistantMessage.builder()
                .content("")
                .toolCalls(toolCalls)
                .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    private static ChatResponse textResponse(String content) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
    }

    static String extractOrderId(String userText) {
        if (userText == null) {
            return "";
        }
        Matcher cnMatcher = CN_ORDER_PATTERN.matcher(userText);
        if (cnMatcher.find()) {
            return cnMatcher.group(1);
        }
        Matcher colonMatcher = COLON_ORDER_PATTERN.matcher(userText);
        if (colonMatcher.find()) {
            return colonMatcher.group(1);
        }
        return userText.trim();
    }

    private JsonNode parseJson(String raw) {
        try {
            return objectMapper.readTree(raw);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node) {
        return (node == null || node.isNull()) ? null : node.asString();
    }

    private static String textOrDefault(JsonNode node, String defaultValue) {
        String value = textOrNull(node);
        return value == null ? defaultValue : value;
    }
}
