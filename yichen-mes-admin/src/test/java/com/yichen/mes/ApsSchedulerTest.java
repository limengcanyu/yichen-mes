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
 * M23-APS1 规则排程的纯计算部分：不连库，直接测日历与调度。
 * <p>锚点统一用 2026-12-21（周一）08:00，避免「跑在周末」把断言变得不确定。
 */
class ApsSchedulerTest {

    private static final LocalDateTime MON = LocalDateTime.of(2026, 12, 21, 8, 0);
    private static final Long ST_A = 100L;
    private static final Long ST_B = 200L;

    private final ApsCalendar cal = ApsCalendar.fallback(); // 周一至周五，08:00 起，480 分钟/天

    @Test
    @DisplayName("日历：跨周末从下个工作日开工")
    void calendarSkipsWeekend() {
        LocalDateTime friday = LocalDateTime.of(2026, 12, 18, 15, 0); // 周五，当天只剩 60 分钟
        LocalDateTime end = cal.advance(friday, 120);
        assertEquals(LocalDateTime.of(2026, 12, 21, 9, 0), end);
    }

    @Test
    @DisplayName("日历：工序跨天时按天拆开，不把夜里算成工作")
    void calendarSplitAcrossDays() {
        LocalDateTime monday = LocalDateTime.of(2026, 12, 21, 14, 0); // 当天只剩 120 分钟
        LocalDateTime end = cal.advance(monday, 600);
        assertEquals(LocalDateTime.of(2026, 12, 22, 16, 0), end);
    }

    @Test
    @DisplayName("日历：非工作日直接后移，不返回周末时刻")
    void calendarNonWorkingDayMovesForward() {
        LocalDateTime saturday = LocalDateTime.of(2026, 12, 19, 10, 0);
        assertEquals(MON, cal.nextWorkingMoment(saturday));
    }

    @Test
    @DisplayName("排程：EDD 交期近的先拿资源，哪怕工单号更大")
    void eddOrderWins() {
        ApsScheduler scheduler = new ApsScheduler();
        ApsScheduler.OrderDemand late = order(1L, "WO-late", LocalDateTime.of(2026, 12, 25, 17, 0), 1
                , op(11L, 10, 120L));
        ApsScheduler.OrderDemand urgent = order(2L, "WO-urgent", LocalDateTime.of(2026, 12, 22, 17, 0), 9
                , op(21L, 10, 120L));
        List<ApsScheduler.ScheduledOperation> out = scheduler.schedule(List.of(late, urgent),
                Map.of(ST_A, cal), cal, List.of(), MON);

        LocalDateTime lateStart = startOf(out, 1L, 10);
        LocalDateTime urgentStart = startOf(out, 2L, 10);
        assertTrue(urgentStart.isBefore(lateStart), "交期更近的工单应先开工");
        assertEquals(MON, urgentStart);
    }

    @Test
    @DisplayName("排程：交期相同时按优先级升序（1 最高）")
    void priorityBreaksTie() {
        LocalDateTime due = LocalDateTime.of(2026, 12, 25, 17, 0);
        ApsScheduler.OrderDemand low = order(1L, "WO-low", due, 9, op(11L, 10, 60L));
        ApsScheduler.OrderDemand high = order(2L, "WO-high", due, 1, op(21L, 10, 60L));
        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler()
                .schedule(List.of(low, high), Map.of(ST_A, cal), cal, List.of(), MON);
        assertEquals(MON, startOf(out, 2L, 10));
        assertEquals(MON.plusMinutes(60), startOf(out, 1L, 10));
    }

    @Test
    @DisplayName("排程：同一工位串行，后一道不覆盖前一道")
    void stationSerialized() {
        ApsScheduler.OrderDemand a = order(1L, "WO-a", LocalDateTime.of(2026, 12, 22, 17, 0), 1, op(11L, 10, 120L));
        ApsScheduler.OrderDemand b = order(2L, "WO-b", LocalDateTime.of(2026, 12, 23, 17, 0), 1, op(21L, 10, 120L));
        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler()
                .schedule(List.of(a, b), Map.of(ST_A, cal), cal, List.of(), MON);

        LocalDateTime aEnd = endOf(out, 1L, 10);
        LocalDateTime bStart = startOf(out, 2L, 10);
        assertFalse(bStart.isBefore(aEnd), "同工位第二张工单不能与前一张重叠");
    }

