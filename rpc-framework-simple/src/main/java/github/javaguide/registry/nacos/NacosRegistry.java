package github.javaguide.registry.nacos;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.PropertyKeyConst;
import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.NamingService;
import github.javaguide.enums.RpcConfigEnum;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.exception.RpcException;
import github.javaguide.registry.AbstractServiceDiscovery;
import github.javaguide.registry.ServiceRegistry;
import github.javaguide.utils.PropertiesFileUtil;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Both SPI entries resolve to this singleton, including in a combined provider/consumer JVM. */
@Slf4j
public final class NacosRegistry extends AbstractServiceDiscovery implements ServiceRegistry {
    private final Map<String, InetSocketAddress> registrations = new HashMap<>();
    private volatile NamingService client;

    public NacosRegistry() {
    }

    NacosRegistry(NamingService client) {
        this.client = client;
    }

    static String serviceName(String rpcServiceName) {
        return "rpc-" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(rpcServiceName.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public synchronized void registerService(String rpcServiceName, InetSocketAddress address) {
        String name = serviceName(rpcServiceName);
        InetSocketAddress previous = registrations.get(name);
        if (previous != null) {
            if (previous.equals(address)) {
                return;
            }
            // A second single-instance registration on the same connection replaces the first.
            throw new RpcException(RpcStatusCode.ALREADY_EXISTS,
                    "Already publishing " + rpcServiceName + " at " + previous);
        }
        if (address.isUnresolved() || address.getAddress().isAnyLocalAddress() || address.getPort() == 0) {
            throw new RpcException(RpcStatusCode.INVALID_ARGUMENT, "Invalid Nacos provider address: " + address);
        }
        try {
            client().registerInstance(name, address.getAddress().getHostAddress(), address.getPort());
            registrations.put(name, address);
        } catch (NacosException e) {
            // The SDK records an ephemeral registration for reconnect before sending it.
            // Cancel that intent if startup fails, even when the acknowledgement was lost.
            if (client != null) {
                deregister(name, address);
            }
            throw new RpcException(RpcStatusCode.UNAVAILABLE, "Cannot register " + rpcServiceName, e);
        }
    }

    @Override
    protected List<String> addresses(String rpcServiceName) {
        try {
            // Ask the SDK for healthy, enabled instances and keep its subscription active.
            return client().selectInstances(serviceName(rpcServiceName), true, true).stream()
                    .map(instance -> instance.getIp() + ":" + instance.getPort())
                    .distinct().toList();
        } catch (NacosException e) {
            throw new RpcException(RpcStatusCode.UNAVAILABLE, "Cannot discover " + rpcServiceName, e);
        }
    }

    @Override
    public synchronized void unregisterServices(InetSocketAddress address) {
        registrations.entrySet().removeIf(entry -> {
            if (!entry.getValue().equals(address)) {
                return false;
            }
            deregister(entry.getKey(), entry.getValue());
            return true;
        });
    }

    private void deregister(String name, InetSocketAddress address) {
        try {
            client.deregisterInstance(name, address.getAddress().getHostAddress(), address.getPort());
        } catch (NacosException | RuntimeException e) {
            log.warn("Failed to deregister {} at {}", name, address, e);
        }
    }

    @Override
    public synchronized void close() {
        if (client == null) {
            return;
        }
        registrations.forEach(this::deregister);
        registrations.clear();
        try {
            client.shutDown();
        } catch (NacosException e) {
            log.warn("Failed to close Nacos naming client", e);
        } finally {
            client = null;
        }
    }

    private NamingService client() throws NacosException {
        NamingService current = client;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (client == null) {
                client = NacosFactory.createNamingService(properties());
            }
            return client;
        }
    }

    private static Properties properties() {
        Properties file = PropertiesFileUtil.readPropertiesFile(RpcConfigEnum.RPC_CONFIG_PATH.getPropertyValue());
        Properties sdk = new Properties();
        sdk.setProperty(PropertyKeyConst.SERVER_ADDR, "127.0.0.1:8848");
        Map.of(RpcConfigEnum.NACOS_SERVER_ADDR, PropertyKeyConst.SERVER_ADDR,
                RpcConfigEnum.NACOS_NAMESPACE, PropertyKeyConst.NAMESPACE,
                RpcConfigEnum.NACOS_USERNAME, PropertyKeyConst.USERNAME,
                RpcConfigEnum.NACOS_PASSWORD, PropertyKeyConst.PASSWORD).forEach((key, target) -> {
            String property = key.getPropertyValue();
            String value = System.getProperty(property, file == null ? null : file.getProperty(property));
            if (value != null && !value.isBlank()) {
                sdk.setProperty(target, value);
            }
        });
        return sdk;
    }
}
