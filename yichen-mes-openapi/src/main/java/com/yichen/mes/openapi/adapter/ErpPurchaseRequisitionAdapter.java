package com.yichen.mes.openapi.adapter;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.procurement.PurchaseRequisitionPort;
import com.yichen.mes.execution.procurement.RequisitionPushCommand;
import com.yichen.mes.execution.procurement.RequisitionPushLine;
import com.yichen.mes.execution.procurement.RequisitionPushResult;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpRequisitionRequest;
import com.yichen.mes.openapi.dto.ErpRequisitionResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 请购单推送适配器：把执行域的端口接到 ERP 开放平台写接口。
 *
 * <p>与结存查询不同，这是写动作：失败必须让人看见，所以把传输错误翻译成
 * {@link BusinessException}（ERP_UNAVAILABLE / ERP_AUTH_FAILED / 参数类原样透传），不静默吞掉。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ErpPurchaseRequisitionAdapter implements PurchaseRequisitionPort {

    private final ErpIntegrationProperties properties;
    private final ErpOpenApiClient client;

    @Override
    public RequisitionPushResult push(RequisitionPushCommand command) {
        if (!properties.isEnabled()) {
            throw new BusinessException(ErrorCode.ERP_UNAVAILABLE,
                    "未启用 ERP 集成（yichen.mes.erp.enabled=false），无法生成采购申请");
        }

        ErpRequisitionRequest request = new ErpRequisitionRequest();
        request.setIdempotencyKey(command.getIdempotencyKey());
        request.setExternalNo(command.getExternalNo());
        request.setRequestDate(command.getRequestDate());
        request.setRemark(command.getRemark());
        List<ErpRequisitionRequest.Line> lines = new ArrayList<>();
        for (RequisitionPushLine line : command.getLines()) {
            ErpRequisitionRequest.Line target = new ErpRequisitionRequest.Line();
            target.setMaterialId(line.getMaterialId());
            target.setQuantity(line.getQuantity());
            target.setDeliveryDate(line.getDeliveryDate());
            target.setPrice(line.getPrice());
            target.setRemark(line.getRemark());
            lines.add(target);
        }
        request.setLines(lines);

        try {
            ErpRequisitionResponse response = client.pushRequisition(request);
            RequisitionPushResult result = new RequisitionPushResult();
            result.setBizNo(response.getBizNo());
            result.setExternalNo(response.getExternalNo());
            result.setStatus(response.getStatus());
            result.setLineCount(response.getLineCount());
            result.setTotalAmount(response.getTotalAmount());
            result.setIdempotent(Boolean.TRUE.equals(response.getIdempotent()));
            return result;
        } catch (ErpCallException e) {
            log.warn("推送 ERP 请购单失败, docNo={}, code={}, err={}",
                    command.getDocNo(), e.getCode(), e.getMessage());
            throw new BusinessException(mapError(e), "推送 ERP 请购单失败：" + e.getMessage());
        }
    }

    /** 401/403 → 认证失败；其余按 ERP 不可用，参数类（10001 等）原样透出便于排错 */
    private ErrorCode mapError(ErpCallException e) {
        String message = e.getMessage() == null ? "" : e.getMessage();
        if (message.contains("401") || message.contains("403") || message.contains("签名")) {
            return ErrorCode.ERP_AUTH_FAILED;
        }
        return ErrorCode.ERP_UNAVAILABLE;
    }
}
