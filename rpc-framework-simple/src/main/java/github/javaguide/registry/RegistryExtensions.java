package github.javaguide.registry;

import github.javaguide.config.CustomShutdownHook;
import github.javaguide.enums.RpcConfigEnum;
import github.javaguide.enums.ServiceRegistryEnum;
import github.javaguide.extension.ExtensionLoader;
import github.javaguide.utils.PropertiesFileUtil;

import java.util.Locale;
import java.util.Properties;

/** Registration, discovery and shutdown must use the same process-wide SPI name. */
public final class RegistryExtensions {
    private static final String TYPE = configuredType();

    private RegistryExtensions() {
    }

    private static String configuredType() {
        Properties file = PropertiesFileUtil.readPropertiesFile(RpcConfigEnum.RPC_CONFIG_PATH.getPropertyValue());
        String key = RpcConfigEnum.REGISTRY_TYPE.getPropertyValue();
        String configured = System.getProperty(key, file == null ? null : file.getProperty(key));
        return configured == null || configured.isBlank() ? ServiceRegistryEnum.ZK.getName()
                : configured.trim().toLowerCase(Locale.ROOT);
    }

    public static ServiceRegistry registry() {
        return ExtensionLoader.getExtensionLoader(ServiceRegistry.class).getExtension(TYPE);
    }

    public static ServiceDiscovery discovery() {
        ServiceDiscovery discovery = ExtensionLoader.getExtensionLoader(ServiceDiscovery.class).getExtension(TYPE);
        // Consumer-only JVMs also own a shared registry client.
        CustomShutdownHook.getCustomShutdownHook().clearAll();
        return discovery;
    }
}
