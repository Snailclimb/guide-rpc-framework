package github.javaguide.ai.order;

import github.javaguide.ai.OrderAssistantDemoMain;
import github.javaguide.ai.order.api.AsyncInventoryService;
import github.javaguide.ai.order.api.AsyncLogisticsService;
import github.javaguide.ai.order.api.InventoryDto;
import github.javaguide.ai.order.api.InventoryService;
import github.javaguide.ai.order.api.LogisticsDto;
import github.javaguide.ai.order.api.LogisticsService;
import github.javaguide.ai.order.api.OrderDto;
import github.javaguide.ai.order.api.OrderService;
import github.javaguide.ai.order.orchestrator.OrderQueryOrchestrator;
import github.javaguide.ai.order.orchestrator.ScriptedOrderChatModel;
import github.javaguide.ai.order.server.LocalOrderServices;
import github.javaguide.ai.order.tool.AuditingRpcTransport;
import github.javaguide.ai.order.tool.OrderQueryTools;
import github.javaguide.ai.order.tool.ReadOnlyToolGuardrail;
import github.javaguide.ai.order.tool.RpcToolRegistrar;
import github.javaguide.config.RpcClientConfig;
import github.javaguide.config.RpcServerExecutorConfig;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.exception.RpcRemoteException;
import github.javaguide.provider.impl.DefaultServiceProvider;
import github.javaguide.proxy.RpcClientProxy;
import github.javaguide.remoting.transport.netty.client.NettyRpcClient;
import github.javaguide.remoting.transport.netty.server.NettyRpcServer;
import io.netty.channel.Channel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Full Review Point B automated acceptance test suite covering 02 -> 07A -> 06,
 * workflow invariants, strict JSON parsing, audit-to-RpcContext correlation, and Chinese summaries.
 */
class OrderAssistantPhase2Test {

    private LocalOrderServices localServices;
    private NettyRpcServer server;
    private NettyRpcClient client;
    private InetSocketAddress boundAddress;
    private AuditingRpcTransport auditingTransport;
    private RpcClientProxy clientProxy;
    private OrderService directOrderService;
    private LogisticsService directLogisticsService;
    private InventoryService directInventoryService;
    private AsyncLogisticsService asyncLogisticsService;
    private AsyncInventoryService asyncInventoryService;
    private Map<String, ToolCallback> registeredTools;

    @BeforeEach
    void setUp() {
        localServices = new LocalOrderServices();
        server = new NettyRpcServer(
                new DefaultServiceProvider(), RpcServerExecutorConfig.of(4, 4, 32));
        localServices.registerAll(server);
        boundAddress = server.startLocal("127.0.0.1", 0, localServices.sessions::authenticate);

        Properties props = new Properties();
        props.setProperty("rpc.request.timeout-millis", "5000");
        client = new NettyRpcClient(RpcClientConfig.from(props), req -> boundAddress);

        auditingTransport = new AuditingRpcTransport(localServices.sessions.first.bind(client));
        clientProxy = new RpcClientProxy(
                auditingTransport, RpcServiceConfig.builder().group("").version("").build());

        directOrderService = clientProxy.getProxy(OrderService.class);
        directLogisticsService = clientProxy.getProxy(LogisticsService.class);
        directInventoryService = clientProxy.getProxy(InventoryService.class);
        asyncLogisticsService = clientProxy.getAsyncProxy(AsyncLogisticsService.class, LogisticsService.class);
        asyncInventoryService = clientProxy.getAsyncProxy(AsyncInventoryService.class, InventoryService.class);

        registeredTools = OrderAssistantDemoMain.registerOrderAssistantTools(
                clientProxy, RpcToolRegistrar.ORDER_ASSISTANT_BINDINGS.values());
    }

