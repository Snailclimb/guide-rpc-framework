package github.javaguide.ai.order.api;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

public interface OrderService {

    @Tool(name = "query_order",
            description = "Query read-only order details by orderId for the current principal")
    OrderDto queryOrder(
            @ToolParam(required = true, description = "Order identifier") String orderId);
}
