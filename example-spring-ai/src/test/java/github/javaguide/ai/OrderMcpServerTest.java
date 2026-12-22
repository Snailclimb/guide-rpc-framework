package github.javaguide.ai;

import github.javaguide.ai.order.api.InventoryDto;
import github.javaguide.ai.order.api.InventoryService;
import github.javaguide.ai.order.api.LogisticsDto;
import github.javaguide.ai.order.api.LogisticsService;
import github.javaguide.ai.order.api.OrderDto;
import github.javaguide.ai.order.api.OrderService;
import github.javaguide.ai.order.server.DemoSessions;
import github.javaguide.ai.order.tool.OrderQueryTools;
import github.javaguide.ai.order.tool.ReadOnlyToolGuardrail;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.proxy.RpcClientProxy;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * In-process acceptance tests for {@link OrderMcpServerMain} reusing local loopback Netty RPC
 * services, counters, and redacted audit records without spawning one JVM per case.
 */
class OrderMcpServerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static OrderAssistantDemoMain.LocalDemoRuntime sharedRuntime;

    @BeforeAll
    static void startSharedRuntime() {
        sharedRuntime = OrderAssistantDemoMain.LocalDemoRuntime.start();
    }

    @AfterAll
    static void stopSharedRuntime() {
        if (sharedRuntime != null) {
            sharedRuntime.close();
        }
    }

    @BeforeEach
    void resetBefore() {
        sharedRuntime.localServices.clearHooks();
        sharedRuntime.localServices.resetCounters();
    }

    @AfterEach
    void cleanAfter() {
        sharedRuntime.localServices.clearHooks();
    }

    @Test
    void cliOptionsShouldRequireExactFiveDigitOrderId() {
        assertEquals("10001", OrderMcpServerMain.parseOrderId(new String[]{"--order-id", "10001"}));
        for (String[] invalid : new String[][]{
                {},
                {"--order-id"},
                {"--order-id", "1000"},
                {"--order-id", "100010"},
                {"--order-id", "1000A"},
                {"--order-id", "TRK-9001"},
                {"--order", "10001"},
                {"--order-id", "10001", "--extra"}
        }) {
            assertThrows(IllegalArgumentException.class, () -> OrderMcpServerMain.parseOrderId(invalid));
        }
    }

    @Test
    void toolDefinitionsShouldMatchRegisteredSchemaAndListingShouldNotStartTaskBudget() {
        AtomicInteger budgetCreations = new AtomicInteger();
        var handler = new OrderMcpServerMain.OrderMcpHandler(
                sharedRuntime, "10001", () -> {
            budgetCreations.incrementAndGet();
            return new ReadOnlyToolGuardrail.TaskBudget(5);
        }, 3000L, discardPrintStream());

        List<McpSchema.Tool> tools = handler.tools();
        assertEquals(List.of("query_inventory", "query_logistics", "query_order"),
                tools.stream().map(McpSchema.Tool::name).toList());
        for (McpSchema.Tool tool : tools) {
            assertNotNull(tool.description());
            Map<String, Object> schema = tool.inputSchema();
            assertEquals("object", schema.get("type"));
            assertEquals(Boolean.FALSE, schema.get("additionalProperties"));
            @SuppressWarnings("unchecked")
            Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
            @SuppressWarnings("unchecked")
            List<String> required = (List<String>) schema.get("required");
            assertEquals(1, properties.size());
            String expectedParam = switch (tool.name()) {
                case OrderQueryTools.TOOL_QUERY_ORDER -> "orderId";
                case OrderQueryTools.TOOL_QUERY_LOGISTICS -> "trackingNo";
                case OrderQueryTools.TOOL_QUERY_INVENTORY -> "skuId";
                default -> throw new AssertionError("Unexpected tool: " + tool.name());
            };
            assertEquals(List.of(expectedParam), required);
            @SuppressWarnings("unchecked")
            Map<String, Object> prop = (Map<String, Object>) properties.get(expectedParam);
            assertEquals("string", prop.get("type"));
        }
        assertEquals(0, budgetCreations.get(), "Listing tools must not create or start TaskBudget");
        assertEquals(0, sharedRuntime.localServices.getOrderCallCount());
        assertEquals(0, sharedRuntime.localServices.getLogisticsCallCount());
        assertEquals(0, sharedRuntime.localServices.getInventoryCallCount());
    }

    @Test
    void normalOrder10001AndUnshippedOrder10002ShouldMatchDirectRpcAndCounters() {
        RpcClientProxy directProxy = new RpcClientProxy(
                sharedRuntime.localServices.sessions.first.bind(sharedRuntime.client),
                RpcServiceConfig.builder().group("").version("").build());
        OrderDto directOrder = directProxy.getProxy(OrderService.class).queryOrder("10001");
        LogisticsDto directLogistics = directProxy.getProxy(LogisticsService.class).queryLogistics("TRK-9001");
        InventoryDto directInventory = directProxy.getProxy(InventoryService.class).queryInventory("SKU-BOOK-01");
        sharedRuntime.localServices.resetCounters();
        int auditStart = sharedRuntime.guardrail.getAuditRecords().size();

        // 1. Normal shipped order 10001
        var stderr = new ByteArrayOutputStream();
        var handler10001 = new OrderMcpServerMain.OrderMcpHandler(
                sharedRuntime, "10001", () -> new ReadOnlyToolGuardrail.TaskBudget(5),
                3000L, new PrintStream(stderr, true, StandardCharsets.UTF_8));
        handler10001.logStartup();

        McpSchema.CallToolResult orderRes = handler10001.callTool(
                OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "10001"));
        assertFalse(Boolean.TRUE.equals(orderRes.isError()));
        OrderDto mcpOrder = MAPPER.readValue(textOf(orderRes), OrderDto.class);
        assertEquals(directOrder.getOrderId(), mcpOrder.getOrderId());
        assertEquals(directOrder.getSkuId(), mcpOrder.getSkuId());
        assertEquals(directOrder.getTrackingNo(), mcpOrder.getTrackingNo());
        assertEquals(directOrder.getStatus(), mcpOrder.getStatus());
        assertEquals(directOrder.getAmountCents(), mcpOrder.getAmountCents());

        McpSchema.CallToolResult logisticsRes = handler10001.callTool(
                OrderQueryTools.TOOL_QUERY_LOGISTICS, Map.of("trackingNo", mcpOrder.getTrackingNo()));
        assertFalse(Boolean.TRUE.equals(logisticsRes.isError()));
        LogisticsDto mcpLogistics = MAPPER.readValue(textOf(logisticsRes), LogisticsDto.class);
        assertEquals(directLogistics.getCarrier(), mcpLogistics.getCarrier());
        assertEquals(directLogistics.getStatus(), mcpLogistics.getStatus());
        assertEquals(directLogistics.getLatestCheckpoint(), mcpLogistics.getLatestCheckpoint());

        McpSchema.CallToolResult inventoryRes = handler10001.callTool(
                OrderQueryTools.TOOL_QUERY_INVENTORY, Map.of("skuId", mcpOrder.getSkuId()));
        assertFalse(Boolean.TRUE.equals(inventoryRes.isError()));
        InventoryDto mcpInventory = MAPPER.readValue(textOf(inventoryRes), InventoryDto.class);
        assertEquals(directInventory.getAvailableStock(), mcpInventory.getAvailableStock());
        assertEquals(directInventory.getWarehouse(), mcpInventory.getWarehouse());

        assertEquals(1, sharedRuntime.localServices.getOrderCallCount());
        assertEquals(1, sharedRuntime.localServices.getLogisticsCallCount());
        assertEquals(1, sharedRuntime.localServices.getInventoryCallCount());

        var audits = sharedRuntime.guardrail.getAuditRecords();
        assertEquals(auditStart + 3, audits.size());
        assertEquals(sharedRuntime.localServices.getLastOrderRequestId(), audits.get(auditStart).requestId());
        assertEquals(sharedRuntime.localServices.getLastLogisticsRequestId(), audits.get(auditStart + 1).requestId());
        assertEquals(sharedRuntime.localServices.getLastInventoryRequestId(), audits.get(auditStart + 2).requestId());

        String errText = stderr.toString(StandardCharsets.UTF_8);
        assertTrue(errText.contains("counts=0/0/0"), errText);
        assertTrue(errText.contains("counts=1/1/1"), errText);
        assertTrue(errText.contains(sharedRuntime.localServices.getLastOrderRequestId()), errText);
        assertFalse(errText.contains("SKU-BOOK-01"), "stderr must not leak order details");
        assertFalse(errText.contains("TRK-9001"), "stderr must not leak order details");
        assertFalse(errText.contains("user-1001"), "stderr must not leak raw principal");

        // 2. Unshipped order 10002 (independent task)
        sharedRuntime.localServices.resetCounters();
        var handler10002 = defaultHandler(sharedRuntime, "10002");
        assertFalse(Boolean.TRUE.equals(handler10002.callTool(
                OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "10002")).isError()));
        assertError(handler10002.callTool(OrderQueryTools.TOOL_QUERY_LOGISTICS, Map.of("trackingNo", "TRK-9001")),
                "ORDER_UNSHIPPED");
        McpSchema.CallToolResult inv2 = handler10002.callTool(
                OrderQueryTools.TOOL_QUERY_INVENTORY, Map.of("skuId", "SKU-BOOK-02"));
        assertFalse(Boolean.TRUE.equals(inv2.isError()));
        assertEquals(15, MAPPER.readValue(textOf(inv2), InventoryDto.class).getAvailableStock());

        assertEquals(1, sharedRuntime.localServices.getOrderCallCount());
        assertEquals(0, sharedRuntime.localServices.getLogisticsCallCount());
        assertEquals(1, sharedRuntime.localServices.getInventoryCallCount());
    }

    @Test
    void outOfOrderNumericExtraAndForgedIdentityShouldBeRejectedWithZeroRpc() {
        int auditStart = sharedRuntime.guardrail.getAuditRecords().size();

        var h1 = defaultHandler(sharedRuntime, "10001");
        assertError(h1.callTool(OrderQueryTools.TOOL_QUERY_LOGISTICS, Map.of("trackingNo", "TRK-9001")),
                "OUT_OF_ORDER_TOOL_CALL");
        assertError(h1.callTool(OrderQueryTools.TOOL_QUERY_INVENTORY, Map.of("skuId", "SKU-BOOK-01")),
                "OUT_OF_ORDER_TOOL_CALL");

        var h2 = defaultHandler(sharedRuntime, "10001");
        assertError(h2.callTool(OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", 10001)),
                "INVALID_ARGUMENT");
        assertError(h2.callTool(OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "10001")),
                "DUPLICATE_TOOL_CALL");

        var h3 = defaultHandler(sharedRuntime, "10001");
        assertError(h3.callTool(OrderQueryTools.TOOL_QUERY_ORDER,
                Map.of("orderId", "10001", "extra", "value")), "INVALID_ARGUMENT");

        var h4 = defaultHandler(sharedRuntime, "10001");
        assertError(h4.callTool(OrderQueryTools.TOOL_QUERY_ORDER,
                Map.of("orderId", "10001", "userId", "user-2002")), "FORBIDDEN_IDENTITY_PARAM");

        assertEquals(0, sharedRuntime.localServices.getOrderCallCount());
        assertEquals(0, sharedRuntime.localServices.getLogisticsCallCount());
        assertEquals(0, sharedRuntime.localServices.getInventoryCallCount());
        var newAudits = sharedRuntime.guardrail.getAuditRecords().subList(
                auditStart, sharedRuntime.guardrail.getAuditRecords().size());
        assertEquals(6, newAudits.size());
        assertTrue(newAudits.stream().allMatch(a -> "none".equals(a.requestId()) && "REJECTED".equals(a.outcome())));
    }

    @Test
    void wrongOrderShouldTerminateTaskAndCrossUserOrExpiredSessionShouldBeDenied() {
        // Wrong order of same user: target 10001, request 10002 -> retry 10001 still rejected, 0 RPC
        var mismatchHandler = defaultHandler(sharedRuntime, "10001");
        assertError(mismatchHandler.callTool(OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "10002")),
                "ARGUMENT_MISMATCH");
        assertError(mismatchHandler.callTool(OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "10001")),
                "ARGUMENT_MISMATCH");
        assertError(mismatchHandler.callTool(OrderQueryTools.TOOL_QUERY_INVENTORY, Map.of("skuId", "SKU-BOOK-01")),
                "ARGUMENT_MISMATCH");
        assertEquals(0, sharedRuntime.localServices.getOrderCallCount());
        assertEquals(0, sharedRuntime.localServices.getLogisticsCallCount());
        assertEquals(0, sharedRuntime.localServices.getInventoryCallCount());

        // Cross-user target 20001: rejected by order RPC service
        var crossUserHandler = defaultHandler(sharedRuntime, "20001");
        McpSchema.CallToolResult denied = crossUserHandler.callTool(
                OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "20001"));
        assertError(denied, "PERMISSION_DENIED");
        assertEquals(1, sharedRuntime.localServices.getOrderCallCount());
        assertEquals(0, sharedRuntime.localServices.getLogisticsCallCount());
        assertEquals(0, sharedRuntime.localServices.getInventoryCallCount());
        String text = textOf(denied);
        assertFalse(text.contains("SKU-SECRET-99"));
        assertFalse(text.contains("TRK-OTHER-99"));
        assertFalse(text.contains("user-2002"));

        // Expired credential rejected before business method
        try (var expiredRuntime = OrderAssistantDemoMain.LocalDemoRuntime.start(
                new DemoSessions(Duration.ZERO), 20, 60_000L)) {
            var handler = defaultHandler(expiredRuntime, "10001");
            assertError(handler.callTool(OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "10001")),
                    "UNAUTHENTICATED");
            assertEquals(0, expiredRuntime.localServices.getOrderCallCount());
            assertEquals(0, expiredRuntime.localServices.getLogisticsCallCount());
            assertEquals(0, expiredRuntime.localServices.getInventoryCallCount());
        }
    }

    @Test
    void downstreamMismatchDuplicateAndConcurrentSameQueryShouldDispatchAtMostOnce() throws Exception {
        var handler = defaultHandler(sharedRuntime, "10001");
        assertFalse(Boolean.TRUE.equals(handler.callTool(
                OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "10001")).isError()));

        assertError(handler.callTool(OrderQueryTools.TOOL_QUERY_LOGISTICS, Map.of("trackingNo", "TRK-OTHER-99")),
                "ARGUMENT_MISMATCH");
        assertError(handler.callTool(OrderQueryTools.TOOL_QUERY_INVENTORY, Map.of("skuId", "SKU-BOOK-02")),
                "ARGUMENT_MISMATCH");
        assertEquals(0, sharedRuntime.localServices.getLogisticsCallCount());
        assertEquals(0, sharedRuntime.localServices.getInventoryCallCount());

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        sharedRuntime.localServices.setHooks(() -> {
            entered.countDown();
            awaitQuietly(release, 5);
        }, null);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<McpSchema.CallToolResult> f1 = pool.submit(() ->
                    handler.callTool(OrderQueryTools.TOOL_QUERY_LOGISTICS, Map.of("trackingNo", "TRK-9001")));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Future<McpSchema.CallToolResult> f2 = pool.submit(() ->
                    handler.callTool(OrderQueryTools.TOOL_QUERY_LOGISTICS, Map.of("trackingNo", "TRK-9001")));
            Thread.sleep(50);
            release.countDown();

            McpSchema.CallToolResult r1 = f1.get(5, TimeUnit.SECONDS);
            McpSchema.CallToolResult r2 = f2.get(5, TimeUnit.SECONDS);
            assertEquals(1, sharedRuntime.localServices.getLogisticsCallCount());
            assertFalse(Boolean.TRUE.equals(r1.isError()));
            assertError(r2, "DUPLICATE_TOOL_CALL");
        } finally {
            release.countDown();
            sharedRuntime.localServices.clearHooks();
            pool.shutdownNow();
        }

        assertError(handler.callTool(OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "10001")),
                "DUPLICATE_TOOL_CALL");
        assertFalse(Boolean.TRUE.equals(handler.callTool(
                OrderQueryTools.TOOL_QUERY_INVENTORY, Map.of("skuId", "SKU-BOOK-01")).isError()));
        assertError(handler.callTool(OrderQueryTools.TOOL_QUERY_INVENTORY, Map.of("skuId", "SKU-BOOK-01")),
                "DUPLICATE_TOOL_CALL");
        assertEquals(1, sharedRuntime.localServices.getOrderCallCount());
        assertEquals(1, sharedRuntime.localServices.getLogisticsCallCount());
        assertEquals(1, sharedRuntime.localServices.getInventoryCallCount());
    }

    @Test
    void budgetRateLimitTaskDeadlineAndSlowLogisticsLateResponseShouldBeEnforced() throws Exception {
        // 1. Small per-task budget (must not reset across tool calls)
        var budgetHandler = new OrderMcpServerMain.OrderMcpHandler(
                sharedRuntime, "10001", () -> new ReadOnlyToolGuardrail.TaskBudget(1),
                3000L, discardPrintStream());
        assertFalse(Boolean.TRUE.equals(budgetHandler.callTool(
                OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "10001")).isError()));
        assertError(budgetHandler.callTool(OrderQueryTools.TOOL_QUERY_INVENTORY, Map.of("skuId", "SKU-BOOK-01")),
                "BUDGET_EXHAUSTED");
        assertEquals(1, sharedRuntime.localServices.getOrderCallCount());
        assertEquals(0, sharedRuntime.localServices.getInventoryCallCount());

        // 2. Short task deadline -> subsequent call explicitly rejected with DEADLINE_EXCEEDED
        sharedRuntime.localServices.resetCounters();
        var deadlineHandler = new OrderMcpServerMain.OrderMcpHandler(
                sharedRuntime, "10001", () -> new ReadOnlyToolGuardrail.TaskBudget(5, Duration.ofMillis(120)),
                3000L, discardPrintStream());
        assertFalse(Boolean.TRUE.equals(deadlineHandler.callTool(
                OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "10001")).isError()));
        Thread.sleep(160);
        assertError(deadlineHandler.callTool(OrderQueryTools.TOOL_QUERY_INVENTORY, Map.of("skuId", "SKU-BOOK-01")),
                "DEADLINE_EXCEEDED");
        assertEquals(0, sharedRuntime.localServices.getInventoryCallCount());
        var lastAudit = sharedRuntime.guardrail.getAuditRecords().getLast();
        assertEquals("DEADLINE_EXCEEDED", lastAudit.reason());
        assertEquals("none", lastAudit.requestId());

        // 3. Slow logistics branch timeout leaves task alive for inventory; late response does not overwrite result
        sharedRuntime.localServices.resetCounters();
        CountDownLatch logisticsEntered = new CountDownLatch(1);
        CountDownLatch releaseLogistics = new CountDownLatch(1);
        CountDownLatch logisticsFinished = new CountDownLatch(1);
        sharedRuntime.localServices.setHooks(() -> {
            logisticsEntered.countDown();
            awaitQuietly(releaseLogistics, 5);
            logisticsFinished.countDown();
        }, null);
        var slowHandler = new OrderMcpServerMain.OrderMcpHandler(
                sharedRuntime, "10001", () -> new ReadOnlyToolGuardrail.TaskBudget(5, Duration.ofSeconds(10)),
                200L, discardPrintStream());
        try {
            assertFalse(Boolean.TRUE.equals(slowHandler.callTool(
                    OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "10001")).isError()));
            McpSchema.CallToolResult slowLogistics = slowHandler.callTool(
                    OrderQueryTools.TOOL_QUERY_LOGISTICS, Map.of("trackingNo", "TRK-9001"));
            assertError(slowLogistics, "DEADLINE_EXCEEDED");
            assertTrue(logisticsEntered.await(5, TimeUnit.SECONDS));

            McpSchema.CallToolResult inventory = slowHandler.callTool(
                    OrderQueryTools.TOOL_QUERY_INVENTORY, Map.of("skuId", "SKU-BOOK-01"));
            assertFalse(Boolean.TRUE.equals(inventory.isError()));
            assertEquals(42, MAPPER.readValue(textOf(inventory), InventoryDto.class).getAvailableStock());

            releaseLogistics.countDown();
            assertTrue(logisticsFinished.await(5, TimeUnit.SECONDS));
            assertEquals("DEADLINE_EXCEEDED", errorCodeOf(slowLogistics));
            assertError(slowHandler.callTool(OrderQueryTools.TOOL_QUERY_LOGISTICS, Map.of("trackingNo", "TRK-9001")),
                    "DUPLICATE_TOOL_CALL");
            assertEquals(1, sharedRuntime.localServices.getLogisticsCallCount());
        } finally {
            releaseLogistics.countDown();
            sharedRuntime.localServices.clearHooks();
        }

        // 4. Low rate limit (dedicated runtime with maxCallsPerWindow=1)
        try (var rateLimitedRuntime = OrderAssistantDemoMain.LocalDemoRuntime.start(
                new DemoSessions(), 1, 60_000L)) {
            var handler = defaultHandler(rateLimitedRuntime, "10001");
            assertFalse(Boolean.TRUE.equals(handler.callTool(
                    OrderQueryTools.TOOL_QUERY_ORDER, Map.of("orderId", "10001")).isError()));
            assertError(handler.callTool(OrderQueryTools.TOOL_QUERY_INVENTORY, Map.of("skuId", "SKU-BOOK-01")),
                    "RATE_LIMITED");
            assertEquals(1, rateLimitedRuntime.localServices.getOrderCallCount());
            assertEquals(0, rateLimitedRuntime.localServices.getInventoryCallCount());
        }
    }

    private static OrderMcpServerMain.OrderMcpHandler defaultHandler(
            OrderAssistantDemoMain.LocalDemoRuntime runtime, String targetOrderId) {
        return new OrderMcpServerMain.OrderMcpHandler(
                runtime,
                targetOrderId,
                () -> new ReadOnlyToolGuardrail.TaskBudget(OrderMcpServerMain.DEFAULT_MAX_TOOL_CALLS),
                OrderMcpServerMain.DEFAULT_BRANCH_TIMEOUT_MILLIS,
                discardPrintStream());
    }

    private static PrintStream discardPrintStream() {
        return new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    }

    private static String textOf(McpSchema.CallToolResult result) {
        assertFalse(result.content().isEmpty());
        return ((McpSchema.TextContent) result.content().getFirst()).text();
    }

    private static String errorCodeOf(McpSchema.CallToolResult result) {
        JsonNode node = MAPPER.readTree(textOf(result));
        return node.path("error").asString("");
    }

    private static void assertError(McpSchema.CallToolResult result, String expectedCode) {
        assertTrue(Boolean.TRUE.equals(result.isError()), () -> "Expected isError=true, got: " + result);
        assertEquals(expectedCode, errorCodeOf(result), () -> "Unexpected error payload: " + textOf(result));
    }

    private static void awaitQuietly(CountDownLatch latch, long seconds) {
        try {
            latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
