package github.javaguide;

import github.javaguide.extension.ExtensionLoader;
import github.javaguide.loadbalance.LoadBalance;
import github.javaguide.loadbalance.loadbalancer.ConsistentHashLoadBalance;
import github.javaguide.loadbalance.loadbalancer.ConsistentHashLoadBalanceNew;
import github.javaguide.loadbalance.loadbalancer.RandomLoadBalance;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * @author: Zekun Fu
 * @date: 2025/6/8 19:58
 * @Description:
 */
public class ExtentionTest {

    @Test
    public void shouldKeepBothHashExtensionsAndRegisterRandom() {
        var loader = ExtensionLoader.getExtensionLoader(LoadBalance.class);
        assertInstanceOf(ConsistentHashLoadBalance.class, loader.getExtension("loadBalance"));
        assertInstanceOf(ConsistentHashLoadBalanceNew.class, loader.getExtension("loadBalanceNew"));
        assertInstanceOf(RandomLoadBalance.class, loader.getExtension("random"));
    }
}
