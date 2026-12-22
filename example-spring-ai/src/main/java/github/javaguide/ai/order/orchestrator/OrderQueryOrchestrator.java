package github.javaguide.ai.order.orchestrator;

import github.javaguide.ai.order.api.InventoryDto;
import github.javaguide.ai.order.api.LogisticsDto;
import github.javaguide.ai.order.api.OrderDto;
import github.javaguide.ai.order.tool.OrderQueryTools;
import github.javaguide.ai.order.tool.ReadOnlyToolGuardrail;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Orchestrates single-tool (02), read-only guardrails (07A), and parallel multi-tool queries (06)
 * using a real Spring AI {@link ChatModel} loop.
 *
 * <p>Enforces workflow invariants independently of the model:
 * 1) Exactly one {@code query_order} must succeed before any downstream query is allowed;
 * 2) Downstream {@code query_logistics} is forbidden for unshipped orders and must match the
 *    order's {@code trackingNo};
 * 3) Downstream {@code query_inventory} must match the order's {@code skuId};
 * 4) Duplicate calls to any tool within the same task are rejected with zero new RPC calls and
 *    recorded in the redacted audit log.</p>
 */
public final class OrderQueryOrchestrator {

    public static final String LOGISTICS_STATE_AVAILABLE = "AVAILABLE";
    public static final String LOGISTICS_STATE_UNSHIPPED = "UNSHIPPED";
    public static final String LOGISTICS_STATE_UNKNOWN = "UNKNOWN";

    private static final int MAX_TURNS = 4;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ReadOnlyToolGuardrail guardrail;
    private final long branchTimeoutMillis;

    public OrderQueryOrchestrator(ReadOnlyToolGuardrail guardrail, long branchTimeoutMillis) {
        this.guardrail = Objects.requireNonNull(guardrail, "guardrail");
        if (branchTimeoutMillis <= 0) {
            throw new IllegalArgumentException("branchTimeoutMillis must be positive");
        }
        this.branchTimeoutMillis = branchTimeoutMillis;
    }

    /** Executes the model + tool loop and returns an immutable aggregation snapshot. */
    public OrderAggregationResult execute(String taskId,
                                          String userPrompt,
                                          ChatModel chatModel,
                                          ReadOnlyToolGuardrail.TaskBudget budget) {
        Objects.requireNonNull(chatModel, "chatModel");
        Objects.requireNonNull(budget, "TaskBudget cannot be null");

        List<Message> conversation = new ArrayList<>();
        conversation.add(new UserMessage(userPrompt));

        WorkflowState state = new WorkflowState();
        Map<String, Object> data = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        List<ToolError> errors = new ArrayList<>();
        String finalSummary = "";

        for (int turn = 0; turn < MAX_TURNS; turn++) {
            ChatResponse response = chatModel.call(new Prompt(List.copyOf(conversation)));
            AssistantMessage assistant = response.getResult().getOutput();
            conversation.add(assistant);

            if (!assistant.hasToolCalls()) {
                finalSummary = assistant.getText() == null ? "" : assistant.getText();
                break;
            }

            List<AssistantMessage.ToolCall> toolCalls = assistant.getToolCalls();
            List<ToolResponseMessage.ToolResponse> toolResponses =
                    dispatchTurn(taskId, budget, state, toolCalls, data, missing, errors);

            conversation.add(ToolResponseMessage.builder()
                    .responses(toolResponses)
                    .build());
        }

        // Snapshot into unmodifiable collections so any late async response cannot mutate output.
        return new OrderAggregationResult(
                Map.copyOf(data),
                List.copyOf(missing),
                List.copyOf(errors),
                finalSummary);
    }

