package com.yichen.mes.execution.aps;

import com.yichen.mes.base.dto.CalendarSpec;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link CalendarSpec}（base 模块的纯数据）→ {@link ApsCalendar}（execution 的纯算法）。
 *
 * <p>存在的唯一理由是不让 base 反向依赖 execution（依赖方向 admin → 业务模块 → framework → common）：
 * 日历的读写与解析链在 base，时间推进在 execution，中间用这个工厂转一次。
 */
public final class CalendarFactory {

    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    private CalendarFactory() {
    }

    public static ApsCalendar of(CalendarSpec spec) {
        if (spec == null) {
            return ApsCalendar.fallback();
        }
        String workDays = spec.workDays() == null ? "1111100" : spec.workDays();
        List<ApsCalendar.ShiftDef> shifts = new ArrayList<>();
        if (spec.shifts() != null) {
            for (CalendarSpec.ShiftSpec s : spec.shifts()) {
                shifts.add(new ApsCalendar.ShiftDef(s.code(), s.code(), parse(s.startTime()), s.minutes()));
            }
        }
        if (shifts.isEmpty()) {
            // 没配班次：退化成「兜底单班」，与 M36-A 之前逐位一致
            int minutes = spec.fallbackDayMinutes() == null || spec.fallbackDayMinutes() <= 0
                    ? 480 : spec.fallbackDayMinutes();
            shifts.add(new ApsCalendar.ShiftDef("S1", "白班", parse(spec.fallbackDayStart()), minutes));
        }
        Map<LocalDate, ApsCalendar.Exc> exceptions = new HashMap<>();
        if (spec.exceptions() != null) {
            spec.exceptions().forEach((date, e) -> {
                if (e == null) {
                    return;
                }
                if (e.off()) {
                    exceptions.put(date, ApsCalendar.Exc.off());
                } else {
                    exceptions.put(date, ApsCalendar.Exc.on(
                            e.overrideStartTime() == null ? null : parse(e.overrideStartTime()),
                            e.workMinutes()));
                }
            });
        }
        return new ApsCalendar(workDays, shifts, exceptions);
    }

    private static LocalTime parse(String value) {
        return LocalTime.parse(value == null ? "08:00" : value, HH_MM);
    }
}
