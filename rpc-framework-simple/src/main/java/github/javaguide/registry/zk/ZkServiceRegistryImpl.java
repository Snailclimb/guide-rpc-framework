package github.javaguide.registry.zk;

import github.javaguide.registry.ServiceRegistry;
import github.javaguide.registry.zk.util.CuratorUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.curator.framework.CuratorFramework;

import java.net.InetSocketAddress;

/**
 * service registration  based on zookeeper
 *
 * @author shuang.kou
 * @createTime 2020年05月31日 10:56:00
 */
@Slf4j
public class ZkServiceRegistryImpl implements ServiceRegistry {

    @Override
    public void registerService(String rpcServiceName, InetSocketAddress inetSocketAddress) {
        String servicePath = CuratorUtils.buildRegisterPath(rpcServiceName, inetSocketAddress);
        CuratorFramework zkClient = CuratorUtils.getZkClient();
        CuratorUtils.createEphemeralNode(zkClient, servicePath);
    }

    @Override
    public void unregisterServices(InetSocketAddress address) {
        CuratorFramework client = CuratorUtils.getExistingZkClient();
        if (client != null) {
            CuratorUtils.clearRegistry(client, address);
        }
    }

    @Override
    public void close() {
        CuratorUtils.closeZkClient();
    }
}
