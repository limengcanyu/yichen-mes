package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 异常事件 / 安灯呼叫（物料短缺/设备故障/质量问题/换型等）。状态见 States.EXCEPTION_EVENT。
 * 工单挂起（ON_HOLD）必须关联异常事件，恢复（resume）要求异常已 CLOSED。
 * <p>
 * M32：`workOrderId` 可为空（工位级呼叫），新增 `stationId` / `source` / 响应与升级字段。
 * 人工呼叫（source=MANUAL）只允许现场能报的五类，系统链路（AUTO）不受限。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_exception_event")
public class ExceptionEvent extends BaseEntity {

    /** 关联工单（可空：工位级呼叫没有在制工单） */
    private Long workOrderId;

    /** 关联工序任务（可空：工单级异常） */
    private Long operationTaskId;

    /** 关联设备（停机事件由采集网关自动开/关时用它反查） */
    private Long equipmentId;

    /** 呼叫来源工位（可空：工单级事件可以没有工位） */
    private Long stationId;

    /**
     * 来源：AUTO 系统链路 / MANUAL 人工呼叫。
     * 空值时由服务端判定（内部调用=AUTO，HTTP 入口=MANUAL）。
     */
    private String source;

    /** MATERIAL_SHORTAGE / BACKFLUSH_SHORTAGE / BACKFLUSH_FAILED / DOWNTIME / QUALITY_ISSUE / CHANGEOVER / OTHER */
    private String type;

    private String description;

    /** 处理结果（关闭时必填） */
    private String resolution;

    private LocalDateTime closedAt;

    /** 首次响应时间（MTTA 起点，重复 process 不覆盖） */
    private LocalDateTime respondedAt;

    /** 首次响应人（不能用 updated_by：关闭时会被替换） */
    private Long respondedBy;

    /** 超时升级落痕时间 */
    private LocalDateTime escalatedAt;
}
