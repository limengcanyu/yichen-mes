package com.yichen.mes;

import com.yichen.mes.execution.aps.ApsCalendar;
import com.yichen.mes.execution.aps.ApsCalendar.Exc;
import com.yichen.mes.execution.aps.ApsCalendar.ShiftDef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M36-A 多班次日历（纯计算，不启 Spring）。
 *
 * <p>三条硬口径：① 三参构造与「一个班次」逐位等价（既有 APS 测试零改动的前提）；
 * ② 班间空档不产出、跨夜班正确跨越、例外优先于周模式；③ Σslices == advance 吃掉的分钟
 * （负荷图与排程必须对得上）。
 */
class WorkCalendarTest {

    /** 2026-12-21 周一；12-26 周六；12-27 周日 */
    private static final LocalDate MON = LocalDate.of(2026, 12, 21);
    private static final LocalDate TUE = MON.plusDays(1);
    private static final LocalDate WED = MON.plusDays(2);
    private static final LocalDate SAT = MON.plusDays(5);

    private static final ShiftDef MORNING = new ShiftDef("AM", "早班", LocalTime.of(8, 0), 240);
    private static final ShiftDef AFTERNOON = new ShiftDef("PM", "中班", LocalTime.of(13, 0), 240);

    /** 两班制：08:00-12:00 + 13:00-17:00，周一至周五 */
    private static ApsCalendar twoShifts(Map<LocalDate, Exc> exceptions) {
        return new ApsCalendar("1111100", List.of(MORNING, AFTERNOON), exceptions);
    }

    @Test
    @DisplayName("三参构造 == 单班构造（既有 APS 行为逐位不变）")
    void singleShiftCompat() {
        ApsCalendar legacy = new ApsCalendar("1111100", "08:00", 480);
        ApsCalendar explicit = new ApsCalendar("1111100",
                List.of(new ShiftDef("S1", "白班", LocalTime.of(8, 0), 480)), Map.of());

        LocalDateTime from = MON.atTime(10, 0);
        assertEquals(legacy.advance(from, 200), explicit.advance(from, 200));
        assertEquals(legacy.advance(from, 200), MON.atTime(13, 20));
        assertEquals(legacy.rewind(MON.atTime(15, 0), 200), explicit.rewind(MON.atTime(15, 0), 200));
        assertEquals(legacy.dayMinutes(), explicit.dayMinutes());
        assertEquals(legacy.splitByDay(from, from.plusMinutes(200)),
                explicit.splitByDay(from, from.plusMinutes(200)));
    }

    @Test
    @DisplayName("两班制跳过午休：11:00 起 150 分钟 → 14:30")
    void twoShiftsSkipLunch() {
        ApsCalendar cal = twoShifts(Map.of());
        assertEquals(MON.atTime(14, 30), cal.advance(MON.atTime(11, 0), 150));
    }

    @Test
    @DisplayName("跨夜班：22:00 起 480 分，23:00 起 120 分 → 次日 01:00")
    void nightShiftCrossesMidnight() {
        ApsCalendar cal = new ApsCalendar("1111100",
                List.of(new ShiftDef("NIGHT", "夜班", LocalTime.of(22, 0), 480)), Map.of());
        assertEquals(TUE.atTime(1, 0), cal.advance(MON.atTime(23, 0), 120));
    }

    @Test
    @DisplayName("班间空档不产出：12:00 起 0 分钟落到 13:00；11:30 起 60 分钟 → 13:30")
    void gapBetweenShiftsNotCapacity() {
        ApsCalendar cal = twoShifts(Map.of());
        assertEquals(MON.atTime(13, 0), cal.advance(MON.atTime(12, 0), 0));
        assertEquals(MON.atTime(13, 30), cal.advance(MON.atTime(11, 30), 60));
    }

    @Test
    @DisplayName("例外 OFF：工作日停班，工序落到下一工作日")
    void offExceptionStopsDay() {
        ApsCalendar cal = twoShifts(Map.of(WED, Exc.off()));
        assertEquals(0, cal.minutesOn(WED));
        assertEquals(WED.plusDays(1).atTime(9, 0), cal.advance(WED.atTime(9, 0), 60));
    }

