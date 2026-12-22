package github.javaguide.remoting.transport.netty.server;

import github.javaguide.config.CustomShutdownHook;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.config.RpcServerAddressUtil;
import github.javaguide.factory.SingletonFactory;
import github.javaguide.provider.ServiceProvider;
import github.javaguide.provider.impl.DefaultServiceProvider;
import github.javaguide.remoting.handler.RpcRequestHandler;
import github.javaguide.remoting.transport.netty.codec.RpcMessageCodec;
import github.javaguide.remoting.transport.netty.codec.RpcMessageFrameDecoder;
import github.javaguide.utils.RuntimeUtil;
import github.javaguide.utils.concurrent.threadpool.ThreadPoolFactoryUtil;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

/**
 * Server. Receive the client message, call the corresponding method according to the client message,
 * and then return the result to the client.
 *
 * @author shuang.kou
 * @createTime 2020年05月25日 16:42:00
 */
@Slf4j
public class NettyRpcServer {

    public static final int PORT = 9998;

    private final ServiceProvider serviceProvider;

    public NettyRpcServer() {
        this(SingletonFactory.getInstance(DefaultServiceProvider.class));
    }

    public NettyRpcServer(ServiceProvider serviceProvider) {
        this.serviceProvider = serviceProvider;
    }

    public void registerService(RpcServiceConfig rpcServiceConfig) {
        serviceProvider.addService(rpcServiceConfig);
    }

    public void start() {
        CustomShutdownHook.getCustomShutdownHook().clearAll();
        String host = RpcServerAddressUtil.getBindHost();
        InetSocketAddress publishedAddress = null;
        EventLoopGroup bossGroup = new MultiThreadIoEventLoopGroup(
                1, NioIoHandler.newFactory());
        EventLoopGroup workerGroup = new MultiThreadIoEventLoopGroup(
                NioIoHandler.newFactory());
        DefaultEventExecutorGroup serviceHandlerGroup = new DefaultEventExecutorGroup(
                RuntimeUtil.cpus() * 2,
                ThreadPoolFactoryUtil.createThreadFactory("service-handler-group", false)
        );
        try {
            ServerBootstrap b = new ServerBootstrap();
            // channel间可以共享的handler
            RpcMessageCodec rpcMessageCodec = new RpcMessageCodec();
            NettyRpcServerHandler nettyRpcServerHandler =
                    new NettyRpcServerHandler(serviceHandlerGroup, new RpcRequestHandler(serviceProvider));
            b.group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    // TCP默认开启了 Nagle 算法，该算法的作用是尽可能的发送大数据快，减少网络传输。TCP_NODELAY 参数的作用就是控制是否启用 Nagle 算法。
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    // 是否开启 TCP 底层心跳机制
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    //表示系统用于临时存放已完成三次握手的请求的队列的最大长度,如果连接建立频繁，服务器处理创建新连接较慢，可以适当调大这个参数
                    .option(ChannelOption.SO_BACKLOG, 128)
                    .handler(new LoggingHandler(LogLevel.INFO))
                    // 当客户端第一次进行请求的时候才会进行初始化
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            // 30 秒之内没有收到客户端请求的话就关闭连接
                            ChannelPipeline p = ch.pipeline();
                            p.addLast(new IdleStateHandler(30, 0, 0, TimeUnit.SECONDS));
                            // RPCMessageFrame  解码器
                            p.addLast(new RpcMessageFrameDecoder());
                            // RPCMessage       编解码器
                            p.addLast(rpcMessageCodec);
                            // 可共享的 serverHandler
                            p.addLast(nettyRpcServerHandler);
                        }
                    });

            // 绑定端口，同步等待绑定成功
            ChannelFuture f = b.bind(host, PORT).sync();
            publishedAddress = RpcServerAddressUtil.getServerAddress(PORT);
            serviceProvider.publishAllServices(publishedAddress);
            // 等待服务端监听端口关闭
            f.channel().closeFuture().sync();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("RPC server thread was interrupted", e);
        } finally {
            log.info("shutdown bossGroup, workerGroup and serviceHandlerGroup");
            bossGroup.shutdownGracefully().syncUninterruptibly();
            workerGroup.shutdownGracefully().syncUninterruptibly();
            serviceHandlerGroup.shutdownGracefully().syncUninterruptibly();
            if (publishedAddress != null) {
                CustomShutdownHook.getCustomShutdownHook().clearRegistry(publishedAddress);
            }
        }
    }


}
