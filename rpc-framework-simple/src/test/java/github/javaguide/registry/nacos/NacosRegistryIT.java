package github.javaguide.registry.nacos;

import github.javaguide.config.CustomShutdownHook;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.exception.RpcException;
import github.javaguide.registry.RegistryExtensions;
import github.javaguide.registry.zk.util.CuratorUtils;
import github.javaguide.remoting.dto.RpcRequest;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** Explicitly run with -Dtest=NacosRegistryIT -Drpc.registry.type=nacos against a test server. */
class NacosRegistryIT {
    @Test
    void shouldFollowTwoIndependentProvidersThroughSubscriptionAndShutdown() throws Exception {
        NacosRegistry consumer = assertInstanceOf(NacosRegistry.class, RegistryExtensions.discovery());
        assertSame(consumer, RegistryExtensions.registry());
        NacosRegistry second = new NacosRegistry();
        RpcRequest request = RpcRequest.builder().interfaceName("demo.HelloService")
                .group("test/" + UUID.randomUUID()).version("版本:1").build();
        String key = request.getRpcServiceName();
        InetSocketAddress firstAddress = new InetSocketAddress("127.0.0.1", 9998);
        InetSocketAddress secondAddress = new InetSocketAddress("127.0.0.1", 9999);
        try {
            assertMissing(consumer, request);
            consumer.registerService(key, firstAddress);
            await(() -> consumer.addresses(key).size() == 1);
            assertEquals(firstAddress, consumer.lookupService(request));
            second.registerService(key, secondAddress);
            await(() -> consumer.addresses(key).stream().sorted().toList()
                    .equals(List.of("127.0.0.1:9998", "127.0.0.1:9999")));
            assertEquals(consumer.lookupService(request), consumer.lookupService(request));

            CustomShutdownHook.getCustomShutdownHook().clearRegistry(firstAddress);
            await(() -> consumer.addresses(key).equals(List.of("127.0.0.1:9999")));
            assertEquals(secondAddress, consumer.lookupService(request));
            second.close();
            await(() -> consumer.addresses(key).isEmpty());
            assertMissing(consumer, request);
            assertNull(CuratorUtils.getExistingZkClient());
        } finally {
            second.close();
            consumer.close();
        }
    }

    private static void assertMissing(NacosRegistry consumer, RpcRequest request) {
        assertEquals(RpcStatusCode.NOT_FOUND, assertThrows(RpcException.class,
                () -> consumer.lookupService(request)).getStatusCode());
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 15_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timed out waiting for the Nacos subscription");
            Thread.sleep(100);
        }
    }
}
