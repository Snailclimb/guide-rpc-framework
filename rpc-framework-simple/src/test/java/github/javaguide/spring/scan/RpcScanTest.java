package github.javaguide.spring.scan;

import github.javaguide.annotation.RpcScan;
import github.javaguide.annotation.RpcService;
import github.javaguide.provider.ServiceProvider;
import github.javaguide.remoting.dto.RpcRequest;
import github.javaguide.remoting.handler.RpcRequestHandler;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.stereotype.Component;

import static org.junit.jupiter.api.Assertions.*;

class RpcScanTest {
    @RpcScan
    static class Application {}

    @Component
    static class OrdinaryComponent {}

    public interface Greeting {
        String hello();
    }

    @RpcService(group = "test", version = "v1")
    static class GreetingService implements Greeting {
        public String hello() {
            return "hello";
        }
    }

    @Test
    void shouldScanOnlyServicesInApplicationPackageAndKeepEachRegistryLocal() {
        try (var first = new AnnotationConfigApplicationContext(Application.class);
             var second = new AnnotationConfigApplicationContext(Application.class)) {
            assertTrue(first.getBeansOfType(OrdinaryComponent.class).isEmpty());
            assertFalse(first.getBeanFactory().containsSingleton("nettyRpcClient"));
            RpcRequest request = RpcRequest.builder()
                    .interfaceName(Greeting.class.getCanonicalName())
                    .group("test").version("v1")
                    .methodName("hello").paramTypes(new Class<?>[0]).build();
            for (var context : new AnnotationConfigApplicationContext[]{first, second}) {
                ServiceProvider provider = context.getBean(ServiceProvider.class);
                assertSame(context.getBean(Greeting.class), provider.getService(request.getRpcServiceName()));
                assertEquals("hello", new RpcRequestHandler(provider).handle(request));
            }
        }
    }
}
