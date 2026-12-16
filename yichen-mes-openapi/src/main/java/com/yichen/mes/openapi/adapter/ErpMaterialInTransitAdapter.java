package com.yichen.mes.openapi.adapter;

import com.yichen.mes.execution.stock.MaterialInTransitPort;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpInTransitDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 采购在途适配器：把执行域的端口接到 ERP 读接口。
 *
 * <p>异常<b>不吞</b>：调用方要靠「抛没抛」区分「查不到」和「确实没有在途」，
 * 吞掉会让页面把在途当 0、重复下采购单。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ErpMaterialInTransitAdapter implements MaterialInTransitPort {

    private final ErpIntegrationProperties properties;
    private final ErpOpenApiClient client;

    @Override
    public Map<Long, BigDecimal> inTransit(List<Long> materialIds) {
        if (!properties.isEnabled() || materialIds == null || materialIds.isEmpty()) {
            return Map.of();
        }
        List<ErpInTransitDto> views = client.fetchInTransit(materialIds);
        Map<Long, BigDecimal> result = new LinkedHashMap<>();
        for (ErpInTransitDto view : views) {
            if (view.getMaterialId() == null || view.getInTransitQty() == null) {
                continue;
            }
            result.put(view.getMaterialId(), view.getInTransitQty());
        }
        return result;
    }
}
