package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.entity.ProductionLine;
import com.yichen.mes.base.entity.Station;
import com.yichen.mes.base.entity.Workshop;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.base.mapper.ProductionLineMapper;
import com.yichen.mes.base.mapper.StationMapper;
import com.yichen.mes.base.mapper.WorkshopMapper;
import com.yichen.mes.base.service.CalendarService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.aps.ApsCalendar;
import com.yichen.mes.execution.aps.ApsScheduler;
import com.yichen.mes.execution.aps.CalendarFactory;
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
    private final ProductionLineMapper productionLineMapper;
    private final WorkshopMapper workshopMapper;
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
        // 工位属于哪个车间不单独存：station.lineId → base_production_line.workshopId。
        // 两条 selectList 一次取全，避免在工序循环里逐个查库（N+1）。
        Map<Long, Long> lineWorkshop = new HashMap<>();
        productionLineMapper.selectList(Wrappers.<ProductionLine>lambdaQuery())
                .forEach(l -> {
                    if (l.getWorkshopId() != null) {
                        lineWorkshop.put(l.getId(), l.getWorkshopId());
                    }
                });
        Map<Long, Long> stationWorkshop = new HashMap<>();
        for (Station station : stations) {
            Long workshopId = station.getLineId() == null ? null : lineWorkshop.get(station.getLineId());
            if (workshopId != null) {
                stationWorkshop.put(station.getId(), workshopId);
            }
        }
        Map<Long, String> workshopNames = new HashMap<>();
        workshopMapper.selectList(Wrappers.<Workshop>lambdaQuery())
                .forEach(w -> workshopNames.put(w.getId(), w.getName()));

        LocalDateTime anchor = request.getAnchorTime() == null ? LocalDateTime.now() : request.getAnchorTime();
        // 方向在这里就要定：倒排没有交期根本排不出来，得在构造需求前就把它拦下来
        String direction = "BACKWARD".equalsIgnoreCase(request.getDirection()) ? "BACKWARD" : "FORWARD";
        List<ApsScheduler.BusySlot> busy = loadBusySlots(ids);

        List<Long> allAvailable = new ArrayList<>(stationCalendars.keySet());
        allAvailable.sort(Long::compareTo);
        Map<Long, String> fallbackNotes = new HashMap<>();
        // 车间约束导致排不出来的工序：说明要能说清「为什么」，不能只剩一句「没有可用工位」
        Map<Long, String> blockedNotes = new HashMap<>();
        Map<Long, LocalDateTime> dueSnapshots = new HashMap<>();
        // 整单不参与排程的原因：状态不可排 / 倒排却没有交期。落成 SKIPPED 行，页面能解释「为什么没排」
        Map<Long, String> skipReasons = new LinkedHashMap<>();

        List<ApsScheduler.OrderDemand> demands = new ArrayList<>();
        for (WorkOrder order : orders) {
            if (!SCHEDULABLE.contains(order.getStatus())) {
                skipReasons.put(order.getId(), "工单状态 " + order.getStatus() + " 不可排程（已下达或已终止）");
                continue;
            }
            if ("BACKWARD".equals(direction) && order.getDueTime() == null) {
                skipReasons.put(order.getId(), "工单无交期，无法倒排");
                continue;
            }
            List<Operation> ops = operationsByRouting.getOrDefault(order.getRoutingId(), List.of());
            List<ApsScheduler.OperationDemand> opDemands = new ArrayList<>();
            for (Operation op : ops) {
                List<Long> candidates = candidateStations(op, candidatesByType, stationMap, stationWorkshop);
                if (op.getWorkshopId() != null) {
                    // 指定了车间就不许跨车间兜底：兜到别的车间等于伪造一个现场做不到的计划
                    if (candidates.isEmpty()) {
                        String workshopName = workshopNames.getOrDefault(op.getWorkshopId(),
                                "车间#" + op.getWorkshopId());
                        blockedNotes.put(op.getId(), op.getStationType() == null
                                ? "工序「" + op.getName() + "」未排程：车间「" + workshopName + "」内没有可用工位"
                                : "工序「" + op.getName() + "」未排程：车间「" + workshopName
                                + "」内没有类型为 " + op.getStationType() + " 的可用工位");
                    }
                } else if (candidates.isEmpty() && !allAvailable.isEmpty()) {
                    // 主数据常见缺口：工位没填类型 / 工序只填了类型但厂里工位类型为空。
                    // 一期宁可兜到全部可用工位并留痕，也不能因为一个空字段整单排不出来。
                    candidates = allAvailable;
                    fallbackNotes.put(op.getId(), "未命中类型为 " + op.getStationType()
                            + " 的可用工位，按全部可用工位兜底");
                }
                long workMinutes = minutes(order, op);
                // 并行度按候选工位各自折算：同一道工序在不同工位上占用的墙钟时间可以不同
                opDemands.add(new ApsScheduler.OperationDemand(op.getId(), op.getSeq(), op.getName(),
                        workMinutes, candidates, occupyByStation(candidates, workMinutes, stationMap)));
            }
            // 交期只认 due_time：plan_end_time 是「计划完工」，应用方案时会被本模块回写，
            // 拿它当交期会让第二次排程用自己的上次结果排序，「是否延期」永远按期（自我参照）。
            // 老工单只填过计划完工的，在 WorkOrderService.create 里已固化成 due_time，V32 也做了回填。
            LocalDateTime due = order.getDueTime();
            dueSnapshots.put(order.getId(), due);
            demands.add(new ApsScheduler.OrderDemand(order.getId(), order.getDocNo(), due,
                    order.getPriority() == null ? 5 : order.getPriority(), order.getPlanStartTime(), opDemands));
        }

        ApsScheduler scheduler = new ApsScheduler();
        List<ApsScheduler.ScheduledOperation> scheduled = "BACKWARD".equals(direction)
                ? scheduler.scheduleBackward(demands, stationCalendars, fallback, busy)
                : scheduler.schedule(demands, stationCalendars, fallback, busy, anchor);

        // 本次方案的实际完工（取末工序结束），三态判定用它而不是当前行，
        // 否则同一张单的不同工序会算出不同结论，明细表看着自相矛盾
        Map<Long, LocalDateTime> plannedEnds = new HashMap<>();
        Map<Long, LocalDateTime> plannedStarts = new HashMap<>();
        for (ApsScheduler.ScheduledOperation op : scheduled) {
            if (!op.scheduled()) {
                continue;
            }
            if (op.end() != null) {
                plannedEnds.merge(op.workOrderId(), op.end(), (a, b) -> a.isAfter(b) ? a : b);
            }
            if (op.start() != null) {
                plannedStarts.merge(op.workOrderId(), op.start(), (a, b) -> a.isBefore(b) ? a : b);
            }
        }

        // 无限产能基线：每单单独正排、busy 传空，回答「全厂只做这一单要多快」。
        // 它比交期还晚，说明产能本身不够（调顺序救不了），与「被别的单占着」是两回事。
        Map<Long, LocalDateTime> earliestEnds = new HashMap<>();
        Map<Long, LocalDateTime> latestStarts = new HashMap<>();
        for (ApsScheduler.OrderDemand demand : demands) {
            earliestEnds.put(demand.workOrderId(),
                    earliestEnd(scheduler, demand, stationCalendars, fallback, anchor));
            latestStarts.put(demand.workOrderId(),
                    latestStart(scheduler, demand, stationCalendars, fallback));
        }

        SchedulePlan plan = new SchedulePlan();
        plan.setDocNo(nextDocNo());
        plan.setAnchorTime(anchor);
        plan.setDirection(direction);
        plan.setPlanStatus("PREVIEW");
        plan.setOrderCount(orderMap.size());
        plan.setItemCount(0);
        plan.setRemark(request.getRemark());
        planMapper.insert(plan);

        int itemCount = 0;
        Map<Long, List<ApsScheduler.ScheduledOperation>> byOrder = new HashMap<>();
        for (ApsScheduler.ScheduledOperation op : scheduled) {
            byOrder.computeIfAbsent(op.workOrderId(), k -> new ArrayList<>()).add(op);
            String note = blockedNotes.get(op.operationId());
            if (note == null) {
                note = op.message() != null ? op.message() : fallbackNotes.get(op.operationId());
            }
            LocalDateTime due = dueSnapshots.get(op.workOrderId());
            LocalDateTime earliestEnd = earliestEnds.get(op.workOrderId());
            LocalDateTime latestStart = latestStarts.get(op.workOrderId());
            itemCount += insertItem(plan, op.workOrderId(), op.seq(), op.operationId(), op.stationId(),
                    op.start(), op.end(), due, earliestEnd, latestStart,
                    feasibility(due, earliestEnd, latestStart, anchor,
                            plannedStarts.get(op.workOrderId()), plannedEnds.get(op.workOrderId()), direction),
                    op.scheduled() ? "SCHEDULED" : "UNSCHEDULED", note);
        }
        // 整单不参与排程：每条工序落一条 SKIPPED，工序视图里能看出「为什么没排」
        for (Map.Entry<Long, String> entry : skipReasons.entrySet()) {
            WorkOrder order = orderMap.get(entry.getKey());
            if (order == null) {
                continue;
            }
            for (Operation op : operationsByRouting.getOrDefault(order.getRoutingId(), List.of())) {
                itemCount += insertItem(plan, order.getId(), op.getSeq(), op.getId(), null, null, null,
                        order.getDueTime(), earliestEnds.get(order.getId()), latestStarts.get(order.getId()),
                        feasibility(order.getDueTime(), earliestEnds.get(order.getId()),
                                latestStarts.get(order.getId()), anchor,
                                plannedStarts.get(order.getId()), plannedEnds.get(order.getId()), direction),
                        "SKIPPED", entry.getValue());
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
        view.setDirection(plan.getDirection());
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
            iv.setCapacity(station == null ? null : capacityOf(station));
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
                           LocalDateTime earliestEnd, LocalDateTime latestStart, String feasibility,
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
        item.setEarliestEnd(earliestEnd);
        item.setLatestStart(latestStart);
        item.setFeasibility(feasibility);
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
            // 三个分析列已经落在明细上，这里只取不重算——预览用的是算法，详情页必须读到同一份结果
            v.setEarliestEnd(list.stream().map(SchedulePlanItem::getEarliestEnd)
                    .filter(Objects::nonNull).findFirst().orElse(null));
            v.setLatestStart(list.stream().map(SchedulePlanItem::getLatestStart)
                    .filter(Objects::nonNull).findFirst().orElse(null));
            v.setFeasibility(list.stream().map(SchedulePlanItem::getFeasibility)
                    .filter(Objects::nonNull).findFirst().orElse(null));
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

    /**
     * 无限产能理论最早完工：只排这一张单、不传任何占用，从基准正排到末工序结束。
     * 比交期还晚就说明「产能本身不够」，再怎么调顺序都没用。
     */
    private LocalDateTime earliestEnd(ApsScheduler scheduler, ApsScheduler.OrderDemand demand,
                                      Map<Long, ApsCalendar> stationCalendars, ApsCalendar fallback,
                                      LocalDateTime anchor) {
        // notBefore 置空：工单已有的计划开工是上次排程的结果，拿来当基线等于自我参照
        ApsScheduler.OrderDemand alone = new ApsScheduler.OrderDemand(demand.workOrderId(), demand.docNo(),
                demand.dueTime(), demand.priority(), null, demand.operations());
        List<ApsScheduler.ScheduledOperation> result = scheduler.schedule(
                List.of(alone), stationCalendars, fallback, List.of(), anchor);
        return result.stream().filter(ApsScheduler.ScheduledOperation::scheduled)
                .map(ApsScheduler.ScheduledOperation::end).filter(Objects::nonNull)
                .max(LocalDateTime::compareTo).orElse(null);
    }

    /** 倒排最晚开工：无交期排不出来，返回 null（不猜） */
    private LocalDateTime latestStart(ApsScheduler scheduler, ApsScheduler.OrderDemand demand,
                                      Map<Long, ApsCalendar> stationCalendars, ApsCalendar fallback) {
        if (demand.dueTime() == null) {
            return null;
        }
        ApsScheduler.OrderDemand alone = new ApsScheduler.OrderDemand(demand.workOrderId(), demand.docNo(),
                demand.dueTime(), demand.priority(), null, demand.operations());
        List<ApsScheduler.ScheduledOperation> result = scheduler.scheduleBackward(
                List.of(alone), stationCalendars, fallback, List.of());
        return result.stream().filter(ApsScheduler.ScheduledOperation::scheduled)
                .map(ApsScheduler.ScheduledOperation::start).filter(Objects::nonNull)
                .min(LocalDateTime::compareTo).orElse(null);
    }

    /**
     * 交期三态。把「延期」拆成两种完全不同的原因，计划员才知道该改什么：
     * CAPACITY_LATE = 理论最早完工都晚于交期（产能不够，要么改承诺要么加人）；
     * SCHEDULE_LATE = 理论来得及，本次方案排不进去（调顺序、插单、加班能救）。
     */
    private String feasibility(LocalDateTime due, LocalDateTime earliestEnd, LocalDateTime latestStart,
                               LocalDateTime anchor, LocalDateTime plannedStart, LocalDateTime plannedEnd,
                               String direction) {
        if (due == null) {
            return null;
        }
        if (earliestEnd != null && earliestEnd.isAfter(due)) {
            return "CAPACITY_LATE";
        }
        // 「排不进去」看本次方案的实际结果，不看理想基线：理想值已经在上面判过产能了。
        // 正排对称看计划完工是否超交期，倒排看计划开工是否被挤到基准之前。
        if ("BACKWARD".equals(direction)) {
            if (plannedStart == null) {
                return null;
            }
            return plannedStart.isBefore(anchor) ? "SCHEDULE_LATE" : "FEASIBLE";
        }
        if (plannedEnd == null) {
            return null;
        }
        return plannedEnd.isAfter(due) ? "SCHEDULE_LATE" : "FEASIBLE";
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

    /**
     * 每台候选工位的占用分钟 = ceil(工作分钟 / 并行度)，最少 1。
     *
     * <p>并行度只缩短单道工序的墙钟时长，不放开「同工位两工序重叠」——占用期内工位仍被该工序独占。
     * 并行度缺省/非法一律按 1（串行）处理，排程不能因为主数据没填就排不出来。
     */
    private Map<Long, Long> occupyByStation(List<Long> candidates, long workMinutes,
                                            Map<Long, Station> stationMap) {
        Map<Long, Long> result = new HashMap<>();
        for (Long stationId : candidates) {
            result.put(stationId,
                    ApsScheduler.occupyMinutes(workMinutes, capacityOf(stationMap.get(stationId))));
        }
        return result;
    }

    private static int capacityOf(Station station) {
        Integer capacity = station == null ? null : station.getCapacity();
        return capacity == null || capacity < 1 ? 1 : capacity;
    }

    private List<Long> candidateStations(Operation op, Map<String, List<Long>> byType,
                                         Map<Long, Station> stationMap, Map<Long, Long> stationWorkshop) {
        Long workshopId = op.getWorkshopId();
        Long preferredId = op.getDefaultStationId();
        if (preferredId != null) {
            Station preferred = stationMap.get(preferredId);
            // 指定车间时首选工位也必须属于本车间，否则是主数据打架（车间约束优先于偏好）
            boolean inScope = workshopId == null || workshopId.equals(stationWorkshop.get(preferredId));
            if (preferred != null && inScope && available(preferred)) {
                return List.of(preferred.getId());
            }
        }
        if (op.getStationType() == null) {
            return List.of();
        }
        List<Long> byTypeStations = byType.getOrDefault(op.getStationType(), List.of());
        if (workshopId == null) {
            return byTypeStations;
        }
        return byTypeStations.stream()
                .filter(id -> workshopId.equals(stationWorkshop.get(id)))
                .toList();
    }

    private boolean available(Station station) {
        return station.getStatus() == null || !BLOCKED_STATION.contains(station.getStatus());
    }

    /**
     * 与 RCCP / 负荷图共用一条解析链（工位日历 → 默认日历 → 内置兜底），
     * 三处各抄一遍会在加「多班次」时漏改其中一处（M36-A 收敛到 CalendarService.resolveForStation）。
     */
    private ApsCalendar resolveCalendar(Station station, ApsCalendar fallback) {
        if (station == null || station.getId() == null) {
            return fallback;
        }
        CalendarService.Resolved resolved = calendarService.resolveForStation(station.getId());
        return resolved.spec() == null ? fallback : CalendarFactory.of(resolved.spec());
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
        List<SchedulePlanItem> carried = new ArrayList<>();
        for (SchedulePlan plan : plans) {
            carried.addAll(carryOverOtherOrders(plan, current, orderIds));
            plan.setPlanStatus("SUPERSEDED");
            planMapper.updateById(plan);
        }
        if (!carried.isEmpty()) {
            // 方案头上的统计必须跟着走：否则列表显示「1 工单」却挂着 2 张单的明细
            current.setItemCount((current.getItemCount() == null ? 0 : current.getItemCount()) + carried.size());
            Set<Long> carriedOrders = new HashSet<>();
            carried.forEach(i -> carriedOrders.add(i.getWorkOrderId()));
            current.setOrderCount((current.getOrderCount() == null ? 0 : current.getOrderCount())
                    + carriedOrders.size());
            planMapper.updateById(current);
        }
    }

    /**
     * 旧方案里「本次没有重排」的工单，明细搬进新方案再让旧方案退休。
     *
     * <p>问题：一张方案可以包含多个工单。只重排其中一张单就应用，旧方案整体变 SUPERSEDED，
     * 另外那张单的占用凭空消失——负荷图会突然空出一块，插单时又把它排进已经占着的时间。
     *
     * <p>所以应用 = 「这份方案接管这些工单 + 继承其余工单的既有计划」：拷一份明细过来，
     * 时间原样不动。拷的时候只拷一次（新方案里已有该工单就跳过），不会越应用越多。
     */
    private List<SchedulePlanItem> carryOverOtherOrders(SchedulePlan from, SchedulePlan to,
                                                        Set<Long> rescheduledOrderIds) {
        List<SchedulePlanItem> items = itemMapper.selectList(Wrappers.<SchedulePlanItem>lambdaQuery()
                .eq(SchedulePlanItem::getPlanId, from.getId()));
        if (items.isEmpty()) {
            return List.of();
        }
        // 「新方案里已经有这张单了」要在拷之前一次性取快照：拷的过程中不能再往这个集合里加，
        // 否则同一张单的第二道工序会被自己刚拷进去的第一道挡住，明细少一半
        Set<Long> already = new HashSet<>();
        itemMapper.selectList(Wrappers.<SchedulePlanItem>lambdaQuery()
                        .eq(SchedulePlanItem::getPlanId, to.getId()))
                .forEach(i -> already.add(i.getWorkOrderId()));
        List<SchedulePlanItem> copied = new ArrayList<>();
        for (SchedulePlanItem item : items) {
            if (rescheduledOrderIds.contains(item.getWorkOrderId()) || already.contains(item.getWorkOrderId())) {
                continue;
            }
            SchedulePlanItem copy = new SchedulePlanItem();
            copy.setPlanId(to.getId());
            copy.setWorkOrderId(item.getWorkOrderId());
            copy.setSeq(item.getSeq());
            copy.setOperationId(item.getOperationId());
            copy.setStationId(item.getStationId());
            copy.setPlanStartTime(item.getPlanStartTime());
            copy.setPlanEndTime(item.getPlanEndTime());
            copy.setDueTime(item.getDueTime());
            copy.setEarliestEnd(item.getEarliestEnd());
            copy.setLatestStart(item.getLatestStart());
            copy.setFeasibility(item.getFeasibility());
            copy.setItemStatus(item.getItemStatus());
            // 来源必须写在明细上：否则界面看到一条「没人排过」的工单却占着机时，无从解释
            copy.setMessage(item.getMessage() == null || item.getMessage().isBlank()
                    ? "沿用 " + from.getDocNo() + " 的计划"
                    : "沿用 " + from.getDocNo() + " 的计划：" + originMessage(item.getMessage()));
            itemMapper.insert(copy);
            copied.add(copy);
        }
        return copied;
    }

    /**
     * 只继承原来的「说明」，不要连上一次的「沿用 … 的计划：」一起继承。
     * 否则反复「单工单重排」会把前缀叠成一串「沿用 A 的计划：沿用 B 的计划：…」。
     */
    private static String originMessage(String message) {
        if (message == null) {
            return "";
        }
        int idx = message.lastIndexOf("的计划：");
        return idx >= 0 ? message.substring(idx + 4) : message;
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
