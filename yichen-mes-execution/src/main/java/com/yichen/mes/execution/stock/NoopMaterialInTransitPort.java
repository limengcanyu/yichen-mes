package com.yichen.mes.execution.stock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** 未接入 ERP 时的空实现：视为「没有在途」（此时结存也查不到，页面本来就会标未知） */
@Component
@ConditionalOnMissingBean(MaterialInTransitPort.class)
public class NoopMaterialInTransitPort implements MaterialInTransitPort {

    @Override
    public Map<Long, BigDecimal> inTransit(List<Long> materialIds) {
        return Map.of();
    }
}
