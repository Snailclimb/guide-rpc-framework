package github.javaguide.ai.order.api;

public interface InventoryService {
    InventoryDto queryInventory(String skuId);
}
