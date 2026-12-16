package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 领料发料单头：挂在工单上，记载一次领料行为。
 * 状态见 States.MATERIAL_ISSUE：DRAFT / ISSUED / CANCELED / REVERSED（红冲终态）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_material_issue")
public class MaterialIssue extends BaseEntity {

    /** 工单 ID */
    private Long workOrderId;

    /** 工单号（冗余，列表与 ERP 备注用） */
    private String workOrderDocNo;

    /** 发料确认时间 */
    private LocalDateTime issueTime;

    /** 发料人 */
    private Long issuedBy;

    /** 红冲时间（ISSUED → REVERSED 时写入） */
    private LocalDateTime reverseTime;

    /** MANUAL 手工开单 / BACKFLUSH 倒冲自动生成 */
    private String issueType;

    /** 倒冲来源工序任务（手工单为空） */
    private Long sourceTaskId;

    /** 红冲操作人 */
    private Long reversedBy;
}
