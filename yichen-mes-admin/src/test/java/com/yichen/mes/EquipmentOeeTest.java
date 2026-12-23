package com.yichen.mes;

import com.yichen.mes.report.dto.EquipmentOeeResult;
import com.yichen.mes.report.dto.EquipmentOeeRow;
import com.yichen.mes.report.service.EquipmentOeeCalculator;
import com.yichen.mes.report.service.EquipmentOeeCalculator.EquipmentInfo;
import com.yichen.mes.report.service.EquipmentOeeCalculator.OutputRow;
import com.yichen.mes.report.service.EquipmentOeeCalculator.SpanRow;
import com.yichen.mes.report.service.ShiftInterval;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 设备口径 OEE 纯计算（M9-B 起，M36-B 改班次口径）。
 *
 * <p>硬口径：可用性分母 = 日历时间 − 计划停机；非班次时间单列不进比率；
 * 未采集并入闲置；只有报工没有状态区间时可用性为空（不是 0%）。
 */
class EquipmentOeeTest {

    private static final Long EQ = 9_980_001L;
    private static final LocalDateTime FROM = LocalDateTime.of(2026, 12, 16, 8, 0);
    private static final LocalDateTime TO = LocalDateTime.of(2026, 12, 16, 10, 0); // 120 分钟

    /** 「窗口全覆盖」的班次：等价 M36-B 之前的窗口口径，用来把其余变量锁住 */
    private static Map<Long, List<ShiftInterval>> fullShift() {
        return Map.of(EQ, List.of(new ShiftInterval(FROM, TO)));
    }

    private static Map<Long, List<ShiftInterval>> shiftOf(Long id, LocalDateTime s, LocalDateTime e) {
        return Map.of(id, List.of(new ShiftInterval(s, e)));
    }

