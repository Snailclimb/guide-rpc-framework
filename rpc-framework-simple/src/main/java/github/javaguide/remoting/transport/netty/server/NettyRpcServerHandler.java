package github.javaguide.remoting.transport.netty.server;

import github.javaguide.context.RpcContext;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.remoting.constants.RpcConstants;
import github.javaguide.remoting.dto.CredentialedRequest;
import github.javaguide.remoting.dto.RpcMessage;
import github.javaguide.remoting.dto.RpcRequest;
import github.javaguide.remoting.dto.RpcResponse;
import github.javaguide.remoting.handler.RpcRequestHandler;
import github.javaguide.remoting.handler.RpcResponseFactory;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.ReferenceCountUtil;
import lombok.extern.slf4j.Slf4j;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Function;

/**
 * Customize the ChannelHandler of the server to process the data sent by the client.
 *
 * <p>Heartbeats are answered directly on the Netty IO event loop so connection liveness stays
 * responsive even when business threads are saturated. Each RPC request is submitted independently
 * to the shared bounded business executor rather than pinned to a single per-channel thread.
 * Therefore, independent requests on the same connection may execute concurrently and return out of
 * order; callers that require strict ordering must chain requests or coordinate by a business key.
 * When the business executor rejects a task, the IO thread immediately replies with
 * {@link RpcStatusCode#RESOURCE_EXHAUSTED} carrying the original {@code requestId} and never runs
 * business code on the IO thread.
 *
 * @author shuang.kou
 * @createTime 2020年05月25日 20:44:00
 */
@Slf4j
@ChannelHandler.Sharable
public class NettyRpcServerHandler extends ChannelInboundHandlerAdapter {

    private final RpcRequestHandler rpcRequestHandler;
    private final Executor businessExecutor;
    private final Function<String, String> authenticate;

    public NettyRpcServerHandler() {
        this(Runnable::run, new RpcRequestHandler());
    }

    NettyRpcServerHandler(Executor businessExecutor) {
        this(businessExecutor, new RpcRequestHandler());
    }

    NettyRpcServerHandler(Executor businessExecutor, RpcRequestHandler rpcRequestHandler) {
        this(businessExecutor, rpcRequestHandler, null);
    }

