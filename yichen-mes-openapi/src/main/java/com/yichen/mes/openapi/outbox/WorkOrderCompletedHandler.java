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
        BigDecimal producedQty = payload.getProducedQty() == null ? BigDecimal.ZERO : payload.getProducedQty();
        // M120-D2：末工序委外的工单，产成品已经由 ERP 委外收货入过库，这里只入「自制那部分」。
        // WorkOrder.producedQty 仍是末工序合格数这个事实，扣减只发生在本 handler，报表口径不漂。
        BigDecimal subcontractReceived = payload.getSubcontractReceivedQty() == null
                ? BigDecimal.ZERO : payload.getSubcontractReceivedQty();
        if (producedQty.compareTo(BigDecimal.ZERO) <= 0) {
            // 老口径：没报工就没有产出，不入库也不发事件（先于仓库配置校验，缺配置不该拦成 DEAD）
            log.warn("工单 {} 产出数量为 0，跳过 ERP 入库", payload.getDocNo());
            return "产出数量为 0，跳过入库";
        }
        BigDecimal quantity = producedQty.subtract(subcontractReceived);
        if (quantity.compareTo(BigDecimal.ZERO) <= 0) {
            // 整单委外：产出 10、委外已收 10 → 不再入库，也不发事件给 ERP（否则同一批成品双入账）
            log.info("工单 {} 产出 {} 已全部由委外收货入库（已收 {}），跳过 MES 完工入库",
                    payload.getDocNo(), producedQty.toPlainString(), subcontractReceived.toPlainString());
            return "产出已全部由委外收货入库（已收 " + subcontractReceived.toPlainString() + "），跳过重复入库";
        }
        // 仓库配置只在真要入库时才需要：整单委外在这里已早退，缺配置不该把它拦成 DEAD。
        Long warehouseId = properties.getDefaultWarehouseId();
        if (warehouseId == null) {
            throw new ErpCallException(-1, "未配置 yichen.mes.erp.default-warehouse-id，无法入库", false);
        }
        if (subcontractReceived.signum() > 0) {
            log.info("工单 {} 产出 {} 中 {} 已由委外收货入库，本次只入自制部分 {}",
                    payload.getDocNo(), producedQty.toPlainString(), subcontractReceived.toPlainString(),
                    quantity.toPlainString());
        }

        StockWriteRequest request = new StockWriteRequest();
        request.setIdempotencyKey("WO:" + payload.getDocNo() + ":FIN");
        request.setMaterialId(payload.getProductMaterialId());
        request.setWarehouseId(warehouseId);
        request.setQuantity(quantity);
        // M22-A：有归集好的材料成本就让 ERP 按实际耗用定价；未归集时退回默认价暂估并留痕，
        // 绝不传 0（0 会把成品成本打成 0，比暂估更糟）
        boolean materialSettled = !Boolean.TRUE.equals(payload.getCostPending())
                && payload.getMaterialCostAmount() != null
                && payload.getMaterialCostAmount().compareTo(BigDecimal.ZERO) > 0;
        if (!materialSettled) {
            // M22-C-1：材料没算出来时**人工也不单独入账**。分项缺失在 ERP 是按 0 相加定价的，
            // 「材料 0 + 人工 60」会把成品成本系统性打低，与 M22-A「没算出来不能当 0 传」同一条原则。
            // 整单按默认价暂估，材料回填后自动重估会把人工一起补进来（目标金额 = 材料 + 人工）
            log.warn("工单 {} 材料成本未归集，本次按默认价 {} 暂估入库（人工 {} / 费用 {} 待重估时一并补入）",
                    payload.getDocNo(), properties.getDefaultInboundPrice(),
                    amountOrDash(payload.getLaborCostAmount()), amountOrDash(payload.getOverheadCostAmount()));
            request.setPrice(properties.getDefaultInboundPrice());
        } else {
            request.setMaterialCostAmount(payload.getMaterialCostAmount());
            request.setLaborCostAmount(payload.getLaborCostAmount());
            // M22-C-2：制造费用（人工 × 附加率），未分摊时为 null，ERP 侧按缺失分项不参与合价
            request.setOverheadCostAmount(payload.getOverheadCostAmount());
            // M59-A：报工工时随入库一起落库，工单成本表要按工时展示与分配
            request.setLaborMinutes(payload.getLaborMinutes());
        }
        request.setExternalNo(payload.getDocNo());
        request.setQualityStatus(payload.getQualityStatus());
        request.setInspectionNo(payload.getInspectionNo());
        // M16：产出批次真正落到 ERP 库存行（此前只写进 remark，库存一律落 DEFAULT）
        request.setBatchNo(payload.getProductBatchNo());
        // M17：只报生产日期，失效日期由 ERP 按物料保质期推算（主数据归 ERP，MES 不存第二份规则）
        request.setProductionDate(payload.getCompletedDate());
        // M66：成品序列号原样透传给 ERP（它是唯一权威，按号建 qty=1 的批次桶 + 建序列号档案）。
        // 个数不符由 ERP 拒收 → outbox 置 DEAD 人工重投，工单保持 COMPLETED 不回滚（设计 D6）
        request.setSerialNos(payload.getSerialNos());
        request.setRemark("MES 工单完工入库（产出 " + producedQty.stripTrailingZeros().toPlainString()
                + "，委外已收 " + subcontractReceived.stripTrailingZeros().toPlainString() + "）"
                + (StringUtils.hasText(payload.getProductBatchNo())
                ? "，批次 " + payload.getProductBatchNo() : ""));

        StockWriteResponse response = client.inbound(request);
        // M22-B：把「入库单号 / 已落定金额」记回工单，供之后判断要不要重估
        recordFinishedCost(payload.getDocNo(), response, request.getMaterialCostAmount(),
                request.getLaborCostAmount(), payload.getLaborMinutes(),
                request.getOverheadCostAmount());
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
        recordFinishedCost(workOrderDocNo, response, materialCost, null, null, null);
    }

    /**
     * 记完工入库单号；本次若已按工单成本定价，同时把金额写进 finished_cost_amount。
     * 人工单独落 labor_cost_amount / labor_minutes（M22-C-1），与成品金额分开存：
     * 重估时需要「材料 + 人工」重新合计，只有总额是算不回来的。
     */
    private void recordFinishedCost(String workOrderDocNo, StockWriteResponse response, BigDecimal materialCost,
                                    BigDecimal laborCost, Integer laborMinutes, BigDecimal overheadCost) {
        try {
            var update = Wrappers.<WorkOrder>lambdaUpdate()
                    .set(WorkOrder::getFinishedInboundNo, response.getBizNo())
                    .eq(WorkOrder::getDocNo, workOrderDocNo);
            if (positive(materialCost) || positive(laborCost) || positive(overheadCost)) {
                if (response.getCostAmount() != null) {
                    update.set(WorkOrder::getFinishedCostAmount, response.getCostAmount());
                }
            }
            if (positive(laborCost)) {
                update.set(WorkOrder::getLaborCostAmount, laborCost);
                if (laborMinutes != null) {
                    update.set(WorkOrder::getLaborMinutes, laborMinutes);
                }
            }
            // 分项各存各的：重估时要「材料 + 人工 + 费用」重新合计，只有总额是算不回来的
            if (positive(overheadCost)) {
                update.set(WorkOrder::getOverheadCostAmount, overheadCost);
            }
            workOrderMapper.update(null, update);
        } catch (Exception e) {
            log.warn("工单 {} 完工入库成功，但回写 finished_inbound_no 失败：{}", workOrderDocNo, e.getMessage(), e);
        }
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.compareTo(BigDecimal.ZERO) > 0;
    }

    private static String amountOrDash(BigDecimal value) {
        return value == null ? "—" : value.stripTrailingZeros().toPlainString();
    }

    private WorkOrderCompletedPayload parse(String raw) {
        try {
            return objectMapper.readValue(raw, WorkOrderCompletedPayload.class);
        } catch (Exception e) {
            throw new ErpCallException(-1, "Outbox 载荷解析失败：" + e.getMessage(), false);
        }
    }
}
