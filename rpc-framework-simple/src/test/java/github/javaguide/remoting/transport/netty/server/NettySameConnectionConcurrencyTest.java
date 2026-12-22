package github.javaguide.remoting.transport.netty.server;

import github.javaguide.config.RpcClientConfig;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.provider.ServiceProvider;
import github.javaguide.provider.impl.ZkServiceProviderImpl;
import github.javaguide.proxy.RpcClientProxy;
import github.javaguide.remoting.constants.RpcConstants;
import github.javaguide.remoting.dto.RpcMessage;
import github.javaguide.remoting.dto.RpcRequest;
import github.javaguide.remoting.dto.RpcResponse;
import github.javaguide.remoting.handler.RpcRequestHandler;
import github.javaguide.remoting.transport.netty.client.NettyRpcClient;
import github.javaguide.remoting.transport.netty.client.NettyRpcClientTestFactory;
import github.javaguide.remoting.transport.netty.codec.RpcMessageCodec;
import github.javaguide.remoting.transport.netty.codec.RpcMessageFrameDecoder;
import github.javaguide.utils.RuntimeUtil;
import github.javaguide.utils.concurrent.threadpool.ThreadPoolFactoryUtil;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Baseline experiment on commit fab496d (before changing production scheduling).
 * Uses one real loopback Netty Channel, one JVM server with the production pipeline,
 * and verifies:
 * 1) Two synchronous calls A and B on the same Channel serialize on the pinned EventExecutor.
 * 2) Control group: fast-returning CompletionStage A allows B to enter and return before A completes.
 */
@Slf4j
class NettySameConnectionConcurrencyTest {

