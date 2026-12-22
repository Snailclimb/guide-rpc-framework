package github.javaguide.ai;

import github.javaguide.ai.order.api.AsyncInventoryService;
import github.javaguide.ai.order.api.AsyncLogisticsService;
import github.javaguide.ai.order.api.InventoryService;
import github.javaguide.ai.order.api.LogisticsService;
import github.javaguide.ai.order.api.OrderService;
import github.javaguide.ai.order.orchestrator.OrderQueryOrchestrator;
import github.javaguide.ai.order.orchestrator.ScriptedOrderChatModel;
import github.javaguide.ai.order.server.LocalOrderServices;
import github.javaguide.ai.order.tool.AuditingRpcTransport;
import github.javaguide.ai.order.tool.OrderQueryTools;
import github.javaguide.ai.order.tool.ReadOnlyToolGuardrail;
import github.javaguide.config.RpcClientConfig;
import github.javaguide.config.RpcServerExecutorConfig;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.provider.impl.ZkServiceProviderImpl;
import github.javaguide.proxy.RpcClientProxy;
import github.javaguide.remoting.transport.netty.client.NettyRpcClient;
import github.javaguide.remoting.transport.netty.server.NettyRpcServer;
import io.netty.channel.Channel;

import java.net.InetSocketAddress;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Self-contained local demo for Phase 2 (02 -> 07A -> 06):
 * starts Order/Logistics/Inventory RPC services on one loopback Netty server, connects over one
 * reused Netty {@link Channel}, and drives read-only Spring AI tools with a deterministic scripted
 * model.
 */
public final class OrderAssistantDemoMain {

    private OrderAssistantDemoMain() {
    }

    public static void main(String[] args) {
        LocalOrderServices localServices = new LocalOrderServices();
        NettyRpcServer server = new NettyRpcServer(
                new ZkServiceProviderImpl(), RpcServerExecutorConfig.of(4, 4, 32));
        localServices.registerAll(server);

        NettyRpcClient client = null;
        CountDownLatch releaseDemoTimeout = new CountDownLatch(1);
        try {
            InetSocketAddress boundAddress = server.startLocal("127.0.0.1", 0);
            Properties clientProps = new Properties();
            clientProps.setProperty("rpc.request.timeout-millis", "5000");
            client = new NettyRpcClient(RpcClientConfig.from(clientProps), req -> boundAddress);

            Channel sharedChannel = client.getChannel(boundAddress);
            String initialChannelId = sharedChannel.id().asShortText();
            System.out.println("Connected to local NettyRpcServer " + boundAddress
                    + ", channelId=" + initialChannelId);

            AuditingRpcTransport transport = new AuditingRpcTransport(client);
            RpcClientProxy proxy = new RpcClientProxy(
                    transport, RpcServiceConfig.builder().group("").version("").build());

            OrderService orderService = proxy.getProxy(OrderService.class);
            LogisticsService logisticsService = proxy.getProxy(LogisticsService.class);
            InventoryService inventoryService = proxy.getProxy(InventoryService.class);
            AsyncLogisticsService asyncLogistics = proxy.getAsyncProxy(
                    AsyncLogisticsService.class, LogisticsService.class);
            AsyncInventoryService asyncInventory = proxy.getAsyncProxy(
                    AsyncInventoryService.class, InventoryService.class);

            OrderQueryTools tools = new OrderQueryTools(orderService, logisticsService, inventoryService);
            ReadOnlyToolGuardrail guardrail = new ReadOnlyToolGuardrail(
                    tools.buildToolCallbacks(),
                    asyncLogistics,
                    asyncInventory,
                    transport,
                    LocalOrderServices.FIXED_PRINCIPAL,
                    20,
                    60_000L);
            OrderQueryOrchestrator orchestrator = new OrderQueryOrchestrator(guardrail, 300L);
            ScriptedOrderChatModel model = new ScriptedOrderChatModel();

            System.out.println("\n=== Demo 1: 正常订单 10001（同连接并行物流+库存） ===");
            OrderQueryOrchestrator.OrderAggregationResult normal = orchestrator.execute(
                    "demo-10001", "订单 10001 发货了吗？还有库存吗？",
                    model, new ReadOnlyToolGuardrail.TaskBudget(5));
            System.out.println("Summary: " + normal.finalSummary());
            System.out.println("Result: " + normal);
            System.out.printf("Server calls: order=%d, logistics=%d, inventory=%d%n",
                    localServices.getOrderCallCount(),
                    localServices.getLogisticsCallCount(),
                    localServices.getInventoryCallCount());

            localServices.resetCounters();
            System.out.println("\n=== Demo 2: 未发货订单 10002（跳过物流，保留库存） ===");
            OrderQueryOrchestrator.OrderAggregationResult unshipped = orchestrator.execute(
                    "demo-10002", "订单 10002 发货了吗？还有库存吗？",
                    model, new ReadOnlyToolGuardrail.TaskBudget(5));
            System.out.println("Summary: " + unshipped.finalSummary());
            System.out.println("Result: " + unshipped);
            System.out.printf("Server calls: order=%d, logistics=%d, inventory=%d%n",
                    localServices.getOrderCallCount(),
                    localServices.getLogisticsCallCount(),
                    localServices.getInventoryCallCount());

            localServices.resetCounters();
            System.out.println("\n=== Demo 3: 跨用户订单 20001（服务端拒绝越权） ===");
            OrderQueryOrchestrator.OrderAggregationResult crossUser = orchestrator.execute(
                    "demo-20001", "订单 20001 发货了吗？还有库存吗？",
                    model, new ReadOnlyToolGuardrail.TaskBudget(5));
            System.out.println("Summary: " + crossUser.finalSummary());
            System.out.println("Result: " + crossUser);
            System.out.printf("Server calls: order=%d, logistics=%d, inventory=%d%n",
                    localServices.getOrderCallCount(),
                    localServices.getLogisticsCallCount(),
                    localServices.getInventoryCallCount());

            localServices.resetCounters();
            localServices.setHooks(() -> {
                try {
                    releaseDemoTimeout.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, null);
            System.out.println("\n=== Demo 4: 物流分支超时（保留订单与库存，物流未知） ===");
            OrderQueryOrchestrator.OrderAggregationResult timedOut = orchestrator.execute(
                    "demo-timeout", "订单 10001 发货了吗？还有库存吗？",
                    model, new ReadOnlyToolGuardrail.TaskBudget(5));
            System.out.println("Summary: " + timedOut.finalSummary());
            System.out.println("Result: " + timedOut);

            String finalChannelId = client.getChannel(boundAddress).id().asShortText();
            System.out.println("\nChannel reused across all demos: "
                    + initialChannelId.equals(finalChannelId) + " (channelId=" + finalChannelId + ")");

            System.out.println("\n=== Redacted Audit Log ===");
            guardrail.getAuditRecords().forEach(System.out::println);
        } finally {
            releaseDemoTimeout.countDown();
            localServices.clearHooks();
            if (client != null) {
                client.close();
            }
            server.close();
        }
    }
}
