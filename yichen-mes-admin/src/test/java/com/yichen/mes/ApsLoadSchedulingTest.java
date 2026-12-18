package com.yichen.mes;

import com.yichen.mes.execution.aps.ApsCalendar;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M23-APS3A 产能负荷图的纯计算部分：只测「区间 → 每天班次内分钟」的切分。
 * <p>日历与排程同款：周一至周五、08:00 起 480 分钟（16:00 下班）。
 * 2026-12-17 周四、12-18 周五、12-19/20 周末、12-21 周一。
 */
class ApsLoadSchedulingTest {

    private static final LocalDate THU = LocalDate.of(2026, 12, 17);
    private static final LocalDate FRI = LocalDate.of(2026, 12, 18);
    private static final LocalDate MON = LocalDate.of(2026, 12, 21);

    private final ApsCalendar cal = ApsCalendar.fallback();
    /** 真机那台工位绑的是四小时班（08:00 起 240 分钟 → 12:00 下班），跨天用例按它算 */
    private final ApsCalendar fourHour = new ApsCalendar("1111100", "08:00", 240);

    @Test
    @DisplayName("切分：同一天内一段 → 一行")
    void splitStaysInDay() {
        List<ApsCalendar.DaySlice> slices = cal.splitByDay(
                LocalDateTime.of(2026, 12, 18, 9, 0), LocalDateTime.of(2026, 12, 18, 11, 0));

        assertEquals(1, slices.size());
        assertEquals(FRI, slices.get(0).date());
        assertEquals(120, slices.get(0).minutes());
    }

    @Test
    @DisplayName("切分：跨天工序按天摊开（11:50 → 次日 12:00 = 10 + 240，合计 250）")
    void splitCrossesDay() {
        List<ApsCalendar.DaySlice> slices = fourHour.splitByDay(
                LocalDateTime.of(2026, 12, 17, 11, 50), LocalDateTime.of(2026, 12, 18, 12, 0));

        assertEquals(2, slices.size());
        assertEquals(THU, slices.get(0).date());
        assertEquals(10, slices.get(0).minutes(), "17 日只剩 11:50-12:00 这 10 分钟");
        assertEquals(FRI, slices.get(1).date());
        assertEquals(240, slices.get(1).minutes(), "18 日整段 08:00-12:00");
        assertEquals(250, slices.stream().mapToLong(ApsCalendar.DaySlice::minutes).sum(),
                "合计必须等于工序的工作分钟，一分不多一分不少");
    }

    @Test
    @DisplayName("切分：跨周末只算工作日（周五 60 + 周一 90，夜里与周末不算负荷）")
    void splitSkipsWeekendAndNight() {
        List<ApsCalendar.DaySlice> slices = cal.splitByDay(
                LocalDateTime.of(2026, 12, 18, 15, 0), LocalDateTime.of(2026, 12, 21, 9, 30));

        assertEquals(2, slices.size());
        assertEquals(FRI, slices.get(0).date());
        assertEquals(60, slices.get(0).minutes());
        assertEquals(MON, slices.get(1).date());
        assertEquals(90, slices.get(1).minutes());
        assertEquals(150, slices.stream().mapToLong(ApsCalendar.DaySlice::minutes).sum(),
                "墙钟 4260 分钟里只有 150 分钟在班次内");
    }

    @Test
    @DisplayName("切分：越过下班时间的部分不计（15:00-18:00 → 只有 60 分钟）")
    void splitIgnoresOffShift() {
        List<ApsCalendar.DaySlice> slices = cal.splitByDay(
                LocalDateTime.of(2026, 12, 18, 15, 0), LocalDateTime.of(2026, 12, 18, 18, 0));

        assertEquals(1, slices.size());
        assertEquals(60, slices.get(0).minutes(), "16:00 之后不属于这天的工作时间");
    }

    @Test
    @DisplayName("切分：完全落在周末 → 空")
    void splitEmptyWhenWeekendOnly() {
        assertTrue(cal.splitByDay(LocalDateTime.of(2026, 12, 19, 9, 0),
                LocalDateTime.of(2026, 12, 19, 17, 0)).isEmpty(), "周六没有工作时段");
    }

    @Test
    @DisplayName("切分：零长度 / 反向 / 空值 → 空，不抛异常")
    void splitEmptyForDegenerateRange() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 18, 9, 0);
        assertTrue(cal.splitByDay(t, t).isEmpty());
        assertTrue(cal.splitByDay(t, t.minusMinutes(30)).isEmpty());
        assertTrue(cal.splitByDay(null, t).isEmpty());
    }

    @Test
    @DisplayName("切分：正好在上班那一刻结束，不给这天留 0 分钟的行")
    void splitNoZeroMinuteRow() {
        // 前一天 15:00 → 次日 08:00（正好开工时刻）：次日 0 分钟，不该出现
        List<ApsCalendar.DaySlice> slices = cal.splitByDay(
                LocalDateTime.of(2026, 12, 17, 15, 0), LocalDateTime.of(2026, 12, 18, 8, 0));

        assertEquals(1, slices.size());
        assertEquals(THU, slices.get(0).date());
        assertEquals(60, slices.get(0).minutes());
    }
}
