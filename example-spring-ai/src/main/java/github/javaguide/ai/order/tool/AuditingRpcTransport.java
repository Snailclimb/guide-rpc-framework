package github.javaguide.ai.order.tool;

import github.javaguide.remoting.dto.RpcRequest;
import github.javaguide.remoting.dto.RpcResponse;
import github.javaguide.remoting.transport.RpcRequestTransport;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Thin {@link RpcRequestTransport} wrapper that records the real wire {@code requestId} generated
 * by {@code RpcClientProxy} on the calling thread so tool audit records can correlate with RPC logs.
 */
public final class AuditingRpcTransport implements RpcRequestTransport {

    private final RpcRequestTransport delegate;
    private final ThreadLocal<String> lastRequestId = new ThreadLocal<>();

    public AuditingRpcTransport(RpcRequestTransport delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate transport cannot be null");
    }

    @Override
    public CompletableFuture<RpcResponse<Object>> sendRpcRequest(RpcRequest rpcRequest) {
        if (rpcRequest != null) {
            lastRequestId.set(rpcRequest.getRequestId());
        }
        return delegate.sendRpcRequest(rpcRequest);
    }

    public void clearLastRequestId() {
        lastRequestId.remove();
    }

    public String consumeLastRequestId() {
        String id = lastRequestId.get();
        lastRequestId.remove();
        return id == null ? "none" : id;
    }
}
