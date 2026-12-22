package github.javaguide.registry;

import github.javaguide.extension.SPI;

import java.net.InetSocketAddress;

/**
 * service registration
 *
 * @author shuang.kou
 * @createTime 2020年05月13日 08:39:00
 */
@SPI
public interface ServiceRegistry {
    /**
     * register service
     *
     * @param rpcServiceName    rpc service name
     * @param inetSocketAddress service address
     */
    void registerService(String rpcServiceName, InetSocketAddress inetSocketAddress);

    /** Withdraw all services published at this address, keeping discovery available. */
    default void unregisterServices(InetSocketAddress address) {
    }

    /** Release the process-wide client shared by registration and discovery. */
    default void close() {
    }
}
