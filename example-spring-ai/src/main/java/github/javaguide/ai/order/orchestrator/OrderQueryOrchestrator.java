package github.javaguide.ai.order.orchestrator;

import github.javaguide.ai.order.api.InventoryDto;
import github.javaguide.ai.order.api.LogisticsDto;
import github.javaguide.ai.order.api.OrderDto;
import github.javaguide.ai.order.tool.OrderQueryTools;
import github.javaguide.ai.order.tool.ReadOnlyToolGuardrail;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

/**
 * Orchestrates single-tool (02), read-only guardrails (07A), and parallel multi-tool queries (06)
 * through Spring AI 2.1 {@link ChatClient} with automatic tool execution disabled.
 *
 * <p>Enforces workflow invariants independently of the model:
 * 1) Passes registered {@code @Tool} {@link ToolCallback} definitions/schemas via {@link ChatClient}
 *    while preventing {@link ToolCallingAdvisor} from auto-executing tools;
 * 2) Caps tool calls per turn and total turns, failing explicitly on abnormal/empty model
 *    responses or turn exhaustion (never faking success);
 * 3) Requires exactly one successful {@code query_order} before any downstream query;
 * 4) Rejects unshipped logistics, mismatched {@code trackingNo}/{@code skuId}, and duplicate tool
 *    calls with zero new RPC calls and redacted audit records.</p>
 */
public final class OrderQueryOrchestrator {

    public static final String LOGISTICS_STATE_AVAILABLE = "AVAILABLE";
    public static final String LOGISTICS_STATE_UNSHIPPED = "UNSHIPPED";
    public static final String LOGISTICS_STATE_UNKNOWN = "UNKNOWN";

    public static final int MAX_TURNS = 4;
    public static final int MAX_TOOL_CALLS_PER_TURN = 4;
    public static final String ERROR_NO_TOOL_CALL_UNVERIFIED = "NO_TOOL_CALL_UNVERIFIED";

    private static final ToolCallingManager FORBIDDEN_AUTO_TOOL_MANAGER = new ToolCallingManager() {
        @Override
        public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions chatOptions) {
            return chatOptions == null ? List.of() : chatOptions.getToolCallbacks().stream()
                    .map(ToolCallback::getToolDefinition)
                    .toList();
        }

