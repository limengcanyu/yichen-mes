package com.yichen.mes;

import com.yichen.mes.report.dto.EquipmentOeeResult;
import com.yichen.mes.report.dto.EquipmentOeeRow;
import com.yichen.mes.report.service.EquipmentOeeCalculator;
import com.yichen.mes.report.service.EquipmentOeeCalculator.EquipmentInfo;
import com.yichen.mes.report.service.EquipmentOeeCalculator.OutputRow;
import com.yichen.mes.report.service.EquipmentOeeCalculator.SpanRow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M9-B 设备口径 OEE 纯计算：可用性看采集区间，性能看标准工时，质量看合格率。
 * 关键口径：无采集区间的时间计 IDLE（不假高），开区间按窗口收口，分母为 0 的比率给 null。
 */
class EquipmentOeeTest {

    private static final Long EQ = 9_980_001L;
    private static final LocalDateTime FROM = LocalDateTime.of(2026, 12, 16, 8, 0);
    private static final LocalDateTime TO = LocalDateTime.of(2026, 12, 16, 10, 0); // 120 分钟

    @Test
    @DisplayName("运行/停机/闲置齐全时按 ISO 22400 算出 A×P×Q")
    void fullWindow() {
        // 运行 60、停机 30、闲置 30（窗口 120）
        EquipmentOeeResult r = EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1")),
                List.of(new SpanRow(EQ, "RUNNING", FROM, FROM.plusMinutes(60)),
                        new SpanRow(EQ, "DOWN", FROM.plusMinutes(60), FROM.plusMinutes(90)),
                        new SpanRow(EQ, "IDLE", FROM.plusMinutes(90), TO)),
                List.of(new OutputRow(EQ, new BigDecimal("10"), new BigDecimal("2"), new BigDecimal("48"))),
                FROM, TO, null);

        EquipmentOeeRow row = r.rows().get(0);
        assertEquals(60, row.runMinutes());
        assertEquals(30, row.downMinutes());
        assertEquals(30, row.idleMinutes());
        assertEquals(90, row.plannedMinutes());   // 运行 + 停机，闲置算计划停机
        assertEquals(0.6667, row.availability()); // 60/90
        assertEquals(0.8, row.performance());     // 48/60
        assertEquals(0.8333, row.quality());      // 10/(10+2)
        assertEquals(0.4444, row.oee());          // 0.6667*0.8*0.8333
        assertEquals(1, row.downCount());
        // 时间利用率 = 运行/窗口 = 60/120，用于暴露长期空转（可用性只看运行+停机）
        assertEquals(0.5, row.utilization());
        assertEquals("COLLECTOR", row.dataSource());
        assertNotNull(r.summary());
        assertEquals("COLLECTOR", r.summary().dataSource());
    }

    @Test
    @DisplayName("无采集区间的时长计闲置：只有报工也能出质量与性能口径，但可用性为空")
    void uncoveredCountsAsIdle() {
        EquipmentOeeResult r = EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1")),
                List.of(new SpanRow(EQ, "RUNNING", FROM, FROM.plusMinutes(40))),
                List.of(new OutputRow(EQ, new BigDecimal("5"), BigDecimal.ZERO, new BigDecimal("30"))),
                FROM, TO, null);

        EquipmentOeeRow row = r.rows().get(0);
        assertEquals(40, row.runMinutes());
        assertEquals(80, row.idleMinutes());  // 120 - 40 全部按闲置
        assertEquals(1.0, row.availability()); // 有运行无停机
        assertEquals(0.75, row.performance()); // 30/40
        assertEquals(1.0, row.quality());
        assertEquals(0.75, row.oee());
    }

    @Test
    @DisplayName("开区间按窗口终点收口，且不把区间外的部分算进来")
    void openSpanClampedToWindow() {
        // 运行区间从窗口外开始、未结束；停机也在窗口外
        EquipmentOeeResult r = EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1")),
                List.of(new SpanRow(EQ, "RUNNING", FROM.minusHours(2), null),
                        new SpanRow(EQ, "DOWN", TO.minusMinutes(20), TO.plusMinutes(100))),
                List.of(),
                FROM, TO, null);

        EquipmentOeeRow row = r.rows().get(0);
        // 运行区间与窗口交集 120，停机交集 20（重叠部分两边都算，属已知口径简化的极端场景）
        assertEquals(120, row.runMinutes());
        assertEquals(20, row.downMinutes());
        assertEquals(0.8571, row.availability()); // 120/140
    }

    @Test
    @DisplayName("只有报工没有状态数据：可用性/性能为空，OEE 也为空，标记 REPORT_ONLY")
    void reportOnly() {
        EquipmentOeeResult r = EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1")),
                List.of(),
                List.of(new OutputRow(EQ, new BigDecimal("8"), new BigDecimal("2"), new BigDecimal("40"))),
                FROM, TO, null);

        EquipmentOeeRow row = r.rows().get(0);
        assertEquals("REPORT_ONLY", row.dataSource());
        assertNull(row.availability());
        assertNull(row.performance());
        assertEquals(0.8, row.quality());
        assertNull(row.oee());  // 任一因子缺失则 OEE 不给数，避免用部分口径冒充
    }

    @Test
    @DisplayName("多台设备汇总按合计分钟与合计数量重算，不是行内平均")
    void summaryIsRecomputedFromTotals() {
        Long other = 9_980_002L;
        EquipmentOeeResult r = EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1"), new EquipmentInfo(other, "EQ-2", "设备2")),
                List.of(new SpanRow(EQ, "RUNNING", FROM, TO),
                        new SpanRow(other, "DOWN", FROM, TO)),
                List.of(new OutputRow(EQ, new BigDecimal("20"), BigDecimal.ZERO, new BigDecimal("100")),
                        new OutputRow(other, new BigDecimal("0"), BigDecimal.ZERO, BigDecimal.ZERO)),
                FROM, TO, null);

        EquipmentOeeRow summary = r.summary();
        assertEquals(120, summary.runMinutes());
        assertEquals(120, summary.downMinutes());
        assertEquals(0.5, summary.availability()); // 120/240，两台差距被时长加权
        assertEquals(1.0, summary.quality());
        assertEquals(2, r.rows().size());
    }

    @Test
    @DisplayName("性能超过 100% 封顶为 1，同时保留原始值供排查（标准工时偏大）")
    void performanceCapped() {
        EquipmentOeeResult r = EquipmentOeeCalculator.compute(
                List.of(new EquipmentInfo(EQ, "EQ-1", "设备1")),
                List.of(new SpanRow(EQ, "RUNNING", FROM, FROM.plusMinutes(30))),
                List.of(new OutputRow(EQ, new BigDecimal("10"), BigDecimal.ZERO, new BigDecimal("60"))),
                FROM, TO, null);

        EquipmentOeeRow row = r.rows().get(0);
        assertEquals(1.0, row.performance());
        assertTrue(row.performanceRaw() > 1.0);
        assertTrue(row.oee() <= 1.0);
    }
}
