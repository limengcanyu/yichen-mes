package com.yichen.mes;

import com.yichen.mes.report.dto.OeeResult;
import com.yichen.mes.report.dto.SpcChart;
import com.yichen.mes.report.repository.ReportRepository.DowntimeRow;
import com.yichen.mes.report.repository.ReportRepository.OeeTaskRow;
import com.yichen.mes.report.service.OeeCalculator;
import com.yichen.mes.report.service.SpcCalculator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** M6 报表计算引擎单测：OEE 三率与 SPC 控制限 / 过程能力，纯函数不依赖容器 */
class ReportCalculatorTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 14);

    private static OeeTaskRow task(long id, String start, String end, String good, String scrap,
                                   String std, long workMinutes) {
        return new OeeTaskRow(id, new BigDecimal(good), new BigDecimal(scrap),
                start == null ? null : DAY.atTime(java.time.LocalTime.parse(start)),
                end == null ? null : DAY.atTime(java.time.LocalTime.parse(end)),
                std == null ? null : new BigDecimal(std), workMinutes);
    }

    // ---------------- OEE ----------------

    @Test
    @DisplayName("无完工数据时 OEE 全为 0 并给出提示")
    void oeeWithoutData() {
        OeeResult r = OeeCalculator.compute(List.of(), List.of(), "2026-12-01", "2026-12-14");
        assertEquals(0d, r.availability());
        assertEquals(0d, r.oee());
        assertEquals(0, r.taskCount());
        assertTrue(r.note().contains("暂无 OEE 数据"));
    }

    @Test
    @DisplayName("三率计算：可用性 100%、性能 83.3%、质量 100%")
    void oeeComputesThreeRates() {
        // 时间窗 08:00-10:00 = 120 分钟；标准工时 1 分钟/件 × 100 件 = 100 理想分钟，实际 120 分钟
        List<OeeTaskRow> tasks = List.of(task(1, "08:00", "10:00", "100", "0", "1.0", 120));
        OeeResult r = OeeCalculator.compute(tasks, List.of(), "2026-12-14", "2026-12-14");

        assertEquals(1.0, r.availability(), 1e-6);
        assertEquals(0.8333, r.performance(), 1e-4);
        assertEquals(1.0, r.quality(), 1e-6);
        assertEquals(0.8333, r.oee(), 1e-4);
        assertEquals(120, r.plannedMinutes());
        assertEquals(0, r.downtimeMinutes());
    }

    @Test
    @DisplayName("异常停机计入可用性损失")
    void oeeCountsDowntime() {
        List<OeeTaskRow> tasks = List.of(task(7, "08:00", "10:00", "100", "0", "1.0", 100));
        List<DowntimeRow> downs = List.of(new DowntimeRow(7L, "EQUIPMENT_DOWN",
                DAY.atTime(8, 20), DAY.atTime(8, 50)));   // 停机 30 分钟
        OeeResult r = OeeCalculator.compute(tasks, downs, "2026-12-14", "2026-12-14");

        assertEquals(0.75, r.availability(), 1e-4);      // (120-30)/120
        assertEquals(30, r.downtimeMinutes());
        assertEquals(90, r.runMinutes());
    }

    @Test
    @DisplayName("标准工时偏松导致性能率 > 100% 时封顶为 1，并保留原值")
    void oeeCapsPerformance() {
        // 理想 10 件 × 2 分钟 = 20 分钟，实际只报 10 分钟 → 原值 200%
        List<OeeTaskRow> tasks = List.of(task(2, "08:00", "09:00", "10", "0", "2.0", 10));
        OeeResult r = OeeCalculator.compute(tasks, List.of(), "2026-12-14", "2026-12-14");

        assertEquals(1.0, r.performance(), 1e-6);
        assertEquals(2.0, r.performanceRaw(), 1e-4);
    }

    @Test
    @DisplayName("未记录开工/完工时间的任务不计入可用性，但计入性能与质量")
    void oeeIgnoresTasksWithoutWindow() {
        List<OeeTaskRow> tasks = List.of(
                task(3, "08:00", "10:00", "100", "0", "1.0", 120),
                task(4, null, null, "50", "0", "1.0", 60));
        OeeResult r = OeeCalculator.compute(tasks, List.of(), "2026-12-14", "2026-12-14");

        assertEquals(1, r.taskCount(), "只有带时间窗的任务计入可用性");
        assertEquals(1.0, r.availability(), 1e-6);
        assertEquals(0.8333, r.performance(), 1e-4);      // 150 理想 / 180 实际
        assertEquals(150, r.goodQty().intValue());
    }

    // ---------------- SPC ----------------

    @Test
    @DisplayName("控制限与过程能力：居中过程 Cp = Cpk")
    void spcLimitsAndCapability() {
        SpcChart c = SpcCalculator.chart("外圆尺寸", List.of(10.0, 10.2, 9.8, 10.0), List.of(),
                new BigDecimal("11"), new BigDecimal("9"));

        assertEquals(4, c.count());
        assertEquals(10.0, c.mean(), 1e-6);
        assertEquals(0.1633, c.sigma(), 1e-4);
        assertEquals(10.0, c.cl(), 1e-6);
        assertEquals(10.4899, c.ucl(), 1e-4);
        assertEquals(9.5101, c.lcl(), 1e-4);
        assertEquals(2.041, c.cp(), 1e-3);
        assertEquals(2.041, c.cpk(), 1e-3);
        assertTrue(c.alarms().isEmpty(), "过程受控且能力足够时不应报警");
        assertTrue(c.points().stream().noneMatch(SpcChart.SpcPoint::outOfControl));
    }

    @Test
    @DisplayName("超出 3σ 控制限的点被标记并报警")
    void spcMarksOutOfControl() {
        List<Double> values = new ArrayList<>();
        for (int i = 0; i < 19; i++) {
            values.add(10.0);
        }
        values.add(10.4);
        SpcChart c = SpcCalculator.chart("外圆尺寸", values, List.of(),
                new BigDecimal("10.5"), new BigDecimal("9.5"));

        assertTrue(c.points().get(19).outOfControl(), "第 20 点应判为失控");
        assertFalse(c.points().get(0).outOfControl());
        assertTrue(c.alarms().stream().anyMatch(a -> a.contains("超出 3σ 控制限")));
    }

    @Test
    @DisplayName("连续 7 点位于中心线同侧触发系统性偏移报警")
    void spcDetectsSevenPointRun() {
        List<Double> values = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            values.add((double) i);
        }
        values.add(100.0);
        SpcChart c = SpcCalculator.chart("壁厚", values, List.of(), null, null);

        assertTrue(c.alarms().stream().anyMatch(a -> a.contains("中心线同侧")));
        assertNull(c.cp(), "无规格上下限时不计算 Cp");
    }

    @Test
    @DisplayName("样本量不足时不生成控制限并提示")
    void spcInsufficientSample() {
        SpcChart c = SpcCalculator.chart("壁厚", List.of(5.0), List.of(), null, null);
        assertEquals(1, c.count());
        assertNull(c.ucl());
        assertNull(c.lcl());
        assertTrue(c.alarms().stream().anyMatch(a -> a.contains("样本量不足")));
    }

    @Test
    @DisplayName("Cpk 低于 1.33 提示过程能力不足")
    void spcLowCapabilityAlarm() {
        // 均值 10.0，σ≈0.6，规格 ±1 → Cpk≈0.55
        SpcChart c = SpcCalculator.chart("壁厚", List.of(9.0, 10.0, 11.0, 10.0, 10.0), List.of(),
                new BigDecimal("11"), new BigDecimal("9"));
        assertNotNull(c.cpk());
        assertTrue(c.cpk() < 1.33);
        assertTrue(c.alarms().stream().anyMatch(a -> a.contains("过程能力不足")));
    }

    @Test
    @DisplayName("报表不因空输入抛异常")
    void calculatorsTolerateNullInput() {
        OeeResult r = OeeCalculator.compute(null, null, "2026-12-01", "2026-12-14");
        assertEquals(0, r.taskCount());
        SpcChart c = SpcCalculator.chart("x", null, null, null, null);
        assertEquals(0, c.count());
        assertTrue(c.points().isEmpty());
    }

    @Test
    @DisplayName("OEE 计算使用 LocalDateTime 差值为分钟数")
    void oeeUsesMinutesFromWindow() {
        List<OeeTaskRow> tasks = List.of(new OeeTaskRow(9L, new BigDecimal("10"), BigDecimal.ZERO,
                LocalDateTime.of(2026, 12, 14, 22, 0), LocalDateTime.of(2026, 12, 15, 2, 0),
                new BigDecimal("20"), 240));
        OeeResult r = OeeCalculator.compute(tasks, List.of(), "2026-12-14", "2026-12-15");
        assertEquals(240, r.plannedMinutes(), "跨天时间窗应正确折算");
        assertEquals(0.8333, r.performance(), 1e-4);   // 10×20=200 理想 / 240 实际
    }
}
