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
 * M23-APS2 倒排排程的纯计算部分：不连库，直接测日历回退与倒排算法。
 * <p>锚点统一用 2026-12-21（周一）08:00；日历与 APS-1 同款（周一至周五，08:00 起 480 分钟 → 16:00 下班）。
 */
class ApsBackwardSchedulingTest {

    private static final LocalDateTime MON = LocalDateTime.of(2026, 12, 21, 8, 0);
    private static final LocalDateTime FRI = LocalDateTime.of(2026, 12, 18, 8, 0);
    private static final Long ST_A = 100L;
    private static final Long ST_B = 200L;

    private final ApsCalendar cal = ApsCalendar.fallback();

    @Test
    @DisplayName("日历：回退不出当天")
    void rewindStaysInDay() {
        LocalDateTime from = LocalDateTime.of(2026, 12, 21, 16, 0);
        assertEquals(LocalDateTime.of(2026, 12, 21, 14, 0), cal.rewind(from, 120));
    }

    @Test
    @DisplayName("日历：回退跨到上一工作日下班前")
    void rewindCrossesToPreviousDay() {
        // 周一 09:00 那天只走了 60 分钟，倒推 120 分钟要退到上周五 15:00
        LocalDateTime from = LocalDateTime.of(2026, 12, 21, 9, 0);
        assertEquals(LocalDateTime.of(2026, 12, 18, 15, 0), cal.rewind(from, 120));
    }

    @Test
    @DisplayName("日历：回退跳过周末")
    void rewindSkipsWeekend() {
        LocalDateTime from = LocalDateTime.of(2026, 12, 21, 8, 30);
        assertEquals(LocalDateTime.of(2026, 12, 18, 15, 30), cal.rewind(from, 60));
    }

    @Test
    @DisplayName("日历：已下班与非工作日都归到「上一段可工作时间」的末尾")
    void previousMomentAfterShift() {
        assertEquals(LocalDateTime.of(2026, 12, 21, 16, 0),
                cal.previousWorkingMoment(LocalDateTime.of(2026, 12, 21, 18, 0)));
        assertEquals(LocalDateTime.of(2026, 12, 18, 16, 0),
                cal.previousWorkingMoment(LocalDateTime.of(2026, 12, 20, 10, 0))); // 周日
    }

    @Test
    @DisplayName("倒排：工序按逆序从交期往前排")
    void backwardOperatesReverseOrder() {
        LocalDateTime due = LocalDateTime.of(2026, 12, 21, 16, 0);
        ApsScheduler.OrderDemand one = new ApsScheduler.OrderDemand(1L, "WO-1", due, 1, null,
                List.of(new ApsScheduler.OperationDemand(11L, 10, "车", 50, List.of(ST_A)),
                        new ApsScheduler.OperationDemand(12L, 20, "铣", 50, List.of(ST_A))));
        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler()
                .scheduleBackward(List.of(one), Map.of(ST_A, cal), cal, List.of());

        assertEquals(LocalDateTime.of(2026, 12, 21, 15, 10), startOf(out, 1L, 20));
        assertEquals(due, endOf(out, 1L, 20));
        assertEquals(LocalDateTime.of(2026, 12, 21, 14, 20), startOf(out, 1L, 10));
        assertEquals(LocalDateTime.of(2026, 12, 21, 15, 10), endOf(out, 1L, 10));
    }

    @Test
    @DisplayName("倒排：工位被占则整体前移，不覆盖既有占用")
    void backwardAvoidsBusy() {
        LocalDateTime due = LocalDateTime.of(2026, 12, 21, 16, 0);
        ApsScheduler.OrderDemand one = new ApsScheduler.OrderDemand(1L, "WO-1", due, 1, null,
                List.of(new ApsScheduler.OperationDemand(11L, 10, "车", 50, List.of(ST_A)),
                        new ApsScheduler.OperationDemand(12L, 20, "铣", 50, List.of(ST_A))));
        List<ApsScheduler.BusySlot> busy = List.of(new ApsScheduler.BusySlot(ST_A,
                LocalDateTime.of(2026, 12, 21, 14, 30), due));
        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler()
                .scheduleBackward(List.of(one), Map.of(ST_A, cal), cal, busy);

        // OP20 原本要放 [15:10,16:00)，撞上占用后整体退到 [13:40,14:30)
        assertEquals(LocalDateTime.of(2026, 12, 21, 13, 40), startOf(out, 1L, 20));
        assertEquals(LocalDateTime.of(2026, 12, 21, 14, 30), endOf(out, 1L, 20));
        assertEquals(LocalDateTime.of(2026, 12, 21, 12, 50), startOf(out, 1L, 10));
    }

