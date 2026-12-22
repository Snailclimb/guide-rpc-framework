package github.javaguide.ai.order.api;

import java.io.Serializable;
import java.util.Objects;

/** Serializable logistics DTO shared by RPC server, client proxy, and Spring AI tools. */
public class LogisticsDto implements Serializable {

    private static final long serialVersionUID = 1L;

    private String trackingNo;
    private String orderId;
    private String carrier;
    private String status;
    private String latestCheckpoint;

    public LogisticsDto() {
    }

    public LogisticsDto(String trackingNo, String orderId, String carrier,
                        String status, String latestCheckpoint) {
        this.trackingNo = trackingNo;
        this.orderId = orderId;
        this.carrier = carrier;
        this.status = status;
        this.latestCheckpoint = latestCheckpoint;
    }

    public String getTrackingNo() {
        return trackingNo;
    }

    public void setTrackingNo(String trackingNo) {
        this.trackingNo = trackingNo;
    }

    public String getOrderId() {
        return orderId;
    }

    public void setOrderId(String orderId) {
        this.orderId = orderId;
    }

    public String getCarrier() {
        return carrier;
    }

    public void setCarrier(String carrier) {
        this.carrier = carrier;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getLatestCheckpoint() {
        return latestCheckpoint;
    }

    public void setLatestCheckpoint(String latestCheckpoint) {
        this.latestCheckpoint = latestCheckpoint;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof LogisticsDto that)) {
            return false;
        }
        return Objects.equals(trackingNo, that.trackingNo)
                && Objects.equals(orderId, that.orderId)
                && Objects.equals(carrier, that.carrier)
                && Objects.equals(status, that.status)
                && Objects.equals(latestCheckpoint, that.latestCheckpoint);
    }

    @Override
    public int hashCode() {
        return Objects.hash(trackingNo, orderId, carrier, status, latestCheckpoint);
    }

    @Override
    public String toString() {
        return "LogisticsDto{trackingNo='" + trackingNo + "', orderId='" + orderId
                + "', carrier='" + carrier + "', status='" + status
                + "', latestCheckpoint='" + latestCheckpoint + "'}";
    }
}
