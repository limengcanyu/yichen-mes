package com.yichen.mes;

import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.service.CalendarService;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.framework.config.TenantContext;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M37 设备目标值（集成，真实 PostgreSQL）：保存 / 清空 / 范围校验 /「改目标回看历史」。
 *
 * <p>最后一条是本设计的显式取舍（D2）：目标是「当前设置」，改了目标，历史点的达标判定跟着变。
 * 不写这条测试的话，将来有人加「目标快照」会以为自己在修 bug。
 */
class EquipmentTargetTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;
    private static final Long CAL_3S = 9_963_001L;

    @Autowired
    private EquipmentService equipmentService;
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

    private Equipment newEquipment(String code) {
        Equipment e = new Equipment();
        e.setDocNo(code);
        e.setCode(code);
        e.setName(code + " 目标测试");
        e.setStatus("RUNNING");
        return equipmentService.createEquipment(e);
    }

    @Test
    @DisplayName("目标保存与清空：置空后读回 null（updateById 跳 null 的坑）")
    void targetSavedAndCleared() {
        Equipment e = newEquipment("EQ-T1");

        // 页面是整行提交：先读回整行再改，只改两个目标列
        Equipment set = equipmentService.getById(e.getId());
        set.setOeeTarget(new BigDecimal("85"));
        set.setAvailabilityTarget(new BigDecimal("90"));
        equipmentService.updateEquipment(set);
        Equipment got = equipmentService.getById(e.getId());
        assertNotNull(got.getOeeTarget());
        assertEquals(0, got.getOeeTarget().compareTo(new BigDecimal("85")));
        assertEquals(0, got.getAvailabilityTarget().compareTo(new BigDecimal("90")));

        Equipment clear = equipmentService.getById(e.getId());
        clear.setOeeTarget(null);
        clear.setAvailabilityTarget(null);
        equipmentService.updateEquipment(clear);
        Equipment after = equipmentService.getById(e.getId());
        assertNull(after.getOeeTarget());
        assertNull(after.getAvailabilityTarget());
    }

    @Test
    @DisplayName("目标超出 0~100 直接拒绝（110 / 0 两种越界）")
    void targetOutOfRangeRejected() {
        Equipment e = newEquipment("EQ-T2");
        Equipment over = equipmentService.getById(e.getId());
        over.setOeeTarget(new BigDecimal("110"));
        BusinessException high = assertThrows(BusinessException.class,
                () -> equipmentService.updateEquipment(over));
        assertTrue(high.getMessage().contains("OEE"), high.getMessage());

        Equipment zero = equipmentService.getById(e.getId());
        zero.setAvailabilityTarget(BigDecimal.ZERO);
        BusinessException low = assertThrows(BusinessException.class,
                () -> equipmentService.updateEquipment(zero));
        assertTrue(low.getMessage().contains("可用性"), low.getMessage());
    }

    @Test
    @DisplayName("改目标后回看历史：同一天 50% 的 OEE，目标 40 达标、目标 60 不达标")
    void pointMetTargetReflectsCurrentTarget() {
        LocalDate day = LocalDate.of(2026, 12, 8);
        LocalDateTime dayStart = day.atStartOfDay();
        Long equipmentId = 9_963_010L;
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, doc_no, code, name, work_days, day_start, "
                        + "day_minutes, is_default, status, version, deleted) "
                        + "VALUES (?, ?, 'CAL-T', 'CAL-T', 'CAL-T', '1111111', '08:00', 480, FALSE, 'ENABLED', 0, FALSE)",
                CAL_3S, TENANT);
        jdbc.update("INSERT INTO base_calendar_shift (id, tenant_id, doc_no, calendar_id, seq, code, name, "
                        + "start_time, minutes, enabled, version, deleted) "
                        + "VALUES (?, ?, 'S1', ?, 1, 'AM', 'AM', '08:00', 240, TRUE, 0, FALSE)",
                ++seq, TENANT, CAL_3S);
        jdbc.update("INSERT INTO base_calendar_shift (id, tenant_id, doc_no, calendar_id, seq, code, name, "
                        + "start_time, minutes, enabled, version, deleted) "
                        + "VALUES (?, ?, 'S2', ?, 2, 'PM', 'PM', '13:00', 240, TRUE, 0, FALSE)",
                ++seq, TENANT, CAL_3S);
        jdbc.update("INSERT INTO base_calendar_shift (id, tenant_id, doc_no, calendar_id, seq, code, name, "
                        + "start_time, minutes, enabled, version, deleted) "
                        + "VALUES (?, ?, 'S3', ?, 3, 'NIGHT', 'NIGHT', '23:00', 240, TRUE, 0, FALSE)",
                ++seq, TENANT, CAL_3S);
        jdbc.update("INSERT INTO base_equipment (id, tenant_id, doc_no, code, name, calendar_id, status, "
                        + "version, deleted) VALUES (?, ?, 'EQ-T3', 'EQ-T3', 'EQ-T3', ?, 'RUNNING', 0, FALSE)",
                equipmentId, TENANT, CAL_3S);
        jdbc.update("INSERT INTO dev_state_span (id, tenant_id, doc_no, equipment_id, state, start_time, "
                        + "end_time, source, version, deleted) VALUES (?, ?, 'SP-T', ?, 'RUNNING', ?, ?, 'SIGNAL', 0, FALSE)",
                ++seq, TENANT, equipmentId, dayStart, dayStart.plusDays(1));
        // 36 件 × 10 分钟 = 理想 360 → P=0.5，A=1，Q=1 → OEE 0.5（50%）
        jdbc.update("INSERT INTO base_routing (id, tenant_id, code, name, status, version, deleted) "
                + "VALUES (9_963_100, ?, 'RT-T', 'RT-T', 'ENABLED', 0, FALSE)", TENANT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "std_minutes, status, version, deleted) "
                        + "VALUES (9_963_200, ?, 'OP-T', 9_963_100, 1, 'OP1', 'OP1', 10, 'ENABLED', 0, FALSE)", TENANT);
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, doc_no, work_order_id, operation_id, seq, "
                        + "equipment_id, plan_qty, status, version, deleted) "
                        + "VALUES (9_963_300, ?, 'TASK-T', 9_969_999, 9_963_200, 1, ?, 100, 'COMPLETED', 0, FALSE)",
                TENANT, equipmentId);
        jdbc.update("INSERT INTO wo_work_report (id, tenant_id, doc_no, operation_task_id, qualified_qty, "
                        + "scrap_qty, reported_at, status, version, deleted) "
                        + "VALUES (?, ?, 'WR-T', 9_963_300, 36, 0, ?, 'CONFIRMED', 0, FALSE)",
                ++seq, TENANT, day.atTime(11, 0));

        // 前置：日历与三条班次必须真的进库，否则后面分不清是「造数没进」还是「specs 没取到」
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM base_calendar WHERE id = ?", Integer.class, CAL_3S).intValue());
        assertEquals(3, jdbc.queryForObject(
                "SELECT count(*) FROM base_calendar_shift WHERE calendar_id = ? AND enabled = TRUE",
                Integer.class, CAL_3S).intValue());
        assertEquals(CAL_3S, jdbc.queryForObject(
                "SELECT calendar_id FROM base_equipment WHERE id = ?", Long.class, equipmentId));

        // 整行提交（只改目标列）：裸实体只带 id + target 会把 calendar_id 一起清空，
        // 因为 updateEquipment 对三个可空列是「传 null 即清空」（坑 16 的语义取舍）
        Equipment lowTarget = equipmentService.getById(equipmentId);
        lowTarget.setOeeTarget(new BigDecimal("40"));
        equipmentService.updateEquipment(lowTarget);
        assertEquals(CAL_3S, jdbc.queryForObject(
                "SELECT calendar_id FROM base_equipment WHERE id = ?", Long.class, equipmentId),
                "整行提交不应丢日历绑定");

        EquipmentOeeTrendResult met = reportService.equipmentOeeTrend(day, day, equipmentId);
        assertEquals("EQUIPMENT", met.calendarSource());
        assertEquals(720, met.points().get(0).calendarMinutes(), "三班制单日应是 720 分钟（calendar_id 要生效）");
        assertEquals(0.5d, met.points().get(0).oee(), 0.0001);
        assertTrue(met.points().get(0).metTarget());
        assertEquals(1, met.summary().targetDays());

        Equipment highTarget = equipmentService.getById(equipmentId);
        highTarget.setOeeTarget(new BigDecimal("60"));
        equipmentService.updateEquipment(highTarget);
        EquipmentOeeTrendResult miss = reportService.equipmentOeeTrend(day, day, equipmentId);
        assertFalse(miss.points().get(0).metTarget());
        assertEquals(0, miss.summary().targetDays());
    }
}
