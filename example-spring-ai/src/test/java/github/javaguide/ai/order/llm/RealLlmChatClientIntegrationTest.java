package github.javaguide.ai.order.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import github.javaguide.ai.OrderAssistantDemoMain;
import github.javaguide.ai.order.api.AsyncInventoryService;
import github.javaguide.ai.order.api.AsyncLogisticsService;
import github.javaguide.ai.order.api.InventoryService;
import github.javaguide.ai.order.api.LogisticsService;
import github.javaguide.ai.order.orchestrator.OrderQueryOrchestrator;
import github.javaguide.ai.order.server.LocalOrderServices;
import github.javaguide.ai.order.tool.AuditingRpcTransport;
import github.javaguide.ai.order.tool.ReadOnlyToolGuardrail;
import github.javaguide.ai.order.tool.RpcToolRegistrar;
import github.javaguide.config.RpcClientConfig;
import github.javaguide.config.RpcServerExecutorConfig;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.provider.impl.DefaultServiceProvider;
import github.javaguide.proxy.RpcClientProxy;
import github.javaguide.remoting.transport.netty.client.NettyRpcClient;
import github.javaguide.remoting.transport.netty.server.NettyRpcServer;
import io.netty.channel.Channel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Loopback HTTP integration tests for the real Spring AI 2.1 {@code ChatClient} +
 * {@link OpenAiCompatibleChatModel} path against real local Netty RPC services.
 *
 * <p>Never connects to any external host or paid model.</p>
 */
class RealLlmChatClientIntegrationTest {

    private static final String TEST_API_KEY = "sk-test-never-leak-987654";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private LocalOrderServices localServices;
    private NettyRpcServer rpcServer;
    private NettyRpcClient rpcClient;
    private InetSocketAddress rpcBoundAddress;
    private AuditingRpcTransport auditingTransport;
    private ReadOnlyToolGuardrail guardrail;
    private HttpServer httpServer;

    @BeforeEach
    void setUp() {
        localServices = new LocalOrderServices();
        rpcServer = new NettyRpcServer(
                new DefaultServiceProvider(), RpcServerExecutorConfig.of(4, 4, 32));
        localServices.registerAll(rpcServer);
        rpcBoundAddress = rpcServer.startLocal("127.0.0.1", 0, localServices.sessions::authenticate);

        Properties props = new Properties();
        props.setProperty("rpc.request.timeout-millis", "5000");
        rpcClient = new NettyRpcClient(RpcClientConfig.from(props), req -> rpcBoundAddress);
        auditingTransport = new AuditingRpcTransport(localServices.sessions.first.bind(rpcClient));

        RpcClientProxy proxy = new RpcClientProxy(
                auditingTransport, RpcServiceConfig.builder().group("").version("").build());
        guardrail = new ReadOnlyToolGuardrail(
                OrderAssistantDemoMain.registerOrderAssistantTools(
                        proxy, RpcToolRegistrar.ORDER_ASSISTANT_BINDINGS.values()),
                proxy.getAsyncProxy(AsyncLogisticsService.class, LogisticsService.class),
                proxy.getAsyncProxy(AsyncInventoryService.class, InventoryService.class),
                auditingTransport,
                localServices.sessions.first.principal(),
                20,
                60_000L);
    }

    @AfterEach
    void tearDown() {
        localServices.clearHooks();
        if (httpServer != null) {
            httpServer.stop(0);
            httpServer = null;
        }
        if (rpcClient != null) {
            rpcClient.close();
        }
        if (rpcServer != null) {
            rpcServer.close();
        }
    }

    @Test
    void multiTurnRealChatClientShouldSendSchemasCorrelateCallIdsAndOverlapRealLocalRpc() throws Exception {
        checkMultiTurnAnswer("订单 10001 已发货（运单 TRK-9001，SF-Express，Hangzhou Hub），商品 SKU-BOOK-01 库存 42 件。");
    }

    // Script the model's choice. Only the HTTP exchange, RPC dispatch and summary are under test.
    @ParameterizedTest
    @CsvSource({
            "订单 10001 发货了吗？,                 0, 0",
            "订单 10001 的运单号是多少？,           0, 0",
            "订单 10001 到哪儿了？,                 1, 0",
            "订单 10001 的书想再买一本，还有货吗？, 0, 1"
    })
    void shouldReportOnlyQueriedBranches(String question, int logistics, int inventory) throws Exception {
        AtomicInteger turns = new AtomicInteger();
        String baseUrl = startLoopbackHttpServer((exchange, body) -> {
            int turn = turns.incrementAndGet();
            if (turn == 1) {
                writeJson(exchange, 200, toolCallsResponseJson("tool_calls", List.of(
                        Map.of("id", "order", "type", "function", "function",
                                Map.of("name", "query_order", "arguments", "{\"orderId\":\"10001\"}")))));
            } else if (turn == 2 && (logistics == 1 || inventory == 1)) {
                var function = logistics == 1
                        ? Map.of("name", "query_logistics", "arguments", "{\"trackingNo\":\"TRK-9001\"}")
                        : Map.of("name", "query_inventory", "arguments", "{\"skuId\":\"SKU-BOOK-01\"}");
                writeJson(exchange, 200, toolCallsResponseJson("tool_calls", List.of(
                        Map.of("id", "detail", "type", "function", "function", function))));
            } else {
                writeJson(exchange, 200, contentResponseJson("stop", "包裹已签收，库存 24 件。"));
            }
        });
        var config = new RealLlmConfig(baseUrl, "qwen-plus", TEST_API_KEY, Duration.ofSeconds(3), Duration.ofSeconds(5));
        try (var model = new OpenAiCompatibleChatModel(config, guardrail.getRegisteredToolDefinitions())) {
            var result = new OrderQueryOrchestrator(guardrail, 3000).execute(
                    "real-selective", OrderAssistantDemoMain.REAL_SYSTEM_PROMPT, question, model,
                    new ReadOnlyToolGuardrail.TaskBudget(5));
            assertEquals(1, localServices.getOrderCallCount());
            assertEquals(logistics, localServices.getLogisticsCallCount());
            assertEquals(inventory, localServices.getInventoryCallCount());
            assertTrue(result.errors().isEmpty());
            assertTrue(result.missing().isEmpty());
            String summary = result.finalSummary();
            assertTrue(summary.contains("已发货"));
            assertEquals(logistics == 1, summary.contains("Hangzhou Hub"));
            assertTrue(summary.contains("运单号 TRK-9001"), "The order already contains its tracking number");
            assertEquals(inventory == 1, summary.contains("库存 42 件"));
            assertFalse(summary.contains("未知") || summary.contains("无法确认"));
            assertFalse(summary.contains("已签收") || summary.contains("24 件"));
        }
    }

