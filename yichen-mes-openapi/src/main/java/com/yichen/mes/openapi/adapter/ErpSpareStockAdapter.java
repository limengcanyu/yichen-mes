package com.yichen.mes.openapi.adapter;

import com.yichen.mes.base.service.SpareStockPort;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 备件出库适配器（M40）：把 ERP 的 {@code /open/v1/inventory/outbound} 接到 base 的 {@code SpareStockPort}。
 *
 * <p>与「结存查询」类的适配器不同，这里的失败**必须往上抛**：备件领用没有本地库存兜底，
 * 静默成功就是「账面领了、库里没动」。ERP 的原始报错（如「库存不足，可用 0」）原样带出给用户看。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ErpSpareStockAdapter implements SpareStockPort {

    private final ErpIntegrationProperties properties;
    private final ErpOpenApiClient client;

    @Override
    public SpareStockResult issue(SpareStockRequest request) {
        if (!properties.isEnabled()) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "未启用 ERP 集成（yichen.mes.erp.enabled=false），无法出库备件");
        }
        Long warehouseId = properties.getDefaultSpareWarehouseId() != null
                ? properties.getDefaultSpareWarehouseId() : properties.getDefaultIssueWarehouseId();
        if (warehouseId == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "未配置 yichen.mes.erp.default-spare-warehouse-id（或 default-issue-warehouse-id），无法出库备件");
        }

        StockWriteRequest write = new StockWriteRequest();
        write.setIdempotencyKey(request.idempotencyKey());
        write.setMaterialId(request.materialId());
        write.setWarehouseId(warehouseId);
        write.setQuantity(request.quantity());
        write.setExternalNo(request.externalNo());
        write.setRemark(request.remark());

        try {
            StockWriteResponse response = client.outbound(write);
            return new SpareStockResult(response.getBizNo(), response.getUnitCost(),
                    response.getCostAmount(), response.isIdempotent());
        } catch (ErpCallException e) {
            log.warn("ERP 备件出库失败：key={} materialId={} retryable={} err={}",
                    request.idempotencyKey(), request.materialId(), e.isRetryable(), e.getMessage());
            // retryable 只影响措辞：业务拒绝（库存不足/仓库不存在）重试也没用，要人去补货
            throw new BusinessException(e.isRetryable() ? ErrorCode.ERP_UNAVAILABLE : ErrorCode.SYSTEM_ERROR,
                    "ERP 出库失败：" + e.getMessage());
        }
    }
}
