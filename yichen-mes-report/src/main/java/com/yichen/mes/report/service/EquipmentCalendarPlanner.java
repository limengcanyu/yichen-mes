package com.yichen.mes.report.service;

import com.yichen.mes.base.dto.CalendarSpec;
import com.yichen.mes.base.entity.Calendar;
import com.yichen.mes.base.service.CalendarService;
import com.yichen.mes.base.service.CalendarSlotPort;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.report.repository.ReportRepository;
import com.yichen.mes.report.repository.ReportRepository.EquipmentRefRow;
import com.yichen.mes.report.repository.ReportRepository.StopReasonRow;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 设备 + 班次区间规划（M36-B 从 ReportService 抽出来，M37 趋势页复用同一份）。
 *
 * <p>一次查设备（含 calendar_id）→ 一次查绑定日历（班次+例外）→ 一次查默认日历，
 * 然后在内存里展开区间。绝不为每台设备单独调 {@code resolveForEquipment}，否则 N 台设备就是 N 次五连查。
 *
 * <p>抽成独立组件的理由：OEE 报表、损失瀑布、OEE 趋势三处都要这份「哪台设备哪段时间算上班」，
 * 复制三份的话「FALLBACK 参数」「source 判定」迟早各自漂移。
 */
@Component
@RequiredArgsConstructor
public class EquipmentCalendarPlanner {

    private final ReportRepository repository;
    private final CalendarService calendarService;
    /** 区间展开实现在 execution（M36-A 的 CalendarSlotAdapter），report 只依赖接口 */
    private final ObjectProvider<CalendarSlotPort> slotPortProvider;

    /**
     * @param equipmentId 为空表示「所有设备」
     * @return 设备引用、每台设备的班次区间、日历来源、计划停机原因码
     */
    public CalendarPlan plan(long tenantId, Long equipmentId, LocalDateTime from, LocalDateTime to) {
        CalendarSlotPort port = slotPortProvider.getIfAvailable();
        if (port == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "日历区间计算组件未装配");
        }
        List<EquipmentRefRow> refRows = repository.equipmentRefs(tenantId, equipmentId);
        Set<Long> calendarIds = new LinkedHashSet<>();
        for (EquipmentRefRow ref : refRows) {
            if (ref.calendarId() != null) {
                calendarIds.add(ref.calendarId());
            }
        }
        Map<Long, CalendarSpec> specs = calendarService.specs(calendarIds);
        Calendar defaultCalendar = calendarService.defaultCalendar();
        CalendarSpec defaultSpec = defaultCalendar == null
                ? null : calendarService.spec(defaultCalendar.getId());

        Set<String> plannedCodes = new LinkedHashSet<>();
        for (StopReasonRow r : repository.stopReasons(tenantId)) {
            if (Boolean.TRUE.equals(r.planned()) && r.code() != null) {
                plannedCodes.add(r.code());
            }
        }

        Map<Long, EquipmentRefRow> refs = new LinkedHashMap<>();
        Map<Long, List<ShiftInterval>> intervals = new LinkedHashMap<>();
        Map<Long, String> sources = new HashMap<>();
        for (EquipmentRefRow ref : refRows) {
            refs.put(ref.id(), ref);
            CalendarSpec spec;
            String source;
            if (ref.calendarId() != null && specs.containsKey(ref.calendarId())) {
                spec = specs.get(ref.calendarId());
                source = "EQUIPMENT";
            } else if (defaultSpec != null) {
                spec = defaultSpec;
                source = "DEFAULT";
            } else {
                // 一个日历都没有：用内置兜底单班（与 ApsCalendar.fallback() 参数一致，见 D12）
                spec = CalendarService.fallbackSpec();
                source = "FALLBACK";
            }
            List<ShiftInterval> list = new ArrayList<>();
            for (CalendarSlotPort.Slot slot : port.slots(spec, from, to)) {
                list.add(new ShiftInterval(slot.start(), slot.end()));
            }
            intervals.put(ref.id(), List.copyOf(list));
            sources.put(ref.id(), source);
        }
        return new CalendarPlan(refs, intervals, sources, plannedCodes);
    }

    public record CalendarPlan(Map<Long, EquipmentRefRow> refs,
                               Map<Long, List<ShiftInterval>> intervals,
                               Map<Long, String> sources,
                               Set<String> plannedReasonCodes) {
    }
}
