package com.yichen.mes.execution.service;

import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * 工单材料成本归集（M22-A）：给 ERP 完工入库提供「这张工单实际耗用了多少钱的料」。
 *
 * 口径（见 ERP docs/finished-goods-material-cost-design.md）：
 *   - 净额 = Σ已发成本 − Σ已退成本，含倒冲与计划外领料；
 *   - 报废**不冲减**：报废的料已消耗，其成本要从成品成本里体现，不能凭空消失；
 *   - 存在「有实发量但金额为 0」的行 → 成本未回填，整单判定不完整，**不传金额**。
 *     半截账比暂估更危险：账面上看着有成本，实际少算了那几行，没人会发现。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkOrderMaterialCostCalculator {

    private final MaterialIssueLineMapper lineMapper;

    /**
     * @param netAmount     材料成本净额；不完整时为 null（调用方不得按 0 入账）
     * @param complete      true = 可以按此金额给成品定价
     * @param unfilledLines 成本未回填的行数（>0 即不完整）
     * @param note          判定说明，写日志与排查用
     */
    public record Result(BigDecimal netAmount, boolean complete, int unfilledLines, String note) {
    }

    public Result evaluate(WorkOrder order) {
        if (order == null || order.getId() == null) {
            return new Result(null, false, 0, "工单为空");
        }
        int unfilled = lineMapper.countUncostedLines(order.getId());
        if (unfilled > 0) {
            return new Result(null, false, unfilled,
                    "工单 " + order.getDocNo() + " 有 " + unfilled + " 行领料成本未回填");
        }
        BigDecimal net = lineMapper.sumNetCostByWorkOrder(order.getId());
        if (net == null || net.compareTo(BigDecimal.ZERO) <= 0) {
            return new Result(null, false, 0,
                    "工单 " + order.getDocNo() + " 材料成本净额为 " + (net == null ? "空" : net.toPlainString())
                            + "（无领料或已全额退回）");
        }
        return new Result(net, true, 0, "工单 " + order.getDocNo() + " 材料成本 " + net.toPlainString());
    }
}
