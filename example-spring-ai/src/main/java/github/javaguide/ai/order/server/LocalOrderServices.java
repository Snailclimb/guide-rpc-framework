package github.javaguide.ai.order.server;

import github.javaguide.ai.order.api.InventoryDto;
import github.javaguide.ai.order.api.InventoryService;
import github.javaguide.ai.order.api.LogisticsDto;
import github.javaguide.ai.order.api.LogisticsService;
import github.javaguide.ai.order.api.OrderDto;
import github.javaguide.ai.order.api.OrderService;
import github.javaguide.config.RpcServiceConfig;
import github.javaguide.context.RpcContext;
import github.javaguide.enums.RpcStatusCode;
import github.javaguide.exception.RpcServiceException;
import github.javaguide.remoting.transport.netty.server.NettyRpcServer;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Local in-JVM synchronous Order, Logistics, and Inventory RPC services.
 *
 * <p>Enforces ownership against {@link #FIXED_PRINCIPAL} independently on the server side for both
 * orders and tracking numbers, so even direct RPC calls cannot read another user's records. Also
 * records the server-side {@link RpcContext#getRequestId()} for audit correlation verification.</p>
 */
public final class LocalOrderServices {

    public static final String FIXED_PRINCIPAL = "user-1001";

    private record OwnedOrder(String ownerId, OrderDto dto) {
    }

    private record OwnedLogistics(String ownerId, LogisticsDto dto) {
    }

    private final Map<String, OwnedOrder> orders = Map.of(
            "10001", new OwnedOrder(FIXED_PRINCIPAL,
                    new OrderDto("10001", "SKU-BOOK-01", "TRK-9001", "SHIPPED", 8900L)),
            "10002", new OwnedOrder(FIXED_PRINCIPAL,
                    new OrderDto("10002", "SKU-BOOK-02", null, "UNSHIPPED", 5900L)),
            "20001", new OwnedOrder("user-2002",
                    new OrderDto("20001", "SKU-SECRET-99", "TRK-OTHER-99", "SHIPPED", 9900L))
    );

    private final Map<String, OwnedLogistics> logistics = Map.of(
            "TRK-9001", new OwnedLogistics(FIXED_PRINCIPAL,
                    new LogisticsDto("TRK-9001", "10001", "SF-Express", "IN_TRANSIT", "Hangzhou Hub")),
            "TRK-OTHER-99", new OwnedLogistics("user-2002",
                    new LogisticsDto("TRK-OTHER-99", "20001", "SF-Express", "DELIVERED", "Other User Address"))
    );

    private final Map<String, InventoryDto> inventory = Map.of(
            "SKU-BOOK-01", new InventoryDto("SKU-BOOK-01", 42, "HZ-01"),
            "SKU-BOOK-02", new InventoryDto("SKU-BOOK-02", 15, "SH-02")
    );

    private final AtomicInteger orderCallCount = new AtomicInteger();
    private final AtomicInteger logisticsCallCount = new AtomicInteger();
    private final AtomicInteger inventoryCallCount = new AtomicInteger();

    private final AtomicReference<String> lastOrderRequestId = new AtomicReference<>();
    private final AtomicReference<String> lastLogisticsRequestId = new AtomicReference<>();
    private final AtomicReference<String> lastInventoryRequestId = new AtomicReference<>();

    private volatile Runnable logisticsHook;
    private volatile Runnable inventoryHook;

    public OrderService orderService() {
        return orderId -> {
            orderCallCount.incrementAndGet();
            lastOrderRequestId.set(currentRequestId());
            if (orderId == null || orderId.isBlank()) {
                throw new RpcServiceException(RpcStatusCode.INVALID_ARGUMENT, "orderId must not be blank");
            }
            OwnedOrder record = orders.get(orderId);
            if (record == null) {
                throw new RpcServiceException(RpcStatusCode.NOT_FOUND, "Order not found: " + orderId);
            }
            if (!FIXED_PRINCIPAL.equals(record.ownerId())) {
                throw new RpcServiceException(RpcStatusCode.PERMISSION_DENIED,
                        "Order does not belong to current principal");
            }
            return record.dto();
        };
    }

    public LogisticsService logisticsService() {
        return trackingNo -> {
            logisticsCallCount.incrementAndGet();
            lastLogisticsRequestId.set(currentRequestId());
            if (trackingNo == null || trackingNo.isBlank()) {
                throw new RpcServiceException(RpcStatusCode.INVALID_ARGUMENT, "trackingNo must not be blank");
            }
            OwnedLogistics record = logistics.get(trackingNo);
            if (record == null) {
                throw new RpcServiceException(RpcStatusCode.NOT_FOUND, "Tracking not found: " + trackingNo);
            }
            if (!FIXED_PRINCIPAL.equals(record.ownerId())) {
                throw new RpcServiceException(RpcStatusCode.PERMISSION_DENIED,
                        "Tracking number does not belong to current principal");
            }
            Runnable hook = this.logisticsHook;
            if (hook != null) {
                hook.run();
            }
            return record.dto();
        };
    }

    public InventoryService inventoryService() {
        return skuId -> {
            inventoryCallCount.incrementAndGet();
            lastInventoryRequestId.set(currentRequestId());
            if (skuId == null || skuId.isBlank()) {
                throw new RpcServiceException(RpcStatusCode.INVALID_ARGUMENT, "skuId must not be blank");
            }
            InventoryDto dto = inventory.get(skuId);
            if (dto == null) {
                throw new RpcServiceException(RpcStatusCode.NOT_FOUND, "SKU not found: " + skuId);
            }
            Runnable hook = this.inventoryHook;
            if (hook != null) {
                hook.run();
            }
            return dto;
        };
    }

    public void registerAll(NettyRpcServer server) {
        server.registerService(RpcServiceConfig.builder()
                .service(orderService()).group("").version("").build());
        server.registerService(RpcServiceConfig.builder()
                .service(logisticsService()).group("").version("").build());
        server.registerService(RpcServiceConfig.builder()
                .service(inventoryService()).group("").version("").build());
    }

    public void setHooks(Runnable logisticsHook, Runnable inventoryHook) {
        this.logisticsHook = logisticsHook;
        this.inventoryHook = inventoryHook;
    }

    public void clearHooks() {
        this.logisticsHook = null;
        this.inventoryHook = null;
    }

    public void resetCounters() {
        orderCallCount.set(0);
        logisticsCallCount.set(0);
        inventoryCallCount.set(0);
        lastOrderRequestId.set(null);
        lastLogisticsRequestId.set(null);
        lastInventoryRequestId.set(null);
    }

    public int getOrderCallCount() {
        return orderCallCount.get();
    }

    public int getLogisticsCallCount() {
        return logisticsCallCount.get();
    }

    public int getInventoryCallCount() {
        return inventoryCallCount.get();
    }

    public String getLastOrderRequestId() {
        return lastOrderRequestId.get();
    }

    public String getLastLogisticsRequestId() {
        return lastLogisticsRequestId.get();
    }

    public String getLastInventoryRequestId() {
        return lastInventoryRequestId.get();
    }

    private static String currentRequestId() {
        RpcContext context = RpcContext.current();
        return context == null ? null : context.getRequestId();
    }
}
