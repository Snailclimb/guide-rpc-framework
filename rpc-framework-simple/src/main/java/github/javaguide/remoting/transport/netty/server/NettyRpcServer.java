package github.javaguide.remoting.transport.netty.server;

import github.javaguide.config.CustomShutdownHook;
import github.javaguide.config.RpcServerAddressUtil;
import github.javaguide.config.RpcServerExecutorConfig;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.factory.SingletonFactory;
import github.javaguide.provider.ServiceProvider;
import github.javaguide.provider.impl.DefaultServiceProvider;
import github.javaguide.remoting.handler.RpcRequestHandler;
import github.javaguide.remoting.transport.netty.codec.RpcMessageCodec;
import github.javaguide.remoting.transport.netty.codec.RpcMessageFrameDecoder;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.handler.timeout.IdleStateHandler;
import lombok.extern.slf4j.Slf4j;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Netty RPC server with a shared bounded business thread pool.
 *
 * <p>Ownership and shutdown: each startup creates and owns a dedicated {@link RunningInstance}
 * containing {@code bossGroup}, {@code workerGroup}, and a bounded business
 * {@link ExecutorService} configured by {@link RpcServerExecutorConfig} (always using
 * {@code AbortPolicy}, never falling back to Netty IO threads). Shutdown cleans up only the
 * resources owned by that startup: registry cleanup (best-effort, never blocking local release),
 * listening channel close, {@code bossGroup} shutdown, graceful drain of the business executor,
 * and finally {@code workerGroup} shutdown so in-flight responses can flush.</p>
 *
 * @author shuang.kou
 * @createTime 2020年05月25日 16:42:00
 */
@Slf4j
public class NettyRpcServer implements AutoCloseable {

    public static final int PORT = 9998;

    private final ServiceProvider serviceProvider;
    private final RpcServerExecutorConfig executorConfig;
    private final Consumer<InetSocketAddress> registryCleaner;
    private final Object lifecycleLock = new Object();

    private volatile RunningInstance currentInstance;

    public NettyRpcServer() {
        this(SingletonFactory.getInstance(DefaultServiceProvider.class));
    }

    public NettyRpcServer(ServiceProvider serviceProvider) {
        this(serviceProvider, RpcServerExecutorConfig.load());
    }

    public NettyRpcServer(ServiceProvider serviceProvider,
                          RpcServerExecutorConfig executorConfig) {
        this(serviceProvider, executorConfig,
                address -> CustomShutdownHook.getCustomShutdownHook().clearRegistry(address));
    }

    /** Package-private constructor for testing registry-cleanup failure resilience. */
    NettyRpcServer(ServiceProvider serviceProvider,
                   RpcServerExecutorConfig executorConfig,
                   Consumer<InetSocketAddress> registryCleaner) {
        this.serviceProvider = Objects.requireNonNull(
                serviceProvider, "ServiceProvider cannot be null");
        this.executorConfig = Objects.requireNonNull(
                executorConfig, "RpcServerExecutorConfig cannot be null");
        this.registryCleaner = Objects.requireNonNull(
                registryCleaner, "Registry cleaner cannot be null");
    }

    public void registerService(RpcServiceConfig rpcServiceConfig) {
        serviceProvider.addService(rpcServiceConfig);
    }

    public void start() {
        CustomShutdownHook.getCustomShutdownHook().clearAll();
        String host = RpcServerAddressUtil.getBindHost();
        RunningInstance startedInstance = null;
        try {
            startedInstance = startInternal(new InetSocketAddress(host, PORT), true, null);
            startedInstance.serverChannel.closeFuture().sync();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("RPC server thread was interrupted", e);
        } finally {
            if (startedInstance != null) {
                closeInstance(startedInstance);
            }
        }
    }

    /**
     * Starts the server asynchronously on a loopback address without publishing to an external
     * service registry. Suitable for loopback integration tests and local in-JVM demos.
     */
    public InetSocketAddress startLocal(String host, int port) {
        return startLocal(host, port, null);
    }

