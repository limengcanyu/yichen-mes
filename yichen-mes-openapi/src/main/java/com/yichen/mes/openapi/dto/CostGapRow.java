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

    /**
     * 该单号「最差那条事件」的失败原因（M108）：重推后仍失败时，用户靠它判断该补库存还是改主数据。
     * 无事件或从未失败时为空。
     */
    private String eventError;
}
