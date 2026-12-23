package com.yichen.mes.report.dto;

import java.util.List;

/**
 * M41 设备可靠性报表结果。
 *
 * @param from        请求窗口起（含）
 * @param to          请求窗口止（含）
 * @param computedTo  实际计算到的时刻（未来按 now 收口，与 OEE 报表同一规则）
 * @param equipmentCount 主数据设备台数
 * @param rows        只含窗口内有活动的设备；显式指定 equipmentId 时即使无数据也返回一行
 * @param summary     合计（池化口径）
 * @param note        口径说明，页面常驻展示（见 D13）
 */
public record EquipmentReliabilityResult(
        String from,
        String to,
        String computedTo,
        int equipmentCount,
        List<EquipmentReliabilityRow> rows,
        EquipmentReliabilitySummary summary,
        String note) {
}