    /**
     * If configured, authenticate every business request. The verifier returns a local principal
     * or null for invalid credentials. This overload is restricted to the loopback transport.
     */
    public InetSocketAddress startLocal(String host, int port, Function<String, String> authenticate) {
        InetAddress loopbackAddress = validateLoopbackHost(host);
        try {
            return startInternal(new InetSocketAddress(loopbackAddress, port), false, authenticate).boundAddress;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while starting local RPC server", e);
        }
    }

    public InetSocketAddress getBoundAddress() {
        RunningInstance instance = this.currentInstance;
        return instance == null ? null : instance.boundAddress;
    }

    /** Visible for verification of executor ownership and lifecycle in tests. */
    ExecutorService getBusinessExecutor() {
        RunningInstance instance = this.currentInstance;
        return instance == null ? null : instance.businessExecutor;
    }

    /** Package-private entry point for testing registry-cleanup failure paths on loopback. */
    RunningInstance startForTest(String host, int port, boolean publishToRegistry)
            throws InterruptedException {
        InetAddress loopbackAddress = validateLoopbackHost(host);
        return startInternal(new InetSocketAddress(loopbackAddress, port), publishToRegistry, null);
    }

    private RunningInstance startInternal(InetSocketAddress bindAddress, boolean publishToRegistry,
                                          Function<String, String> authenticate)
            throws InterruptedException {
        EventLoopGroup newBossGroup = null;
        EventLoopGroup newWorkerGroup = null;
        ExecutorService newBusinessExecutor = null;
        Channel boundChannel = null;
        InetSocketAddress publishedAddress = null;

        synchronized (lifecycleLock) {
            if (currentInstance != null) {
                throw new IllegalStateException("NettyRpcServer is already running");
            }
            try {
                newBossGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
                newWorkerGroup = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
                newBusinessExecutor = executorConfig.createExecutor();

                ServerBootstrap b = new ServerBootstrap();
                RpcMessageCodec rpcMessageCodec = new RpcMessageCodec();
                NettyRpcServerHandler nettyRpcServerHandler =
                        new NettyRpcServerHandler(
                                newBusinessExecutor, new RpcRequestHandler(serviceProvider), authenticate);
                b.group(newBossGroup, newWorkerGroup)
                        .channel(NioServerSocketChannel.class)
                        .childOption(ChannelOption.TCP_NODELAY, true)
                        .childOption(ChannelOption.SO_KEEPALIVE, true)
                        .option(ChannelOption.SO_BACKLOG, 128)
                        .handler(new LoggingHandler(LogLevel.INFO))
                        .childHandler(new ChannelInitializer<SocketChannel>() {
                            @Override
                            protected void initChannel(SocketChannel ch) {
                                ChannelPipeline p = ch.pipeline();
                                p.addLast(new IdleStateHandler(30, 0, 0, TimeUnit.SECONDS));
                                p.addLast(new RpcMessageFrameDecoder());
                                p.addLast(rpcMessageCodec);
                                p.addLast(nettyRpcServerHandler);
                            }
                        });

                ChannelFuture f = b.bind(bindAddress).sync();
                boundChannel = f.channel();
                InetSocketAddress localAddress = (InetSocketAddress) boundChannel.localAddress();
                if (publishToRegistry) {
                    publishedAddress = RpcServerAddressUtil.getServerAddress(localAddress.getPort());
                    serviceProvider.publishAllServices(publishedAddress);
                }

                RunningInstance instance = new RunningInstance(
                        newBossGroup,
                        newWorkerGroup,
                        newBusinessExecutor,
                        boundChannel,
                        localAddress,
                        publishedAddress);
                this.currentInstance = instance;
                return instance;
            } catch (Throwable failure) {
                // Clean up ONLY the resources allocated by this failed startup attempt.
                releaseResources(
                        publishedAddress,
                        boundChannel,
                        newBossGroup,
                        newBusinessExecutor,
                        newWorkerGroup);
                throw failure;
            }
        }
    }

