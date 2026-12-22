package github.javaguide.spring;

import github.javaguide.annotation.RpcService;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.provider.ServiceProvider;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.util.ClassUtils;

/** 登记本地服务，等服务端监听成功后再发布地址。 */
public class RpcServiceBeanPostProcessor implements BeanPostProcessor {
    private final ObjectProvider<ServiceProvider> providers;

    public RpcServiceBeanPostProcessor(ObjectProvider<ServiceProvider> providers) {
        this.providers = providers;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        Class<?> targetClass = AopUtils.getTargetClass(bean);
        RpcService service = AnnotationUtils.findAnnotation(targetClass, RpcService.class);
        if (service == null) {
            return bean;
        }

        Class<?> serviceInterface = service.interfaceClass();
        if (serviceInterface == void.class) {
            Class<?>[] interfaces = ClassUtils.getAllInterfacesForClass(targetClass);
            if (interfaces.length != 1) {
                throw new BeanCreationException(beanName,
                        "@RpcService requires exactly one interface for inference, found "
                                + interfaces.length + " on " + targetClass.getName()
                                + ". Specify interfaceClass explicitly for multiple interfaces.");
            }
            serviceInterface = interfaces[0];
        }
        if (!serviceInterface.isInterface() || !serviceInterface.isAssignableFrom(targetClass)
                || !serviceInterface.isInstance(bean)) {
            throw new BeanCreationException(beanName, "@RpcService interfaceClass must be an "
                    + "interface implemented by the target and exposed by the bean: "
                    + serviceInterface.getName());
        }

        providers.getObject().addService(RpcServiceConfig.builder()
                .serviceName(serviceInterface.getCanonicalName())
                .group(service.group())
                .version(service.version())
                .service(bean)
                .build());
        return bean;
    }
}
