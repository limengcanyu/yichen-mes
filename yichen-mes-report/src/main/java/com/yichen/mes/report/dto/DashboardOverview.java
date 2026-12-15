package com.yichen.mes.report.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * 车间看板总览。
 * 口径：产量/良率按已确认报工汇总，其中合格数只取末道工序（避免一件产品按工序重复计数），
 * 报废数取全部工序；计划达成率按窗口内完工工单的 actual_end_time <= plan_end_time 判定；
 * 检验合格率按已判定（result 非空）的检验单统计。
 */
public record DashboardOverview(
        String from,
        String to,
        BigDecimal outputQty,
        BigDecimal scrapQty,
        double yieldRate,
        BigDecimal todayOutput,
        long wipWorkOrders,
        long totalWorkOrders,
        long completedWorkOrders,
        double onTimeRate,
        long inspectionCount,
        double inspectionPassRate,
        long openNcrCount,
        long pendingTasks,
        List<StatusCount> workOrderStatus
) {
    public record StatusCount(String status, long count) {
    }
}
