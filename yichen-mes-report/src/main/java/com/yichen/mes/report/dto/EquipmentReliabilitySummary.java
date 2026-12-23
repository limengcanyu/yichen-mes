package com.yichen.mes.report.dto;

import java.math.BigDecimal;

/**
 * M41 可靠性报表的「合计」行。
 *
 * <p><b>一律池化（Σ分子 ÷ Σ分母），不是各行平均</b>：设备运行时长差异很大，
 * 平均各行等于给每台设备相同权重（AGENTS 坑 118 的同族规矩）。
 */
public record EquipmentReliabilitySummary(
        /** 主数据里的设备台数（不只有数据的） */
        int equipmentCount,
        /** 窗口内有活动的设备数（= rows.size()） */
        int activeEquipmentCount,
        Double availability,
        long runMinutes,
        long plannedProductionMinutes,
        int failureCount,
        long failureDownMinutes,
        BigDecimal mttrMinutes,
        BigDecimal mtbfHours,
        int otherDownCount,
        int unclassifiedDownCount,
        int plannedDownCount,
        int correctiveDoneCount,
        int correctiveOpenCount,
        BigDecimal avgRepairMinutes,
        BigDecimal spareCost,
        BigDecimal correctiveCost,
        int checkSheetCount,
        int checkOkCount,
        int checkNgCount,
        Double checkNgRate) {
}
