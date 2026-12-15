package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 领料单行入参 */
@Data
public class MaterialIssueLineRequest {

    private Long materialId;

    private String materialCode;

    /** 需求量，可空 */
    private BigDecimal requiredQty;

    private BigDecimal issueQty;

    /** 可空：空表示不做批次管理 */
    private Long batchId;

    private Long operationTaskId;

    private String remark;
}
