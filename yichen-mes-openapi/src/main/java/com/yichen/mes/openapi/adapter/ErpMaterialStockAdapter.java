package com.yichen.mes.openapi.adapter;

import com.yichen.mes.execution.stock.MaterialStockPort;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpStockDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * 结存查询适配器：把 ERP 读接口接到执行域的 MaterialStockPort。
 * 契约：任何失败（未启用、超时、无记录）都返回 null，让调用方按“库存未知”处理——
 * 领料建议是辅助，不能因为 ERP 抖动就报缺料或直接失败。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ErpMaterialStockAdapter implements MaterialStockPort {

    private final ErpIntegrationProperties properties;
    private final ErpOpenApiClient client;

    @Override
    public BigDecimal onHandQty(Long materialId) {
        if (!properties.isEnabled() || materialId == null) {
            return null;
        }
        try {
            ErpStockDto stock = client.fetchStock(materialId, properties.getDefaultIssueWarehouseId());
            return stock == null || stock.getQuantity() == null ? null : stock.getQuantity();
        } catch (ErpCallException e) {
            log.warn("查询 ERP 结存失败，领料建议按库存未知处理：materialId={}, err={}", materialId, e.getMessage());
            return null;
        } catch (Exception e) {
            log.warn("查询 ERP 结存异常，领料建议按库存未知处理：materialId={}", materialId, e);
            return null;
        }
    }
}
