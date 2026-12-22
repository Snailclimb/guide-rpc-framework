package github.javaguide.ai.order.tool;

import github.javaguide.ai.order.TaskDeadline;
import github.javaguide.remoting.dto.RpcRequest;
import github.javaguide.remoting.dto.RpcResponse;
import github.javaguide.remoting.transport.RpcRequestTransport;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Thin {@link RpcRequestTransport} wrapper that records the real wire {@code requestId} generated
 * by {@code RpcClientProxy} on the calling thread so tool audit records can correlate with RPC logs.
 */
public final class AuditingRpcTransport implements RpcRequestTransport {

    private final RpcRequestTransport delegate;
    private final ThreadLocal<String> lastRequestId = new ThreadLocal<>();
    private final ScopedValue<Invocation> invocation = ScopedValue.newInstance();

    // The caller can audit the request ID even when it stops waiting for a blocking callback.
    Invocation begin(TaskDeadline deadline) {
        return new Invocation(deadline);
    }

    final class Invocation {
        private final TaskDeadline deadline;
        private volatile String requestId = "none";

        private Invocation(TaskDeadline deadline) {
            this.deadline = deadline;
        }

        String requestId() {
            return requestId;
        }

        <T> T run(Supplier<T> action) {
            return ScopedValue.where(invocation, this).call(action::get);
        }
    }

    public AuditingRpcTransport(RpcRequestTransport delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate transport cannot be null");
    }

    @Override
    public CompletableFuture<RpcResponse<Object>> sendRpcRequest(RpcRequest rpcRequest) {
        if (invocation.isBound()) {
            Invocation call = invocation.get();
            if (call.deadline.expired()) {
                return CompletableFuture.failedFuture(new TimeoutException());
            }
            call.requestId = rpcRequest.getRequestId();
        } else if (rpcRequest != null) {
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
