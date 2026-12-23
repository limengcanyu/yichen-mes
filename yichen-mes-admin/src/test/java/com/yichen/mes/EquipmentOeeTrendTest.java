package com.yichen.mes;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.report.dto.EquipmentOeeRow;
import com.yichen.mes.report.dto.EquipmentOeeTrendPoint;
import com.yichen.mes.report.dto.EquipmentOeeTrendResult;
import com.yichen.mes.report.service.ReportService;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M37 设备 OEE 逐日趋势（集成，真实 PostgreSQL）。
 *
 * <p>验收面三条：① 单日点必须等于 OEE 报表同设备同日（不许两套算法）；
 * ② 无效日（非工作日 / 未采集 / 今天进行中）不进达标率；③ 区间值由可加量重算，不是每日平均。
 *
 * <p>窗口全部落在过去（2026-12-07 周一 ~ 12-13 周日）：趋势会把 {@code to} 收口到 now，
 * 用未来日期会让点变成「到今天为止」，断言没法固定。
 */
class EquipmentOeeTrendTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;
    /** 三班制 720 分钟/天，七天全上 */
    private static final Long CAL_3S = 9_961_001L;
    /** 单班 480 分钟/天，周一到周五 */
    private static final Long CAL_WEEK = 9_961_002L;
    private static final Long EQ = 9_961_010L;

    private static final LocalDate WEEK_FROM = LocalDate.of(2026, 12, 7);
    private static final LocalDate WEEK_TO = LocalDate.of(2026, 12, 13);
    private static final LocalDateTime WEEK_START = WEEK_FROM.atStartOfDay();
    private static final LocalDateTime WEEK_END = WEEK_TO.plusDays(1).atStartOfDay();

    @Autowired
    private ReportService reportService;

    private long seq = 0;
    private Long reportTaskId;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 造数

    private void insertCalendar(Long id, String code, String workDays, String dayStart, int dayMinutes) {
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, doc_no, code, name, work_days, day_start, "
                        + "day_minutes, is_default, status, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, FALSE, 'ENABLED', 0, FALSE)",
                id, TENANT, code, code, code, workDays, dayStart, dayMinutes);
    }

    private void insertShift(Long calendarId, String code, int seqNo, String start, int minutes) {
        jdbc.update("INSERT INTO base_calendar_shift (id, tenant_id, doc_no, calendar_id, seq, code, name, "
                        + "start_time, minutes, enabled, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, TRUE, 0, FALSE)",
                ++seq, TENANT, code, calendarId, seqNo, code, code, start, minutes);
    }

    /** 08:00/240 + 13:00/240 + 23:00/240（夜班跨夜到次日 03:00）= 720 分钟/天 */
    private void shifts3(Long calendarId) {
        insertShift(calendarId, "AM", 1, "08:00", 240);
        insertShift(calendarId, "PM", 2, "13:00", 240);
        insertShift(calendarId, "NIGHT", 3, "23:00", 240);
    }

    private void insertEquipment(Long id, String code, Long calendarId, String oeeTarget) {
        jdbc.update("INSERT INTO base_equipment (id, tenant_id, doc_no, code, name, calendar_id, status, "
                        + "oee_target, version, deleted) VALUES (?, ?, ?, ?, ?, ?, 'RUNNING', ?, 0, FALSE)",
                id, TENANT, code, code, code, calendarId,
                oeeTarget == null ? null : new BigDecimal(oeeTarget));
    }

    private void insertSpan(Long equipmentId, String state, LocalDateTime start, LocalDateTime end) {
        jdbc.update("INSERT INTO dev_state_span (id, tenant_id, doc_no, equipment_id, state, "
                        + "start_time, end_time, source, version, deleted) VALUES (?, ?, ?, ?, ?, ?, ?, "
                        + "'SIGNAL', 0, FALSE)",
                ++seq, TENANT, "SP-" + seq, equipmentId, state, start, end);
    }

    /** 一条工序 + 一条任务（同设备共用），后续报工都挂在这条任务上 */
    private void ensureTask(Long equipmentId, String stdMinutes) {
        if (reportTaskId != null) {
            return;
        }
        long routingId = 9_962_100L;
        long opId = 9_962_200L;
        reportTaskId = 9_962_300L;
        jdbc.update("INSERT INTO base_routing (id, tenant_id, code, name, status, version, deleted) "
                + "VALUES (?, ?, ?, ?, 'ENABLED', 0, FALSE)", routingId, TENANT, "RT-M37", "趋势测试路线");
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "std_minutes, status, version, deleted) "
                        + "VALUES (?, ?, ?, ?, 1, 'OP1', '趋势测试工序', ?, 'ENABLED', 0, FALSE)",
                opId, TENANT, "OP-M37", routingId, new BigDecimal(stdMinutes));
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, doc_no, work_order_id, operation_id, seq, "
                        + "equipment_id, plan_qty, status, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, 1, ?, 1000, 'COMPLETED', 0, FALSE)",
                reportTaskId, TENANT, "TASK-M37", 9_969_999L, opId, equipmentId);
    }

    private void insertReport(Long equipmentId, String stdMinutes, String good, String scrap,
                              LocalDateTime reportedAt) {
        ensureTask(equipmentId, stdMinutes);
        jdbc.update("INSERT INTO wo_work_report (id, tenant_id, doc_no, operation_task_id, qualified_qty, "
                        + "scrap_qty, reported_at, status, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, 'CONFIRMED', 0, FALSE)",
                ++seq, TENANT, "WR-" + seq, reportTaskId, new BigDecimal(good), new BigDecimal(scrap), reportedAt);
    }

    private EquipmentOeeTrendPoint point(EquipmentOeeTrendResult result, LocalDate date) {
        return result.points().stream()
                .filter(p -> date.toString().equals(p.date()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有 " + date + " 这个点"));
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("七天全采集：7 个有效点，每天日历 720，OEE 0.5")
    void sevenDaysAllCollected() {
        insertCalendar(CAL_3S, "CAL-3S", "1111111", "08:00", 480);
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S, null);
        insertSpan(EQ, "RUNNING", WEEK_START, WEEK_END);
        // 每天 36 件 × 10 分钟标准工时 = 理想 360 分钟 → P = 360/720 = 0.5
        for (int i = 0; i < 7; i++) {
            insertReport(EQ, "10", "36", "0", WEEK_FROM.plusDays(i).atTime(11, 0));
        }

        EquipmentOeeTrendResult r = reportService.equipmentOeeTrend(WEEK_FROM, WEEK_TO, EQ);
        assertEquals(7, r.points().size());
        assertEquals(7, r.summary().validDays());
        assertEquals(0, r.summary().targetDays());
        assertNull(r.summary().achievementRate());
        for (EquipmentOeeTrendPoint p : r.points()) {
            assertTrue(p.valid(), p.date() + " 应该有效");
            assertTrue(p.collected());
            assertEquals(720, p.calendarMinutes(), p.date());
            assertEquals(720, p.runMinutes(), p.date());
            assertEquals(1d, p.availability(), 0.0001);
            assertEquals(0.5d, p.performance(), 0.0001);
            assertEquals(1d, p.quality(), 0.0001);
            assertEquals(0.5d, p.oee(), 0.0001);
        }
        assertEquals(5040, r.summary().calendarMinutes());
        assertEquals(0.5d, r.summary().oee(), 0.0001);
    }

    @Test
    @DisplayName("单日趋势点 == OEE 报表同设备同日（四个比率逐字段）")
    void pointMatchesOeeReport() {
        insertCalendar(CAL_3S, "CAL-3S", "1111111", "08:00", 480);
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S, null);
        LocalDate day = WEEK_FROM.plusDays(1);       // 12-08 周二
        insertSpan(EQ, "RUNNING", day.atTime(8, 0), day.atTime(20, 0));
        insertSpan(EQ, "DOWN", day.atTime(20, 0), day.atTime(23, 0));
        insertReport(EQ, "10", "20", "4", day.atTime(12, 0));

        EquipmentOeeTrendPoint p = point(reportService.equipmentOeeTrend(day, day, EQ), day);
        EquipmentOeeRow row = reportService.equipmentOee(day, day, EQ).rows().get(0);

        assertEquals(row.calendarMinutes(), p.calendarMinutes());
        assertEquals(row.plannedProductionMinutes(), p.plannedProductionMinutes());
        assertEquals(row.runMinutes(), p.runMinutes());
        assertEquals(row.availability(), p.availability());
        assertEquals(row.performance(), p.performance());
        assertEquals(row.quality(), p.quality());
        assertEquals(row.oee(), p.oee());
    }

    @Test
    @DisplayName("非工作日标记 holiday 且不算有效日：周末两天日历 0")
    void holidayMarkedInvalid() {
        insertCalendar(CAL_WEEK, "CAL-WEEK", "1111100", "08:00", 480);
        insertEquipment(EQ, "EQ-WEEK", CAL_WEEK, null);
        insertSpan(EQ, "IDLE", WEEK_START, WEEK_END);

        EquipmentOeeTrendResult r = reportService.equipmentOeeTrend(WEEK_FROM, WEEK_TO, EQ);
        assertEquals(5, r.summary().validDays());
        for (LocalDate d : List.of(LocalDate.of(2026, 12, 12), LocalDate.of(2026, 12, 13))) {
            EquipmentOeeTrendPoint p = point(r, d);
            assertFalse(p.valid(), d + " 是周末");
            assertTrue(p.holiday(), d + " 应标记 non-working");
            assertEquals(0, p.calendarMinutes());
        }
        assertTrue(point(r, WEEK_FROM).valid());
    }

    @Test
    @DisplayName("没采集的日子 collected=false，不进有效日")
    void noCollectionMarkedInvalid() {
        insertCalendar(CAL_3S, "CAL-3S", "1111111", "08:00", 480);
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S, null);
        // 只采到前三天
        insertSpan(EQ, "RUNNING", WEEK_START, WEEK_FROM.plusDays(3).atStartOfDay());

        EquipmentOeeTrendResult r = reportService.equipmentOeeTrend(WEEK_FROM, WEEK_TO, EQ);
        assertEquals(3, r.summary().validDays());
        EquipmentOeeTrendPoint p = point(r, WEEK_FROM.plusDays(4));
        assertFalse(p.valid());
        assertFalse(p.collected());
        assertEquals(720, p.calendarMinutes());     // 日历照算，只是没采集
        assertNull(p.availability());               // 不能显示成 0%
    }

    @Test
    @DisplayName("今天进行中：inProgress=true，不参与达标率")
    void todayInProgressExcluded() {
        insertCalendar(CAL_3S, "CAL-3S", "1111111", "08:00", 480);
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S, "50");
        LocalDate today = LocalDate.now();
        LocalDate start = today.minusDays(2);
        insertSpan(EQ, "RUNNING", start.atStartOfDay(), LocalDateTime.now());

        EquipmentOeeTrendResult r = reportService.equipmentOeeTrend(start, today, EQ);
        assertEquals(3, r.points().size());
        EquipmentOeeTrendPoint p = point(r, today);
        assertTrue(p.inProgress());
        assertFalse(p.valid());
        assertEquals(2, r.summary().validDays());
    }

    @Test
    @DisplayName("达标率按天算：3 天达标 / 5 个有效日 = 60%")
    void achievementRateByDay() {
        insertCalendar(CAL_WEEK, "CAL-WEEK", "1111100", "08:00", 480);
        insertEquipment(EQ, "EQ-WEEK", CAL_WEEK, "50");
        insertSpan(EQ, "RUNNING", WEEK_START, WEEK_END);
        // 周一到周三：24 件 × 10 分钟 = 理想 240 / 运行 480 → P=0.5 → OEE=0.5（达标）
        for (int i = 0; i < 3; i++) {
            insertReport(EQ, "10", "24", "0", WEEK_FROM.plusDays(i).atTime(11, 0));
        }
        // 周四周五：4 件 → 理想 40 / 480 → P=0.0833 → 不达标
        for (int i = 3; i < 5; i++) {
            insertReport(EQ, "10", "4", "0", WEEK_FROM.plusDays(i).atTime(11, 0));
        }

        EquipmentOeeTrendResult r = reportService.equipmentOeeTrend(WEEK_FROM, WEEK_TO, EQ);
        assertEquals(5, r.summary().validDays());
        assertEquals(3, r.summary().targetDays());
        assertEquals(60d, r.summary().achievementRate(), 0.001);
        assertTrue(point(r, WEEK_FROM).metTarget());
        assertFalse(point(r, WEEK_FROM.plusDays(3)).metTarget());
    }

    @Test
    @DisplayName("未设目标：目标线为空，达标率 null，点里 metTarget 为 null")
    void noTargetGivesNull() {
        insertCalendar(CAL_3S, "CAL-3S", "1111111", "08:00", 480);
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S, null);
        insertSpan(EQ, "RUNNING", WEEK_START, WEEK_END);

        EquipmentOeeTrendResult r = reportService.equipmentOeeTrend(WEEK_FROM, WEEK_TO, EQ);
        assertNull(r.oeeTarget());
        assertNull(r.summary().achievementRate());
        assertEquals(0, r.summary().targetDays());
        assertNull(point(r, WEEK_FROM).metTarget());
    }

    @Test
    @DisplayName("区间超过 92 天直接拒绝：10001 且消息点名上限")
    void rangeOver92DaysRejected() {
        insertEquipment(EQ, "EQ-X", null, null);
        BusinessException e = assertThrows(BusinessException.class,
                () -> reportService.equipmentOeeTrend(LocalDate.of(2026, 9, 1), WEEK_TO, EQ));
        assertTrue(e.getMessage().contains("92"), e.getMessage());
    }

    @Test
    @DisplayName("跨天状态区间切成两段：20:00→次日 04:00 共 240 分钟，两天各算各的")
    void crossDaySpanSplit() {
        insertCalendar(CAL_3S, "CAL-3S", "1111111", "08:00", 480);
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S, null);
        insertSpan(EQ, "RUNNING", WEEK_FROM.atTime(20, 0), WEEK_FROM.plusDays(1).atTime(4, 0));

        EquipmentOeeTrendResult r = reportService.equipmentOeeTrend(WEEK_FROM, WEEK_FROM.plusDays(1), EQ);
        assertEquals(60, point(r, WEEK_FROM).runMinutes());                 // 23:00-24:00
        assertEquals(180, point(r, WEEK_FROM.plusDays(1)).runMinutes());     // 00:00-03:00
        assertEquals(240, r.summary().runMinutes());
    }

    @Test
    @DisplayName("不绑日历且没有默认日历：走内置兜底单班，工作日 5×480")
    void fallbackCalendarUsed() {
        Integer def = jdbc.queryForObject(
                "SELECT count(*) FROM base_calendar WHERE tenant_id = ? AND is_default = TRUE AND deleted = FALSE",
                Integer.class, TENANT);
        assertEquals(0, def, "前置条件：库里不该有默认日历");
        insertEquipment(EQ, "EQ-NOCAL", null, null);

        EquipmentOeeTrendResult r = reportService.equipmentOeeTrend(WEEK_FROM, WEEK_TO, EQ);
        assertEquals("FALLBACK", r.calendarSource());
        assertEquals(2400, r.summary().calendarMinutes());  // 兜底 1111100 / 480 分钟 × 5 天
        assertEquals(0, r.summary().validDays());           // 没采集
    }

    @Test
    @DisplayName("区间汇总与 OEE 报表同区间逐字段一致（同一公式，不许两套）")
    void summaryMatchesOeeReport() {
        insertCalendar(CAL_3S, "CAL-3S", "1111111", "08:00", 480);
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S, null);
        insertSpan(EQ, "RUNNING", WEEK_START, WEEK_START.plusDays(3));
        insertSpan(EQ, "DOWN", WEEK_START.plusDays(3), WEEK_START.plusDays(4));
        insertSpan(EQ, "IDLE", WEEK_START.plusDays(4), WEEK_END);
        insertReport(EQ, "10", "36", "2", WEEK_FROM.plusDays(1).atTime(11, 0));
        insertReport(EQ, "10", "18", "4", WEEK_FROM.plusDays(2).atTime(11, 0));

        EquipmentOeeRow summary = reportService.equipmentOee(WEEK_FROM, WEEK_TO, EQ).summary();
        var trend = reportService.equipmentOeeTrend(WEEK_FROM, WEEK_TO, EQ).summary();
        assertEquals(summary.availability(), trend.availability());
        assertEquals(summary.performance(), trend.performance());
        assertEquals(summary.quality(), trend.quality());
        assertEquals(summary.oee(), trend.oee());
        assertEquals(summary.calendarMinutes(), trend.calendarMinutes());
        assertEquals(summary.runMinutes(), trend.runMinutes());
        assertEquals(summary.downMinutes(), trend.downMinutes());
    }

    @Test
    @DisplayName("质量率不可加：两天 Q=1.0/0.5，区间是 0.6667 不是 0.75")
    void summaryQualityWeighted() {
        insertCalendar(CAL_3S, "CAL-3S", "1111111", "08:00", 480);
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S, null);
        insertSpan(EQ, "RUNNING", WEEK_START, WEEK_START.plusDays(2));
        insertReport(EQ, "10", "10", "0", WEEK_FROM.atTime(11, 0));
        insertReport(EQ, "10", "10", "10", WEEK_FROM.plusDays(1).atTime(11, 0));

        EquipmentOeeTrendResult r = reportService.equipmentOeeTrend(WEEK_FROM, WEEK_FROM.plusDays(1), EQ);
        assertEquals(1d, point(r, WEEK_FROM).quality(), 0.0001);
        assertEquals(0.5d, point(r, WEEK_FROM.plusDays(1)).quality(), 0.0001);
        assertEquals(0.6667d, r.summary().quality(), 0.0001);   // 20/30；算术平均会给 0.75
    }

    @Test
    @DisplayName("不选设备直接拒绝：设备是必填项（全厂趋势没做）")
    void equipmentRequired() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> reportService.equipmentOeeTrend(WEEK_FROM, WEEK_TO, null));
        assertNotNull(e.getMessage());
        assertTrue(e.getMessage().contains("设备"), e.getMessage());
    }
}
