package github.javaguide.ai.order.orchestrator;

import github.javaguide.ai.order.api.OrderDto;
import github.javaguide.ai.order.tool.OrderQueryTools;
import github.javaguide.ai.order.tool.ReadOnlyToolGuardrail;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Shared single-order tool workflow used by both {@link OrderQueryOrchestrator} and
 * {@code OrderMcpServerMain}.
 */
public final class OrderToolWorkflow {

    private static final String ORDER_MISMATCH_MESSAGE = "查询的订单号与当前任务指定的订单号不一致，已停止查询。";
    private static final String DEADLINE_EXCEEDED_MESSAGE = "Task deadline exceeded";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final ReadOnlyToolGuardrail guardrail;
    private final String taskId;
    private final String expectedOrderId;
    private final ReadOnlyToolGuardrail.TaskBudget budget;
    private final long branchTimeoutMillis;

    private boolean orderMismatch;
    private boolean orderAttempted;
    private OrderDto fetchedOrder;
    private boolean logisticsDispatched;
    private boolean inventoryDispatched;

    public OrderToolWorkflow(ReadOnlyToolGuardrail guardrail,
                             String taskId,
                             String expectedOrderId,
                             ReadOnlyToolGuardrail.TaskBudget budget,
                             long branchTimeoutMillis) {
        this.guardrail = Objects.requireNonNull(guardrail, "guardrail");
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        if (expectedOrderId == null || expectedOrderId.isBlank()) {
            throw new IllegalArgumentException("expectedOrderId must not be blank");
        }
        this.taskId = taskId;
        this.expectedOrderId = expectedOrderId;
        this.budget = Objects.requireNonNull(budget, "TaskBudget cannot be null");
        if (branchTimeoutMillis <= 0) {
            throw new IllegalArgumentException("branchTimeoutMillis must be positive");
        }
        this.branchTimeoutMillis = branchTimeoutMillis;
    }

    /**
     * Dispatches one tool call, waits for its outcome, and saves the order before returning.
     * Used by single-call entry points such as MCP.
     */
    public ReadOnlyToolGuardrail.ToolOutcome executeSingle(String toolName, String rawJsonArgs) {
        DispatchedCall dispatched = dispatch(toolName, rawJsonArgs);
        ReadOnlyToolGuardrail.ToolOutcome outcome = dispatched.future().join();
        confirmOrderIfSucceeded(toolName, outcome);
        return outcome;
    }

    /**
     * Formats a {@link ReadOnlyToolGuardrail.ToolOutcome} into the shared JSON text payload:
     * raw {@code jsonPayload} on success, or safe {@code {"error":...,"message":...}} on failure.
     */
    public static String formatOutcomePayload(ReadOnlyToolGuardrail.ToolOutcome outcome) {
        if (outcome.success()) {
            return outcome.jsonPayload();
        }
        return OBJECT_MAPPER.writeValueAsString(Map.of(
                "error", outcome.code(),
                "message", outcome.message()));
    }

