package com.yichen.mes;

import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.entity.MaintPlan;
import com.yichen.mes.base.entity.MaintTask;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.base.service.MaintPlanService;
import com.yichen.mes.base.service.MaintTaskService;
import com.yichen.mes.common.BusinessException;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M38 设备保养任务（集成，真实 PostgreSQL 18）：生成/幂等/开工置保养态/完成还原/取消边界/与 OEE 的联动。
 *
 * <p>最有价值的是 {@code maintenanceCountsAsPlannedStop}：它把「保养不是损失」这条口径钉死——
 * 开工写下 MAINTENANCE 区间之后，OEE 里它必须落进计划停机（从可用时间里扣），而不是闲置或停机损失。
 */
class MaintTaskTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;
    private static final Long CAL_FULL_DAY = 9_964_001L;

    @Autowired
    private EquipmentService equipmentService;
    @Autowired
    private MaintPlanService planService;
    @Autowired
    private MaintTaskService taskService;
    @Autowired
    private ReportService reportService;

    private final LocalDate today = LocalDate.now();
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
        e.setName(code + " 保养测试");
        e.setStatus("RUNNING");
        return equipmentService.createEquipment(e);
    }

    private MaintPlan newPlan(Equipment eq, String name, int cycleDays, LocalDate lastDoneDate) {
        MaintPlan p = new MaintPlan();
        p.setEquipmentId(eq.getId());
        p.setName(name);
        p.setCycleDays(cycleDays);
        p.setAdvanceDays(7);
        p.setStartDate(today.minusDays(cycleDays + 10L));
        p.setLastDoneDate(lastDoneDate);
        return planService.createPlan(p);
    }

    private String equipmentStatus(Long equipmentId) {
        return equipmentService.getById(equipmentId).getStatus();
    }

    private Map<String, Object> latestSpan(Long equipmentId) {
        return jdbc.queryForMap("SELECT state, source, reason_code, start_time, end_time FROM dev_state_span "
                + "WHERE equipment_id = ? ORDER BY start_time DESC, id DESC LIMIT 1", equipmentId);
    }

    @Test
    @DisplayName("从计划生成任务：到期日与计划名快照进任务，单号 MT 开头")
    void generateSnapshotsDueDate() {
        Equipment eq = newEquipment("EQ-MT1");
        // 31 天前做过、周期 30 天 → 已超期 1 天，本次要补的就是「昨天那一次」
        MaintPlan plan = newPlan(eq, "空压机-换油", 30, today.minusDays(31));

        MaintTask task = taskService.generateFromPlan(plan.getId());

        assertNotNull(task.getId());
        assertTrue(task.getDocNo().startsWith("MT"), "单号前缀应为 MT：" + task.getDocNo());
        assertEquals("OPEN", task.getStatus());
        assertEquals("PREVENTIVE", task.getTaskType());
        assertEquals(plan.getId(), task.getPlanId());
        assertEquals("空压机-换油", task.getPlanName());
        assertEquals(today.minusDays(1), task.getDueDate(), "到期日 = 上次完成 + 30 天");
        assertEquals(today, task.getPlanDate());
        assertNull(task.getPrevState());
        assertEquals("EQ-MT1", task.getEquipmentCode(), "列表展示字段要回填");
        assertEquals("EQ-MT1 保养测试", task.getEquipmentName());
        assertFalse(Boolean.TRUE.equals(task.getReused()));
    }

    @Test
    @DisplayName("同一计划同一次到期只生成一张：第二次返回既有那张并标 reused")
    void generateTwiceReturnsSameTask() {
        Equipment eq = newEquipment("EQ-MT2");
        MaintPlan plan = newPlan(eq, "空压机-换油", 30, today.minusDays(31));

        MaintTask first = taskService.generateFromPlan(plan.getId());
        MaintTask second = taskService.generateFromPlan(plan.getId());

        assertEquals(first.getId(), second.getId(), "不能建出第二张在途任务");
        assertTrue(second.getReused());
        assertEquals(1, taskService.count());
    }

    @Test
    @DisplayName("开工：设备置 MAINTENANCE，并落一条 source=MAINT / reason=PM 的开区间")
    void startSetsEquipmentMaintenance() {
        Equipment eq = newEquipment("EQ-MT3");
        MaintPlan plan = newPlan(eq, "空压机-换油", 30, today.minusDays(31));
        MaintTask task = taskService.generateFromPlan(plan.getId());

        taskService.start(task.getId());

        MaintTask started = taskService.getById(task.getId());
        assertEquals("IN_PROGRESS", started.getStatus());
        assertNotNull(started.getStartedAt());
        assertEquals("RUNNING", started.getPrevState(), "开工前状态要快照下来");

        assertEquals("MAINTENANCE", equipmentStatus(eq.getId()), "设备台账要显示保养中");

        Map<String, Object> span = latestSpan(eq.getId());
        assertEquals("MAINTENANCE", span.get("state"));
        assertEquals("MAINT", span.get("source"));
        assertEquals("PM", span.get("reason_code"), "原因码必须是 PM，否则损失页归不了类");
        assertNull(span.get("end_time"), "开工是开区间");
    }

    @Test
    @DisplayName("完成：设备回开工前状态、区间闭合、计划最近完成日推到今天")
    void finishRestoresPrevStateAndWritesBackPlan() {
        Equipment eq = newEquipment("EQ-MT4");
        MaintPlan plan = newPlan(eq, "空压机-换油", 30, today.minusDays(31));
        MaintTask task = taskService.generateFromPlan(plan.getId());
        taskService.start(task.getId());

        taskService.finish(task.getId(), "更换液压油并清理滤芯");

        MaintTask done = taskService.getById(task.getId());
        assertEquals("DONE", done.getStatus());
        assertNotNull(done.getFinishedAt());
        assertEquals("更换液压油并清理滤芯", done.getResult());

        assertEquals("RUNNING", equipmentStatus(eq.getId()), "完成后应还原开工前状态");
        Map<String, Object> span = latestSpan(eq.getId());
        assertEquals("RUNNING", span.get("state"));
        assertNull(span.get("end_time"));

        Map<String, Object> closed = jdbc.queryForMap("SELECT end_time FROM dev_state_span "
                + "WHERE equipment_id = ? AND state = 'MAINTENANCE' ORDER BY start_time DESC LIMIT 1", eq.getId());
        assertNotNull(closed.get("end_time"), "保养区间要闭合");

        assertEquals(today, planService.getById(plan.getId()).getLastDoneDate(), "完成日要回写到计划");
    }

    @Test
    @DisplayName("保养期间设备被改成 DOWN：完成时不覆盖，区间也不强行闭合")
    void finishDoesNotOverrideManualChange() {
        Equipment eq = newEquipment("EQ-MT5");
        MaintPlan plan = newPlan(eq, "空压机-换油", 30, today.minusDays(31));
        MaintTask task = taskService.generateFromPlan(plan.getId());
        taskService.start(task.getId());

        // 保养中有人把设备标成故障
        jdbc.update("UPDATE base_equipment SET status = 'DOWN' WHERE id = ?", eq.getId());

        taskService.finish(task.getId(), "保养中发现异常，已转维修");

        assertEquals("DOWN", equipmentStatus(eq.getId()), "不掩盖别人的状态改动");
        Map<String, Object> span = latestSpan(eq.getId());
        assertEquals("MAINTENANCE", span.get("state"));
        assertNull(span.get("end_time"), "没还原就没闭合，留给下一次状态上报收口");
    }

    @Test
    @DisplayName("完成必须写说明：空/纯空白都拦住")
    void finishRequiresResult() {
        Equipment eq = newEquipment("EQ-MT6");
        MaintPlan plan = newPlan(eq, "空压机-换油", 30, today.minusDays(31));
        MaintTask task = taskService.generateFromPlan(plan.getId());
        taskService.start(task.getId());

        BusinessException blank = assertThrows(BusinessException.class, () -> taskService.finish(task.getId(), "   "));
        assertEquals(10001, blank.getCode());
        assertThrows(BusinessException.class, () -> taskService.finish(task.getId(), null));
        assertEquals("IN_PROGRESS", taskService.getById(task.getId()).getStatus());
    }

    @Test
    @DisplayName("取消只对 OPEN 生效：进行中的任务要中止请走「完成」")
    void cancelOnlyOpen() {
        Equipment eq = newEquipment("EQ-MT7");
        MaintPlan plan = newPlan(eq, "空压机-换油", 30, today.minusDays(31));

        MaintTask a = taskService.generateFromPlan(plan.getId());
        taskService.cancel(a.getId());
        assertEquals("CANCELED", taskService.getById(a.getId()).getStatus());
        assertEquals("RUNNING", equipmentStatus(eq.getId()), "取消未开工的任务不动设备");

        MaintTask b = taskService.generateFromPlan(plan.getId());   // 取消后可以再生成
        taskService.start(b.getId());
        BusinessException ex = assertThrows(BusinessException.class, () -> taskService.cancel(b.getId()));
        assertEquals(30003, ex.getCode());
        assertTrue(ex.getMessage().contains("完成"), "提示要告诉用户正确出路：" + ex.getMessage());
    }

    @Test
    @DisplayName("取消后再生成同一次到期：允许新建（唯一索引只挡在途）")
    void cancelThenRegenerateAllowed() {
        Equipment eq = newEquipment("EQ-MT8");
        MaintPlan plan = newPlan(eq, "空压机-换油", 30, today.minusDays(31));

        MaintTask first = taskService.generateFromPlan(plan.getId());
        taskService.cancel(first.getId());
        MaintTask second = taskService.generateFromPlan(plan.getId());

        assertNotEquals(first.getId(), second.getId());
        assertEquals("OPEN", second.getStatus());
        assertFalse(Boolean.TRUE.equals(second.getReused()));
        assertEquals(2, taskService.count());
    }

    @Test
    @DisplayName("保养时间算计划停机：OEE 里从可用时间扣除，不计入停机损失")
    void maintenanceCountsAsPlannedStop() {
        // 全天 24h 单班（1440 分钟），窗口就是今天一天
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, doc_no, code, name, work_days, day_start, "
                        + "day_minutes, is_default, status, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, '1111111', '00:00', 1440, TRUE, 'ENABLED', 0, FALSE)",
                CAL_FULL_DAY, TENANT, "CAL-FULL", "CAL-FULL", "全天班");
        Equipment eq = newEquipment("EQ-MT9");

        // 用「昨天」而不是今天：报表把未来时间收口到 now（见 ReportService.equipmentOee），
        // 查今天会得到「00:00 到现在」的半截窗口，日历分钟数随当前时刻漂移
        LocalDate day = today.minusDays(1);
        // 运行 8 小时 + 保养 1 小时（MAINTENANCE 区间，开工会写成这样）+ 故障 30 分钟
        insertSpan(eq.getId(), "RUNNING", null, day.atStartOfDay(), day.atTime(8, 0));
        insertSpan(eq.getId(), "MAINTENANCE", "PM", day.atTime(10, 0), day.atTime(11, 0));
        insertSpan(eq.getId(), "DOWN", "EQUIP_FAULT", day.atTime(12, 0), day.atTime(12, 30));

        EquipmentOeeResult result = reportService.equipmentOee(day, day, eq.getId());
        EquipmentOeeRow row = result.rows().stream()
                .filter(r -> eq.getId().equals(r.equipmentId())).findFirst()
                .orElseThrow(() -> new AssertionError("没有设备 " + eq.getId() + " 的行"));

        assertEquals(1440, row.calendarMinutes());
        assertEquals(60, row.plannedStopMinutes(), "保养 60 分钟必须落进计划停机");
        assertEquals(30, row.downLossMinutes(), "故障 30 分钟是真正的损失");
        assertEquals(90, row.downMinutes(), "停机合计 = 计划 60 + 损失 30");
        assertEquals(1380, row.plannedProductionMinutes(), "可用时间 = 日历 − 计划停机，保养不占可用性分母");
    }

    @Test
    @DisplayName("手工建的临时维修不动任何计划：完成后计划的最近完成日仍为空")
    void manualTaskDoesNotTouchPlan() {
        Equipment eq = newEquipment("EQ-MT10");
        MaintPlan plan = newPlan(eq, "空压机-换油", 30, null);
        assertNull(plan.getLastDoneDate());

        MaintTask manual = new MaintTask();
        manual.setEquipmentId(eq.getId());
        manual.setTitle("临时处理异响");
        manual.setPlanId(plan.getId());        // 传了也要被服务清掉
        MaintTask created = taskService.createManual(manual);

        assertNull(created.getPlanId());
        assertNull(created.getPlanName());
        assertNull(created.getDueDate());
        assertEquals("CORRECTIVE", created.getTaskType());
        assertEquals("OPEN", created.getStatus());
        assertEquals(today, created.getPlanDate());

        taskService.start(created.getId());
        taskService.finish(created.getId(), "紧固地脚螺栓");

        assertNull(planService.getById(plan.getId()).getLastDoneDate(), "临时维修不能推进计划的完成日");
        assertEquals("RUNNING", equipmentStatus(eq.getId()));
    }

    private void insertSpan(Long equipmentId, String state, String reasonCode,
                            LocalDateTime start, LocalDateTime end) {
        jdbc.update("INSERT INTO dev_state_span (id, tenant_id, doc_no, equipment_id, state, reason_code, "
                        + "start_time, end_time, source, version, deleted) VALUES (?, ?, ?, ?, ?, ?, ?, ?, "
                        + "'SIGNAL', 0, FALSE)",
                ++seq + 9_964_100L, TENANT, "SP-MT-" + seq, equipmentId, state, reasonCode, start, end);
    }
}