    @Override
    public void close() {
        RunningInstance instanceToClose;
        synchronized (lifecycleLock) {
            instanceToClose = this.currentInstance;
            this.currentInstance = null;
        }
        if (instanceToClose != null) {
            closeInstance(instanceToClose);
        }
    }

    /** Closes only the specified startup instance; never affects a newer startup. */
    void closeInstance(RunningInstance instance) {
        if (instance == null || !instance.closed.compareAndSet(false, true)) {
            return;
        }
        synchronized (lifecycleLock) {
            if (this.currentInstance == instance) {
                this.currentInstance = null;
            }
        }
        releaseResources(
                instance.publishedAddress,
                instance.serverChannel,
                instance.bossGroup,
                instance.businessExecutor,
                instance.workerGroup);
    }

    private void releaseResources(InetSocketAddress publishedAddress,
                                  Channel serverChannel,
                                  EventLoopGroup bossGroup,
                                  ExecutorService businessExecutor,
                                  EventLoopGroup workerGroup) {
        if (publishedAddress != null) {
            try {
                registryCleaner.accept(publishedAddress);
            } catch (RuntimeException e) {
                log.warn("Failed to clear RPC registry for {}", publishedAddress, e);
            }
        }
        if (serverChannel != null && serverChannel.isOpen()) {
            try {
                serverChannel.close().syncUninterruptibly();
            } catch (RuntimeException e) {
                log.warn("Failed to close RPC server channel", e);
            }
        }
        if (bossGroup != null) {
            try {
                log.info("Shutting down Netty bossGroup");
                bossGroup.shutdownGracefully().syncUninterruptibly();
            } catch (RuntimeException e) {
                log.warn("Failed to shut down Netty bossGroup", e);
            }
        }
        if (businessExecutor != null) {
            try {
                log.info("Shutting down owned RPC business executor");
                shutdownBusinessExecutor(businessExecutor, executorConfig.getShutdownTimeoutSeconds());
            } catch (RuntimeException e) {
                log.warn("Failed to shut down RPC business executor", e);
            }
        }
        if (workerGroup != null) {
            try {
                log.info("Shutting down Netty workerGroup");
                workerGroup.shutdownGracefully().syncUninterruptibly();
            } catch (RuntimeException e) {
                log.warn("Failed to shut down Netty workerGroup", e);
            }
        }
    }

    private static InetAddress validateLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("startLocal requires a non-blank loopback host");
        }
        try {
            InetAddress address = InetAddress.getByName(host.trim());
            if (!address.isLoopbackAddress()) {
                throw new IllegalArgumentException(
                        "startLocal only allows loopback addresses, but got: " + host);
            }
            return address;
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(
                    "startLocal could not resolve loopback host: " + host, e);
        }
    }

    private static void shutdownBusinessExecutor(ExecutorService executor, long timeoutSeconds) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(timeoutSeconds, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("RPC business executor did not terminate within forced shutdown timeout");
                }
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    static final class RunningInstance {
        final EventLoopGroup bossGroup;
        final EventLoopGroup workerGroup;
        final ExecutorService businessExecutor;
        final Channel serverChannel;
        final InetSocketAddress boundAddress;
        final InetSocketAddress publishedAddress;
        final AtomicBoolean closed = new AtomicBoolean(false);

        RunningInstance(EventLoopGroup bossGroup,
                        EventLoopGroup workerGroup,
                        ExecutorService businessExecutor,
                        Channel serverChannel,
                        InetSocketAddress boundAddress,
                        InetSocketAddress publishedAddress) {
            this.bossGroup = bossGroup;
            this.workerGroup = workerGroup;
            this.businessExecutor = businessExecutor;
            this.serverChannel = serverChannel;
            this.boundAddress = boundAddress;
            this.publishedAddress = publishedAddress;
        }
    }
}
