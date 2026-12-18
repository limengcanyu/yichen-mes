package com.yichen.mes;

import com.yichen.mes.execution.aps.ApsCalendar;
import com.yichen.mes.execution.aps.ApsScheduler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M23-APS3B 工位并行产能的纯计算部分：折算公式 + 按工位各自折算后的排程结果。
 *
 * <p>日历统一用四小时班（08:00 起 240 分钟 → 12:00 下班），数字小、一眼能算。
 */
class ApsParallelCapacityTest {

    private static final Long ST_SLOW = 1L;
    private static final Long ST_FAST = 2L;

    private static final LocalDateTime ANCHOR = LocalDateTime.of(2026, 12, 21, 8, 0);

    private final ApsCalendar cal = new ApsCalendar("1111100", "08:00", 240);

    @Test
    @DisplayName("折算：25 分 / 1 → 25，/2 → 13，/4 → 7（向上取整，计划不比实际快）")
    void occupyRoundsUp() {
        assertEquals(25, ApsScheduler.occupyMinutes(25, 1));
        assertEquals(13, ApsScheduler.occupyMinutes(25, 2));
        assertEquals(7, ApsScheduler.occupyMinutes(25, 4), "6.25 必须向上取整成 7");
    }

    @Test
    @DisplayName("折算：最少 1 分钟（1 分 / 4 不能折成 0，0 分钟等于不占时间）")
    void occupyAtLeastOneMinute() {
        assertEquals(1, ApsScheduler.occupyMinutes(1, 4));
        assertEquals(1, ApsScheduler.occupyMinutes(0, 4), "工作分钟异常也至少占 1 分钟");
        assertEquals(2, ApsScheduler.occupyMinutes(3, 2), "3 / 2 = 1.5 向上取整成 2");
    }

    @Test
    @DisplayName("无折算表：回落工作分钟，与 APS-1/2 串行结果一致")
    void fallsBackToSerial() {
        ApsScheduler.OperationDemand op = new ApsScheduler.OperationDemand(
                10L, 10, "车削", 100, List.of(ST_SLOW));

        assertEquals(100, op.minutesOn(ST_SLOW));
        List<ApsScheduler.ScheduledOperation> out = schedule(op);
        assertEquals(ANCHOR, out.get(0).start());
        assertEquals(LocalDateTime.of(2026, 12, 21, 9, 40), out.get(0).end());
    }

    @Test
    @DisplayName("同工位并行度 2：100 工作分钟 → 50 分钟墙钟")
    void parallelHalvesOccupancy() {
        ApsScheduler.OperationDemand op = new ApsScheduler.OperationDemand(
                10L, 10, "车削", 100, List.of(ST_FAST), Map.of(ST_FAST, 50L));

        List<ApsScheduler.ScheduledOperation> out = schedule(op);
        assertEquals(LocalDateTime.of(2026, 12, 21, 8, 50), out.get(0).end());
    }

    @Test
    @DisplayName("两候选工位并行度不同：选结束更早的那台（并行度 2），而不是固定第一台")
    void picksFasterStation() {
        ApsScheduler.OperationDemand op = new ApsScheduler.OperationDemand(
                10L, 10, "车削", 100, List.of(ST_SLOW, ST_FAST), Map.of(ST_SLOW, 100L, ST_FAST, 50L));

        List<ApsScheduler.ScheduledOperation> out = schedule(op);
        assertEquals(ST_FAST, out.get(0).stationId(), "慢工位要 100 分钟，快工位 50 分钟，当然选快的");
        assertEquals(LocalDateTime.of(2026, 12, 21, 8, 50), out.get(0).end());
    }

    @Test
    @DisplayName("并行不等于能插队：并行度 2 的工位已被占用，选另一台空闲的")
    void parallelDoesNotAllowOverlap() {
        ApsScheduler.OperationDemand op = new ApsScheduler.OperationDemand(
                10L, 10, "车削", 100, List.of(ST_SLOW, ST_FAST), Map.of(ST_SLOW, 100L, ST_FAST, 50L));
        List<ApsScheduler.BusySlot> busy = List.of(new ApsScheduler.BusySlot(
                ST_FAST, ANCHOR, LocalDateTime.of(2026, 12, 21, 10, 0)));

        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler().schedule(
                List.of(new ApsScheduler.OrderDemand(1L, "WO-1", null, 5, null, List.of(op))),
                Map.of(ST_SLOW, cal, ST_FAST, cal), cal, busy, ANCHOR);

        assertEquals(ST_SLOW, out.get(0).stationId(),
                "并行度只缩短单道工序时长，占用期内工位仍被独占，不能两个工序叠在一台机器上");
        assertEquals(ANCHOR, out.get(0).start());
    }

    @Test
    @DisplayName("倒排同样按并行度折算：交期 10:00、50 分钟 → 09:10 开工")
    void backwardUsesParallelMinutes() {
        ApsScheduler.OperationDemand op = new ApsScheduler.OperationDemand(
                10L, 10, "车削", 100, List.of(ST_FAST), Map.of(ST_FAST, 50L));
        ApsScheduler.OrderDemand demand = new ApsScheduler.OrderDemand(
                1L, "WO-1", LocalDateTime.of(2026, 12, 21, 10, 0), 5, null, List.of(op));

        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler().scheduleBackward(
                List.of(demand), Map.of(ST_FAST, cal), cal, List.of());

        assertEquals(LocalDateTime.of(2026, 12, 21, 9, 10), out.get(0).start());
        assertEquals(LocalDateTime.of(2026, 12, 21, 10, 0), out.get(0).end());
    }

    @Test
    @DisplayName("并行度不改变工单内工序串行：OP10（并行 2）结束 = OP20 开始")
    void operationsStaySerialWithinOrder() {
        ApsScheduler.OperationDemand op10 = new ApsScheduler.OperationDemand(
                10L, 10, "车削", 100, List.of(ST_FAST), Map.of(ST_FAST, 50L));
        ApsScheduler.OperationDemand op20 = new ApsScheduler.OperationDemand(
                20L, 20, "包装", 30, List.of(ST_FAST), Map.of(ST_FAST, 30L));
        ApsScheduler.OrderDemand demand = new ApsScheduler.OrderDemand(
                1L, "WO-1", null, 5, null, List.of(op10, op20));

        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler().schedule(
                List.of(demand), Map.of(ST_FAST, cal), cal, List.of(), ANCHOR);

        assertEquals(LocalDateTime.of(2026, 12, 21, 8, 50), out.get(0).end());
        assertEquals(out.get(0).end(), out.get(1).start(), "后道必须等前道做完，并行度不能让它插队");
        assertEquals(LocalDateTime.of(2026, 12, 21, 9, 20), out.get(1).end());
    }

    // ---------------------------------------------------------------- 夹具

    private List<ApsScheduler.ScheduledOperation> schedule(ApsScheduler.OperationDemand op) {
        ApsScheduler.OrderDemand demand = new ApsScheduler.OrderDemand(
                1L, "WO-1", null, 5, null, List.of(op));
        return new ApsScheduler().schedule(
                List.of(demand), Map.of(ST_SLOW, cal, ST_FAST, cal), cal, List.of(), ANCHOR);
    }
}
