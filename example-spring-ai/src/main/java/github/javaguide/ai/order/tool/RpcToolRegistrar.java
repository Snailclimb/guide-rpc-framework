package github.javaguide.ai.order.tool;

import github.javaguide.ai.order.api.InventoryDto;
import github.javaguide.ai.order.api.InventoryService;
import github.javaguide.ai.order.api.LogisticsDto;
import github.javaguide.ai.order.api.LogisticsService;
import github.javaguide.ai.order.api.OrderDto;
import github.javaguide.ai.order.api.OrderService;
import github.javaguide.proxy.RpcClientProxy;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.execution.DefaultToolCallResultConverter;
import org.springframework.ai.tool.method.MethodToolCallback;
import org.springframework.ai.tool.support.ToolDefinitions;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * Registers synchronous RPC interfaces annotated with Spring AI {@link Tool} and {@link ToolParam}
 * into session-scoped {@link ToolCallback} instances.
 *
 * <p>All structural, signature, and annotation checks finish before any proxy or callback is
 * created. Registration never issues business RPC calls and never caches proxies across sessions.</p>
 */
public final class RpcToolRegistrar {

    static final Set<String> FORBIDDEN_IDENTITY_PARAMS = Set.of(
            "userid", "ownerid", "principal", "tenantid", "role", "accountid",
            "token", "authorization", "credential", "sessionid");

    /** Single immutable binding table for the three read-only order assistant tools. */
    public static final Map<String, ToolBinding> ORDER_ASSISTANT_BINDINGS = Map.of(
            OrderQueryTools.TOOL_QUERY_ORDER,
            new ToolBinding(OrderQueryTools.TOOL_QUERY_ORDER,
                    OrderService.class, "queryOrder", "orderId", OrderDto.class),
            OrderQueryTools.TOOL_QUERY_LOGISTICS,
            new ToolBinding(OrderQueryTools.TOOL_QUERY_LOGISTICS,
                    LogisticsService.class, "queryLogistics", "trackingNo", LogisticsDto.class),
            OrderQueryTools.TOOL_QUERY_INVENTORY,
            new ToolBinding(OrderQueryTools.TOOL_QUERY_INVENTORY,
                    InventoryService.class, "queryInventory", "skuId", InventoryDto.class));

    private RpcToolRegistrar() {
    }

    /** Explicit declaration of one allowed synchronous RPC tool method. */
    public record ToolBinding(String toolName,
                              Class<?> serviceInterface,
                              String methodName,
                              String parameterName,
                              Class<?> returnType) {
        public ToolBinding {
            requireNotBlank(toolName, "toolName");
            Objects.requireNonNull(serviceInterface, "serviceInterface cannot be null");
            requireNotBlank(methodName, "methodName");
            requireNotBlank(parameterName, "parameterName");
            Objects.requireNonNull(returnType, "returnType cannot be null");
        }
    }

    static boolean isForbiddenIdentityParameter(String parameterName) {
        return parameterName != null
                && FORBIDDEN_IDENTITY_PARAMS.contains(parameterName.toLowerCase(Locale.ROOT));
    }

    /**
     * Validates all bindings against declared interface methods and creates session-scoped
     * synchronous {@link ToolCallback} instances backed by {@code rpcClientProxy}.
     */
    public static Map<String, ToolCallback> register(RpcClientProxy rpcClientProxy,
                                                     Collection<ToolBinding> bindings) {
        Objects.requireNonNull(rpcClientProxy, "rpcClientProxy cannot be null");
        if (bindings == null || bindings.isEmpty()) {
            throw new IllegalArgumentException("Tool bindings must not be null or empty");
        }

        Map<Class<?>, Map<String, ToolBinding>> bindingsByInterface = indexBindings(bindings);
        Map<String, Method> validatedMethods = new LinkedHashMap<>();

        for (var entry : bindingsByInterface.entrySet()) {
            validateInterface(entry.getKey(), entry.getValue(), validatedMethods);
        }

        Map<Class<?>, Object> proxiesByInterface = new HashMap<>();
        Map<String, ToolCallback> callbacks = new LinkedHashMap<>();
        for (var entry : validatedMethods.entrySet()) {
            Method method = entry.getValue();
            Object proxy = proxiesByInterface.computeIfAbsent(
                    method.getDeclaringClass(), rpcClientProxy::getProxy);
            callbacks.put(entry.getKey(), MethodToolCallback.builder()
                    .toolDefinition(ToolDefinitions.from(method))
                    .toolMethod(method)
                    .toolObject(proxy)
                    .build());
        }
        return Collections.unmodifiableMap(callbacks);
    }

    private static Map<Class<?>, Map<String, ToolBinding>> indexBindings(Collection<ToolBinding> bindings) {
        Map<String, ToolBinding> byToolName = new HashMap<>();
        Map<Class<?>, Map<String, ToolBinding>> byInterface = new LinkedHashMap<>();
        for (ToolBinding binding : bindings) {
            if (binding == null) {
                throw new IllegalArgumentException("Tool bindings must not contain null entries");
            }
            Class<?> iface = binding.serviceInterface();
            if (!iface.isInterface() || !Modifier.isPublic(iface.getModifiers())) {
                throw new IllegalArgumentException(
                        "Tool " + binding.toolName() + " requires a public interface: " + iface.getName());
            }
            if (byToolName.putIfAbsent(binding.toolName(), binding) != null) {
                throw new IllegalArgumentException(
                        "Duplicate tool name " + binding.toolName() + " at " + methodRef(iface, binding.methodName()));
            }
            Map<String, ToolBinding> byMethod = byInterface.computeIfAbsent(iface, k -> new LinkedHashMap<>());
            if (byMethod.putIfAbsent(binding.methodName(), binding) != null) {
                throw new IllegalArgumentException(
                        "Duplicate binding for method " + methodRef(iface, binding.methodName())
                                + " (tool " + binding.toolName() + ")");
            }
        }
        return byInterface;
    }