        @Override
        public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse chatResponse) {
            throw new UnsupportedOperationException(
                    "Automatic tool execution is disabled; all tool calls must pass through OrderQueryOrchestrator");
        }
    };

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

    /** Executes the model + tool loop via Spring AI {@link ChatClient} without a system prompt. */
    public OrderAggregationResult execute(String taskId,
                                          String userPrompt,
                                          ChatModel chatModel,
                                          ReadOnlyToolGuardrail.TaskBudget budget) {
        return execute(taskId, null, userPrompt, chatModel, budget);
    }

    /** Executes the model + tool loop via Spring AI {@link ChatClient} with an optional system prompt. */
    public OrderAggregationResult execute(String taskId,
                                          String systemPrompt,
                                          String userPrompt,
                                          ChatModel chatModel,
                                          ReadOnlyToolGuardrail.TaskBudget budget) {
        Objects.requireNonNull(chatModel, "chatModel");
        Objects.requireNonNull(budget, "TaskBudget cannot be null");

        OrderQuestion question = OrderQuestion.parse(userPrompt);
        if (question.error() != null) {
            String hint = "ORDER_ID_AMBIGUOUS".equals(question.error())
                    ? "请一次只查询一笔订单，明确要查的订单号。"
                    : "请提供一个五位数字的订单号，例如“订单 10001”。";
            guardrail.recordWorkflowRejection(taskId, OrderQueryTools.TOOL_QUERY_ORDER, question.error(), hint);
            return result(Map.of(), List.of(), List.of(
                    new ToolError(OrderQueryTools.TOOL_QUERY_ORDER, question.error(), hint)));
        }
        ChatClient chatClient = buildGuardedChatClient(chatModel);

        List<Message> conversation = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            conversation.add(new SystemMessage(systemPrompt));
        }
        conversation.add(new UserMessage(userPrompt));

        WorkflowState state = new WorkflowState(question.orderId());
        Map<String, Object> data = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        List<ToolError> errors = new ArrayList<>();

        for (int turn = 0; turn < MAX_TURNS; turn++) {
            List<Message> messages = List.copyOf(conversation);
            ChatResponse response;
            try {
                response = budget.deadline().call(() -> chatClient.prompt()
                        .messages(messages).call().chatResponse());
            } catch (TimeoutException e) {
                return timedOut(data, missing, errors);
            }

            if (response == null || response.getResult() == null
                    || response.getResult().getOutput() == null) {
                throw new IllegalStateException("LLM returned an empty or null ChatResponse");
            }
            AssistantMessage assistant = response.getResult().getOutput();
            conversation.add(assistant);

            if (!assistant.hasToolCalls()) {
                String modelText = assistant.getText();
                if (modelText == null || modelText.isBlank()) {
                    throw new IllegalStateException("LLM returned a blank final answer");
                }
                if (!state.orderAttempted && errors.isEmpty()) {
                    guardrail.recordWorkflowRejection(
                            taskId,
                            OrderQueryTools.TOOL_QUERY_ORDER,
                            ERROR_NO_TOOL_CALL_UNVERIFIED,
                            "Model answered without invoking query_order; answer is unverified");
                    errors.add(new ToolError(
                            OrderQueryTools.TOOL_QUERY_ORDER,
                            ERROR_NO_TOOL_CALL_UNVERIFIED,
                            "模型未发起 query_order 查单，回答未经本地 RPC 核验"));
                }
                return result(data, missing, errors);
            }

            List<AssistantMessage.ToolCall> toolCalls = assistant.getToolCalls();
            if (toolCalls.size() > MAX_TOOL_CALLS_PER_TURN) {
                guardrail.recordWorkflowRejection(
                        taskId,
                        "turn_batch",
                        "TOO_MANY_TOOL_CALLS_IN_TURN",
                        "Model requested " + toolCalls.size()
                                + " tool calls in one turn (limit=" + MAX_TOOL_CALLS_PER_TURN + ")");
                throw new IllegalStateException(
                        "Model requested too many tool calls in a single turn: "
                                + toolCalls.size() + " (limit=" + MAX_TOOL_CALLS_PER_TURN + ")");
            }

            List<ToolResponseMessage.ToolResponse> toolResponses =
                    dispatchTurn(taskId, budget, state, toolCalls, data, missing, errors);

            if (state.orderMismatch) {
                return result(data, missing, errors);
            }

            if (budget.deadline().expired()) {
                return timedOut(data, missing, errors);
            }
            conversation.add(ToolResponseMessage.builder()
                    .responses(toolResponses)
                    .build());
        }

        throw new IllegalStateException(
                "Orchestration exhausted maximum turns (" + MAX_TURNS + ") without a final answer");
    }

    private static OrderAggregationResult timedOut(Map<String, Object> data, List<String> missing,
                                                   List<ToolError> errors) {
        errors.add(new ToolError("task", "DEADLINE_EXCEEDED", "整次问答超时，已停止后续查询"));
        return result(data, missing, errors);
    }

    private static OrderAggregationResult result(Map<String, Object> data, List<String> missing,
                                                List<ToolError> errors) {
        // The terminal message ends the loop. Never expose its untrusted text, even via toString().
        return new OrderAggregationResult(Map.copyOf(data), List.copyOf(missing),
                List.copyOf(errors), OrderSummary.render(data, errors));
    }

    /**
     * Builds a Spring AI 2.1 {@link ChatClient} whose {@link ToolCallingAdvisor} never auto-executes
     * tools, ensuring every tool call is validated and dispatched by this orchestrator.
     */
    static ChatClient buildGuardedChatClient(ChatModel chatModel) {
        return ChatClient.builder(
                        chatModel,
                        ObservationRegistry.NOOP,
                        null,
                        null,
                        ToolCallingAdvisor.builder()
                                .toolCallingManager(FORBIDDEN_AUTO_TOOL_MANAGER)
                                .toolExecutionEligibilityChecker(response -> false))
                .build();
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

        for (AssistantMessage.ToolCall call : toolCalls) {
            if (budget.deadline().expired()) {
                break; // Still collect completed siblings before returning partial results.
            }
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
                if (state.orderAttempted) {
                    pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(
                            guardrail.recordWorkflowRejection(
                                    taskId, toolName, "DUPLICATE_TOOL_CALL",
                                    "Only one query_order call is allowed per task"))));
                    continue;
                }
                state.orderAttempted = true;
                var args = guardrail.validateArguments(toolName, call.arguments());
                if (args.allowed() && !state.expectedOrderId.equals(args.paramValue())) {
                    state.orderMismatch = true;
                    pending.add(new PendingBranch(call, false, CompletableFuture.completedFuture(
                            guardrail.recordWorkflowRejection(taskId, toolName, "ARGUMENT_MISMATCH",
                                    "模型提交的订单号与提问不一致，已停止查询。"))));
                    break;
                }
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
                if ("UNSHIPPED".equals(order.getStatus())) {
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
        final String expectedOrderId;
        boolean orderMismatch;
        boolean orderAttempted;
        OrderDto fetchedOrder;
        boolean logisticsDispatched;
        boolean inventoryDispatched;

        WorkflowState(String expectedOrderId) {
            this.expectedOrderId = expectedOrderId;
        }
    }

    public record ToolError(String toolName, String code, String message) {
    }

    public record OrderAggregationResult(Map<String, Object> data,
                                         List<String> missing,
                                         List<ToolError> errors,
                                         String finalSummary) {
    }
}
