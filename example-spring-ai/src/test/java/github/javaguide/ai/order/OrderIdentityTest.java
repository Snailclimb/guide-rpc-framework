package github.javaguide.ai.order;

import github.javaguide.ai.order.api.AsyncLogisticsService;
import github.javaguide.ai.order.api.InventoryService;
import github.javaguide.ai.order.api.LogisticsService;
import github.javaguide.ai.order.api.OrderService;
import github.javaguide.ai.order.server.DemoSessions;
import github.javaguide.ai.order.server.LocalOrderServices;
import github.javaguide.config.RpcClientConfig;
import github.javaguide.config.RpcServerExecutorConfig;
import github.javaguide.context.RpcContext;
import github.javaguide.exception.RpcRemoteException;
import github.javaguide.provider.impl.DefaultServiceProvider;
import github.javaguide.proxy.RpcClientProxy;
import github.javaguide.remoting.transport.netty.client.NettyRpcClient;
import github.javaguide.remoting.transport.netty.server.NettyRpcServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static github.javaguide.enums.RpcStatusCode.PERMISSION_DENIED;
import static github.javaguide.enums.RpcStatusCode.UNAUTHENTICATED;
import static org.junit.jupiter.api.Assertions.*;

class OrderIdentityTest {
    private final LocalOrderServices services = new LocalOrderServices();
    private final NettyRpcServer server = new NettyRpcServer(
            new DefaultServiceProvider(), RpcServerExecutorConfig.of(2, 2, 8));
    private NettyRpcClient client;
    private InetSocketAddress address;

    private void start(DemoSessions sessions) {
        services.registerAll(server);
        address = server.startLocal("127.0.0.1", 0, sessions::authenticate);
        client = new NettyRpcClient(RpcClientConfig.from(new Properties()), req -> address);
    }

    @AfterEach
    void stop() {
        try (server) {
            if (client != null) {
                client.close();
            }
        }
    }

    @Test
    void directRpcRequiresAValidSessionBeforeBusinessDispatch() {
        start(services.sessions);
        try (var ignored = RpcContext.builder().principal("user-2002").build().attach()) {
            var anonymous = new RpcClientProxy(client);
            var forged = new RpcClientProxy(client.withLocalCredential("user-2002"));
            var first = new RpcClientProxy(services.sessions.first.bind(client)).getProxy(OrderService.class);
            for (var proxy : new RpcClientProxy[]{anonymous, forged}) {
                var failure = assertThrows(RpcRemoteException.class,
                        () -> proxy.getProxy(OrderService.class).queryOrder("20001"));
                assertEquals(UNAUTHENTICATED, failure.getStatusCode());
                assertFalse(failure.getMessage().contains("user-2002"));
                assertEquals(UNAUTHENTICATED, assertThrows(RpcRemoteException.class,
                        () -> proxy.getProxy(InventoryService.class).queryInventory("SKU-BOOK-01")).getStatusCode());
            }
            assertEquals(0, services.getOrderCallCount());
            assertEquals(0, services.getInventoryCallCount());
            assertEquals(PERMISSION_DENIED, assertThrows(RpcRemoteException.class,
                    () -> first.queryOrder("20001")).getStatusCode());
            assertEquals(1, services.getOrderCallCount());
            assertEquals("10001", first.queryOrder("10001").getOrderId());
            assertEquals("user-2002", RpcContext.current().getPrincipal());
            assertEquals(UNAUTHENTICATED, assertThrows(RpcRemoteException.class,
                    () -> anonymous.getProxy(LogisticsService.class).queryLogistics("TRK-9001")).getStatusCode());
            assertEquals(0, services.getLogisticsCallCount());
        }
    }

    @Test
    void expiredCredentialIsRejectedBeforeServiceInvocation() {
        var sessions = new DemoSessions(Duration.ZERO);
        start(sessions);
        var expired = new RpcClientProxy(sessions.first.bind(client)).getProxy(OrderService.class);
        assertEquals(UNAUTHENTICATED, assertThrows(RpcRemoteException.class,
                () -> expired.queryOrder("10001")).getStatusCode());
        assertEquals(0, services.getOrderCallCount());
    }

    @Test
    void twoUsersShareOneChannel() throws Exception {
        var bothEntered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var principals = ConcurrentHashMap.<String>newKeySet();
        services.setHooks(() -> {
            bothEntered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Concurrent calls did not overlap");
                }
                principals.add(RpcContext.current().getPrincipal());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }, null);
        start(services.sessions);
        var channel = client.getChannel(address);
        var first = new RpcClientProxy(services.sessions.first.bind(client));
        var second = new RpcClientProxy(services.sessions.second.bind(client));
        var a = first.getAsyncProxy(AsyncLogisticsService.class, LogisticsService.class)
                .queryLogistics("TRK-9001");
        var b = second.getAsyncProxy(AsyncLogisticsService.class, LogisticsService.class)
                .queryLogistics("TRK-OTHER-99");
        try {
            assertTrue(bothEntered.await(3, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        assertEquals("10001", a.get(3, TimeUnit.SECONDS).getOrderId());
        assertEquals("20001", b.get(3, TimeUnit.SECONDS).getOrderId());
        assertEquals(Set.of("user-1001", "user-2002"), principals);
        assertEquals(2, services.getLogisticsCallCount());

        var ordersA = first.getProxy(OrderService.class);
        var ordersB = second.getProxy(OrderService.class);
        assertEquals(PERMISSION_DENIED, assertThrows(RpcRemoteException.class,
                () -> ordersB.queryOrder("10001")).getStatusCode());
        assertEquals(PERMISSION_DENIED, assertThrows(RpcRemoteException.class,
                () -> ordersA.queryOrder("20001")).getStatusCode());
        assertEquals("20001", ordersB.queryOrder("20001").getOrderId());
        assertEquals("10001", ordersA.queryOrder("10001").getOrderId());
        assertEquals(4, services.getOrderCallCount());
        assertSame(channel, client.getChannel(address));
        System.out.println("共享 Channel " + channel.id().asShortText()
                + "，两笔物流查询并发完成，双向越权均返回 PERMISSION_DENIED，随后查自己的订单成功。");
    }
}
