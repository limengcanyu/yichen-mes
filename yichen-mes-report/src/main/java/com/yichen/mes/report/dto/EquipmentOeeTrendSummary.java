package com.yichen.mes.report.dto;

import java.math.BigDecimal;

/**
 * OEE 趋势的区间汇总（M37）。
 *
 * <p>比率项一律由可加量按 {@code EquipmentOeeCalculator.ratios} 重算，与
 * {@code /report/equipment-oee} 同区间的 summary 逐字段一致（测试锁死）；
 * 不是「每日 OEE 的算术平均」。
 *
 * @param validDays 参与达标判定的天数（非工作日 / 未采集 / 今天进行中 都不计）
 * @param achievementRate OEE 达标率（百分比 0~100）；未设目标或无有效日时为 null
 * @param availabilityTargetDays 达到可用性目标的天数
 * @param availabilityAchievementRate 可用性达标率（百分比 0~100）
 */
public record EquipmentOeeTrendSummary(
        int days,
        int validDays,
        int targetDays,
        Double achievementRate,
        int availabilityTargetDays,
        Double availabilityAchievementRate,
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
        Double oee) {
}
