package com.yichen.mes.quality.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 检验单：绑定工序任务或工单，状态见 States.INSPECTION_ORDER */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("qa_inspection_order")
public class InspectionOrder extends BaseEntity {

    /** 检验单号 QIyyyyMMddNNNN */
    private String docNo;

    private Long planId;
    private Long operationTaskId;
    private Long workOrderId;
    private String batchNo;
    private String inspectionType;

    private BigDecimal sampleQty;

    /** PASS / FAIL / CONCESSION */
    private String result;

    private Long inspectorId;
    private LocalDateTime inspectedAt;

    /** 审核人（CONFIRMED 时校验与检验人不同） */
    private Long reviewerId;

    /** CONCESSION 审批人 */
    private Long concessionApproverId;
    private String concessionReason;

    /** 复检来源（原检验单 ID） */
    private Long reinspectOf;
}
