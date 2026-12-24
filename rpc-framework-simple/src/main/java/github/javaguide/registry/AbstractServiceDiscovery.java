package github.javaguide.registry;

import github.javaguide.enums.LoadBalanceEnum;
import github.javaguide.enums.RpcConfigEnum;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.exception.RpcException;
import github.javaguide.extension.ExtensionLoader;
import github.javaguide.loadbalance.LoadBalance;
import github.javaguide.remoting.dto.RpcRequest;
import github.javaguide.utils.CollectionUtil;
import github.javaguide.utils.PropertiesFileUtil;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/** Both registries supply candidates. RPC routing and error semantics stay local. */
@Slf4j
public abstract class AbstractServiceDiscovery implements ServiceDiscovery {
    // Nacos shares this instance with publishers. Only a consumer needs routing configuration.
    @Getter(value = AccessLevel.PRIVATE, lazy = true)
    private final LoadBalance loadBalance = configuredLoadBalance(
            PropertiesFileUtil.readPropertiesFile(RpcConfigEnum.RPC_CONFIG_PATH.getPropertyValue()),
            System.getProperties());

    static LoadBalance configuredLoadBalance(Properties file, Properties system) {
        String key = RpcConfigEnum.LOAD_BALANCE.getPropertyValue();
        String value = system.getProperty(key, file == null ? null : file.getProperty(key));
        LoadBalanceEnum strategy = switch (value == null ? "consistent-hash" : value.trim().toLowerCase(Locale.ROOT)) {
            case "consistent-hash" -> LoadBalanceEnum.LOADBALANCENEW;
            case "random" -> LoadBalanceEnum.RANDOM;
            default -> throw new RpcException(RpcStatusCode.INVALID_ARGUMENT,
                    key + " must be consistent-hash or random");
        };
        return ExtensionLoader.getExtensionLoader(LoadBalance.class).getExtension(strategy.getName());
    }

    protected abstract List<String> addresses(String rpcServiceName);

    @Override
    public InetSocketAddress lookupService(RpcRequest rpcRequest) {
        LoadBalance routing = getLoadBalance();
        String rpcServiceName = rpcRequest.getRpcServiceName();
        List<String> serviceUrlList = addresses(rpcServiceName);
        if (CollectionUtil.isEmpty(serviceUrlList)) {
            throw new RpcException(RpcStatusCode.NOT_FOUND,
                    "No provider found for RPC service: " + rpcServiceName);
        }
        String targetServiceUrl = routing.selectServiceAddress(serviceUrlList, rpcRequest);
        log.info("Successfully found the service address:[{}]", targetServiceUrl);
        return parseServiceAddress(targetServiceUrl);
    }

    static InetSocketAddress parseServiceAddress(String targetServiceUrl) {
        if (targetServiceUrl == null) {
            throw invalidServiceAddress(null, null);
        }
        int portSeparator = targetServiceUrl.lastIndexOf(':');
        if (portSeparator <= 0 || portSeparator == targetServiceUrl.length() - 1) {
            throw invalidServiceAddress(targetServiceUrl, null);
        }
        String host = targetServiceUrl.substring(0, portSeparator);
        try {
            int port = Integer.parseInt(targetServiceUrl.substring(portSeparator + 1));
            if (port < 1 || port > 65_535) {
                throw new IllegalArgumentException("port out of range");
            }
            return new InetSocketAddress(host, port);
        } catch (IllegalArgumentException e) {
            throw invalidServiceAddress(targetServiceUrl, e);
        }
    }

    private static RpcException invalidServiceAddress(String address, Throwable cause) {
        return new RpcException(RpcStatusCode.DATA_LOSS,
                "Invalid service address: " + address,
                cause == null ? new IllegalArgumentException(String.valueOf(address)) : cause);
    }
}