    @Test
    @DisplayName("例外 ON：周六按周班次上班")
    void onExceptionOnWeekend() {
        ApsCalendar cal = twoShifts(Map.of(SAT, Exc.on(null, null)));
        assertEquals(480, cal.minutesOn(SAT));
        assertEquals(SAT.atTime(9, 0), cal.advance(SAT.atTime(8, 0), 60));
    }

    @Test
    @DisplayName("例外 ON + 覆盖工时：周六只上 08:00-12:00")
    void onExceptionWithMinutes() {
        ApsCalendar cal = twoShifts(Map.of(SAT, Exc.on(null, 240)));
        assertEquals(240, cal.minutesOn(SAT));
        assertEquals(SAT.atTime(12, 0), cal.advance(SAT.atTime(8, 0), 240));
        // 12:00 之后没有产能 → 落到下周一 08:00，再占用 1 分钟
        assertEquals(MON.plusDays(7).atTime(8, 1), cal.advance(SAT.atTime(12, 0), 1));
    }

    @Test
    @DisplayName("例外 ON + 指定开始：周六 13:00-17:00")
    void onExceptionWithStartOverride() {
        ApsCalendar cal = twoShifts(Map.of(SAT, Exc.on(LocalTime.of(13, 0), 240)));
        assertEquals(240, cal.minutesOn(SAT));
        assertEquals(SAT.atTime(14, 0), cal.advance(SAT.atTime(9, 0), 60));
        assertEquals(SAT.atTime(17, 0), cal.advance(SAT.atTime(13, 0), 240));
    }

    @Test
    @DisplayName("倒排跨午休：17:00 回退 150 分钟 → 14:30")
    void rewindAcrossShifts() {
        ApsCalendar cal = twoShifts(Map.of());
        assertEquals(MON.atTime(14, 30), cal.rewind(MON.atTime(17, 0), 150));
        // 回退超过当日产能 → 落到上一工作日（周五）中班：17:00 往前 60 分钟
        assertEquals(MON.minusDays(3).atTime(16, 0), cal.rewind(MON.atTime(9, 0), 120));
    }

    @Test
    @DisplayName("跨夜班的后半段归起始日（负荷图与排程同一口径）")
    void slicesAttributeToStartDay() {
        ApsCalendar cal = new ApsCalendar("1111100",
                List.of(new ShiftDef("NIGHT", "夜班", LocalTime.of(22, 0), 480)), Map.of());
        List<ApsCalendar.DaySlice> slices = cal.splitByDay(MON.atTime(22, 0), TUE.atTime(6, 0));
        assertEquals(1, slices.size());
        assertEquals(MON, slices.get(0).date());
        assertEquals(480, slices.get(0).minutes());
    }

    @Test
    @DisplayName("Σslices == advance 吃掉的分钟（跨天也成立）")
    void sumSlicesEqualsAdvance() {
        ApsCalendar cal = twoShifts(Map.of());
        LocalDateTime from = MON.atTime(11, 0);
        LocalDateTime end = cal.advance(from, 600);
        long sum = cal.splitByDay(from, end).stream().mapToLong(ApsCalendar.DaySlice::minutes).sum();
        assertEquals(600, sum);
        assertEquals(TUE.atTime(14, 0), end);
    }

    @Test
    @DisplayName("dayMinutes 不含例外，minutesOn 含例外")
    void minutesOnHonorsException() {
        ApsCalendar cal = twoShifts(Map.of(WED, Exc.off(), SAT, Exc.on(null, 120)));
        assertEquals(480, cal.dayMinutes());
        assertEquals(0, cal.minutesOn(WED));
        assertEquals(120, cal.minutesOn(SAT));
        assertEquals(480, cal.minutesOn(MON));
    }

    @Test
    @DisplayName("班次重叠在构造期就拒绝（含跨夜班与次日早班）")
    void rejectOverlap() {
        assertThrows(IllegalArgumentException.class, () -> new ApsCalendar("1111100",
                List.of(new ShiftDef("A", "A", LocalTime.of(8, 0), 300),
                        new ShiftDef("B", "B", LocalTime.of(12, 0), 240)), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new ApsCalendar("1111100",
                List.of(new ShiftDef("NIGHT", "夜", LocalTime.of(22, 0), 480),
                        new ShiftDef("EARLY", "早", LocalTime.of(5, 0), 120)), Map.of()));
        assertTrue(new ApsCalendar("1111100", "08:00", 480).dayMinutes() == 480);
    }
}
