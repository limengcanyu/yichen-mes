package com.yichen.mes.report.service;

import com.yichen.mes.report.dto.OeeResult;
import com.yichen.mes.report.repository.ReportRepository.DowntimeRow;
import com.yichen.mes.report.repository.ReportRepository.OeeTaskRow;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * OEE 计算：可用性 × 性能 × 质量。
 * 纯函数，无框架依赖，便于单测；数据结构见 {@link OeeTaskRow} / {@link DowntimeRow}。
 */
public final class OeeCalculator {

    private static final String DEFAULT_NOTE =
            "一期口径：可用性取任务时间窗扣除异常停机，性能取标准工时与实际工时之比，"
                    + "质量取合格率；二期接入设备采集后替换为设备真实运行/停机时间。";

    private OeeCalculator() {
    }

    public static OeeResult compute(List<OeeTaskRow> tasks, List<DowntimeRow> downtimes, String from, String to) {
        if (tasks == null) {
            tasks = List.of();
        }
        if (downtimes == null) {
            downtimes = List.of();
        }

        // 按任务归集停机分钟（未关闭的异常算到当前时刻）
        LocalDateTime now = LocalDateTime.now();
        java.util.Map<Long, Long> downByTask = new java.util.HashMap<>();
        for (DowntimeRow d : downtimes) {
            if (d.taskId() == null || d.start() == null) {
                continue;
            }
            LocalDateTime end = d.end() == null ? now : d.end();
            long minutes = Math.max(0, Duration.between(d.start(), end).toMinutes());
            downByTask.merge(d.taskId(), minutes, Long::sum);
        }

        long plannedMinutes = 0L;
        long runMinutes = 0L;
        long downtimeMinutes = 0L;
        long actualWorkMinutes = 0L;
        int taskCount = 0;
        BigDecimal goodQty = BigDecimal.ZERO;
        BigDecimal scrapQty = BigDecimal.ZERO;
        BigDecimal idealMinutes = BigDecimal.ZERO;

        for (OeeTaskRow t : tasks) {
            if (t.qualifiedQty() != null) {
                goodQty = goodQty.add(t.qualifiedQty());
            }
            if (t.scrapQty() != null) {
                scrapQty = scrapQty.add(t.scrapQty());
            }
            actualWorkMinutes += Math.max(0, t.workMinutes());
            if (t.stdMinutes() != null && t.qualifiedQty() != null) {
                idealMinutes = idealMinutes.add(t.qualifiedQty().multiply(t.stdMinutes()));
            }
            if (t.startedAt() == null || t.finishedAt() == null) {
                continue;
            }
            long window = Duration.between(t.startedAt(), t.finishedAt()).toMinutes();
            if (window <= 0) {
                continue;
            }
            long down = Math.min(downByTask.getOrDefault(t.taskId(), 0L), window);
            plannedMinutes += window;
            downtimeMinutes += down;
            runMinutes += (window - down);
            taskCount++;
        }

        if (plannedMinutes == 0 && actualWorkMinutes == 0) {
            return new OeeResult(from, to, 0, 0, 0, 0, null, 0, 0, 0, goodQty, scrapQty, 0,
                    "窗口内无已完工工序任务，暂无 OEE 数据");
        }

        double availability = plannedMinutes > 0 ? (double) runMinutes / plannedMinutes : 0d;
        double performanceRaw = actualWorkMinutes > 0
                ? idealMinutes.doubleValue() / actualWorkMinutes
                : 0d;
        // 标准工时偏松时性能会 > 100%，按 100% 封顶参与 OEE，同时保留原值供前端提示
        double performance = Math.min(1d, performanceRaw);

        BigDecimal totalQty = goodQty.add(scrapQty);
        double quality = totalQty.compareTo(BigDecimal.ZERO) > 0
                ? goodQty.doubleValue() / totalQty.doubleValue()
                : 0d;
        double oee = availability * performance * quality;

        return new OeeResult(from, to,
                round4(availability), round4(performance), round4(quality), round4(oee),
                actualWorkMinutes > 0 ? round4(performanceRaw) : null,
                plannedMinutes, runMinutes, downtimeMinutes,
                goodQty, scrapQty, taskCount, DEFAULT_NOTE);
    }

    private static double round4(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }
}
