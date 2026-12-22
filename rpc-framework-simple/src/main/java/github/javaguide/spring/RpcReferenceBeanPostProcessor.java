package github.javaguide.spring;

import github.javaguide.annotation.RpcReference;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.proxy.RpcClientProxy;
import github.javaguide.remoting.transport.RpcRequestTransport;
import org.springframework.beans.PropertyValues;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.InstantiationAwareBeanPostProcessor;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/** 在 Spring 填充属性时注入远程引用，包括父类声明的字段。 */
public class RpcReferenceBeanPostProcessor implements InstantiationAwareBeanPostProcessor {
    private final ObjectProvider<RpcRequestTransport> clients;

    public RpcReferenceBeanPostProcessor(ObjectProvider<RpcRequestTransport> clients) {
        this.clients = clients;
    }

    @Override
    public PropertyValues postProcessProperties(PropertyValues properties, Object bean, String beanName) {
        ReflectionUtils.doWithFields(bean.getClass(), field -> inject(bean, beanName, field),
                field -> field.isAnnotationPresent(RpcReference.class));
        return properties;
    }

    private void inject(Object bean, String beanName, Field field) {
        int modifiers = field.getModifiers();
        if (Modifier.isStatic(modifiers) || Modifier.isFinal(modifiers)
                || !field.getType().isInterface()) {
            throw new BeanCreationException(beanName,
                    "@RpcReference field must be a non-static, non-final interface: " + field);
        }
        RpcReference reference = field.getAnnotation(RpcReference.class);
        RpcServiceConfig config = RpcServiceConfig.builder()
                .group(reference.group())
                .version(reference.version())
                .build();
        Object proxy = new RpcClientProxy(clients.getObject(), config).getProxy(field.getType());
        try {
            ReflectionUtils.makeAccessible(field);
            field.set(bean, proxy);
        } catch (IllegalAccessException | RuntimeException e) {
            throw new BeanCreationException(beanName, "Failed to inject RPC reference into " + field, e);
        }
    }
}
