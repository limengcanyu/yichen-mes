package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 成本缺口台账的一行（M107）：有实发量、金额仍为 0 的领料行。
 * 口径见 docs/material-cost-gap-design.md §3。
 */
@Data
public class CostGapRow {

    private Long lineId;

    /** 领料单号（MB/MR） */
    private String issueDocNo;

    private String workOrderDocNo;

    private Integer lineNo;

    private Long materialId;

    /** 领料行上的冗余编码（V12 就有），不 join md_material */
    private String materialCode;

    private BigDecimal issueQty;

    private BigDecimal returnedQty;

    /** 待补：正常恒 0 */
    private BigDecimal issuedCostAmount;

    private LocalDateTime issueTime;

    /** 事件状态，由 service 回填：SENT / PENDING / DEAD / NONE */
    private String eventState;
}
