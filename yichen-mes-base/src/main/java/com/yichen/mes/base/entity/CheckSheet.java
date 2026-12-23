package com.yichen.mes.base.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 设备点检单（M39）：{@code DRAFT → SUBMITTED} 单向，草稿可改可删，提交后不可改。
 *
 * <p>点检不中断生产，因此不写设备状态、不落停机区间（设计 D8）；
 * NG 项的闭环是把 M38 的 {@code CORRECTIVE} 维修任务转出来（设计 D7）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_check_sheet")
public class CheckSheet extends BaseEntity {

    private Long equipmentId;

    private Long templateId;

    /** 模板名称快照 */
    private String templateName;

    private LocalDate checkDate;

    private String shiftCode;

    private LocalDateTime submittedAt;

    /** 提交时算好的 NG 项数 */
    private Integer ngCount;

    // ---- 展示字段（回填，不落库；列表与详情都要回填）----

    @TableField(exist = false)
    private String equipmentCode;

    @TableField(exist = false)
    private String equipmentName;

    /** 已提交且仍有未转任务的 NG 行 */
    @TableField(exist = false)
    private Boolean ngUnhandled;

    @TableField(exist = false)
    private List<CheckResult> results;
}
