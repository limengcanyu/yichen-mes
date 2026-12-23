package com.yichen.mes.report.dto;

import java.math.BigDecimal;

/**
 * M41 设备可靠性报表的一行（一台设备）。
 *
 * <p>口径（见 docs/equipment-reliability-design.md D1–D13）：
 * <ul>
 *   <li>{@code failureCount} 是「DOWN 且原因属 {@code EQUIP_FAILURE} 且非计划」的<b>区间条数</b>，不是维修单数；</li>
 *   <li>{@code failureDownMinutes} 是这些区间的<b>全天</b>时长（含非班次），MTTR 的分子；</li>
 *   <li>{@code failureDownShiftMinutes} 是其中落在班次内的部分，与损失瀑布的 {@code EQUIP_FAILURE} 行可对账；</li>
 *   <li>{@code availability} / {@code runMinutes} / {@code plannedProductionMinutes} 直接来自
 *       {@code EquipmentOeeCalculator}，与 /report/equipment-oee 同源同数；</li>
 *   <li>比率一律 0~1（不是百分数）；样本不足时为 {@code null}，页面显示「—」，<b>绝不用 0 冒充缺失</b>。</li>
 * </ul>
 */
public record EquipmentReliabilityRow(
        Long equipmentId,
        String equipmentCode,
        String equipmentName,
        /** 可用性 0~1，与 OEE 报表同数；无计划生产时间时为 null */
        Double availability,
        /** 班次内运行分钟（MTBF 的分母），来自 OEE 计算器 */
        long runMinutes,
        /** 计划生产分钟 = 日历 − 计划停机（可用性的分母） */
        long plannedProductionMinutes,
        /** 故障区间条数 */
        int failureCount,
        /** 故障停机分钟（全天口径，含非班次）= MTTR 的分子 */
        long failureDownMinutes,
        /** 故障停机分钟中落在班次内的部分（与损失瀑布 EQUIP_FAILURE 对账） */
        long failureDownShiftMinutes,
        /** MTTR = failureDownMinutes ÷ failureCount，分钟；无故障为 null */
        BigDecimal mttrMinutes,
        /** MTBF = runMinutes ÷ 60 ÷ failureCount，小时；无故障或无运行为 null */
        BigDecimal mtbfHours,
        /** 其它原因（换型/缺料/外部…＝分类了但不是设备故障）的 DOWN 区间数 */
        int otherDownCount,
        long otherDownMinutes,
        /** 未分类停机（原因没填 / 原因主数据已删）区间数：不计入故障，必须让人看见 */
        int unclassifiedDownCount,
        long unclassifiedDownMinutes,
        /** 计划停机（原因主数据 planned=true）的 DOWN 区间数 */
        int plannedDownCount,
        /** 窗口内完成的维修单数（按 finished_at 落窗口） */
        int correctiveDoneCount,
        /** 当前仍未完成的维修单数（现状，不看窗口） */
        int correctiveOpenCount,
        /** 平均修复工时 = Σ(finished−started) ÷ 完成任务数，分钟；任务工时口径，与 MTTR 不同 */
        BigDecimal avgRepairMinutes,
        int spareIssueCount,
        /** 备件成本（ISSUED 单 total_amount 之和，按 issued_at 落窗口），界面精度两位 */
        BigDecimal spareCost,
        /** 其中挂在 CORRECTIVE 任务上的部分（故障维修成本） */
        BigDecimal correctiveCost,
        int checkSheetCount,
        int checkOkCount,
        int checkNgCount,
        /** 点检异常率 = NG ÷ (OK+NG)，0~1；无点检数据为 null */
        Double checkNgRate) {
}
