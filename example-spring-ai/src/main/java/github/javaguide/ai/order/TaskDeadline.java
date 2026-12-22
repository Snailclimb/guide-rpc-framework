package github.javaguide.ai.order;

import github.javaguide.context.RpcContext;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** One local, monotonic deadline shared by all model turns and tool invocations of a question. */
public final class TaskDeadline {
    private final long endNanos;

    public TaskDeadline(Duration timeout) {
        if (!timeout.isPositive()) {
            throw new IllegalArgumentException("Task timeout must be positive");
        }
        endNanos = System.nanoTime() + timeout.toNanos();
    }

    public long remainingNanos() {
        return Math.max(0, endNanos - System.nanoTime());
    }

    public boolean expired() {
        return remainingNanos() == 0;
    }

    /** Keep orchestration on the caller. Only the blocking operation can outlive cancellation. */
    public <T> T call(Supplier<T> operation) throws TimeoutException {
        if (expired()) {
            throw new TimeoutException();
        }
        FutureTask<T> task = new FutureTask<>(() -> {
            if (expired()) {
                throw new TimeoutException();
            }
            return operation.get();
        });
        Thread.startVirtualThread(RpcContext.wrapCurrent(task));
        try {
            T value = task.get(remainingNanos(), TimeUnit.NANOSECONDS);
            if (expired()) {
                throw new TimeoutException();
            }
            return value;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof TimeoutException timeout) {
                throw timeout;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Task execution failed", cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Order query interrupted", e);
        } finally {
            task.cancel(true);
        }
    }
}