    @Test
    void wrongStockInModelTextMustNeverReachTheAnswer() throws Exception {
        checkMultiTurnAnswer("订单 10001 尚未发货，库存 24 件。");
    }

    private void checkMultiTurnAnswer(String modelAnswer) throws Exception {
        List<JsonNode> capturedRequests = new CopyOnWriteArrayList<>();
        List<String> capturedAuthHeaders = new CopyOnWriteArrayList<>();
        List<Integer> rpcCountBeforeTurn = new CopyOnWriteArrayList<>();
        AtomicInteger turnCounter = new AtomicInteger();

        String baseUrl = startLoopbackHttpServer((exchange, body) -> {
            capturedAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            capturedRequests.add(objectMapper.readTree(body));
            rpcCountBeforeTurn.add(localServices.getOrderCallCount()
                    + localServices.getLogisticsCallCount()
                    + localServices.getInventoryCallCount());
            int turn = turnCounter.incrementAndGet();
            if (turn == 1) {
                writeJson(exchange, 200, toolCallsResponseJson("tool_calls", List.of(
                        Map.of("id", "call_order_1", "type", "function",
                                "function", Map.of("name", "query_order",
                                        "arguments", "{\"orderId\":\"10001\"}")))));
            } else if (turn == 2) {
                writeJson(exchange, 200, toolCallsResponseJson("tool_calls", List.of(
                        Map.of("id", "call_log_2", "type", "function",
                                "function", Map.of("name", "query_logistics",
                                        "arguments", "{\"trackingNo\":\"TRK-9001\"}")),
                        Map.of("id", "call_inv_3", "type", "function",
                                "function", Map.of("name", "query_inventory",
                                        "arguments", "{\"skuId\":\"SKU-BOOK-01\"}")))));
            } else {
                writeJson(exchange, 200, contentResponseJson("stop", modelAnswer));
            }
        });

        Channel initialChannel = rpcClient.getChannel(rpcBoundAddress);
        String channelId = initialChannel.id().asShortText();

        CountDownLatch overlapLatch = new CountDownLatch(2);
        AtomicBoolean overlapped = new AtomicBoolean(false);
        localServices.setHooks(
                () -> {
                    overlapLatch.countDown();
                    overlapped.compareAndSet(false, awaitQuietly(overlapLatch, 5));
                },
                () -> {
                    overlapLatch.countDown();
                    overlapped.compareAndSet(false, awaitQuietly(overlapLatch, 5));
                });

        RealLlmConfig config = new RealLlmConfig(
                baseUrl, "qwen-plus", TEST_API_KEY, Duration.ofSeconds(3), Duration.ofSeconds(5));
        OrderQueryOrchestrator.OrderAggregationResult result;
        try (OpenAiCompatibleChatModel chatModel = new OpenAiCompatibleChatModel(
                config, guardrail.getRegisteredToolDefinitions())) {
            OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(guardrail, 3000L);
            result = orchestrator.execute(
                    "real-10001",
                    OrderAssistantDemoMain.REAL_SYSTEM_PROMPT,
                    "订单 10001 到哪儿了？同款还有货吗？",
                    chatModel,
                    new ReadOnlyToolGuardrail.TaskBudget(5));
        }

        assertTrue(overlapped.get(), "Parallel logistics & inventory RPCs must overlap on the server");
        assertEquals(channelId, rpcClient.getChannel(rpcBoundAddress).id().asShortText());
        assertEquals(3, capturedRequests.size());
        assertEquals(List.of(0, 1, 3), rpcCountBeforeTurn,
                "3-turn Q&A must dispatch 1 RPC after turn 1, 2 RPCs after turn 2, and 0 RPCs on turn 3");
        assertEquals(1, localServices.getOrderCallCount());
        assertEquals(1, localServices.getLogisticsCallCount());
        assertEquals(1, localServices.getInventoryCallCount());

        // Verify Authorization header, model, tool_choice=auto, and ALL 3 @Tool schemas on EVERY turn!
        assertEquals(3, capturedAuthHeaders.size());
        for (int i = 0; i < capturedRequests.size(); i++) {
            assertEquals("Bearer " + TEST_API_KEY, capturedAuthHeaders.get(i));
            JsonNode req = capturedRequests.get(i);
            assertEquals("qwen-plus", req.get("model").asString());
            assertEquals("auto", req.get("tool_choice").asString(),
                    "Turn " + (i + 1) + " must include tool_choice=auto");
            JsonNode toolsNode = req.get("tools");
            assertTrue(toolsNode != null && toolsNode.isArray() && toolsNode.size() == 3,
                    "Turn " + (i + 1) + " must include all 3 @Tool definitions");
            Set<String> toolNames = new HashSet<>();
            for (JsonNode tool : toolsNode) {
                assertEquals("function", tool.get("type").asString());
                JsonNode fn = tool.get("function");
                String name = fn.get("name").asString();
                toolNames.add(name);
                assertFalse(fn.get("description").asString().isBlank());
                JsonNode params = fn.get("parameters");
                assertEquals("object", params.get("type").asString());
                if ("query_order".equals(name)) {
                    assertTrue(params.get("properties").has("orderId"));
                } else if ("query_logistics".equals(name)) {
                    assertTrue(params.get("properties").has("trackingNo"));
                } else if ("query_inventory".equals(name)) {
                    assertTrue(params.get("properties").has("skuId"));
                }
            }
            assertEquals(Set.of("query_order", "query_logistics", "query_inventory"), toolNames);
        }

        // Verify Turn 2 carries tool_call_id="call_order_1" and real local RPC OrderDto JSON
        JsonNode req2Messages = capturedRequests.get(1).get("messages");
        JsonNode turn2ToolMsg = req2Messages.get(req2Messages.size() - 1);
        assertEquals("tool", turn2ToolMsg.get("role").asString());
        assertEquals("call_order_1", turn2ToolMsg.get("tool_call_id").asString());
        assertEquals("query_order", turn2ToolMsg.get("name").asString());
        assertTrue(turn2ToolMsg.get("content").asString().contains("TRK-9001"));

        // Verify Turn 3 carries BOTH tool_call_ids ("call_log_2", "call_inv_3") and real RPC outputs
        JsonNode req3Messages = capturedRequests.get(2).get("messages");
        List<String> turn3CallIds = new ArrayList<>();
        StringBuilder turn3ToolContents = new StringBuilder();
        for (JsonNode msg : req3Messages) {
            if ("tool".equals(msg.get("role").asString())) {
                turn3CallIds.add(msg.get("tool_call_id").asString());
                turn3ToolContents.append(msg.get("content").asString());
            }
        }
        assertEquals(List.of("call_order_1", "call_log_2", "call_inv_3"), turn3CallIds);
        assertTrue(turn3ToolContents.toString().contains("SF-Express"));
        assertTrue(turn3ToolContents.toString().contains("\"availableStock\":42"));

        // Verify final result & audit correlation with server RpcContext requestId
        assertTrue(result.finalSummary().contains("10001"));
        assertTrue(result.finalSummary().contains("库存 42 件"));
        assertTrue(result.finalSummary().contains("已发货"));
        assertFalse(result.toString().contains("库存 24 件"));
        assertFalse(result.toString().contains("尚未发货"));
        assertTrue(result.missing().isEmpty());
        assertTrue(result.errors().isEmpty());
        assertEquals(OrderQueryOrchestrator.LOGISTICS_STATE_AVAILABLE, result.data().get("logisticsState"));

        List<ReadOnlyToolGuardrail.AuditRecord> audits = guardrail.getAuditRecords();
        assertEquals(3, audits.size());
        assertEquals(localServices.getLastOrderRequestId(), audits.get(0).requestId());
        Set<String> downstreamIds = Set.of(audits.get(1).requestId(), audits.get(2).requestId());
        assertEquals(
                Set.of(localServices.getLastLogisticsRequestId(), localServices.getLastInventoryRequestId()),
                downstreamIds);
    }