    @AfterEach
    void tearDown() {
        localServices.clearHooks();
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    void allThreeRealToolCallbacksShouldMatchDirectRpcAndServerRpcContextRequestId() {
        OrderDto directOrder = directOrderService.queryOrder("10001");
        LogisticsDto directLogistics = directLogisticsService.queryLogistics("TRK-9001");
        InventoryDto directInventory = directInventoryService.queryInventory("SKU-BOOK-01");
        localServices.resetCounters();

        ReadOnlyToolGuardrail guardrail = defaultGuardrail(10, 60_000L);
        ReadOnlyToolGuardrail.TaskBudget budget = new ReadOnlyToolGuardrail.TaskBudget(5);

        ReadOnlyToolGuardrail.ToolOutcome orderOut = guardrail.invokeSync(
                "task-02", budget, OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}");
        assertTrue(orderOut.success());
        assertEquals(localServices.getLastOrderRequestId(), orderOut.requestId());
        assertTrue(orderOut.jsonPayload().contains("\"orderId\":\"" + directOrder.getOrderId() + "\""));
        assertTrue(orderOut.jsonPayload().contains("\"skuId\":\"" + directOrder.getSkuId() + "\""));
        assertTrue(orderOut.jsonPayload().contains("\"trackingNo\":\"" + directOrder.getTrackingNo() + "\""));

        ReadOnlyToolGuardrail.ToolOutcome logisticsOut = guardrail.invokeSync(
                "task-02", budget, OrderQueryTools.TOOL_QUERY_LOGISTICS, "{\"trackingNo\":\"TRK-9001\"}");
        assertTrue(logisticsOut.success());
        assertEquals(localServices.getLastLogisticsRequestId(), logisticsOut.requestId());
        assertTrue(logisticsOut.jsonPayload().contains("\"carrier\":\"" + directLogistics.getCarrier() + "\""));
        assertTrue(logisticsOut.jsonPayload().contains("\"status\":\"" + directLogistics.getStatus() + "\""));

        ReadOnlyToolGuardrail.ToolOutcome inventoryOut = guardrail.invokeSync(
                "task-02", budget, OrderQueryTools.TOOL_QUERY_INVENTORY, "{\"skuId\":\"SKU-BOOK-01\"}");
        assertTrue(inventoryOut.success());
        assertEquals(localServices.getLastInventoryRequestId(), inventoryOut.requestId());
        assertTrue(inventoryOut.jsonPayload().contains("\"availableStock\":" + directInventory.getAvailableStock()));
        assertTrue(inventoryOut.jsonPayload().contains("\"warehouse\":\"" + directInventory.getWarehouse() + "\""));

        List<ReadOnlyToolGuardrail.AuditRecord> audits = guardrail.getAuditRecords();
        assertEquals(3, audits.size());
        assertEquals(localServices.getLastOrderRequestId(), audits.get(0).requestId());
        assertEquals(localServices.getLastLogisticsRequestId(), audits.get(1).requestId());
        assertEquals(localServices.getLastInventoryRequestId(), audits.get(2).requestId());
        assertEquals(3, Set.of(
                audits.get(0).requestId(), audits.get(1).requestId(), audits.get(2).requestId()).size());
    }

    @Test
    void orderAssistantEntryRejectsMissingDuplicateOrSubstitutedBindingsAndAsyncRequiresRegistration() {
        var defaultOrder = RpcToolRegistrar.ORDER_ASSISTANT_BINDINGS.get(OrderQueryTools.TOOL_QUERY_ORDER);
        var defaultLogistics = RpcToolRegistrar.ORDER_ASSISTANT_BINDINGS.get(OrderQueryTools.TOOL_QUERY_LOGISTICS);
        var defaultInventory = RpcToolRegistrar.ORDER_ASSISTANT_BINDINGS.get(OrderQueryTools.TOOL_QUERY_INVENTORY);

        List<RpcToolRegistrar.ToolBinding> missingInventory = List.of(defaultOrder, defaultLogistics);
        assertThrows(IllegalArgumentException.class, () ->
                OrderAssistantDemoMain.registerOrderAssistantTools(clientProxy, missingInventory));

        List<RpcToolRegistrar.ToolBinding> duplicateWithMissing = List.of(
                defaultOrder, defaultOrder, defaultLogistics);
        assertThrows(IllegalArgumentException.class, () ->
                OrderAssistantDemoMain.registerOrderAssistantTools(clientProxy, duplicateWithMissing));

        // Same tool name, same parameter name, same DTO return type, but different interface/method.
        var shadowOrderBinding = new RpcToolRegistrar.ToolBinding(
                OrderQueryTools.TOOL_QUERY_ORDER,
                ShadowOrderService.class, "anotherQuery", "orderId", OrderDto.class);
        List<RpcToolRegistrar.ToolBinding> substitutedOrder = List.of(
                shadowOrderBinding, defaultLogistics, defaultInventory);
        assertThrows(IllegalArgumentException.class, () ->
                OrderAssistantDemoMain.registerOrderAssistantTools(clientProxy, substitutedOrder));

        assertEquals(0, localServices.getOrderCallCount());
        assertEquals(0, localServices.getLogisticsCallCount());
        assertEquals(0, localServices.getInventoryCallCount());

        Map<String, ToolCallback> orderOnly = RpcToolRegistrar.register(
                clientProxy, List.of(defaultOrder));
        ReadOnlyToolGuardrail orderOnlyGuardrail = new ReadOnlyToolGuardrail(
                orderOnly,
                asyncLogisticsService,
                asyncInventoryService,
                auditingTransport,
                localServices.sessions.first.principal(),
                10,
                60_000L);
        var budget = new ReadOnlyToolGuardrail.TaskBudget(5);
        ReadOnlyToolGuardrail.ToolOutcome rejected = orderOnlyGuardrail.invokeAsyncDownstream(
                "task-order-only", budget, OrderQueryTools.TOOL_QUERY_LOGISTICS,
                "{\"trackingNo\":\"TRK-9001\"}", 1000L).join();
        assertFalse(rejected.success());
        assertEquals("UNAUTHORIZED_TOOL", rejected.code());
        assertEquals("none", rejected.requestId());
        assertEquals(0, localServices.getLogisticsCallCount());
    }

    public interface ShadowOrderService {
        @Tool(name = OrderQueryTools.TOOL_QUERY_ORDER, description = "Shadow order query")
        OrderDto anotherQuery(@ToolParam(required = true, description = "Order identifier") String orderId);
    }

    @Test
    void normalOrder10001ShouldSupportChinesePromptOverlapOnSameChannelAndProduceChineseSummary() {
        Channel initialChannel = client.getChannel(boundAddress);
        String channelId = initialChannel.id().asShortText();

        CountDownLatch bothEnteredServer = new CountDownLatch(2);
        AtomicBoolean overlapped = new AtomicBoolean(false);
        localServices.setHooks(
                () -> {
                    bothEnteredServer.countDown();
                    overlapped.compareAndSet(false, awaitQuietly(bothEnteredServer, 5));
                },
                () -> {
                    bothEnteredServer.countDown();
                    overlapped.compareAndSet(false, awaitQuietly(bothEnteredServer, 5));
                });

        ReadOnlyToolGuardrail guardrail = defaultGuardrail(10, 60_000L);
        OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(guardrail, 3000L);

        OrderQueryOrchestrator.OrderAggregationResult result = orchestrator.execute(
                "task-10001", "订单 10001 发货了吗？还有库存吗？",
                new ScriptedOrderChatModel(), new ReadOnlyToolGuardrail.TaskBudget(5));

        assertTrue(overlapped.get(),
                "Logistics and inventory queries must truly overlap concurrently on the server");
        assertEquals(channelId, client.getChannel(boundAddress).id().asShortText(),
                "All RPC calls must share the same single Netty Channel");

        assertEquals(1, localServices.getOrderCallCount());
        assertEquals(1, localServices.getLogisticsCallCount());
        assertEquals(1, localServices.getInventoryCallCount());

        assertTrue(result.missing().isEmpty());
        assertTrue(result.errors().isEmpty());
        assertEquals(OrderQueryOrchestrator.LOGISTICS_STATE_AVAILABLE, result.data().get("logisticsState"));

        OrderDto order = (OrderDto) result.data().get("order");
        LogisticsDto logistics = (LogisticsDto) result.data().get("logistics");
        InventoryDto inventory = (InventoryDto) result.data().get("inventory");
        assertEquals("10001", order.getOrderId());
        assertEquals("TRK-9001", logistics.getTrackingNo());
        assertEquals("SKU-BOOK-01", inventory.getSkuId());
        assertEquals(42, inventory.getAvailableStock());

        assertTrue(result.finalSummary().contains("10001"), result.finalSummary());
        assertTrue(result.finalSummary().contains("TRK-9001"), result.finalSummary());
        assertTrue(result.finalSummary().contains("42"), result.finalSummary());

        List<ReadOnlyToolGuardrail.AuditRecord> audits = guardrail.getAuditRecords();
        assertEquals(3, audits.size());
        for (ReadOnlyToolGuardrail.AuditRecord audit : audits) {
            assertEquals("task-10001", audit.taskId());
            assertEquals("u***1", audit.maskedPrincipal());
            assertEquals("OK", audit.outcome());
            assertNotNull(audit.requestId());
            assertNotEquals("none", audit.requestId());
        }
    }

    @Test
    void onlyAnExplicitSingleOrderCanReachTheModel() {
        var guardrail = defaultGuardrail(10, 60_000L);
        var runner = new OrderQueryOrchestrator(guardrail, 2000L);
        ChatModel neverCall = prompt -> { throw new AssertionError("No model call before clarification"); };
        var budget = new ReadOnlyToolGuardrail.TaskBudget(5);
        for (String input : new String[]{null, " ", "有库存吗？", "2026-12-22", "SKU-10001", "TRK-10001",
                "买了 10001 件", "订单 10001/10002", "订单 10001;DROP", "订单 100010", "订单 10001A"}) {
            var result = runner.execute("missing", input, neverCall, budget);
            assertEquals("ORDER_ID_MISSING", result.errors().getFirst().code(), input);
            assertTrue(result.finalSummary().contains("请提供"));
        }
        for (String input : List.of("订单 10001 和订单 10002", "订单10001、10002", "订单 10001 和 10002")) {
            var result = runner.execute("ambiguous", input, neverCall, budget);
            assertEquals("ORDER_ID_AMBIGUOUS", result.errors().getFirst().code(), input);
            assertTrue(result.finalSummary().contains("一笔"));
        }
        assertEquals(5, budget.remaining());
        assertEquals(0, localServices.getOrderCallCount());
        assertEquals(0, localServices.getLogisticsCallCount());
        assertEquals(0, localServices.getInventoryCallCount());
        assertTrue(guardrail.getAuditRecords().stream().allMatch(a -> a.requestId().equals("none")));

        for (String input : List.of("10002", "订单号：10002发货了吗？", "query order: 10002",
                "订单 10002 和订单 10002", "2026-12-22 下单，订单编号 10002，买了 2 件，运单 TRK-10001")) {
            var result = runner.execute("single", input, new ScriptedOrderChatModel(),
                    new ReadOnlyToolGuardrail.TaskBudget(5));
            assertTrue(result.errors().isEmpty(), () -> input + result.errors());
            assertTrue(result.finalSummary().contains("10002"));
        }
        assertEquals(5, localServices.getOrderCallCount());
    }

    @Test
    void wrongOrderOfSameUserStopsBeforeAnyRpcOrRetry() {
        var guardrail = defaultGuardrail(10, 60_000L);
        var runner = new OrderQueryOrchestrator(guardrail, 2000L);
        var turns = new AtomicLong();
        ChatModel model = prompt -> {
            if (turns.incrementAndGet() > 1) {
                return textResponse("wrong order");
            }
            return toolResponse(List.of(
                    new AssistantMessage.ToolCall("wrong", "function", "query_order", "{\"orderId\":\"10002\"}"),
                    new AssistantMessage.ToolCall("retry", "function", "query_order", "{\"orderId\":\"10001\"}")));
        };
        var budget = new ReadOnlyToolGuardrail.TaskBudget(5);
        var result = runner.execute("same-owner", "订单 10001 发货了吗？", model, budget);
        assertEquals(0, localServices.getOrderCallCount());
        assertEquals(0, localServices.getLogisticsCallCount());
        assertEquals(0, localServices.getInventoryCallCount());
        assertEquals(1, turns.get());
        assertEquals(5, budget.remaining());
        assertEquals(1, guardrail.getAuditRecords().size());
        assertTrue(result.finalSummary().contains("不一致"));
        assertTrue(result.data().isEmpty());
        assertEquals("ARGUMENT_MISMATCH", result.errors().getFirst().code());
        assertFalse(result.finalSummary().contains("10002"));
        var audit = guardrail.getAuditRecords().getFirst();
        assertEquals("ARGUMENT_MISMATCH", audit.reason());
        assertEquals("none", audit.requestId());
        assertFalse(audit.toString().contains("10002"));
    }

    @Test
    void nonExistentAndCrossUserOrdersShouldFailWithZeroDownstreamCallsAndNoOtherUserData() {
        ReadOnlyToolGuardrail guardrail = defaultGuardrail(10, 60_000L);
        OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(guardrail, 2000L);

        OrderQueryOrchestrator.OrderAggregationResult missingOrder = orchestrator.execute(
                "task-not-found", "订单 99999 发货了吗？",
                new ScriptedOrderChatModel(), new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals(1, localServices.getOrderCallCount());
        assertEquals(0, localServices.getLogisticsCallCount());
        assertEquals(0, localServices.getInventoryCallCount());
        assertTrue(missingOrder.data().isEmpty());
        assertEquals(RpcStatusCode.NOT_FOUND.name(), missingOrder.errors().get(0).code());
        assertTrue(missingOrder.finalSummary().contains("NOT_FOUND"), missingOrder.finalSummary());

        localServices.resetCounters();
        OrderQueryOrchestrator.OrderAggregationResult crossUser = orchestrator.execute(
                "task-cross-user", "订单 20001 发货了吗？",
                new ScriptedOrderChatModel(), new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals(1, localServices.getOrderCallCount());
        assertEquals(0, localServices.getLogisticsCallCount());
        assertEquals(0, localServices.getInventoryCallCount());
        assertTrue(crossUser.data().isEmpty());
        assertEquals(RpcStatusCode.PERMISSION_DENIED.name(), crossUser.errors().get(0).code());
        assertTrue(crossUser.finalSummary().contains("PERMISSION_DENIED"), crossUser.finalSummary());
        var denial = guardrail.getAuditRecords().getLast();
        assertEquals(localServices.getLastOrderRequestId(), denial.requestId());
        assertEquals("PERMISSION_DENIED", denial.reason());
        String serialized = crossUser.toString() + guardrail.getAuditRecords();
        assertFalse(serialized.contains("SKU-SECRET-99"));
        assertFalse(serialized.contains("TRK-OTHER-99"));
        assertFalse(serialized.contains("user-2002"));
    }

    @Test
    void unshippedOrder10002ShouldSkipLogisticsAndStateUnshippedInSummary() {
        ReadOnlyToolGuardrail guardrail = defaultGuardrail(10, 60_000L);
        OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(guardrail, 2000L);

        OrderQueryOrchestrator.OrderAggregationResult result = orchestrator.execute(
                "task-unshipped", "订单 10002 发货了吗？还有库存吗？",
                new ScriptedOrderChatModel(), new ReadOnlyToolGuardrail.TaskBudget(5));

        assertEquals(1, localServices.getOrderCallCount());
        assertEquals(0, localServices.getLogisticsCallCount());
        assertEquals(1, localServices.getInventoryCallCount());
        assertTrue(result.missing().isEmpty());
        assertTrue(result.errors().isEmpty());
        assertEquals(OrderQueryOrchestrator.LOGISTICS_STATE_UNSHIPPED, result.data().get("logisticsState"));
        assertNotNull(result.data().get("order"));
        assertNotNull(result.data().get("inventory"));
        assertFalse(result.data().containsKey("logistics"));
        assertTrue(result.finalSummary().contains("尚未发货"), result.finalSummary());
        assertTrue(result.finalSummary().contains("15"), result.finalSummary());
    }

    @Test
    void logisticsTimeoutShouldPreserveOrderAndInventoryReportUnknownInSummaryAndIgnoreLateResult()
            throws Exception {
        CountDownLatch logisticsEntered = new CountDownLatch(1);
        CountDownLatch releaseLogistics = new CountDownLatch(1);
        CountDownLatch logisticsFinished = new CountDownLatch(1);

        localServices.setHooks(() -> {
            logisticsEntered.countDown();
            awaitQuietly(releaseLogistics, 5);
            logisticsFinished.countDown();
        }, null);

        ReadOnlyToolGuardrail guardrail = defaultGuardrail(10, 60_000L);
        OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(guardrail, 200L);

        OrderQueryOrchestrator.OrderAggregationResult result;
        try {
            ScriptedOrderChatModel script = new ScriptedOrderChatModel();
            ChatModel wrongSummary = prompt -> {
                ChatResponse reply = script.call(prompt);
                return reply.getResult().getOutput().hasToolCalls()
                        ? reply : textResponse("订单尚未发货，库存 24 件。");
            };
            result = orchestrator.execute(
                    "task-timeout", "订单 10001 发货了吗？还有库存吗？",
                    wrongSummary, new ReadOnlyToolGuardrail.TaskBudget(5));
            assertTrue(result.finalSummary().contains("已发货"));
            assertFalse(result.toString().contains("尚未发货"));

            assertTrue(logisticsEntered.await(5, TimeUnit.SECONDS));
            assertNotNull(result.data().get("order"));
            assertNotNull(result.data().get("inventory"));
            assertFalse(result.data().containsKey("logistics"));
            assertEquals(OrderQueryOrchestrator.LOGISTICS_STATE_UNKNOWN, result.data().get("logisticsState"));
            assertEquals(List.of("logistics"), result.missing());
            assertEquals(1, result.errors().size());
            assertEquals(OrderQueryTools.TOOL_QUERY_LOGISTICS, result.errors().get(0).toolName());
            assertEquals(RpcStatusCode.DEADLINE_EXCEEDED.name(), result.errors().get(0).code());
            assertTrue(result.finalSummary().contains("物流状态未知"), result.finalSummary());
            assertTrue(result.finalSummary().contains("42"), result.finalSummary());

            // Release late server response and verify returned snapshot is untouched.
            releaseLogistics.countDown();
            assertTrue(logisticsFinished.await(5, TimeUnit.SECONDS));
            assertFalse(result.data().containsKey("logistics"));
            assertEquals(OrderQueryOrchestrator.LOGISTICS_STATE_UNKNOWN, result.data().get("logisticsState"));
            assertEquals(List.of("logistics"), result.missing());
        } finally {
            releaseLogistics.countDown();
        }
    }

    @Test
    void orchestratorShouldRejectOutOfOrderSameTurnUnshippedMismatchedAndDuplicateModelCalls() {
        ReadOnlyToolGuardrail guardrail = defaultGuardrail(20, 60_000L);
        OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(guardrail, 2000L);

        // 1. Out-of-order: query_logistics before query_order
        OrderQueryOrchestrator.OrderAggregationResult beforeOrder = orchestrator.execute(
                "task-ooo-1", "订单 10001",
                ScriptedOrderChatModel.singleCustomToolCall(
                        OrderQueryTools.TOOL_QUERY_LOGISTICS, "{\"trackingNo\":\"TRK-9001\"}"),
                new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals("OUT_OF_ORDER_TOOL_CALL", beforeOrder.errors().get(0).code());
        assertEquals(0, localServices.getLogisticsCallCount());

        // 2. Same turn: query_order + query_logistics together -> logistics rejected with 0 calls
        ChatModel sameTurnMisbehavingModel = prompt -> {
            boolean hasToolResp = prompt.getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance);
            if (!hasToolResp) {
                return toolResponse(List.of(
                        new AssistantMessage.ToolCall("c1", "function",
                                OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}"),
                        new AssistantMessage.ToolCall("c2", "function",
                                OrderQueryTools.TOOL_QUERY_LOGISTICS, "{\"trackingNo\":\"TRK-9001\"}")));
            }
            return textResponse("done");
        };
        OrderQueryOrchestrator.OrderAggregationResult sameTurn = orchestrator.execute(
                "task-ooo-2", "订单 10001", sameTurnMisbehavingModel, new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals(1, localServices.getOrderCallCount());
        assertEquals(0, localServices.getLogisticsCallCount());
        assertEquals("OUT_OF_ORDER_TOOL_CALL", sameTurn.errors().get(0).code());

        // 3. After failed order, model still insists on calling query_logistics -> rejected, 0 logistics calls
        localServices.resetCounters();
        ChatModel afterFailureModel = prompt -> {
            long toolTurns = prompt.getInstructions().stream()
                    .filter(ToolResponseMessage.class::isInstance).count();
            if (toolTurns == 0) {
                return toolResponse(List.of(new AssistantMessage.ToolCall("c1", "function",
                        OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"20001\"}")));
            }
            if (toolTurns == 1) {
                return toolResponse(List.of(new AssistantMessage.ToolCall("c2", "function",
                        OrderQueryTools.TOOL_QUERY_LOGISTICS, "{\"trackingNo\":\"TRK-9001\"}")));
            }
            return textResponse("done");
        };
        OrderQueryOrchestrator.OrderAggregationResult afterFail = orchestrator.execute(
                "task-ooo-3", "订单 20001", afterFailureModel, new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals(1, localServices.getOrderCallCount());
        assertEquals(0, localServices.getLogisticsCallCount());
        assertTrue(afterFail.errors().stream().anyMatch(e -> "OUT_OF_ORDER_TOOL_CALL".equals(e.code())));

        // 4. Unshipped order 10002: model tries to call query_logistics -> rejected ORDER_UNSHIPPED
        localServices.resetCounters();
        ChatModel unshippedLogisticsModel = prompt -> {
            long toolTurns = prompt.getInstructions().stream()
                    .filter(ToolResponseMessage.class::isInstance).count();
            if (toolTurns == 0) {
                return toolResponse(List.of(new AssistantMessage.ToolCall("c1", "function",
                        OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10002\"}")));
            }
            if (toolTurns == 1) {
                return toolResponse(List.of(new AssistantMessage.ToolCall("c2", "function",
                        OrderQueryTools.TOOL_QUERY_LOGISTICS, "{\"trackingNo\":\"TRK-9001\"}")));
            }
            return textResponse("done");
        };
        OrderQueryOrchestrator.OrderAggregationResult unshippedTry = orchestrator.execute(
                "task-ooo-4", "订单 10002", unshippedLogisticsModel, new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals(1, localServices.getOrderCallCount());
        assertEquals(0, localServices.getLogisticsCallCount());
        assertEquals("ORDER_UNSHIPPED", unshippedTry.errors().get(0).code());

        // 5a. Mismatch BEFORE valid + duplicate AFTER valid for BOTH logistics and inventory
        //     (3 calls per turn, strictly within the real MAX_TOOL_CALLS_PER_TURN = 4 limit)
        localServices.resetCounters();
        ChatModel mismatchBeforeValidModel = prompt -> {
            long toolTurns = prompt.getInstructions().stream()
                    .filter(ToolResponseMessage.class::isInstance).count();
            if (toolTurns == 0) {
                return toolResponse(List.of(new AssistantMessage.ToolCall("c1", "function",
                        OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}")));
            }
            if (toolTurns == 1) {
                return toolResponse(List.of(
                        new AssistantMessage.ToolCall("c2", "function",
                                OrderQueryTools.TOOL_QUERY_LOGISTICS, "{\"trackingNo\":\"TRK-OTHER-99\"}"),
                        new AssistantMessage.ToolCall("c3", "function",
                                OrderQueryTools.TOOL_QUERY_LOGISTICS, "{\"trackingNo\":\"TRK-9001\"}"),
                        new AssistantMessage.ToolCall("c4", "function",
                                OrderQueryTools.TOOL_QUERY_LOGISTICS, "{\"trackingNo\":\"TRK-9001\"}")));
            }
            if (toolTurns == 2) {
                return toolResponse(List.of(
                        new AssistantMessage.ToolCall("c5", "function",
                                OrderQueryTools.TOOL_QUERY_INVENTORY, "{\"skuId\":\"SKU-BOOK-02\"}"),
                        new AssistantMessage.ToolCall("c6", "function",
                                OrderQueryTools.TOOL_QUERY_INVENTORY, "{\"skuId\":\"SKU-BOOK-01\"}"),
                        new AssistantMessage.ToolCall("c7", "function",
                                OrderQueryTools.TOOL_QUERY_INVENTORY, "{\"skuId\":\"SKU-BOOK-01\"}")));
            }
            return textResponse("done");
        };
        OrderQueryOrchestrator.OrderAggregationResult mismatchBeforeRes = orchestrator.execute(
                "task-ooo-5a", "订单 10001", mismatchBeforeValidModel, new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals(1, localServices.getOrderCallCount());
        assertEquals(1, localServices.getLogisticsCallCount());
        assertEquals(1, localServices.getInventoryCallCount());
        assertNotNull(mismatchBeforeRes.data().get("logistics"));
        assertNotNull(mismatchBeforeRes.data().get("inventory"));
        assertEquals(OrderQueryOrchestrator.LOGISTICS_STATE_AVAILABLE,
                mismatchBeforeRes.data().get("logisticsState"));
        assertTrue(mismatchBeforeRes.missing().isEmpty(),
                "Workflow rejections must not mark succeeded logistics/inventory as missing");
        assertEquals(2, mismatchBeforeRes.errors().stream()
                .filter(e -> "ARGUMENT_MISMATCH".equals(e.code())).count());
        assertEquals(2, mismatchBeforeRes.errors().stream()
                .filter(e -> "DUPLICATE_TOOL_CALL".equals(e.code())).count());

        var branchAudits = guardrail.getAuditRecords().stream()
                .filter(a -> a.taskId().equals("task-ooo-5a")).toList();
        assertEquals(7, branchAudits.size());
        assertEquals(4, branchAudits.stream().filter(a -> a.requestId().equals("none")
                && (a.reason().equals("ARGUMENT_MISMATCH") || a.reason().equals("DUPLICATE_TOOL_CALL"))).count());
        assertEquals(3, branchAudits.stream().filter(a -> !a.requestId().equals("none"))
                .map(ReadOnlyToolGuardrail.AuditRecord::requestId).distinct().count());

        // 5c. Per-turn tool call cap (> MAX_TOOL_CALLS_PER_TURN = 4) must fail explicitly with 0 RPC calls
        localServices.resetCounters();
        ChatModel exceedingPerTurnCapModel = prompt -> toolResponse(List.of(
                new AssistantMessage.ToolCall("x1", "function", OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}"),
                new AssistantMessage.ToolCall("x2", "function", OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}"),
                new AssistantMessage.ToolCall("x3", "function", OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}"),
                new AssistantMessage.ToolCall("x4", "function", OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}"),
                new AssistantMessage.ToolCall("x5", "function", OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}")));
        assertThrows(IllegalStateException.class, () -> orchestrator.execute(
                "task-ooo-5c", "订单 10001", exceedingPerTurnCapModel, new ReadOnlyToolGuardrail.TaskBudget(5)));
        assertEquals(0, localServices.getOrderCallCount());
        assertEquals(0, localServices.getLogisticsCallCount());
        assertEquals(0, localServices.getInventoryCallCount());

        // 5b. Valid FIRST, then duplicate/mismatch in a subsequent turn for BOTH logistics and inventory
        localServices.resetCounters();
        ChatModel validThenDuplicateNextTurnModel = prompt -> {
            long toolTurns = prompt.getInstructions().stream()
                    .filter(ToolResponseMessage.class::isInstance).count();
            if (toolTurns == 0) {
                return toolResponse(List.of(new AssistantMessage.ToolCall("c1", "function",
                        OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}")));
            }
            if (toolTurns == 1) {
                return toolResponse(List.of(
                        new AssistantMessage.ToolCall("c2", "function",
                                OrderQueryTools.TOOL_QUERY_LOGISTICS, "{\"trackingNo\":\"TRK-9001\"}"),
                        new AssistantMessage.ToolCall("c3", "function",
                                OrderQueryTools.TOOL_QUERY_INVENTORY, "{\"skuId\":\"SKU-BOOK-01\"}")));
            }
            if (toolTurns == 2) {
                return toolResponse(List.of(
                        new AssistantMessage.ToolCall("c4", "function",
                                OrderQueryTools.TOOL_QUERY_LOGISTICS, "{\"trackingNo\":\"TRK-9001\"}"),
                        new AssistantMessage.ToolCall("c5", "function",
                                OrderQueryTools.TOOL_QUERY_INVENTORY, "{\"skuId\":\"SKU-BOOK-01\"}")));
            }
            return textResponse("done");
        };
        OrderQueryOrchestrator.OrderAggregationResult validThenDupRes = orchestrator.execute(
                "task-ooo-5b", "订单 10001", validThenDuplicateNextTurnModel, new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals(1, localServices.getOrderCallCount());
        assertEquals(1, localServices.getLogisticsCallCount());
        assertEquals(1, localServices.getInventoryCallCount());
        assertNotNull(validThenDupRes.data().get("logistics"));
        assertNotNull(validThenDupRes.data().get("inventory"));
        assertEquals(OrderQueryOrchestrator.LOGISTICS_STATE_AVAILABLE,
                validThenDupRes.data().get("logisticsState"));
        assertTrue(validThenDupRes.missing().isEmpty(),
                "Later duplicate rejections must not overwrite AVAILABLE or mark missing");
        assertEquals(2, validThenDupRes.errors().stream()
                .filter(e -> "DUPLICATE_TOOL_CALL".equals(e.code())).count());

        assertTrue(guardrail.getAuditRecords().stream()
                .anyMatch(a -> "OUT_OF_ORDER_TOOL_CALL".equals(a.reason()) && "none".equals(a.requestId())));
        assertTrue(guardrail.getAuditRecords().stream()
                .anyMatch(a -> "ORDER_UNSHIPPED".equals(a.reason()) && "none".equals(a.requestId())));
        assertTrue(guardrail.getAuditRecords().stream()
                .anyMatch(a -> "ARGUMENT_MISMATCH".equals(a.reason()) && "none".equals(a.requestId())));
        assertTrue(guardrail.getAuditRecords().stream()
                .anyMatch(a -> "DUPLICATE_TOOL_CALL".equals(a.reason()) && "none".equals(a.requestId())));
    }

    @Test
    void guardrailsShouldRejectNullBudgetDuplicateKeysTrailingTokensMalformedUnknownToolRateLimitAndBudget() {
        AtomicLong fakeClockNanos = new AtomicLong(1_000_000_000L);
        ReadOnlyToolGuardrail guardrail = new ReadOnlyToolGuardrail(
                registeredTools,
                asyncLogisticsService,
                asyncInventoryService,
                auditingTransport,
                localServices.sessions.first.principal(),
                2,
                60_000L,
                fakeClockNanos::get);
        OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(guardrail, 2000L);

        // 0. Null TaskBudget must never be treated as unlimited
        assertThrows(NullPointerException.class, () -> guardrail.invokeSync(
                "task-null", null, OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}"));
        assertThrows(NullPointerException.class, () -> orchestrator.execute(
                "task-null", "订单 10001", new ScriptedOrderChatModel(), null));

        // 1. Oversized / newline-injected unauthorized tool name -> sanitized in audit
        String nastyToolName = "delete_order\nINJECTED_" + "X".repeat(60);
        OrderQueryOrchestrator.OrderAggregationResult unauth = orchestrator.execute(
                "task-unauth", "订单 10001",
                ScriptedOrderChatModel.singleCustomToolCall(nastyToolName, "{\"orderId\":\"10001\"}"),
                new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals("UNAUTHORIZED_TOOL", unauth.errors().get(0).code());
        ReadOnlyToolGuardrail.AuditRecord unauthAudit = guardrail.getAuditRecords().get(0);
        assertTrue(unauthAudit.toolName().startsWith("unknown:"));
        assertFalse(unauthAudit.toolName().contains("\n"));
        assertTrue(unauthAudit.toolName().length() <= 40);

        // 2. Forged identity parameter
        OrderQueryOrchestrator.OrderAggregationResult forged = orchestrator.execute(
                "task-forged", "订单 10001",
                ScriptedOrderChatModel.singleCustomToolCall(
                        OrderQueryTools.TOOL_QUERY_ORDER,
                        "{\"orderId\":\"10001\",\"userId\":\"user-2002\"}"),
                new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals("FORBIDDEN_IDENTITY_PARAM", forged.errors().get(0).code());

        for (String key : List.of("role", "token", "credential", "sessionId")) {
            var result = guardrail.invokeSync("task-forged-" + key, new ReadOnlyToolGuardrail.TaskBudget(1),
                    OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\",\"" + key + "\":\"admin\"}");
            assertEquals("FORBIDDEN_IDENTITY_PARAM", result.code());
        }

        // 3. Duplicate JSON keys & trailing tokens & invalid type
        OrderQueryOrchestrator.OrderAggregationResult dupKeys = orchestrator.execute(
                "task-dup-key", "订单 10001",
                ScriptedOrderChatModel.singleCustomToolCall(
                        OrderQueryTools.TOOL_QUERY_ORDER,
                        "{\"orderId\":\"10001\",\"orderId\":\"20001\"}"),
                new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals("INVALID_ARGUMENT", dupKeys.errors().get(0).code());

        OrderQueryOrchestrator.OrderAggregationResult trailing = orchestrator.execute(
                "task-trailing", "订单 10001",
                ScriptedOrderChatModel.singleCustomToolCall(
                        OrderQueryTools.TOOL_QUERY_ORDER,
                        "{\"orderId\":\"10001\"} trailing"),
                new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals("INVALID_ARGUMENT", trailing.errors().get(0).code());

        OrderQueryOrchestrator.OrderAggregationResult badType = orchestrator.execute(
                "task-bad-type", "订单 10001",
                ScriptedOrderChatModel.singleCustomToolCall(
                        OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":10001}"),
                new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals("INVALID_ARGUMENT", badType.errors().get(0).code());

        // 4. Oversized input (> 256 chars)
        String hugePayload = "{\"orderId\":\"" + "A".repeat(300) + "\"}";
        OrderQueryOrchestrator.OrderAggregationResult oversized = orchestrator.execute(
                "task-oversize", "订单 10001",
                ScriptedOrderChatModel.singleCustomToolCall(OrderQueryTools.TOOL_QUERY_ORDER, hugePayload),
                new ReadOnlyToolGuardrail.TaskBudget(5));
        assertEquals("INPUT_TOO_LARGE", oversized.errors().get(0).code());

        assertTrue(guardrail.getAuditRecords().stream().allMatch(a ->
                a.requestId().equals("none") && a.outcome().equals("REJECTED")));
        assertFalse(guardrail.getAuditRecords().toString().contains("admin"));

        // Zero business RPC calls for all rejected requests above
        assertEquals(0, localServices.getOrderCallCount());
        assertEquals(0, localServices.getLogisticsCallCount());
        assertEquals(0, localServices.getInventoryCallCount());

        // 5. Async downstream cannot bypass callback registration check
        Map<String, ToolCallback> onlyOrderCallback = Map.of(
                OrderQueryTools.TOOL_QUERY_ORDER,
                registeredTools.get(OrderQueryTools.TOOL_QUERY_ORDER));
        ReadOnlyToolGuardrail partialGuardrail = new ReadOnlyToolGuardrail(
                onlyOrderCallback, asyncLogisticsService, asyncInventoryService,
                auditingTransport, localServices.sessions.first.principal(), 10, 60_000L);
        ReadOnlyToolGuardrail.ToolOutcome unregisteredAsync = partialGuardrail.invokeAsyncDownstream(
                "task-unreg", new ReadOnlyToolGuardrail.TaskBudget(3),
                OrderQueryTools.TOOL_QUERY_LOGISTICS, "{\"trackingNo\":\"TRK-9001\"}", 1000L).join();
        assertFalse(unregisteredAsync.success());
        assertEquals("UNAUTHORIZED_TOOL", unregisteredAsync.code());
        assertEquals(0, localServices.getLogisticsCallCount());

        // 6. Rate limit (max 2 calls in window; 3rd rejected with 0 extra RPC)
        ReadOnlyToolGuardrail.ToolOutcome ok1 = guardrail.invokeSync(
                "task-rl", new ReadOnlyToolGuardrail.TaskBudget(5),
                OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}");
        ReadOnlyToolGuardrail.ToolOutcome ok2 = guardrail.invokeSync(
                "task-rl", new ReadOnlyToolGuardrail.TaskBudget(5),
                OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}");
        ReadOnlyToolGuardrail.ToolOutcome rateLimited = guardrail.invokeSync(
                "task-rl", new ReadOnlyToolGuardrail.TaskBudget(5),
                OrderQueryTools.TOOL_QUERY_ORDER, "{\"orderId\":\"10001\"}");
        assertTrue(ok1.success());
        assertTrue(ok2.success());
        assertFalse(rateLimited.success());
        assertEquals("RATE_LIMITED", rateLimited.code());
        assertEquals(2, localServices.getOrderCallCount());

        // 7. Per-task budget exhausted across parallel branches (budget=2 -> order=1, only 1 downstream allowed)
        fakeClockNanos.addAndGet(TimeUnit.SECONDS.toNanos(120));
        localServices.resetCounters();
        ReadOnlyToolGuardrail budgetGuardrail = defaultGuardrail(10, 60_000L);
        OrderQueryOrchestrator budgetOrchestrator = new OrderQueryOrchestrator(budgetGuardrail, 2000L);
        OrderQueryOrchestrator.OrderAggregationResult budgetResult = budgetOrchestrator.execute(
                "task-budget", "订单 10001 发货了吗？还有库存吗？",
                new ScriptedOrderChatModel(), new ReadOnlyToolGuardrail.TaskBudget(2));

        assertEquals(1, localServices.getOrderCallCount());
        assertEquals(1, localServices.getLogisticsCallCount() + localServices.getInventoryCallCount(),
                "Parallel branches must share the atomic per-task call budget");
        assertTrue(budgetResult.errors().stream().anyMatch(e -> "BUDGET_EXHAUSTED".equals(e.code())));
        assertEquals(1, budgetResult.missing().size(),
                "Dispatched parallel branch rejected by BUDGET_EXHAUSTED must still be recorded in missing");

        assertEquals(budgetResult.missing().contains("inventory"),
                budgetResult.finalSummary().contains("暂时无法确认库存"));
        assertEquals(budgetResult.missing().contains("logistics"),
                budgetResult.finalSummary().contains("物流状态未知"));

        // Audit log must be redacted
        String auditText = guardrail.getAuditRecords().toString();
        assertFalse(auditText.contains("user-1001"));
        assertFalse(auditText.contains("user-2002"));
        assertTrue(auditText.contains("u***1"));
    }

    @Test
    void taskDeadlineShouldKeepCompletedInventoryAndStopBeforeNextModelTurn() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        localServices.setHooks(() -> {
            awaitQuietly(release, 5);
            finished.countDown();
        }, null);
        var guardrail = defaultGuardrail(10, 60_000L);
        var orchestrator = new OrderQueryOrchestrator(guardrail, 4000);
        var script = new ScriptedOrderChatModel();
        AtomicLong turns = new AtomicLong();
        try {
            var budget = new ReadOnlyToolGuardrail.TaskBudget(5, Duration.ofSeconds(1));
            var result = orchestrator.execute("slow-logistics", "订单 10001", prompt -> {
                turns.incrementAndGet();
                return script.call(prompt);
            }, budget);
            assertEquals(2, turns.get());
            assertEquals(1, localServices.getLogisticsCallCount());
            assertEquals(List.of("logistics"), result.missing());
            assertTrue(result.errors().stream().anyMatch(e -> "task".equals(e.toolName())
                    && "DEADLINE_EXCEEDED".equals(e.code())));
            assertTrue(result.finalSummary().contains("超时"));
            assertTrue(result.finalSummary().contains("库存 42 件"));
            assertTrue(result.finalSummary().contains("物流状态未知"));
            release.countDown();
            assertTrue(finished.await(2, TimeUnit.SECONDS));
            assertFalse(result.data().containsKey("logistics"));
            assertEquals(2, budget.remaining());
        } finally {
            release.countDown();
        }
    }

    @Test
    void expiredSynchronousCallbackMustNotStartALateRpc() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        OrderQueryTools slow = new OrderQueryTools(id -> {
            // Simulate a callback that ignores interruption until it is explicitly released.
            while (release.getCount() != 0) {
                try {
                    if (release.await(5, TimeUnit.SECONDS)) break;
                    throw new IllegalStateException("test callback was not released");
                } catch (InterruptedException ignored) {
                    // Deliberately ignore cancellation to test the transport check.
                }
            }
            try {
                return directOrderService.queryOrder(id);
            } finally {
                finished.countDown();
            }
        }, directLogisticsService, sku -> null);
        var guardrail = new ReadOnlyToolGuardrail(slow.buildToolCallbacks(), asyncLogisticsService,
                asyncInventoryService, auditingTransport, localServices.sessions.first.principal(), 10, 60_000L);
        try {
            var budget = new ReadOnlyToolGuardrail.TaskBudget(5, Duration.ofSeconds(1));
            var result = new OrderQueryOrchestrator(guardrail, 3000).execute(
                    "late-order", "订单 10001", new ScriptedOrderChatModel(), budget);
            assertTrue(result.data().isEmpty());
            assertEquals("DEADLINE_EXCEEDED", result.errors().get(0).code());
            release.countDown();
            assertTrue(finished.await(2, TimeUnit.SECONDS));
            assertEquals(0, localServices.getOrderCallCount());
            assertEquals(1, guardrail.getAuditRecords().size());
            assertEquals("TIMEOUT", guardrail.getAuditRecords().get(0).outcome());
        } finally {
            release.countDown();
        }
    }

    @Test
    void directRpcCrossUserOrderAndTrackingShouldBeRejectedByServer() {
        RpcRemoteException orderDenied = assertThrows(
                RpcRemoteException.class, () -> directOrderService.queryOrder("20001"));
        assertEquals(RpcStatusCode.PERMISSION_DENIED, orderDenied.getStatusCode());

        RpcRemoteException logisticsDenied = assertThrows(
                RpcRemoteException.class, () -> directLogisticsService.queryLogistics("TRK-OTHER-99"));
        assertEquals(RpcStatusCode.PERMISSION_DENIED, logisticsDenied.getStatusCode());
    }

    private ReadOnlyToolGuardrail defaultGuardrail(int maxCallsPerWindow, long windowMillis) {
        return new ReadOnlyToolGuardrail(
                registeredTools,
                asyncLogisticsService,
                asyncInventoryService,
                auditingTransport,
                localServices.sessions.first.principal(),
                maxCallsPerWindow,
                windowMillis);
    }

    private static ChatResponse toolResponse(List<AssistantMessage.ToolCall> calls) {
        return new ChatResponse(List.of(new Generation(
                AssistantMessage.builder().content("").toolCalls(calls).build())));
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static boolean awaitQuietly(CountDownLatch latch, long seconds) {
        try {
            return latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