    @Test
    @DisplayName("排程：工单内工序严格串行，前序没结束不能开下一道")
    void operationsRunInSequence() {
        ApsScheduler.OrderDemand one = new ApsScheduler.OrderDemand(1L, "WO-1", localDue(25), 1, null,
                List.of(new ApsScheduler.OperationDemand(11L, 10, "车", 90, List.of(ST_A)),
                        new ApsScheduler.OperationDemand(12L, 20, "铣", 90, List.of(ST_A))));
        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler()
                .schedule(List.of(one), Map.of(ST_A, cal), cal, List.of(), MON);
        assertEquals(MON, startOf(out, 1L, 10));
        assertEquals(MON.plusMinutes(90), startOf(out, 1L, 20));
    }

    @Test
    @DisplayName("排程：首选工位被占用时挑最早可用的另一台")
    void picksEarliestFreeStation() {
        ApsScheduler.OrderDemand one = new ApsScheduler.OrderDemand(1L, "WO-1", localDue(25), 1, null,
                List.of(new ApsScheduler.OperationDemand(11L, 10, "车", 60, List.of(ST_A, ST_B))));
        List<ApsScheduler.BusySlot> busy = List.of(
                new ApsScheduler.BusySlot(ST_A, MON, MON.plusHours(4)));
        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler()
                .schedule(List.of(one), Map.of(ST_A, cal, ST_B, cal), cal, busy, MON);
        assertEquals(ST_B, out.get(0).stationId());
        assertEquals(MON, out.get(0).start());
    }

    @Test
    @DisplayName("排程：没有候选工位的工序标记未排程并说明原因，不阻塞其它工序")
    void unscheduledWithoutStation() {
        ApsScheduler.OrderDemand one = new ApsScheduler.OrderDemand(1L, "WO-1", localDue(25), 1, null,
                List.of(new ApsScheduler.OperationDemand(11L, 10, "热处理", 60, List.of()),
                        new ApsScheduler.OperationDemand(12L, 20, "磨", 60, List.of(ST_A))));
        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler()
                .schedule(List.of(one), Map.of(ST_A, cal), cal, List.of(), MON);

        assertFalse(out.get(0).scheduled());
        assertNotNull(out.get(0).message());
        assertTrue(out.get(1).scheduled(), "后续工序该照排，不能因前一道没工位就整单放弃");
    }

    @Test
    @DisplayName("排程：notBefore（工单最早开工）不早于锚点")
    void respectsNotBefore() {
        LocalDateTime later = MON.plusDays(1);
        ApsScheduler.OrderDemand one = new ApsScheduler.OrderDemand(1L, "WO-1", localDue(28), 1, later,
                List.of(new ApsScheduler.OperationDemand(11L, 10, "车", 60, List.of(ST_A))));
        List<ApsScheduler.ScheduledOperation> out = new ApsScheduler()
                .schedule(List.of(one), Map.of(ST_A, cal), cal, List.of(), MON);
        assertEquals(later, out.get(0).start());
    }

    // ---------------------------------------------------------------- 小工具

    private LocalDateTime localDue(int dayOfMonth) {
        return LocalDateTime.of(2026, 12, dayOfMonth, 17, 0);
    }

    private ApsScheduler.OrderDemand order(Long id, String docNo, LocalDateTime due, int priority,
                                           ApsScheduler.OperationDemand... ops) {
        return new ApsScheduler.OrderDemand(id, docNo, due, priority, null, List.of(ops));
    }

    private ApsScheduler.OperationDemand op(Long operationId, int seq, long minutes) {
        return new ApsScheduler.OperationDemand(operationId, seq, "工序" + seq, minutes, List.of(ST_A));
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
