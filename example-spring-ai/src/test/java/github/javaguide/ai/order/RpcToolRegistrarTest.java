package github.javaguide.ai.order;

import github.javaguide.ai.order.api.InventoryService;
import github.javaguide.ai.order.api.LogisticsService;
import github.javaguide.ai.order.api.OrderDto;
import github.javaguide.ai.order.api.OrderService;
import github.javaguide.ai.order.server.LocalOrderServices;
import github.javaguide.ai.order.tool.AuditingRpcTransport;
import github.javaguide.ai.order.tool.OrderQueryTools;
import github.javaguide.ai.order.tool.ReadOnlyToolGuardrail;
import github.javaguide.ai.order.tool.RpcToolRegistrar;
import github.javaguide.ai.order.tool.RpcToolRegistrar.ToolBinding;
import github.javaguide.config.RpcClientConfig;
import github.javaguide.config.RpcServerExecutorConfig;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.provider.impl.DefaultServiceProvider;
import github.javaguide.proxy.RpcClientProxy;
import github.javaguide.remoting.transport.netty.client.NettyRpcClient;
import github.javaguide.remoting.transport.netty.server.NettyRpcServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolCallResultConverter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.Serializable;
import java.lang.reflect.Type;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class RpcToolRegistrarTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void autoRegisteredDefinitionsMatchHandWrittenToolsWithoutIssuingRpc() {
        AtomicInteger rpcCalls = new AtomicInteger();
        RpcClientProxy noCallProxy = failingProxy(rpcCalls);

        Map<String, ToolCallback> autoTools = RpcToolRegistrar.register(
                noCallProxy, RpcToolRegistrar.ORDER_ASSISTANT_BINDINGS.values());
        Map<String, ToolCallback> manualTools = new OrderQueryTools(
                noCallProxy.getProxy(OrderService.class),
                noCallProxy.getProxy(LogisticsService.class),
                noCallProxy.getProxy(InventoryService.class)).buildToolCallbacks();

        assertEquals(0, rpcCalls.get());
        assertEquals(manualTools.keySet(), autoTools.keySet());

        for (String toolName : manualTools.keySet()) {
            ToolDefinition manualDef = manualTools.get(toolName).getToolDefinition();
            ToolDefinition autoDef = autoTools.get(toolName).getToolDefinition();
            assertEquals(manualDef.name(), autoDef.name(), toolName);
            assertEquals(manualDef.description(), autoDef.description(), toolName);
            assertEquals(
                    objectMapper.readTree(manualDef.inputSchema()),
                    objectMapper.readTree(autoDef.inputSchema()),
                    toolName);
        }
    }

    @Test
    void unannotatedAndInheritedMethodsAreIgnoredDuringRegistration() {
        AtomicInteger rpcCalls = new AtomicInteger();
        RpcClientProxy noCallProxy = failingProxy(rpcCalls);

        ToolBinding binding = new ToolBinding(
                "query_coupon", CouponWithHelpersService.class, "queryCoupon", "couponId", CouponDto.class);
        Map<String, ToolCallback> registered = RpcToolRegistrar.register(noCallProxy, List.of(binding));

        assertEquals(0, rpcCalls.get());
        assertEquals(1, registered.size());
        ToolDefinition definition = registered.get("query_coupon").getToolDefinition();
        assertEquals("query_coupon", definition.name());
        assertEquals("Query read-only coupon details by couponId", definition.description());
        JsonNode schema = objectMapper.readTree(definition.inputSchema());
        assertEquals("Coupon identifier", schema.path("properties").path("couponId").path("description").asString());
        assertEquals(false, schema.path("additionalProperties").asBoolean(true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidBindingCases")
    void rejectsInvalidBindingsAndAnnotationsWithoutIssuingRpc(
            String caseName, List<ToolBinding> bindings, String expectedHint) {
        AtomicInteger rpcCalls = new AtomicInteger();
        RpcClientProxy noCallProxy = failingProxy(rpcCalls);

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> RpcToolRegistrar.register(noCallProxy, bindings),
                caseName);
        assertTrue(ex.getMessage().contains(expectedHint),
                () -> "Expected '" + expectedHint + "' in message: " + ex.getMessage());
        assertEquals(0, rpcCalls.get(), "Failed registration must never invoke RPC: " + caseName);
    }

    static Stream<Arguments> invalidBindingCases() {
        ToolBinding validOrder = RpcToolRegistrar.ORDER_ASSISTANT_BINDINGS.get(OrderQueryTools.TOOL_QUERY_ORDER);
        return Stream.of(
                Arguments.of("missing @Tool on bound method",
                        List.of(new ToolBinding("query_plain", MissingToolAnnotationService.class,
                                "queryPlain", "itemId", CouponDto.class)),
                        "MissingToolAnnotationService#queryPlain"),
                Arguments.of("extra unbound @Tool on interface",
                        List.of(new ToolBinding("query_safe", ExtraToolMethodService.class,
                                "querySafe", "itemId", CouponDto.class)),
                        "ExtraToolMethodService#deleteItem"),
                Arguments.of("duplicate tool name in bindings",
                        List.of(validOrder,
                                new ToolBinding(OrderQueryTools.TOOL_QUERY_ORDER,
                                        CouponService.class, "queryCoupon", "couponId", CouponDto.class)),
                        OrderQueryTools.TOOL_QUERY_ORDER),
                Arguments.of("tool name mismatch / wrong binding",
                        List.of(new ToolBinding("query_order", CouponService.class,
                                "queryCoupon", "couponId", CouponDto.class)),
                        "CouponService#queryCoupon"),
                Arguments.of("blank @Tool name",
                        List.of(new ToolBinding("query_blank_name", BlankToolNameService.class,
                                "queryBlankName", "itemId", CouponDto.class)),
                        "BlankToolNameService#queryBlankName"),
                Arguments.of("blank @Tool description",
                        List.of(new ToolBinding("query_blank_desc", BlankToolDescriptionService.class,
                                "queryBlankDesc", "itemId", CouponDto.class)),
                        "BlankToolDescriptionService#queryBlankDesc"),
                Arguments.of("missing @ToolParam",
                        List.of(new ToolBinding("query_no_param_ann", MissingToolParamService.class,
                                "queryNoParamAnn", "itemId", CouponDto.class)),
                        "MissingToolParamService#queryNoParamAnn"),
                Arguments.of("optional @ToolParam(required=false)",
                        List.of(new ToolBinding("query_optional", OptionalToolParamService.class,
                                "queryOptional", "itemId", CouponDto.class)),
                        "OptionalToolParamService#queryOptional"),
                Arguments.of("blank @ToolParam description",
                        List.of(new ToolBinding("query_blank_param_desc", BlankToolParamDescService.class,
                                "queryBlankParamDesc", "itemId", CouponDto.class)),
                        "BlankToolParamDescService#queryBlankParamDesc"),
                Arguments.of("unsupported returnDirect=true",
                        List.of(new ToolBinding("query_return_direct", ReturnDirectService.class,
                                "queryDirect", "itemId", CouponDto.class)),
                        "ReturnDirectService#queryDirect"),
                Arguments.of("unsupported requiresConfirmation=true",
                        List.of(new ToolBinding("query_confirm", RequiresConfirmationService.class,
                                "queryConfirm", "itemId", CouponDto.class)),
                        "RequiresConfirmationService#queryConfirm"),
                Arguments.of("unsupported custom resultConverter",
                        List.of(new ToolBinding("query_custom_conv", CustomConverterService.class,
                                "queryCustom", "itemId", CouponDto.class)),
                        "CustomConverterService#queryCustom"),
                Arguments.of("ambiguous overloaded method",
                        List.of(new ToolBinding("query_overload", OverloadedService.class,
                                "queryOverload", "itemId", CouponDto.class)),
                        "OverloadedService#queryOverload"),
                Arguments.of("default method rejected",
                        List.of(new ToolBinding("query_default", DefaultMethodService.class,
                                "queryDefault", "itemId", CouponDto.class)),
                        "DefaultMethodService#queryDefault"),
                Arguments.of("static method rejected",
                        List.of(new ToolBinding("query_static", StaticMethodService.class,
                                "queryStatic", "itemId", CouponDto.class)),
                        "StaticMethodService#queryStatic"),
                Arguments.of("multi-parameter method rejected",
                        List.of(new ToolBinding("query_two_params", MultiParamService.class,
                                "queryTwo", "itemId", CouponDto.class)),
                        "MultiParamService#queryTwo"),
                Arguments.of("non-String parameter rejected",
                        List.of(new ToolBinding("query_int_param", NonStringParamService.class,
                                "queryInt", "itemId", CouponDto.class)),
                        "NonStringParamService#queryInt"),
                Arguments.of("parameter name mismatch rejected",
                        List.of(new ToolBinding("query_coupon", CouponService.class,
                                "queryCoupon", "id", CouponDto.class)),
                        "CouponService#queryCoupon"),
                Arguments.of("forbidden identity parameter rejected",
                        List.of(new ToolBinding("query_by_user", IdentityParamService.class,
                                "queryByUser", "userId", CouponDto.class)),
                        "IdentityParamService#queryByUser"),
                Arguments.of("void return type rejected",
                        List.of(new ToolBinding("query_void", VoidReturnService.class,
                                "queryVoid", "itemId", Void.class)),
                        "VoidReturnService#queryVoid"),
                Arguments.of("async CompletableFuture return type rejected",
                        List.of(new ToolBinding("query_async", AsyncReturnService.class,
                                "queryAsync", "itemId", CompletableFuture.class)),
                        "AsyncReturnService#queryAsync"),
                Arguments.of("mismatched DTO return type rejected",
                        List.of(new ToolBinding("query_coupon", CouponService.class,
                                "queryCoupon", "couponId", OrderDto.class)),
                        "CouponService#queryCoupon"),
                Arguments.of("inherited method not declared on bound interface",
                        List.of(new ToolBinding("query_parent", ChildWithoutOwnMethodService.class,
                                "parentTool", "parentId", CouponDto.class)),
                        "ChildWithoutOwnMethodService#parentTool"),
                Arguments.of("non-public interface rejected",
                        List.of(new ToolBinding("query_pkg", PackagePrivateService.class,
                                "queryPkg", "itemId", CouponDto.class)),
                        "query_pkg"),
                Arguments.of("concrete class rejected",
                        List.of(new ToolBinding("query_class", ConcreteClassService.class,
                                "queryClass", "itemId", CouponDto.class)),
                        "query_class"),
                Arguments.of("batch fails atomically when second binding is invalid",
                        List.of(validOrder,
                                new ToolBinding("query_plain", MissingToolAnnotationService.class,
                                        "queryPlain", "itemId", CouponDto.class)),
                        "MissingToolAnnotationService#queryPlain")
        );
    }

    @Test
    void fourthReadOnlyToolCanRegisterAndInvokeOverLocalNettyButIsRejectedByOrderGuardrail() {
        LocalOrderServices localServices = new LocalOrderServices();
        AtomicInteger couponCalls = new AtomicInteger();
        CouponService couponImpl = couponId -> {
            couponCalls.incrementAndGet();
            return new CouponDto(couponId, "ACTIVE", 500);
        };

        NettyRpcServer server = new NettyRpcServer(
                new DefaultServiceProvider(), RpcServerExecutorConfig.of(2, 2, 16));
        server.registerService(RpcServiceConfig.builder()
                .service(couponImpl).group("").version("").build());

        NettyRpcClient client = null;
        try {
            InetSocketAddress boundAddress = server.startLocal("127.0.0.1", 0, localServices.sessions::authenticate);
            Properties props = new Properties();
            props.setProperty("rpc.request.timeout-millis", "5000");
            client = new NettyRpcClient(RpcClientConfig.from(props), req -> boundAddress);

            AuditingRpcTransport auditingTransport = new AuditingRpcTransport(
                    localServices.sessions.first.bind(client));
            RpcClientProxy proxy = new RpcClientProxy(
                    auditingTransport, RpcServiceConfig.builder().group("").version("").build());

            ToolBinding couponBinding = new ToolBinding(
                    "query_coupon", CouponService.class, "queryCoupon", "couponId", CouponDto.class);
            Map<String, ToolCallback> couponTools = RpcToolRegistrar.register(proxy, List.of(couponBinding));
            assertEquals(0, couponCalls.get());

            JsonNode couponJson = objectMapper.readTree(
                    couponTools.get("query_coupon").call("{\"couponId\":\"CPN-100\"}"));
            assertEquals("CPN-100", couponJson.get("couponId").asString());
            assertEquals("ACTIVE", couponJson.get("status").asString());
            assertEquals(500, couponJson.get("discountCents").asInt());
            assertEquals(1, couponCalls.get());

            // The 4th tool cannot enter the order assistant guardrail without explicit approval.
            assertThrows(IllegalArgumentException.class, () -> new ReadOnlyToolGuardrail(
                    couponTools,
                    no -> fail(),
                    sku -> fail(),
                    auditingTransport,
                    localServices.sessions.first.principal(),
                    10,
                    60_000L));
        } finally {
            if (client != null) {
                client.close();
            }
            server.close();
        }
    }

    private static RpcClientProxy failingProxy(AtomicInteger rpcCalls) {
        return new RpcClientProxy(request -> {
            rpcCalls.incrementAndGet();
            return CompletableFuture.failedFuture(new AssertionError("Registration must not invoke RPC"));
        });
    }

    public static class CouponDto implements Serializable {

        private static final long serialVersionUID = 1L;

        private String couponId;
        private String status;
        private int discountCents;

        public CouponDto() {
        }

        public CouponDto(String couponId, String status, int discountCents) {
            this.couponId = couponId;
            this.status = status;
            this.discountCents = discountCents;
        }

        public String getCouponId() {
            return couponId;
        }

        public void setCouponId(String couponId) {
            this.couponId = couponId;
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(String status) {
            this.status = status;
        }

        public int getDiscountCents() {
            return discountCents;
        }

        public void setDiscountCents(int discountCents) {
            this.discountCents = discountCents;
        }
    }

    public interface CouponService {
        @Tool(name = "query_coupon", description = "Query read-only coupon details by couponId")
        CouponDto queryCoupon(@ToolParam(required = true, description = "Coupon identifier") String couponId);
    }

    public interface ParentToolService {
        @Tool(name = "query_parent", description = "Inherited tool")
        CouponDto parentTool(@ToolParam(required = true, description = "Parent id") String parentId);
    }

    public interface ChildWithoutOwnMethodService extends ParentToolService {
    }

    public interface CouponWithHelpersService extends ParentToolService {
        @Tool(name = "query_coupon", description = "Query read-only coupon details by couponId")
        CouponDto queryCoupon(@ToolParam(required = true, description = "Coupon identifier") String couponId);

        CouponDto internalHelper(String raw);

        default String label() {
            return "coupon";
        }

        static String tag() {
            return "v1";
        }
    }

    public interface MissingToolAnnotationService {
        CouponDto queryPlain(@ToolParam(required = true, description = "Item id") String itemId);
    }

    public interface ExtraToolMethodService {
        @Tool(name = "query_safe", description = "Safe read query")
        CouponDto querySafe(@ToolParam(required = true, description = "Item id") String itemId);

        @Tool(name = "delete_item", description = "Unbound write tool")
        CouponDto deleteItem(@ToolParam(required = true, description = "Item id") String itemId);
    }

    public interface BlankToolNameService {
        @Tool(name = " ", description = "Blank name")
        CouponDto queryBlankName(@ToolParam(required = true, description = "Item id") String itemId);
    }

    public interface BlankToolDescriptionService {
        @Tool(name = "query_blank_desc", description = " ")
        CouponDto queryBlankDesc(@ToolParam(required = true, description = "Item id") String itemId);
    }

    public interface MissingToolParamService {
        @Tool(name = "query_no_param_ann", description = "Missing param annotation")
        CouponDto queryNoParamAnn(String itemId);
    }

    public interface OptionalToolParamService {
        @Tool(name = "query_optional", description = "Optional param")
        CouponDto queryOptional(@ToolParam(required = false, description = "Item id") String itemId);
    }

    public interface BlankToolParamDescService {
        @Tool(name = "query_blank_param_desc", description = "Blank param desc")
        CouponDto queryBlankParamDesc(@ToolParam(required = true, description = " ") String itemId);
    }

    public interface ReturnDirectService {
        @Tool(name = "query_return_direct", description = "Return direct", returnDirect = true)
        CouponDto queryDirect(@ToolParam(required = true, description = "Item id") String itemId);
    }

    public interface RequiresConfirmationService {
        @Tool(name = "query_confirm", description = "Requires confirmation", requiresConfirmation = true)
        CouponDto queryConfirm(@ToolParam(required = true, description = "Item id") String itemId);
    }

    public static final class DummyResultConverter implements ToolCallResultConverter {
        @Override
        public String convert(Object result, Type returnType) {
            return String.valueOf(result);
        }
    }

    public interface CustomConverterService {
        @Tool(name = "query_custom_conv", description = "Custom converter",
                resultConverter = DummyResultConverter.class)
        CouponDto queryCustom(@ToolParam(required = true, description = "Item id") String itemId);
    }

    public interface OverloadedService {
        @Tool(name = "query_overload", description = "Overload 1")
        CouponDto queryOverload(@ToolParam(required = true, description = "Item id") String itemId);

        CouponDto queryOverload(String itemId, int page);
    }

    public interface DefaultMethodService {
        @Tool(name = "query_default", description = "Default method")
        default CouponDto queryDefault(@ToolParam(required = true, description = "Item id") String itemId) {
            return null;
        }
    }

    public interface StaticMethodService {
        @Tool(name = "query_static", description = "Static method")
        static CouponDto queryStatic(@ToolParam(required = true, description = "Item id") String itemId) {
            return null;
        }
    }

    public interface MultiParamService {
        @Tool(name = "query_two_params", description = "Two params")
        CouponDto queryTwo(@ToolParam(required = true, description = "Item id") String itemId, String extra);
    }

    public interface NonStringParamService {
        @Tool(name = "query_int_param", description = "Int param")
        CouponDto queryInt(@ToolParam(required = true, description = "Item id") int itemId);
    }

    public interface IdentityParamService {
        @Tool(name = "query_by_user", description = "Identity param")
        CouponDto queryByUser(@ToolParam(required = true, description = "User id") String userId);
    }

    public interface VoidReturnService {
        @Tool(name = "query_void", description = "Void return")
        void queryVoid(@ToolParam(required = true, description = "Item id") String itemId);
    }

    public interface AsyncReturnService {
        @Tool(name = "query_async", description = "Async return")
        CompletableFuture<CouponDto> queryAsync(
                @ToolParam(required = true, description = "Item id") String itemId);
    }

    interface PackagePrivateService {
        @Tool(name = "query_pkg", description = "Package private")
        CouponDto queryPkg(@ToolParam(required = true, description = "Item id") String itemId);
    }

    public static final class ConcreteClassService {
        @Tool(name = "query_class", description = "Concrete class")
        public CouponDto queryClass(@ToolParam(required = true, description = "Item id") String itemId) {
            return null;
        }
    }
}
