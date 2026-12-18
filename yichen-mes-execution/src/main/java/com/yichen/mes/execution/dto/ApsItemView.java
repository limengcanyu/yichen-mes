package com.yichen.mes.execution.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** 排程明细的一行（工单 × 工序） */
@Data
public class ApsItemView {
    private Long workOrderId;
    private String workOrderDocNo;
    private Integer seq;
    private Long operationId;
    private String operationName;
    private Long stationId;
    private String stationCode;
    private String stationName;
    /** 该工位并行产能（1 = 串行），供明细表标 ×N */
    private Integer capacity;
    private LocalDateTime planStartTime;
    private LocalDateTime planEndTime;
    /** 交期快照：方案生成那一刻工单的交期，应用后不受计划完工覆盖影响 */
    private LocalDateTime dueTime;
    private String itemStatus;
    private String message;
}
