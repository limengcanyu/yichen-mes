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

    /** 交期快照（排程时的工单交期） */
    private LocalDateTime dueTime;

    /** 无限产能理论最早完工（忽略其他工单占用，只算本单工序串行），本工单每行同值 */
    private LocalDateTime earliestEnd;

    /** 倒排得到的最晚开工时间，本工单每行同值；正排方案里也有值（只是不是本方案的时间） */
    private LocalDateTime latestStart;

    /** FEASIBLE / CAPACITY_LATE / SCHEDULE_LATE，本工单每行同值；无交期为 null */
    private String feasibility;

    /** SCHEDULED / UNSCHEDULED / SKIPPED */
    private String itemStatus;

    /** 未排程原因（排不出 / 工单状态不允许） */
    private String message;
}