    DispatchedCall dispatch(String toolName, String rawJsonArgs) {
        if (orderMismatch) {
            return reject(toolName, "ARGUMENT_MISMATCH", ORDER_MISMATCH_MESSAGE);
        }

        if (budget.deadline().expired()) {
            return reject(toolName, "DEADLINE_EXCEEDED", DEADLINE_EXCEEDED_MESSAGE);
        }

        // Non-whitelisted tool names go straight to guardrail for UNAUTHORIZED_TOOL + sanitized audit.
        if (!guardrail.isWhitelistedTool(toolName)) {
            return completed(guardrail.invokeSync(taskId, budget, toolName, rawJsonArgs));
        }

        // Phase 1 invariant: before a single order succeeds, only one query_order is permitted.
        if (fetchedOrder == null) {
            if (!OrderQueryTools.TOOL_QUERY_ORDER.equals(toolName)) {
                return reject(toolName, "OUT_OF_ORDER_TOOL_CALL",
                        "Downstream query is not allowed before query_order succeeds");
            }
            if (orderAttempted) {
                return reject(toolName, "DUPLICATE_TOOL_CALL",
                        "Only one query_order call is allowed per task");
            }
            orderAttempted = true;
            ReadOnlyToolGuardrail.ParamValidation args = guardrail.validateArguments(toolName, rawJsonArgs);
            if (args.allowed() && !expectedOrderId.equals(args.paramValue())) {
                orderMismatch = true;
                return reject(toolName, "ARGUMENT_MISMATCH", ORDER_MISMATCH_MESSAGE);
            }
            return completed(guardrail.invokeSync(taskId, budget, toolName, rawJsonArgs));
        }

        // Phase 2 invariants: order already succeeded; reject repeat query_order.
        if (OrderQueryTools.TOOL_QUERY_ORDER.equals(toolName)) {
            return reject(toolName, "DUPLICATE_TOOL_CALL",
                    "Order has already been queried in this task");
        }

        // Validate downstream argument syntax before matching against fetchedOrder.
        ReadOnlyToolGuardrail.ParamValidation paramValidation = guardrail.validateArguments(toolName, rawJsonArgs);
        if (!paramValidation.allowed()) {
            return reject(toolName, paramValidation.code(), paramValidation.message());
        }

        if (OrderQueryTools.TOOL_QUERY_LOGISTICS.equals(toolName)) {
            if (logisticsDispatched) {
                return reject(toolName, "DUPLICATE_TOOL_CALL",
                        "Duplicate query_logistics call in the same task");
            }
            String expectedTrackingNo = fetchedOrder.getTrackingNo();
            if (expectedTrackingNo == null || expectedTrackingNo.isBlank()) {
                return reject(toolName, "ORDER_UNSHIPPED",
                        "Order is unshipped; query_logistics is forbidden");
            }
            if (!expectedTrackingNo.equals(paramValidation.paramValue())) {
                return reject(toolName, "ARGUMENT_MISMATCH",
                        "trackingNo does not match the queried order");
            }
            logisticsDispatched = true;
            return new DispatchedCall(true, guardrail.invokeAsyncDownstream(
                    taskId, budget, toolName, rawJsonArgs, branchTimeoutMillis));
        }

        if (OrderQueryTools.TOOL_QUERY_INVENTORY.equals(toolName)) {
            if (inventoryDispatched) {
                return reject(toolName, "DUPLICATE_TOOL_CALL",
                        "Duplicate query_inventory call in the same task");
            }
            String expectedSkuId = fetchedOrder.getSkuId();
            if (expectedSkuId == null || !expectedSkuId.equals(paramValidation.paramValue())) {
                return reject(toolName, "ARGUMENT_MISMATCH",
                        "skuId does not match the queried order");
            }
            inventoryDispatched = true;
            return new DispatchedCall(true, guardrail.invokeAsyncDownstream(
                    taskId, budget, toolName, rawJsonArgs, branchTimeoutMillis));
        }

        return reject(toolName, "UNAUTHORIZED_TOOL", "Unsupported tool for order workflow");
    }

    OrderDto confirmOrderIfSucceeded(String toolName, ReadOnlyToolGuardrail.ToolOutcome outcome) {
        if (outcome == null || !outcome.success() || !OrderQueryTools.TOOL_QUERY_ORDER.equals(toolName)) {
            return null;
        }
        OrderDto order = OBJECT_MAPPER.readValue(outcome.jsonPayload(), OrderDto.class);
        this.fetchedOrder = order;
        return order;
    }

    boolean hasAttemptedOrder() {
        return orderAttempted;
    }

    boolean isOrderMismatch() {
        return orderMismatch;
    }

    private DispatchedCall reject(String toolName, String code, String message) {
        return completed(guardrail.recordWorkflowRejection(taskId, toolName, code, message));
    }

    private static DispatchedCall completed(ReadOnlyToolGuardrail.ToolOutcome outcome) {
        return new DispatchedCall(false, CompletableFuture.completedFuture(outcome));
    }

    record DispatchedCall(boolean downstreamDispatched,
                          CompletableFuture<ReadOnlyToolGuardrail.ToolOutcome> future) {
    }
}
