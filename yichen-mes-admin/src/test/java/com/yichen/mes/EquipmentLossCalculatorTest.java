package com.yichen.mes;

import com.yichen.mes.report.dto.EquipmentLossResult;
import com.yichen.mes.report.service.EquipmentLossCalculator;
import com.yichen.mes.report.service.EquipmentLossCalculator.ReasonInfo;
import com.yichen.mes.report.service.EquipmentLossCalculator.SpanRow;
import com.yichen.mes.report.service.ShiftInterval;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M35 损失瀑布与停机原因帕累托（纯计算）。
 *
 * <p>三条硬口径：瀑布自洽（日历 = 计划 + 停机损失 + 闲置 + 缺口 + 运行）、
 * 未分类绝不并入设备故障、微停单独合并成一行。
 */
class EquipmentLossCalculatorTest {

    private static final Long EQ = 9_970_001L;
    private static final LocalDateTime FROM = LocalDateTime.of(2026, 12, 16, 8, 0);
    private static final LocalDateTime TO = LocalDateTime.of(2026, 12, 16, 10, 0); // 120 分钟

    private static final Map<String, ReasonInfo> REASONS = Map.of(
            "EQUIP_FAULT", new ReasonInfo("EQUIP_FAULT", "设备故障", "EQUIP_FAILURE", false),
            "SETUP", new ReasonInfo("SETUP", "换型调整", "SETUP_ADJUST", false),
            "MATERIAL_WAIT", new ReasonInfo("MATERIAL_WAIT", "缺料等待", "EXTERNAL", false),
            "PM", new ReasonInfo("PM", "计划保养", "EXTERNAL", true));

    /** 「窗口全覆盖」的班次：等价 M36-B 之前的窗口口径，用来把其余变量锁住 */
    private static Map<Long, List<ShiftInterval>> fullShift() {
        return Map.of(EQ, List.of(new ShiftInterval(FROM, TO)));
    }

    private static EquipmentLossResult calc(List<SpanRow> spans) {
        return calc(1, fullShift(), spans);
    }

    private static EquipmentLossResult calc(int equipmentCount, Map<Long, List<ShiftInterval>> calendars,
                                            List<SpanRow> spans) {
        return EquipmentLossCalculator.compute(equipmentCount, FROM, TO, spans, REASONS, calendars,
                new BigDecimal("10"), new BigDecimal("2"), new BigDecimal("32"), 60, null);
    }

    @Test
    @DisplayName("瀑布自洽：日历 = 计划停机 + 停机损失 + 闲置 + 缺口 + 运行")
    void waterfallIsConsistent() {
        EquipmentLossResult r = calc(List.of(
                new SpanRow(EQ, "RUNNING", null, FROM, FROM.plusMinutes(40)),
                new SpanRow(EQ, "DOWN", "EQUIP_FAULT", FROM.plusMinutes(40), FROM.plusMinutes(60)),
                new SpanRow(EQ, "DOWN", "PM", FROM.plusMinutes(60), FROM.plusMinutes(70)),
                new SpanRow(EQ, "DOWN", null, FROM.plusMinutes(70), FROM.plusMinutes(85)),
                new SpanRow(EQ, "IDLE", null, FROM.plusMinutes(85), FROM.plusMinutes(100))));

        EquipmentLossResult.Summary s = r.summary();
        assertEquals(120, s.calendarMinutes());
        assertEquals(10, s.plannedStopMinutes());
        assertEquals(110, s.availableMinutes());
        // down 与 /report/equipment-oee 一致：含计划停机的全部 DOWN
        assertEquals(45, s.downMinutes());
        assertEquals(35, s.downLossMinutes());
        assertEquals(20, s.equipmentDownMinutes());
        assertEquals(15, s.unclassifiedMinutes());
        assertEquals(15, s.idleMinutes());
        assertEquals(20, s.missingMinutes()); // 100 → 120 没有任何区间
        assertEquals(40, s.runMinutes());
        // 自洽：日历 = 计划 + 停机损失 + 闲置 + 缺口 + 运行
        assertEquals(s.calendarMinutes(),
                s.plannedStopMinutes() + s.downLossMinutes() + s.idleMinutes()
                        + s.missingMinutes() + s.runMinutes());
        // 可用 = 日历 − 计划停机
        assertEquals(s.calendarMinutes() - s.plannedStopMinutes(), s.availableMinutes());
        // 净运行 = 运行 × 性能；合格品 = 净运行 × 质量
        assertEquals(0.8, s.performance());       // 32/40
        assertEquals(32, s.netRunMinutes());      // 40 × 0.8
        assertEquals(0.8333, s.quality());        // 10/12
        assertEquals(27, s.goodMinutes());        // 32 × 0.8333 = 26.67 → 27
        assertEquals(5, s.netRunMinutes() - s.goodMinutes()); // 降速 8 分钟已在 performance 里
        assertNotNull(s.oee());
        // M36-B：17 行。第 1 行必须是总数（窗口），否则「非班次时间」这个扣减项无从扣起
        assertEquals(17, r.waterfall().size());
        assertEquals("WINDOW", r.waterfall().get(0).key());
        assertEquals(120, r.waterfall().get(0).minutes());   // 窗口 120 × 1 台
        assertEquals("OFF_SHIFT", r.waterfall().get(1).key());
        assertEquals(0, r.waterfall().get(1).minutes());     // 班次覆盖整窗 → 无「非班次」
        assertEquals("CALENDAR", r.waterfall().get(2).key());
        assertEquals(120, s.windowMinutes());
    }

