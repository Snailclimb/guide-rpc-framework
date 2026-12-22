package github.javaguide.ai.order;

import github.javaguide.ai.order.tool.AuditingRpcTransport;
import github.javaguide.ai.order.tool.OrderQueryTools;
import github.javaguide.ai.order.tool.ReadOnlyToolGuardrail;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Map;

import static github.javaguide.ai.order.tool.OrderQueryTools.TOOL_QUERY_ORDER;
import static org.junit.jupiter.api.Assertions.*;

class ToolDefinitionTest {
    private final Map<String, ToolCallback> tools =
            new OrderQueryTools(id -> null, no -> null, sku -> null).buildToolCallbacks();

    private ReadOnlyToolGuardrail guard(Map<String, ToolCallback> registered) {
        return new ReadOnlyToolGuardrail(registered, no -> fail(), sku -> fail(),
                new AuditingRpcTransport(request -> fail()), "user-1001", 3, 1000);
    }

    @Test
    void generatedDefinitionsAndRuntimeChecksAgree() {
        var guard = guard(tools);
        assertEquals(3, guard.getRegisteredToolDefinitions().size());
        assertTrue(guard.validateArguments(TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}").allowed());
        assertFalse(guard.validateArguments(TOOL_QUERY_ORDER, "{\"orderId\":10001}").allowed());
        assertFalse(guard.validateArguments(TOOL_QUERY_ORDER, "{\"orderId\":\"../\"}").allowed());
    }

    @Test
    void rejectConflictingDefinitionsAtRegistration() {
        String schema = """
                {"type":"object","properties":{"orderId":{"type":"string"}},
                 "required":["orderId"],"additionalProperties":false}
                """;
        guard(Map.of(TOOL_QUERY_ORDER, callback(schema)));
        for (String bad : new String[]{
                schema.replace("orderId", "id"),
                schema.replace("string", "number"),
                schema.replace("[\"orderId\"]", "[]"),
                schema.replace("[\"orderId\"]", "[\"skuId\"]"),
                schema.replace("false", "true"),
                schema.replace("\"properties\":{", "\"properties\":{\"role\":{\"type\":\"string\"},")
        }) {
            assertThrows(IllegalArgumentException.class, () -> guard(Map.of(TOOL_QUERY_ORDER, callback(bad))));
        }
        assertThrows(IllegalArgumentException.class, () -> guard(Map.of("delete_order", callback(schema))));
        assertThrows(IllegalArgumentException.class, () ->
                guard(Map.of(OrderQueryTools.TOOL_QUERY_LOGISTICS, callback(schema))));
    }

    private ToolCallback callback(String schema) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(TOOL_QUERY_ORDER).description("Query order")
                        .inputSchema(schema).build();
            }

            @Override
            public String call(String input) {
                return fail("Invalid tools must never run");
            }
        };
    }
}
