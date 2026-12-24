package github.javaguide.remoting.transport.netty.server;

import github.javaguide.config.RpcClientConfig;
import github.javaguide.config.RpcServerExecutorConfig;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.exception.RpcException;
import github.javaguide.provider.ServiceProvider;
import github.javaguide.provider.impl.DefaultServiceProvider;
import github.javaguide.provider.impl.ZkServiceProviderImpl;
import github.javaguide.remoting.dto.RpcRequest;
import github.javaguide.remoting.dto.RpcResponse;
import github.javaguide.remoting.transport.netty.client.NettyRpcClient;
import io.netty.channel.Channel;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies post-fix same-connection concurrency, bounded-pool overload rejection, recovery,
 * loopback restriction, and lifecycle/shutdown isolation on the real {@link NettyRpcServer}.
 */
@Slf4j
class NettySameConnectionConcurrencyTest {

    @Test
    void syncCallBShouldReturnBeforeBlockedCallAOnSameChannelAndAsyncControlGroupShouldOverlap()
            throws Exception {
        List<String> syncEvents = new CopyOnWriteArrayList<>();
        CountDownLatch syncAEntered = new CountDownLatch(1);
        CountDownLatch syncReleaseA = new CountDownLatch(1);
        CountDownLatch syncBEntered = new CountDownLatch(1);

        List<String> asyncEvents = new CopyOnWriteArrayList<>();
        CountDownLatch asyncAEntered = new CountDownLatch(1);
        CountDownLatch asyncBEntered = new CountDownLatch(1);
        CompletableFuture<String> asyncAFuture = new CompletableFuture<>();

        List<String> syncThreads = new CopyOnWriteArrayList<>();

        ExperimentService service = new ExperimentService() {
            @Override
            public String blockingA(String payload) {
                String threadName = Thread.currentThread().getName();
                syncThreads.add("A:" + threadName);
                syncEvents.add("service-enter:A@" + threadName);
                syncAEntered.countDown();
                awaitLatch(syncReleaseA, "syncReleaseA");
                syncEvents.add("service-exit:A@" + threadName);
                return "sync-A:" + payload;
            }

            @Override
            public String fastB(String payload) {
                String threadName = Thread.currentThread().getName();
                if (payload.startsWith("sync-")) {
                    syncThreads.add("B:" + threadName);
                    syncEvents.add("service-enter:B@" + threadName);
                    syncBEntered.countDown();
                    syncEvents.add("service-exit:B@" + threadName);
                } else {
                    asyncEvents.add("service-enter:B@" + threadName);
                    asyncBEntered.countDown();
                    asyncEvents.add("service-exit:B@" + threadName);
                }
                return "fast-B:" + payload;
            }

            @Override
            public CompletionStage<String> asyncA(String payload) {
                String threadName = Thread.currentThread().getName();
                asyncEvents.add("service-enter:asyncA@" + threadName);
                asyncAEntered.countDown();
                asyncEvents.add("service-return-stage:asyncA@" + threadName);
                return asyncAFuture.thenApply(suffix -> "async-A:" + payload + ":" + suffix);
            }
        };

        ServiceProvider serviceProvider = new ZkServiceProviderImpl();
        serviceProvider.addService(RpcServiceConfig.builder()
                .service(service)
                .group("")
                .version("")
                .build());

        NettyRpcServer server = new NettyRpcServer(
                serviceProvider, RpcServerExecutorConfig.of(2, 2, 8));
        NettyRpcClient client = null;
        try {
            InetSocketAddress serverAddress = server.startLocal("127.0.0.1", 0);
            Properties props = new Properties();
            props.setProperty("rpc.request.timeout-millis", "5000");
            client = new NettyRpcClient(RpcClientConfig.from(props), req -> serverAddress);

            Channel singleChannel = client.getChannel(serverAddress);
            String channelId = singleChannel.id().asShortText();

            // --- Part 1: Two synchronous calls on the SAME channel ---
            CompletableFuture<RpcResponse<Object>> futureA =
                    client.sendRpcRequest(request("req-sync-A", "blockingA", "1"));
            assertTrue(syncAEntered.await(5, TimeUnit.SECONDS), "Sync A should enter service");

            // A duplicate must fail without removing the original request's response mapping.
            var duplicate = client.sendRpcRequest(request("req-sync-A", "fastB", "duplicate"));
            ExecutionException rejected = assertThrows(ExecutionException.class,
                    () -> duplicate.get(2, TimeUnit.SECONDS));
            RpcException failure = (RpcException) rejected.getCause();
            assertEquals(RpcStatusCode.UNAVAILABLE, failure.getStatusCode());
            assertEquals("req-sync-A", failure.getRequestId());
            assertTrue(failure.getCause() instanceof IllegalStateException);

            CompletableFuture<RpcResponse<Object>> futureB =
                    client.sendRpcRequest(request("req-sync-B", "fastB", "sync-2"));
            assertTrue(syncBEntered.await(5, TimeUnit.SECONDS),
                    "Sync B should enter concurrently while Sync A is blocked on the same channel");

            RpcResponse<Object> responseB = futureB.get(5, TimeUnit.SECONDS);
            assertEquals(RpcStatusCode.OK.getCode(), responseB.getCode());
            assertEquals("req-sync-B", responseB.getRequestId());
            assertEquals("fast-B:sync-2", responseB.getData());
            assertFalse(futureA.isDone(), "Sync A must still be blocked when Sync B returns");

            syncEvents.add("release-A");
            syncReleaseA.countDown();

            RpcResponse<Object> responseA = futureA.get(5, TimeUnit.SECONDS);
            assertEquals(RpcStatusCode.OK.getCode(), responseA.getCode());
            assertEquals("req-sync-A", responseA.getRequestId());
            assertEquals("sync-A:1", responseA.getData());

            assertEquals(2, syncThreads.size());
            String threadA = syncThreads.get(0).substring("A:".length());
            String threadB = syncThreads.get(1).substring("B:".length());
            assertTrue(threadA.startsWith("netty-rpc-business-"), "A ran on: " + threadA);
            assertTrue(threadB.startsWith("netty-rpc-business-"), "B ran on: " + threadB);
            assertNotEquals(threadA, threadB, "A and B should run on distinct business threads");

            // --- Part 2: Async CompletionStage control group ---
            CompletableFuture<RpcResponse<Object>> asyncFutureA =
                    client.sendRpcRequest(request("req-async-A", "asyncA", "1"));
            assertTrue(asyncAEntered.await(5, TimeUnit.SECONDS), "Async A should enter service");

            CompletableFuture<RpcResponse<Object>> asyncFutureB =
                    client.sendRpcRequest(request("req-async-B", "fastB", "async-2"));
            assertTrue(asyncBEntered.await(5, TimeUnit.SECONDS),
                    "Control-group B should enter while async A CompletionStage is pending");

            RpcResponse<Object> asyncRespB = asyncFutureB.get(5, TimeUnit.SECONDS);
            assertEquals(RpcStatusCode.OK.getCode(), asyncRespB.getCode());
            assertEquals("req-async-B", asyncRespB.getRequestId());
            assertEquals("fast-B:async-2", asyncRespB.getData());
            assertFalse(asyncFutureA.isDone(), "Async A should still be pending after B returned");

            asyncEvents.add("complete-asyncA");
            asyncAFuture.complete("done");

            RpcResponse<Object> asyncRespA = asyncFutureA.get(5, TimeUnit.SECONDS);
            assertEquals(RpcStatusCode.OK.getCode(), asyncRespA.getCode());
            assertEquals("req-async-A", asyncRespA.getRequestId());
            assertEquals("async-A:1:done", asyncRespA.getData());

            assertEquals(channelId, client.getChannel(serverAddress).id().asShortText(),
                    "All requests must share the same client Channel");

            log.info("POST_FIX_REPORT clientChannel={} syncEvents={} asyncEvents={}",
                    channelId, syncEvents, asyncEvents);
        } finally {
            syncReleaseA.countDown();
            asyncAFuture.complete("cleanup");
            if (client != null) {
                client.close();
            }
            server.close();
        }
    }

