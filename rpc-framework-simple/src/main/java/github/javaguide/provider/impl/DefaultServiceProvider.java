package github.javaguide.provider.impl;

import github.javaguide.config.RpcServiceConfig;
import github.javaguide.config.RpcServerAddressUtil;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.exception.RpcException;
import github.javaguide.provider.ServiceProvider;
import github.javaguide.registry.RegistryExtensions;
import github.javaguide.registry.ServiceRegistry;
import github.javaguide.remoting.transport.netty.server.NettyRpcServer;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * @author shuang.kou
 * @createTime 2020年05月13日 11:23:00
 */
@Slf4j
public class DefaultServiceProvider implements ServiceProvider {

    /**
     * key: rpc service name(interface name + version + group)
     * value: service object
     */
    private final Map<String, Object> serviceMap;
    private final Set<String> registeredService;
    private final ServiceRegistry serviceRegistry;

    public DefaultServiceProvider() {
        serviceMap = new ConcurrentHashMap<>();
        registeredService = ConcurrentHashMap.newKeySet();
        serviceRegistry = RegistryExtensions.registry();
    }

    @Override
    public void addService(RpcServiceConfig rpcServiceConfig) {
        String rpcServiceName = rpcServiceConfig.getRpcServiceName();
        Object service = rpcServiceConfig.getService();
        Object existingService = serviceMap.putIfAbsent(rpcServiceName, service);
        if (existingService != null) {
            if (existingService != service) {
                throw new IllegalStateException(
                        "A different service is already registered as " + rpcServiceName);
            }
            return;
        }
        registeredService.add(rpcServiceName);
        log.info("Add service: {} and interfaces:{}", rpcServiceName,
                service.getClass().getInterfaces());
    }

    @Override
    public Object getService(String rpcServiceName) {
        Object service = serviceMap.get(rpcServiceName);
        if (null == service) {
            throw new RpcException(RpcStatusCode.NOT_FOUND,
                    "RPC service not found: " + rpcServiceName);
        }
        return service;
    }

    @Override
    public void publishService(RpcServiceConfig rpcServiceConfig) {
        this.addService(rpcServiceConfig);
        serviceRegistry.registerService(rpcServiceConfig.getRpcServiceName(),
                RpcServerAddressUtil.getServerAddress(NettyRpcServer.PORT));
    }

    @Override
    public void publishAllServices(InetSocketAddress serverAddress) {
        for (String rpcServiceName : registeredService) {
            serviceRegistry.registerService(rpcServiceName, serverAddress);
        }
    }

}