    private static EquipmentOeeResult calc(List<SpanRow> spans, List<OutputRow> outputs) {
        return EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1", "DEFAULT")),
                spans, outputs, fullShift(), Set.of(), 1, FROM, TO, null);
    }

    // ------------------------------------------------------------ 既有 6 例（期望值改为班次口径）

    @Test
    @DisplayName("运行/停机/闲置齐全：可用性分母是日历时间，不是「运行+停机」")
    void fullWindow() {
        // 运行 60、停机 30、闲置 30（窗口 120 = 日历 120）
        EquipmentOeeResult r = calc(
                List.of(new SpanRow(EQ, "RUNNING", FROM, FROM.plusMinutes(60)),
                        new SpanRow(EQ, "DOWN", FROM.plusMinutes(60), FROM.plusMinutes(90)),
                        new SpanRow(EQ, "IDLE", FROM.plusMinutes(90), TO)),
                List.of(new OutputRow(EQ, new BigDecimal("10"), new BigDecimal("2"), new BigDecimal("48"))));

        EquipmentOeeRow row = r.rows().get(0);
        assertEquals(60, row.runMinutes());
        assertEquals(30, row.downMinutes());
        assertEquals(30, row.idleMinutes());
        assertEquals(120, row.plannedProductionMinutes()); // 日历 120 − 计划停机 0
        assertEquals(0.5, row.availability());             // 60/120（旧口径是 60/90）
        assertEquals(0.8, row.performance());              // 48/60
        assertEquals(0.8333, row.quality());               // 10/(10+2)
        assertEquals(0.3333, row.oee());                   // 0.5*0.8*0.8333
        assertEquals(1, row.downCount());
        assertEquals(0.5, row.utilization());              // 60/120
        assertEquals(1.0, row.loading());                  // 日历 120 / 窗口 120
        assertEquals("COLLECTOR", row.dataSource());
        assertEquals("DEFAULT", row.calendarSource());
        assertNotNull(r.summary());
        assertEquals("TOTAL", r.summary().dataSource());
    }

    @Test
    @DisplayName("无采集区间的时长计闲置：只有报工也能出质量与性能口径，但可用性为空")
    void uncoveredCountsAsIdle() {
        EquipmentOeeResult r = calc(
                List.of(new SpanRow(EQ, "RUNNING", FROM, FROM.plusMinutes(40))),
                List.of(new OutputRow(EQ, new BigDecimal("5"), BigDecimal.ZERO, new BigDecimal("30"))));

        EquipmentOeeRow row = r.rows().get(0);
        assertEquals(40, row.runMinutes());
        assertEquals(80, row.idleMinutes());    // 120 − 40 全部按闲置
        assertEquals(80, row.missingMinutes()); // 其中未采集缺口 80
        assertEquals(0.3333, row.availability()); // 40/120
        assertEquals(0.75, row.performance());  // 30/40
        assertEquals(1.0, row.quality());
        assertEquals(0.25, row.oee());
    }

    @Test
    @DisplayName("开区间按窗口终点收口，且不把区间外的部分算进来")
    void openSpanClampedToWindow() {
        EquipmentOeeResult r = calc(
                List.of(new SpanRow(EQ, "RUNNING", FROM.minusHours(2), null),
                        new SpanRow(EQ, "DOWN", TO.minusMinutes(20), TO.plusMinutes(100))),
                List.of());

        EquipmentOeeRow row = r.rows().get(0);
        // 运行区间与窗口交集 120，停机交集 20（重叠部分两边都算，属已知口径简化的极端场景）
        assertEquals(120, row.runMinutes());
        assertEquals(20, row.downMinutes());
        assertEquals(1.0, row.availability()); // 120 / 120
    }

    @Test
    @DisplayName("只有报工没有状态数据：可用性/性能为空，OEE 也为空，标记 REPORT_ONLY")
    void reportOnly() {
        EquipmentOeeResult r = calc(
                List.of(),
                List.of(new OutputRow(EQ, new BigDecimal("8"), new BigDecimal("2"), new BigDecimal("40"))));

        EquipmentOeeRow row = r.rows().get(0);
        assertEquals("REPORT_ONLY", row.dataSource());
        assertNull(row.availability());   // 没采集不能显示成 0%
        assertNull(row.performance());
        assertEquals(0.8, row.quality());
        assertNull(row.oee());
        assertEquals(120, row.calendarMinutes()); // 日历照给，用户能看到分母
    }

    @Test
    @DisplayName("多台设备汇总按合计分钟重算，分母是设备小时（窗口 × 设备数）")
    void summaryIsRecomputedFromTotals() {
        Long other = 9_980_002L;
        EquipmentOeeResult r = EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1", "DEFAULT"),
                        new EquipmentInfo(other, "EQ-2", "设备2", "DEFAULT")),
                List.of(new SpanRow(EQ, "RUNNING", FROM, TO),
                        new SpanRow(other, "DOWN", FROM, TO)),
                List.of(new OutputRow(EQ, new BigDecimal("20"), BigDecimal.ZERO, new BigDecimal("100")),
                        new OutputRow(other, new BigDecimal("0"), BigDecimal.ZERO, BigDecimal.ZERO)),
                Map.of(EQ, List.of(new ShiftInterval(FROM, TO)),
                        other, List.of(new ShiftInterval(FROM, TO))),
                Set.of(), 2, FROM, TO, null);

        EquipmentOeeRow summary = r.summary();
        assertEquals(120, summary.runMinutes());
        assertEquals(120, summary.downMinutes());
        assertEquals(0.5, summary.availability()); // 120 / (日历 240 − 计划停机 0)
        assertEquals(1.0, summary.quality());
        // 时间利用率分母是设备小时 120×2 = 240 → 120/240，不再是「合计运行/单窗口」的 1.0
        assertEquals(0.5, summary.utilization());
        assertEquals(2, r.rows().size());
    }

    @Test
    @DisplayName("性能超过 100% 封顶为 1，同时保留原始值供排查（标准工时偏大）")
    void performanceCapped() {
        EquipmentOeeResult r = calc(
                List.of(new SpanRow(EQ, "RUNNING", FROM, FROM.plusMinutes(30))),
                List.of(new OutputRow(EQ, new BigDecimal("10"), BigDecimal.ZERO, new BigDecimal("60"))));

        EquipmentOeeRow row = r.rows().get(0);
        assertEquals(1.0, row.performance());
        assertTrue(row.performanceRaw() > 1.0);
        assertTrue(row.oee() <= 1.0);
        assertEquals(0.25, row.availability()); // 30/120
    }

    // ------------------------------------------------------------ 新增 5 例（M36-B 班次口径）

    @Test
    @DisplayName("班次裁剪状态区间：24h 全程运行只算班次内的 480 分钟")
    void calendarClipsSpans() {
        LocalDateTime dayStart = LocalDateTime.of(2026, 12, 16, 0, 0);
        LocalDateTime dayEnd = dayStart.plusDays(1);
        EquipmentOeeResult r = EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1", "EQUIPMENT")),
                List.of(new SpanRow(EQ, "RUNNING", dayStart, dayEnd)),
                List.of(),
                // 两班：08:00–12:00 + 13:00–17:00，共 480 分钟（午休那一小时不算）
                Map.of(EQ, List.of(
                        new ShiftInterval(LocalDateTime.of(2026, 12, 16, 8, 0),
                                LocalDateTime.of(2026, 12, 16, 12, 0)),
                        new ShiftInterval(LocalDateTime.of(2026, 12, 16, 13, 0),
                                LocalDateTime.of(2026, 12, 16, 17, 0)))),
                Set.of(), 1, dayStart, dayEnd, null);

        EquipmentOeeRow row = r.rows().get(0);
        assertEquals(480, row.runMinutes());        // 不是 1440
        assertEquals(480, row.calendarMinutes());
        assertEquals(960, row.offShiftMinutes());
        assertEquals(960, row.offShiftRunMinutes()); // 班次外那 16 小时
        assertEquals(1.0, row.availability());
        assertEquals(0.3333, row.loading());        // 480 / 1440
    }

    @Test
    @DisplayName("班次外运行单列：不进可用性分子，但要让用户看见")
    void offShiftRunListed() {
        LocalDateTime dayStart = LocalDateTime.of(2026, 12, 16, 0, 0);
        LocalDateTime dayEnd = dayStart.plusDays(1);
        EquipmentOeeResult r = EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1", "EQUIPMENT")),
                // 只有晚上 20:00–22:00 在跑，班次是 08:00–17:00
                List.of(new SpanRow(EQ, "RUNNING", LocalDateTime.of(2026, 12, 16, 20, 0),
                        LocalDateTime.of(2026, 12, 16, 22, 0))),
                List.of(),
                shiftOf(EQ, LocalDateTime.of(2026, 12, 16, 8, 0), LocalDateTime.of(2026, 12, 16, 17, 0)),
                Set.of(), 1, dayStart, dayEnd, null);

        EquipmentOeeRow row = r.rows().get(0);
        assertEquals(0, row.runMinutes());        // 班次内一分钟都没跑
        assertEquals(120, row.offShiftRunMinutes());
        assertEquals(540, row.calendarMinutes());
        assertEquals(0.0, row.availability());    // 0/540，不是 120/540
    }

    @Test
    @DisplayName("计划停机只缩分母：日历 480、计划停机 60、运行 400 → A = 400/420")
    void plannedStopShrinksDenominator() {
        LocalDateTime s = LocalDateTime.of(2026, 12, 16, 8, 0);
        LocalDateTime e = LocalDateTime.of(2026, 12, 16, 16, 0); // 480
        EquipmentOeeResult r = EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1", "EQUIPMENT")),
                List.of(new SpanRow(EQ, "RUNNING", s, s.plusMinutes(400)),
                        new SpanRow(EQ, "DOWN", "PM", s.plusMinutes(400), s.plusMinutes(460)),
                        new SpanRow(EQ, "IDLE", s.plusMinutes(460), e)),
                List.of(),
                shiftOf(EQ, s, e),
                Set.of("PM"), 1, s, e, null);

        EquipmentOeeRow row = r.rows().get(0);
        assertEquals(480, row.calendarMinutes());
        assertEquals(60, row.plannedStopMinutes());
        assertEquals(0, row.downLossMinutes());
        assertEquals(60, row.downMinutes());       // 计划停机也算 DOWN（与损失页对账）
        assertEquals(420, row.plannedProductionMinutes());
        assertEquals(0.9524, row.availability());  // 400/420
        assertEquals(0.875, row.loading());        // 420/480
    }

    @Test
    @DisplayName("整段窗口都不上班：A/OEE 为 null（不是 0），装载率为 0")
    void noCalendarYieldsNullRates() {
        LocalDateTime dayStart = LocalDateTime.of(2026, 12, 16, 0, 0);
        LocalDateTime dayEnd = dayStart.plusDays(1);
        EquipmentOeeResult r = EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1", "FALLBACK")),
                List.of(new SpanRow(EQ, "RUNNING", dayStart, dayEnd)),
                List.of(),
                Map.of(EQ, List.of()),   // 一条班次都没有
                Set.of(), 1, dayStart, dayEnd, null);

        EquipmentOeeRow row = r.rows().get(0);
        assertEquals(0, row.calendarMinutes());
        assertEquals(0, row.plannedProductionMinutes());
        assertNull(row.availability());  // 分母 0 → null，0 会被误读成「效率极差」
        assertNull(row.oee());
        assertEquals(0.0, row.loading());
        assertEquals(1440, row.offShiftMinutes());
    }

    @Test
    @DisplayName("计划保养与设备故障分开：只有前者扣分母，downCount 仍算全部停机")
    void plannedAndLossSplit() {
        List<SpanRow> spans = List.of(
                new SpanRow(EQ, "DOWN", "PM", FROM, FROM.plusMinutes(60)),
                new SpanRow(EQ, "DOWN", "EQUIP_FAULT", FROM.plusMinutes(60), FROM.plusMinutes(100)),
                new SpanRow(EQ, "RUNNING", null, FROM.plusMinutes(100), TO));

        // 没有计划停机主数据时：两段都是损失停机
        EquipmentOeeRow noPlan = calc(spans, List.of()).rows().get(0);
        assertEquals(0, noPlan.plannedStopMinutes());
        assertEquals(100, noPlan.downLossMinutes());

        EquipmentOeeRow row = EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1", "DEFAULT")),
                spans, List.of(), fullShift(), Set.of("PM"), 1, FROM, TO, null).rows().get(0);
        assertEquals(60, row.plannedStopMinutes());
        assertEquals(40, row.downLossMinutes());
        assertEquals(100, row.downMinutes());
        assertEquals(60, row.plannedProductionMinutes()); // 120 − 60
        assertEquals(0.3333, row.availability());         // 20/60
        assertEquals(2, row.downCount());                 // 计划保养也是一次停机事件
    }
}
