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
        return toSnapshots(views, targetWarehouse, materialId);
    }

    /**
     * M123：一次拉多物料（ERP {@code materialIds} 逗号分隔，50 一批在客户端切好）。
     *
     * <p>结果按物料分组；入参里的物料一律出现（没有桶就是空清单）——上层据此区分
     * 「查了但零桶（ERP 不按批管理）」与「没查」。
     *
     * <p>集成未启用返回 <b>null</b>：那是「没问过 ERP」，绝不能退化成「每个物料零桶」
     * （M123 踩过：把「没启用」当成「已查询零桶」，结果所有领料事件的批号都被置空，
     * 本地的批次谱系与 ERP 实际出库批次从此对不上）。
     */
    @Override
    public java.util.Map<Long, List<ErpBatchSnapshot>> fetchAll(java.util.List<Long> materialIds, Long warehouseId) {
        if (!properties.isEnabled() || materialIds == null || materialIds.isEmpty()) {
            return null;
        }
        java.util.Map<Long, List<ErpBatchSnapshot>> result = new java.util.LinkedHashMap<>();
        Long targetWarehouse = warehouseId != null ? warehouseId : properties.getDefaultIssueWarehouseId();
        List<ErpBatchDto> views = client.fetchBatches(materialIds, targetWarehouse);
        for (ErpBatchSnapshot snapshot : toSnapshots(views, targetWarehouse, null)) {
            if (snapshot.getMaterialId() != null) {
                result.computeIfAbsent(snapshot.getMaterialId(), k -> new ArrayList<>()).add(snapshot);
            }
        }
        for (Long materialId : materialIds) {
            if (materialId != null) {
                result.putIfAbsent(materialId, new ArrayList<>());
            }
        }
        log.debug("ERP 批次批量拉取：物料 {} 个，批次数 {}", materialIds.size(),
                result.values().stream().mapToInt(List::size).sum());
        return result;
    }

    private List<ErpBatchSnapshot> toSnapshots(List<ErpBatchDto> views, Long targetWarehouse, Long fallbackMaterialId) {
        if (views == null || views.isEmpty()) {
            return List.of();
        }
        List<ErpBatchSnapshot> result = new ArrayList<>(views.size());
        for (ErpBatchDto view : views) {
            if (view.getBatchNo() == null || view.getBatchNo().isBlank()) {
                continue;
            }
            ErpBatchSnapshot snapshot = new ErpBatchSnapshot();
            // 单物料查询时 ERP 偶有不回 materialId 的情况，用入参兜底；批量时为 null 由调用方丢弃
            snapshot.setMaterialId(view.getMaterialId() == null ? fallbackMaterialId : view.getMaterialId());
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
        return result;
    }
}
