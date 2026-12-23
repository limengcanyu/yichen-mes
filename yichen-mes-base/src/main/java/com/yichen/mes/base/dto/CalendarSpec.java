package com.yichen.mes.base.dto;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 日历的纯数据快照（M36-A）：base 模块交给 execution 建 {@code ApsCalendar} 用。
 *
 * <p>为什么要这个中间层：{@code ApsCalendar} 在 execution 模块，base 不能反向依赖它
 * （依赖方向 admin → 业务模块 → framework → common）。base 只产出数据，execution 侧用
 * {@code CalendarFactory} 转换，模块边界不破。
 *
 * <p>{@code shifts} 为空时表示「没有配班次」，引擎按 {@code fallbackDayStart +
 * fallbackDayMinutes} 退化成一个班次——与 M36-A 之前的行为逐位一致。
 */
public record CalendarSpec(String code,
                           String name,
                           String workDays,
                           String fallbackDayStart,
                           Integer fallbackDayMinutes,
                           List<ShiftSpec> shifts,
                           Map<LocalDate, ExceptionSpec> exceptions) {

    public record ShiftSpec(String code, String startTime, int minutes) {
    }

    /** OFF=停班；ON=上班（可按 overrideStartTime / workMinutes 收窄成半日班） */
    public record ExceptionSpec(String type, String overrideStartTime, Integer workMinutes) {
        public boolean off() {
            return "OFF".equals(type);
        }
    }
}
