package com.yichen.mes.execution.procurement;

import java.math.BigDecimal;

/**
 * ERP 侧采购申请的执行进度（只读快照）。
 *
 * @param status       PR 状态；MISSING 表示 ERP 查无此单
 * @param orderNo      转出的采购订单号，未转单为 null
 * @param requestedQty 请购数量合计
 * @param receivedQty  已入库数量（同物料对齐）
 */
public record RequisitionProgress(
        String docNo,
        String status,
        String orderNo,
        String orderStatus,
        BigDecimal requestedQty,
        BigDecimal receivedQty,
        Boolean closed) {
}
