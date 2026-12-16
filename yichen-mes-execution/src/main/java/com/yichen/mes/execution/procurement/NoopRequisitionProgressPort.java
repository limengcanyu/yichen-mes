package com.yichen.mes.execution.procurement;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 未接入 ERP 时的空实现：返回空进度，页面显示「状态未知」，不报错 */
@Component
@ConditionalOnMissingBean(RequisitionProgressPort.class)
public class NoopRequisitionProgressPort implements RequisitionProgressPort {

    @Override
    public Map<String, RequisitionProgress> fetch(List<String> docNos) {
        return Map.of();
    }
}
