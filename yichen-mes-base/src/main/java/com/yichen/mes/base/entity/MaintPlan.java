package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDate;

/**
 * 设备保养计划（时间基预防性维护，M38）。
 *
 * <p>下次到期日 = {@code (lastDoneDate ?: startDate) + cycleDays}，**派生值不落库**（见设计 D2）；
 * 三种到期状态（OVERDUE / DUE_SOON / OK）也是算出来的，不存列。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_maint_plan")
public class MaintPlan extends BaseEntity {

    private Long equipmentId;

    /** 计划名，如「空压机-换油」；同设备下不允许重名 */
    private String name;

    /** 周期天数（>=1） */
    private Integer cycleDays;

    /** 提前多少天进入「即将到期」，0..cycleDays */
    private Integer advanceDays;

    /** 计划生效日：从未完成过时用它推算首次到期 */
    private LocalDate startDate;

    /** 最近一次完成日（任务完成时回写） */
    private LocalDate lastDoneDate;

    /** 是否参与到期自动生成任务（M42，默认关；与 advanceDays 的「标色」语义分开） */
    private Boolean autoGenerate;

    /** 提前多少天自动生成任务，0 = 到期当天（M42，上限 = cycleDays） */
    private Integer generateAheadDays;

    // ---- 以下为展示字段（派生/回填，不落库），列表与详情都必须回填（ERP 坑 58）----

    @TableField(exist = false)
    private String equipmentCode;

    @TableField(exist = false)
    private String equipmentName;

    /** 下次到期日 = (lastDoneDate ?: startDate) + cycleDays */
    @TableField(exist = false)
    private LocalDate nextDueDate;

    /** 剩余天数（负数=超期） */
    @TableField(exist = false)
    private Long remainDays;

    /** OVERDUE / DUE_SOON / OK */
    @TableField(exist = false)
    private String dueState;
}
