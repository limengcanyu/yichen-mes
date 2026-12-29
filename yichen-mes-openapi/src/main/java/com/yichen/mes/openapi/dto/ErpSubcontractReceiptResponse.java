package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** 委外收货回执（ERP M120 契约）：ERP 权威计算的三个金额 + 收货后各成品行待收量。 */
@Data
public class ErpSubcontractReceiptResponse {

    private String bizNo;

    private String externalNo;

    /** ERP 收货单号（SCR + 期间），MES 台账必存 */
    private String receiptNo;

    private Integer postedLines;

    /** 本次收走的我方供料成本 */
    private BigDecimal componentCostAmount;

    /** 本次加工费 = 数量 × 单价 */
    private BigDecimal processingAmount;

    /** 成品入库成本合计 = 料钱 + 加工费 */
    private BigDecimal totalAmount;

    /** 收货后各成品行待收量（ERP 权威口径，页面据此刷新，MES 不再自己减） */
    private List<ItemPending> itemPending = new ArrayList<>();

    /** 同键同体重放时为 true */
    private boolean idempotent;

    @Data
    public static class ItemPending {
        private Long materialId;
        private String materialCode;
        private BigDecimal quantity;
        private BigDecimal receivedQty;
        private BigDecimal pendingQty;
    }
}
