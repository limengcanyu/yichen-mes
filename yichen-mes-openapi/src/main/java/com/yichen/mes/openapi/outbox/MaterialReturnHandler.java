package com.yichen.mes.openapi.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.service.MaterialCostRecorder;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.MaterialReturnedPayload;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * MATERIAL_RETURNED → ERP 反向入库（领料红冲 / 退料）。
 *
 * 与出库处理器对称：按行推送，幂等键 MR:单号:行号:RET（与出库键不同，重投不会互相顶掉）。
 * 不传 price：MES 不知道 ERP 成本，ERP 侧未传价格时沿用当前结存成本，避免按 0 入账稀释移动加权成本。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MaterialReturnHandler {

    private final ObjectMapper objectMapper;
    private final ErpOpenApiClient client;
    private final ErpIntegrationProperties properties;
    private final MaterialCostRecorder costRecorder;

    public String handle(OutboxEvent event) {
        MaterialReturnedPayload payload = parse(event.getPayload());
        if (!StringUtils.hasText(payload.getIssueDocNo())) {
            throw new ErpCallException(-1, "Outbox 载荷缺少 issueDocNo", false);
        }
        if (payload.getLines() == null || payload.getLines().isEmpty()) {
            throw new ErpCallException(-1, "红冲载荷 " + payload.getIssueDocNo() + " 没有明细行", false);
        }
        Long warehouseId = properties.getDefaultIssueWarehouseId();
        if (warehouseId == null) {
            throw new ErpCallException(-1, "未配置 yichen.mes.erp.default-issue-warehouse-id，无法退料入库", false);
        }

        List<String> bizNos = new ArrayList<>();
        int idempotentHits = 0;
        for (MaterialReturnedPayload.Line line : payload.getLines()) {
            if (line.getMaterialId() == null || line.getLineNo() == null) {
                throw new ErpCallException(-1, "红冲载荷 " + payload.getIssueDocNo() + " 存在缺少物料或行号的明细", false);
            }
            BigDecimal quantity = line.getQuantity() == null ? BigDecimal.ZERO : line.getQuantity();
            if (quantity.compareTo(BigDecimal.ZERO) <= 0) {
                throw new ErpCallException(-1, "红冲载荷 " + payload.getIssueDocNo() + " 行 " + line.getLineNo()
                        + " 数量必须大于 0", false);
            }

            StockWriteRequest request = new StockWriteRequest();
            request.setIdempotencyKey("MR:" + payload.getIssueDocNo() + ":" + line.getLineNo() + ":RET");
            request.setMaterialId(line.getMaterialId());
            request.setWarehouseId(warehouseId);
            request.setQuantity(quantity);
            // M67：退料入库同样要逐件给号（ERP 按号把 qty=1 的桶加回去）
            request.setBatchNo(line.getBatchNo());
            request.setSerialNos(line.getSerialNos());
            request.setExternalNo(payload.getIssueDocNo());
            // 带原领料单号：ERP 按原发料成本回冲，结存成本在这期间变过也不会灌入价差
            request.setSourceBizNo(sourceIssueDocNo(payload));
            // price 仍留空：退料成本由 ERP 依据原出库单价推算，MES 不猜成本
            String origin = sourceIssueDocNo(payload);
            boolean isReversal = origin.equals(payload.getIssueDocNo());
            request.setRemark((isReversal ? "MES 领料红冲" : "MES 退料（原领料单 " + origin + "）")
                    + "，工单 " + defaultString(payload.getWorkOrderDocNo())
                    + (StringUtils.hasText(line.getBatchNo()) ? "，批次 " + line.getBatchNo() : "")
                    + (StringUtils.hasText(line.getSerialNos()) ? "，序列号 " + line.getSerialNos() : ""));

            StockWriteResponse response = client.inbound(request);
            bizNos.add(response.getBizNo());
            if (response.isIdempotent()) {
                idempotentHits++;
            }
            // M21-B：退料金额累加到**原领料行**（同一次退料重投会命中 ERP 幂等，
            // 但金额仍会重复累加——所以重投前先看幂等命中，命中就不再加）
            if (!response.isIdempotent()) {
                recordCost(payload, line, response);
            }
        }
        log.info("领料单 {} 红冲入库成功：{} 行，bizNos={}，幂等命中 {} 行",
                payload.getIssueDocNo(), payload.getLines().size(), bizNos, idempotentHits);
        return "bizNos=" + bizNos + (idempotentHits > 0 ? "（幂等命中 " + idempotentHits + " 行）" : "");
    }

    /**
     * 记已退成本。**幂等命中不累加**：ERP 回放的是首次金额，再加一次就翻倍了。
     * 回写失败不阻断投递（可用回填接口补）。
     */
    private void recordCost(MaterialReturnedPayload payload, MaterialReturnedPayload.Line line,
                            StockWriteResponse response) {
        try {
            Long lineId = line.getIssueLineId() != null
                    ? line.getIssueLineId()
                    : costRecorder.resolveIssueLineIdFromReturn(payload.getIssueDocNo(), line.getLineNo());
            if (lineId == null) {
                log.warn("退料单 {} 行 {} 找不到原领料行，成本未回写：costAmount={}",
                        payload.getIssueDocNo(), line.getLineNo(), response.getCostAmount());
                return;
            }
            costRecorder.addReturnedCost(lineId, response.getCostAmount());
        } catch (Exception e) {
            log.warn("退料单 {} 行 {} 成本回写失败（可用回填接口补）：costAmount={}",
                    payload.getIssueDocNo(), line.getLineNo(), response.getCostAmount(), e);
        }
    }

    /** 旧载荷没有 sourceIssueDocNo：按红冲语义回落到 issueDocNo 本身 */
    private String sourceIssueDocNo(MaterialReturnedPayload payload) {
        return StringUtils.hasText(payload.getSourceIssueDocNo())
                ? payload.getSourceIssueDocNo() : payload.getIssueDocNo();
    }

    private String defaultString(String value) {
        return value == null ? "-" : value;
    }

    private MaterialReturnedPayload parse(String raw) {
        try {
            return objectMapper.readValue(raw, MaterialReturnedPayload.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "Outbox 载荷解析失败：" + e.getMessage(), false);
        }
    }
}
