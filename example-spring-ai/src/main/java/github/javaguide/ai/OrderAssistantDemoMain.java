package github.javaguide.ai;

import github.javaguide.ai.order.api.AsyncInventoryService;
import github.javaguide.ai.order.api.AsyncLogisticsService;
import github.javaguide.ai.order.api.InventoryService;
import github.javaguide.ai.order.api.LogisticsService;
import github.javaguide.ai.order.llm.OpenAiCompatibleChatModel;
import github.javaguide.ai.order.llm.RealLlmConfig;
import github.javaguide.ai.order.llm.RealLlmException;
import github.javaguide.ai.order.orchestrator.OrderQueryOrchestrator;
import github.javaguide.ai.order.orchestrator.ScriptedOrderChatModel;
import github.javaguide.ai.order.server.DemoSessions;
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
import org.springframework.ai.tool.ToolCallback;

import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.util.Collection;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Self-contained local demo supporting two explicit modes:
 * <ul>
 *   <li>No arguments (default): offline Mock mode running 4 scripted scenarios with zero external
 *       network calls and no API key required.</li>
 *   <li>{@code --real [中文问题]}: runs a single real Q&amp;A against an OpenAI-compatible Chat
 *       Completions endpoint configured via {@code RPC_AI_BASE_URL}, {@code RPC_AI_MODEL}, and
 *       {@code RPC_AI_API_KEY}, backed by shared local loopback Netty RPC services and read-only
 *       guardrails. Fails fast on invalid flags or missing config; never falls back to Mock.</li>
 * </ul>
 */
public final class OrderAssistantDemoMain {

    public static final String DEFAULT_REAL_QUESTION = "订单 10001 发货了吗？还有库存吗？";

    public static final String REAL_SYSTEM_PROMPT = """
            你是订单只读查询助手，只能调用提供的三个只读工具回答用户问题：
            1. 必须先调用 query_order 查询订单。
            2. 若 query_order 失败或无权限，不要再调用物流或库存工具，直接如实告知失败原因。
            3. 用户只问是否发货或运单号时，根据订单状态和 trackingNo 直接回答，不再调用工具。
            4. 仅在用户询问物流进度或包裹去向时，用订单返回的 trackingNo 调用 query_logistics。未发货或没有运单号时不要查物流。
            5. 仅在用户询问库存或想再买同款时，用订单返回的 skuId 调用 query_inventory。未发货也可以查库存。
            6. 如果物流和库存都需要查且都能查，在同一轮提出两个调用。
            7. 最后仅依据工具返回的真实结果用简洁中文总结，严禁编造任何订单、物流或库存数据。
            """;

    private static final String USAGE =
            "Usage: OrderAssistantDemoMain                (offline Mock demos)\n"
                    + "   or: OrderAssistantDemoMain --real [中文问题] (real LLM mode; requires "
                    + RealLlmConfig.ENV_BASE_URL + ", "
                    + RealLlmConfig.ENV_MODEL + ", "
                    + RealLlmConfig.ENV_API_KEY + ")";

    private OrderAssistantDemoMain() {
    }

    public static void main(String[] args) {
        try {
            run(args, System.getenv(), System.out);
        } catch (IllegalArgumentException | RealLlmException | IllegalStateException e) {
            System.err.println("Error: " + e.getMessage());
            if (e instanceof IllegalArgumentException) {
                System.err.println(USAGE);
            }
            System.exit(1);
        }
    }

    public static void run(String[] args, Map<String, String> env, PrintStream out) {
        CliOptions options = CliOptions.parse(args);
        if (options.realMode()) {
            RealLlmConfig config = RealLlmConfig.fromEnv(env);
            runRealOnce(config, options.question(), out);
        } else {
            runMockDemos(out);
        }
    }

    static void runRealOnce(RealLlmConfig config, String question, PrintStream out) {
        try (LocalDemoRuntime runtime = LocalDemoRuntime.start();
             OpenAiCompatibleChatModel chatModel = new OpenAiCompatibleChatModel(
                     config, runtime.guardrail.getRegisteredToolDefinitions())) {
            out.println("Mode: REAL LLM (" + config + ")");
            out.println("Connected to local NettyRpcServer " + runtime.boundAddress
                    + ", channelId=" + runtime.initialChannelId);
            out.println("Question: " + question);

            OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(runtime.guardrail, 3000L);
            OrderQueryOrchestrator.OrderAggregationResult result = orchestrator.execute(
                    "real-qa-1", REAL_SYSTEM_PROMPT, question,
                    chatModel, new ReadOnlyToolGuardrail.TaskBudget(5));

            out.println("\n=== 订单助手答复（依据本机 RPC 查询结果） ===");
            out.println(result.finalSummary());
            out.println("\nStructured Result: " + result);
            printServerCalls(runtime, out);

            String finalChannelId = runtime.currentChannelId();
            out.println("Channel reused: " + runtime.initialChannelId.equals(finalChannelId)
                    + " (channelId=" + finalChannelId + ")");

            out.println("\n=== Redacted Audit Log ===");
            runtime.guardrail.getAuditRecords().forEach(out::println);
        }
    }

