package com.yichen.mes;

import com.yichen.mes.base.dto.MaintDueRow;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.entity.MaintPlan;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.base.service.MaintPlanService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M38 设备保养计划（集成，真实 PostgreSQL 18）：到期日派生口径 + 三种到期状态 + 参数校验 + 设备删除静默。
 *
 * <p>核心是「到期日是算出来的、不落库」：改了周期立刻生效，不需要任何重算任务。
 */
class MaintPlanTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;

    @Autowired
    private EquipmentService equipmentService;
    @Autowired
    private MaintPlanService planService;

    private final LocalDate today = LocalDate.now();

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

    private MaintPlan newPlan(Long equipmentId, String name, int cycleDays, Integer advanceDays,
                              LocalDate startDate, LocalDate lastDoneDate) {
        MaintPlan p = new MaintPlan();
        p.setEquipmentId(equipmentId);
        p.setName(name);
        p.setCycleDays(cycleDays);
        p.setAdvanceDays(advanceDays);
        p.setStartDate(startDate);
        p.setLastDoneDate(lastDoneDate);
        return planService.createPlan(p);
    }

    private MaintDueRow row(List<MaintDueRow> rows, Long planId) {
        return rows.stream().filter(r -> planId.equals(r.planId())).findFirst()
                .orElseThrow(() -> new AssertionError("到期看板没有计划 " + planId));
    }

    @Test
    @DisplayName("到期日 = 生效日 + 周期；剩余天数与状态按提前天数分档")
    void createAndListCalculatesDue() {
        Equipment eq = newEquipment("EQ-MP1");
        // 25 天前生效、周期 30 天 → 5 天后到期；提前 3 天 → 还没进预警窗 = OK
        MaintPlan ok = newPlan(eq.getId(), "空压机-换油", 30, 3, today.minusDays(25), null);
        // 同样 5 天后到期，但提前 7 天 → 已进预警窗 = DUE_SOON
        MaintPlan soon = newPlan(eq.getId(), "空压机-点检", 30, 7, today.minusDays(25), null);

        List<MaintDueRow> rows = planService.dueView(null);
        assertEquals(2, rows.size());

        MaintDueRow okRow = row(rows, ok.getId());
        assertEquals(today.plusDays(5), okRow.nextDueDate());
        assertEquals(5, okRow.remainDays());
        assertEquals("OK", okRow.dueState());
        assertEquals("EQ-MP1", okRow.equipmentCode());
        assertEquals("EQ-MP1 保养测试", okRow.equipmentName());

        MaintDueRow soonRow = row(rows, soon.getId());
        assertEquals("DUE_SOON", soonRow.dueState());
        assertEquals(5, soonRow.remainDays());
    }

    @Test
    @DisplayName("最近完成日优先于生效日：做过的计划从完成日重新起算")
    void lastDoneDateWinsOverStartDate() {
        Equipment eq = newEquipment("EQ-MP2");
        // 生效日 100 天前（按它算已超期 70 天），但 2 天前刚做过 → 下次是 28 天后
        MaintPlan p = newPlan(eq.getId(), "空压机-换油", 30, 7, today.minusDays(100), today.minusDays(2));

        MaintDueRow row = row(planService.dueView(null), p.getId());
        assertEquals(today.plusDays(28), row.nextDueDate());
        assertEquals(28, row.remainDays());
        assertEquals("OK", row.dueState());
        assertEquals(today.minusDays(2), row.lastDoneDate());
    }

    @Test
    @DisplayName("三种到期状态一次看全：超期在最上，按剩余天数升序；only 过滤生效")
    void dueStatesByDate() {
        Equipment eq = newEquipment("EQ-MP3");
        MaintPlan overdue = newPlan(eq.getId(), "超期项", 30, 7, today.minusDays(60), today.minusDays(40));
        MaintPlan soon = newPlan(eq.getId(), "预警项", 30, 7, today.minusDays(60), today.minusDays(27));
        MaintPlan ok = newPlan(eq.getId(), "正常项", 30, 7, today.minusDays(60), today.minusDays(10));

        List<MaintDueRow> all = planService.dueView(null);
        assertEquals(3, all.size());
        assertEquals("OVERDUE", all.get(0).dueState());
        assertEquals(-10, all.get(0).remainDays());
        assertEquals(overdue.getId(), all.get(0).planId());
        assertEquals("DUE_SOON", all.get(1).dueState());
        assertEquals(3, all.get(1).remainDays());
        assertEquals(soon.getId(), all.get(1).planId());
        assertEquals("OK", all.get(2).dueState());
        assertEquals(ok.getId(), all.get(2).planId());

        List<MaintDueRow> onlyOverdue = planService.dueView("OVERDUE");
        assertEquals(1, onlyOverdue.size());
        assertEquals(overdue.getId(), onlyOverdue.get(0).planId());
        assertEquals(1, planService.dueView("DUE_SOON").size());
    }

    @Test
    @DisplayName("周期必须大于 0 天：0 与负数都在服务层拦住（库里 CHECK 只是兜底）")
    void cycleMustBePositive() {
        Equipment eq = newEquipment("EQ-MP4");
        BusinessException zero = assertThrows(BusinessException.class,
                () -> newPlan(eq.getId(), "零周期", 0, 0, today, null));
        assertEquals(10001, zero.getCode());
        assertTrue(zero.getMessage().contains("周期"));
        assertThrows(BusinessException.class,
                () -> newPlan(eq.getId(), "负周期", -3, 0, today, null));
    }

    @Test
    @DisplayName("提前天数不能超过周期：7 天周期配 10 天预警无意义")
    void advanceMustNotExceedCycle() {
        Equipment eq = newEquipment("EQ-MP5");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> newPlan(eq.getId(), "提前过头", 7, 10, today, null));
        assertEquals(10001, ex.getCode());
        // 边界值 = 周期本身是合法的
        MaintPlan p = newPlan(eq.getId(), "提前正好", 7, 7, today, null);
        assertNotNull(p.getId());
    }

    @Test
    @DisplayName("同设备同名的计划不允许重复建；不同设备/不同名都可以")
    void duplicateNameOnSameEquipmentRejected() {
        Equipment a = newEquipment("EQ-MP6A");
        Equipment b = newEquipment("EQ-MP6B");
        newPlan(a.getId(), "换油", 30, 7, today, null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> newPlan(a.getId(), "换油", 90, 7, today, null));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("同名"));

        newPlan(a.getId(), "换油(季度)", 90, 7, today, null);   // 改名可以
        newPlan(b.getId(), "换油", 30, 7, today, null);         // 换设备可以
        assertEquals(3, planService.count());
    }

    @Test
    @DisplayName("设备被删：到期看板不再提示，但计划本身仍可查（设备缺失不能让计划消失）")
    void deletedEquipmentHiddenFromDue() {
        Equipment eq = newEquipment("EQ-MP7");
        MaintPlan p = newPlan(eq.getId(), "换油", 30, 7, today.minusDays(40), null);

        assertTrue(planService.dueView(null).stream().anyMatch(r -> p.getId().equals(r.planId())));

        equipmentService.removeById(eq.getId());

        assertTrue(planService.dueView(null).isEmpty(), "设备已删，到期看板应静默");
        MaintPlan still = planService.getById(p.getId());
        assertNotNull(still, "计划仍应可查");
        assertNull(still.getLastDoneDate());
        assertEquals(1, planService.page(1, 20, eq.getId(), null, null).getTotal());
    }
}
