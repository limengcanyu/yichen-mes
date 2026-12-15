package com.yichen.mes.quality.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** NCR 不合格品：状态见 States.NCR */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("qa_ncr")
public class Ncr extends BaseEntity {

    /** NCR 单号 NCRyyyyMMddNNNN */
    private String docNo;

    /** 来源检验单（可空） */
    private Long inspectionOrderId;

    /** INSPECTION / PRODUCTION / CUSTOMER_RETURN */
    private String sourceType;

    private String defectCode;
    private String description;
    private BigDecimal qty;

    /** REWORK / REPAIR / SCRAP / CONCESSION / RETURN_SUPPLIER */
    private String disposition;

    private Long reviewerId;
    private LocalDateTime reviewedAt;

    /** 复检检验单（REWORK 关闭前必须 PASS） */
    private Long reinspectionOrderId;

    /** 返工生成的工序任务（NCR CLOSED 且 REWORK 时生成） */
    private Long reworkTaskId;
}
