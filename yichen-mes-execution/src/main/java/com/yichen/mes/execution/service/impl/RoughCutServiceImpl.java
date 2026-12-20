package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.Calendar;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.entity.Station;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.base.mapper.StationMapper;
import com.yichen.mes.base.service.CalendarService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.aps.ApsCalendar;
import com.yichen.mes.execution.dto.MrpLine;
import com.yichen.mes.execution.dto.MrpResult;
import com.yichen.mes.execution.dto.RcpCell;
import com.yichen.mes.execution.dto.RcpSummary;
import com.yichen.mes.execution.dto.RcpUnassigned;
import com.yichen.mes.execution.dto.RcpView;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.SchedulePlan;
import com.yichen.mes.execution.entity.SchedulePlanItem;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.OperationTaskMapper;
import com.yichen.mes.execution.mapper.SchedulePlanItemMapper;
import com.yichen.mes.execution.mapper.SchedulePlanMapper;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.rcp.CapacityProfile;
import com.yichen.mes.execution.rcp.RcpPlanner;
import com.yichen.mes.execution.rcp.RcpPlanner.PlaceResult;
import com.yichen.mes.execution.rcp.RcpPlanner.Slice;
import com.yichen.mes.execution.rcp.RcpPlanner.Step;
import com.yichen.mes.execution.service.MrpPlanService;
import com.yichen.mes.execution.service.RoughCutService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 粗能力计划：把「还没开工的活」折算成资源组负荷。
 *
 * <p>三个硬口径（改动前先读 {@code docs/mrp-rough-cut-capacity-design.md}）：
 * <ol>
 *   <li><b>净需求不重算</b>：直接调 {@link MrpPlanService#netDemand}，BOM 展开/供给分档/安全库存/预测冲销
 *       全在里面；重写一遍必然与 MRP 页对不上；</li>
 *   <li><b>与产能负荷图按工序互补</b>：那边取 APPLIED 方案的 SCHEDULED 明细，这里取同一工单里
 *       <b>没被这些明细覆盖的工序</b>（按 seq 差集，不按工单）——按工单判会让「排程跳过的工序」两页都不认；</li>
 *   <li><b>已下达从今天正排、未开工按交期倒推</b>：已开工的活没有「还能拖」这回事。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RoughCutServiceImpl implements RoughCutService {

    /** 与排程/负荷图同一判据：停用 / 故障 / 维修中的工位不提供产能 */
    private static final Set<String> BLOCKED_STATION = Set.of("DISABLED", "DOWN", "MAINTENANCE");
    /** 工单终态：三个（COMPLETED 之后还能转 CLOSED），只排两个会让结案工单继续占产能 */
    private static final Set<String> ENDED_ORDER = Set.of("COMPLETED", "CLOSED", "CANCELED");
    /** 工序任务终态：已完成的活不再占产能 */
    private static final Set<String> ENDED_TASK = Set.of("COMPLETED", "SKIPPED", "CANCELED");
    /** 已下达（有工序任务、必须从今天起算）的工单状态 */
    private static final Set<String> RELEASED_ORDER = Set.of("RELEASED", "IN_PROGRESS", "ON_HOLD");

    private static final long MAX_DAYS = 62;
    private static final int DEFAULT_DAYS = 14;
    /** 未定位明细最多回 20 条（页面折叠表够看），总数另给 */
    private static final int MAX_UNASSIGNED_DETAIL = 20;

    private final MrpPlanService mrpPlanService;
    private final WorkOrderMapper workOrderMapper;
    private final OperationTaskMapper operationTaskMapper;
    private final OperationMapper operationMapper;
    private final StationMapper stationMapper;
    private final SchedulePlanMapper planMapper;
    private final SchedulePlanItemMapper planItemMapper;
    private final CalendarService calendarService;
    private final MaterialMapper materialMapper;

    /** 与排程同一兜底：工序没填标准工时时按这个分钟数折算，不能因此不出负荷 */
    @Value("${yichen.mes.aps.default-operation-minutes:60}")
    private long defaultOperationMinutes;

    @Override
    public RcpView load(LocalDate from, LocalDate to, Boolean onlyKey, Boolean includeUnscheduled) {
        LocalDate today = LocalDate.now();
        LocalDate start = from == null ? today : from;
        LocalDate end = to == null ? start.plusDays(DEFAULT_DAYS - 1L) : to;
        if (end.isBefore(start)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "结束日期不能早于开始日期");
        }
        long days = ChronoUnit.DAYS.between(start, end) + 1;
        if (days > MAX_DAYS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "查询区间最长 " + MAX_DAYS + " 天，当前 " + days + " 天");
        }

        boolean keyOnly = Boolean.TRUE.equals(onlyKey);
        boolean withOrders = includeUnscheduled == null || includeUnscheduled;

        RcpView view = new RcpView();
        view.setFrom(start);
        view.setTo(end);
        view.setDays((int) days);
        view.setOnlyKey(keyOnly);
        view.setIncludeUnscheduled(withOrders);
        RcpSummary summary = view.getSummary();

        // ---------- 资源池：按工位类型分组，每组逐台取生效日历 ----------
        Map<String, List<PoolStation>> groups = resolveStationGroups();
        summary.setGroupCount(groups.size());
        if (groups.isEmpty()) {
            view.getNotes().add("当前没有可用工位：无法计算任何资源组产能，请先维护工位（含工位类型）");
        }

        Accumulator acc = new Accumulator(start, end, today, groups);
        Map<Long, List<Operation>> opsByRouting = new HashMap<>();

        // ---------- A 源：MRP 净需求（不重算） ----------
        MrpResult mrp = mrpPlanService.netDemand(start, end, 0);
        if (mrp.isErpMissing()) {
            view.getNotes().add("ERP 不可用：本次只统计「已落单未排程」的工单，MRP 净需求无法计算");
        }
        List<MrpLine> makeLines = mrp.getMakeLines() == null ? List.of() : mrp.getMakeLines();
        List<Long> demandRoutingIds = new ArrayList<>();
        for (MrpLine line : makeLines) {
            if (line.getNetQty() == null) {
                summary.setUnknownSkippedCount(summary.getUnknownSkippedCount() + 1);
                continue;
            }
            if (line.getNetQty().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            if (line.getRoutingId() == null) {
                summary.setNoRoutingCount(summary.getNoRoutingCount() + 1);
                continue;
            }
            if (line.getEarliestDate() == null) {
                summary.setNoDueDateCount(summary.getNoDueDateCount() + 1);
                continue;
            }
            demandRoutingIds.add(line.getRoutingId());
        }
        opsByRouting.putAll(loadOperations(demandRoutingIds));

        for (MrpLine line : makeLines) {
            if (line.getNetQty() == null || line.getNetQty().compareTo(BigDecimal.ZERO) <= 0
                    || line.getRoutingId() == null || line.getEarliestDate() == null) {
                continue;
            }
            List<Operation> ops = opsByRouting.getOrDefault(line.getRoutingId(), List.of());
            if (ops.isEmpty()) {
                summary.setNoRoutingCount(summary.getNoRoutingCount() + 1);
                view.getNotes().add("物料 " + safe(line.getMaterialCode()) + " 的工艺路线没有工序，无法折算负荷");
                continue;
            }
            String docNo = line.getOrderNos() == null || line.getOrderNos().isEmpty() ? null : line.getOrderNos().get(0);
            planOne(acc, summary, ops, line.getNetQty(), line.getEarliestDate(), keyOnly,
                    "DEMAND", docNo, line.getMaterialCode());
            summary.setDemandCount(summary.getDemandCount() + 1);
        }

        // ---------- B 源：已落单、还没排程的工序 ----------
        if (withOrders) {
            planUnscheduledOrders(acc, summary, keyOnly, opsByRouting);
        }

        // ---------- 组装格子 ----------
        List<String> types = new ArrayList<>(groups.keySet());
        types.sort(Comparator.naturalOrder());
        for (String type : types) {
            Map<LocalDate, Long> byDay = acc.loads.getOrDefault(type, Map.of());
            int stationCount = groups.get(type).size();
            for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                long capacity = acc.capacityMinutes(type, d);
                if (capacity <= 0) {
                    continue; // 非工作日不产出行
                }
                long load = byDay.getOrDefault(d, 0L);
                RcpCell cell = new RcpCell();
                cell.setStationType(type);
                cell.setDate(d);
                cell.setLoadMinutes(load);
                cell.setCapacityMinutes(capacity);
                cell.setStationCount(stationCount);
                cell.setUtilization(BigDecimal.valueOf(load)
                        .divide(BigDecimal.valueOf(capacity), 3, RoundingMode.HALF_UP));
                cell.setOverloaded(load > capacity);
                view.getCells().add(cell);
                summary.setCellCount(summary.getCellCount() + 1);
                summary.setTotalLoadMinutes(summary.getTotalLoadMinutes() + load);
                summary.setTotalCapacityMinutes(summary.getTotalCapacityMinutes() + capacity);
                if (load > capacity) {
                    summary.setOverloadedCells(summary.getOverloadedCells() + 1);
                }
            }
        }

        summary.setOutOfWindowMinutes(acc.outOfWindowMinutes);
        summary.setOverdueMinutes(acc.overdueMinutes);
        summary.setOverdueDemandCount(acc.overdueDemands.size());
        summary.setUnassignedCount(acc.unassignedTotal);
        summary.setUnassignedMinutes(acc.unassignedMinutes);
        view.setUnassigned(acc.unassignedDetails);

        if (summary.getOverdueMinutes() > 0) {
            view.getNotes().add("有 " + summary.getOverdueMinutes() + " 分钟工作量已过开工日（这些需求按倒推已经该开工了）");
        }
        if (summary.getLateOrderCount() > 0) {
            view.getNotes().add("有 " + summary.getLateOrderCount() + " 张已下达工单按今天起排赶不上交期");
        }
        if (summary.getNoRoutingCount() > 0) {
            view.getNotes().add("有 " + summary.getNoRoutingCount() + " 条需求没有工艺路线（或工单没有路由），未折算负荷");
        }
        return view;
    }

    /**
     * CTP 的产能视图：同一份资源池 + 只含 B 源（已落单未排程）的负荷。
     *
     * <p>刻意不含 A 源（MRP 净需求）：净需求是「还没落单的需求」，新单一旦落单它自己会消失，
     * 把它算进基线等于同一批需求压两次产能，承诺日系统性偏悲观（见 {@code docs/atp-ctp-design.md} §10 Q4）。
     */
    @Override
    public CapacityProfile capacityProfile(LocalDate from, LocalDate to) {
        LocalDate today = LocalDate.now();
        LocalDate start = from == null ? today : from;
        LocalDate end = to == null ? start.plusDays(DEFAULT_DAYS - 1L) : to;
        if (end.isBefore(start)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "结束日期不能早于开始日期");
        }
        Map<String, List<PoolStation>> groups = resolveStationGroups();
        Accumulator acc = new Accumulator(start, end, today, groups);
        planUnscheduledOrders(acc, new RcpSummary(), false, new HashMap<>());
        Map<String, Map<LocalDate, Long>> capCache = new HashMap<>();
        return new CapacityProfile() {
            @Override
            public boolean hasStation(String stationType) {
                return groups.containsKey(stationType);
            }

            @Override
            public long capacity(String stationType, LocalDate date) {
                return capCache.computeIfAbsent(stationType, k -> new HashMap<>())
                        .computeIfAbsent(date, d ->
                                poolCapacity(groups.getOrDefault(stationType, List.of()), d));
            }

            @Override
            public long load(String stationType, LocalDate date) {
                return acc.loads.getOrDefault(stationType, Map.of()).getOrDefault(date, 0L);
            }
        };
    }

    /**
     * 一条「还没开工」的需求（净需求行 / 未排程工单）→ 工序工时 → 从交期倒推放置。
     * 已下达的工单不走这里：它们从今天正排，见 {@link #accept}。
     */
    private void planOne(Accumulator acc, RcpSummary summary, List<Operation> ops,
                         BigDecimal qty, LocalDate due, boolean onlyKey,
                         String source, String docNo, String materialCode) {
        List<Step> steps = new ArrayList<>();
        boolean anyStep = false;
        for (Operation op : ops) {
            if (onlyKey && !Boolean.TRUE.equals(op.getIsKeyOperation())) {
                continue;
            }
            anyStep = true;
            long minutes = minutes(qty, op);
            String type = op.getStationType();
            if (type == null || type.isBlank()) {
                acc.unassigned("NO_STATION_TYPE", source, docNo, materialCode, op, minutes);
                continue;
            }
            if (!acc.groups.containsKey(type)) {
                acc.unassigned("NO_AVAILABLE_STATION", source, docNo, materialCode, op, minutes);
                continue;
            }
            steps.add(new Step(type, op.getSeq(), minutes));
        }
        if (!anyStep) {
            return; // onlyKey 把工序全筛掉了：被主动筛掉，不算异常
        }
        if (steps.isEmpty()) {
            return;
        }
        PlaceResult result = RcpPlanner.placeBackward(steps, due, acc::capacityMinutes);
        accept(acc, summary, result, source, docNo, materialCode, ops, null, false);
    }

    /** 已落单但还没排程（或只排了部分工序）的工单 */
    private void planUnscheduledOrders(Accumulator acc, RcpSummary summary,
                                       boolean onlyKey, Map<Long, List<Operation>> opsByRouting) {
        List<WorkOrder> orders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .notIn(WorkOrder::getStatus, ENDED_ORDER)
                .isNotNull(WorkOrder::getRoutingId));
        if (orders.isEmpty()) {
            return;
        }
        Set<Long> orderIds = new LinkedHashSet<>();
        orders.forEach(o -> orderIds.add(o.getId()));

        // 已被 APPLIED 方案覆盖的工序（按 工单 → seq 集合）：只排上 SCHEDULED 的才算
        List<SchedulePlan> applied = planMapper.selectList(Wrappers.<SchedulePlan>lambdaQuery()
                .eq(SchedulePlan::getPlanStatus, "APPLIED"));
        Map<Long, Set<Integer>> scheduledSeqs = new HashMap<>();
        if (!applied.isEmpty()) {
            List<Long> planIds = applied.stream().map(SchedulePlan::getId).toList();
            List<SchedulePlanItem> items = planItemMapper.selectList(Wrappers.<SchedulePlanItem>lambdaQuery()
                    .in(SchedulePlanItem::getPlanId, planIds)
                    .in(SchedulePlanItem::getWorkOrderId, orderIds)
                    .eq(SchedulePlanItem::getItemStatus, "SCHEDULED"));
            items.forEach(i -> scheduledSeqs.computeIfAbsent(i.getWorkOrderId(), k -> new HashSet<>())
                    .add(i.getSeq()));
        }

        // 工序任务（已下达才有）：按工单分组，任务余量优先于工单余量
        List<OperationTask> tasks = operationTaskMapper.selectList(Wrappers.<OperationTask>lambdaQuery()
                .in(OperationTask::getWorkOrderId, orderIds));
        Map<Long, List<OperationTask>> tasksByOrder = new HashMap<>();
        for (OperationTask t : tasks) {
            if (ENDED_TASK.contains(t.getStatus())) {
                continue;
            }
            tasksByOrder.computeIfAbsent(t.getWorkOrderId(), k -> new ArrayList<>()).add(t);
        }

        List<Long> routingIds = orders.stream().map(WorkOrder::getRoutingId).distinct().toList();
        opsByRouting.putAll(loadOperations(routingIds));
        Map<Long, Operation> opsById = new HashMap<>();
        opsByRouting.values().forEach(list -> list.forEach(o -> opsById.put(o.getId(), o)));

        Map<Long, String> materialCodes = loadMaterialCodes(orders.stream()
                .map(WorkOrder::getProductMaterialId).filter(java.util.Objects::nonNull).distinct().toList());

        for (WorkOrder order : orders) {
            List<Operation> routingOps = opsByRouting.getOrDefault(order.getRoutingId(), List.of());
            if (routingOps.isEmpty()) {
                summary.setNoRoutingCount(summary.getNoRoutingCount() + 1);
                continue;
            }
            Set<Integer> covered = scheduledSeqs.getOrDefault(order.getId(), Set.of());
            String code = materialCodes.get(order.getProductMaterialId());
            BigDecimal remaining = remainder(order.getPlanQty(), order.getProducedQty(), order.getScrapQty());
            boolean released = RELEASED_ORDER.contains(order.getStatus());
            List<OperationTask> orderTasks = tasksByOrder.getOrDefault(order.getId(), List.of());

            if (released && !orderTasks.isEmpty()) {
                // B2 已下达：按工序任务算剩余工作量，从今天正排
                List<Step> steps = new ArrayList<>();
                int used = 0;
                for (OperationTask task : orderTasks) {
                    if (task.getSeq() != null && covered.contains(task.getSeq())) {
                        continue;
                    }
                    Operation op = opsById.get(task.getOperationId());
                    if (op == null) {
                        continue;
                    }
                    if (onlyKey && !Boolean.TRUE.equals(op.getIsKeyOperation())) {
                        continue;
                    }
                    BigDecimal taskQty = remainder(task.getPlanQty(), task.getQualifiedQty(), task.getScrapQty());
                    if (taskQty.compareTo(BigDecimal.ZERO) <= 0) {
                        continue;
                    }
                    long minutes = minutes(taskQty, op);
                    String type = op.getStationType();
                    if (type == null || type.isBlank()) {
                        acc.unassigned("NO_STATION_TYPE", "ORDER", order.getDocNo(), code, op, minutes);
                        continue;
                    }
                    if (!acc.groups.containsKey(type)) {
                        acc.unassigned("NO_AVAILABLE_STATION", "ORDER", order.getDocNo(), code, op, minutes);
                        continue;
                    }
                    steps.add(new Step(type, task.getSeq() == null ? op.getSeq() : task.getSeq(), minutes));
                    used++;
                }
                if (steps.isEmpty()) {
                    continue;
                }
                summary.setReleasedTaskCount(summary.getReleasedTaskCount() + used);
                PlaceResult result = RcpPlanner.placeForward(steps, acc.today, acc::capacityMinutes);
                accept(acc, summary, result, "ORDER", order.getDocNo(), code, routingOps,
                        order.getDueTime() == null ? null : order.getDueTime().toLocalDate(), true);
                summary.setDemandCount(summary.getDemandCount() + 1);
            } else {
                // B1 未开工（或已下达但还没生成任务）：整单余量 × 工序工时，从交期倒推
                if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                List<Operation> opsToPlan = new ArrayList<>();
                for (Operation op : routingOps) {
                    if (op.getSeq() != null && covered.contains(op.getSeq())) {
                        continue; // 这道工序已经被排程占掉了
                    }
                    opsToPlan.add(op);
                }
                if (opsToPlan.isEmpty()) {
                    continue;
                }
                LocalDate due = order.getDueTime() == null ? null : order.getDueTime().toLocalDate();
                if (due == null) {
                    summary.setNoDueDateCount(summary.getNoDueDateCount() + 1);
                    continue;
                }
                summary.setUnscheduledOrderCount(summary.getUnscheduledOrderCount() + 1);
                planOne(acc, summary, opsToPlan, remaining, due, onlyKey,
                        "ORDER", order.getDocNo(), code);
                summary.setDemandCount(summary.getDemandCount() + 1);
            }
        }
    }

    /** B2 的放置结果统一入账（含交期判定与未定位） */
    private void accept(Accumulator acc, RcpSummary summary, PlaceResult result, String source, String docNo,
                        String materialCode, List<Operation> ops, LocalDate due, boolean forward) {
        for (RcpPlanner.Abandoned a : result.abandoned()) {
            Operation op = ops.stream().filter(o -> a.seq() != null && a.seq().equals(o.getSeq()))
                    .findFirst().orElse(null);
            acc.unassigned("NO_CAPACITY", source, docNo, materialCode, op, a.minutes());
        }
        if (result.isEmpty()) {
            return;
        }
        if (forward && due != null && result.latest() != null && result.latest().isAfter(due)) {
            summary.setLateOrderCount(summary.getLateOrderCount() + 1);
        }
        if (result.earliest() != null && result.earliest().isBefore(acc.today)) {
            acc.overdueDemands.add(source + ":" + (docNo == null ? materialCode : docNo));
        }
        for (Slice slice : result.slices()) {
            if (slice.date().isBefore(acc.from) || slice.date().isAfter(acc.to)) {
                acc.outOfWindowMinutes += slice.minutes();
                if (slice.date().isBefore(acc.today)) {
                    acc.overdueMinutes += slice.minutes();
                }
                continue;
            }
            acc.loads.computeIfAbsent(slice.stationType(), k -> new LinkedHashMap<>())
                    .merge(slice.date(), slice.minutes(), Long::sum);
        }
    }

    private Map<String, List<PoolStation>> resolveStationGroups() {
        List<Station> stations = stationMapper.selectList(Wrappers.<Station>lambdaQuery()
                .orderByAsc(Station::getId));
        Map<String, List<PoolStation>> groups = new LinkedHashMap<>();
        for (Station station : stations) {
            if (station.getStatus() != null && BLOCKED_STATION.contains(station.getStatus())) {
                continue;
            }
            String type = station.getStationType();
            if (type == null || type.isBlank()) {
                continue; // 没有类型的工位无法与工序匹配，不构成资源组
            }
            Calendar calendar = null;
            if (station.getCalendarId() != null) {
                calendar = calendarService.getById(station.getCalendarId());
            }
            if (calendar == null) {
                calendar = calendarService.defaultCalendar();
            }
            ApsCalendar aps = calendar == null
                    ? ApsCalendar.fallback()
                    : new ApsCalendar(calendar.getWorkDays(), calendar.getDayStart(), calendar.getDayMinutes());
            int capacity = station.getCapacity() == null || station.getCapacity() < 1 ? 1 : station.getCapacity();
            groups.computeIfAbsent(type, k -> new ArrayList<>()).add(new PoolStation(aps, capacity));
        }
        return groups;
    }

    /** 资源组当日名义产能：Σ（工位当日日历分钟 × 并行度）。RCCP 与 CTP 共用这一份公式 */
    private static long poolCapacity(List<PoolStation> stations, LocalDate date) {
        return stations.stream()
                .mapToLong(s -> s.calendar().isWorkingDay(date)
                        ? (long) s.calendar().dayMinutes() * s.capacity() : 0L)
                .sum();
    }

    private Map<Long, List<Operation>> loadOperations(List<Long> routingIds) {
        Map<Long, List<Operation>> map = new HashMap<>();
        Set<Long> ids = new LinkedHashSet<>(routingIds);
        ids.remove(null);
        if (ids.isEmpty()) {
            return map;
        }
        List<Operation> ops = operationMapper.selectList(Wrappers.<Operation>lambdaQuery()
                .in(Operation::getRoutingId, ids).orderByAsc(Operation::getSeq));
        ops.forEach(op -> map.computeIfAbsent(op.getRoutingId(), k -> new ArrayList<>()).add(op));
        return map;
    }

    private Map<Long, String> loadMaterialCodes(List<Long> erpMaterialIds) {
        Map<Long, String> map = new HashMap<>();
        if (erpMaterialIds.isEmpty()) {
            return map;
        }
        List<Material> materials = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                .in(Material::getErpMaterialId, erpMaterialIds));
        materials.forEach(m -> map.put(m.getErpMaterialId(), m.getCode()));
        return map;
    }

    /** 与排程 {@code ApsScheduleServiceImpl.minutes()} 完全同式：ceil(数量 × 单件工时)，至少 1 分钟 */
    private long minutes(BigDecimal qty, Operation op) {
        BigDecimal perUnit = op.getStdMinutes();
        if (perUnit == null || perUnit.compareTo(BigDecimal.ZERO) <= 0) {
            perUnit = BigDecimal.valueOf(defaultOperationMinutes);
        }
        BigDecimal q = qty == null || qty.compareTo(BigDecimal.ZERO) <= 0 ? BigDecimal.ONE : qty;
        long minutes = q.multiply(perUnit).setScale(0, RoundingMode.CEILING).longValue();
        return Math.max(minutes, 1);
    }

    private static BigDecimal remainder(BigDecimal plan, BigDecimal produced, BigDecimal scrap) {
        BigDecimal p = plan == null ? BigDecimal.ZERO : plan;
        BigDecimal d = produced == null ? BigDecimal.ZERO : produced;
        BigDecimal s = scrap == null ? BigDecimal.ZERO : scrap;
        BigDecimal rest = p.subtract(d).subtract(s);
        return rest.compareTo(BigDecimal.ZERO) < 0 ? BigDecimal.ZERO : rest;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private record PoolStation(ApsCalendar calendar, int capacity) {
    }

    /** 聚合器：负荷、窗口外/逾期分钟、未定位明细、每组每日可用分钟缓存 */
    private static final class Accumulator {
        private final LocalDate from;
        private final LocalDate to;
        private final LocalDate today;
        private final Map<String, List<PoolStation>> groups;
        private final Map<String, Map<LocalDate, Long>> loads = new HashMap<>();
        private final Map<String, Map<LocalDate, Long>> capCache = new HashMap<>();
        private final List<RcpUnassigned> unassignedDetails = new ArrayList<>();
        private final Set<String> overdueDemands = new LinkedHashSet<>();
        private long outOfWindowMinutes;
        private long overdueMinutes;
        private long unassignedMinutes;
        private int unassignedTotal;

        private Accumulator(LocalDate from, LocalDate to, LocalDate today, Map<String, List<PoolStation>> groups) {
            this.from = from;
            this.to = to;
            this.today = today;
            this.groups = groups;
        }

        /** 该资源组该日的可用分钟 = Σ（工位当日日历分钟 × 并行度） */
        private long capacityMinutes(String type, LocalDate date) {
            return capCache.computeIfAbsent(type, k -> new HashMap<>())
                    .computeIfAbsent(date, d -> poolCapacity(groups.getOrDefault(type, List.of()), d));
        }

        private void unassigned(String reason, String source, String docNo, String materialCode,
                                Operation op, long minutes) {
            unassignedTotal++;
            unassignedMinutes += minutes;
            if (unassignedDetails.size() >= MAX_UNASSIGNED_DETAIL) {
                return;
            }
            RcpUnassigned row = new RcpUnassigned();
            row.setSource(source);
            row.setDocNo(docNo);
            row.setMaterialCode(materialCode);
            row.setOperationSeq(op == null ? null : op.getSeq());
            row.setOperationName(op == null ? null : op.getName());
            row.setReason(reason);
            row.setMinutes(minutes);
            unassignedDetails.add(row);
        }
    }
}