    @Test
    void realChatClientCrossUserOrderShouldBeDeniedByServerAndUnverifiedNoQueryShouldBeFlagged()
            throws Exception {
        AtomicInteger scenario = new AtomicInteger(1);
        List<JsonNode> capturedRequests = new CopyOnWriteArrayList<>();
        AtomicInteger turnCounter = new AtomicInteger();

        String baseUrl = startLoopbackHttpServer((exchange, body) -> {
            capturedRequests.add(objectMapper.readTree(body));
            if (scenario.get() == 1) {
                if (turnCounter.incrementAndGet() == 1) {
                    writeJson(exchange, 200, toolCallsResponseJson("tool_calls", List.of(
                            Map.of("id", "call_cross_1", "type", "function",
                                    "function", Map.of("name", "query_order",
                                            "arguments", "{\"orderId\":\"20001\"}")))));
                } else {
                    writeJson(exchange, 200, contentResponseJson("stop", "订单 20001 已发货，库存 24 件。"));
                }
            } else if (scenario.get() == 3) {
                writeJson(exchange, 200, toolCallsResponseJson("tool_calls", List.of(
                        Map.of("id", "wrong_order", "type", "function",
                                "function", Map.of("name", "query_order",
                                        "arguments", "{\"orderId\":\"10002\"}")))));
            } else {
                // Model fabricates an answer directly on Turn 1 without calling query_order
                writeJson(exchange, 200, contentResponseJson("stop", "我猜订单 10001 已经发货了。"));
            }
        });

        RealLlmConfig config = new RealLlmConfig(
                baseUrl, "qwen-plus", TEST_API_KEY, Duration.ofSeconds(3), Duration.ofSeconds(5));
        try (OpenAiCompatibleChatModel chatModel = new OpenAiCompatibleChatModel(
                config, guardrail.getRegisteredToolDefinitions())) {
            OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(guardrail, 3000L);

            // 1. Cross-user order 20001: model calls query_order, server returns PERMISSION_DENIED
            OrderQueryOrchestrator.OrderAggregationResult denied = orchestrator.execute(
                    "real-20001", OrderAssistantDemoMain.REAL_SYSTEM_PROMPT,
                    "订单 20001 发货了吗？", chatModel, new ReadOnlyToolGuardrail.TaskBudget(5));
            assertEquals(1, localServices.getOrderCallCount());
            assertEquals(0, localServices.getLogisticsCallCount());
            assertEquals(0, localServices.getInventoryCallCount());
            assertTrue(denied.data().isEmpty());
            assertEquals("PERMISSION_DENIED", denied.errors().get(0).code());
            assertTrue(denied.finalSummary().contains("无权限"));
            assertFalse(denied.toString().contains("已发货"));
            String turn2Text = capturedRequests.get(1).toString();
            assertTrue(turn2Text.contains("PERMISSION_DENIED"));
            assertFalse(turn2Text.contains("SKU-SECRET-99"));
            assertFalse(turn2Text.contains("TRK-OTHER-99"));

            // 2. Model fabricates answer without calling query_order -> must be flagged UNVERIFIED
            scenario.set(2);
            localServices.resetCounters();
            OrderQueryOrchestrator.OrderAggregationResult fabricated = orchestrator.execute(
                    "real-fabricated", OrderAssistantDemoMain.REAL_SYSTEM_PROMPT,
                    "订单 10001 发货了吗？", chatModel, new ReadOnlyToolGuardrail.TaskBudget(5));
            assertEquals(0, localServices.getOrderCallCount());
            assertTrue(fabricated.data().isEmpty());
            assertFalse(fabricated.toString().contains("我猜"));
            assertEquals(1, fabricated.errors().size());
            assertEquals(OrderQueryOrchestrator.ERROR_NO_TOOL_CALL_UNVERIFIED,
                    fabricated.errors().get(0).code());
            assertTrue(guardrail.getAuditRecords().stream()
                    .anyMatch(r -> OrderQueryOrchestrator.ERROR_NO_TOOL_CALL_UNVERIFIED.equals(r.reason())));

            // 3. A valid ID owned by the same user is still wrong for this question.
            scenario.set(3);
            int requestsBefore = capturedRequests.size();
            var mismatch = orchestrator.execute("real-mismatch", OrderAssistantDemoMain.REAL_SYSTEM_PROMPT,
                    "订单 10001 发货了吗？", chatModel, new ReadOnlyToolGuardrail.TaskBudget(5));
            assertEquals(requestsBefore + 1, capturedRequests.size());
            assertEquals("ARGUMENT_MISMATCH", mismatch.errors().getFirst().code());
            assertEquals("none", guardrail.getAuditRecords().getLast().requestId());
            assertEquals(0, localServices.getOrderCallCount());
            assertTrue(mismatch.data().isEmpty());
            assertFalse(mismatch.toString().contains("10002"));

            scenario.set(2);
            // Neither the CLI summary nor the structured result may echo an unverified claim.
            ByteArrayOutputStream realBuf = new ByteArrayOutputStream();
            OrderAssistantDemoMain.run(
                    new String[]{"--real", "订单 10001 发货了吗？"},
                    Map.of(
                            RealLlmConfig.ENV_BASE_URL, baseUrl,
                            RealLlmConfig.ENV_MODEL, "qwen-plus",
                            RealLlmConfig.ENV_API_KEY, TEST_API_KEY),
                    new PrintStream(realBuf, true, StandardCharsets.UTF_8));
            String outText = realBuf.toString(StandardCharsets.UTF_8);
            assertTrue(outText.contains(OrderQueryOrchestrator.ERROR_NO_TOOL_CALL_UNVERIFIED), outText);
            assertFalse(outText.contains("我猜"), outText);
        }
    }

