package github.javaguide.spring;

import github.javaguide.annotation.RpcReference;
import github.javaguide.annotation.RpcService;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.exception.RpcException;
import github.javaguide.provider.ServiceProvider;
import github.javaguide.remoting.transport.RpcRequestTransport;
import github.javaguide.utils.RpcServiceNameBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.lang.reflect.Proxy;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

class RpcSpringIntegrationTest {
    interface Greeting {
        String hello();
    }

    interface Marker {}

    @RpcService(interfaceClass = Greeting.class)
    static class ExplicitService implements Marker, Greeting {
        public String hello() {
            return "hello";
        }
    }

    @Test
    void shouldRegisterOnlyTheSelectedInterface() {
        try (var context = new AnnotationConfigApplicationContext(RpcConfiguration.class, ExplicitService.class)) {
            ServiceProvider provider = context.getBean(ServiceProvider.class);
            assertSame(context.getBean(ExplicitService.class),
                    provider.getService(RpcServiceNameBuilder.build(Greeting.class.getCanonicalName(), "", "")));
            assertThrows(RpcException.class, () -> provider.getService(
                    RpcServiceNameBuilder.build(Marker.class.getCanonicalName(), "", "")));
        }
    }

    @Test
    void shouldReadTheAnnotationFromTheTargetAndRegisterTheProxy() {
        Object proxy = new ProxyFactory(new ExplicitService()).getProxy();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(RpcConfiguration.class);
            context.registerBean("greeting", Greeting.class, () -> (Greeting) proxy);
            context.refresh();
            ServiceProvider provider = context.getBean(ServiceProvider.class);
            String key = RpcServiceNameBuilder.build(Greeting.class.getCanonicalName(), "", "");
            assertSame(proxy, provider.getService(key));
        }
    }

    @RpcService
    static class AmbiguousService implements Marker, Greeting {
        public String hello() {
            return "hello";
        }
    }

    @RpcService(interfaceClass = Greeting.class)
    static class WrongInterface implements Marker {}

    @RpcService(interfaceClass = Object.class)
    static class NotAnInterface implements Marker {}

    @RpcService
    static class NoInterface {}

    @Test
    void shouldFailAtStartupForAmbiguousOrInvalidServiceInterfaces() {
        for (Class<?> type : new Class<?>[]{AmbiguousService.class, WrongInterface.class,
                NotAnInterface.class, NoInterface.class}) {
            BeanCreationException error = assertThrows(BeanCreationException.class,
                    () -> new AnnotationConfigApplicationContext(RpcConfiguration.class, type));
            assertTrue(error.getMessage().contains("@RpcService"), type.getName());
        }
    }

    static class ClientBase implements InitializingBean {
        @RpcReference
        private Greeting greeting;

        @Override
        public void afterPropertiesSet() {
            assertTrue(Proxy.isProxyClass(greeting.getClass()));
        }
    }

    static class Client extends ClientBase {}

    @Test
    void shouldInjectInheritedFieldsBeforeInitAndCloseOnlyTheOwningClient() {
        try (var second = new AnnotationConfigApplicationContext(RpcConfiguration.class, Client.class)) {
            ClientBase firstBean;
            try (var first = new AnnotationConfigApplicationContext(RpcConfiguration.class, Client.class)) {
                firstBean = first.getBean(Client.class);
                assertNotSame(first.getBean(RpcRequestTransport.class),
                        second.getBean(RpcRequestTransport.class));
            }
            assertEquals(RpcStatusCode.CANCELLED,
                    assertThrows(RpcException.class, () -> firstBean.greeting.hello()).getStatusCode());
            // 空请求在本地校验即可区分可用和已关闭的客户端，不需要 ZooKeeper。
            RpcRequestTransport secondClient = second.getBean(RpcRequestTransport.class);
            CompletionException error = assertThrows(CompletionException.class,
                    () -> secondClient.sendRpcRequest(null).join());
            assertEquals(RpcStatusCode.INVALID_ARGUMENT, ((RpcException) error.getCause()).getStatusCode());
        }
    }

    static class InvalidClient {
        @RpcReference
        private final Greeting greeting = null;
    }

    static class StaticField {
        @RpcReference
        static Greeting greeting;
    }

    static class ConcreteField {
        @RpcReference
        String greeting;
    }

    @Test
    void shouldRejectInvalidReferencesAtStartup() {
        for (Class<?> type : new Class<?>[]{InvalidClient.class, StaticField.class, ConcreteField.class}) {
            BeanCreationException error = assertThrows(BeanCreationException.class,
                    () -> new AnnotationConfigApplicationContext(RpcConfiguration.class, type));
            assertTrue(error.getMessage().contains("@RpcReference"), type.getName());
        }
    }
}
