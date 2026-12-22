package github.javaguide.remoting.transport.netty.client;

import github.javaguide.config.RpcClientConfig;
import github.javaguide.registry.ServiceDiscovery;

public final class NettyRpcClientTestFactory {

    private NettyRpcClientTestFactory() {
    }

    public static NettyRpcClient create(RpcClientConfig config, ServiceDiscovery serviceDiscovery) {
        return new NettyRpcClient(config, serviceDiscovery);
    }
}
