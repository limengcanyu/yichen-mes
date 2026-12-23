package com.yichen.mes.base.dto;

import java.time.LocalDate;

/**
 * 到期看板一行（M38）：计划 + 设备 + 算出来的到期口径。
 *
 * @param planId       计划 id
 * @param equipmentId  设备 id
 * @param equipmentCode 设备编码
 * @param equipmentName 设备名称
 * @param name         计划名（如「空压机-换油」）
 * @param cycleDays    周期天数
 * @param advanceDays  提前预警天数
 * @param startDate    计划生效日
 * @param lastDoneDate 最近完成日（空=从未完成）
 * @param nextDueDate  下次到期日
 * @param remainDays   剩余天数（负数=超期天数）
 * @param dueState     OVERDUE / DUE_SOON / OK
 */
public record MaintDueRow(Long planId, Long equipmentId, String equipmentCode, String equipmentName,
                          String name, Integer cycleDays, Integer advanceDays,
                          LocalDate startDate, LocalDate lastDoneDate,
                          LocalDate nextDueDate, long remainDays, String dueState) {
}
