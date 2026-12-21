package com.yichen.mes.openapi.adapter;

import com.yichen.mes.execution.procurement.RequisitionProgress;
import com.yichen.mes.execution.procurement.RequisitionProgressPort;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpRequisitionProgress;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 采购执行进度回查适配器：把执行域的端口接到 ERP 读接口。
 *
 * <p>与推送不同，这是可降级的只读查询：调用失败只把异常抛给服务层标「状态未知」，
 * 不弹错误提示、不影响列表。未启用集成时直接返回空（等同 Noop）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ErpRequisitionProgressAdapter implements RequisitionProgressPort {

    private final ErpIntegrationProperties properties;
    private final ErpOpenApiClient client;

    @Override
    public Map<String, RequisitionProgress> fetch(List<String> docNos) {
        if (!properties.isEnabled()) {
            return Map.of();
        }
        List<ErpRequisitionProgress> views = client.fetchRequisitionProgress(docNos);
        Map<String, RequisitionProgress> result = new LinkedHashMap<>();
        for (ErpRequisitionProgress view : views) {
            if (view.getDocNo() == null) {
                continue;
            }
            result.put(view.getDocNo(), new RequisitionProgress(
                    view.getDocNo(), view.getStatus(), view.getOrderNo(), view.getOrderStatus(),
                    view.getRequestedQty(), view.getConvertedQty(), view.getRemainingQty(),
                    view.getReceivedQty(), view.getClosed(),
                    view.getApprovalStatus(), view.getRuleName(),
                    view.getCurrentStep(), view.getTotalSteps(), view.getRejectReason()));
        }
        return result;
    }
}