    @Test
    @DisplayName("倒排：交期压到当天做不完时，结果早于基准原样返回（不截断成做不到的计划）")
    void backwardLatenessNotClipped() {
        LocalDateTime due = LocalDateTime.of(2026, 12, 21, 9, 0);
        ApsScheduler.OrderDemand one = new ApsScheduler.OrderDemand(1L, "WO-1", due, 1, null,
                List.of(new ApsScheduler.OperationDemand(11L, 10, "车", 100, List.of(ST_A))));
        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler()
                .scheduleBackward(List.of(one), Map.of(ST_A, cal), cal, List.of());

        assertTrue(out.get(0).scheduled());
        assertEquals(LocalDateTime.of(2026, 12, 18, 15, 20), out.get(0).start(),
                "周一只有 60 分钟可用，剩下 40 分钟必须回退到上周五下班前（16:00 往前 40 分钟）");
    }

    @Test
    @DisplayName("倒排：没有交期的工单跳过并说明原因")
    void backwardSkipsOrderWithoutDue() {
        ApsScheduler.OrderDemand one = new ApsScheduler.OrderDemand(1L, "WO-1", null, 1, null,
                List.of(new ApsScheduler.OperationDemand(11L, 10, "车", 50, List.of(ST_A))));
        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler()
                .scheduleBackward(List.of(one), Map.of(ST_A, cal), cal, List.of());

        assertFalse(out.get(0).scheduled());
        assertTrue(out.get(0).message().contains("无交期"));
    }

    @Test
    @DisplayName("倒排：交期远的先排（近的反而后拿资源）")
    void farDueFirstInBackward() {
        LocalDateTime dueA = LocalDateTime.of(2026, 12, 21, 16, 0);
        LocalDateTime dueB = LocalDateTime.of(2026, 12, 21, 15, 0);
        ApsScheduler.OrderDemand a = new ApsScheduler.OrderDemand(1L, "WO-a", dueA, 1, null,
                List.of(new ApsScheduler.OperationDemand(11L, 10, "车", 100, List.of(ST_A))));
        ApsScheduler.OrderDemand b = new ApsScheduler.OrderDemand(2L, "WO-b", dueB, 1, null,
                List.of(new ApsScheduler.OperationDemand(21L, 10, "车", 100, List.of(ST_A))));
        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler()
                .scheduleBackward(List.of(a, b), Map.of(ST_A, cal), cal, List.of());

        assertEquals(LocalDateTime.of(2026, 12, 21, 14, 20), startOf(out, 1L, 10), "交期远的先占住交期前的时段");
        assertEquals(LocalDateTime.of(2026, 12, 21, 12, 40), startOf(out, 2L, 10), "交期近的只能再往前挪");
    }

    @Test
    @DisplayName("倒排：首选工位被占时挑结束最晚的另一台（倒排的「最晚」语义）")
    void backwardPicksLatestStation() {
        LocalDateTime due = LocalDateTime.of(2026, 12, 21, 16, 0);
        ApsScheduler.OrderDemand one = new ApsScheduler.OrderDemand(1L, "WO-1", due, 1, null,
                List.of(new ApsScheduler.OperationDemand(11L, 10, "车", 60, List.of(ST_A, ST_B))));
        List<ApsScheduler.BusySlot> busy = List.of(new ApsScheduler.BusySlot(ST_A,
                LocalDateTime.of(2026, 12, 21, 14, 0), due));
        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler()
                .scheduleBackward(List.of(one), Map.of(ST_A, cal, ST_B, cal), cal, busy);

        assertEquals(ST_B, out.get(0).stationId(), "ST_A 被占，应选空着的 ST_B");
        assertEquals(LocalDateTime.of(2026, 12, 21, 15, 0), out.get(0).start());
    }

    private LocalDateTime startOf(List<ApsScheduler.ScheduledOperation> out, Long workOrderId, int seq) {
        return find(out, workOrderId, seq).start();
    }

    private LocalDateTime endOf(List<ApsScheduler.ScheduledOperation> out, Long workOrderId, int seq) {
        return find(out, workOrderId, seq).end();
    }

    private ApsScheduler.ScheduledOperation find(List<ApsScheduler.ScheduledOperation> out,
                                                 Long workOrderId, int seq) {
        return out.stream().filter(o -> o.workOrderId().equals(workOrderId) && o.seq() == seq)
                .findFirst().orElseThrow();
    }
}
