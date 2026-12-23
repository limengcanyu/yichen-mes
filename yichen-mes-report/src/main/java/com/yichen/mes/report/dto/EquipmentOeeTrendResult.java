package com.yichen.mes.report.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * 单台设备的 OEE 逐日趋势（M37）。
 *
 * @param oeeTarget          当前设置的 OEE 目标（百分比，null=未设目标）
 * @param availabilityTarget 当前设置的可用性目标（百分比，null=未设目标）
 * @param note               口径说明（目标为当前设置、无效日不计入达标率）
 */
public record EquipmentOeeTrendResult(
        Long equipmentId,
        String equipmentCode,
        String equipmentName,
        String calendarSource,
        BigDecimal oeeTarget,
        BigDecimal availabilityTarget,
        String from,
        String to,
        EquipmentOeeTrendSummary summary,
        List<EquipmentOeeTrendPoint> points,
        String note) {
}
