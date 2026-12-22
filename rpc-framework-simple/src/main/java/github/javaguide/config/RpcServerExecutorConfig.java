package github.javaguide.config;

import github.javaguide.enums.RpcConfigEnum;
import github.javaguide.utils.PropertiesFileUtil;
import github.javaguide.utils.RuntimeUtil;
import github.javaguide.utils.concurrent.threadpool.ThreadPoolFactoryUtil;

import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Bounded business thread-pool configuration for {@code NettyRpcServer}.
 *
 * <p>Always creates a {@link ThreadPoolExecutor} backed by a bounded {@link ArrayBlockingQueue}
 * and {@link ThreadPoolExecutor.AbortPolicy}, so overloaded requests fail fast with
 * {@code RESOURCE_EXHAUSTED} instead of growing unboundedly or falling back to Netty IO threads.</p>
 */
public final class RpcServerExecutorConfig {

    public static final int DEFAULT_CORE_POOL_SIZE = Math.max(4, RuntimeUtil.cpus() * 2);
    public static final int DEFAULT_MAX_POOL_SIZE = Math.max(DEFAULT_CORE_POOL_SIZE, RuntimeUtil.cpus() * 4);
    public static final int DEFAULT_QUEUE_CAPACITY = 256;
    public static final long DEFAULT_KEEP_ALIVE_SECONDS = 60L;
    public static final long DEFAULT_SHUTDOWN_TIMEOUT_SECONDS = 10L;
    public static final String DEFAULT_THREAD_NAME_PREFIX = "netty-rpc-business";

    private final int corePoolSize;
    private final int maximumPoolSize;
    private final int queueCapacity;
    private final long keepAliveSeconds;
    private final long shutdownTimeoutSeconds;

