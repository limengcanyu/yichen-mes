package com.yichen.mes.openapi.adapter;

import com.yichen.mes.execution.stock.MaterialInTransitDatedPort;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpInTransitBucketDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 采购在途分档适配器（M24-F）：把执行域的分档端口接到 ERP 新接口。
 *
 * <p>异常<b>不吞</b>：调用方要靠「抛没抛」决定要不要回退汇总口径并标记降级；
 * 这里吞掉会让 MRP 安静地少算缺口。**「集成未启用」也必须抛**——
 * 返回空列表等于告诉调用方「确实一件在途都没有」，采购件会被静默清零、重复下单。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ErpMaterialInTransitDatedAdapter implements MaterialInTransitDatedPort {

    private final ErpIntegrationProperties properties;
    private final ErpOpenApiClient client;

    @Override
    public List<InTransitBucket> inTransitBuckets(List<Long> materialIds) {
        if (!properties.isEnabled()) {
            throw new IllegalStateException("ERP 集成未启用，无法查询采购在途分档");
        }
        if (materialIds == null || materialIds.isEmpty()) {
            return List.of();
        }
        List<ErpInTransitBucketDto> views = client.fetchInTransitDated(materialIds);
        List<InTransitBucket> result = new ArrayList<>(views.size());
        for (ErpInTransitBucketDto view : views) {
            if (view.getMaterialId() == null || view.getQty() == null) {
                continue;
            }
            result.add(new InTransitBucket(view.getMaterialId(), view.getDueDate(), view.getQty()));
        }
        return result;
    }
}
