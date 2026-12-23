package com.yichen.mes.base.service;

import com.yichen.mes.base.dto.CalendarSpec;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 日历「某天/某区间有哪些可干活的时间段」的出口（SPI）。
 *
 * <p>区间展开的**唯一实现**在 execution 的 {@code ApsCalendar}——排程怎么算、预览就怎么画，
 * 否则用户看到「08:00–16:00」而排程按「08:00–12:00」走，正是坑 121 那类「同一名词两个数字」。
 * base 只定义接口，execution 实现（依赖方向 admin → 业务模块 → framework → common 不破）。
 */
public interface CalendarSlotPort {

    List<Slot> slots(CalendarSpec spec, LocalDate date);

    /**
     * 任意区间内的班次段（M36-B 报表用），结果已与 {@code [from, to)} 求交。
     *
     * <p>默认实现按天循环调 {@link #slots(CalendarSpec, LocalDate)}，实现类不用改。
     * 两个容易踩的点：
     * <ul>
     *   <li><b>必须从 from 的前一天开始循环</b>：{@code intervalsOf(d)} 返回的是「起始日 = d」的段，
     *       前一天 22:00 起的夜班会跨进 from；从 from 当天起循环会漏掉它。</li>
     *   <li><b>必须按 {@code (shiftCode, start)} 去重</b>：{@code ApsCalendar} 的区间已按 d-1/d/d+1 合并过，
     *       同一段夜班在 d 与 d+1 的调用里都会出现，不去重会让日历时间翻倍。</li>
     * </ul>
     */
    default List<Slot> slots(CalendarSpec spec, LocalDateTime from, LocalDateTime to) {
        if (spec == null || from == null || to == null || !to.isAfter(from)) {
            return List.of();
        }
        Map<String, Slot> merged = new LinkedHashMap<>();
        LocalDate last = to.toLocalDate();
        for (LocalDate d = from.toLocalDate().minusDays(1); !d.isAfter(last); d = d.plusDays(1)) {
            for (Slot slot : slots(spec, d)) {
                LocalDateTime start = slot.start().isAfter(from) ? slot.start() : from;
                LocalDateTime end = slot.end().isAfter(to) ? to : slot.end();
                if (!end.isAfter(start)) {
                    continue;
                }
                merged.putIfAbsent(slot.shiftCode() + "@" + slot.start(),
                        new Slot(slot.shiftCode(), slot.shiftName(), start, end));
            }
        }
        return List.copyOf(merged.values());
    }

    record Slot(String shiftCode, String shiftName, LocalDateTime start, LocalDateTime end) {
    }
}
