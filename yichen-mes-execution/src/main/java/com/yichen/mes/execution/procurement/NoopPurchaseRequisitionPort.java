package com.yichen.mes.execution.procurement;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

/** 未接入 ERP 时的空实现：点了直接报不可用，不发半截请求 */
@Component
@ConditionalOnMissingBean(PurchaseRequisitionPort.class)
public class NoopPurchaseRequisitionPort implements PurchaseRequisitionPort {

    @Override
    public RequisitionPushResult push(RequisitionPushCommand command) {
        throw new BusinessException(ErrorCode.ERP_UNAVAILABLE,
                "未接入 ERP（未配置 yichen.mes.erp.appKey/appSecret），无法生成采购申请");
    }
}
