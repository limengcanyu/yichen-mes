package com.yichen.mes.execution.aps;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 规则排程（APS 一期）：纯计算，不碰数据库。
 *
 * <p>排序 = EDD（交期近的先排）→ 优先级升序（1 最高）→ id 升序；工单内按工序 seq 严格串行；
 * 同一工位串行占用（找最早能放下的空隙）。不做求解器、不做工序重叠、不做工位并行。
 */
public class ApsScheduler {

    /** 工单的排程需求 */
    public record OrderDemand(Long workOrderId, String docNo, LocalDateTime dueTime, int priority,
                              LocalDateTime notBefore, List<OperationDemand> operations) {
    }

    /** 一道工序的排程需求：候选工位 + 时长（分钟） */
    public record OperationDemand(Long operationId, int seq, String name, long minutes,
                                  List<Long> candidateStationIds) {
    }

    /** 工位已被占用的区间 */
    public record BusySlot(Long stationId, LocalDateTime start, LocalDateTime end) {
    }

    /** 排程结果（scheduled=false 表示排不出，message 说明原因） */
    public record ScheduledOperation(Long workOrderId, int seq, Long operationId, Long stationId,
                                     LocalDateTime start, LocalDateTime end, boolean scheduled,
                                     String message) {
    }

    /**
     * @param orders            参与的工单（调用方只传可排状态的）
     * @param stationCalendars  可用工位 → 日历
     * @param fallback          工位未配日历时用
     * @param busy              已占用区间（其他工单已在库里的计划）
     * @param anchor            基准时间：所有工序不早于它
     */
    public List<ScheduledOperation> schedule(List<OrderDemand> orders,
                                             Map<Long, ApsCalendar> stationCalendars,
                                             ApsCalendar fallback,
                                             List<BusySlot> busy,
                                             LocalDateTime anchor) {
        List<OrderDemand> ordered = new ArrayList<>(orders);
        ordered.sort(Comparator
                .comparing((OrderDemand o) -> o.dueTime() == null ? LocalDateTime.MAX : o.dueTime())
                .thenComparingInt(OrderDemand::priority)
                .thenComparingLong(OrderDemand::workOrderId));

        Map<Long, List<BusySlot>> byStation = new HashMap<>();
        for (BusySlot slot : busy) {
            byStation.computeIfAbsent(slot.stationId(), k -> new ArrayList<>()).add(slot);
        }
        byStation.values().forEach(list -> list.sort(Comparator.comparing(BusySlot::start)));

        List<ScheduledOperation> out = new ArrayList<>();
        for (OrderDemand order : ordered) {
            LocalDateTime cursor = anchor;
            if (order.notBefore() != null && order.notBefore().isAfter(cursor)) {
                cursor = order.notBefore();
            }
            for (OperationDemand op : order.operations()) {
                if (op.candidateStationIds() == null || op.candidateStationIds().isEmpty()) {
                    out.add(new ScheduledOperation(order.workOrderId(), op.seq(), op.operationId(), null,
                            null, null, false, "工序「" + op.name() + "」没有可用工位，未排程"));
                    continue;
                }
                Long bestStation = null;
                LocalDateTime bestStart = null;
                LocalDateTime bestEnd = null;
                for (Long stationId : op.candidateStationIds()) {
                    ApsCalendar cal = stationCalendars.getOrDefault(stationId, fallback);
                    LocalDateTime start = findSlot(byStation, stationId, cursor, op.minutes(), cal);
                    LocalDateTime end = cal.advance(start, op.minutes());
                    if (bestStart == null || start.isBefore(bestStart)
                            || (start.isEqual(bestStart) && stationId < bestStation)) {
                        bestStation = stationId;
                        bestStart = start;
                        bestEnd = end;
                    }
                }
                List<BusySlot> slots = byStation.computeIfAbsent(bestStation, k -> new ArrayList<>());
                slots.add(new BusySlot(bestStation, bestStart, bestEnd));
                slots.sort(Comparator.comparing(BusySlot::start));
                out.add(new ScheduledOperation(order.workOrderId(), op.seq(), op.operationId(), bestStation,
                        bestStart, bestEnd, true, null));
                cursor = bestEnd;
            }
        }
        return out;
    }

    /** 在工位的已占用区间之间找第一个放得下的开始时刻（尾段无上界，所以只要有候选工位就必有解） */
    private LocalDateTime findSlot(Map<Long, List<BusySlot>> byStation, Long stationId,
                                   LocalDateTime earliest, long minutes, ApsCalendar cal) {
        List<BusySlot> slots = byStation.getOrDefault(stationId, List.of());
        LocalDateTime cur = cal.nextWorkingMoment(earliest);
        for (BusySlot slot : slots) {
            if (!slot.end().isAfter(cur)) {
                continue;
            }
            // 空隙必须真放得下整道工序：只判断「有空隙」而不判时长，会算出与被占区间重叠的结束时间
            if (slot.start().isAfter(cur) && cal.fits(cur, slot.start(), minutes)) {
                return cur;
            }
            cur = cal.nextWorkingMoment(slot.end());
        }
        return cur;
    }
}