    @Test
    void boundedPoolShouldRejectWithResourceExhaustedRecoverAndShutdownCleanly() throws Exception {
        CountDownLatch workerOccupied = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicInteger nonBusinessThreadExecutions = new AtomicInteger();

        ExperimentService service = new ExperimentService() {
            @Override
            public String blockingA(String payload) {
                if (!Thread.currentThread().getName().startsWith("netty-rpc-business-")) {
                    nonBusinessThreadExecutions.incrementAndGet();
                }
                workerOccupied.countDown();
                awaitLatch(releaseWorker, "releaseWorker");
                return "held:" + payload;
            }

            @Override
            public String fastB(String payload) {
                if (!Thread.currentThread().getName().startsWith("netty-rpc-business-")) {
                    nonBusinessThreadExecutions.incrementAndGet();
                }
                return "ok:" + payload;
            }

            @Override
            public CompletionStage<String> asyncA(String payload) {
                return CompletableFuture.completedFuture("async:" + payload);
            }
        };

        ServiceProvider serviceProvider = new ZkServiceProviderImpl();
        serviceProvider.addService(RpcServiceConfig.builder()
                .service(service)
                .group("")
                .version("")
                .build());

        NettyRpcServer server = new NettyRpcServer(
                serviceProvider, RpcServerExecutorConfig.of(1, 1, 1));
        NettyRpcClient client = null;
        ExecutorService ownedExecutor = null;
        try {
            InetSocketAddress serverAddress = server.startLocal("127.0.0.1", 0);
            ownedExecutor = server.getBusinessExecutor();
            ThreadPoolExecutor tpe = (ThreadPoolExecutor) ownedExecutor;

            Properties props = new Properties();
            props.setProperty("rpc.request.timeout-millis", "5000");
            client = new NettyRpcClient(RpcClientConfig.from(props), req -> serverAddress);

            // 1. Occupy the single worker thread
            CompletableFuture<RpcResponse<Object>> workerFuture =
                    client.sendRpcRequest(request("req-worker-1", "blockingA", "w1"));
            assertTrue(workerOccupied.await(5, TimeUnit.SECONDS), "Worker thread must be occupied");

            // 2. Fill the single queue slot
            CompletableFuture<RpcResponse<Object>> queuedFuture =
                    client.sendRpcRequest(request("req-queue-2", "fastB", "q2"));
            waitUntil(() -> tpe.getQueue().size() == 1, 5, TimeUnit.SECONDS,
                    "Queue should hold the second request");

            // 3. Third request must be rejected with RESOURCE_EXHAUSTED carrying original requestId
            CompletableFuture<RpcResponse<Object>> rejectedFuture =
                    client.sendRpcRequest(request("req-reject-3", "fastB", "r3"));
            RpcResponse<Object> rejectedResponse = rejectedFuture.get(5, TimeUnit.SECONDS);
            assertEquals(RpcStatusCode.RESOURCE_EXHAUSTED.getCode(), rejectedResponse.getCode());
            assertEquals("req-reject-3", rejectedResponse.getRequestId());
            assertEquals(0, nonBusinessThreadExecutions.get(),
                    "Business logic must never run on Netty IO thread");

            // 4. Release worker and verify in-flight + queued requests complete
            releaseWorker.countDown();
            RpcResponse<Object> workerResponse = workerFuture.get(5, TimeUnit.SECONDS);
            assertEquals(RpcStatusCode.OK.getCode(), workerResponse.getCode());
            assertEquals("req-worker-1", workerResponse.getRequestId());
            assertEquals("held:w1", workerResponse.getData());

            RpcResponse<Object> queuedResponse = queuedFuture.get(5, TimeUnit.SECONDS);
            assertEquals(RpcStatusCode.OK.getCode(), queuedResponse.getCode());
            assertEquals("req-queue-2", queuedResponse.getRequestId());
            assertEquals("ok:q2", queuedResponse.getData());

            // 5. Recovery: subsequent request on the SAME channel succeeds
            RpcResponse<Object> recoveredResponse = client
                    .sendRpcRequest(request("req-recover-4", "fastB", "after-recovery"))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(RpcStatusCode.OK.getCode(), recoveredResponse.getCode());
            assertEquals("req-recover-4", recoveredResponse.getRequestId());
            assertEquals("ok:after-recovery", recoveredResponse.getData());
        } finally {
            releaseWorker.countDown();
            if (client != null) {
                client.close();
            }
            server.close();
        }

        // 6. Owned business executor must be shut down and terminated after server.close()
        assertTrue(ownedExecutor != null && ownedExecutor.isShutdown(),
                "Owned business executor must be shut down on server.close()");
        assertTrue(ownedExecutor.isTerminated(),
                "Owned business executor must terminate on server.close()");
    }

