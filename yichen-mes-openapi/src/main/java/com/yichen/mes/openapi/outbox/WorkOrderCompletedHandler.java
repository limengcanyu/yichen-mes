package com.yichen.mes.openapi.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import com.yichen.mes.openapi.dto.WorkOrderCompletedPayload;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;

/**
 * WO_COMPLETED → ERP 完工入库。
 *
 * 幂等键按「工单号 + 动作」生成，保证同一工单重复投递不会重复入库；
 * 工单数量被修改后重投会命中 ERP 40001（幂等冲突），由投递器置 DEAD 并留痕。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkOrderCompletedHandler {

    private final ObjectMapper objectMapper;
    private final ErpOpenApiClient client;
    private final ErpIntegrationProperties properties;
    private final WorkOrderMapper workOrderMapper;

    /**
     * @return 投递结果说明，用于日志追溯
     * @throws ErpCallException 失败时抛出，retryable 决定是否重试
     */
    public String handle(OutboxEvent event) {
        WorkOrderCompletedPayload payload = parse(event.getPayload());
        if (!StringUtils.hasText(payload.getDocNo())) {
            throw new ErpCallException(-1, "Outbox 载荷缺少 docNo", false);
        }
        if (payload.getProductMaterialId() == null) {
            throw new ErpCallException(-1, "工单 " + payload.getDocNo() + " 缺少产出物料，无法入库", false);
        }
        Long warehouseId = properties.getDefaultWarehouseId();
        if (warehouseId == null) {
            throw new ErpCallException(-1, "未配置 yichen.mes.erp.default-warehouse-id，无法入库", false);
        }
        BigDecimal quantity = payload.getProducedQty() == null ? BigDecimal.ZERO : payload.getProducedQty();
        if (quantity.compareTo(BigDecimal.ZERO) <= 0) {
            log.warn("工单 {} 产出数量为 0，跳过 ERP 入库", payload.getDocNo());
            return "产出数量为 0，跳过入库";
        }

        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey("WO:" + payload.getDocNo() + ":FIN");
        request.setMaterialId(payload.getProductMaterialId());
        request.setWarehouseId(warehouseId);
        request.setQuantity(quantity);
        // M22-A：有归集好的材料成本就让 ERP 按实际耗用定价；未归集时退回默认价暂估并留痕，
        // 绝不传 0（0 会把成品成本打成 0，比暂估更糟）
        if (Boolean.TRUE.equals(payload.getCostPending())) {
            log.warn("工单 {} 材料成本未归集，本次按默认价 {} 暂估入库",
                    payload.getDocNo(), properties.getDefaultInboundPrice());
        } else if (payload.getMaterialCostAmount() != null
                && payload.getMaterialCostAmount().compareTo(BigDecimal.ZERO) > 0) {
            request.setMaterialCostAmount(payload.getMaterialCostAmount());
        } else {
            log.warn("工单 {} 完工载荷没有材料成本金额，按默认价 {} 暂估入库",
                    payload.getDocNo(), properties.getDefaultInboundPrice());
        }
        if (request.getMaterialCostAmount() == null) {
            request.setPrice(properties.getDefaultInboundPrice());
        }
        request.setExternalNo(payload.getDocNo());
        request.setQualityStatus(payload.getQualityStatus());
        request.setInspectionNo(payload.getInspectionNo());
        // M16：产出批次真正落到 ERP 库存行（此前只写进 remark，库存一律落 DEFAULT）
        request.setBatchNo(payload.getProductBatchNo());
        // M17：只报生产日期，失效日期由 ERP 按物料保质期推算（主数据归 ERP，MES 不存第二份规则）
        request.setProductionDate(payload.getCompletedDate());
        request.setRemark("MES 工单完工入库" + (StringUtils.hasText(payload.getProductBatchNo())
                ? "，批次 " + payload.getProductBatchNo() : ""));

        StockWriteResponse response = client.inbound(request);
        // M22-B：把「入库单号 / 已落定金额」记回工单，供之后判断要不要重估
        recordFinishedCost(payload.getDocNo(), response, request.getMaterialCostAmount());
        log.info("工单 {} 完工入库成功：bizNo={}, qty={}, balance={}, idempotent={}",
                payload.getDocNo(), response.getBizNo(), quantity,
                response.getBalanceQty(), response.isIdempotent());
        return "bizNo=" + response.getBizNo() + ", balanceQty=" + response.getBalanceQty()
                + (response.isIdempotent() ? "（幂等命中）" : "");
    }

    /**
     * 记完工入库单号；本次若已按材料成本定价，同时把金额写进 finished_cost_amount。
     *
     * <p>暂估（默认价）时刻意不写金额：NULL 表示「成本还没算准」，M22-B 的重估会据此择机纠正。
     * 回写失败只 WARN —— 库存已经入账，不能因为本地字段没写就重投一次入库。
     */
    private void recordFinishedCost(String workOrderDocNo, StockWriteResponse response, BigDecimal materialCost) {
        try {
            var update = Wrappers.<WorkOrder>lambdaUpdate()
                    .set(WorkOrder::getFinishedInboundNo, response.getBizNo())
                    .eq(WorkOrder::getDocNo, workOrderDocNo);
            if (materialCost != null && materialCost.compareTo(BigDecimal.ZERO) > 0
                    && response.getCostAmount() != null) {
                update.set(WorkOrder::getFinishedCostAmount, response.getCostAmount());
            }
            workOrderMapper.update(null, update);
        } catch (Exception e) {
            log.warn("工单 {} 完工入库成功，但回写 finished_inbound_no 失败：{}", workOrderDocNo, e.getMessage(), e);
        }
    }

    private WorkOrderCompletedPayload parse(String raw) {
        try {
            return objectMapper.readValue(raw, WorkOrderCompletedPayload.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "Outbox 载荷解析失败：" + e.getMessage(), false);
        }
    }
}
