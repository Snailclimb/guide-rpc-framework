package github.javaguide.ai;

import github.javaguide.context.RpcContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Local mock tools exercising the real Spring AI {@link Tool} / {@link ToolParam} APIs
 * without requiring an external LLM or API key.
 */
public class LocalMockEchoTools {

    @Tool(name = "ping_service",
            description = "Ping a local mock RPC service and return status with active RpcContext requestId")
    public PingResult pingService(
            @ToolParam(description = "Target logical service name") String serviceName,
            @ToolParam(description = "Optional diagnostic detail", required = false) String detail) {
        RpcContext context = RpcContext.current();
        String requestId = context == null ? "none" : context.getRequestId();
        return new PingResult(serviceName, "OK", requestId, detail == null ? "" : detail);
    }

    @Tool(name = "lookup_mock_order",
            description = "Look up a local mock order summary by orderId")
    public MockOrderSummary lookupMockOrder(
            @ToolParam(description = "Numeric order identifier") String orderId) {
        if ("10001".equals(orderId)) {
            return new MockOrderSummary("10001", "SHIPPED", "demo-user");
        }
        return new MockOrderSummary(orderId, "NOT_FOUND", "unknown");
    }

    public record PingResult(String serviceName, String status, String requestId, String detail) {
    }

    public record MockOrderSummary(String orderId, String status, String owner) {
    }
}