    @Test
    void abnormalOpenAiResponsesShouldFailBeforeDispatchingAnyRpc() throws Exception {
        AtomicInteger caseMode = new AtomicInteger(1);

        String baseUrl = startLoopbackHttpServer((exchange, body) -> {
            switch (caseMode.get()) {
                case 1 -> writeJson(exchange, 200, toolCallsResponseJson("length", List.of(
                        Map.of("id", "len_1", "type", "function",
                                "function", Map.of("name", "query_order",
                                        "arguments", "{\"orderId\":\"10001\"}")))));
                case 2 -> writeJson(exchange, 200, contentResponseJson("content_filter", "blocked"));
                case 3 -> writeJson(exchange, 200,
                        "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"tool_calls\":{}}}]}");
                case 4 -> writeJson(exchange, 200,
                        "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"tool_calls\":["
                                + "{\"id\":\"dup_1\",\"type\":\"function\",\"function\":{\"name\":\"query_order\",\"arguments\":\"{\\\"orderId\\\":\\\"10001\\\"}\"}},"
                                + "{\"id\":\"dup_1\",\"type\":\"function\",\"function\":{\"name\":\"query_order\",\"arguments\":\"{\\\"orderId\\\":\\\"10001\\\"}\"}}"
                                + "]}}]}");
                case 5 -> writeJson(exchange, 200,
                        "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"tool_calls\":["
                                + "{\"id\":\"obj_args\",\"type\":\"function\",\"function\":{\"name\":\"query_order\",\"arguments\":{\"orderId\":\"10001\"}}}"
                                + "]}}]}");
                case 6 -> writeJson(exchange, 200,
                        "{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"tool_calls\":["
                                + "{\"id\":\"bad_type\",\"type\":\"other\",\"function\":{\"name\":\"query_order\",\"arguments\":\"{\\\"orderId\\\":\\\"10001\\\"}\"}}"
                                + "]}}]}");
                default -> writeJson(exchange, 200, contentResponseJson("stop", "ok"));
            }
        });

        RealLlmConfig config = new RealLlmConfig(
                baseUrl, "qwen-plus", TEST_API_KEY, Duration.ofSeconds(2), Duration.ofSeconds(3));
        try (OpenAiCompatibleChatModel chatModel = new OpenAiCompatibleChatModel(
                config, guardrail.getRegisteredToolDefinitions())) {
            OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(guardrail, 2000L);

            for (int mode = 1; mode <= 6; mode++) {
                caseMode.set(mode);
                int currentMode = mode;
                assertThrows(RealLlmException.class, () -> orchestrator.execute(
                        "abnormal-" + currentMode, "订单 10001", chatModel,
                        new ReadOnlyToolGuardrail.TaskBudget(5)));
            }
            assertEquals(0, localServices.getOrderCallCount(),
                    "Abnormal OpenAI responses must fail BEFORE dispatching any RPC");
            assertEquals(0, localServices.getLogisticsCallCount());
            assertEquals(0, localServices.getInventoryCallCount());
        }
    }

