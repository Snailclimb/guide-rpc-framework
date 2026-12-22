package github.javaguide.ai.order.api;

import java.io.Serializable;
import java.util.Objects;

/** Serializable order DTO shared by RPC server, client proxy, and Spring AI tools. */
public class OrderDto implements Serializable {

    private static final long serialVersionUID = 1L;

    private String orderId;
    private String skuId;
    private String trackingNo;
    private String status;
    private long amountCents;

    public OrderDto() {
    }

    public OrderDto(String orderId, String skuId, String trackingNo, String status, long amountCents) {
        this.orderId = orderId;
        this.skuId = skuId;
        this.trackingNo = trackingNo;
        this.status = status;
        this.amountCents = amountCents;
    }

    public String getOrderId() {
        return orderId;
    }

    public void setOrderId(String orderId) {
        this.orderId = orderId;
    }

    public String getSkuId() {
        return skuId;
    }

    public void setSkuId(String skuId) {
        this.skuId = skuId;
    }

    public String getTrackingNo() {
        return trackingNo;
    }

    public void setTrackingNo(String trackingNo) {
        this.trackingNo = trackingNo;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public long getAmountCents() {
        return amountCents;
    }

    public void setAmountCents(long amountCents) {
        this.amountCents = amountCents;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof OrderDto that)) {
            return false;
        }
        return amountCents == that.amountCents
                && Objects.equals(orderId, that.orderId)
                && Objects.equals(skuId, that.skuId)
                && Objects.equals(trackingNo, that.trackingNo)
                && Objects.equals(status, that.status);
    }

    @Override
    public int hashCode() {
        return Objects.hash(orderId, skuId, trackingNo, status, amountCents);
    }

    @Override
    public String toString() {
        return "OrderDto{orderId='" + orderId + "', skuId='" + skuId
                + "', trackingNo='" + trackingNo + "', status='" + status
                + "', amountCents=" + amountCents + '}';
    }
}
