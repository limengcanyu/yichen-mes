package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.base.entity.Calendar;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.entity.Station;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.base.mapper.StationMapper;
import com.yichen.mes.base.service.CalendarService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.aps.ApsCalendar;
import com.yichen.mes.execution.aps.ApsScheduler;
import com.yichen.mes.execution.dto.ApsItemView;
import com.yichen.mes.execution.dto.ApsOrderView;
import com.yichen.mes.execution.dto.ApsPlanRequest;
import com.yichen.mes.execution.dto.ApsPlanView;
import com.yichen.mes.execution.entity.SchedulePlan;
import com.yichen.mes.execution.entity.SchedulePlanItem;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.SchedulePlanItemMapper;
import com.yichen.mes.execution.mapper.SchedulePlanMapper;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.service.ApsScheduleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class ApsScheduleServiceImpl implements ApsScheduleService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 可参与排程的工单状态：已下达/在制的不能被一键改掉在制计划 */
    private static final Set<String> SCHEDULABLE = Set.of("CREATED", "SCHEDULED");

    /** 不参与排程的工位状态 */
    private static final Set<String> BLOCKED_STATION = Set.of("DISABLED", "DOWN", "MAINTENANCE");

    private final SchedulePlanMapper planMapper;
    private final SchedulePlanItemMapper itemMapper;
    private final WorkOrderMapper workOrderMapper;
    private final OperationMapper operationMapper;
    private final StationMapper stationMapper;
    private final CalendarService calendarService;

    @Value("${yichen.mes.aps.default-operation-minutes:60}")
    private long defaultOperationMinutes;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ApsPlanView preview(ApsPlanRequest request) {
        if (request == null || request.getWorkOrderIds() == null || request.getWorkOrderIds().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择要排程的工单");
        }
        List<Long> ids = request.getWorkOrderIds().stream().filter(Objects::nonNull).distinct().toList();
        List<WorkOrder> orders = workOrderMapper.selectBatchIds(ids);
        if (orders.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "所选工单不存在");
        }
        Map<Long, WorkOrder> orderMap = new LinkedHashMap<>();
        orders.forEach(o -> orderMap.put(o.getId(), o));

        Map<Long, List<Operation>> operationsByRouting = loadOperations(orders);
        List<Station> stations = stationMapper.selectList(Wrappers.<Station>lambdaQuery()
                .orderByAsc(Station::getId));
        Map<Long, Station> stationMap = new HashMap<>();
        stations.forEach(s -> stationMap.put(s.getId(), s));

        ApsCalendar fallback = ApsCalendar.fallback();
        Map<Long, ApsCalendar> stationCalendars = new HashMap<>();
        for (Station station : stations) {
            if (!available(station)) {
                continue;
            }
            stationCalendars.put(station.getId(), resolveCalendar(station, fallback));
        }
        Map<String, List<Long>> candidatesByType = new HashMap<>();
        for (Station station : stations) {
            if (available(station) && station.getStationType() != null) {
                candidatesByType.computeIfAbsent(station.getStationType(), k -> new ArrayList<>()).add(station.getId());
            }
        }

        LocalDateTime anchor = request.getAnchorTime() == null ? LocalDateTime.now() : request.getAnchorTime();
        List<ApsScheduler.BusySlot> busy = loadBusySlots(ids);

        List<Long> allAvailable = new ArrayList<>(stationCalendars.keySet());
        allAvailable.sort(Long::compareTo);
        Map<Long, String> fallbackNotes = new HashMap<>();
        Map<Long, LocalDateTime> dueSnapshots = new HashMap<>();

        List<ApsScheduler.OrderDemand> demands = new ArrayList<>();
        for (WorkOrder order : orders) {
            if (!SCHEDULABLE.contains(order.getStatus())) {
                continue;
            }
            List<Operation> ops = operationsByRouting.getOrDefault(order.getRoutingId(), List.of());
            List<ApsScheduler.OperationDemand> opDemands = new ArrayList<>();
            for (Operation op : ops) {
                List<Long> candidates = candidateStations(op, candidatesByType, stationMap);
                if (candidates.isEmpty() && !allAvailable.isEmpty()) {
                    // 主数据常见缺口：工位没填类型 / 工序只填了类型但厂里工位类型为空。
                    // 一期宁可兜到全部可用工位并留痕，也不能因为一个空字段整单排不出来。
                    candidates = allAvailable;
                    fallbackNotes.put(op.getId(), "未命中类型为 " + op.getStationType()
                            + " 的可用工位，按全部可用工位兜底");
                }
                opDemands.add(new ApsScheduler.OperationDemand(op.getId(), op.getSeq(), op.getName(),
                        minutes(order, op), candidates));
            }
            // 交期只认 due_time：plan_end_time 是「计划完工」，应用方案时会被本模块回写，
            // 拿它当交期会让第二次排程用自己的上次结果排序，「是否延期」永远按期（自我参照）。
            // 老工单只填过计划完工的，在 WorkOrderService.create 里已固化成 due_time，V32 也做了回填。
            LocalDateTime due = order.getDueTime();
            dueSnapshots.put(order.getId(), due);
            demands.add(new ApsScheduler.OrderDemand(order.getId(), order.getDocNo(), due,
                    order.getPriority() == null ? 5 : order.getPriority(), order.getPlanStartTime(), opDemands));
        }

        List<ApsScheduler.ScheduledOperation> scheduled = new ApsScheduler()
                .schedule(demands, stationCalendars, fallback, busy, anchor);

        SchedulePlan plan = new SchedulePlan();
        plan.setDocNo(nextDocNo());
        plan.setAnchorTime(anchor);
        plan.setPlanStatus("PREVIEW");
        plan.setOrderCount(orderMap.size());
        plan.setItemCount(0);
        plan.setRemark(request.getRemark());
        planMapper.insert(plan);

        int itemCount = 0;
        Map<Long, List<ApsScheduler.ScheduledOperation>> byOrder = new HashMap<>();
        for (ApsScheduler.ScheduledOperation op : scheduled) {
            byOrder.computeIfAbsent(op.workOrderId(), k -> new ArrayList<>()).add(op);
            String note = op.message() != null ? op.message() : fallbackNotes.get(op.operationId());
            itemCount += insertItem(plan, op.workOrderId(), op.seq(), op.operationId(), op.stationId(),
                    op.start(), op.end(), dueSnapshots.get(op.workOrderId()),
                    op.scheduled() ? "SCHEDULED" : "UNSCHEDULED", note);
        }
        // 不可排状态的工单：每条工序落一条 SKIPPED，工序视图里能看出「为什么没排」
        for (WorkOrder order : orders) {
            if (SCHEDULABLE.contains(order.getStatus())) {
                continue;
            }
            for (Operation op : operationsByRouting.getOrDefault(order.getRoutingId(), List.of())) {
                itemCount += insertItem(plan, order.getId(), op.getSeq(), op.getId(), null, null, null,
                        order.getDueTime() != null ? order.getDueTime() : order.getPlanEndTime(),
                        "SKIPPED", "工单状态 " + order.getStatus() + " 不可排程（已下达或已终止）");
            }
        }
        plan.setItemCount(itemCount);
        planMapper.updateById(plan);
        return detail(plan.getId());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ApsPlanView apply(Long planId) {
        SchedulePlan plan = planMapper.selectById(planId);
        if (plan == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "排程方案不存在");
        }
        if (!"PREVIEW".equals(plan.getPlanStatus())) {
            throw new BusinessException(ErrorCode.APS_PLAN_STATUS_ERROR,
                    "方案 " + plan.getDocNo() + " 当前状态 " + plan.getPlanStatus() + "，只有预览中的方案可以应用");
        }
        List<SchedulePlanItem> items = items(planId);
        Set<Long> orderIds = new HashSet<>();
        items.forEach(i -> orderIds.add(i.getWorkOrderId()));
        Map<Long, WorkOrder> orderMap = new HashMap<>();
        if (!orderIds.isEmpty()) {
            workOrderMapper.selectBatchIds(orderIds).forEach(o -> orderMap.put(o.getId(), o));
        }

        // 预览到点击之间状态可能变了：不再可排的工序降级为 SKIPPED，不覆盖在制计划
        for (SchedulePlanItem item : items) {
            if (!"SCHEDULED".equals(item.getItemStatus())) {
                continue;
            }
            WorkOrder order = orderMap.get(item.getWorkOrderId());
            if (order == null || !SCHEDULABLE.contains(order.getStatus())) {
                item.setItemStatus("SKIPPED");
                item.setMessage("应用时工单已下达或已终止，跳过");
                itemMapper.updateById(item);
            }
        }

        // 回写工单计划日期：首工序开始 → 末工序结束
        Map<Long, List<SchedulePlanItem>> byOrder = new LinkedHashMap<>();
        for (SchedulePlanItem item : items) {
            if ("SCHEDULED".equals(item.getItemStatus())) {
                byOrder.computeIfAbsent(item.getWorkOrderId(), k -> new ArrayList<>()).add(item);
            }
        }
        for (Map.Entry<Long, List<SchedulePlanItem>> entry : byOrder.entrySet()) {
            List<SchedulePlanItem> list = entry.getValue();
            LocalDateTime start = list.stream().map(SchedulePlanItem::getPlanStartTime)
                    .filter(Objects::nonNull).min(LocalDateTime::compareTo).orElse(null);
            LocalDateTime end = list.stream().map(SchedulePlanItem::getPlanEndTime)
                    .filter(Objects::nonNull).max(LocalDateTime::compareTo).orElse(null);
            workOrderMapper.update(null, Wrappers.<WorkOrder>lambdaUpdate()
                    .set(WorkOrder::getPlanStartTime, start)
                    .set(WorkOrder::getPlanEndTime, end)
                    .eq(WorkOrder::getId, entry.getKey()));
        }

        // 同批工单的旧方案置 SUPERSEDED：不置的话占用区间会被重复计算，越排越往后
        supersedeOldPlans(plan, orderIds);

        plan.setPlanStatus("APPLIED");
        planMapper.updateById(plan);
        return detail(planId);
    }

    @Override
    public IPage<SchedulePlan> page(long pageNum, long pageSize) {
        return planMapper.selectPage(new Page<>(pageNum, pageSize),
                Wrappers.<SchedulePlan>lambdaQuery().orderByDesc(SchedulePlan::getCreatedTime)
                        .orderByDesc(SchedulePlan::getId));
    }

    @Override
    public ApsPlanView detail(Long planId) {
        SchedulePlan plan = planMapper.selectById(planId);
        if (plan == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "排程方案不存在");
        }
        List<SchedulePlanItem> items = items(planId);
        Map<Long, WorkOrder> orderMap = new HashMap<>();
        Set<Long> orderIds = new HashSet<>();
        items.forEach(i -> orderIds.add(i.getWorkOrderId()));
        if (!orderIds.isEmpty()) {
            workOrderMapper.selectBatchIds(orderIds).forEach(o -> orderMap.put(o.getId(), o));
        }
        Map<Long, Operation> operationMap = new HashMap<>();
        Map<Long, Station> stationMap = new HashMap<>();
        Set<Long> opIds = new HashSet<>();
        Set<Long> stationIds = new HashSet<>();
        for (SchedulePlanItem item : items) {
            opIds.add(item.getOperationId());
            if (item.getStationId() != null) {
                stationIds.add(item.getStationId());
            }
        }
        if (!opIds.isEmpty()) {
            operationMapper.selectBatchIds(opIds).forEach(o -> operationMap.put(o.getId(), o));
        }
        if (!stationIds.isEmpty()) {
            stationMapper.selectBatchIds(stationIds).forEach(s -> stationMap.put(s.getId(), s));
        }

        ApsPlanView view = new ApsPlanView();
        view.setPlanId(plan.getId());
        view.setDocNo(plan.getDocNo());
        view.setPlanStatus(plan.getPlanStatus());
        view.setAnchorTime(plan.getAnchorTime());
        view.setOrderCount(plan.getOrderCount());
        view.setItemCount(plan.getItemCount());

        List<ApsItemView> itemViews = new ArrayList<>();
        for (SchedulePlanItem item : items) {
            ApsItemView iv = new ApsItemView();
            iv.setWorkOrderId(item.getWorkOrderId());
            iv.setWorkOrderDocNo(orderMap.containsKey(item.getWorkOrderId())
                    ? orderMap.get(item.getWorkOrderId()).getDocNo() : null);
            iv.setSeq(item.getSeq());
            iv.setOperationId(item.getOperationId());
            iv.setOperationName(operationMap.containsKey(item.getOperationId())
                    ? operationMap.get(item.getOperationId()).getName() : null);
            iv.setStationId(item.getStationId());
            Station station = item.getStationId() == null ? null : stationMap.get(item.getStationId());
            iv.setStationCode(station == null ? null : station.getCode());
            iv.setStationName(station == null ? null : station.getName());
            iv.setPlanStartTime(item.getPlanStartTime());
            iv.setPlanEndTime(item.getPlanEndTime());
            iv.setDueTime(item.getDueTime());
            iv.setItemStatus(item.getItemStatus());
            iv.setMessage(item.getMessage());
            itemViews.add(iv);
        }
        itemViews.sort(Comparator.comparing(ApsItemView::getWorkOrderId)
                .thenComparing(ApsItemView::getSeq));
        view.setItems(itemViews);
        view.setOrders(summarize(items, orderMap));
        return view;
    }

    @Override
    public SchedulePlanItem findAppliedItem(Long workOrderId, Integer seq) {
        return itemMapper.selectAppliedItem(workOrderId, seq);
    }

    // ---------------------------------------------------------------- 内部

    private int insertItem(SchedulePlan plan, Long workOrderId, Integer seq, Long operationId, Long stationId,
                           LocalDateTime start, LocalDateTime end, LocalDateTime dueTime,
                           String itemStatus, String message) {
        SchedulePlanItem item = new SchedulePlanItem();
        item.setDocNo(plan.getDocNo());
        item.setPlanId(plan.getId());
        item.setWorkOrderId(workOrderId);
        item.setSeq(seq);
        item.setOperationId(operationId);
        item.setStationId(stationId);
        item.setPlanStartTime(start);
        item.setPlanEndTime(end);
        item.setDueTime(dueTime);
        item.setItemStatus(itemStatus);
        item.setMessage(message == null ? null : message.length() > 200 ? message.substring(0, 200) : message);
        itemMapper.insert(item);
        return 1;
    }

    private List<ApsOrderView> summarize(List<SchedulePlanItem> items, Map<Long, WorkOrder> orderMap) {
        Map<Long, List<SchedulePlanItem>> byOrder = new LinkedHashMap<>();
        items.forEach(i -> byOrder.computeIfAbsent(i.getWorkOrderId(), k -> new ArrayList<>()).add(i));
        List<ApsOrderView> views = new ArrayList<>();
        for (Map.Entry<Long, List<SchedulePlanItem>> entry : byOrder.entrySet()) {
            WorkOrder order = orderMap.get(entry.getKey());
            List<SchedulePlanItem> list = entry.getValue();
            ApsOrderView v = new ApsOrderView();
            v.setWorkOrderId(entry.getKey());
            v.setOrderDocNo(order == null ? null : order.getDocNo());
            v.setStatus(order == null ? null : order.getStatus());
            // 交期取明细里的快照，不回读工单（工单 plan_end_time 已被排程结果覆盖）
            v.setDueTime(list.stream().map(SchedulePlanItem::getDueTime).filter(Objects::nonNull)
                    .findFirst().orElse(null));
            LocalDateTime plannedEnd = list.stream().filter(i -> "SCHEDULED".equals(i.getItemStatus()))
                    .map(SchedulePlanItem::getPlanEndTime).filter(Objects::nonNull)
                    .max(LocalDateTime::compareTo).orElse(null);
            v.setPlannedEndTime(plannedEnd);
            if (plannedEnd != null && v.getDueTime() != null) {
                v.setDelayMinutes(Duration.between(v.getDueTime(), plannedEnd).toMinutes());
            }
            if (list.stream().anyMatch(i -> "UNSCHEDULED".equals(i.getItemStatus()))) {
                v.setItemStatus("UNSCHEDULED");
                v.setMessage(list.stream().filter(i -> "UNSCHEDULED".equals(i.getItemStatus()))
                        .map(SchedulePlanItem::getMessage).filter(Objects::nonNull).findFirst()
                        .orElse("部分工序未排程"));
            } else if (plannedEnd == null) {
                v.setItemStatus("SKIPPED");
                v.setMessage(list.stream().map(SchedulePlanItem::getMessage).filter(Objects::nonNull)
                        .findFirst().orElse("不可排程"));
            } else {
                v.setItemStatus("SCHEDULED");
            }
            views.add(v);
        }
        views.sort(Comparator.comparing(ApsOrderView::getOrderDocNo,
                Comparator.nullsLast(Comparator.naturalOrder())));
        return views;
    }

    private Map<Long, List<Operation>> loadOperations(List<WorkOrder> orders) {
        Set<Long> routingIds = new HashSet<>();
        orders.forEach(o -> {
            if (o.getRoutingId() != null) {
                routingIds.add(o.getRoutingId());
            }
        });
        Map<Long, List<Operation>> map = new HashMap<>();
        if (routingIds.isEmpty()) {
            return map;
        }
        List<Operation> operations = operationMapper.selectList(Wrappers.<Operation>lambdaQuery()
                .in(Operation::getRoutingId, routingIds).orderByAsc(Operation::getSeq));
        operations.forEach(op -> map.computeIfAbsent(op.getRoutingId(), k -> new ArrayList<>()).add(op));
        return map;
    }

    /** 工序时长（分钟）= 计划数量 × 单件标准工时，向上取整；工时没填用兜底值，不能因此排不出来 */
    private long minutes(WorkOrder order, Operation op) {
        BigDecimal perUnit = op.getStdMinutes();
        if (perUnit == null || perUnit.compareTo(BigDecimal.ZERO) <= 0) {
            perUnit = BigDecimal.valueOf(defaultOperationMinutes);
        }
        BigDecimal qty = order.getPlanQty() == null || order.getPlanQty().compareTo(BigDecimal.ZERO) <= 0
                ? BigDecimal.ONE : order.getPlanQty();
        long minutes = qty.multiply(perUnit).setScale(0, RoundingMode.CEILING).longValue();
        return Math.max(minutes, 1);
    }

    private List<Long> candidateStations(Operation op, Map<String, List<Long>> byType, Map<Long, Station> stationMap) {
        if (op.getDefaultStationId() != null) {
            Station preferred = stationMap.get(op.getDefaultStationId());
            if (preferred != null && available(preferred)) {
                return List.of(preferred.getId());
            }
        }
        if (op.getStationType() == null) {
            return List.of();
        }
        return byType.getOrDefault(op.getStationType(), List.of());
    }

    private boolean available(Station station) {
        return station.getStatus() == null || !BLOCKED_STATION.contains(station.getStatus());
    }

    private ApsCalendar resolveCalendar(Station station, ApsCalendar fallback) {
        Calendar calendar = null;
        if (station.getCalendarId() != null) {
            calendar = calendarService.getById(station.getCalendarId());
        }
        if (calendar == null) {
            calendar = calendarService.defaultCalendar();
        }
        return calendar == null ? fallback
                : new ApsCalendar(calendar.getWorkDays(), calendar.getDayStart(), calendar.getDayMinutes());
    }

    /** 已占用区间：APPLIED 方案里、非本次工单、且工单尚未完工的工序 */
    private List<ApsScheduler.BusySlot> loadBusySlots(List<Long> excludeOrderIds) {
        List<SchedulePlan> applied = planMapper.selectList(Wrappers.<SchedulePlan>lambdaQuery()
                .eq(SchedulePlan::getPlanStatus, "APPLIED"));
        if (applied.isEmpty()) {
            return List.of();
        }
        List<Long> planIds = applied.stream().map(SchedulePlan::getId).toList();
        List<SchedulePlanItem> items = itemMapper.selectList(Wrappers.<SchedulePlanItem>lambdaQuery()
                .in(SchedulePlanItem::getPlanId, planIds)
                .eq(SchedulePlanItem::getItemStatus, "SCHEDULED")
                .isNotNull(SchedulePlanItem::getStationId)
                .isNotNull(SchedulePlanItem::getPlanStartTime)
                .isNotNull(SchedulePlanItem::getPlanEndTime));
        Set<Long> excluded = new HashSet<>(excludeOrderIds);
        items.removeIf(i -> excluded.contains(i.getWorkOrderId()));

        Set<Long> orderIds = new HashSet<>();
        items.forEach(i -> orderIds.add(i.getWorkOrderId()));
        if (orderIds.isEmpty()) {
            return List.of();
        }
        Map<Long, WorkOrder> orderMap = new HashMap<>();
        workOrderMapper.selectBatchIds(orderIds).forEach(o -> orderMap.put(o.getId(), o));
        List<ApsScheduler.BusySlot> slots = new ArrayList<>();
        for (SchedulePlanItem item : items) {
            WorkOrder order = orderMap.get(item.getWorkOrderId());
            if (order == null || "COMPLETED".equals(order.getStatus()) || "CANCELED".equals(order.getStatus())) {
                continue;
            }
            slots.add(new ApsScheduler.BusySlot(item.getStationId(), item.getPlanStartTime(), item.getPlanEndTime()));
        }
        return slots;
    }

    private void supersedeOldPlans(SchedulePlan current, Set<Long> orderIds) {
        if (orderIds.isEmpty()) {
            return;
        }
        List<SchedulePlanItem> others = itemMapper.selectList(Wrappers.<SchedulePlanItem>lambdaQuery()
                .in(SchedulePlanItem::getWorkOrderId, orderIds)
                .ne(SchedulePlanItem::getPlanId, current.getId()));
        Set<Long> candidatePlanIds = new HashSet<>();
        others.forEach(i -> candidatePlanIds.add(i.getPlanId()));
        if (candidatePlanIds.isEmpty()) {
            return;
        }
        List<SchedulePlan> plans = planMapper.selectList(Wrappers.<SchedulePlan>lambdaQuery()
                .in(SchedulePlan::getId, candidatePlanIds)
                .eq(SchedulePlan::getPlanStatus, "APPLIED"));
        for (SchedulePlan plan : plans) {
            plan.setPlanStatus("SUPERSEDED");
            planMapper.updateById(plan);
        }
    }

    private List<SchedulePlanItem> items(Long planId) {
        return itemMapper.selectList(Wrappers.<SchedulePlanItem>lambdaQuery()
                .eq(SchedulePlanItem::getPlanId, planId)
                .orderByAsc(SchedulePlanItem::getWorkOrderId)
                .orderByAsc(SchedulePlanItem::getSeq));
    }

    /** SC + yyyyMMdd + 3 位流水；取当日最大值（含已删）避免逻辑删除后重号 */
    private String nextDocNo() {
        String head = "SC" + LocalDate.now().format(DAY);
        String max = planMapper.selectMaxDocNo(head);
        int next = 1;
        if (max != null && max.length() > head.length()) {
            try {
                next = Integer.parseInt(max.substring(head.length())) + 1;
            } catch (NumberFormatException e) {
                log.warn("排程单号解析失败：{}", max);
            }
        }
        return head + String.format("%03d", next);
    }
}
