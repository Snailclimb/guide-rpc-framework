package github.javaguide.ai.order.api;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

public interface InventoryService {

    @Tool(name = "query_inventory",
            description = "Query read-only inventory availability by skuId")
    InventoryDto queryInventory(
            @ToolParam(required = true, description = "Product SKU identifier") String skuId);
}
