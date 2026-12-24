package github.javaguide.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

@AllArgsConstructor
@Getter
public enum RpcConfigEnum {

    RPC_CONFIG_PATH("rpc.properties"),
    REGISTRY_TYPE("rpc.registry.type"),
    LOAD_BALANCE("rpc.loadbalance"),
    NACOS_SERVER_ADDR("rpc.nacos.server-addr"),
    NACOS_NAMESPACE("rpc.nacos.namespace"),
    NACOS_USERNAME("rpc.nacos.username"),
    NACOS_PASSWORD("rpc.nacos.password"),
    ZK_ADDRESS("rpc.zookeeper.address"),
    ZK_CONNECTION_TIMEOUT_MILLIS("rpc.zookeeper.connection-timeout-millis"),
    ZK_SESSION_TIMEOUT_MILLIS("rpc.zookeeper.session-timeout-millis"),
    SERVER_HOST("rpc.server.host"),
    SERVER_BIND_HOST("rpc.server.bind-host"),
    SERIALIZATION("rpc.serialization"),
    COMPRESS("rpc.compress"),
    CONNECT_TIMEOUT_MILLIS("rpc.connect.timeout-millis"),
    REQUEST_TIMEOUT_MILLIS("rpc.request.timeout-millis"),
    SERVER_EXECUTOR_CORE_POOL_SIZE("rpc.server.executor.core-pool-size"),
    SERVER_EXECUTOR_MAX_POOL_SIZE("rpc.server.executor.max-pool-size"),
    SERVER_EXECUTOR_QUEUE_CAPACITY("rpc.server.executor.queue-capacity"),
    SERVER_EXECUTOR_KEEP_ALIVE_SECONDS("rpc.server.executor.keep-alive-seconds"),
    SERVER_EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS("rpc.server.executor.shutdown-timeout-seconds");

    private final String propertyValue;

}
