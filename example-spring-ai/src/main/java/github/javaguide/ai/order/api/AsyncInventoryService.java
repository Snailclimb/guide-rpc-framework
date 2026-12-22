package github.javaguide.ai.order.api;

import java.util.concurrent.CompletableFuture;

/** Asynchronous client mirror for {@link InventoryService}. */
public interface AsyncInventoryService {
    CompletableFuture<InventoryDto> queryInventory(String skuId);
}