    NettyRpcServerHandler(Executor businessExecutor, RpcRequestHandler rpcRequestHandler,
                          Function<String, String> authenticate) {
        this.authenticate = authenticate;
        this.rpcRequestHandler = Objects.requireNonNull(
                rpcRequestHandler, "RPC request handler cannot be null");
        this.businessExecutor = Objects.requireNonNull(
                businessExecutor, "Business executor cannot be null");
        if (businessExecutor instanceof ThreadPoolExecutor threadPoolExecutor
                && threadPoolExecutor.getRejectedExecutionHandler()
                instanceof ThreadPoolExecutor.CallerRunsPolicy) {
            throw new IllegalArgumentException(
                    "CallerRunsPolicy is forbidden for NettyRpcServerHandler business executor");
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        try {
            if (!(msg instanceof RpcMessage)) {
                throw new IllegalArgumentException("Unsupported inbound message: " + msg);
            }
            RpcMessage requestMessage = (RpcMessage) msg;
            log.info("Received RPC message type={} wireRequestId={}",
                    requestMessage.getMessageType(), requestMessage.getRequestId());
            RpcMessage responseMessage = RpcMessage.builder()
                    .codec(requestMessage.getCodec())
                    .compress(requestMessage.getCompress())
                    .requestId(requestMessage.getRequestId())
                    .build();
            if (requestMessage.getMessageType() == RpcConstants.HEARTBEAT_REQUEST_TYPE) {
                responseMessage.setMessageType(RpcConstants.HEARTBEAT_RESPONSE_TYPE);
                responseMessage.setData(RpcConstants.PONG);
            } else if (requestMessage.getMessageType() == RpcConstants.REQUEST_TYPE) {
                responseMessage.setMessageType(RpcConstants.RESPONSE_TYPE);
                dispatchRequest(ctx, responseMessage, (RpcRequest) requestMessage.getData(), null);
                return;
            } else if (requestMessage.getMessageType() == RpcConstants.CREDENTIALED_REQUEST_TYPE) {
                CredentialedRequest envelope = (CredentialedRequest) requestMessage.getData();
                responseMessage.setMessageType(RpcConstants.RESPONSE_TYPE);
                dispatchRequest(ctx, responseMessage, envelope.getRequest(), envelope);
                return;
            } else {
                throw new IllegalArgumentException(
                        "Server cannot handle message type: " + requestMessage.getMessageType());
            }
            ctx.writeAndFlush(responseMessage).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
        } finally {
            //Ensure that ByteBuf is released, otherwise there may be memory leaks
            ReferenceCountUtil.release(msg);
        }
    }

    private void dispatchRequest(ChannelHandlerContext ctx, RpcMessage responseMessage,
                                 RpcRequest rpcRequest, CredentialedRequest envelope) {
        try {
            businessExecutor.execute(() -> handleRequest(rpcRequest, envelope)
                    .whenComplete((rpcResponse, throwable) -> {
                        RpcResponse<Object> response = throwable == null
                                ? rpcResponse
                                : failureResponse(rpcRequest, throwable);
                        responseMessage.setData(response);
                        ctx.writeAndFlush(responseMessage)
                                .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
                    }));
        } catch (RejectedExecutionException e) {
            log.warn("RPC server business executor rejected request requestId={}",
                    rpcRequest == null ? null : rpcRequest.getRequestId(), e);
            responseMessage.setData(RpcResponse.fail(
                    RpcStatusCode.RESOURCE_EXHAUSTED,
                    rpcRequest == null ? null : rpcRequest.getRequestId(),
                    "RPC server business executor is overloaded"));
            ctx.writeAndFlush(responseMessage)
                    .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
        }
    }

    private CompletionStage<RpcResponse<Object>> handleRequest(
            RpcRequest rpcRequest, CredentialedRequest envelope) {
        String requestId = rpcRequest == null ? null : rpcRequest.getRequestId();
        String principal = null;
        if (authenticate != null || envelope != null) {
            principal = verifyCredential(envelope);
            if (principal == null || principal.isBlank()) {
                return CompletableFuture.completedFuture(
                        RpcResponse.fail(RpcStatusCode.UNAUTHENTICATED, requestId, "Authentication required"));
            }
        }
        RpcContext requestContext = principal == null
                ? RpcContext.forServerRequest(requestId)
                : RpcContext.builder().requestId(requestId).principal(principal).build();
        try (RpcContext.Scope ignored = requestContext.attach()) {
            Object result = rpcRequestHandler.handle(rpcRequest);
            if (result instanceof CompletionStage<?> resultStage) {
                return resultStage.handle((value, throwable) -> {
                    try (RpcContext.Scope callbackScope = requestContext.attach()) {
                        if (throwable != null) {
                            return failureResponse(rpcRequest, throwable);
                        }
                        log.info("Completed asynchronous RPC request requestId={}", requestId);
                        return RpcResponse.success(value, requestId);
                    }
                });
            }
            log.info("Completed RPC request requestId={}", requestId);
            return CompletableFuture.completedFuture(
                    RpcResponse.success(result, requestId));
        } catch (RuntimeException exception) {
            return CompletableFuture.completedFuture(
                    failureResponse(rpcRequest, exception));
        }
    }

    private String verifyCredential(CredentialedRequest envelope) {
        if (authenticate == null || envelope == null || envelope.getCredential() == null
                || envelope.getCredential().isBlank()) {
            return null;
        }
        try {
            return authenticate.apply(envelope.getCredential());
        } catch (RuntimeException ignored) {
            // A verifier exception can include secrets. Report only the request ID.
            log.warn("Credential verification failed requestId={}",
                    envelope.getRequest() == null ? null : envelope.getRequest().getRequestId());
            return null;
        }
    }

    private RpcResponse<Object> failureResponse(RpcRequest rpcRequest, Throwable throwable) {
        String requestId = rpcRequest == null ? null : rpcRequest.getRequestId();
        RpcStatusCode statusCode = RpcResponseFactory.statusOf(throwable);
        if (statusCode == RpcStatusCode.INTERNAL
                || statusCode == RpcStatusCode.UNKNOWN
                || statusCode == RpcStatusCode.DATA_LOSS) {
            log.error("RPC invocation failed status={} requestId={} service={} method={}",
                    statusCode, requestId,
                    rpcRequest == null ? null : rpcRequest.getInterfaceName(),
                    rpcRequest == null ? null : rpcRequest.getMethodName(), throwable);
        } else {
            log.warn("RPC invocation rejected status={} requestId={} service={} method={}",
                    statusCode, requestId,
                    rpcRequest == null ? null : rpcRequest.getInterfaceName(),
                    rpcRequest == null ? null : rpcRequest.getMethodName());
        }
        return RpcResponseFactory.failure(requestId, throwable);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            IdleState state = ((IdleStateEvent) evt).state();
            if (state == IdleState.READER_IDLE) {
                log.info("idle check happen, so close the connection");
                ctx.close();
            }
        } else {
            super.userEventTriggered(ctx, evt);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.error("Server transport exception", cause);
        ctx.close();
    }
}
