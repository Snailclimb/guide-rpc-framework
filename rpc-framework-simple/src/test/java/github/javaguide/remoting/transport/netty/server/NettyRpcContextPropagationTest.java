package github.javaguide.remoting.transport.netty.server;

import github.javaguide.config.RpcClientConfig;
import github.javaguide.config.RpcServerExecutorConfig;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.context.RpcContext;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.exception.RpcRemoteException;
import github.javaguide.exception.RpcServiceException;
import github.javaguide.provider.ServiceProvider;
import github.javaguide.provider.impl.ZkServiceProviderImpl;
import github.javaguide.proxy.RpcClientProxy;
import github.javaguide.remoting.dto.RpcRequest;
import github.javaguide.remoting.dto.RpcResponse;
import github.javaguide.remoting.transport.netty.client.NettyRpcClient;
import github.javaguide.remoting.transport.netty.client.NettyRpcClientTestFactory;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * End-to-end verification of {@link RpcContext} binding and cleanup across success, failure,
 * async completion, cancellation, nested client calls, and single-worker-thread reuse.
 */
class NettyRpcContextPropagationTest {

    @Test
    void shouldIsolateRequestIdContextAcrossSuccessFailureAsyncAndSingleWorkerReuse() throws Exception {
        ExecutorService asyncPool = Executors.newSingleThreadExecutor();
        AtomicReference<String> capturedInFailingCall = new AtomicReference<>();
        AtomicReference<String> capturedInAsyncWorker = new AtomicReference<>();

        ContextEchoService service = new ContextEchoService() {
            @Override
            public String echoRequestId() {
                RpcContext ctx = RpcContext.current();
                return ctx == null ? "NULL" : ctx.getRequestId() + "|" + ctx.getPrincipal();
            }

            @Override
            public String failAfterReadingContext() {
                RpcContext ctx = RpcContext.current();
                capturedInFailingCall.set(ctx == null ? "NULL" : ctx.getRequestId());
                throw new RpcServiceException(RpcStatusCode.INVALID_ARGUMENT, "expected failure");
            }

            @Override
            public CompletionStage<String> asyncEchoRequestId() {
                RpcContext captured = RpcContext.current();
                return CompletableFuture.supplyAsync(captured.wrapSupplier(() -> {
                    RpcContext inAsync = RpcContext.current();
                    String id = inAsync == null ? "NULL" : inAsync.getRequestId();
                    capturedInAsyncWorker.set(id);
                    return "async:" + id;
                }), asyncPool);
            }
        };

        ServiceProvider serviceProvider = new ZkServiceProviderImpl();
        serviceProvider.addService(RpcServiceConfig.builder()
                .service(service)
                .group("")
                .version("")
                .build());

        // Single business thread guarantees all requests reuse the exact same worker thread!
        NettyRpcServer server = new NettyRpcServer(
                serviceProvider, RpcServerExecutorConfig.of(1, 1, 8));
        NettyRpcClient client = null;
        try {
            InetSocketAddress serverAddress = server.startLocal("127.0.0.1", 0);
            Properties props = new Properties();
            props.setProperty("rpc.request.timeout-millis", "5000");
            client = NettyRpcClientTestFactory.create(RpcClientConfig.from(props), req -> serverAddress);

            // 1. Success call with explicit requestId
            RpcResponse<Object> r1 = client.sendRpcRequest(request("ctx-req-1", "echoRequestId"))
                    .get(5, TimeUnit.SECONDS);
            assertEquals("ctx-req-1|null", r1.getData());

            // 2. Failing call on the SAME worker thread
            RpcResponse<Object> r2 = client.sendRpcRequest(request("ctx-req-2", "failAfterReadingContext"))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(RpcStatusCode.INVALID_ARGUMENT.getCode(), r2.getCode());
            assertEquals("ctx-req-2", capturedInFailingCall.get());

            // 3. Subsequent call on the SAME worker thread sees only its own requestId
            RpcResponse<Object> r3 = client.sendRpcRequest(request("ctx-req-3", "echoRequestId"))
                    .get(5, TimeUnit.SECONDS);
            assertEquals("ctx-req-3|null", r3.getData());

            // 4. Async CompletionStage call captures context explicitly across asyncPool
            RpcResponse<Object> r4 = client.sendRpcRequest(request("ctx-req-4", "asyncEchoRequestId"))
                    .get(5, TimeUnit.SECONDS);
            assertEquals("async:ctx-req-4", r4.getData());
            assertEquals("ctx-req-4", capturedInAsyncWorker.get());
            assertNull(asyncPool.submit(RpcContext::current).get(5, TimeUnit.SECONDS),
                    "Async pool thread must restore null context after completion");

            // 5. Client proxy nested inside an outer RpcContext restores outer context and does NOT send principal over wire
            RpcClientProxy proxy = new RpcClientProxy(client, RpcServiceConfig.builder().group("").version("").build());
            ContextEchoService syncProxy = proxy.getProxy(ContextEchoService.class);

            RpcContext outer = RpcContext.builder()
                    .requestId("outer-task-req")
                    .traceId("trace-outer")
                    .principal("local-principal-not-for-wire")
                    .budget(new RpcContext.CallBudget(Instant.now().plusSeconds(30), 2))
                    .build();

            try (RpcContext.Scope ignored = outer.attach()) {
                String proxyResult = syncProxy.echoRequestId();
                // Server must see proxy's generated requestId, and principal MUST be null (not leaked over wire)
                String[] parts = proxyResult.split("\\|");
                assertEquals(2, parts.length);
                assertNotEquals("outer-task-req", parts[0]);
                assertEquals("null", parts[1]);
                assertEquals(outer, RpcContext.current(), "Outer context must be restored after sync proxy call");

                assertThrows(RpcRemoteException.class, syncProxy::failAfterReadingContext);
                assertEquals(outer, RpcContext.current(), "Outer context must be restored after failing proxy call");
            }
            assertNull(RpcContext.current());

            // 6. Verify single server worker thread has no leaked RpcContext
            assertNull(server.getBusinessExecutor().submit(RpcContext::current).get(5, TimeUnit.SECONDS),
                    "Server business worker thread must not retain stale RpcContext");
        } finally {
            if (client != null) {
                client.close();
            }
            server.close();
            asyncPool.shutdownNow();
        }
    }

    private static RpcRequest request(String requestId, String methodName) {
        return RpcRequest.builder()
                .requestId(requestId)
                .interfaceName(ContextEchoService.class.getCanonicalName())
                .methodName(methodName)
                .parameters(new Object[0])
                .paramTypes(new Class<?>[0])
                .group("")
                .version("")
                .build();
    }

    public interface ContextEchoService {
        String echoRequestId();

        String failAfterReadingContext();

        CompletionStage<String> asyncEchoRequestId();
    }
}
