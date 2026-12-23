package com.yichen.mes;

import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.report.dto.EquipmentLossResult;
import com.yichen.mes.report.service.ReportService;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * M36-B 设备损失瀑布的班次口径（集成，真实 PostgreSQL）。
 *
 * <p>与 {@link EquipmentOeeShiftTest} 同一批区间、同一套日历解析链，验收点是「瀑布的每一层都按班次算」：
 * 窗口 → 非班次 → 日历 → 计划停机 → 可用 → 损失 → 运行。分母错一层，整条瀑布都塌。
 */
class EquipmentLossShiftTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;
    private static final Long CAL_3S = 9_960_001L;
    private static final Long CAL_DEF = 9_960_002L;
    private static final Long EQ = 9_960_010L;
    private static final Long EQ2 = 9_960_011L;

    private static final LocalDate WEEK_FROM = LocalDate.of(2026, 12, 7);   // 周一
    private static final LocalDate WEEK_TO = LocalDate.of(2026, 12, 13);    // 周日
    private static final LocalDateTime MON_START = WEEK_FROM.atStartOfDay();

    @Autowired
    private ReportService reportService;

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
                                String dayStart, int dayMinutes) {
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, doc_no, code, name, work_days, day_start, "
                        + "day_minutes, is_default, status, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'ENABLED', 0, FALSE)",
                id, TENANT, code, code, code, workDays, dayStart, dayMinutes, isDefault);
    }

    private void insertShift(Long calendarId, String code, int seqNo, String start, int minutes) {
        jdbc.update("INSERT INTO base_calendar_shift (id, tenant_id, doc_no, calendar_id, seq, code, name, "
                        + "start_time, minutes, enabled, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, TRUE, 0, FALSE)",
                ++seq, TENANT, code, calendarId, seqNo, code, code, start, minutes);
    }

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

    private long step(EquipmentLossResult r, String key) {
        return r.waterfall().stream()
                .filter(s -> key.equals(s.key()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("瀑布没有 " + key + " 行"))
                .minutes();
    }

    // ---------------------------------------------------------------- 用例（15~18）

    @Test
    @DisplayName("班次外的运行不进瀑布：24 小时开动，日历时间仍只有 720")
    void lossCalendarClipsSpans() {
        insertCalendar(CAL_3S, "CAL-3S", false, "1111111", "08:00", 480);
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S);
        insertSpan(EQ, "RUNNING", null, MON_START, MON_START.plusDays(1));

        EquipmentLossResult r = reportService.equipmentLoss(WEEK_FROM, WEEK_FROM, EQ, 0);
        assertEquals(1440, step(r, "WINDOW"));
        assertEquals(720, step(r, "OFF_SHIFT"));
        assertEquals(720, step(r, "CALENDAR"));
        assertEquals(720, step(r, "RUN"));      // 只算班次内
        assertEquals(0, step(r, "MISSING"));    // 班次内被运行填满
        assertEquals(720, r.summary().offShiftMinutes());
    }

    @Test
    @DisplayName("计划停机进 PLANNED 不进 DOWN：可用时间 = 日历 − 计划停机")
    void lossPlannedStopSeparated() {
        insertCalendar(CAL_3S, "CAL-3S", false, "1111111", "08:00", 480);
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S);
        insertSpan(EQ, "RUNNING", null, WEEK_FROM.atTime(8, 0), WEEK_FROM.atTime(12, 0));   // AM 满跑
        insertSpan(EQ, "DOWN", "PM", WEEK_FROM.atTime(13, 0), WEEK_FROM.atTime(14, 0));      // 计划保养 60
        insertSpan(EQ, "DOWN", "EQUIP_FAULT", WEEK_FROM.atTime(14, 0), WEEK_FROM.atTime(14, 30)); // 故障 30

        EquipmentLossResult r = reportService.equipmentLoss(WEEK_FROM, WEEK_FROM, EQ, 0);
        assertEquals(720, step(r, "CALENDAR"));
        assertEquals(60, step(r, "PLANNED"));
        assertEquals(660, step(r, "AVAILABLE"));
        assertEquals(30, step(r, "DOWN"));      // 90 的总停机里只有 30 是真损失
        assertEquals(240, step(r, "RUN"));
        assertEquals(0, step(r, "IDLE"));
        assertEquals(390, step(r, "MISSING"));  // 660 − 30 − 240
        assertEquals(90, r.summary().downMinutes());
        assertEquals(60, r.summary().plannedStopMinutes());
        // 恒等式：可用 = 损失 + 闲置 + 缺口 + 运行
        assertEquals(step(r, "AVAILABLE"),
                step(r, "DOWN") + step(r, "IDLE") + step(r, "MISSING") + step(r, "RUN"));
    }

    @Test
    @DisplayName("瀑布第一行是窗口总数，不是从某个扣减项开始")
    void lossWindowFirstRow() {
        insertCalendar(CAL_3S, "CAL-3S", false, "1111111", "08:00", 480);
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S);
        insertSpan(EQ, "IDLE", null, MON_START, WEEK_TO.plusDays(1).atStartOfDay());

        EquipmentLossResult r = reportService.equipmentLoss(WEEK_FROM, WEEK_TO, EQ, 0);
        EquipmentLossResult.Step first = r.waterfall().get(0);
        assertEquals("WINDOW", first.key());
        assertEquals(0, first.level());
        assertEquals(10080, first.minutes());      // 7 × 1440
        assertEquals(5040, step(r, "CALENDAR"));
        assertEquals(5040, step(r, "OFF_SHIFT"));
        // 两条恒等式
        assertEquals(step(r, "WINDOW"), step(r, "OFF_SHIFT") + step(r, "CALENDAR"));
        assertEquals(step(r, "CALENDAR"), step(r, "PLANNED") + step(r, "DOWN")
                + step(r, "IDLE") + step(r, "MISSING") + step(r, "RUN"));
        assertEquals(17, r.waterfall().size());
    }

    @Test
    @DisplayName("汇总的窗口按设备数放大：两台不同日历 → 日历是各自之和")
    void lossSummaryAggregates() {
        insertCalendar(CAL_3S, "CAL-3S", false, "1111111", "08:00", 480);
        insertCalendar(CAL_DEF, "CAL-DEF", true, "1111100", "08:00", 240);
        shifts3(CAL_3S);
        insertEquipment(EQ, "EQ-3S", CAL_3S);
        insertEquipment(EQ2, "EQ-DEF", CAL_DEF);
        insertSpan(EQ, "IDLE", null, MON_START, MON_START.plusDays(1));
        insertSpan(EQ2, "IDLE", null, MON_START, MON_START.plusDays(1));

        EquipmentLossResult r = reportService.equipmentLoss(WEEK_FROM, WEEK_FROM, null, 0);
        assertEquals(2, r.equipmentCount());
        assertEquals(2880, r.summary().windowMinutes());   // 1440 × 2 台
        assertEquals(960, r.summary().calendarMinutes());  // 720 + 240，不是 1440
        assertEquals(1920, r.summary().offShiftMinutes());
        assertEquals(960, step(r, "CALENDAR"));
    }
}
