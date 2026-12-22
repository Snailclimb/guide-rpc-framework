package github.javaguide.ai;

import github.javaguide.config.RpcServerExecutorConfig;
import github.javaguide.context.RpcContext;
import github.javaguide.provider.impl.DefaultServiceProvider;
import github.javaguide.remoting.transport.netty.server.NettyRpcServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies real Spring AI 2.1.0 tool definition generation and local tool execution
 * alongside guide-rpc-framework classes on JDK 25.
 */
class SpringAiToolCompatibilityTest {

    @Test
    void shouldRegisterAndInvokeRealSpringAiToolsWithRpcContext() {
        MethodToolCallbackProvider provider = MethodToolCallbackProvider.builder()
                .toolObjects(new LocalMockEchoTools())
                .build();

        Map<String, ToolCallback> callbacksByName = Arrays.stream(provider.getToolCallbacks())
                .collect(Collectors.toMap(
                        callback -> callback.getToolDefinition().name(),
                        Function.identity()));

        assertEquals(2, callbacksByName.size());

        ToolCallback pingTool = callbacksByName.get("ping_service");
        assertNotNull(pingTool);
        ToolDefinition pingDef = pingTool.getToolDefinition();
        assertTrue(pingDef.inputSchema().contains("serviceName"));
        assertTrue(pingDef.inputSchema().contains("detail"));

        RpcContext callCtx = RpcContext.builder()
                .requestId("ai-tool-req-1")
                .traceId("trace-ai-1")
                .build();
        String pingJson;
        try (RpcContext.Scope ignored = callCtx.attach()) {
            pingJson = pingTool.call("{\"serviceName\":\"order-service\",\"detail\":\"smoke\"}");
        }
        assertNull(RpcContext.current());
        assertTrue(pingJson.contains("\"serviceName\":\"order-service\""), pingJson);
        assertTrue(pingJson.contains("\"status\":\"OK\""), pingJson);
        assertTrue(pingJson.contains("\"requestId\":\"ai-tool-req-1\""), pingJson);
        assertTrue(pingJson.contains("\"detail\":\"smoke\""), pingJson);

        ToolCallback orderTool = callbacksByName.get("lookup_mock_order");
        assertNotNull(orderTool);
        String orderJson = orderTool.call("{\"orderId\":\"10001\"}");
        assertTrue(orderJson.contains("\"orderId\":\"10001\""), orderJson);
        assertTrue(orderJson.contains("\"status\":\"SHIPPED\""), orderJson);
    }

    @Test
    void shouldCoexistWithNettyRpcServerOnSameClasspath() {
        try (NettyRpcServer server = new NettyRpcServer(
                new DefaultServiceProvider(), RpcServerExecutorConfig.of(1, 1, 4))) {
            assertNotNull(server.startLocal("127.0.0.1", 0));
        }
    }
}
