package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 设备保养任务（M38）。
 *
 * <p>状态机 {@code OPEN → IN_PROGRESS → DONE}，{@code OPEN → CANCELED}；
 * {@code IN_PROGRESS} 不允许取消（设备状态得有人负责还原，见设计 D8）。
 * 开工把设备置 MAINTENANCE 并落 {@code reason_code=PM} 的计划停机区间，完成回写计划的 {@code lastDoneDate}。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_maint_task")
public class MaintTask extends BaseEntity {

    /** 空 = 临时维修（不影响任何计划） */
    private Long planId;

    /** 计划名称快照（计划改名/删除后任务仍能自解释） */
    private String planName;

    private Long equipmentId;

    private String title;

    /** PREVENTIVE / CORRECTIVE */
    private String taskType;

    /** 生成时快照的到期日（之后改计划周期不影响已生成任务） */
    private LocalDate dueDate;

    /** 计划执行日 */
    private LocalDate planDate;

    /** 开工前设备状态；完成时仅当设备仍是 MAINTENANCE 才还原 */
    private String prevState;

    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;

    /** 完成说明（DONE 时必填）；执行人取审计字段 updatedBy，不另存列 */
    private String result;

    /** 展示字段：设备编码（列表回填，不落库） */
    @TableField(exist = false)
    private String equipmentCode;

    /** 展示字段：设备名称（列表回填，不落库） */
    @TableField(exist = false)
    private String equipmentName;

    /** 展示字段：生成任务时 true 表示复用了既有在途任务（非落库字段） */
    @TableField(exist = false)
    private Boolean reused;

    /** 备件成本（M40，派生不落列）：只算已出库的备件行，page 与 detail 两个出口都回填 */
    @TableField(exist = false)
    private BigDecimal spareCost;
}