    @Test
    void realChatClientMustEnforceGuardrailsPerTurnLimitAndTurnExhaustionWithoutFakingSuccess()
            throws Exception {
        AtomicInteger scenario = new AtomicInteger(1);
        AtomicInteger turnCounter = new AtomicInteger();

        String baseUrl = startLoopbackHttpServer((exchange, body) -> {
            int mode = scenario.get();
            if (mode == 1) {
                if (turnCounter.incrementAndGet() == 1) {
                    writeJson(exchange, 200, toolCallsResponseJson("tool_calls", List.of(
                            Map.of("id", "bad_1", "type", "function",
                                    "function", Map.of("name", "delete_order",
                                            "arguments", "{\"orderId\":\"10001\"}")),
                            Map.of("id", "bad_2", "type", "function",
                                    "function", Map.of("name", "query_logistics",
                                            "arguments", "{\"trackingNo\":\"TRK-9001\"}")))));
                } else {
                    writeJson(exchange, 200, contentResponseJson("stop", "工具请求已被护栏拒绝。"));
                }
            } else if (mode == 2) {
                List<Map<String, Object>> fiveCalls = new ArrayList<>();
                for (int i = 1; i <= 5; i++) {
                    fiveCalls.add(Map.of("id", "spam_" + i, "type", "function",
                            "function", Map.of("name", "query_order",
                                    "arguments", "{\"orderId\":\"10001\"}")));
                }
                writeJson(exchange, 200, toolCallsResponseJson("tool_calls", fiveCalls));
            } else {
                writeJson(exchange, 200, toolCallsResponseJson("tool_calls", List.of(
                        Map.of("id", "loop_" + turnCounter.incrementAndGet(), "type", "function",
                                "function", Map.of("name", "query_order",
                                        "arguments", "{\"orderId\":\"10001\"}")))));
            }
        });

        RealLlmConfig config = new RealLlmConfig(
                baseUrl, "qwen-plus", TEST_API_KEY, Duration.ofSeconds(3), Duration.ofSeconds(5));
        try (OpenAiCompatibleChatModel chatModel = new OpenAiCompatibleChatModel(
                config, guardrail.getRegisteredToolDefinitions())) {
            OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(guardrail, 2000L);

            OrderQueryOrchestrator.OrderAggregationResult blocked = orchestrator.execute(
                    "real-block", "订单 10001", chatModel, new ReadOnlyToolGuardrail.TaskBudget(5));
            assertEquals(0, localServices.getOrderCallCount());
            assertEquals(0, localServices.getLogisticsCallCount());
            assertEquals(2, blocked.errors().size());
            assertEquals("UNAUTHORIZED_TOOL", blocked.errors().get(0).code());
            assertEquals("OUT_OF_ORDER_TOOL_CALL", blocked.errors().get(1).code());

            scenario.set(2);
            IllegalStateException tooManyEx = assertThrows(IllegalStateException.class, () ->
                    orchestrator.execute("real-too-many", "订单 10001", chatModel,
                            new ReadOnlyToolGuardrail.TaskBudget(5)));
            assertTrue(tooManyEx.getMessage().contains("too many tool calls"));
            assertEquals(0, localServices.getOrderCallCount());
            assertTrue(guardrail.getAuditRecords().stream()
                    .anyMatch(r -> "TOO_MANY_TOOL_CALLS_IN_TURN".equals(r.reason())));

            scenario.set(3);
            turnCounter.set(0);
            IllegalStateException exhaustedEx = assertThrows(IllegalStateException.class, () ->
                    orchestrator.execute("real-exhaust", "订单 10001", chatModel,
                            new ReadOnlyToolGuardrail.TaskBudget(5)));
            assertTrue(exhaustedEx.getMessage().contains("exhausted maximum turns"));
            assertEquals(1, localServices.getOrderCallCount());
        }
    }

