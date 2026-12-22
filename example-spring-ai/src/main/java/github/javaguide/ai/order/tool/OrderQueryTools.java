package github.javaguide.ai.order.tool;

import github.javaguide.ai.order.api.InventoryDto;
import github.javaguide.ai.order.api.InventoryService;
import github.javaguide.ai.order.api.LogisticsDto;
import github.javaguide.ai.order.api.LogisticsService;
import github.javaguide.ai.order.api.OrderDto;
import github.javaguide.ai.order.api.OrderService;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Hand-written read-only Spring AI tools backed by existing synchronous RPC client proxies.
 */
public final class OrderQueryTools {

    public static final String TOOL_QUERY_ORDER = "query_order";
    public static final String TOOL_QUERY_LOGISTICS = "query_logistics";
    public static final String TOOL_QUERY_INVENTORY = "query_inventory";

    private final OrderService orderService;
    private final LogisticsService logisticsService;
    private final InventoryService inventoryService;

    public OrderQueryTools(OrderService orderService,
                           LogisticsService logisticsService,
                           InventoryService inventoryService) {
        this.orderService = Objects.requireNonNull(orderService, "orderService cannot be null");
        this.logisticsService = Objects.requireNonNull(logisticsService, "logisticsService cannot be null");
        this.inventoryService = Objects.requireNonNull(inventoryService, "inventoryService cannot be null");
    }

    @Tool(name = TOOL_QUERY_ORDER,
            description = "Query read-only order details by orderId for the current principal")
    public OrderDto queryOrder(
            @ToolParam(description = "Order identifier") String orderId) {
        return orderService.queryOrder(orderId);
    }

    @Tool(name = TOOL_QUERY_LOGISTICS,
            description = "Query read-only logistics status by trackingNo for the current principal")
    public LogisticsDto queryLogistics(
            @ToolParam(description = "Shipment tracking number") String trackingNo) {
        return logisticsService.queryLogistics(trackingNo);
    }

    @Tool(name = TOOL_QUERY_INVENTORY,
            description = "Query read-only inventory availability by skuId")
    public InventoryDto queryInventory(
            @ToolParam(description = "Product SKU identifier") String skuId) {
        return inventoryService.queryInventory(skuId);
    }

    public Map<String, ToolCallback> buildToolCallbacks() {
        ToolCallback[] callbacks = MethodToolCallbackProvider.builder()
                .toolObjects(this)
                .build()
                .getToolCallbacks();
        return Arrays.stream(callbacks).collect(Collectors.toUnmodifiableMap(
                cb -> cb.getToolDefinition().name(),
                Function.identity()));
    }
}
