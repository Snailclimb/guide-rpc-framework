package github.javaguide.ai.order.orchestrator;

import github.javaguide.ai.order.api.InventoryDto;
import github.javaguide.ai.order.api.LogisticsDto;
import github.javaguide.ai.order.api.OrderDto;
import github.javaguide.ai.order.orchestrator.OrderQueryOrchestrator.ToolError;
import github.javaguide.ai.order.tool.OrderQueryTools;

import java.util.List;
import java.util.Map;

/** Only service data and local, allowlisted messages may reach the customer. */
final class OrderSummary {
    private OrderSummary() {
    }

    static String render(Map<String, Object> data, List<String> missing, List<ToolError> errors) {
        boolean timedOut = errors.stream().anyMatch(error -> "task".equals(error.toolName())
                && "DEADLINE_EXCEEDED".equals(error.code()));
        return (timedOut ? "本次查询超时。" : "") + facts(data, missing, errors);
    }

    private static String facts(Map<String, Object> data, List<String> missing, List<ToolError> errors) {
        OrderDto order = (OrderDto) data.get("order");
        if (order == null) {
            for (ToolError error : errors) {
                if (!OrderQueryTools.TOOL_QUERY_ORDER.equals(error.toolName())) {
                    continue;
                }
                switch (error.code()) {
                    case "ORDER_ID_MISSING", "ORDER_ID_AMBIGUOUS", "ARGUMENT_MISMATCH" -> {
                        return error.message();
                    }
                    case "PERMISSION_DENIED" -> { return "无权限查询这笔订单（PERMISSION_DENIED）。"; }
                    case "NOT_FOUND" -> { return "未找到这笔订单（NOT_FOUND）。"; }
                    case OrderQueryOrchestrator.ERROR_NO_TOOL_CALL_UNVERIFIED -> {
                        return "未查询订单，无法核实结果。";
                    }
                    default -> { /* No trusted order data. */ }
                }
            }
            return "未能取得订单信息。";
        }

        StringBuilder answer = new StringBuilder("订单 ").append(order.getOrderId());
        switch (order.getStatus()) {
            case "UNSHIPPED" -> answer.append(" 尚未发货。");
            case "SHIPPED" -> {
                answer.append(" 已发货");
                if (order.getTrackingNo() != null && !order.getTrackingNo().isBlank()) {
                    answer.append("，运单号 ").append(order.getTrackingNo());
                }
                answer.append("。");
                if (data.get("logistics") instanceof LogisticsDto logistics) {
                    answer.append("承运商 ").append(logistics.getCarrier())
                            .append("，最新节点 ").append(logistics.getLatestCheckpoint()).append("。");
                } else if (missing.contains("logistics")) {
                    answer.append("物流状态未知。");
                }
            }
            case null, default -> answer.append(" 的发货状态未知。");
        }
        if (data.get("inventory") instanceof InventoryDto inventory) {
            answer.append("商品 ").append(inventory.getSkuId()).append(" 可用库存 ")
                    .append(inventory.getAvailableStock()).append(" 件。");
        } else if (missing.contains("inventory")) {
            answer.append("暂时无法确认库存。");
        }
        return answer.toString();
    }
}
