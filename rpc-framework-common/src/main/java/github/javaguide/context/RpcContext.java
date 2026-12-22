package github.javaguide.context;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Immutable per-invocation RPC context bound explicitly to the current thread via {@link Scope}.
 *
 * <p>Field sources and lifecycles (strictly local to the JVM; wire protocol is unchanged):</p>
 * <ul>
 *   <li>{@code requestId}: generated per invocation by {@code RpcClientProxy} on the client side,
 *       or populated from {@code RpcRequest.getRequestId()} on the server side. Scoped strictly to
 *       that single RPC invocation.</li>
 *   <li>{@code traceId} / {@code spanId}: local tracing identifiers established by the caller or
 *       framework entry point. Nested client calls inherit {@code traceId} when present, while
 *       receiving their own {@code requestId}. Not transmitted over the wire in Phase 1.</li>
 *   <li>{@code budget}: local execution budget (optional {@link Instant} deadline and remaining
 *       call count) established by the caller/orchestrator. Does not trigger remote cancellation.</li>
 *   <li>{@code principal}: local subject resolved within the host/server JVM. Never serialized or
 *       trusted as a cross-network credential, and omitted from {@link #toString()}.</li>
 * </ul>
 *
 * <p>{@link Scope} enforces owner-thread affinity and strict LIFO nesting order so a scope can
 * never be closed from another thread or out of order to corrupt an active principal/context.</p>
 */
public final class RpcContext {

    private static final ThreadLocal<Scope> CURRENT_SCOPE = new ThreadLocal<>();

    private final String requestId;
    private final String traceId;
    private final String spanId;
    private final CallBudget budget;
    private final String principal;
    private final Map<String, String> attributes;

    private RpcContext(Builder builder) {
        this.requestId = builder.requestId;
        this.traceId = builder.traceId;
        this.spanId = builder.spanId;
        this.budget = builder.budget;
        this.principal = builder.principal;
        this.attributes = builder.attributes.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(builder.attributes));
    }

    public static RpcContext current() {
        Scope scope = CURRENT_SCOPE.get();
        return scope == null ? null : scope.context;
    }

    public static Optional<RpcContext> currentOptional() {
        return Optional.ofNullable(current());
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Creates a fresh server-side invocation context bound solely to the incoming {@code requestId}.
     * Never inherits stale trace, budget, or principal values from a reused worker thread.
     */
    public static RpcContext forServerRequest(String requestId) {
        return builder().requestId(requestId).build();
    }

    /**
     * Derives a per-invocation client context for {@code requestId}, inheriting local trace,
     * budget, principal, and attributes from {@link #current()} if one is active.
     */
    public static RpcContext forClientCall(String requestId) {
        RpcContext parent = current();
        if (parent == null) {
            return builder().requestId(requestId).build();
        }
        return parent.toBuilder()
                .requestId(requestId)
                .spanId(null)
                .build();
    }

    /** Attaches this context to the current thread; must be closed on the same thread in LIFO order. */
    public Scope attach() {
        return pushScope(this);
    }

    /** Temporarily clears the current thread's context; must be closed on the same thread in LIFO order. */
    public static Scope detach() {
        return pushScope(null);
    }

    private static Scope pushScope(RpcContext context) {
        Scope previous = CURRENT_SCOPE.get();
        Scope scope = new Scope(context, previous, Thread.currentThread());
        CURRENT_SCOPE.set(scope);
        return scope;
    }

    public Runnable wrapRunnable(Runnable task) {
        Objects.requireNonNull(task, "task cannot be null");
        return () -> {
            try (Scope ignored = attach()) {
                task.run();
            }
        };
    }

    public <T> Callable<T> wrapCallable(Callable<T> task) {
        Objects.requireNonNull(task, "task cannot be null");
        return () -> {
            try (Scope ignored = attach()) {
                return task.call();
            }
        };
    }

    public <T> Supplier<T> wrapSupplier(Supplier<T> supplier) {
        Objects.requireNonNull(supplier, "supplier cannot be null");
        return () -> {
            try (Scope ignored = attach()) {
                return supplier.get();
            }
        };
    }

    public <T> BiConsumer<T, Throwable> wrapBiConsumer(BiConsumer<T, Throwable> consumer) {
        Objects.requireNonNull(consumer, "consumer cannot be null");
        return (value, throwable) -> {
            try (Scope ignored = attach()) {
                consumer.accept(value, throwable);
            }
        };
    }

    public Executor wrapExecutor(Executor delegate) {
        Objects.requireNonNull(delegate, "delegate executor cannot be null");
        return command -> delegate.execute(wrapRunnable(command));
    }

    /** Captures {@link #current()} at call time and binds it when {@code task} executes. */
    public static Runnable wrapCurrent(Runnable task) {
        Objects.requireNonNull(task, "task cannot be null");
        RpcContext captured = current();
        return () -> {
            try (Scope ignored = pushScope(captured)) {
                task.run();
            }
        };
    }

    /** Returns an {@link Executor} that captures {@link #current()} on every {@code execute} call. */
    public static Executor contextPropagatingExecutor(Executor delegate) {
        Objects.requireNonNull(delegate, "delegate executor cannot be null");
        return command -> delegate.execute(wrapCurrent(command));
    }

    public String getRequestId() {
        return requestId;
    }

    public String getTraceId() {
        return traceId;
    }

    public String getSpanId() {
        return spanId;
    }

    public CallBudget getBudget() {
        return budget;
    }

    public String getPrincipal() {
        return principal;
    }

    public Map<String, String> getAttributes() {
        return attributes;
    }

    public String getAttribute(String key) {
        return attributes.get(key);
    }

    public Builder toBuilder() {
        return new Builder()
                .requestId(requestId)
                .traceId(traceId)
                .spanId(spanId)
                .budget(budget)
                .principal(principal)
                .attributes(attributes);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof RpcContext that)) {
            return false;
        }
        return Objects.equals(requestId, that.requestId)
                && Objects.equals(traceId, that.traceId)
                && Objects.equals(spanId, that.spanId)
                && Objects.equals(budget, that.budget)
                && Objects.equals(principal, that.principal)
                && Objects.equals(attributes, that.attributes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(requestId, traceId, spanId, budget, principal, attributes);
    }

    @Override
    public String toString() {
        return "RpcContext{requestId='" + requestId + '\''
                + ", traceId='" + traceId + '\''
                + ", spanId='" + spanId + '\''
                + ", budget=" + budget + '}';
    }

    /**
     * Thread-affine, LIFO-ordered scope that restores the previous {@link RpcContext} on close.
     */
    public static final class Scope implements AutoCloseable {
        private final RpcContext context;
        private final Scope previous;
        private final Thread ownerThread;
        private boolean closed;

        private Scope(RpcContext context, Scope previous, Thread ownerThread) {
            this.context = context;
            this.previous = previous;
            this.ownerThread = ownerThread;
        }

        @Override
        public void close() {
            if (Thread.currentThread() != ownerThread) {
                throw new IllegalStateException(
                        "RpcContext.Scope must be closed on the thread that opened it");
            }
            if (closed) {
                return;
            }
            Scope active = CURRENT_SCOPE.get();
            if (active != this) {
                throw new IllegalStateException(
                        "RpcContext.Scope must be closed in nested LIFO order");
            }
            closed = true;
            if (previous == null) {
                CURRENT_SCOPE.remove();
            } else {
                CURRENT_SCOPE.set(previous);
            }
        }
    }

    /** Immutable local call budget (deadline and/or remaining call count). */
    public record CallBudget(Instant deadline, Integer remainingCalls) {
        public CallBudget {
            if (remainingCalls != null && remainingCalls < 0) {
                throw new IllegalArgumentException(
                        "remainingCalls must be >= 0: " + remainingCalls);
            }
        }

        public boolean isExpired(Instant now) {
            Objects.requireNonNull(now, "now cannot be null");
            return deadline != null && !now.isBefore(deadline);
        }

        public boolean hasCallsRemaining() {
            return remainingCalls == null || remainingCalls > 0;
        }
    }

    public static final class Builder {
        private String requestId;
        private String traceId;
        private String spanId;
        private CallBudget budget;
        private String principal;
        private final Map<String, String> attributes = new LinkedHashMap<>();

        private Builder() {
        }

        public Builder requestId(String requestId) {
            this.requestId = requestId;
            return this;
        }

        public Builder traceId(String traceId) {
            this.traceId = traceId;
            return this;
        }

        public Builder spanId(String spanId) {
            this.spanId = spanId;
            return this;
        }

        public Builder budget(CallBudget budget) {
            this.budget = budget;
            return this;
        }

        public Builder principal(String principal) {
            this.principal = principal;
            return this;
        }

        public Builder attribute(String key, String value) {
            Objects.requireNonNull(key, "attribute key cannot be null");
            if (value == null) {
                this.attributes.remove(key);
            } else {
                this.attributes.put(key, value);
            }
            return this;
        }

        public Builder attributes(Map<String, String> attributes) {
            this.attributes.clear();
            if (attributes != null) {
                attributes.forEach(this::attribute);
            }
            return this;
        }

        public RpcContext build() {
            return new RpcContext(this);
        }
    }
}
