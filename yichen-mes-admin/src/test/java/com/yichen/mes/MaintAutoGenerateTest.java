package com.yichen.mes;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.admin.job.MaintGenerateJob;
import com.yichen.mes.base.dto.MaintGenerateResult;
import com.yichen.mes.base.entity.Equipment;
import com.yichen.mes.base.entity.MaintPlan;
import com.yichen.mes.base.entity.MaintTask;
import com.yichen.mes.base.service.EquipmentService;
import com.yichen.mes.base.service.MaintPlanAutoService;
import com.yichen.mes.base.service.MaintPlanService;
import com.yichen.mes.base.service.MaintTaskService;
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
 * M42 保养计划到期自动生成任务（集成，真实 PostgreSQL 18）。
 *
 * <p>这组用例锁的是「什么时候该开单、什么时候不该开单」这件事本身：
 * 到期当天开、进了提前窗口开、没到期不开、没开自动生成不开、停用不开、二次跑复用不重复、
 * 超期只补一期、单条失败不阻断别人、完成后自然进入下一期、跨租户不串。
 */
class MaintAutoGenerateTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;
    private static final Long OTHER_TENANT = 2L;

    @Autowired
    private EquipmentService equipmentService;
    @Autowired
    private MaintPlanService planService;
    @Autowired
    private MaintTaskService taskService;
    @Autowired
    private MaintPlanAutoService autoService;
    @Autowired
    private com.yichen.mes.base.controller.MaintPlanController planController;
    @Autowired
    private MaintGenerateJob job;

    private final LocalDate today = LocalDate.now();
    private int seq = 0;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private Equipment newEquipment(String prefix) {
        Equipment e = new Equipment();
        String code = prefix + "-" + (++seq);
        e.setDocNo(code);
        e.setCode(code);
        e.setName(code + " 自动生成测试");
        e.setStatus("RUNNING");
        return equipmentService.createEquipment(e);
    }

    /**
     * 造计划：用 {@code nextDue = startDate + cycleDays} 反推 startDate，
     * 让「到期日是哪天」成为测试的显式输入，而不是靠 today 碰巧。
     */
    private MaintPlan newPlan(Equipment eq, String name, int cycleDays, LocalDate nextDue,
                              boolean auto, int aheadDays) {
        MaintPlan p = new MaintPlan();
        p.setEquipmentId(eq.getId());
        p.setName(name);
        p.setCycleDays(cycleDays);
        p.setAdvanceDays(7);
        p.setStartDate(nextDue.minusDays(cycleDays));
        p.setAutoGenerate(auto);
        p.setGenerateAheadDays(aheadDays);
        return planService.createPlan(p);
    }

    private List<MaintTask> tasksOf(Long planId) {
        return taskService.list(Wrappers.<MaintTask>lambdaQuery().eq(MaintTask::getPlanId, planId));
    }

    @Test
    @DisplayName("到期当天生成任务，dueDate 就是到期日")
    void dueTodayGenerates() {
        Equipment eq = newEquipment("EQ-AG");
        MaintPlan plan = newPlan(eq, "月度保养", 30, today, true, 0);

        MaintGenerateResult r = autoService.generateDue(today);

        assertEquals(1, r.generated(), "到期当天必须开单");
        List<MaintTask> tasks = tasksOf(plan.getId());
        assertEquals(1, tasks.size());
        assertEquals(today, tasks.get(0).getDueDate());
        assertEquals("OPEN", tasks.get(0).getStatus());
        assertEquals("PREVENTIVE", tasks.get(0).getTaskType());
    }

    @Test
    @DisplayName("提前窗口内（到期日 − 提前天数 ≤ 今天）也开单")
    void withinAheadWindowGenerates() {
        Equipment eq = newEquipment("EQ-AG");
        // 到期日 = 今天 + 3，提前 5 天 → 今天已进窗口
        MaintPlan plan = newPlan(eq, "季度保养", 30, today.plusDays(3), true, 5);

        MaintGenerateResult r = autoService.generateDue(today);

        assertEquals(1, r.generated());
        assertEquals(today.plusDays(3), tasksOf(plan.getId()).get(0).getDueDate());
    }

    @Test
    @DisplayName("未进窗口不开单（notDue 计数，不产生任务）")
    void notYetDueSkipped() {
        Equipment eq = newEquipment("EQ-AG");
        // 到期日 = 今天 + 10，提前 3 天 → 还没进窗口
        MaintPlan plan = newPlan(eq, "月度保养", 30, today.plusDays(10), true, 3);

        MaintGenerateResult r = autoService.generateDue(today);

        assertEquals(0, r.generated());
        assertEquals(1, r.notDue(), "「没到期」和「失败」必须分开计数");
        assertTrue(tasksOf(plan.getId()).isEmpty());
    }

    @Test
    @DisplayName("没开自动生成的计划：到期也不开单，记 noAuto")
    void autoOffSkipped() {
        Equipment eq = newEquipment("EQ-AG");
        MaintPlan plan = newPlan(eq, "手动保养", 30, today, false, 0);

        MaintGenerateResult r = autoService.generateDue(today);

        assertEquals(0, r.generated());
        assertEquals(1, r.noAuto());
        assertTrue(tasksOf(plan.getId()).isEmpty());
    }

    @Test
    @DisplayName("计划停用：到期也不开单，记 disabled 而不是失败")
    void disabledPlanSkipped() {
        Equipment eq = newEquipment("EQ-AG");
        MaintPlan plan = newPlan(eq, "暂停保养", 30, today, true, 0);
        MaintPlan patch = new MaintPlan();
        patch.setId(plan.getId());
        patch.setEquipmentId(eq.getId());
        patch.setName(plan.getName());
        patch.setCycleDays(plan.getCycleDays());
        patch.setStatus("DISABLED");
        planService.updatePlan(patch);

        MaintGenerateResult r = autoService.generateDue(today);

        assertEquals(0, r.generated());
        assertEquals(1, r.disabled());
        assertTrue(r.failures().isEmpty(), "停用是正常状态，不该算失败");
        assertTrue(tasksOf(plan.getId()).isEmpty());
    }

    @Test
    @DisplayName("二次跑同一基准日：复用既有在途任务，不产生第二张单")
    void rerunReusesInsteadOfDuplicate() {
        Equipment eq = newEquipment("EQ-AG");
        MaintPlan plan = newPlan(eq, "月度保养", 30, today, true, 0);

        autoService.generateDue(today);
        MaintGenerateResult second = autoService.generateDue(today);

        assertEquals(1, second.reused(), "第二次必须落进 reused");
        assertEquals(0, second.generated());
        assertEquals(1, tasksOf(plan.getId()).size(), "同一计划同一到期日只能有一张在途任务");
    }

    @Test
    @DisplayName("超期 40 天只补当期一期，不补历史多期")
    void overdueOnlyOnePeriod() {
        Equipment eq = newEquipment("EQ-AG");
        LocalDate due = today.minusDays(40);
        MaintPlan plan = newPlan(eq, "月度保养", 30, due, true, 0);

        MaintGenerateResult r = autoService.generateDue(today);

        assertEquals(1, r.generated());
        List<MaintTask> tasks = tasksOf(plan.getId());
        assertEquals(1, tasks.size(), "欠 40 天也只开一张：补出来的历史单没人会按历史日期去做");
        assertEquals(due, tasks.get(0).getDueDate());

        // 再跑一次：仍是那一张（复用），不会因为「还欠一期」继续开
        assertEquals(1, autoService.generateDue(today).reused());
        assertEquals(1, tasksOf(plan.getId()).size());
    }

    @Test
    @DisplayName("某条计划设备已删：进 failures，但不阻断其他计划")
    void deletedEquipmentDoesNotBlockOthers() {
        Equipment broken = newEquipment("EQ-AG");
        MaintPlan brokenPlan = newPlan(broken, "坏计划", 30, today, true, 0);
        equipmentService.removeById(broken.getId());

        Equipment ok = newEquipment("EQ-AG");
        MaintPlan okPlan = newPlan(ok, "好计划", 30, today, true, 0);

        MaintGenerateResult r = autoService.generateDue(today);

        assertEquals(1, r.generated(), "另一条计划必须照常开单");
        assertEquals(1, r.failures().size());
        assertEquals(brokenPlan.getId(), r.failures().get(0).planId());
        assertTrue(r.failures().get(0).reason().contains("设备"));
        assertTrue(tasksOf(brokenPlan.getId()).isEmpty());
        assertEquals(1, tasksOf(okPlan.getId()).size());
    }

    @Test
    @DisplayName("完成后 lastDoneDate 推进，同一基准日再跑不会重复开下一期")
    void finishAdvancesNextPeriod() {
        Equipment eq = newEquipment("EQ-AG");
        MaintPlan plan = newPlan(eq, "月度保养", 30, today, true, 0);
        autoService.generateDue(today);
        MaintTask task = tasksOf(plan.getId()).get(0);

        taskService.start(task.getId());
        taskService.finish(task.getId(), "已更换润滑油");

        assertEquals(today, planService.mustGet(plan.getId()).getLastDoneDate());
        MaintGenerateResult again = autoService.generateDue(today);
        assertEquals(0, again.generated());
        assertEquals(1, again.notDue(), "完成日 + 一个周期之后才该再开");
        assertEquals(1, tasksOf(plan.getId()).size());
    }

    @Test
    @DisplayName("跨租户：别的租户的计划不会被当前租户的批量生成碰到")
    void tenantIsolation() {
        Equipment mine = newEquipment("EQ-AG");
        MaintPlan minePlan = newPlan(mine, "本租户保养", 30, today, true, 0);

        TenantContext.setTenantId(OTHER_TENANT);
        Equipment other = newEquipment("EQ-AG");
        MaintPlan otherPlan = newPlan(other, "别家保养", 30, today, true, 0);
        // 切回本租户跑，只应处理本租户那一张
        TenantContext.setTenantId(TENANT);
        MaintGenerateResult r = autoService.generateDue(today);

        assertEquals(1, r.scanned(), "只能扫到本租户的计划");
        assertEquals(1, r.generated());
        assertEquals(1, tasksOf(minePlan.getId()).size());

        TenantContext.setTenantId(OTHER_TENANT);
        assertTrue(tasksOf(otherPlan.getId()).isEmpty());
    }

    @Test
    @DisplayName("恒等式：generated + reused + notDue + disabled + noAuto + failures == scanned")
    void identityHolds() {
        Equipment eq = newEquipment("EQ-AG");
        newPlan(eq, "到期开单", 30, today, true, 0);
        newPlan(eq, "未到期", 30, today.plusDays(20), true, 0);
        newPlan(eq, "没开自动", 30, today, false, 0);
        MaintPlan disabled = newPlan(eq, "已停用", 30, today, true, 0);
        MaintPlan patch = new MaintPlan();
        patch.setId(disabled.getId());
        patch.setEquipmentId(eq.getId());
        patch.setName("已停用");
        patch.setCycleDays(30);
        patch.setStatus("DISABLED");
        planService.updatePlan(patch);

        MaintGenerateResult r = autoService.generateDue(today);
        int sum = r.generated() + r.reused() + r.notDue() + r.disabled() + r.noAuto() + r.failures().size();
        assertEquals(r.scanned(), sum, "每个被扫的计划必须落进且只落进一个桶");
        assertEquals(4, r.scanned());
    }

    @Test
    @DisplayName("提前生成天数不能大于周期（否则上一期还没做完就开下一期）")
    void aheadCannotExceedCycle() {
        Equipment eq = newEquipment("EQ-AG");
        MaintPlan p = new MaintPlan();
        p.setEquipmentId(eq.getId());
        p.setName("非法提前");
        p.setCycleDays(10);
        p.setAdvanceDays(3);
        p.setStartDate(today);
        p.setAutoGenerate(true);
        p.setGenerateAheadDays(11);

        BusinessException e = assertThrows(BusinessException.class, () -> planService.createPlan(p));
        assertTrue(e.getMessage().contains("提前生成天数"));
    }

    @Test
    @DisplayName("基准日守卫：显式传未来 7 天以后的日期直接拒绝")
    void futureBaseDateRejected() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> planController.generateDue(LocalDate.now().plusDays(8)));
        assertTrue(e.getMessage().contains("基准日"));
        // 边界内合法（7 天整）
        assertNotNull(planController.generateDue(LocalDate.now().plusDays(7)).getData());
    }

    @Test
    @DisplayName("定时任务：跨租户各开各的，跑完把租户上下文清掉")
    void jobRunsAcrossTenants() {
        Equipment mine = newEquipment("EQ-AG");
        MaintPlan minePlan = newPlan(mine, "本租户保养", 30, today, true, 0);
        TenantContext.setTenantId(OTHER_TENANT);
        Equipment other = newEquipment("EQ-AG");
        MaintPlan otherPlan = newPlan(other, "别家保养", 30, today, true, 0);

        // 定时任务线程不预置租户，靠任务自己切
        TenantContext.clear();
        job.run();
        assertNull(TenantContext.getTenantId(), "定时任务跑完必须清租户上下文，否则线程复用时串租户");

        TenantContext.setTenantId(TENANT);
        assertEquals(1, tasksOf(minePlan.getId()).size(), "本租户的计划要开单");
        TenantContext.setTenantId(OTHER_TENANT);
        assertEquals(1, tasksOf(otherPlan.getId()).size(), "别的租户也要开单");
    }

    @Test
    @DisplayName("新增计划默认不开自动生成、提前 0 天（存量行为不变）")
    void newPlanDefaultsToManual() {
        Equipment eq = newEquipment("EQ-AG");
        MaintPlan p = new MaintPlan();
        p.setEquipmentId(eq.getId());
        p.setName("默认值检查");
        p.setCycleDays(30);
        p.setAdvanceDays(7);
        MaintPlan saved = planService.createPlan(p);

        assertEquals(Boolean.FALSE, saved.getAutoGenerate());
        assertEquals(0, saved.getGenerateAheadDays());
    }
}
