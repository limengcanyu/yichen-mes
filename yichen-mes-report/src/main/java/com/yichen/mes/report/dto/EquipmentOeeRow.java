package com.yichen.mes.report.dto;

import java.math.BigDecimal;

/**
 * 单台设备的 OEE 口径结果（M36-B 起按班次可用时间算）。
 * 时长单位分钟；比率 0~1 保留 4 位；算不出来（分母为 0）的比率一律 null，前端显示「—」。
 */
public record EquipmentOeeRow(
        Long equipmentId,
        String equipmentCode,
        String equipmentName,
        long runMinutes,
        /** 全部停机（计划停机 + 损失停机），与 /report/equipment-loss 的 downMinutes 一致 */
        long downMinutes,
        /** 计划停机（主数据 planned=true），从可用性分母里扣除 */
        long plannedStopMinutes,
        long downLossMinutes,
        /** 采集到的闲置 + 未采集缺口（沿用 M9-B 语义：没采集宁可显性变差） */
        long idleMinutes,
        /** 上者中的未采集缺口部分（损失瀑布页把它单列） */
        long missingMinutes,
        /** 计划生产时间 = 日历时间 − 计划停机；这就是可用性的分母 */
        long plannedProductionMinutes,
        /** 窗口内该设备的班次分钟之和 */
        long calendarMinutes,
        /** 窗口 − 日历：非班次时间，不进任何比率 */
        long offShiftMinutes,
        /** 非班次时间里的运行分钟（加班没录例外/调试/私自开机），异常信号 */
        long offShiftRunMinutes,
        Double availability,
        Double performance,
        Double performanceRaw,
        Double quality,
        Double oee,
        /** 装载率 = 计划生产 / 窗口（汇总时窗口换成设备小时） */
        Double loading,
        /** TEEP = OEE × 装载率 */
        Double teep,
        /** 运行时长占窗口总时长的比例；汇总时分母是设备小时（窗口 × 设备数） */
        Double utilization,
        int downCount,
        BigDecimal goodQty,
        BigDecimal scrapQty,
        /** 标准工时合计（= 产量 × 单件理想工时）；性能 = min(1, 理想工时 / 运行)，趋势聚合要靠它（M37） */
        BigDecimal idealMinutes,
        /** COLLECTOR=有采集区间 / REPORT_ONLY=只有报工没有状态数据 / TOTAL=汇总行 */
        String dataSource,
        /** EQUIPMENT=设备绑定 / DEFAULT=默认日历 / FALLBACK=内置兜底；汇总行为 null */
        String calendarSource) {
}
