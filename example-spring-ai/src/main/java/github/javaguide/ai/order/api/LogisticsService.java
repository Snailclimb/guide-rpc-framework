package github.javaguide.ai.order.api;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

public interface LogisticsService {

    @Tool(name = "query_logistics",
            description = "Query read-only logistics status by trackingNo for the current principal")
    LogisticsDto queryLogistics(
            @ToolParam(required = true, description = "Shipment tracking number") String trackingNo);
}
