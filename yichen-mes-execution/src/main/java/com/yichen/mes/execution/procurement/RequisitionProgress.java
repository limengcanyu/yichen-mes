package com.yichen.mes.execution.procurement;

import java.math.BigDecimal;

/**
 * ERP 侧采购申请的执行进度（只读快照）。
 *
 * @param status       PR 状态；MISSING 表示 ERP 查无此单
 * @param orderNo      转出的采购订单号，未转单为 null
 * @param requestedQty 请购数量合计
 * @param convertedQty 已转采购订单数量合计（部分转单时小于请购量）
 * @param remainingQty 还未下采购的数量（请购 - 已转）
 * @param receivedQty  已入库数量（同物料对齐）
 * @param approvalStatus 审批链状态 NONE / RUNNING / APPROVED / REJECTED / CANCELLED（M31）；NONE 不等于通过
 * @param ruleName     命中的审批规则名快照
 * @param currentStep  当前步号（审批中 = 待审步）
 * @param totalSteps   这条链共几步
 * @param rejectReason 驳回意见原文（仅 REJECTED 时有值）
 */
public record RequisitionProgress(
        String docNo,
        String status,
        String orderNo,
        String orderStatus,
        BigDecimal requestedQty,
        BigDecimal convertedQty,
        BigDecimal remainingQty,
        BigDecimal receivedQty,
        Boolean closed,
        String approvalStatus,
        String ruleName,
        Integer currentStep,
        Integer totalSteps,
        String rejectReason) {
}
