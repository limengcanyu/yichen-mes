package com.yichen.mes;

import com.yichen.mes.base.service.CalendarService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.report.dto.EquipmentOeeResult;
import com.yichen.mes.report.dto.EquipmentOeeRow;
import com.yichen.mes.report.service.ReportService;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M36-B 设备日历绑定与 OEE 班次口径（集成，真实 PostgreSQL）。
 *
 * <p>验收面是「配了班次，报表分母真的跟着变」：设备绑日历 → 解析链（EQUIPMENT → DEFAULT → FALLBACK）
 * → 区间展开（跨夜班 + 去重）→ 计算器按班次裁剪。参数在配置里、报表还是 24 小时，等于没做。
 *
 * <p>窗口全部落在过去（2026-12-07 周一 ~ 12-13 周日）：{@code equipmentOee} 会把 {@code to} 按 now 收口，
 * 用未来日期会让窗口变成「到今天为止」，断言就没法固定。
 */
class EquipmentOeeShiftTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;
    private static final Long CAL_3S = 9_950_001L;   // 三班 720 分钟/天，7 天全上
    private static final Long CAL_DEF = 9_950_002L;  // 默认单班 240 分钟/天，周一至周五
    private static final Long EQ = 9_950_010L;
    private static final Long EQ2 = 9_950_011L;

    /** 2026-12-07 周一 ~ 2026-12-13 周日（7 天窗口 = 10080 分钟） */
    private static final LocalDate WEEK_FROM = LocalDate.of(2026, 12, 7);
    private static final LocalDate WEEK_TO = LocalDate.of(2026, 12, 13);
    private static final LocalDateTime MON_START = WEEK_FROM.atStartOfDay();

    @Autowired
    private ReportService reportService;
    @Autowired
    private CalendarService calendarService;

    private long seq = 0;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 造数

    private void insertCalendar(Long id, String code, boolean isDefault, String workDays,
                                String dayStart, int dayMinutes, String status) {
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, doc_no, code, name, work_days, day_start, "
                        + "day_minutes, is_default, status, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, FALSE)",
                id, TENANT, code, code, code, workDays, dayStart, dayMinutes, isDefault, status);
    }

    private void insertShift(Long calendarId, String code, int seqNo, String start, int minutes) {
        jdbc.update("INSERT INTO base_calendar_shift (id, tenant_id, doc_no, calendar_id, seq, code, name, "
                        + "start_time, minutes, enabled, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, TRUE, 0, FALSE)",
                ++seq, TENANT, code, calendarId, seqNo, code, code, start, minutes);
    }

    /** 三班制：08:00/240 + 13:00/240 + 23:00/240（夜班跨夜到次日 03:00） */
    private void shifts3(Long calendarId) {
        insertShift(calendarId, "AM", 1, "08:00", 240);
        insertShift(calendarId, "PM", 2, "13:00", 240);
        insertShift(calendarId, "NIGHT", 3, "23:00", 240);
    }

    private void insertEquipment(Long id, String code, Long calendarId) {
        jdbc.update("INSERT INTO base_equipment (id, tenant_id, doc_no, code, name, calendar_id, status, "
                        + "version, deleted) VALUES (?, ?, ?, ?, ?, ?, 'RUNNING', 0, FALSE)",
                id, TENANT, code, code, code, calendarId);
    }

    private void insertSpan(Long equipmentId, String state, String reasonCode,
                            LocalDateTime start, LocalDateTime end) {
        jdbc.update("INSERT INTO dev_state_span (id, tenant_id, doc_no, equipment_id, state, reason_code, "
                        + "start_time, end_time, source, version, deleted) VALUES (?, ?, ?, ?, ?, ?, ?, ?, "
                        + "'SIGNAL', 0, FALSE)",
                ++seq, TENANT, "SP-" + seq, equipmentId, state, reasonCode, start, end);
    }

    private EquipmentOeeRow row(EquipmentOeeResult result, Long equipmentId) {
        return result.rows().stream()
                .filter(r -> equipmentId.equals(r.equipmentId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有设备 " + equipmentId + " 的行"));
    }

    // ---------------------------------------------------------------- 用例（6~14）

    @Test
    @DisplayName("两班/三班日历把 7 天窗口切成一半：日历 5040，非班次 5040")
    void twoShiftCalendarHalvesWindow() {
        insertCalendar(CAL_3S, "CAL-3S", false, "1111111", "08:00", 480, "ENABLED");
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S);
        insertSpan(EQ, "IDLE", null, MON_START, WEEK_TO.plusDays(1).atStartOfDay());

        EquipmentOeeResult r = reportService.equipmentOee(WEEK_FROM, WEEK_TO, EQ);
        EquipmentOeeRow row = row(r, EQ);
        // 720 × 7；跨夜夜班的边界（12-06 23:00→12-07 03:00 只算窗口内那 180 分钟）也被正确计入
        assertEquals(5040, row.calendarMinutes());
        assertEquals(5040, row.offShiftMinutes());
        assertEquals(10080, row.calendarMinutes() + row.offShiftMinutes());
        assertEquals("EQUIPMENT", row.calendarSource());
    }

    @Test
    @DisplayName("设备绑的日历优先于默认日历：同一窗口两台设备算出两个日历时间")
    void equipmentCalendarOverridesDefault() {
        insertCalendar(CAL_DEF, "CAL-DEF", true, "1111100", "08:00", 240, "ENABLED");
        insertCalendar(CAL_3S, "CAL-3S", false, "1111111", "08:00", 480, "ENABLED");
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S);
        insertEquipment(EQ2, "EQ-DEF", null);
        insertSpan(EQ, "IDLE", null, MON_START, WEEK_TO.plusDays(1).atStartOfDay());
        insertSpan(EQ2, "IDLE", null, MON_START, WEEK_TO.plusDays(1).atStartOfDay());

        EquipmentOeeResult r = reportService.equipmentOee(WEEK_FROM, WEEK_TO, null);
        assertEquals(5040, row(r, EQ).calendarMinutes());   // 三班 × 7 天
        assertEquals("EQUIPMENT", row(r, EQ).calendarSource());
        assertEquals(1200, row(r, EQ2).calendarMinutes());  // 单班 240 × 5 个工作日
        assertEquals("DEFAULT", row(r, EQ2).calendarSource());
    }

    @Test
    @DisplayName("不绑日历走默认日历：240 × 5 个工作日，来源标记 DEFAULT")
    void unboundEquipmentUsesDefault() {
        insertCalendar(CAL_DEF, "CAL-DEF", true, "1111100", "08:00", 240, "ENABLED");
        insertEquipment(EQ, "EQ-DEF", null);
        insertSpan(EQ, "IDLE", null, MON_START, WEEK_TO.plusDays(1).atStartOfDay());

        EquipmentOeeRow row = row(reportService.equipmentOee(WEEK_FROM, WEEK_TO, EQ), EQ);
        assertEquals(1200, row.calendarMinutes()); // 每天 240 × 5 个工作日，周末不排
        assertEquals(10080 - 1200, row.offShiftMinutes());
        assertEquals("DEFAULT", row.calendarSource());
    }

    @Test
    @DisplayName("默认日历被停用且设备没绑：退到内置兜底单班（480 × 5），不是 0")
    void allCalendarsDisabledFallsBack() {
        insertCalendar(CAL_DEF, "CAL-DEF", true, "1111100", "08:00", 240, "DISABLED");
        insertEquipment(EQ, "EQ-DEF", null);
        insertSpan(EQ, "IDLE", null, MON_START, WEEK_TO.plusDays(1).atStartOfDay());

        EquipmentOeeRow row = row(reportService.equipmentOee(WEEK_FROM, WEEK_TO, EQ), EQ);
        assertEquals(2400, row.calendarMinutes()); // 兜底 480 × 5
        assertEquals("FALLBACK", row.calendarSource());
    }

    @Test
    @DisplayName("计划停机落在非班次时间：不扣分母")
    void plannedStopOnlyInsideShift() {
        insertCalendar(CAL_3S, "CAL-3S", false, "1111111", "08:00", 480, "ENABLED");
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S);
        // 22:00–23:00 在 PM 之后、NIGHT 之前（班次缝里）
        insertSpan(EQ, "DOWN", "PM", WEEK_FROM.atTime(22, 0), WEEK_FROM.atTime(23, 0));

        EquipmentOeeRow row = row(reportService.equipmentOee(WEEK_FROM, WEEK_FROM, EQ), EQ);
        assertEquals(720, row.calendarMinutes());
        assertEquals(0, row.plannedStopMinutes());
        assertEquals(720, row.plannedProductionMinutes());
        assertEquals(1, row.downCount()); // 停机事件仍计数
    }

    @Test
    @DisplayName("两台设备不同日历：汇总日历是各自之和，不是窗口 × 台数")
    void multiEquipmentCalendarSummed() {
        insertCalendar(CAL_3S, "CAL-3S", false, "1111111", "08:00", 480, "ENABLED");
        insertCalendar(CAL_DEF, "CAL-DEF", true, "1111100", "08:00", 240, "ENABLED");
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S);
        insertEquipment(EQ2, "EQ-DEF", CAL_DEF);
        insertSpan(EQ, "IDLE", null, MON_START, MON_START.plusDays(1));
        insertSpan(EQ2, "IDLE", null, MON_START, MON_START.plusDays(1));

        EquipmentOeeResult r = reportService.equipmentOee(WEEK_FROM, WEEK_FROM, null);
        assertEquals(720, row(r, EQ).calendarMinutes());
        assertEquals(240, row(r, EQ2).calendarMinutes());
        assertEquals(960, r.summary().calendarMinutes());   // 不是 1440 × 2
        assertEquals(2880 - 960, r.summary().offShiftMinutes());
    }

    @Test
    @DisplayName("TEEP = OEE × 装载率，装载率 = 计划生产 / 窗口")
    void teepEqualsOeeTimesLoading() {
        insertCalendar(CAL_3S, "CAL-3S", false, "1111111", "08:00", 480, "ENABLED");
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S);
        insertSpan(EQ, "RUNNING", null, WEEK_FROM.atTime(8, 0), WEEK_FROM.atTime(12, 0));
        insertOutput(EQ, "10", "0", "20", WEEK_FROM.atTime(11, 0));

        EquipmentOeeRow row = row(reportService.equipmentOee(WEEK_FROM, WEEK_FROM, EQ), EQ);
        assertNotNull(row.oee());
        assertNotNull(row.loading());
        assertNotNull(row.teep());
        assertEquals(0.5, row.loading());                       // 720 / 1440
        assertEquals(row.oee() * row.loading(), row.teep(), 0.0001);
        // 没有产出/标准工时缺失时不能让 TEEP 凭空出现，这里三者都有值说明链路通了
        assertEquals(0.3333, row.availability());               // 240 / 720
    }

    @Test
    @DisplayName("班次外运行单列，不把可用性拉高")
    void offShiftRunDoesNotInflateAvailability() {
        insertCalendar(CAL_3S, "CAL-3S", false, "1111111", "08:00", 480, "ENABLED");
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S);
        insertSpan(EQ, "RUNNING", null, WEEK_FROM.atTime(8, 0), WEEK_FROM.atTime(12, 0));
        insertSpan(EQ, "RUNNING", null, WEEK_FROM.atTime(20, 0), WEEK_FROM.atTime(22, 0));

        EquipmentOeeRow row = row(reportService.equipmentOee(WEEK_FROM, WEEK_FROM, EQ), EQ);
        assertEquals(240, row.runMinutes());       // 只算班次内
        assertEquals(120, row.offShiftRunMinutes());
        assertEquals(0.3333, row.availability());  // 240/720，不是 360/720
    }

    @Test
    @DisplayName("汇总时间利用率分母是设备小时：两台各满班跑 → 0.5，不是 1.0")
    void summaryUtilizationUsesEquipmentHours() {
        insertCalendar(CAL_3S, "CAL-3S", false, "1111111", "08:00", 480, "ENABLED");
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S);
        insertEquipment(EQ2, "EQ-3S-B", CAL_3S);
        insertSpan(EQ, "RUNNING", null, MON_START, MON_START.plusDays(1));
        insertSpan(EQ2, "RUNNING", null, MON_START, MON_START.plusDays(1));

        EquipmentOeeResult r = reportService.equipmentOee(WEEK_FROM, WEEK_FROM, null);
        EquipmentOeeRow summary = r.summary();
        assertEquals(1440, summary.runMinutes());  // 每台班次内 720，两台合计 1440
        assertEquals(0.5, summary.utilization());  // 1440 / (1440 × 2)，单窗口口径会算成 1.0
        assertEquals(2, r.rows().size());
    }

    // ---------------------------------------------------------------- 产出造数（只给 TEEP 用例用）

    private void insertOutput(Long equipmentId, String good, String scrap, String stdMinutes,
                              LocalDateTime reportedAt) {
        Long routingId = 9_950_900L + (++seq % 50);
        Long opId = 9_951_000L + (seq % 50);
        Long taskId = 9_952_000L + (seq % 50);
        jdbc.update("INSERT INTO base_routing (id, tenant_id, code, name, status, version, deleted) "
                + "VALUES (?, ?, ?, ?, 'ENABLED', 0, FALSE)", routingId, TENANT, "RT-" + routingId, "测试路线");
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "std_minutes, status, version, deleted) "
                        + "VALUES (?, ?, ?, ?, 1, ?, ?, ?, 'ENABLED', 0, FALSE)",
                opId, TENANT, "OP-" + opId, routingId, "OP1", "测试工序", new java.math.BigDecimal(stdMinutes));
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, doc_no, work_order_id, operation_id, seq, "
                        + "equipment_id, plan_qty, status, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, 1, ?, 100, 'COMPLETED', 0, FALSE)",
                taskId, TENANT, "TASK-" + taskId, 9_959_999L, opId, equipmentId);
        jdbc.update("INSERT INTO wo_work_report (id, tenant_id, doc_no, operation_task_id, qualified_qty, "
                        + "scrap_qty, reported_at, status, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, 'CONFIRMED', 0, FALSE)",
                ++seq, TENANT, "WR-" + seq, taskId, new java.math.BigDecimal(good),
                new java.math.BigDecimal(scrap), reportedAt);
    }
}
