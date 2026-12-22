package github.javaguide.ai.order.api;

import java.util.concurrent.CompletableFuture;

/** Asynchronous client mirror for {@link LogisticsService}. */
public interface AsyncLogisticsService {
    CompletableFuture<LogisticsDto> queryLogistics(String trackingNo);
}
