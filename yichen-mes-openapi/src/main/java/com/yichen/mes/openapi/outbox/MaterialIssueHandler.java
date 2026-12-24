package com.yichen.mes.openapi.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.service.MaterialCostRecorder;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.MaterialIssuedPayload;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import com.yichen.mes.openapi.service.FinishedCostRevaluator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * MATERIAL_ISSUED → ERP 领料出库。
 *
 * 按行推送（ERP 写接口一次只能一个物料），幂等键 MR:单号:行号。
 * 部分成功时整条事件仍标 FAILED 重试，已成功的行会被 ERP 幂等拦下，最终一致。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MaterialIssueHandler {

    private final ObjectMapper objectMapper;
    private final ErpOpenApiClient client;
    private final ErpIntegrationProperties properties;
    private final MaterialCostRecorder costRecorder;
    private final FinishedCostRevaluator costRevaluator;

    /**
     * @return 投递结果说明，用于日志追溯
     * @throws ErpCallException 失败时抛出，retryable 决定是否重试
     */
    public String handle(OutboxEvent event) {
        MaterialIssuedPayload payload = parse(event.getPayload());
        if (!StringUtils.hasText(payload.getIssueDocNo())) {
            throw new ErpCallException(-1, "Outbox 载荷缺少 issueDocNo", false);
        }
        if (payload.getLines() == null || payload.getLines().isEmpty()) {
            throw new ErpCallException(-1, "领料单 " + payload.getIssueDocNo() + " 没有明细行", false);
        }
        Long warehouseId = properties.getDefaultIssueWarehouseId();
        if (warehouseId == null) {
            throw new ErpCallException(-1, "未配置 yichen.mes.erp.default-issue-warehouse-id，无法出库", false);
        }

        List<String> bizNos = new ArrayList<>();
        int idempotentHits = 0;
        for (MaterialIssuedPayload.Line line : payload.getLines()) {
            if (line.getMaterialId() == null || line.getLineNo() == null) {
                throw new ErpCallException(-1, "领料单 " + payload.getIssueDocNo() + " 存在缺少物料或行号的明细", false);
            }
            BigDecimal quantity = line.getQuantity() == null ? BigDecimal.ZERO : line.getQuantity();
            if (quantity.compareTo(BigDecimal.ZERO) <= 0) {
                throw new ErpCallException(-1, "领料单 " + payload.getIssueDocNo() + " 行 " + line.getLineNo()
                        + " 数量必须大于 0", false);
            }

            StockWriteRequest request = new StockWriteRequest();
            request.setIdempotencyKey("MR:" + payload.getIssueDocNo() + ":" + line.getLineNo());
            request.setMaterialId(line.getMaterialId());
            request.setWarehouseId(warehouseId);
            request.setQuantity(quantity);
            // M67：批次与号都要带——不带批次 ERP 会按 FIFO 自挑，MES 页面写着 B-01、ERP 记着 B-02；
            // 不带号则序列号物料必被 10001 拒（既有缺陷，本里程碑一并修）
            request.setBatchNo(line.getBatchNo());
            request.setSerialNos(line.getSerialNos());
            request.setExternalNo(payload.getIssueDocNo());
            request.setRemark("MES 领料出库，工单 " + defaultString(payload.getWorkOrderDocNo())
                    + (StringUtils.hasText(line.getBatchNo()) ? "，批次 " + line.getBatchNo() : "")
                    + (StringUtils.hasText(line.getSerialNos())
                        ? "，序列号 " + line.getSerialNos() : ""));

            StockWriteResponse response = client.outbound(request);
            bizNos.add(response.getBizNo());
            if (response.isIdempotent()) {
                idempotentHits++;
            }
            // M21-B：把 ERP 过账金额落到领料行。成本回写失败不能拖垮库存投递——
            // 库存已经出库了，这里抛异常会让事件重试到 DEAD，金额还能用回填接口补
            recordCost(payload.getIssueDocNo(), line, response);
        }
        log.info("领料单 {} 出库成功：{} 行，bizNos={}，幂等命中 {} 行",
                payload.getIssueDocNo(), payload.getLines().size(), bizNos, idempotentHits);
        // M22-B：成本补齐后，若该工单的成品是按默认价暂估入库的，顺手纠正一次。
        // 内部已 try/catch 且只在「已完工 + 未归集 + 净额完整」时才真正发请求
        if (payload.getWorkOrderDocNo() != null) {
            costRevaluator.tryAutoRevalue(payload.getWorkOrderDocNo());
        }
        return "bizNos=" + bizNos + (idempotentHits > 0 ? "（幂等命中 " + idempotentHits + " 行）" : "");
    }

    /** 记已发成本：优先用载荷里的 issueLineId，老载荷按「单号 + 行号」反查 */
    private void recordCost(String issueDocNo, MaterialIssuedPayload.Line line, StockWriteResponse response) {
        try {
            Long lineId = line.getIssueLineId() != null
                    ? line.getIssueLineId() : costRecorder.resolveIssueLineId(issueDocNo, line.getLineNo());
            if (lineId == null) {
                log.warn("领料单 {} 行 {} 找不到领料行，成本未回写：costAmount={}",
                        issueDocNo, line.getLineNo(), response.getCostAmount());
                return;
            }
            costRecorder.recordIssuedCost(lineId, response.getCostAmount());
        } catch (Exception e) {
            log.warn("领料单 {} 行 {} 成本回写失败（可用回填接口补）：costAmount={}",
                    issueDocNo, line.getLineNo(), response.getCostAmount(), e);
        }
    }

    private String defaultString(String value) {
        return value == null ? "-" : value;
    }

    private MaterialIssuedPayload parse(String raw) {
        try {
            return objectMapper.readValue(raw, MaterialIssuedPayload.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "Outbox 载荷解析失败：" + e.getMessage(), false);
        }
    }
}
