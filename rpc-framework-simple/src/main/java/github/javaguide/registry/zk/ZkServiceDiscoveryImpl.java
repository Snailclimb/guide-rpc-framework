package github.javaguide.registry.zk;

import github.javaguide.registry.AbstractServiceDiscovery;
import github.javaguide.registry.zk.util.CuratorUtils;

import java.util.List;

public class ZkServiceDiscoveryImpl extends AbstractServiceDiscovery {
    @Override
    protected List<String> addresses(String rpcServiceName) {
        return CuratorUtils.getChildrenNodes(CuratorUtils.getZkClient(), rpcServiceName);
    }
}
