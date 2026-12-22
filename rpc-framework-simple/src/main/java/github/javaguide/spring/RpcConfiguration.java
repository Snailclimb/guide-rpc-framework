package github.javaguide.spring;

import github.javaguide.provider.ServiceProvider;
import github.javaguide.provider.impl.DefaultServiceProvider;
import github.javaguide.remoting.transport.netty.client.NettyRpcClient;
import github.javaguide.remoting.transport.netty.server.NettyRpcServer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;

/** 由 @RpcScan 导入。每个 Spring 容器管理自己的服务表和客户端。 */
@Import({RpcServiceBeanPostProcessor.class, RpcReferenceBeanPostProcessor.class})
public class RpcConfiguration {

    @Bean
    public ServiceProvider rpcServiceProvider() {
        return new DefaultServiceProvider();
    }

    @Bean
    public NettyRpcServer nettyRpcServer(ServiceProvider serviceProvider) {
        return new NettyRpcServer(serviceProvider);
    }

    @Bean(destroyMethod = "close")
    @Lazy
    public NettyRpcClient nettyRpcClient() {
        return new NettyRpcClient();
    }
}
