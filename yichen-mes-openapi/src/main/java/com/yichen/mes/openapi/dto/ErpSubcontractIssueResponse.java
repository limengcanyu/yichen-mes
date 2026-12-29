package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** 委外发料响应（ERP M119 契约）：发料单号 + 本次成本 + 各组件发料后的待发量。 */
@Data
public class ErpSubcontractIssueResponse {

    private String bizNo;

    private String externalNo;

    /** ERP 发料单号（SCL + 期间） */
    private String issueNo;

    /** 过账行数 */
    private Integer postedLines;

    /** 本次发料的出库实际成本合计 */
    private BigDecimal totalCostAmount;

    /** 本次涉及物料的待发量（ERP 权威口径，页面据此刷新） */
    private List<ComponentPending> componentPending = new ArrayList<>();

    /** 同键同体重放时为 true */
    private boolean idempotent;

    @Data
    public static class ComponentPending {
        private Long materialId;
        private Integer lineNo;
        private BigDecimal requiredQty;
        private BigDecimal issuedQty;
        private BigDecimal pendingQty;
    }
}
