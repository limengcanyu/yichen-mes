package com.yichen.mes.execution.service;

import com.yichen.mes.execution.dto.FinishedGoodsQuality;

/**
 * 成品完工质量结论端口（依赖倒置）。
 * execution 定义接口，quality 模块提供真实实现；
 * 未引入 quality 模块时用默认实现返回「未检验」，保证 execution 可独立运行。
 */
public interface FinishedGoodsQualityPort {

    /**
     * 取该工单的成品质量结论：优先终检（FINAL），没有终检取最新一张已确认检验单。
     *
     * @param workOrderId 工单 ID
     * @return 永不为 null，取不到时返回 UNINSPECTED
     */
    FinishedGoodsQuality resolve(Long workOrderId);
}