    private static void printServerCalls(LocalDemoRuntime runtime, PrintStream out) {
        out.printf("Server calls: order=%d, logistics=%d, inventory=%d%n",
                runtime.localServices.getOrderCallCount(),
                runtime.localServices.getLogisticsCallCount(),
                runtime.localServices.getInventoryCallCount());
    }

    private static void printDemoResult(LocalDemoRuntime runtime, PrintStream out,
                                        OrderQueryOrchestrator.OrderAggregationResult result) {
        out.println("Summary: " + result.finalSummary());
        out.println("Result: " + result);
        printServerCalls(runtime, out);
    }

    static void runMockDemos(PrintStream out) {
        CountDownLatch releaseDemoTimeout = new CountDownLatch(1);
        try (LocalDemoRuntime runtime = LocalDemoRuntime.start()) {
            out.println("Mode: MOCK (offline, no external network calls)");
            out.println("Connected to local NettyRpcServer " + runtime.boundAddress
                    + ", channelId=" + runtime.initialChannelId);

            OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(runtime.guardrail, 300L);
            ScriptedOrderChatModel model = new ScriptedOrderChatModel();

            out.println("\n=== Demo 1: 正常订单 10001（同连接并行物流+库存） ===");
            OrderQueryOrchestrator.OrderAggregationResult normal = orchestrator.execute(
                    "demo-10001", "订单 10001 发货了吗？还有库存吗？",
                    model, new ReadOnlyToolGuardrail.TaskBudget(5));
            printDemoResult(runtime, out, normal);

            runtime.localServices.resetCounters();
            out.println("\n=== Demo 2: 未发货订单 10002（跳过物流，保留库存） ===");
            OrderQueryOrchestrator.OrderAggregationResult unshipped = orchestrator.execute(
                    "demo-10002", "订单 10002 发货了吗？还有库存吗？",
                    model, new ReadOnlyToolGuardrail.TaskBudget(5));
            printDemoResult(runtime, out, unshipped);

            runtime.localServices.resetCounters();
            out.println("\n=== Demo 3: 跨用户订单 20001（服务端拒绝越权） ===");
            OrderQueryOrchestrator.OrderAggregationResult crossUser = orchestrator.execute(
                    "demo-20001", "订单 20001 发货了吗？还有库存吗？",
                    model, new ReadOnlyToolGuardrail.TaskBudget(5));
            printDemoResult(runtime, out, crossUser);

            runtime.localServices.resetCounters();
            runtime.localServices.setHooks(() -> {
                try {
                    releaseDemoTimeout.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, null);
            out.println("\n=== Demo 4: 物流分支超时（保留订单与库存，物流未知） ===");
            OrderQueryOrchestrator.OrderAggregationResult timedOut = orchestrator.execute(
                    "demo-timeout", "订单 10001 发货了吗？还有库存吗？",
                    model, new ReadOnlyToolGuardrail.TaskBudget(5));
            printDemoResult(runtime, out, timedOut);

            String finalChannelId = runtime.currentChannelId();
            out.println("\nChannel reused across all demos: "
                    + runtime.initialChannelId.equals(finalChannelId) + " (channelId=" + finalChannelId + ")");

            out.println("\n=== Redacted Audit Log ===");
            runtime.guardrail.getAuditRecords().forEach(out::println);
        } finally {
            releaseDemoTimeout.countDown();
        }
    }

    /**
     * Registers synchronous RPC tools for the order assistant and requires the exact default set of
     * three read-only bindings (no missing, duplicated, extra, or substituted interfaces/methods).
     */
    public static Map<String, ToolCallback> registerOrderAssistantTools(
            RpcClientProxy proxy, Collection<RpcToolRegistrar.ToolBinding> bindings) {
        var expected = RpcToolRegistrar.ORDER_ASSISTANT_BINDINGS.values();
        if (expected.size() != 3 || bindings == null
                || bindings.size() != expected.size() || !bindings.containsAll(expected)) {
            throw new IllegalArgumentException(
                    "Order assistant requires the exact default bindings for "
                            + RpcToolRegistrar.ORDER_ASSISTANT_BINDINGS.keySet());
        }
        return RpcToolRegistrar.register(proxy, expected);
    }

    /** Shared local loopback Netty RPC server, client, proxies, tools, and guardrail runtime. */
    static final class LocalDemoRuntime implements AutoCloseable {
        final LocalOrderServices localServices;
        final NettyRpcServer server;
        final NettyRpcClient client;
        final InetSocketAddress boundAddress;
        final String initialChannelId;
        final ReadOnlyToolGuardrail guardrail;

        private LocalDemoRuntime(LocalOrderServices localServices,
                                 NettyRpcServer server,
                                 NettyRpcClient client,
                                 InetSocketAddress boundAddress,
                                 String initialChannelId,
                                 ReadOnlyToolGuardrail guardrail) {
            this.localServices = localServices;
            this.server = server;
            this.client = client;
            this.boundAddress = boundAddress;
            this.initialChannelId = initialChannelId;
            this.guardrail = guardrail;
        }

        static LocalDemoRuntime start() {
            LocalOrderServices localServices = new LocalOrderServices();
            return start(localServices, localServices.sessions, 20, 60_000L);
        }

        static LocalDemoRuntime start(DemoSessions sessions, int maxCallsPerWindow, long windowMillis) {
            return start(new LocalOrderServices(), sessions, maxCallsPerWindow, windowMillis);
        }

        private static LocalDemoRuntime start(LocalOrderServices localServices,
                                              DemoSessions sessions,
                                              int maxCallsPerWindow,
                                              long windowMillis) {
            NettyRpcServer server = new NettyRpcServer(
                    new DefaultServiceProvider(), RpcServerExecutorConfig.of(4, 4, 32));
            localServices.registerAll(server);
            NettyRpcClient client = null;
            try {
                InetSocketAddress boundAddress = server.startLocal("127.0.0.1", 0, sessions::authenticate);
                Properties clientProps = new Properties();
                clientProps.setProperty("rpc.request.timeout-millis", "5000");
                client = new NettyRpcClient(RpcClientConfig.from(clientProps), req -> boundAddress);

                Channel sharedChannel = client.getChannel(boundAddress);
                String initialChannelId = sharedChannel.id().asShortText();

                AuditingRpcTransport transport = new AuditingRpcTransport(sessions.first.bind(client));
                RpcClientProxy proxy = new RpcClientProxy(
                        transport, RpcServiceConfig.builder().group("").version("").build());

                Map<String, ToolCallback> toolCallbacks = registerOrderAssistantTools(
                        proxy, RpcToolRegistrar.ORDER_ASSISTANT_BINDINGS.values());
                ReadOnlyToolGuardrail guardrail = new ReadOnlyToolGuardrail(
                        toolCallbacks,
                        proxy.getAsyncProxy(AsyncLogisticsService.class, LogisticsService.class),
                        proxy.getAsyncProxy(AsyncInventoryService.class, InventoryService.class),
                        transport,
                        sessions.first.principal(),
                        maxCallsPerWindow,
                        windowMillis);
                return new LocalDemoRuntime(
                        localServices, server, client, boundAddress, initialChannelId, guardrail);
            } catch (RuntimeException e) {
                if (client != null) {
                    client.close();
                }
                server.close();
                throw e;
            }
        }

        String currentChannelId() {
            return client.getChannel(boundAddress).id().asShortText();
        }

        @Override
        public void close() {
            localServices.clearHooks();
            client.close();
            server.close();
        }
    }

    public record CliOptions(boolean realMode, String question) {
        public static CliOptions parse(String[] args) {
            if (args == null || args.length == 0) {
                return new CliOptions(false, null);
            }
            if (!"--real".equals(args[0])) {
                throw new IllegalArgumentException(
                        "Unsupported CLI mode. Only no-arg Mock mode or '--real [question]' is supported.");
            }
            if (args.length == 1) {
                return new CliOptions(true, DEFAULT_REAL_QUESTION);
            }
            if (args.length > 2) {
                throw new IllegalArgumentException(
                        "Too many arguments for --real mode. Wrap the question in quotes as a single argument.");
            }
            String question = args[1];
            if (question == null || question.isBlank() || question.startsWith("-")) {
                throw new IllegalArgumentException("Invalid question argument for --real mode.");
            }
            return new CliOptions(true, question.trim());
        }
    }
}
