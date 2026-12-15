package com.yichen.mes.report.dto;

import java.math.BigDecimal;

/**
 * OEE 结果（0~1 区间，保留 4 位）。
 * 一期口径（无设备采集数据时的近似，二期接入 collector 后替换为设备真实运行/停机时间）：
 * - 可用性 A = (任务时间窗 - 异常停机) / 任务时间窗，时间窗取工序任务 started_at→finished_at；
 * - 性能 P = Σ(合格数 × 工序标准工时) / Σ(报工实际工时)，超 100% 视为标准工时偏松，按 100% 封顶并保留原值；
 * - 质量 Q = 合格数 / (合格数 + 报废数)。
 */
public record OeeResult(
        String from,
        String to,
        double availability,
        double performance,
        double quality,
        double oee,
        Double performanceRaw,
        long plannedMinutes,
        long runMinutes,
        long downtimeMinutes,
        BigDecimal goodQty,
        BigDecimal scrapQty,
        int taskCount,
        String note
) {
}
