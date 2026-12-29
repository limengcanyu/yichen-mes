package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外收货请求（ERP M120 契约 {@code POST /open/v1/purchase/subcontracts/{bizNo}/receipts}）。
 *
 * <p>幂等键 = {@code SUBCON_RCPT:{dispatchId}:{seqNo}}，seqNo 由 MES 台账行数决定；
 * 同键同体时 ERP 回同一张收货单，不会重复入库。</p>
 */
@Data
public class ErpSubcontractReceiptRequest {

    private String idempotencyKey;

    private LocalDate receiptDate;

    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        /** 成品物料（委外单的成品行），ERP 按它定位，不传 ERP 内部 itemId */
        private Long materialId;
        private Integer itemLineNo;
        private BigDecimal quantity;
        private String batchNo;
        private String serialNos;
    }
}