    @Test
    @DisplayName("帕累托按分钟降序，累计占比逐行累加")
    void paretoSortedByMinutes() {
        EquipmentLossResult r = calc(List.of(
                new SpanRow(EQ, "DOWN", "SETUP", FROM, FROM.plusMinutes(80)),
                new SpanRow(EQ, "DOWN", "EQUIP_FAULT", FROM.plusMinutes(80), TO)));

        assertEquals(2, r.pareto().size());
        assertEquals("SETUP", r.pareto().get(0).reasonCode()); // 80 分钟 > 40
        assertEquals(80, r.pareto().get(0).minutes());
        assertEquals(0.6667, r.pareto().get(0).ratio());
        assertEquals(0.6667, r.pareto().get(0).cumulativeRatio());
        assertEquals("EQUIP_FAULT", r.pareto().get(1).reasonCode());
        assertEquals(40, r.pareto().get(1).minutes());
        assertEquals(1.0, r.pareto().get(1).cumulativeRatio());
        assertEquals("设备故障", r.pareto().get(1).reasonName());
        assertEquals("设备故障", r.pareto().get(1).lossCategoryLabel());
    }

    @Test
    @DisplayName("未分类不并入设备故障：单列一行，设备侧只算有原因的部分")
    void unclassifiedNotMergedIntoEquipmentFault() {
        EquipmentLossResult r = calc(List.of(
                new SpanRow(EQ, "DOWN", "EQUIP_FAULT", FROM, FROM.plusMinutes(60)),
                new SpanRow(EQ, "DOWN", null, FROM.plusMinutes(60), FROM.plusMinutes(100))));

        assertEquals(60, r.summary().equipmentDownMinutes());
        assertEquals(40, r.summary().unclassifiedMinutes());
        assertEquals(40, r.unclassified().minutes());
        assertEquals(1, r.unclassified().count());
        assertEquals(0.4, r.unclassified().ratio());
        assertTrue(r.pareto().stream().anyMatch(p -> "UNCLASSIFIED".equals(p.reasonCode())));
        // 设备故障行只有 60 分钟，没有被未分类灌成 100
        assertEquals(60, r.pareto().stream()
                .filter(p -> "EQUIP_FAULT".equals(p.reasonCode()))
                .findFirst().orElseThrow().minutes());
    }

    @Test
    @DisplayName("≤60 秒的停机合并成「微停」一行，不计入未分类")
    void shortStopsMerged() {
        EquipmentLossResult r = calc(List.of(
                new SpanRow(EQ, "DOWN", null, FROM, FROM.plusSeconds(20)),
                new SpanRow(EQ, "RUNNING", null, FROM.plusSeconds(20), FROM.plusMinutes(1)),
                new SpanRow(EQ, "DOWN", null, FROM.plusMinutes(1), FROM.plusMinutes(1).plusSeconds(20)),
                new SpanRow(EQ, "RUNNING", null, FROM.plusMinutes(1).plusSeconds(20), FROM.plusMinutes(2)),
                new SpanRow(EQ, "DOWN", null, FROM.plusMinutes(2), FROM.plusMinutes(2).plusSeconds(20))));

        assertEquals(0, r.unclassified().count());
        EquipmentLossResult.Pareto micro = r.pareto().stream()
                .filter(p -> "MICRO_STOP".equals(p.reasonCode()))
                .findFirst().orElseThrow();
        assertEquals(3, micro.count());
        assertEquals(60, micro.seconds());
        assertEquals(1, micro.minutes());
        assertEquals(1, r.summary().microStopMinutes());
        assertEquals(0, r.unclassified().count());
    }

    @Test
    @DisplayName("计划停机从可用时间扣除，但仍计入 downMinutes（与 OEE 可对账）")
    void plannedStopReducesAvailable() {
        EquipmentLossResult r = calc(List.of(
                new SpanRow(EQ, "DOWN", "PM", FROM, FROM.plusMinutes(120))));

        assertEquals(120, r.summary().plannedStopMinutes());
        assertEquals(120, r.summary().downMinutes());
        assertEquals(0, r.summary().availableMinutes());
        assertEquals(0, r.summary().equipmentDownMinutes());
        assertTrue(r.pareto().isEmpty()); // 计划停机不进帕累托
        // 整个班次都是计划停机 → 可用性分母 0 → 空（M36-B 改分母后的必然结果，0/0 不能给 0）
        assertNull(r.summary().availability());
    }

    @Test
    @DisplayName("没有采集区间的设备：可用性为空，缺口等于日历，note 不假装 100%")
    void noSpansNoAvailability() {
        EquipmentLossResult r = calc(List.of());

        assertEquals(120, r.summary().calendarMinutes());
        assertEquals(120, r.summary().missingMinutes());
        assertNull(r.summary().availability());
        assertNull(r.summary().oee());
        assertEquals(0, r.collectedCount());
        assertNotNull(r.note());
    }
}