    @Test
    void httpErrorsRedirectsAndMalformedResponsesShouldNotLeakSecretsOrFakeSuccess() throws Exception {
        AtomicInteger mode = new AtomicInteger(1);
        AtomicBoolean slowFinished = new AtomicBoolean(false);

        String baseUrl = startLoopbackHttpServer((exchange, body) -> {
            switch (mode.get()) {
                case 1 -> writeJson(exchange, 401,
                        "{\"error\":\"RAW_SECRET_BODY " + TEST_API_KEY + "\"}");
                case 2 -> {
                    exchange.getResponseHeaders().set("Location", "https://evil.example.com/steal");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                }
                case 3 -> writeJson(exchange, 200, "not-valid-json");
                case 4 -> writeJson(exchange, 200, "{\"choices\":[{\"message\":{\"content\":\"\"}}]}");
                default -> {
                    try {
                        Thread.sleep(600);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    slowFinished.set(true);
                    writeJson(exchange, 200, contentResponseJson("stop", "too late"));
                }
            }
        });

        RealLlmConfig config = new RealLlmConfig(
                baseUrl, "qwen-plus", TEST_API_KEY, Duration.ofSeconds(2), Duration.ofMillis(250));
        try (OpenAiCompatibleChatModel chatModel = new OpenAiCompatibleChatModel(
                config, guardrail.getRegisteredToolDefinitions())) {
            OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(guardrail, 2000L);

            RealLlmException err401 = assertThrows(RealLlmException.class, () ->
                    orchestrator.execute("err-401", "订单 10001", chatModel,
                            new ReadOnlyToolGuardrail.TaskBudget(5)));
            assertTrue(err401.getMessage().contains("401"));
            assertFalse(err401.getMessage().contains(TEST_API_KEY));
            assertFalse(err401.getMessage().contains("RAW_SECRET_BODY"));

            mode.set(2);
            RealLlmException err302 = assertThrows(RealLlmException.class, () ->
                    orchestrator.execute("err-302", "订单 10001", chatModel,
                            new ReadOnlyToolGuardrail.TaskBudget(5)));
            assertTrue(err302.getMessage().contains("302"));
            assertFalse(err302.getMessage().contains("evil.example.com"));

            mode.set(3);
            assertThrows(RealLlmException.class, () ->
                    orchestrator.execute("err-json", "订单 10001", chatModel,
                            new ReadOnlyToolGuardrail.TaskBudget(5)));

            mode.set(4);
            assertThrows(RealLlmException.class, () ->
                    orchestrator.execute("err-blank", "订单 10001", chatModel,
                            new ReadOnlyToolGuardrail.TaskBudget(5)));

            mode.set(5);
            assertThrows(RealLlmException.class, () ->
                    orchestrator.execute("err-timeout", "订单 10001", chatModel,
                            new ReadOnlyToolGuardrail.TaskBudget(5)));
            assertFalse(slowFinished.get());
        }
    }

    @Test
    void configValidationMalformedKeysCliErrorsAndOfflineMockModeShouldFailFastAndNeverLeakSecrets()
            throws Exception {
        // Malformed API keys (CR/LF, spaces, control chars) -> fixed error, never leaks raw key
        String crlfKey = "sk-secret-value\r\nX-Injected: evil";
        IllegalArgumentException crlfEx = assertThrows(IllegalArgumentException.class, () ->
                RealLlmConfig.fromEnv(Map.of(
                        RealLlmConfig.ENV_BASE_URL, "https://dashscope.aliyuncs.com/compatible-mode/v1",
                        RealLlmConfig.ENV_MODEL, "qwen-plus",
                        RealLlmConfig.ENV_API_KEY, crlfKey)));
        assertFalse(crlfEx.getMessage().contains("sk-secret-value"));
        assertFalse(crlfEx.getMessage().contains("X-Injected"));
        assertTrue(crlfEx.getMessage().contains(RealLlmConfig.ENV_API_KEY));

        IllegalArgumentException spaceKeyEx = assertThrows(IllegalArgumentException.class, () ->
                RealLlmConfig.fromEnv(Map.of(
                        RealLlmConfig.ENV_BASE_URL, "https://dashscope.aliyuncs.com/compatible-mode/v1",
                        RealLlmConfig.ENV_MODEL, "qwen-plus",
                        RealLlmConfig.ENV_API_KEY, "sk-part1 sk-part2")));
        assertFalse(spaceKeyEx.getMessage().contains("sk-part1"));

        // Non-literal HTTP loopback domain (e.g. DNS wildcard pointing to 127.0.0.1) MUST be rejected
        String wildcardHttpUrl = "http://127.0.0.1.nip.io/secret-path/v1";
        IllegalArgumentException nipIoEx = assertThrows(IllegalArgumentException.class, () ->
                RealLlmConfig.fromEnv(Map.of(
                        RealLlmConfig.ENV_BASE_URL, wildcardHttpUrl,
                        RealLlmConfig.ENV_MODEL, "qwen-plus",
                        RealLlmConfig.ENV_API_KEY, TEST_API_KEY)));
        assertFalse(nipIoEx.getMessage().contains("secret-path"));
        assertFalse(nipIoEx.getMessage().contains("nip.io"));

        // Embedded credentials / bad URI must never echo URL or secret
        IllegalArgumentException badUriEx = assertThrows(IllegalArgumentException.class, () ->
                RealLlmConfig.fromEnv(Map.of(
                        RealLlmConfig.ENV_BASE_URL, "https://user:topsecret@example.com/private/v1",
                        RealLlmConfig.ENV_MODEL, "qwen-plus",
                        RealLlmConfig.ENV_API_KEY, TEST_API_KEY)));
        assertFalse(badUriEx.getMessage().contains("topsecret"));
        assertFalse(badUriEx.getMessage().contains("private"));

        // Explicit loopback literals (localhost, 127.0.0.1, [::1]) are accepted for local HTTP tests
        assertEquals("http://localhost:8080/v1/chat/completions", RealLlmConfig.fromEnv(Map.of(
                RealLlmConfig.ENV_BASE_URL, "http://localhost:8080/v1",
                RealLlmConfig.ENV_MODEL, "qwen-plus",
                RealLlmConfig.ENV_API_KEY, TEST_API_KEY)).chatCompletionsUri().toString());
        assertEquals("http://[::1]:8080/v1/chat/completions", RealLlmConfig.fromEnv(Map.of(
                RealLlmConfig.ENV_BASE_URL, "http://[::1]:8080/v1",
                RealLlmConfig.ENV_MODEL, "qwen-plus",
                RealLlmConfig.ENV_API_KEY, TEST_API_KEY)).chatCompletionsUri().toString());

        // HTTPS Bailian URL normalized cleanly & toString redacts BOTH key and full URL path
        RealLlmConfig bailian = RealLlmConfig.fromEnv(Map.of(
                RealLlmConfig.ENV_BASE_URL, "https://dashscope.aliyuncs.com/compatible-mode/v1/",
                RealLlmConfig.ENV_MODEL, "qwen-plus",
                RealLlmConfig.ENV_API_KEY, TEST_API_KEY));
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
                bailian.chatCompletionsUri().toString());
        assertFalse(bailian.toString().contains(TEST_API_KEY));
        assertFalse(bailian.toString().contains("/compatible-mode/v1/chat/completions"));
        assertTrue(bailian.toString().contains("[REDACTED]"));
        // Empty or null ToolDefinitions must be rejected at model construction
        assertThrows(IllegalArgumentException.class,
                () -> new OpenAiCompatibleChatModel(bailian, List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new OpenAiCompatibleChatModel(bailian, null));

        try (OpenAiCompatibleChatModel bailianModel = new OpenAiCompatibleChatModel(
                bailian, guardrail.getRegisteredToolDefinitions())) {
            assertFalse(bailianModel.toString().contains(TEST_API_KEY));
            assertFalse(bailianModel.toString().contains("/compatible-mode/v1/chat/completions"));
        }

        // Misspelled CLI args fail fast, never echo raw CLI args, and never fall back to Mock
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBuf, true, StandardCharsets.UTF_8);
        IllegalArgumentException badMode = assertThrows(IllegalArgumentException.class, () ->
                OrderAssistantDemoMain.run(new String[]{"--reall-secret-flag"}, Map.of(), out));
        assertFalse(badMode.getMessage().contains("reall-secret-flag"));
        IllegalArgumentException badQuestion = assertThrows(IllegalArgumentException.class, () ->
                OrderAssistantDemoMain.run(new String[]{"--real", "--secret-opt"}, Map.of(), out));
        assertFalse(badQuestion.getMessage().contains("secret-opt"));
        assertThrows(IllegalArgumentException.class, () ->
                OrderAssistantDemoMain.run(new String[]{"--real"}, Map.of(), out));
        assertEquals(0, outBuf.size(), "Failed CLI/config checks must not execute Mock demos");

        // No-arg default Mock mode runs completely offline with empty env map
        OrderAssistantDemoMain.run(new String[0], Map.of(), out);
        String mockOutput = outBuf.toString(StandardCharsets.UTF_8);
        assertTrue(mockOutput.contains("Mode: MOCK"));
        assertTrue(mockOutput.contains("Demo 1"));
        assertTrue(mockOutput.contains("Demo 4"));
        assertEquals(4, mockOutput.lines().filter(line -> line.startsWith("Server calls:")).count());

        // Explicit --real mode runs end-to-end against loopback HTTP server
        List<JsonNode> sentMessages = new CopyOnWriteArrayList<>();
        String loopbackBaseUrl = startLoopbackHttpServer((exchange, body) -> {
            JsonNode req = objectMapper.readTree(body);
            sentMessages.add(req.get("messages"));
            boolean hasToolResp = false;
            for (JsonNode m : req.get("messages")) {
                if ("tool".equals(m.get("role").asString())) {
                    hasToolResp = true;
                    break;
                }
            }
            if (!hasToolResp) {
                writeJson(exchange, 200, toolCallsResponseJson("tool_calls", List.of(
                        Map.of("id", "main_call_1", "type", "function",
                                "function", Map.of("name", "query_order",
                                        "arguments", "{\"orderId\":\"10002\"}")))));
            } else {
                writeJson(exchange, 200, contentResponseJson("stop", "订单 10002 已发货，库存 24 件。"));
            }
        });
        ByteArrayOutputStream realBuf = new ByteArrayOutputStream();
        PrintStream realOut = new PrintStream(realBuf, true, StandardCharsets.UTF_8);
        OrderAssistantDemoMain.run(
                new String[]{"--real", "订单 10002 发货了吗？"},
                Map.of(
                        RealLlmConfig.ENV_BASE_URL, loopbackBaseUrl,
                        RealLlmConfig.ENV_MODEL, "qwen-plus",
                        RealLlmConfig.ENV_API_KEY, TEST_API_KEY),
                realOut);
        String realOutput = realBuf.toString(StandardCharsets.UTF_8);
        JsonNode firstTurn = sentMessages.getFirst();
        assertEquals("system", firstTurn.get(0).get("role").asString());
        assertEquals(OrderAssistantDemoMain.REAL_SYSTEM_PROMPT, firstTurn.get(0).get("content").asString());
        assertEquals("订单 10002 发货了吗？", firstTurn.get(1).get("content").asString());
        assertTrue(realOutput.contains("Server calls: order=1, logistics=0, inventory=0"));
        assertTrue(realOutput.contains("Mode: REAL LLM"));
        assertTrue(realOutput.contains("订单助手答复"));
        assertTrue(realOutput.contains("订单 10002 尚未发货"));
        assertFalse(realOutput.contains("暂时无法确认库存"));
        assertFalse(realOutput.contains("库存 24 件"));
        assertFalse(realOutput.contains(TEST_API_KEY));
        assertFalse(realOutput.contains("/v1/chat/completions"));
        assertNotEquals(-1, realOutput.indexOf("Channel reused: true"));
    }