    @Test
    void duplicateStartLocalShouldNotCloseRunningServerAndStaleCloseShouldNotAffectNewerInstance()
            throws Exception {
        ServiceProvider serviceProvider = new ZkServiceProviderImpl();
        serviceProvider.addService(RpcServiceConfig.builder()
                .service(simpleService())
                .group("")
                .version("")
                .build());

        NettyRpcServer server = new NettyRpcServer(
                serviceProvider, RpcServerExecutorConfig.of(1, 1, 4));
        NettyRpcClient client = null;
        try {
            NettyRpcServer.RunningInstance firstInstance =
                    server.startForTest("127.0.0.1", 0, false);
            InetSocketAddress firstAddress = firstInstance.boundAddress;

            // Duplicate startLocal must throw WITHOUT closing the running server
            assertThrows(IllegalStateException.class, () -> server.startLocal("127.0.0.1", 0));
            assertEquals(firstAddress, server.getBoundAddress());
            assertFalse(firstInstance.businessExecutor.isShutdown());

            Properties props = new Properties();
            props.setProperty("rpc.request.timeout-millis", "5000");
            client = new NettyRpcClient(RpcClientConfig.from(props), req -> firstAddress);
            RpcResponse<Object> resp1 = client.sendRpcRequest(request("dup-check-1", "fastB", "alive"))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(RpcStatusCode.OK.getCode(), resp1.getCode());
            assertEquals("ok:alive", resp1.getData());
            client.close();
            client = null;

            // Close first instance, start a second instance, then call stale closeInstance(firstInstance)
            server.close();
            assertTrue(firstInstance.businessExecutor.isTerminated());

            InetSocketAddress secondAddress = server.startLocal("127.0.0.1", 0);
            server.closeInstance(firstInstance);

            // Second instance must still be alive and serving
            assertEquals(secondAddress, server.getBoundAddress());
            client = new NettyRpcClient(RpcClientConfig.from(props), req -> secondAddress);
            RpcResponse<Object> resp2 = client.sendRpcRequest(request("stale-close-2", "fastB", "still-up"))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(RpcStatusCode.OK.getCode(), resp2.getCode());
            assertEquals("ok:still-up", resp2.getData());
        } finally {
            if (client != null) {
                client.close();
            }
            server.close();
        }
    }

