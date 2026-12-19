package com.yichen.mes.openapi.adapter;

import com.yichen.mes.execution.stock.MaterialStockSummaryPort;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpStockSummaryDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按物料汇总库存适配器（M24-B）：把 ERP 读接口接到执行域。
 *
 * <p>契约：<b>未启用 / 调用失败一律返回 null</b>，调用方按「库存未知」处理——
 * 净需求是计划员要照着下单的数字，库存未知时宁可不给净需求，也不能当 0 抵减（会重复采购）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ErpStockSummaryAdapter implements MaterialStockSummaryPort {

    private final ErpIntegrationProperties properties;
    private final ErpOpenApiClient client;

    @Override
    public Map<Long, BigDecimal> availableByMaterials(List<Long> materialIds) {
        if (materialIds == null || materialIds.isEmpty()) {
            return Map.of();
        }
        if (!properties.isEnabled()) {
            return null;
        }
        try {
            List<ErpStockSummaryDto> views = client.fetchStockSummary(materialIds);
            Map<Long, BigDecimal> result = new LinkedHashMap<>();
            for (ErpStockSummaryDto view : views) {
                if (view.getMaterialId() == null) {
                    continue;
                }
                BigDecimal qty = view.getAvailableQty() == null ? BigDecimal.ZERO : view.getAvailableQty();
                result.merge(view.getMaterialId(), qty, BigDecimal::add);
            }
            return result;
        } catch (Exception e) {
            log.warn("查询 ERP 库存汇总失败，净需求按未知处理：materials={}, err={}",
                    materialIds.size(), e.getMessage());
            return null;
        }
    }
}