    @Test
    void baselineSyncCallsSerializeOnSameChannelWhileAsyncControlGroupOverlaps() throws Exception {
        List<String> syncEvents = new CopyOnWriteArrayList<>();
        Set<String> observedServerChannelIds = ConcurrentHashMap.newKeySet();

        CountDownLatch syncAEntered = new CountDownLatch(1);
        CountDownLatch syncReleaseA = new CountDownLatch(1);
        CountDownLatch syncBReceivedOnServer = new CountDownLatch(1);
        CountDownLatch syncBEntered = new CountDownLatch(1);

        List<String> asyncEvents = new CopyOnWriteArrayList<>();
        CountDownLatch asyncAEntered = new CountDownLatch(1);
        CountDownLatch asyncBReceivedOnServer = new CountDownLatch(1);
        CountDownLatch asyncBEntered = new CountDownLatch(1);
        CompletableFuture<String> asyncAFuture = new CompletableFuture<>();

        ExperimentService service = new ExperimentService() {
            @Override
            public String blockingA(String payload) {
                syncEvents.add("service-enter:A@" + Thread.currentThread().getName());
                syncAEntered.countDown();
                try {
                    if (!syncReleaseA.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release sync A");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting to release sync A", e);
                }
                syncEvents.add("service-exit:A@" + Thread.currentThread().getName());
                return "sync-A:" + payload;
            }

            @Override
            public String fastB(String payload) {
                if (payload.startsWith("sync-")) {
                    syncEvents.add("service-enter:B@" + Thread.currentThread().getName());
                    syncBEntered.countDown();
                    syncEvents.add("service-exit:B@" + Thread.currentThread().getName());
                } else {
                    asyncEvents.add("service-enter:B@" + Thread.currentThread().getName());
                    asyncBEntered.countDown();
                    asyncEvents.add("service-exit:B@" + Thread.currentThread().getName());
                }
                return "fast-B:" + payload;
            }

            @Override
            public CompletionStage<String> asyncA(String payload) {
                asyncEvents.add("service-enter:asyncA@" + Thread.currentThread().getName());
                asyncAEntered.countDown();
                asyncEvents.add("service-return-stage:asyncA@" + Thread.currentThread().getName());
                return asyncAFuture.thenApply(suffix -> "async-A:" + payload + ":" + suffix);
            }
        };

        ServiceProvider serviceProvider = new ZkServiceProviderImpl();
        serviceProvider.addService(RpcServiceConfig.builder()
                .service(service)
                .group("")
                .version("")
                .build());

        EventLoopGroup bossGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        EventLoopGroup workerGroup = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
        DefaultEventExecutorGroup serviceHandlerGroup = new DefaultEventExecutorGroup(
                Math.max(2, RuntimeUtil.cpus() * 2),
                ThreadPoolFactoryUtil.createThreadFactory("baseline-service-handler", false));
        Channel serverChannel = null;
        NettyRpcClient client = null;
        try {
            RpcMessageCodec codec = new RpcMessageCodec();
            NettyRpcServerHandler serverHandler = new NettyRpcServerHandler(
                    serviceHandlerGroup, new RpcRequestHandler(serviceProvider));
            ServerBootstrap bootstrap = new ServerBootstrap()
                    .group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast(new IdleStateHandler(30, 0, 0, TimeUnit.SECONDS))
                                    .addLast(new RpcMessageFrameDecoder())
                                    .addLast(codec)
                                    .addLast(new ChannelInboundHandlerAdapter() {
                                        @Override
                                        public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                            if (msg instanceof RpcMessage rpcMessage
                                                    && rpcMessage.getMessageType() == RpcConstants.REQUEST_TYPE
                                                    && rpcMessage.getData() instanceof RpcRequest req) {
                                                observedServerChannelIds.add(ctx.channel().id().asShortText());
                                                if ("fastB".equals(req.getMethodName())
                                                        && req.getParameters() != null
                                                        && req.getParameters().length == 1) {
                                                    String arg = String.valueOf(req.getParameters()[0]);
                                                    if (arg.startsWith("sync-")) {
                                                        syncEvents.add("io-received:B@" + Thread.currentThread().getName());
                                                        syncBReceivedOnServer.countDown();
                                                    } else {
                                                        asyncEvents.add("io-received:B@" + Thread.currentThread().getName());
                                                        asyncBReceivedOnServer.countDown();
                                                    }
                                                } else if ("blockingA".equals(req.getMethodName())) {
                                                    syncEvents.add("io-received:A@" + Thread.currentThread().getName());
                                                } else if ("asyncA".equals(req.getMethodName())) {
                                                    asyncEvents.add("io-received:asyncA@" + Thread.currentThread().getName());
                                                }
                                            }
                                            ctx.fireChannelRead(msg);
                                        }
                                    })
                                    .addLast(serverHandler);
                        }
                    });
            serverChannel = bootstrap.bind("127.0.0.1", 0).sync().channel();
            InetSocketAddress serverAddress = (InetSocketAddress) serverChannel.localAddress();

            Properties props = new Properties();
            props.setProperty("rpc.request.timeout-millis", "5000");
            client = NettyRpcClientTestFactory.create(RpcClientConfig.from(props), request -> serverAddress);

            // Warm up and pin a single client channel
            Channel clientChannel = client.getChannel(serverAddress);
            String clientChannelId = clientChannel.id().asShortText();

            RpcClientProxy proxy = new RpcClientProxy(client, RpcServiceConfig.builder().group("").version("").build());
            AsyncExperimentService asyncClient = proxy.getAsyncProxy(AsyncExperimentService.class, ExperimentService.class);

            // --- Part 1: Two synchronous server methods on the same Channel ---
            CompletableFuture<String> callA = asyncClient.blockingA("1");
            assertTrue(syncAEntered.await(5, TimeUnit.SECONDS), "Sync A should enter service");

            CompletableFuture<String> callB = asyncClient.fastB("sync-2");
            assertTrue(syncBReceivedOnServer.await(5, TimeUnit.SECONDS),
                    "Sync B must be delivered to server IO thread");

            // Under fab496d baseline, B is queued behind A on the channel-pinned EventExecutor
            boolean bEnteredWhileABlocked = syncBEntered.await(300, TimeUnit.MILLISECONDS);
            assertFalse(bEnteredWhileABlocked,
                    "Baseline fab496d expected B to be blocked behind A on the same Channel");
            assertFalse(callB.isDone(), "Baseline fab496d expected B not to return before A");

            syncEvents.add("release-A");
            syncReleaseA.countDown();

            assertEquals("sync-A:1", callA.get(5, TimeUnit.SECONDS));
            assertEquals("fast-B:sync-2", callB.get(5, TimeUnit.SECONDS));

            // --- Part 2: Control group (fast-returning CompletionStage A) ---
            CompletableFuture<String> asyncCallA = asyncClient.asyncA("1");
            assertTrue(asyncAEntered.await(5, TimeUnit.SECONDS), "Async A should enter service");

            CompletableFuture<String> asyncCallB = asyncClient.fastB("async-2");
            assertTrue(asyncBReceivedOnServer.await(5, TimeUnit.SECONDS),
                    "Control-group B must be delivered to server IO thread");
            assertTrue(asyncBEntered.await(5, TimeUnit.SECONDS),
                    "Control-group B should enter while async A CompletionStage is pending");

            assertEquals("fast-B:async-2", asyncCallB.get(5, TimeUnit.SECONDS));
            assertFalse(asyncCallA.isDone(), "Async A should still be pending after B returned");

            asyncEvents.add("complete-asyncA");
            asyncAFuture.complete("done");
            assertEquals("async-A:1:done", asyncCallA.get(5, TimeUnit.SECONDS));

            // Confirm only ONE client channel and ONE server channel were used
            assertEquals(1, observedServerChannelIds.size(), "All requests must share one server Channel");
            assertEquals(clientChannelId, client.getChannel(serverAddress).id().asShortText());

            log.info("BASELINE_REPORT clientChannel={} serverChannels={} syncEvents={} asyncEvents={}",
                    clientChannelId, observedServerChannelIds, syncEvents, asyncEvents);
        } finally {
            syncReleaseA.countDown();
            asyncAFuture.complete("cleanup");
            if (client != null) {
                client.close();
            }
            if (serverChannel != null) {
                serverChannel.close().syncUninterruptibly();
            }
            bossGroup.shutdownGracefully().syncUninterruptibly();
            workerGroup.shutdownGracefully().syncUninterruptibly();
            serviceHandlerGroup.shutdownGracefully().syncUninterruptibly();
        }
    }

    public interface ExperimentService {
        String blockingA(String payload);

        String fastB(String payload);

        CompletionStage<String> asyncA(String payload);
    }

    public interface AsyncExperimentService {
        CompletableFuture<String> blockingA(String payload);

        CompletableFuture<String> fastB(String payload);

        CompletableFuture<String> asyncA(String payload);
    }
}
