package com.yichen.mes.report.dto;

import java.time.LocalDateTime;

/** 设备状态区间（页面「明细」抽屉的时间轴） */
public record EquipmentSpanView(
        Long equipmentId,
        String equipmentCode,
        String state,
        LocalDateTime startTime,
        LocalDateTime endTime,
        Long minutes) {
}