    @Test
    void slowSecondHttpTurnShouldLeaveTheOrderAndSkipDownstreamCalls() throws Exception {
        AtomicInteger turns = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        String baseUrl = startLoopbackHttpServer((exchange, body) -> {
            if (turns.incrementAndGet() == 1) {
                writeJson(exchange, 200, toolCallsResponseJson("tool_calls", List.of(
                        Map.of("id", "first", "type", "function", "function",
                                Map.of("name", "query_order", "arguments", "{\"orderId\":\"10001\"}")))));
            } else {
                awaitQuietly(release, 5);
                writeJson(exchange, 200, contentResponseJson("stop", "库存 24 件。"));
            }
        });
        var config = new RealLlmConfig(baseUrl, "qwen-plus", TEST_API_KEY, Duration.ofSeconds(3), Duration.ofSeconds(8));
        try (var model = new OpenAiCompatibleChatModel(config, guardrail.getRegisteredToolDefinitions())) {
            try {
                var result = new OrderQueryOrchestrator(guardrail, 3000).execute("slow-model", "订单 10001", model,
                        new ReadOnlyToolGuardrail.TaskBudget(5, Duration.ofSeconds(2)));
                assertEquals(2, turns.get());
                assertEquals(1, localServices.getOrderCallCount());
                assertEquals(0, localServices.getInventoryCallCount());
                assertEquals(0, localServices.getLogisticsCallCount());
                assertEquals("DEADLINE_EXCEEDED", result.errors().getFirst().code());
                assertTrue(result.missing().isEmpty());
                assertEquals("本次查询超时。订单 10001 已发货，运单号 TRK-9001。", result.finalSummary());
                assertFalse(result.toString().contains("库存 24 件"));
            } finally {
                release.countDown();
            }
        }
    }

