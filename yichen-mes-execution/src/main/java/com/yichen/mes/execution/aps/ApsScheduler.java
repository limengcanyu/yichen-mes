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
 * 同一工位串行占用（找最早能放下的空隙）。不做求解器、不做工序重叠。
 *
 * <p>工位并行产能（`base_station.capacity`）不改变上面的规则，只改变「一道工序占多久」：
 * 需求里带每工位占用分钟表时，按选定工位各自的并行度折算；不带就是串行。
 */
public class ApsScheduler {

    /** 工单的排程需求 */
    public record OrderDemand(Long workOrderId, String docNo, LocalDateTime dueTime, int priority,
                              LocalDateTime notBefore, List<OperationDemand> operations) {
    }

    /**
     * 一道工序的排程需求：候选工位 + 时长（分钟）。
     *
     * <p>{@code minutes} 是**工作分钟**（数量 × 单件工时），用于说明与兜底；
     * {@code minutesByStation} 是「在这台工位上实际占用多少墙钟分钟」，由并行度折算而来
     * （占用 = ceil(工作分钟 / 并行度)）。为空表示所有候选工位都按 {@code minutes} 串行占用，
     * 也就是 APS-1/2 的原行为。
     *
     * <p>为什么不先折成一个数：同一道工序的候选工位并行度可能不同，取最大会让「排到慢工位」
     * 的计划比实际短、取平均两台都不对。折算必须发生在**选定工位之后**。
     */
    public record OperationDemand(Long operationId, int seq, String name, long minutes,
                                  List<Long> candidateStationIds,
                                  Map<Long, Long> minutesByStation) {

        /** 兼容串行（并行度全为 1）的老调用与测试 */
        public OperationDemand(Long operationId, int seq, String name, long minutes,
                               List<Long> candidateStationIds) {
            this(operationId, seq, name, minutes, candidateStationIds, Map.of());
        }

        /** 该工位上的占用分钟；没有折算表就回落到工作分钟（串行） */
        public long minutesOn(Long stationId) {
            Long occupy = minutesByStation == null ? null : minutesByStation.get(stationId);
            return occupy == null ? minutes : occupy;
        }
    }

    /**
     * 并行产能折算：占用分钟 = ceil(工作分钟 / 并行度)，最少 1。
     *
     * <p>向上取整而不是四舍五入——计划不能比实际更快，否则交期判定会偏乐观。
     * 并行度 ≤ 1（含未填）一律按串行返回工作分钟。
     */
    public static long occupyMinutes(long workMinutes, int capacity) {
        long work = Math.max(workMinutes, 1);
        if (capacity <= 1) {
            return work;
        }
        return Math.max((work + capacity - 1) / capacity, 1);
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
                    long occupy = op.minutesOn(stationId);
                    LocalDateTime start = findSlot(byStation, stationId, cursor, occupy, cal);
                    LocalDateTime end = cal.advance(start, occupy);
                    // 先比开工（越早越好）；同一刻开工时比完工（并行度高的工位做完更早，该它先上），
                    // 再比工位号保证结果稳定。串行场景下三者等价，与 APS-1 结果完全一致。
                    if (bestStart == null || start.isBefore(bestStart)
                            || (start.isEqual(bestStart) && end.isBefore(bestEnd))
                            || (start.isEqual(bestStart) && end.isEqual(bestEnd) && stationId < bestStation)) {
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

    /**
     * 倒排：以交期为上界，从末工序往前推，回答「最晚必须什么时候开工」。
     *
     * <p>与 {@link #schedule} 唯一的差别是推进方向与排序方向（交期远的先占后面），
     * 工单内串行、同工位串行、排除自身占用这些约束完全一致。
     * 无交期的工单排不出来（没有上界），返回 {@code scheduled=false} 交给调用方说明原因。
     */
    public List<ScheduledOperation> scheduleBackward(List<OrderDemand> orders,
                                                     Map<Long, ApsCalendar> stationCalendars,
                                                     ApsCalendar fallback,
                                                     List<BusySlot> busy) {
        List<OrderDemand> ordered = new ArrayList<>(orders);
        ordered.sort(Comparator
                .comparing((OrderDemand o) -> o.dueTime() == null ? LocalDateTime.MIN : o.dueTime())
                .reversed()
                .thenComparingInt(OrderDemand::priority)
                .thenComparingLong(OrderDemand::workOrderId));

        Map<Long, List<BusySlot>> byStation = new HashMap<>();
        for (BusySlot slot : busy) {
            byStation.computeIfAbsent(slot.stationId(), k -> new ArrayList<>()).add(slot);
        }
        byStation.values().forEach(list -> list.sort(Comparator.comparing(BusySlot::start)));

        List<ScheduledOperation> out = new ArrayList<>();
        for (OrderDemand order : ordered) {
            if (order.dueTime() == null) {
                for (OperationDemand op : order.operations()) {
                    out.add(new ScheduledOperation(order.workOrderId(), op.seq(), op.operationId(), null,
                            null, null, false, "工单无交期，无法倒排"));
                }
                continue;
            }
            // 上界从交期开始，逐道往前收；工序逆序推进
            LocalDateTime ceiling = order.dueTime();
            List<OperationDemand> ops = new ArrayList<>(order.operations());
            ops.sort(Comparator.comparingInt(OperationDemand::seq).reversed());
            for (OperationDemand op : ops) {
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
                    long occupy = op.minutesOn(stationId);
                    LocalDateTime start = findSlotBackward(byStation, stationId, ceiling, occupy, cal);
                    LocalDateTime end = cal.advance(start, occupy);
                    // 倒排要「最晚」：开工越晚越留余量；同一刻开工（=同完工）取工位号小的保证稳定。
                    // 并行度不同的两台，晚开工的那台占用更短——正是想要的
                    if (bestStart == null || start.isAfter(bestStart)
                            || (start.isEqual(bestStart) && end.isAfter(bestEnd))
                            || (start.isEqual(bestStart) && end.isEqual(bestEnd) && stationId < bestStation)) {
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
                ceiling = bestStart;
            }
        }
        // 输出按工单 → seq 升序，调用方不用再排（倒排是逆序算出来的）
        out.sort(Comparator.comparing(ScheduledOperation::workOrderId).thenComparingInt(ScheduledOperation::seq));
        return out;
    }

    /**
     * 从后往前找位置：以 latestEnd 为上界放 minutes 分钟，避开 busy。
     *
     * <p>一次检查全部区间而不是逐个避让——逐个避让在「两个区间紧邻」时会退化成多次重试，
     * 且容易漏掉后一个。
     */
    private LocalDateTime findSlotBackward(Map<Long, List<BusySlot>> byStation, Long stationId,
                                           LocalDateTime latestEnd, long minutes, ApsCalendar cal) {
        List<BusySlot> slots = byStation.getOrDefault(stationId, List.of());
        LocalDateTime cur = cal.previousWorkingMoment(latestEnd);
        for (int guard = 0; guard < 1000; guard++) {
            LocalDateTime start = cal.rewind(cur, minutes);
            LocalDateTime conflictStart = null;
            for (BusySlot slot : slots) {
                // [start, cur) 与 [slot.start, slot.end) 相交
                if (start.isBefore(slot.end()) && cur.isAfter(slot.start())) {
                    if (conflictStart == null || slot.start().isBefore(conflictStart)) {
                        conflictStart = slot.start();
                    }
                }
            }
            if (conflictStart == null) {
                return start;
            }
            cur = cal.previousWorkingMoment(conflictStart);
        }
        throw new IllegalStateException("倒排找不到位置：工位 " + stationId + " 的占用区间过多");
    }
}
