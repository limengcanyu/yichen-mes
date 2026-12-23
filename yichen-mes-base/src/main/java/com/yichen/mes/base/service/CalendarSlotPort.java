package com.yichen.mes.base.service;

import com.yichen.mes.base.dto.CalendarSpec;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 日历「某天有哪些可干活的时间段」的出口（SPI）。
 *
 * <p>区间展开的**唯一实现**在 execution 的 {@code ApsCalendar}——排程怎么算、预览就怎么画，
 * 否则用户看到「08:00–16:00」而排程按「08:00–12:00」走，正是坑 121 那类「同一名词两个数字」。
 * base 只定义接口，execution 实现（依赖方向 admin → 业务模块 → framework → common 不破）。
 */
public interface CalendarSlotPort {

    List<Slot> slots(CalendarSpec spec, LocalDate date);

    record Slot(String shiftCode, String shiftName, LocalDateTime start, LocalDateTime end) {
    }
}
