package github.javaguide.context;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RpcContextTest {

    @AfterEach
    void ensureCleanThreadLocal() {
        assertNull(RpcContext.current(), "Test thread must not retain stale RpcContext");
    }

    @Test
    void shouldAttachRestoreAndBeIdempotentOnClose() {
        RpcContext ctx = RpcContext.builder()
                .requestId("req-1")
                .traceId("trace-1")
                .principal("alice")
                .budget(new RpcContext.CallBudget(Instant.now().plusSeconds(30), 3))
                .attribute("env", "test")
                .build();

        RpcContext.Scope scope = ctx.attach();
        assertEquals(ctx, RpcContext.current());
        scope.close();
        assertNull(RpcContext.current());
        // Idempotent close on owner thread must not throw or corrupt state
        scope.close();
        assertNull(RpcContext.current());
    }

    @Test
    void shouldRestorePreviousContextOnExceptionAndNesting() {
        RpcContext outer = RpcContext.builder()
                .requestId("req-outer")
                .traceId("trace-100")
                .principal("user-a")
                .budget(new RpcContext.CallBudget(Instant.now().plusSeconds(60), 5))
                .build();

        try (RpcContext.Scope outerScope = outer.attach()) {
            assertEquals("req-outer", RpcContext.current().getRequestId());

            RpcContext derivedClient = RpcContext.forClientCall("req-child-1");
            assertEquals("req-child-1", derivedClient.getRequestId());
            assertEquals("trace-100", derivedClient.getTraceId());
            assertEquals("user-a", derivedClient.getPrincipal());
            assertEquals(outer.getBudget(), derivedClient.getBudget());

            RuntimeException thrown = assertThrows(RuntimeException.class, () -> {
                try (RpcContext.Scope innerScope = derivedClient.attach()) {
                    assertEquals("req-child-1", RpcContext.current().getRequestId());
                    throw new IllegalStateException("boom");
                }
            });
            assertEquals("boom", thrown.getMessage());

            // Outer context must be fully restored after inner exception
            assertEquals(outer, RpcContext.current());

            // Server request context must start clean without inheriting caller principal/trace
            RpcContext serverCtx = RpcContext.forServerRequest("req-srv-1");
            try (RpcContext.Scope serverScope = serverCtx.attach()) {
                assertEquals("req-srv-1", RpcContext.current().getRequestId());
                assertNull(RpcContext.current().getTraceId());
                assertNull(RpcContext.current().getPrincipal());
                assertNull(RpcContext.current().getBudget());
            }
            assertEquals(outer, RpcContext.current());
        }
    }

    @Test
    void shouldRejectCrossThreadScopeCloseWithoutCorruptingOtherThreadPrincipal() throws Exception {
        ExecutorService otherThread = Executors.newSingleThreadExecutor();
        RpcContext aliceCtx = RpcContext.builder().requestId("req-alice").principal("alice").build();
        RpcContext bobCtx = RpcContext.builder().requestId("req-bob").principal("bob").build();

        try (RpcContext.Scope aliceScope = aliceCtx.attach()) {
            String bobPrincipalAfterAttempt = otherThread.submit(() -> {
                try (RpcContext.Scope bobScope = bobCtx.attach()) {
                    assertThrows(IllegalStateException.class, aliceScope::close);
                    return RpcContext.current().getPrincipal();
                }
            }).get(5, TimeUnit.SECONDS);

            assertEquals("bob", bobPrincipalAfterAttempt,
                    "Cross-thread close attempt must not alter the other thread's principal");
            assertEquals("alice", RpcContext.current().getPrincipal(),
                    "Owner thread context must remain intact after failed cross-thread close");
        } finally {
            otherThread.shutdownNow();
        }
    }

    @Test
    void shouldRejectOutOfOrderNestedScopeClose() {
        RpcContext outerCtx = RpcContext.builder().requestId("req-outer").principal("alice").build();
        RpcContext innerCtx = RpcContext.builder().requestId("req-inner").principal("bob").build();

        RpcContext.Scope outerScope = outerCtx.attach();
        RpcContext.Scope innerScope = innerCtx.attach();
        try {
            assertThrows(IllegalStateException.class, outerScope::close);
            assertEquals("bob", RpcContext.current().getPrincipal(),
                    "Out-of-order close must not pop the active inner scope");
        } finally {
            innerScope.close();
            assertEquals("alice", RpcContext.current().getPrincipal());
            outerScope.close();
        }
        assertNull(RpcContext.current());
    }

    @Test
    void toStringShouldNotExposePrincipalOrAttributes() {
        RpcContext ctx = RpcContext.builder()
                .requestId("req-safe")
                .traceId("trace-safe")
                .principal("secret-principal-alice")
                .attribute("authTag", "secret-attr-value")
                .build();

        String rendered = ctx.toString();
        assertTrue(rendered.contains("req-safe"), rendered);
        assertTrue(rendered.contains("trace-safe"), rendered);
        assertFalse(rendered.contains("secret-principal-alice"), rendered);
        assertFalse(rendered.contains("secret-attr-value"), rendered);
        assertFalse(rendered.contains("authTag"), rendered);
    }

    @Test
    void shouldPropagateExplicitlyAcrossThreadsWithoutLeakingOnReusedWorkerThread() throws Exception {
        ExecutorService singleWorker = Executors.newSingleThreadExecutor();
        try {
            RpcContext workerPreExisting = RpcContext.builder().requestId("worker-baseline").build();
            AtomicReference<String> seenInFirst = new AtomicReference<>();
            AtomicReference<String> seenInSecond = new AtomicReference<>();
            AtomicReference<String> seenAfterTasks = new AtomicReference<>();

            RpcContext req1 = RpcContext.builder().requestId("req-1").traceId("t-1").build();
            RpcContext req2 = RpcContext.builder().requestId("req-2").traceId("t-2").build();

            Executor propagating = RpcContext.contextPropagatingExecutor(singleWorker);

            CompletableFuture<Void> f1 = new CompletableFuture<>();
            try (RpcContext.Scope s1 = req1.attach()) {
                propagating.execute(() -> {
                    seenInFirst.set(RpcContext.current().getRequestId() + ":" + RpcContext.current().getTraceId());
                    f1.complete(null);
                });
            }
            f1.get(5, TimeUnit.SECONDS);

            // Submit a task with NO context on caller thread -> worker must see null, not req-1
            CompletableFuture<Void> fEmpty = new CompletableFuture<>();
            propagating.execute(() -> {
                seenAfterTasks.set(RpcContext.current() == null ? "NULL" : RpcContext.current().getRequestId());
                fEmpty.complete(null);
            });
            fEmpty.get(5, TimeUnit.SECONDS);

            // Run req-2 wrapped task inside a worker thread that temporarily has workerPreExisting attached
            CompletableFuture<String> nestedRestoreCheck = CompletableFuture.supplyAsync(() -> {
                try (RpcContext.Scope base = workerPreExisting.attach()) {
                    req2.wrapRunnable(() -> seenInSecond.set(RpcContext.current().getRequestId())).run();
                    return RpcContext.current().getRequestId();
                }
            }, singleWorker);

            assertEquals("worker-baseline", nestedRestoreCheck.get(5, TimeUnit.SECONDS));
            assertEquals("req-1:t-1", seenInFirst.get());
            assertEquals("NULL", seenAfterTasks.get());
            assertEquals("req-2", seenInSecond.get());

            // Confirm worker thread is completely clean afterwards
            assertNull(singleWorker.submit(RpcContext::current).get(5, TimeUnit.SECONDS));
        } finally {
            singleWorker.shutdownNow();
        }
    }

    @Test
    void shouldRestoreContextOnAsyncCompletionAndCancellation() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            RpcContext reqCtx = RpcContext.builder().requestId("req-async-1").traceId("t-async").build();
            AtomicReference<String> completedCtxId = new AtomicReference<>();
            AtomicReference<String> cancelledCtxId = new AtomicReference<>();

            CompletableFuture<String> asyncOk = new CompletableFuture<>();
            CompletableFuture<String> asyncOkDone = asyncOk.whenCompleteAsync(
                    reqCtx.wrapBiConsumer((value, err) -> completedCtxId.set(RpcContext.current().getRequestId())),
                    worker);
            asyncOk.complete("ok");
            assertEquals("ok", asyncOkDone.get(5, TimeUnit.SECONDS));
            assertEquals("req-async-1", completedCtxId.get());

            CompletableFuture<String> asyncCancel = new CompletableFuture<>();
            CompletableFuture<String> asyncCancelDone = asyncCancel.whenCompleteAsync(
                    reqCtx.wrapBiConsumer((value, err) -> {
                        if (err instanceof CancellationException) {
                            cancelledCtxId.set(RpcContext.current().getRequestId());
                        }
                    }),
                    worker);
            assertTrue(asyncCancel.cancel(true));
            CompletionException cancelErr =
                    assertThrows(CompletionException.class, asyncCancelDone::join);
            assertTrue(cancelErr.getCause() instanceof CancellationException);
            assertEquals("req-async-1", cancelledCtxId.get());

            // Worker thread must have no residual context after both completion and cancellation
            assertNull(worker.submit(RpcContext::current).get(5, TimeUnit.SECONDS));
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void shouldValidateCallBudget() {
        Instant now = Instant.now();
        RpcContext.CallBudget active = new RpcContext.CallBudget(now.plusSeconds(10), 2);
        assertFalse(active.isExpired(now));
        assertTrue(active.hasCallsRemaining());

        RpcContext.CallBudget expired = new RpcContext.CallBudget(now.minusSeconds(1), 0);
        assertTrue(expired.isExpired(now));
        assertFalse(expired.hasCallsRemaining());

        assertThrows(IllegalArgumentException.class, () -> new RpcContext.CallBudget(now, -1));
    }
}
