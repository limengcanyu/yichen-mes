package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** 排程结果按工单汇总：交期、预计完工、偏差 */
@Data
public class ApsOrderView {
    private Long workOrderId;
    private String orderDocNo;
    private String status;
    private LocalDateTime dueTime;
    private LocalDateTime plannedEndTime;
    /** 正数 = 延期分钟数，负数 = 提前，null = 没排上 */
    private Long delayMinutes;
    /** SCHEDULED / UNSCHEDULED / SKIPPED */
    private String itemStatus;
    private String message;
}