    private RpcServerExecutorConfig(int corePoolSize,
                                    int maximumPoolSize,
                                    int queueCapacity,
                                    long keepAliveSeconds,
                                    long shutdownTimeoutSeconds) {
        if (corePoolSize <= 0) {
            throw new IllegalArgumentException("corePoolSize must be positive: " + corePoolSize);
        }
        if (maximumPoolSize < corePoolSize) {
            throw new IllegalArgumentException(
                    "maximumPoolSize (" + maximumPoolSize + ") must be >= corePoolSize (" + corePoolSize + ")");
        }
        if (queueCapacity <= 0) {
            throw new IllegalArgumentException("queueCapacity must be positive: " + queueCapacity);
        }
        if (keepAliveSeconds < 0) {
            throw new IllegalArgumentException("keepAliveSeconds must be >= 0: " + keepAliveSeconds);
        }
        if (shutdownTimeoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "shutdownTimeoutSeconds must be positive: " + shutdownTimeoutSeconds);
        }
        this.corePoolSize = corePoolSize;
        this.maximumPoolSize = maximumPoolSize;
        this.queueCapacity = queueCapacity;
        this.keepAliveSeconds = keepAliveSeconds;
        this.shutdownTimeoutSeconds = shutdownTimeoutSeconds;
    }

    public static RpcServerExecutorConfig defaults() {
        return new RpcServerExecutorConfig(
                DEFAULT_CORE_POOL_SIZE,
                DEFAULT_MAX_POOL_SIZE,
                DEFAULT_QUEUE_CAPACITY,
                DEFAULT_KEEP_ALIVE_SECONDS,
                DEFAULT_SHUTDOWN_TIMEOUT_SECONDS);
    }

    public static RpcServerExecutorConfig of(int corePoolSize,
                                             int maximumPoolSize,
                                             int queueCapacity) {
        return new RpcServerExecutorConfig(
                corePoolSize,
                maximumPoolSize,
                queueCapacity,
                DEFAULT_KEEP_ALIVE_SECONDS,
                DEFAULT_SHUTDOWN_TIMEOUT_SECONDS);
    }

    public static RpcServerExecutorConfig load() {
        Properties properties = PropertiesFileUtil.readPropertiesFile(
                RpcConfigEnum.RPC_CONFIG_PATH.getPropertyValue());
        return from(properties == null ? new Properties() : properties);
    }

    public static RpcServerExecutorConfig from(Properties properties) {
        Objects.requireNonNull(properties, "properties cannot be null");
        int corePoolSize = parsePositiveInt(
                getProperty(properties, RpcConfigEnum.SERVER_EXECUTOR_CORE_POOL_SIZE,
                        String.valueOf(DEFAULT_CORE_POOL_SIZE)),
                RpcConfigEnum.SERVER_EXECUTOR_CORE_POOL_SIZE);
        int defaultMax = Math.max(corePoolSize, DEFAULT_MAX_POOL_SIZE);
        int maximumPoolSize = parsePositiveInt(
                getProperty(properties, RpcConfigEnum.SERVER_EXECUTOR_MAX_POOL_SIZE,
                        String.valueOf(defaultMax)),
                RpcConfigEnum.SERVER_EXECUTOR_MAX_POOL_SIZE);
        int queueCapacity = parsePositiveInt(
                getProperty(properties, RpcConfigEnum.SERVER_EXECUTOR_QUEUE_CAPACITY,
                        String.valueOf(DEFAULT_QUEUE_CAPACITY)),
                RpcConfigEnum.SERVER_EXECUTOR_QUEUE_CAPACITY);
        long keepAliveSeconds = parseNonNegativeLong(
                getProperty(properties, RpcConfigEnum.SERVER_EXECUTOR_KEEP_ALIVE_SECONDS,
                        String.valueOf(DEFAULT_KEEP_ALIVE_SECONDS)),
                RpcConfigEnum.SERVER_EXECUTOR_KEEP_ALIVE_SECONDS);
        long shutdownTimeoutSeconds = parsePositiveLong(
                getProperty(properties, RpcConfigEnum.SERVER_EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS,
                        String.valueOf(DEFAULT_SHUTDOWN_TIMEOUT_SECONDS)),
                RpcConfigEnum.SERVER_EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS);
        return new RpcServerExecutorConfig(
                corePoolSize,
                maximumPoolSize,
                queueCapacity,
                keepAliveSeconds,
                shutdownTimeoutSeconds);
    }

    /**
     * Creates a bounded business {@link ThreadPoolExecutor} owned by the caller.
     *
     * <p>Uses {@link ThreadPoolExecutor.AbortPolicy} so Netty IO threads never run business code.</p>
     */
    public ThreadPoolExecutor createExecutor() {
        return new ThreadPoolExecutor(
                corePoolSize,
                maximumPoolSize,
                keepAliveSeconds,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                ThreadPoolFactoryUtil.createThreadFactory(DEFAULT_THREAD_NAME_PREFIX, false),
                new ThreadPoolExecutor.AbortPolicy());
    }

    public int getCorePoolSize() {
        return corePoolSize;
    }

    public int getMaximumPoolSize() {
        return maximumPoolSize;
    }

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public long getKeepAliveSeconds() {
        return keepAliveSeconds;
    }

    public long getShutdownTimeoutSeconds() {
        return shutdownTimeoutSeconds;
    }

    private static String getProperty(Properties properties, RpcConfigEnum key, String defaultValue) {
        String propertyName = key.getPropertyValue();
        String systemValue = System.getProperty(propertyName);
        if (systemValue != null && !systemValue.trim().isEmpty()) {
            return systemValue.trim();
        }
        String value = properties.getProperty(propertyName, defaultValue);
        return value == null ? defaultValue : value.trim();
    }

    private static int parsePositiveInt(String value, RpcConfigEnum key) {
        long parsed = parsePositiveLong(value, key);
        if (parsed > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    key.getPropertyValue() + " must be a positive integer, but was: " + value);
        }
        return (int) parsed;
    }

    private static long parsePositiveLong(String value, RpcConfigEnum key) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0) {
                throw new IllegalArgumentException(
                        key.getPropertyValue() + " must be a positive integer, but was: " + value);
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    key.getPropertyValue() + " must be a positive integer, but was: " + value, e);
        }
    }

    private static long parseNonNegativeLong(String value, RpcConfigEnum key) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed < 0) {
                throw new IllegalArgumentException(
                        key.getPropertyValue() + " must be a non-negative integer, but was: " + value);
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    key.getPropertyValue() + " must be a non-negative integer, but was: " + value, e);
        }
    }
}