    @Test
    void registryCleanupFailureShouldNotBlockLocalResourceRelease() throws Exception {
        ServiceProvider noOpPublishProvider = new ServiceProvider() {
            @Override
            public void addService(RpcServiceConfig rpcServiceConfig) {
            }

            @Override
            public Object getService(String rpcServiceName) {
                return null;
            }

            @Override
            public void publishService(RpcServiceConfig rpcServiceConfig) {
            }

            @Override
            public void publishAllServices(InetSocketAddress serverAddress) {
            }
        };

        AtomicBoolean cleanerCalled = new AtomicBoolean(false);
        NettyRpcServer server = new NettyRpcServer(
                noOpPublishProvider,
                RpcServerExecutorConfig.of(1, 1, 2),
                address -> {
                    cleanerCalled.set(true);
                    throw new IllegalStateException("simulated registry cleanup failure");
                });

        NettyRpcServer.RunningInstance instance = server.startForTest("127.0.0.1", 0, true);
        server.close();

        assertTrue(cleanerCalled.get(), "Registry cleaner must be invoked");
        assertNull(server.getBoundAddress());
        assertFalse(instance.serverChannel.isOpen(), "Server channel must be closed despite registry failure");
        assertTrue(instance.businessExecutor.isTerminated(),
                "Business executor must be terminated despite registry failure");
    }

