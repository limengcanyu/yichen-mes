package com.yichen.mes.report.dto;

import java.util.List;

/**
 * 设备损失分析（M35）：损失瀑布 + 停机原因帕累托。
 *
 * <p>与 {@link EquipmentOeeResult} 的关系：同一批状态区间，OEE 回答「三个比率是多少」，
 * 这里回答「损失从哪一层掉下来的」。{@code summary.downMinutes} 与 OEE 的停机分钟数一致（可对账），
 * {@code plannedStopMinutes} 是它的子集（计划停机从可用时间里扣除）。
 */
public record EquipmentLossResult(
        String from,
        String to,
        Summary summary,
        List<Step> waterfall,
        List<Pareto> pareto,
        List<CategoryTotal> lossByCategory,
        Unclassified unclassified,
        int equipmentCount,
        int collectedCount,
        String note) {

    /** 汇总（分钟；比率四位小数，无法计算时为 null） */
    public record Summary(
            /** 窗口时间 = 窗口墙钟 × 设备数（瀑布第 1 行） */
            long windowMinutes,
            /** 日历时间 = Σ 各设备班次分钟（瀑布第 3 行） */
            long calendarMinutes,
            /** 非班次时间 = 窗口 − 日历，不进任何比率 */
            long offShiftMinutes,
            long plannedStopMinutes,
            /** 可用 = 日历 − 计划停机，也就是可用性的分母（ISO 22400 的 planned production time） */
            long availableMinutes,
            /** 全部 DOWN 时长（班次内；与 /report/equipment-oee 的停机一致） */
            long downMinutes,
            /** 真正的损失 = DOWN − 计划停机 */
            long downLossMinutes,
            long equipmentDownMinutes,
            long externalDownMinutes,
            long unclassifiedMinutes,
            long microStopMinutes,
            long idleMinutes,
            long missingMinutes,
            long runMinutes,
            long netRunMinutes,
            long goodMinutes,
            Double availability,
            Double performance,
            Double performanceRaw,
            Double quality,
            Double oee,
            Double utilization) {
    }

    /** 瀑布一行：level 0=主层级（加粗），1=扣减项，2=细分项 */
    public record Step(String key, String label, long minutes, int level) {
    }

    /** 帕累托一行；{@code reasonCode=UNCLASSIFIED / MICRO_STOP} 是系统行，不落主数据 */
    public record Pareto(String reasonCode, String reasonName, String lossCategory,
                         String lossCategoryLabel, boolean planned, long minutes, long seconds,
                         int count, Double ratio, Double cumulativeRatio) {
    }

    public record CategoryTotal(String category, String label, long minutes) {
    }

    public record Unclassified(long minutes, int count, Double ratio) {
    }
}
