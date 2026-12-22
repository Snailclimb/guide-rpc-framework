package github.javaguide.config;

import github.javaguide.enums.RpcConfigEnum;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.ThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RpcServerExecutorConfigTest {

    @Test
    void shouldLoadBoundedDefaultsAndAbortPolicy() {
        RpcServerExecutorConfig config = RpcServerExecutorConfig.from(new Properties());
        assertEquals(RpcServerExecutorConfig.DEFAULT_CORE_POOL_SIZE, config.getCorePoolSize());
        assertEquals(RpcServerExecutorConfig.DEFAULT_MAX_POOL_SIZE, config.getMaximumPoolSize());
        assertEquals(RpcServerExecutorConfig.DEFAULT_QUEUE_CAPACITY, config.getQueueCapacity());

        ThreadPoolExecutor executor = config.createExecutor();
        try {
            assertEquals(config.getQueueCapacity(), executor.getQueue().remainingCapacity());
            assertInstanceOf(ThreadPoolExecutor.AbortPolicy.class, executor.getRejectedExecutionHandler());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldParseConfiguredProperties() {
        Properties properties = new Properties();
        properties.setProperty(RpcConfigEnum.SERVER_EXECUTOR_CORE_POOL_SIZE.getPropertyValue(), "2");
        properties.setProperty(RpcConfigEnum.SERVER_EXECUTOR_MAX_POOL_SIZE.getPropertyValue(), "4");
        properties.setProperty(RpcConfigEnum.SERVER_EXECUTOR_QUEUE_CAPACITY.getPropertyValue(), "16");
        properties.setProperty(RpcConfigEnum.SERVER_EXECUTOR_KEEP_ALIVE_SECONDS.getPropertyValue(), "30");
        properties.setProperty(RpcConfigEnum.SERVER_EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS.getPropertyValue(), "5");

        RpcServerExecutorConfig config = RpcServerExecutorConfig.from(properties);
        assertEquals(2, config.getCorePoolSize());
        assertEquals(4, config.getMaximumPoolSize());
        assertEquals(16, config.getQueueCapacity());
        assertEquals(30L, config.getKeepAliveSeconds());
        assertEquals(5L, config.getShutdownTimeoutSeconds());
    }

    @Test
    void shouldRejectInvalidBounds() {
        assertThrows(IllegalArgumentException.class, () -> RpcServerExecutorConfig.of(0, 2, 10));
        assertThrows(IllegalArgumentException.class, () -> RpcServerExecutorConfig.of(4, 2, 10));
        assertThrows(IllegalArgumentException.class, () -> RpcServerExecutorConfig.of(2, 2, 0));
    }
}
