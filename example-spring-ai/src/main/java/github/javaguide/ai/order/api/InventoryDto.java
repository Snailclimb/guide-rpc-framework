package github.javaguide.ai.order.api;

import java.io.Serializable;
import java.util.Objects;

/** Serializable inventory DTO shared by RPC server, client proxy, and Spring AI tools. */
public class InventoryDto implements Serializable {

    private static final long serialVersionUID = 1L;

    private String skuId;
    private int availableStock;
    private String warehouse;

    public InventoryDto() {
    }

    public InventoryDto(String skuId, int availableStock, String warehouse) {
        this.skuId = skuId;
        this.availableStock = availableStock;
        this.warehouse = warehouse;
    }

    public String getSkuId() {
        return skuId;
    }

    public void setSkuId(String skuId) {
        this.skuId = skuId;
    }

    public int getAvailableStock() {
        return availableStock;
    }

    public void setAvailableStock(int availableStock) {
        this.availableStock = availableStock;
    }

    public String getWarehouse() {
        return warehouse;
    }

    public void setWarehouse(String warehouse) {
        this.warehouse = warehouse;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof InventoryDto that)) {
            return false;
        }
        return availableStock == that.availableStock
                && Objects.equals(skuId, that.skuId)
                && Objects.equals(warehouse, that.warehouse);
    }

    @Override
    public int hashCode() {
        return Objects.hash(skuId, availableStock, warehouse);
    }

    @Override
    public String toString() {
        return "InventoryDto{skuId='" + skuId + "', availableStock=" + availableStock
                + ", warehouse='" + warehouse + "'}";
    }
}
