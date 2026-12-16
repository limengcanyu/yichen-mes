package com.yichen.mes.report.dto;

import java.math.BigDecimal;

/**
 * 单台设备的 OEE 口径结果。
 * 时长单位分钟；比率 0~1 保留 4 位；算不出来（分母为 0）的比率一律 null，前端显示「—」。
 */
public record EquipmentOeeRow(
        Long equipmentId,
        String equipmentCode,
        String equipmentName,
        long runMinutes,
        long downMinutes,
        long idleMinutes,
        long plannedMinutes,
        Double availability,
        Double performance,
        Double performanceRaw,
        Double quality,
        Double oee,
        /** 运行时长占窗口总时长的比例：与可用性互补，用来暴露「大部分时间闲置」 */
        Double utilization,
        int downCount,
        BigDecimal goodQty,
        BigDecimal scrapQty,
        /** COLLECTOR=有采集区间 / REPORT_ONLY=只有报工没有状态数据 */
        String dataSource) {
}