    private List<ToolResponseMessage.ToolResponse> dispatchTurn(
            String taskId,
            ReadOnlyToolGuardrail.TaskBudget budget,
            WorkflowState state,
            List<AssistantMessage.ToolCall> toolCalls,
            Map<String, Object> data,
            List<String> missing,
            List<ToolError> errors) {

        record PendingBranch(AssistantMessage.ToolCall call,
                             boolean downstreamDispatched,
                             CompletableFuture<ReadOnlyToolGuardrail.ToolOutcome> future) {
        }

        List<PendingBranch> pending = new ArrayList<>(toolCalls.size());
        boolean orderCallAcceptedInTurn = false;

        for (AssistantMessage.ToolCall call : toolCalls) {
            String toolName = call.name();

            // Non-whitelisted tool names go straight to guardrail for UNAUTHORIZED_TOOL + sanitized audit.
            if (!guardrail.isWhitelistedTool(toolName)) {
                pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(
                        guardrail.invokeSync(taskId, budget, toolName, call.arguments()))));
                continue;
            }

            // Phase 1 invariant: before a single order succeeds, only one query_order is permitted.
            if (state.fetchedOrder == null) {
                if (!OrderQueryTools.TOOL_QUERY_ORDER.equals(toolName)) {
                    pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(
                            guardrail.recordWorkflowRejection(
                                    taskId, toolName, "OUT_OF_ORDER_TOOL_CALL",
                                    "Downstream query is not allowed before query_order succeeds"))));
                    continue;
                }
                if (state.orderAttempted || orderCallAcceptedInTurn) {
                    pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(
                            guardrail.recordWorkflowRejection(
                                    taskId, toolName, "DUPLICATE_TOOL_CALL",
                                    "Only one query_order call is allowed per task"))));
                    continue;
                }
                orderCallAcceptedInTurn = true;
                state.orderAttempted = true;
                ReadOnlyToolGuardrail.ToolOutcome orderOutcome =
                        guardrail.invokeSync(taskId, budget, toolName, call.arguments());
                pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(orderOutcome)));
                continue;
            }

            // Phase 2 invariants: order already succeeded; reject repeat query_order.
            if (OrderQueryTools.TOOL_QUERY_ORDER.equals(toolName)) {
                pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(
                        guardrail.recordWorkflowRejection(
                                taskId, toolName, "DUPLICATE_TOOL_CALL",
                                "Order has already been queried in this task"))));
                continue;
            }

            // Validate downstream argument syntax before matching against fetchedOrder.
            ReadOnlyToolGuardrail.ParamValidation paramValidation =
                    guardrail.validateArguments(toolName, call.arguments());
            if (!paramValidation.allowed()) {
                pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(
                        guardrail.recordWorkflowRejection(
                                taskId, toolName, paramValidation.code(), paramValidation.message()))));
                continue;
            }

            if (OrderQueryTools.TOOL_QUERY_LOGISTICS.equals(toolName)) {
                if (state.logisticsDispatched) {
                    pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(
                            guardrail.recordWorkflowRejection(
                                    taskId, toolName, "DUPLICATE_TOOL_CALL",
                                    "Duplicate query_logistics call in the same task"))));
                    continue;
                }
                String expectedTrackingNo = state.fetchedOrder.getTrackingNo();
                if (expectedTrackingNo == null || expectedTrackingNo.isBlank()) {
                    pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(
                            guardrail.recordWorkflowRejection(
                                    taskId, toolName, "ORDER_UNSHIPPED",
                                    "Order is unshipped; query_logistics is forbidden"))));
                    continue;
                }
                if (!expectedTrackingNo.equals(paramValidation.paramValue())) {
                    pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(
                            guardrail.recordWorkflowRejection(
                                    taskId, toolName, "ARGUMENT_MISMATCH",
                                    "trackingNo does not match the queried order"))));
                    continue;
                }
                state.logisticsDispatched = true;
                pending.add(new PendingBranch(call, true, guardrail.invokeAsyncDownstream(
                        taskId, budget, toolName, call.arguments(), branchTimeoutMillis)));
                continue;
            }

            if (OrderQueryTools.TOOL_QUERY_INVENTORY.equals(toolName)) {
                if (state.inventoryDispatched) {
                    pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(
                            guardrail.recordWorkflowRejection(
                                    taskId, toolName, "DUPLICATE_TOOL_CALL",
                                    "Duplicate query_inventory call in the same task"))));
                    continue;
                }
                String expectedSkuId = state.fetchedOrder.getSkuId();
                if (expectedSkuId == null || !expectedSkuId.equals(paramValidation.paramValue())) {
                    pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(
                            guardrail.recordWorkflowRejection(
                                    taskId, toolName, "ARGUMENT_MISMATCH",
                                    "skuId does not match the queried order"))));
                    continue;
                }
                state.inventoryDispatched = true;
                pending.add(new PendingBranch(call, true, guardrail.invokeAsyncDownstream(
                        taskId, budget, toolName, call.arguments(), branchTimeoutMillis)));
            }
        }

        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>(pending.size());
        for (PendingBranch branch : pending) {
            ReadOnlyToolGuardrail.ToolOutcome outcome = branch.future().join();
            recordOutcome(state, branch.call().name(), branch.downstreamDispatched(),
                    outcome, data, missing, errors);
            responses.add(toToolResponse(branch.call(), outcome));
        }
        return responses;
    }

    private void recordOutcome(WorkflowState state,
                               String toolName,
                               boolean downstreamDispatched,
                               ReadOnlyToolGuardrail.ToolOutcome outcome,
                               Map<String, Object> data,
                               List<String> missing,
                               List<ToolError> errors) {
        if (!outcome.success()) {
            errors.add(new ToolError(outcome.toolName(), outcome.code(), outcome.message()));
            if (!downstreamDispatched) {
                return;
            }
            if (OrderQueryTools.TOOL_QUERY_LOGISTICS.equals(toolName)
                    && !missing.contains("logistics")) {
                missing.add("logistics");
                data.put("logisticsState", LOGISTICS_STATE_UNKNOWN);
            } else if (OrderQueryTools.TOOL_QUERY_INVENTORY.equals(toolName)
                    && !missing.contains("inventory")) {
                missing.add("inventory");
            }
            return;
        }

        switch (toolName) {
            case OrderQueryTools.TOOL_QUERY_ORDER -> {
                OrderDto order = objectMapper.readValue(outcome.jsonPayload(), OrderDto.class);
                state.fetchedOrder = order;
                data.put("order", order);
                if (order.getTrackingNo() == null || order.getTrackingNo().isBlank()) {
                    data.put("logisticsState", LOGISTICS_STATE_UNSHIPPED);
                }
            }
            case OrderQueryTools.TOOL_QUERY_LOGISTICS -> {
                LogisticsDto logistics = outcome.typedPayload() instanceof LogisticsDto dto
                        ? dto
                        : objectMapper.readValue(outcome.jsonPayload(), LogisticsDto.class);
                data.put("logistics", logistics);
                data.put("logisticsState", LOGISTICS_STATE_AVAILABLE);
            }
            case OrderQueryTools.TOOL_QUERY_INVENTORY -> {
                InventoryDto inventory = outcome.typedPayload() instanceof InventoryDto dto
                        ? dto
                        : objectMapper.readValue(outcome.jsonPayload(), InventoryDto.class);
                data.put("inventory", inventory);
            }
            default -> {
            }
        }
    }

    private ToolResponseMessage.ToolResponse toToolResponse(
            AssistantMessage.ToolCall call,
            ReadOnlyToolGuardrail.ToolOutcome outcome) {
        String payload = outcome.success()
                ? outcome.jsonPayload()
                : objectMapper.writeValueAsString(Map.of(
                        "error", outcome.code(),
                        "message", outcome.message()));
        return new ToolResponseMessage.ToolResponse(call.id(), call.name(), payload);
    }

    private static final class WorkflowState {
        boolean orderAttempted;
        OrderDto fetchedOrder;
        boolean logisticsDispatched;
        boolean inventoryDispatched;
    }

    public record ToolError(String toolName, String code, String message) {
    }

    public record OrderAggregationResult(Map<String, Object> data,
                                         List<String> missing,
                                         List<ToolError> errors,
                                         String finalSummary) {
    }
}
