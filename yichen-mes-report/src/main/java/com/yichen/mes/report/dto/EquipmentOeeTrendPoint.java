package com.yichen.mes.report.dto;

import java.math.BigDecimal;

/**
 * OEE 趋势上的一个点（一天，M37）。
 *
 * <p>「可加量」与「派生比率」分开给：比率不可加，任何跨天聚合都必须回到
 * {@code calendarMinutes / plannedProductionMinutes / runMinutes / idealMinutes / goodQty / scrapQty}
 * 重新套公式（见 {@code EquipmentOeeCalculator.ratios}），**禁止对比率求平均**。
 *
 * @param valid    是否参与达标判定（非工作日 / 未采集 / 今天进行中 都为 false）
 * @param holiday  日历分钟为 0
 * @param collected 当天有状态区间（没采集时可用性为 null 而不是 0）
 * @param inProgress 今天且还没过完（展示但不算达标）
 * @param metTarget 是否达到 OEE 目标；未设目标为 null
 */
public record EquipmentOeeTrendPoint(
        String date,
        boolean valid,
        boolean holiday,
        boolean collected,
        boolean inProgress,
        long calendarMinutes,
        long plannedProductionMinutes,
        long runMinutes,
        long downMinutes,
        long idleMinutes,
        BigDecimal idealMinutes,
        BigDecimal goodQty,
        BigDecimal scrapQty,
        Double availability,
        Double performance,
        Double quality,
        Double oee,
        Boolean metTarget) {
}
