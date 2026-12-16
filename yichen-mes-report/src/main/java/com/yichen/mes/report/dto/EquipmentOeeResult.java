package com.yichen.mes.report.dto;

import java.util.List;

/** 设备口径 OEE：汇总 + 逐台明细 */
public record EquipmentOeeResult(
        String from,
        String to,
        EquipmentOeeRow summary,
        List<EquipmentOeeRow> rows,
        String note) {
}
