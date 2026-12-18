package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 排程方案明细：某工单某道工序被排在哪个工位、什么时间段。
 * 任务（wo_operation_task）下达时才生成，所以计划时间先落在这里，下达时按 (工单, seq) 带过去。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_schedule_plan_item")
public class SchedulePlanItem extends BaseEntity {

    private Long planId;
    private Long workOrderId;
    private Integer seq;
    private Long operationId;
    private Long stationId;

    private LocalDateTime planStartTime;
    private LocalDateTime planEndTime;

    /** 交期快照（排程时的工单交期；工单 due_time 空则取其 plan_end_time） */
    private LocalDateTime dueTime;

    /** SCHEDULED / UNSCHEDULED / SKIPPED */
    private String itemStatus;

    /** 未排程原因（排不出 / 工单状态不允许） */
    private String message;
}
