package com.yichen.mes;

import com.yichen.mes.base.dto.CalendarPreview;
import com.yichen.mes.base.dto.ExceptionRequest;
import com.yichen.mes.base.dto.ExceptionView;
import com.yichen.mes.base.dto.ShiftRequest;
import com.yichen.mes.base.dto.ShiftView;
import com.yichen.mes.base.entity.Calendar;
import com.yichen.mes.base.entity.Station;
import com.yichen.mes.base.service.CalendarService;
import com.yichen.mes.base.service.StationService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.dto.ApsPlanRequest;
import com.yichen.mes.execution.dto.ApsPlanView;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.ApsScheduleService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.framework.config.TenantContext;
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
 * M36-A 班次与日期例外（集成，真实 PostgreSQL）。
 *
 * <p>四条不变量：班次保存是整表替换（不会残留旧行）、重叠与超长在写入前就拒、
 * 例外按日期 upsert（改回 OFF 必须清掉覆盖字段）、删日历级联清子表。
 *
 * <p>最后一个用例验证「排程真的按多班次日历走」——这是整段的验收面：配了班次却只影响预览、
 * 不影响排程，等于没做。
 */
class CalendarShiftTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;
    private static final Long CAL = 9_960_001L;
    private static final Long CAL2 = 9_960_002L;
    private static final Long MAT = 9_960_010L;
    private static final Long RT = 9_960_011L;
    private static final Long OP = 9_960_012L;
    private static final Long STATION = 9_960_020L;

    /** 2026-12-21 周一 08:00 */
    private static final LocalDateTime ANCHOR = LocalDateTime.of(2026, 12, 21, 8, 0);

    @Autowired
    private CalendarService calendarService;
    @Autowired
    private ApsScheduleService apsService;
    @Autowired
    private WorkOrderService workOrderService;
    @Autowired
    private StationService stationService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        insertCalendar(CAL, "CAL-2S", "两班制", false);
        insertCalendar(CAL2, "CAL-2S-B", "两班制-B", true);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private void insertCalendar(Long id, String code, String name, boolean isDefault) {
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, doc_no, code, name, work_days, day_start, "
                        + "day_minutes, is_default, status, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, '1111100', '08:00', 480, ?, 'ENABLED', 0, FALSE)",
                id, TENANT, code, code, name, isDefault);
    }

    private ShiftRequest shift(String code, String start, int minutes) {
        return new ShiftRequest(code, code, start, minutes, true, null, null);
    }

    // ---------------------------------------------------------------- 班次

    @Test
    @DisplayName("班次保存是整表替换：PUT 三条 → 库里三条，再 PUT 一条 → 只剩一条")
    void saveShiftsReplacesAll() {
        List<ShiftView> first = calendarService.saveShifts(CAL, List.of(
                shift("AM", "08:00", 240), shift("PM", "13:00", 240)));
        assertEquals(2, first.size());
        assertEquals("12:00", first.get(0).endTime());
        assertEquals("17:00", first.get(1).endTime());

        List<ShiftView> second = calendarService.saveShifts(CAL, List.of(shift("AM", "08:00", 480)));
        assertEquals(1, second.size());
        assertEquals(1, second.get(0).seq());
        assertEquals(1, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM base_calendar_shift WHERE calendar_id = ? AND deleted = FALSE",
                Integer.class, CAL));
    }

    @Test
    @DisplayName("班次重叠拒绝（10001），跨夜班与次日早班重叠也拒绝")
    void rejectOverlappingShifts() {
        BusinessException sameDay = assertThrows(BusinessException.class, () -> calendarService.saveShifts(CAL,
                List.of(shift("A", "08:00", 300), shift("B", "12:00", 240))));
        assertEquals(10001, sameDay.getCode());
        assertTrue(sameDay.getMessage().contains("重叠"));

        BusinessException crossNight = assertThrows(BusinessException.class, () -> calendarService.saveShifts(CAL,
                List.of(shift("NIGHT", "22:00", 480), shift("EARLY", "05:00", 120))));
        assertEquals(10001, crossNight.getCode());
    }

    @Test
    @DisplayName("单班超过 1440 分钟拒绝；23:00 起 240 分（跨夜到次日 03:00）允许")
    void rejectTooLongShift() {
        BusinessException tooLong = assertThrows(BusinessException.class,
                () -> calendarService.saveShifts(CAL, List.of(shift("LONG", "08:00", 1500))));
        assertEquals(10001, tooLong.getCode());

        List<ShiftView> saved = calendarService.saveShifts(CAL, List.of(shift("NIGHT", "23:00", 240)));
        assertEquals(1, saved.size());
        assertEquals("次日 03:00", saved.get(0).endTime());
    }

    // ---------------------------------------------------------------- 例外

    @Test
    @DisplayName("例外按日期 upsert：ON 改回 OFF 时覆盖字段必须被清空")
    void exceptionUpsertAndDelete() {
        LocalDate date = LocalDate.of(2026, 12, 26);
        calendarService.saveException(CAL, new ExceptionRequest(date, "ON", "13:00", 240, "周六半天"));
        calendarService.saveException(CAL, new ExceptionRequest(date, "OFF", null, null, "临时停产"));

        List<ExceptionView> rows = calendarService.exceptions(CAL, date, date);
        assertEquals(1, rows.size(), "同日期只允许一条例外");
        assertEquals("OFF", rows.get(0).type());
        assertNotNull(rows.get(0).id());
        assertNull(jdbc.queryForObject(
                "SELECT override_start_time FROM base_calendar_exception WHERE calendar_id = ?", String.class, CAL),
                "改回 OFF 时指定开始时刻必须清空");
        assertNull(jdbc.queryForObject(
                "SELECT work_minutes FROM base_calendar_exception WHERE calendar_id = ?", Integer.class, CAL),
                "改回 OFF 时覆盖工时必须清空");

        calendarService.removeException(CAL, date);
        assertTrue(calendarService.exceptions(CAL, date, date).isEmpty());
        // 幂等：再删一次不报错
        calendarService.removeException(CAL, date);
    }

    @Test
    @DisplayName("预览：14 天，停班日 working=false 且无区间，半日班只给一段")
    void previewReturnsIntervals() {
        calendarService.saveShifts(CAL, List.of(shift("AM", "08:00", 240), shift("PM", "13:00", 240)));
        calendarService.saveException(CAL, new ExceptionRequest(
                LocalDate.of(2026, 12, 23), "OFF", null, null, "停班"));
        calendarService.saveException(CAL, new ExceptionRequest(
                LocalDate.of(2026, 12, 26), "ON", "13:00", 240, "周六半天"));

        CalendarPreview preview = calendarService.preview(CAL, LocalDate.of(2026, 12, 21), 14);
        assertEquals(14, preview.days().size());
        assertEquals("CAL-2S", preview.calendarCode());

        CalendarPreview.Day monday = preview.days().get(0);
        assertEquals("2026-12-21", monday.date());
        assertTrue(monday.working());
        assertEquals(480, monday.minutes());
        assertEquals(2, monday.intervals().size());

        CalendarPreview.Day wednesday = preview.days().get(2);
        assertFalse(wednesday.working());
        assertTrue(wednesday.intervals().isEmpty());
        assertEquals("OFF", wednesday.exceptionType());

        CalendarPreview.Day saturday = preview.days().get(5);
        assertTrue(saturday.working());
        assertEquals(240, saturday.minutes());
        assertEquals(13, saturday.intervals().get(0).start().getHour());
        assertEquals(0, saturday.intervals().get(0).start().getMinute());

        CalendarPreview.Day sunday = preview.days().get(6);
        assertFalse(sunday.working());
    }

    @Test
    @DisplayName("删日历级联清班次与例外")
    void deleteCalendarCascades() {
        calendarService.saveShifts(CAL, List.of(shift("AM", "08:00", 240)));
        calendarService.saveException(CAL, new ExceptionRequest(
                LocalDate.of(2026, 12, 23), "OFF", null, null, null));

        calendarService.deleteCalendar(CAL);

        assertEquals(0, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM base_calendar_shift WHERE calendar_id = ? AND deleted = FALSE",
                Integer.class, CAL));
        assertEquals(0, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM base_calendar_exception WHERE calendar_id = ? AND deleted = FALSE",
                Integer.class, CAL));
        assertEquals(0, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM base_calendar WHERE id = ? AND deleted = FALSE", Integer.class, CAL));
    }

    // ---------------------------------------------------------------- 排程（验收面）

    @Test
    @DisplayName("排程按多班次日历走：600 分钟工序跳过午休、跨夜到次日 10:00")
    void apsSchedulingUsesTwoShifts() {
        calendarService.saveShifts(CAL2, List.of(shift("AM", "08:00", 240), shift("PM", "13:00", 240)));
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, version, deleted) "
                + "VALUES (?, ?, ?, 'CAL-P', '日历试制件', '台', 0, FALSE)", MAT, TENANT, MAT);
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, ?, 'RT-CAL', 'RT-CAL', '日历路线', '1.0', ?, 'ACTIVE', 0, FALSE)",
                RT, TENANT, MAT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, ?, 'OP-CAL-10', ?, 10, 'OP10', '整序加工', 'CNC', 60, 'ENABLED', 0, FALSE)",
                OP, TENANT, RT);
        jdbc.update("INSERT INTO base_station (id, tenant_id, doc_no, line_id, code, name, station_type, "
                        + "status, calendar_id, version, deleted) "
                        + "VALUES (?, ?, 'ST-CAL', 1, 'ST-CAL', '两班工位', 'CNC', 'IDLE', ?, 0, FALSE)",
                STATION, TENANT, CAL2);

        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(MAT);
        order.setRoutingId(RT);
        order.setPlanQty(BigDecimal.TEN);   // 10 件 × 60 分钟 = 600 分钟
        order.setPriority(5);
        order.setDueTime(LocalDateTime.of(2026, 12, 31, 17, 0));
        WorkOrder saved = workOrderService.create(order);

        ApsPlanRequest request = new ApsPlanRequest();
        request.setWorkOrderIds(List.of(saved.getId()));
        request.setAnchorTime(ANCHOR);
        ApsPlanView view = apsService.preview(request);

        assertEquals(1, view.getItems().size());
        assertEquals(ANCHOR, view.getItems().get(0).getPlanStartTime());
        // 周一 08:00-12:00(240) + 13:00-17:00(240) + 周二 08:00-10:00(120) = 600
        assertEquals(LocalDateTime.of(2026, 12, 22, 10, 0), view.getItems().get(0).getPlanEndTime());
    }

    @Test
    @DisplayName("工位解绑日历：PUT 传 null 必须真的清空（updateById 会跳过 null）")
    void unbindStationCalendar() {
        jdbc.update("INSERT INTO base_production_line (id, tenant_id, doc_no, workshop_id, code, name, "
                        + "status, version, deleted) "
                        + "VALUES (9_960_030, 1, 'LN-CAL', 1, 'LN-CAL', '日历线', 'ENABLED', 0, FALSE)");
        jdbc.update("INSERT INTO base_station (id, tenant_id, doc_no, line_id, code, name, station_type, "
                        + "status, calendar_id, version, deleted) "
                        + "VALUES (?, 1, 'ST-UNBIND', 9_960_030, 'ST-UNBIND', '解绑工位', 'CNC', 'IDLE', ?, 0, FALSE)",
                STATION, CAL);

        Station bound = stationService.getById(STATION);
        assertEquals(CAL, bound.getCalendarId());

        bound.setCalendarId(null);
        stationService.updateStation(bound);

        Station after = stationService.getById(STATION);
        assertNull(after.getCalendarId(), "解绑后必须真的是 null，而不是留着旧日历");
    }

    @Test
    @DisplayName("解析链：工位没绑日历 → 默认日历；都没绑 → 内置兜底，source 要能看出来")
    void resolveChainReportsSource() {
        CalendarService.Resolved byDefault = calendarService.resolveForStation(9_999_999L);
        assertEquals("DEFAULT", byDefault.source());
        assertEquals("CAL-2S-B", byDefault.calendarCode());

        jdbc.update("UPDATE base_calendar SET status = 'DISABLED' WHERE id = ?", CAL2);
        CalendarService.Resolved fallback = calendarService.resolveForStation(9_999_999L);
        assertEquals("FALLBACK", fallback.source());
        assertNull(fallback.spec());
    }
}
