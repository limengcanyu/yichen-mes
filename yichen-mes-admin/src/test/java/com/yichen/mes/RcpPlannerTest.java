package com.yichen.mes;

import com.yichen.mes.execution.rcp.RcpPlanner;
import com.yichen.mes.execution.rcp.RcpPlanner.Abandoned;
import com.yichen.mes.execution.rcp.RcpPlanner.Capacity;
import com.yichen.mes.execution.rcp.RcpPlanner.PlaceResult;
import com.yichen.mes.execution.rcp.RcpPlanner.Slice;
import com.yichen.mes.execution.rcp.RcpPlanner.Step;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M26 粗能力放置内核的纯算法单测（不起 Spring）：跨天切分、工序逆序/正序、当天装满顺延、
 * 非工作日跳过、无产能时的放弃、正排不截断。
 *
 * <p>这里锁的是「RCCP 折出来的分钟 = 排程会占用的分钟」这条口径，算法改了先红。
 */
class RcpPlannerTest {

    /** 2026-12-21 是周一 */
    private static final LocalDate MON = LocalDate.of(2026, 12, 21);

    private static final String CNC = "CNC";

    /** 周一至周五上班，每天 minutesPerDay 分钟 */
    private static Capacity weekday(long minutesPerDay) {
        return (type, date) -> date.getDayOfWeek().getValue() >= 6 ? 0 : minutesPerDay;
    }

    /** 某个资源组某天的片段合计，便于断言（避免依赖 slices 的下标顺序） */
    private static Map<String, Long> byTypeAndDate(List<Slice> slices) {
        Map<String, Long> map = new TreeMap<>();
        slices.forEach(s -> map.merge(s.stationType() + "@" + s.date(), s.minutes(), Long::sum));
        return map;
    }

    @Test
    @DisplayName("单工序刚好一天装完：一个片段落在需求日")
    void singleOperationOneDay() {
        PlaceResult r = RcpPlanner.placeBackward(List.of(new Step(CNC, 10, 480L)), MON, weekday(480));
        assertEquals(1, r.slices().size());
        assertEquals(MON, r.slices().get(0).date());
        assertEquals(480L, r.slices().get(0).minutes());
        assertEquals(MON, r.earliest());
        assertEquals(MON, r.latest());
        assertTrue(r.abandoned().isEmpty());
    }

    @Test
    @DisplayName("单工序 360 分钟、日 240：240 落需求日、120 落上一个工作日（跳过周末）")
    void singleOperationCrossDays() {
        PlaceResult r = RcpPlanner.placeBackward(List.of(new Step(CNC, 10, 360L)), MON, weekday(240));
        Map<String, Long> map = byTypeAndDate(r.slices());
        assertEquals(240L, map.get(CNC + "@" + MON));
        assertEquals(120L, map.get(CNC + "@2026-12-18"));   // 周五
        assertEquals(LocalDate.of(2026, 12, 18), r.earliest());
        assertEquals(MON, r.latest());
    }

    @Test
    @DisplayName("三道同资源工序逆序：后道占需求日，前道装满后顺延到上一工作日")
    void threeOperationsBackward() {
        PlaceResult r = RcpPlanner.placeBackward(List.of(
                new Step(CNC, 10, 240L), new Step(CNC, 20, 240L), new Step(CNC, 30, 240L)), MON, weekday(480));
        Map<String, Long> map = byTypeAndDate(r.slices());
        assertEquals(480L, map.get(CNC + "@" + MON));        // seq30 + seq20 各 240，当天装到 480
        assertEquals(240L, map.get(CNC + "@2026-12-18"));     // seq10 顺延到上周五
        assertEquals(240L * 3, r.slices().stream().mapToLong(Slice::minutes).sum());
    }

    @Test
    @DisplayName("需求日是非工作日：从它之前的工作日开始落")
    void dueOnWeekend() {
        LocalDate sat = LocalDate.of(2026, 12, 19);
        PlaceResult r = RcpPlanner.placeBackward(List.of(new Step(CNC, 10, 120L)), sat, weekday(480));
        assertEquals(1, r.slices().size());
        assertEquals(LocalDate.of(2026, 12, 18), r.slices().get(0).date());
    }

    @Test
    @DisplayName("倒推穿过窗口：2000 分钟 / 日 480 一路退到更早，earliest 早于需求日 4 个工作日")
    void backwardPassesToday() {
        PlaceResult r = RcpPlanner.placeBackward(List.of(new Step(CNC, 10, 2000L)), MON, weekday(480));
        assertEquals(2000L, r.slices().stream().mapToLong(Slice::minutes).sum());
        // MON / 12-18 / 12-17 / 12-16 各 480 = 1920，剩 80 落 12-15
        assertEquals(LocalDate.of(2026, 12, 15), r.earliest());
        assertEquals(80L, byTypeAndDate(r.slices()).get(CNC + "@2026-12-15"));
    }

    @Test
    @DisplayName("资源组一天都没有可用分钟：片段为空、剩余分钟进 abandoned（不静默丢）")
    void noCapacityAtAll() {
        PlaceResult r = RcpPlanner.placeBackward(List.of(new Step(CNC, 10, 300L)), MON, (type, date) -> 0L);
        assertTrue(r.slices().isEmpty());
        assertEquals(1, r.abandoned().size());
        Abandoned a = r.abandoned().get(0);
        assertEquals(CNC, a.stationType());
        assertEquals(300L, a.minutes());
        assertNull(r.earliest());
    }

    @Test
    @DisplayName("最小格：1 分钟工序仍占 1 分钟")
    void oneMinute() {
        PlaceResult r = RcpPlanner.placeBackward(List.of(new Step(CNC, 10, 1L)), MON, weekday(480));
        assertEquals(1, r.slices().size());
        assertEquals(1L, r.slices().get(0).minutes());
    }

    @Test
    @DisplayName("正排：seq 升序，前道占今天、当天装满后顺延到下一工作日")
    void forwardAscending() {
        PlaceResult r = RcpPlanner.placeForward(List.of(
                new Step(CNC, 20, 240L), new Step(CNC, 10, 480L)), MON, weekday(480));
        Map<String, Long> map = byTypeAndDate(r.slices());
        assertEquals(480L, map.get(CNC + "@" + MON));          // seq10 占满今天
        assertEquals(240L, map.get(CNC + "@2026-12-22"));       // seq20 顺延到周二
        assertEquals(MON, r.earliest());
        assertEquals(LocalDate.of(2026, 12, 22), r.latest());
    }

    @Test
    @DisplayName("正排不截断：1000 分钟装到第三天，latest 可超过交期（由服务侧比交期）")
    void forwardDoesNotTruncate() {
        PlaceResult r = RcpPlanner.placeForward(List.of(new Step(CNC, 10, 1000L)), MON, weekday(480));
        assertEquals(1000L, r.slices().stream().mapToLong(Slice::minutes).sum());
        assertEquals(3, r.slices().size());
        assertEquals(LocalDate.of(2026, 12, 23), r.latest());
        assertTrue(r.latest().isAfter(MON));
        assertEquals(Map.of("CNC@2026-12-23", 40L),
                r.slices().stream().skip(2).collect(Collectors.toMap(
                        s -> s.stationType() + "@" + s.date(), Slice::minutes)));
    }
}
