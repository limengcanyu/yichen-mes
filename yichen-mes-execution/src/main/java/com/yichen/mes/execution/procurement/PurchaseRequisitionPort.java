package com.yichen.mes.execution.procurement;

/**
 * 采购申请推送端口：把净需求交给 ERP 生成请购单（对标 SAP MD04 → PR 的转单）。
 *
 * <p>实现抛 {@code BusinessException(ERP_UNAVAILABLE / ERP_AUTH_FAILED)} 表示不可用；
 * 成功返回 ERP 单号。失败不重试：这是人点的决策动作，失败要人看见原因。
 */
public interface PurchaseRequisitionPort {

    RequisitionPushResult push(RequisitionPushCommand command);
}
