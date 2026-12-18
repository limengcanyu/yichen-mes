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
    /** 无限产能理论最早完工（忽略其他工单占用） */
    private LocalDateTime earliestEnd;
    /** 倒排最晚开工时间（正排方案里也给，用于对照） */
    private LocalDateTime latestStart;
    /** FEASIBLE / CAPACITY_LATE（产能就不够）/ SCHEDULE_LATE（来得及但排不进去）；无交期为 null */
    private String feasibility;
    /** 正数 = 延期分钟数，负数 = 提前，null = 没排上 */
    private Long delayMinutes;
    /** SCHEDULED / UNSCHEDULED / SKIPPED */
    private String itemStatus;
    private String message;
}
