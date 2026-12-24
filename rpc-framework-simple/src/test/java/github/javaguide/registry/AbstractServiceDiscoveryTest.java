package github.javaguide.registry;

import github.javaguide.exception.RpcException;
import github.javaguide.loadbalance.loadbalancer.ConsistentHashLoadBalanceNew;
import github.javaguide.loadbalance.loadbalancer.RandomLoadBalance;
import github.javaguide.remoting.dto.RpcRequest;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AbstractServiceDiscoveryTest {

    @Test
    void shouldDefaultToConsistentHashAndPreferSystemPropertyOverClientFile() {
        Properties file = new Properties();
        Properties system = new Properties();
        assertInstanceOf(ConsistentHashLoadBalanceNew.class,
                AbstractServiceDiscovery.configuredLoadBalance(null, system));
        file.setProperty("rpc.loadbalance", "random");
        var random = AbstractServiceDiscovery.configuredLoadBalance(file, system);
        assertInstanceOf(RandomLoadBalance.class, random);
        var candidates = List.of("127.0.0.1:9998", "127.0.0.1:9999");
        assertTrue(candidates.contains(random.selectServiceAddress(candidates, RpcRequest.builder().build())));

        system.setProperty("rpc.loadbalance", " Consistent-Hash ");
        assertInstanceOf(ConsistentHashLoadBalanceNew.class,
                AbstractServiceDiscovery.configuredLoadBalance(file, system));
    }

    @Test
    void shouldParseIpv4AndIpv6ProviderAddresses() {
        assertEquals(new InetSocketAddress("127.0.0.1", 9998),
                AbstractServiceDiscovery.parseServiceAddress("127.0.0.1:9998"));
        assertEquals(new InetSocketAddress("::1", 9998),
                AbstractServiceDiscovery.parseServiceAddress("::1:9998"));
    }

    @Test
    void shouldRejectMalformedOrOutOfRangeProviderAddress() {
        assertThrows(RpcException.class,
                () -> AbstractServiceDiscovery.parseServiceAddress("127.0.0.1:not-a-port"));
        assertThrows(RpcException.class,
                () -> AbstractServiceDiscovery.parseServiceAddress("127.0.0.1:70000"));
    }
}
