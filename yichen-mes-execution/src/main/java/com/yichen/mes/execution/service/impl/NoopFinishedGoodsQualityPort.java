package com.yichen.mes.execution.service.impl;

import com.yichen.mes.execution.dto.FinishedGoodsQuality;
import com.yichen.mes.execution.service.FinishedGoodsQualityPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

/** 默认质量结论端口：未加载质量模块时一律「未检验」 */
@Component
@ConditionalOnMissingBean(FinishedGoodsQualityPort.class)
public class NoopFinishedGoodsQualityPort implements FinishedGoodsQualityPort {

    @Override
    public FinishedGoodsQuality resolve(Long workOrderId) {
        return FinishedGoodsQuality.uninspected();
    }
}
