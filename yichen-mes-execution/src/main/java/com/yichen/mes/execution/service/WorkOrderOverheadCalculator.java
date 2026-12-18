package com.yichen.mes.execution.service;

import com.yichen.mes.execution.config.CostProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 工单制造费用归集（M22-C-2）：把「车间管理费」按人工基数摊到这张工单上。
 *
 * <p>口径（见 docs/labor-overhead-cost-design.md §2）：
 * <ul>
 *   <li>制造费用 = 人工成本 × 附加率（{@code yichen.mes.cost.overhead-rate}，默认 0）；</li>
 *   <li><b>基数锁死为人工</b>，不与材料挂钩：车间管理费本质上是「人管出来的」，
 *       按料分摊会让贵料工单被摊走一大笔与它无关的费用；</li>
 *   <li>人工为 0（没填工时 / 费率 0）时费用自然为 0，不单独报错——工时本就是选填。</li>
 * </ul>
 *
 * <p>不做 SAP 的多层 Costing Sheet（十几个分摊层次）：中小企业用不上，维护成本远大于收益。
 * 将来要加「按材料比例分摊」时，应作为第二种基数引入，而不是把这里改成配置矩阵。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkOrderOverheadCalculator {

    private final CostProperties costProperties;

    /**
     * @param amount 制造费用（四位）；0 表示不分摊
     * @param rate   本次使用的附加率（便于日志与前端解释「这笔钱怎么来的」）
     */
    public record Result(BigDecimal amount, BigDecimal rate) {

        public boolean hasCost() {
            return amount != null && amount.compareTo(BigDecimal.ZERO) > 0;
        }

        /** 给日志/前端看的一句话：说清「为什么费用是 0」 */
        public String note(BigDecimal laborAmount, String docNo) {
            if (hasCost()) {
                return "工单 " + docNo + " 制造费用 " + amount.toPlainString()
                        + "（人工 " + labor(laborAmount) + " × " + rate.toPlainString() + "）";
            }
            if (rate == null || rate.compareTo(BigDecimal.ZERO) <= 0) {
                return "工单 " + docNo + " 未配置制造费用附加率，费用为 0";
            }
            return "工单 " + docNo + " 无人工成本基数，制造费用为 0";
        }

        private static String labor(BigDecimal laborAmount) {
            return laborAmount == null ? "0" : laborAmount.stripTrailingZeros().toPlainString();
        }
    }

    /** 按人工成本算制造费用；附加率未配置或人工为 0 时返回 0 */
    public Result evaluate(BigDecimal laborAmount) {
        BigDecimal rate = costProperties.getOverheadRate() == null
                ? BigDecimal.ZERO : costProperties.getOverheadRate();
        BigDecimal labor = laborAmount == null ? BigDecimal.ZERO : laborAmount;
        if (rate.compareTo(BigDecimal.ZERO) <= 0 || labor.compareTo(BigDecimal.ZERO) <= 0) {
            return new Result(BigDecimal.ZERO, rate);
        }
        return new Result(labor.multiply(rate).setScale(4, RoundingMode.HALF_UP), rate);
    }
}
