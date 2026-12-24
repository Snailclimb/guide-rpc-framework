package github.javaguide.registry.nacos;

import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.exception.RpcException;
import github.javaguide.extension.ExtensionLoader;
import github.javaguide.registry.ServiceDiscovery;
import github.javaguide.registry.ServiceRegistry;
import github.javaguide.remoting.dto.RpcRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NacosRegistryTest {
    private final InetSocketAddress first = new InetSocketAddress("127.0.0.1", 9998);
    private final InetSocketAddress second = new InetSocketAddress("127.0.0.1", 9999);
    private final RpcRequest request = RpcRequest.builder().interfaceName("demo.Hello")
            .group("分组/a").version("v:1").build();

    @Test
    void shouldShareTheSpiInstanceWithoutOpeningAConnection() {
        ServiceRegistry registry = ExtensionLoader.getExtensionLoader(ServiceRegistry.class).getExtension("nacos");
        assertInstanceOf(NacosRegistry.class, registry);
        assertSame(registry, ExtensionLoader.getExtensionLoader(ServiceDiscovery.class).getExtension("nacos"));
        registry.close();
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void shouldValidateRoutingOnlyOnDiscoveryAndCacheTheFirstValidStrategy() {
        String key = "rpc.loadbalance";
        String previous = System.setProperty(key, "unknown");
        try {
            List<String> calls = new ArrayList<>();
            NacosRegistry registry = stub((proxy, method, args) -> {
                calls.add(method.getName());
                return method.getName().equals("selectInstances") ? List.of() : null;
            });
            registry.registerService(request.getRpcServiceName(), first);
            RpcException invalid = assertThrows(RpcException.class, () -> registry.lookupService(request));
            assertEquals(RpcStatusCode.INVALID_ARGUMENT, invalid.getStatusCode());
            assertTrue(invalid.getMessage().contains(key));
            assertEquals(List.of("registerInstance"), calls);

            System.setProperty(key, "random");
            assertEquals(RpcStatusCode.NOT_FOUND,
                    assertThrows(RpcException.class, () -> registry.lookupService(request)).getStatusCode());
            System.setProperty(key, "unknown");
            assertEquals(RpcStatusCode.NOT_FOUND,
                    assertThrows(RpcException.class, () -> registry.lookupService(request)).getStatusCode());
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }

    @Test
    void shouldUseTheSameSafeKeyForRegistrationAndSubscribedLookup() {
        List<String> names = new ArrayList<>();
        NacosRegistry registry = stub((proxy, method, args) -> {
            names.add((String) args[0]);
            if (method.getName().equals("registerInstance")) {
                assertEquals("127.0.0.1", args[1]);
                assertEquals(9998, args[2]);
                return null;
            }
            assertEquals("selectInstances", method.getName());
            assertEquals(true, args[1]);
            assertEquals(true, args[2]);
            Instance instance = new Instance();
            instance.setIp("127.0.0.1");
            instance.setPort(9998);
            return List.of(instance);
        });
        registry.registerService(request.getRpcServiceName(), first);
        assertEquals(first, registry.lookupService(request));
        assertEquals(names.get(0), names.get(1));
        assertTrue(names.getFirst().matches("rpc-[A-Za-z0-9_-]+"));
        assertNotEquals(names.getFirst(), NacosRegistry.serviceName(request.getRpcServiceName() + "x"));
    }

    @Test
    void shouldWithdrawOnlyTheRequestedAddressAndCloseOnce() {
        List<String> calls = new ArrayList<>();
        NacosRegistry registry = stub((proxy, method, args) -> {
            calls.add(method.getName() + (args == null ? "" : ":" + args[2]));
            return null;
        });
        registry.registerService("one", first);
        registry.registerService("one", first);
        registry.registerService("two", second);
        assertEquals(RpcStatusCode.ALREADY_EXISTS, assertThrows(RpcException.class,
                () -> registry.registerService("one", second)).getStatusCode());
        registry.unregisterServices(second);
        registry.unregisterServices(second);
        assertEquals(List.of("registerInstance:9998", "registerInstance:9999",
                "deregisterInstance:9999"), calls);
        registry.close();
        registry.close();
        assertEquals(List.of("deregisterInstance:9998", "shutDown"), calls.subList(3, calls.size()));
    }

    @Test
    void shouldRetryFailedRegistrationAndDistinguishLookupFailureFromEmptyResults() {
        List<String> calls = new ArrayList<>();
        NacosRegistry registry = stub((proxy, method, args) -> {
            calls.add(method.getName());
            return switch (calls.size()) {
                case 1, 4 -> throw new NacosException(500, "unavailable");
                case 2, 3 -> null;
                default -> List.of();
            };
        });
        assertEquals(RpcStatusCode.UNAVAILABLE, assertThrows(RpcException.class,
                () -> registry.registerService("one", first)).getStatusCode());
        registry.registerService("one", first);
        assertEquals(List.of("registerInstance", "deregisterInstance", "registerInstance"), calls);
        assertEquals(RpcStatusCode.UNAVAILABLE, assertThrows(RpcException.class,
                () -> registry.lookupService(request)).getStatusCode());
        assertEquals(RpcStatusCode.NOT_FOUND, assertThrows(RpcException.class,
                () -> registry.lookupService(request)).getStatusCode());
    }

    private static NacosRegistry stub(InvocationHandler handler) {
        return new NacosRegistry((NamingService) Proxy.newProxyInstance(
                NamingService.class.getClassLoader(), new Class<?>[]{NamingService.class}, handler));
    }
}
