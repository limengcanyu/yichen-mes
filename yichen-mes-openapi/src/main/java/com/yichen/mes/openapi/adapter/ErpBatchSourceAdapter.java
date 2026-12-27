package com.yichen.mes.openapi.adapter;

import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpBatchDto;
import com.yichen.mes.execution.trace.ErpBatchSnapshot;
import com.yichen.mes.execution.trace.ErpBatchSource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * ERP 批次来源适配器（M112）：把追溯域的端口接到 ERP 读接口。
 *
 * <p>只做「HTTP 调用 + 字段搬运」，<b>不做降级</b>：ERP 未启用返回空列表、
 * 不可达则让 {@code ErpCallException} 原样抛出去，由 {@code ErpBatchMirrorService}
 * 统一转成「返回本地存量 + stale」。在这里吞异常会让上层分不清「真没批次」和「连不上」。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ErpBatchSourceAdapter implements ErpBatchSource {

    private final ErpIntegrationProperties properties;
    private final ErpOpenApiClient client;

    @Override
    public List<ErpBatchSnapshot> fetch(Long materialId, Long warehouseId) {
        if (!properties.isEnabled() || materialId == null) {
            return List.of();
        }
        // 未指定仓库时用配置的发料仓：ERP 的批次桶是「仓 + 物料 + 批号」四维，
        // 不带仓库问不出任何桶；MES 只对接单仓，这正是「车间能发料的那个仓」
        Long targetWarehouse = warehouseId != null ? warehouseId : properties.getDefaultIssueWarehouseId();
        List<ErpBatchDto> views = client.fetchBatches(materialId, targetWarehouse);
        List<ErpBatchSnapshot> result = new ArrayList<>(views.size());
        for (ErpBatchDto view : views) {
            if (view.getBatchNo() == null || view.getBatchNo().isBlank()) {
                continue;
            }
            ErpBatchSnapshot snapshot = new ErpBatchSnapshot();
            snapshot.setMaterialId(view.getMaterialId() == null ? materialId : view.getMaterialId());
            snapshot.setMaterialCode(view.getMaterialCode());
            snapshot.setWarehouseId(view.getWarehouseId() == null ? targetWarehouse : view.getWarehouseId());
            snapshot.setBatchNo(view.getBatchNo());
            snapshot.setQuantity(view.getQuantity());
            snapshot.setLockedQty(view.getLockedQty());
            snapshot.setCostPrice(view.getCostPrice());
            snapshot.setExpiryDate(view.getExpiryDate());
            snapshot.setSupplierBatchNo(view.getSupplierBatchNo());
            snapshot.setBatchStatus(view.getBatchStatus());
            snapshot.setSourceType(view.getSourceType());
            snapshot.setSourceDocNo(view.getSourceDocNo());
            result.add(snapshot);
        }
        log.debug("ERP 批次拉取完成：materialId={}, warehouseId={}, 桶数={}", materialId, warehouseId, result.size());
        return result;
    }
}