    @Test
    void startLocalShouldRejectNonLoopbackHosts() {
        NettyRpcServer server = new NettyRpcServer(
                new ZkServiceProviderImpl(), RpcServerExecutorConfig.of(1, 1, 2));
        try {
            assertThrows(IllegalArgumentException.class, () -> server.startLocal("0.0.0.0", 0));
            assertThrows(IllegalArgumentException.class, () -> server.startLocal("192.0.2.1", 0));
            assertThrows(IllegalArgumentException.class, () -> server.startLocal(" ", 0));
            assertNull(server.getBoundAddress());
        } finally {
            server.close();
        }
    }

    @Test
    void disconnectShouldFailPendingCallAndNextRequestShouldReconnect() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<String> pending = new CompletableFuture<>();
        ExperimentService service = simpleService(payload -> {
            entered.countDown();
            return pending;
        });
        try (NettyRpcServer server = new NettyRpcServer(
                new DefaultServiceProvider(), RpcServerExecutorConfig.of(1, 1, 2))) {
            server.registerService(RpcServiceConfig.builder().service(service).group("").version("").build());
            InetSocketAddress address = server.startLocal("127.0.0.1", 0);
            Properties props = new Properties();
            props.setProperty("rpc.request.timeout-millis", "10000");
            try (NettyRpcClient client = new NettyRpcClient(RpcClientConfig.from(props), req -> address)) {
                Channel original = client.getChannel(address);
                var first = client.sendRpcRequest(request("in-flight", "asyncA", "1"));
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                original.close().sync();

                ExecutionException closed = assertThrows(ExecutionException.class,
                        () -> first.get(2, TimeUnit.SECONDS));
                RpcException cause = (RpcException) closed.getCause();
                assertEquals(RpcStatusCode.UNAVAILABLE, cause.getStatusCode());
                assertEquals("in-flight", cause.getRequestId());

                var second = client.sendRpcRequest(request("fresh", "fastB", "2")).get(3, TimeUnit.SECONDS);
                assertEquals("fresh", second.getRequestId());
                assertEquals("ok:2", second.getData());
                assertNotEquals(original.id(), client.getChannel(address).id());
            } finally {
                pending.complete("late");
            }
        }
    }

    private static ExperimentService simpleService() {
        return simpleService(payload -> CompletableFuture.completedFuture("async:" + payload));
    }

    private static ExperimentService simpleService(Function<String, CompletionStage<String>> async) {
        return new ExperimentService() {
            @Override
            public String blockingA(String payload) {
                return "a:" + payload;
            }

            @Override
            public String fastB(String payload) {
                return "ok:" + payload;
            }

            @Override
            public CompletionStage<String> asyncA(String payload) {
                return async.apply(payload);
            }
        };
    }

    private static RpcRequest request(String requestId, String methodName, String arg) {
        return RpcRequest.builder()
                .requestId(requestId)
                .interfaceName(ExperimentService.class.getCanonicalName())
                .methodName(methodName)
                .parameters(new Object[]{arg})
                .paramTypes(new Class<?>[]{String.class})
                .group("")
                .version("")
                .build();
    }

    private static void awaitLatch(CountDownLatch latch, String name) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for " + name);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for " + name, e);
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition,
                                  long timeout, TimeUnit unit, String failureMessage) {
        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        while (System.nanoTime() < deadlineNanos) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.onSpinWait();
            Thread.yield();
        }
        assertTrue(condition.getAsBoolean(), failureMessage);
    }

    public interface ExperimentService {
        String blockingA(String payload);

        String fastB(String payload);

        CompletionStage<String> asyncA(String payload);
    }
}
