package com.yichen.mes.openapi.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.dto.QualityReleaseRequest;
import com.yichen.mes.openapi.dto.QualityReleaseResponse;
import com.yichen.mes.openapi.dto.InspectionDecidedPayload;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * INSPECTION_DECIDED → ERP 质检判定回写（M15）。
 *
 * <p>幂等键按检验单号生成：同一张检验单只放行一次；复检是新检验单，天然允许再放一次。
 * ERP 判断「已在目标状态 / 无入库流水」时返回 skipped，这里按成功处理（记 SENT），
 * 只把跳过原因写进 last_error 便于运营核对——这种结果重试多少次都一样。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InspectionDecidedHandler {

    private final ObjectMapper objectMapper;
    private final ErpOpenApiClient client;

    /**
     * @return 投递结果说明，用于日志与 last_error 追溯
     * @throws ErpCallException 失败时抛出，retryable 决定是否重试
     */
    public String handle(OutboxEvent event) {
        InspectionDecidedPayload payload = parse(event.getPayload());
        if (!StringUtils.hasText(payload.getInspectionNo())) {
            throw new ErpCallException(-1, "Outbox 载荷缺少 inspectionNo", false);
        }
        if (!StringUtils.hasText(payload.getWorkOrderDocNo())) {
            throw new ErpCallException(-1, "检验单 " + payload.getInspectionNo() + " 没有关联工单号，无法回写", false);
        }
        if (!StringUtils.hasText(payload.getDecision())) {
            throw new ErpCallException(-1, "检验单 " + payload.getInspectionNo() + " 缺少判定结果", false);
        }

        QualityReleaseRequest request = new QualityReleaseRequest();
        request.setIdempotencyKey("UD:" + payload.getInspectionNo());
        request.setExternalNo(payload.getWorkOrderDocNo());
        request.setInspectionNo(payload.getInspectionNo());
        request.setDecision(payload.getDecision());
        request.setRemark("MES 检验单确认回写");

        QualityReleaseResponse response = client.releaseQuality(request);
        if (response.isSkipped()) {
            log.info("检验单 {} 判定 {} 无需变动库存：{}",
                    payload.getInspectionNo(), payload.getDecision(), response.getReason());
            return "skipped: " + response.getReason();
        }
        log.info("检验单 {} 判定 {} 已搬库存：{} {}→{} 数量 {}，单号 {}",
                payload.getInspectionNo(), payload.getDecision(),
                response.getFromStatus(), response.getToStatus(), response.getQuantity(), response.getBizNo());
        return "bizNo=" + response.getBizNo() + ", " + response.getFromStatus() + "→" + response.getToStatus()
                + ", qty=" + response.getQuantity()
                + (response.isIdempotent() ? "（幂等命中）" : "");
    }

    private InspectionDecidedPayload parse(String raw) {
        try {
            return objectMapper.readValue(raw, InspectionDecidedPayload.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "Outbox 载荷解析失败：" + e.getMessage(), false);
        }
    }
}
