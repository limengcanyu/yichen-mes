package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 异常事件（物料短缺/设备故障/质量问题等）。状态见 States.EXCEPTION_EVENT。
 * 工单挂起（ON_HOLD）必须关联异常事件，恢复（resume）要求异常已 CLOSED。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_exception_event")
public class ExceptionEvent extends BaseEntity {

    private Long workOrderId;

    /** 关联工序任务（可空：工单级异常） */
    private Long operationTaskId;

    /** 关联设备（停机事件由采集网关自动开/关时用它反查） */
    private Long equipmentId;

    /** MATERIAL_SHORTAGE / BACKFLUSH_SHORTAGE / BACKFLUSH_FAILED / DOWNTIME / QUALITY_ISSUE / OTHER */
    private String type;

    private String description;

    /** 处理结果（关闭时必填） */
    private String resolution;

    private LocalDateTime closedAt;
}
