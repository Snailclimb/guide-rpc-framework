package github.javaguide.remoting.transport.netty.server;

import github.javaguide.config.RpcServiceConfig;
import github.javaguide.enums.CompressTypeEnum;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.exception.RpcServiceException;
import github.javaguide.enums.SerializationTypeEnum;
import github.javaguide.factory.SingletonFactory;
import github.javaguide.provider.ServiceProvider;
import github.javaguide.provider.impl.DefaultServiceProvider;
import github.javaguide.remoting.constants.RpcConstants;
import github.javaguide.remoting.dto.CredentialedRequest;
import github.javaguide.remoting.dto.RpcMessage;
import github.javaguide.remoting.dto.RpcRequest;
import github.javaguide.remoting.dto.RpcResponse;
import github.javaguide.remoting.handler.RpcRequestHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NettyRpcServerHandlerTest {

    @BeforeAll
    static void registerService() {
        ServiceProvider serviceProvider = SingletonFactory.getInstance(DefaultServiceProvider.class);
        serviceProvider.addService(RpcServiceConfig.builder()
                .service(new TeachingServiceImpl())
                .group("")
                .version("")
                .build());
    }

    @Test
    void missingOrFailingVerifierRejectsCredentialWithoutRevealingIt() {
        var broken = new NettyRpcServerHandler(Runnable::run, new RpcRequestHandler(), credential -> {
            throw new IllegalStateException(credential);
        });
        for (var handler : new NettyRpcServerHandler[]{new NettyRpcServerHandler(), broken}) {
            var channel = new EmbeddedChannel(handler);
            try {
                var message = requestMessage("auth-failure", "returnNull");
                message.setMessageType(RpcConstants.CREDENTIALED_REQUEST_TYPE);
                message.setData(new CredentialedRequest("demo-secret", (RpcRequest) message.getData()));
                channel.writeInbound(message);
                var failure = responseFrom(channel);
                assertEquals(RpcStatusCode.UNAUTHENTICATED.getCode(), failure.getCode());
                assertEquals("auth-failure", failure.getRequestId());
                assertFalse(failure.getMessage().contains("demo-secret"));
                assertTrue(channel.isActive());
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void shouldReturnFailureResponseWithoutClosingChannelWhenServiceThrows() {
        EmbeddedChannel channel = new EmbeddedChannel(new NettyRpcServerHandler());

        channel.writeInbound(requestMessage("failing-request", "fail"));
        RpcMessage responseMessage = channel.readOutbound();
        RpcResponse<?> response = (RpcResponse<?>) responseMessage.getData();

        assertEquals(RpcConstants.RESPONSE_TYPE, responseMessage.getMessageType());
        assertEquals(SerializationTypeEnum.HESSIAN.getCode(), responseMessage.getCodec());
        assertEquals(CompressTypeEnum.GZIP.getCode(), responseMessage.getCompress());
        assertEquals("failing-request", response.getRequestId());
        assertEquals(RpcStatusCode.INVALID_ARGUMENT.getCode(), response.getCode());
        assertTrue(response.getMessage().contains("teaching failure"));
        assertTrue(channel.isActive());

        channel.finishAndReleaseAll();
    }

    @Test
    void shouldAllowSuccessfulServiceToReturnNull() {
        EmbeddedChannel channel = new EmbeddedChannel(new NettyRpcServerHandler());

        channel.writeInbound(requestMessage("null-request", "returnNull"));
        RpcMessage responseMessage = channel.readOutbound();
        RpcResponse<?> response = (RpcResponse<?>) responseMessage.getData();

        assertEquals(RpcStatusCode.OK.getCode(), response.getCode());
        assertEquals("null-request", response.getRequestId());
        assertNull(response.getData());

        channel.finishAndReleaseAll();
    }

    @Test
    void shouldComposeAsynchronousServiceResultWithoutSerializingFuture() {
        EmbeddedChannel channel = new EmbeddedChannel(new NettyRpcServerHandler());

        channel.writeInbound(requestMessage("async-request", "asyncHello"));
        RpcResponse<?> response = responseFrom(channel);

        assertEquals(RpcStatusCode.OK.getCode(), response.getCode());
        assertEquals("hello asynchronously", response.getData());
        channel.finishAndReleaseAll();
    }

    @Test
    void shouldBeReusableAcrossIndependentClientChannels() {
        NettyRpcServerHandler handler = new NettyRpcServerHandler();
        EmbeddedChannel firstClient = new EmbeddedChannel(handler);
        EmbeddedChannel secondClient = new EmbeddedChannel(handler);

        firstClient.writeInbound(requestMessage("first-request", "returnNull"));
        secondClient.writeInbound(requestMessage("second-request", "returnNull"));

        assertEquals("first-request", responseFrom(firstClient).getRequestId());
        assertEquals("second-request", responseFrom(secondClient).getRequestId());
        firstClient.finishAndReleaseAll();
        secondClient.finishAndReleaseAll();
    }

    @Test
    void shouldReturnFailureResponseForInvalidRequestWithoutClosingChannel() {
        RpcRequest invalidRequest = RpcRequest.builder()
                .requestId("invalid-request")
                .methodName("returnNull")
                .parameters(null)
                .paramTypes(new Class<?>[0])
                .group("")
                .version("")
                .build();
        RpcMessage requestMessage = RpcMessage.builder()
                .requestId(43)
                .messageType(RpcConstants.REQUEST_TYPE)
                .codec(SerializationTypeEnum.HESSIAN.getCode())
                .compress(CompressTypeEnum.GZIP.getCode())
                .data(invalidRequest)
                .build();
        EmbeddedChannel channel = new EmbeddedChannel(new NettyRpcServerHandler());

        channel.writeInbound(requestMessage);
        RpcMessage responseMessage = channel.readOutbound();
        RpcResponse<?> response = (RpcResponse<?>) responseMessage.getData();

        assertEquals(43, responseMessage.getRequestId());
        assertEquals("invalid-request", response.getRequestId());
        assertEquals(RpcStatusCode.INVALID_ARGUMENT.getCode(), response.getCode());
        assertTrue(channel.isActive());
        channel.finishAndReleaseAll();
    }

    @Test
    void shouldNotExposeUnexpectedServiceExceptionDetails() {
        EmbeddedChannel channel = new EmbeddedChannel(new NettyRpcServerHandler());

        channel.writeInbound(requestMessage("unexpected-failure", "crash"));
        RpcResponse<?> response = responseFrom(channel);

        assertEquals(RpcStatusCode.INTERNAL.getCode(), response.getCode());
        assertEquals(RpcStatusCode.INTERNAL.getMessage(), response.getMessage());
        channel.finishAndReleaseAll();
    }

    @Test
    void shouldProcessRequestWithDedicatedServiceExecutor() {
        DefaultEventExecutorGroup executorGroup = new DefaultEventExecutorGroup(1);
        EmbeddedChannel channel = new EmbeddedChannel(
                new NettyRpcServerHandler(executorGroup));
        try {
            channel.writeInbound(requestMessage("offloaded-request", "returnNull"));
            executorGroup.submit(() -> { }).syncUninterruptibly();
            channel.runPendingTasks();

            RpcMessage responseMessage = channel.readOutbound();
            RpcResponse<?> response = (RpcResponse<?>) responseMessage.getData();
            assertEquals("offloaded-request", response.getRequestId());
            assertEquals(RpcStatusCode.OK.getCode(), response.getCode());
        } finally {
            channel.finishAndReleaseAll();
            executorGroup.shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    void shouldReturnResourceExhaustedAndKeepHeartbeatWorkingWhenBusinessExecutorRejects() {
        AtomicBoolean executedOnCaller = new AtomicBoolean(false);
        NettyRpcServerHandler handler = new NettyRpcServerHandler(command -> {
            executedOnCaller.set(false);
            throw new RejectedExecutionException("saturated");
        });
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            channel.writeInbound(requestMessage("overloaded-req-1", "returnNull"));
            RpcMessage rejectedMessage = channel.readOutbound();
            RpcResponse<?> rejectedResponse = (RpcResponse<?>) rejectedMessage.getData();

            assertEquals(RpcConstants.RESPONSE_TYPE, rejectedMessage.getMessageType());
            assertEquals(42, rejectedMessage.getRequestId());
            assertEquals("overloaded-req-1", rejectedResponse.getRequestId());
            assertEquals(RpcStatusCode.RESOURCE_EXHAUSTED.getCode(), rejectedResponse.getCode());
            assertFalse(executedOnCaller.get());
            assertTrue(channel.isActive());

            RpcMessage pingMessage = RpcMessage.builder()
                    .requestId(99)
                    .messageType(RpcConstants.HEARTBEAT_REQUEST_TYPE)
                    .codec(SerializationTypeEnum.HESSIAN.getCode())
                    .compress(CompressTypeEnum.GZIP.getCode())
                    .data(RpcConstants.PING)
                    .build();
            channel.writeInbound(pingMessage);
            RpcMessage pongMessage = channel.readOutbound();
            assertEquals(RpcConstants.HEARTBEAT_RESPONSE_TYPE, pongMessage.getMessageType());
            assertEquals(99, pongMessage.getRequestId());
            assertEquals(RpcConstants.PONG, pongMessage.getData());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void shouldRejectCallerRunsPolicyBusinessExecutor() {
        ThreadPoolExecutor callerRunsPool = new ThreadPoolExecutor(
                1, 1, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(1),
                new ThreadPoolExecutor.CallerRunsPolicy());
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> new NettyRpcServerHandler(callerRunsPool));
        } finally {
            callerRunsPool.shutdownNow();
        }
    }

    private static RpcResponse<?> responseFrom(EmbeddedChannel channel) {
        RpcMessage responseMessage = channel.readOutbound();
        assertEquals(42, responseMessage.getRequestId());
        return (RpcResponse<?>) responseMessage.getData();
    }

    private static RpcMessage requestMessage(String requestId, String methodName) {
        RpcRequest request = RpcRequest.builder()
                .requestId(requestId)
                .interfaceName(TeachingService.class.getCanonicalName())
                .methodName(methodName)
                .parameters(null)
                .paramTypes(new Class<?>[0])
                .group("")
                .version("")
                .build();
        return RpcMessage.builder()
                .requestId(42)
                .messageType(RpcConstants.REQUEST_TYPE)
                .codec(SerializationTypeEnum.HESSIAN.getCode())
                .compress(CompressTypeEnum.GZIP.getCode())
                .data(request)
                .build();
    }

    public interface TeachingService {
        String fail();

        String crash();

        CompletableFuture<String> asyncHello();

        String returnNull();
    }

    public static class TeachingServiceImpl implements TeachingService {
        @Override
        public String fail() {
            throw new RpcServiceException(
                    RpcStatusCode.INVALID_ARGUMENT, "teaching failure");
        }

        @Override
        public String crash() {
            throw new IllegalStateException("sensitive implementation detail");
        }

        @Override
        public CompletableFuture<String> asyncHello() {
            return CompletableFuture.completedFuture("hello asynchronously");
        }

        @Override
        public String returnNull() {
            return null;
        }
    }
}
