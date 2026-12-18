package com.yichen.mes.execution.service;

import com.yichen.mes.execution.config.CostProperties;
import com.yichen.mes.execution.dto.LaborCostRow;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.WorkReportMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 工单人工成本归集（M22-C-1）：给 ERP 完工入库提供「这张工单耗了多少工钱」。
 *
 * <p>口径（见 docs/labor-overhead-cost-design.md）：
 * <ul>
 *   <li>人工 = Σ(报工工时 ÷ 60 × 工序费率)，费率取「工序 → 全局默认 → 不计」三档；</li>
 *   <li>工时是选填字段，缺工时只提示（{@code missingCount}），**不判成本不完整、不阻断入库**；</li>
 *   <li>与材料不同：材料少算一半是错账，人工少算可以在补报工时后重估补回来。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkOrderLaborCostCalculator {

    private final WorkReportMapper reportMapper;
    private final CostProperties costProperties;

    /**
     * @param amount        人工成本（四位）；0 表示这张工单没有可折算的工时或费率
     * @param minutes       有效报工工时（分钟）
     * @param missingCount  报工时未填工时的次数
     * @param unratedMinutes 有工时但费率为 0 的分钟数
     */
    public record Result(BigDecimal amount, int minutes, int missingCount, int unratedMinutes) {

        public boolean hasCost() {
            return amount != null && amount.compareTo(BigDecimal.ZERO) > 0;
        }

        /** 给日志/前端看的一句话：说清「为什么人工是 0」 */
        public String note(String docNo) {
            if (hasCost()) {
                return "工单 " + docNo + " 人工成本 " + amount.toPlainString()
                        + "（" + minutes + " 分钟）";
            }
            if (minutes == 0) {
                return "工单 " + docNo + " 没有有效报工工时，人工成本为 0";
            }
            return "工单 " + docNo + " 有 " + minutes + " 分钟报工，但工序与全局费率都是 0，人工成本为 0";
        }
    }

    public Result evaluate(WorkOrder order) {
        if (order == null || order.getId() == null) {
            return new Result(BigDecimal.ZERO, 0, 0, 0);
        }
        BigDecimal defaultRate = costProperties.getDefaultLaborRate() == null
                ? BigDecimal.ZERO : costProperties.getDefaultLaborRate();
        LaborCostRow row = reportMapper.aggregateLabor(order.getId(), defaultRate);
        if (row == null) {
            return new Result(BigDecimal.ZERO, 0, 0, 0);
        }
        BigDecimal amount = row.getAmount() == null ? BigDecimal.ZERO
                : row.getAmount().setScale(4, RoundingMode.HALF_UP);
        int minutes = row.getMinutes() == null ? 0 : row.getMinutes();
        int missing = row.getMissingCount() == null ? 0 : row.getMissingCount();
        int unrated = row.getUnratedMinutes() == null ? 0 : row.getUnratedMinutes();
        return new Result(amount, minutes, missing, unrated);
    }
}