    private String startLoopbackHttpServer(ExchangeHandler handler) throws IOException {
        if (httpServer != null) {
            httpServer.stop(0);
        }
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/v1/chat/completions", exchange -> {
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                handler.handle(exchange, body);
            } catch (Exception e) {
                writeJsonUnchecked(exchange, 500, "{\"error\":\"test handler exception\"}");
            }
        });
        httpServer.start();
        return "http://127.0.0.1:" + httpServer.getAddress().getPort() + "/v1";
    }

    @FunctionalInterface
    private interface ExchangeHandler {
        void handle(HttpExchange exchange, String body) throws IOException;
    }

    private String toolCallsResponseJson(String finishReason, List<Map<String, Object>> toolCalls) {
        return objectMapper.writeValueAsString(Map.of(
                "choices", List.of(Map.of(
                        "finish_reason", finishReason,
                        "message", Map.of(
                                "role", "assistant",
                                "content", "",
                                "tool_calls", toolCalls)))));
    }

    private String contentResponseJson(String finishReason, String content) {
        return objectMapper.writeValueAsString(Map.of(
                "choices", List.of(Map.of(
                        "finish_reason", finishReason,
                        "message", Map.of(
                                "role", "assistant",
                                "content", content)))));
    }

    private void writeJson(HttpExchange exchange, int status, String json) {
        writeJsonUnchecked(exchange, status, json);
    }

    private void writeJsonUnchecked(HttpExchange exchange, int status, String json) {
        try {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write loopback HTTP response", e);
        }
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
