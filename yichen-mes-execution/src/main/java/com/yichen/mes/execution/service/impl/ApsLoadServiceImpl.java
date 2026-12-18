package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.Calendar;
import com.yichen.mes.base.entity.Station;
import com.yichen.mes.base.mapper.StationMapper;
import com.yichen.mes.base.service.CalendarService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.aps.ApsCalendar;
import com.yichen.mes.execution.dto.ApsLoadCell;
import com.yichen.mes.execution.dto.ApsLoadView;
import com.yichen.mes.execution.entity.SchedulePlan;
import com.yichen.mes.execution.entity.SchedulePlanItem;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.SchedulePlanItemMapper;
import com.yichen.mes.execution.mapper.SchedulePlanMapper;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.service.ApsLoadService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 产能负荷图：把已应用方案按工位日历摊到每天。
 *
 * <p>口径必须与排程的 {@code loadBusySlots} 同源（APPLIED + SCHEDULED、排除完工/取消工单），
 * 否则出现「负荷图说满了、排程却还能排进去」的两套账，用户哪个都不信。**预览不占产能**。
 *
 * <p>工位并行产能（APS-3B）不在这里折算：计划起止时刻已经含了并行度，切分直接吃墙钟，
 * 这里再折一次就是两套账。格子只透出 capacity 供界面标「×N」。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ApsLoadServiceImpl implements ApsLoadService {

    /** 区间上限：工位数 × 天数会平方膨胀，两个月足够看，再长也没人看 */
    private static final long MAX_DAYS = 62;
    private static final int DEFAULT_DAYS = 14;
    /** 与排程同一判据：停用 / 故障 / 维修中的工位不参与排程，也不进负荷图 */
    private static final Set<String> BLOCKED_STATION = Set.of("DISABLED", "DOWN", "MAINTENANCE");

    private final SchedulePlanMapper planMapper;
    private final SchedulePlanItemMapper itemMapper;
    private final WorkOrderMapper workOrderMapper;
    private final StationMapper stationMapper;
    private final CalendarService calendarService;

    @Override
    public ApsLoadView load(LocalDate from, LocalDate to, Long stationId) {
        LocalDate start = from == null ? LocalDate.now() : from;
        LocalDate end = to == null ? start.plusDays(DEFAULT_DAYS - 1L) : to;
        if (end.isBefore(start)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "结束日期不能早于开始日期");
        }
        long days = ChronoUnit.DAYS.between(start, end) + 1;
        if (days > MAX_DAYS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "查询区间最长 " + MAX_DAYS + " 天，当前 " + days + " 天");
        }

        List<Station> stations = resolveStations(stationId);
        // 每台工位解析出「实际生效的日历」，切分和可用量都用它，不能混用默认日历
        Map<Long, Resolved> calendars = new HashMap<>();
        for (Station station : stations) {
            calendars.put(station.getId(), resolveCalendar(station));
        }

        Map<Long, Map<LocalDate, Long>> loads = loadMinutesByStationDay(stations, calendars, start, end);

        List<ApsLoadCell> cells = new ArrayList<>();
        long totalLoad = 0;
        long totalCapacity = 0;
        long fullCells = 0;
        for (Station station : stations) {
            Resolved resolved = calendars.get(station.getId());
            Map<LocalDate, Long> byDay = loads.getOrDefault(station.getId(), Map.of());
            for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                if (!resolved.calendar().isWorkingDay(d)) {
                    continue; // 非工作日不产出行：0 分钟且不可用，列出来只是噪音
                }
                long capacity = resolved.calendar().dayMinutes();
                long load = byDay.getOrDefault(d, 0L);
                ApsLoadCell cell = new ApsLoadCell();
                cell.setDate(d);
                cell.setStationId(station.getId());
                cell.setStationCode(station.getCode());
                cell.setStationName(station.getName());
                cell.setCalendarCode(resolved.code());
                cell.setCapacity(capacityOf(station));
                cell.setCapacityMinutes(capacity);
                cell.setLoadMinutes(load);
                cell.setUtilization(capacity <= 0 ? null
                        : BigDecimal.valueOf(load).divide(BigDecimal.valueOf(capacity), 3, RoundingMode.HALF_UP));
                cell.setFull(load >= capacity);
                cells.add(cell);
                totalLoad += load;
                totalCapacity += capacity;
                if (load >= capacity) {
                    fullCells++;
                }
            }
        }

        ApsLoadView view = new ApsLoadView();
        view.setFrom(start);
        view.setTo(end);
        view.setCells(cells);
        view.setTotalLoadMinutes(totalLoad);
        view.setTotalCapacityMinutes(totalCapacity);
        view.setFullCells(fullCells);
        return view;
    }

    /** 并行度缺省/非法按 1（串行），与排程的 capacityOf 同口径 */
    private static Integer capacityOf(Station station) {
        Integer capacity = station.getCapacity();
        return capacity == null || capacity < 1 ? 1 : capacity;
    }

    private List<Station> resolveStations(Long stationId) {
        if (stationId != null) {
            Station station = stationMapper.selectById(stationId);
            if (station == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "工位不存在：" + stationId);
            }
            return List.of(station);
        }
        List<Station> stations = stationMapper.selectList(Wrappers.<Station>lambdaQuery()
                .orderByAsc(Station::getId));
        stations.removeIf(s -> s.getStatus() != null && BLOCKED_STATION.contains(s.getStatus()));
        return stations;
    }

    /** 与 ApsScheduleServiceImpl.resolveCalendar 同一回退链：工位日历 → 默认日历 → 内置兜底 */
    private Resolved resolveCalendar(Station station) {
        Calendar calendar = null;
        if (station.getCalendarId() != null) {
            calendar = calendarService.getById(station.getCalendarId());
        }
        if (calendar == null) {
            calendar = calendarService.defaultCalendar();
        }
        if (calendar == null) {
            return new Resolved("内置默认", ApsCalendar.fallback());
        }
        return new Resolved(calendar.getCode(),
                new ApsCalendar(calendar.getWorkDays(), calendar.getDayStart(), calendar.getDayMinutes()));
    }

    /** 一次查出全部已应用方案的明细，内存里切分，不做 N+1 */
    private Map<Long, Map<LocalDate, Long>> loadMinutesByStationDay(List<Station> stations,
                                                                    Map<Long, Resolved> calendars,
                                                                    LocalDate start, LocalDate end) {
        Map<Long, Map<LocalDate, Long>> result = new HashMap<>();
        if (stations.isEmpty()) {
            return result;
        }
        Set<Long> stationIds = new HashSet<>();
        stations.forEach(s -> stationIds.add(s.getId()));

        List<SchedulePlan> applied = planMapper.selectList(Wrappers.<SchedulePlan>lambdaQuery()
                .eq(SchedulePlan::getPlanStatus, "APPLIED"));
        if (applied.isEmpty()) {
            return result;
        }
        List<Long> planIds = applied.stream().map(SchedulePlan::getId).toList();
        List<SchedulePlanItem> items = itemMapper.selectList(Wrappers.<SchedulePlanItem>lambdaQuery()
                .in(SchedulePlanItem::getPlanId, planIds)
                .eq(SchedulePlanItem::getItemStatus, "SCHEDULED")
                .isNotNull(SchedulePlanItem::getStationId)
                .isNotNull(SchedulePlanItem::getPlanStartTime)
                .isNotNull(SchedulePlanItem::getPlanEndTime));
        items.removeIf(i -> !stationIds.contains(i.getStationId()));

        // 已完工 / 已取消的工单不再占产能（货做完了，产能就释放了）
        Set<Long> orderIds = new HashSet<>();
        items.forEach(i -> orderIds.add(i.getWorkOrderId()));
        Map<Long, WorkOrder> orderMap = new HashMap<>();
        if (!orderIds.isEmpty()) {
            workOrderMapper.selectBatchIds(orderIds).forEach(o -> orderMap.put(o.getId(), o));
        }

        for (SchedulePlanItem item : items) {
            WorkOrder order = orderMap.get(item.getWorkOrderId());
            if (order != null && ("COMPLETED".equals(order.getStatus()) || "CANCELED".equals(order.getStatus()))) {
                continue;
            }
            Resolved resolved = calendars.get(item.getStationId());
            if (resolved == null) {
                continue;
            }
            List<ApsCalendar.DaySlice> slices = resolved.calendar()
                    .splitByDay(item.getPlanStartTime(), item.getPlanEndTime());
            Map<LocalDate, Long> byDay = result.computeIfAbsent(item.getStationId(), k -> new LinkedHashMap<>());
            for (ApsCalendar.DaySlice slice : slices) {
                if (slice.date().isBefore(start) || slice.date().isAfter(end)) {
                    continue;
                }
                byDay.merge(slice.date(), slice.minutes(), Long::sum);
            }
        }
        result.values().forEach(m -> {
            // 日期顺序稳定，前端表格与导出都不用再排
            List<LocalDate> dates = new ArrayList<>(m.keySet());
            dates.sort(Comparator.naturalOrder());
            Map<LocalDate, Long> sorted = new LinkedHashMap<>();
            dates.forEach(d -> sorted.put(d, m.get(d)));
            m.clear();
            m.putAll(sorted);
        });
        return result;
    }

    private record Resolved(String code, ApsCalendar calendar) {
    }
}