    private static void validateInterface(Class<?> serviceInterface,
                                          Map<String, ToolBinding> expectedByMethodName,
                                          Map<String, Method> validatedMethods) {
        Map<String, Method> matchedMethods = new HashMap<>();

        for (Method method : serviceInterface.getDeclaredMethods()) {
            if (method.isSynthetic() || method.isBridge()) {
                continue;
            }
            ToolBinding binding = expectedByMethodName.get(method.getName());
            if (binding == null) {
                Tool extra = method.getAnnotation(Tool.class);
                if (extra != null) {
                    String extraName = extra.name().isBlank() ? method.getName() : extra.name();
                    throw new IllegalArgumentException(
                            "Unbound @Tool method " + methodRef(serviceInterface, method.getName())
                                    + " (tool " + extraName + ") is not in binding table");
                }
                continue;
            }
            if (matchedMethods.putIfAbsent(method.getName(), method) != null) {
                throw new IllegalArgumentException(
                        "Ambiguous overloaded method for tool " + binding.toolName()
                                + ": " + methodRef(serviceInterface, method.getName()));
            }
        }

        for (ToolBinding binding : expectedByMethodName.values()) {
            Method method = matchedMethods.get(binding.methodName());
            if (method == null) {
                throw new IllegalArgumentException(
                        "Bound method not declared on interface for tool " + binding.toolName()
                                + ": " + methodRef(serviceInterface, binding.methodName()));
            }
            validateSignature(binding, method);
            validateAnnotations(binding, method);
            validateParameter(binding, method);
            validatedMethods.put(binding.toolName(), method);
        }
    }

    private static void validateSignature(ToolBinding binding, Method method) {
        String ref = methodRef(binding.serviceInterface(), method.getName());
        int modifiers = method.getModifiers();
        if (Modifier.isStatic(modifiers) || method.isDefault()
                || !Modifier.isPublic(modifiers) || !Modifier.isAbstract(modifiers)) {
            throw new IllegalArgumentException(
                    "Tool " + binding.toolName() + " requires a public abstract instance method: " + ref);
        }
        Class<?> returnType = method.getReturnType();
        if (returnType == void.class || returnType == Void.class
                || CompletionStage.class.isAssignableFrom(returnType)
                || returnType != binding.returnType()) {
            throw new IllegalArgumentException(
                    "Invalid return type on " + ref + " for tool " + binding.toolName()
                            + ": expected " + binding.returnType().getName()
                            + ", found " + returnType.getName());
        }
    }

    private static void validateAnnotations(ToolBinding binding, Method method) {
        String ref = methodRef(binding.serviceInterface(), method.getName());
        Tool tool = method.getAnnotation(Tool.class);
        if (tool == null) {
            throw new IllegalArgumentException(
                    "Missing @Tool annotation on " + ref + " for tool " + binding.toolName());
        }
        if (!binding.toolName().equals(tool.name()) || tool.description().isBlank()) {
            throw new IllegalArgumentException(
                    "Invalid @Tool name or description on " + ref + " for tool " + binding.toolName()
                            + " (found name='" + tool.name() + "')");
        }
        if (tool.returnDirect() || tool.requiresConfirmation()
                || tool.resultConverter() != DefaultToolCallResultConverter.class) {
            throw new IllegalArgumentException(
                    "Unsupported @Tool options on " + ref + " for tool " + binding.toolName()
                            + " (only default returnDirect, requiresConfirmation, and resultConverter are allowed)");
        }
    }

    private static void validateParameter(ToolBinding binding, Method method) {
        String ref = methodRef(binding.serviceInterface(), method.getName());
        if (method.getParameterCount() != 1) {
            throw new IllegalArgumentException(
                    "Tool " + binding.toolName() + " requires exactly one String parameter on " + ref);
        }
        Parameter param = method.getParameters()[0];
        if (param.getType() != String.class || !param.isNamePresent()
                || !binding.parameterName().equals(param.getName())
                || isForbiddenIdentityParameter(param.getName())) {
            throw new IllegalArgumentException(
                    "Invalid parameter on " + ref + " for tool " + binding.toolName()
                            + ": expected non-identity String '" + binding.parameterName() + "'");
        }
        ToolParam toolParam = param.getAnnotation(ToolParam.class);
        if (toolParam == null || !toolParam.required() || toolParam.description().isBlank()) {
            throw new IllegalArgumentException(
                    "Invalid @ToolParam on " + ref + " for tool " + binding.toolName()
                            + ": required=true and non-blank description are mandatory");
        }
    }

    private static void requireNotBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("ToolBinding " + field + " must not be blank");
        }
    }

    private static String methodRef(Class<?> serviceInterface, String methodName) {
        return serviceInterface.getSimpleName() + "#" + methodName;
    }
}
